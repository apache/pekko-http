/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.engine.http2

import scala.collection.immutable.VectorBuilder
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.impl.engine.TrailerFields
import pekko.http.impl.engine.http2.FrameEvent.ParsedHeadersFrame
import pekko.http.impl.engine.http2.client.ResponseParsing
import pekko.http.impl.engine.http2.hpack.HeaderCompression
import pekko.http.impl.engine.rendering.DateHeaderRendering
import pekko.http.impl.util._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.{ Host, `Raw-Request-URI` }
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.ActorAttributes.SupervisionStrategy
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }
import pekko.stream.{ Attributes, FlowShape, Inlet, Outlet, Supervision }
import pekko.util.OptionVal

/** INTERNAL API */
@InternalApi
private[http2] class ResponseRendering(settings: ServerSettings, val log: LoggingAdapter,
    val dateHeaderRendering: DateHeaderRendering) extends MessageRendering[HttpResponse] {

  private def failBecauseOfMissingAttribute: Nothing =
    // attribute is missing, shutting down because we will most likely otherwise miss a response and leak a substream
    // TODO: optionally a less drastic measure would be only resetting all the active substreams
    throw new RuntimeException(
      "Received response for HTTP/2 request without x-http2-stream-id attribute. Failing connection.")

  protected override def nextStreamId(response: HttpResponse): Int =
    response.attribute(Http2.streamId).getOrElse(failBecauseOfMissingAttribute)

  // The response a handler returns is the final response of its stream and is rendered with END_STREAM. An
  // informational (1xx) response is interim (RFC 9110 section 15.2): a peer keeps waiting for the final response
  // after it, and a 1xx HEADERS frame that ends the stream is malformed (RFC 9113 section 8.1). The handler cannot
  // supply a second response for the same request, so such a response is a handler error and is answered like one.
  override def apply(response: HttpResponse): Http2SubStream =
    if (Http2ResponseStatus.isInformational(response.status.intValue)) {
      log.error(
        "HTTP/2 request handler completed a request with the informational response [{}], which cannot be the " +
        "final response of a stream. Sending 500 response instead.", response.status)
      super.apply(
        HttpResponse(StatusCodes.InternalServerError).withAttributes(response.attributes - AttributeKeys.trailer))
    } else super.apply(response)

  protected override def initialHeaderPairs(response: HttpResponse): VectorBuilder[(String, String)] = {
    val headerPairs = new VectorBuilder[(String, String)]()
    // HTTP/2 carries only the status code in :status; the protocol version is implicit.
    // https://www.rfc-editor.org/rfc/rfc9113.html#section-8.3.2
    headerPairs += ":status" -> response.status.intValue.toString
  }

  override protected def endStreamOnEmptyEntity(response: HttpResponse, hasTrailers: Boolean): Boolean =
    !response.status.allowsEntity || !hasTrailers

  override lazy val peerIdHeader: Option[(String, String)] = settings.serverHeader.map(h => h.lowercaseName -> h.value)

  // Mirrors the status based part of the rules the HTTP/1.1 renderer applies through
  // HttpMethod.contentLengthAllowed: no content-length for 1xx, 204 or 304 (RFC 9110 sections 8.6 and 15.4.5, where a
  // 304 is supposed to carry the content-length a 200 would have had rather than a made up zero). GET is used here
  // only because it carries the rules that are common to all methods; the request method is not known on this path.
  protected override def contentLengthAllowed(response: HttpResponse): Boolean =
    HttpMethods.GET.contentLengthAllowed(response.status)

}

/** INTERNAL API */
@InternalApi
private[http2] object ClientStreamIds {
  final val First = 1
  final val Last = Int.MaxValue

  /** Internal materialization seam for exercising the same admission path with ordinary stream IDs. */
  final case class Limit(last: Int) extends Attributes.Attribute {
    require(last >= First && (last & 1) == 1, "The last client stream ID must be positive and odd")
  }

  def last(attributes: Attributes): Int = attributes.get[Limit].fold(Last)(_.last)
}

/** INTERNAL API */
@InternalApi
private[http2] final class ClientRequestRendering(
    settings: ClientConnectionSettings, log: LoggingAdapter,
    connectionScheme: String, connectionAuthority: Uri.Authority)
    extends GraphStage[FlowShape[HttpRequest, Http2SubStream]] {

  private val in = Inlet[HttpRequest]("Http2ClientRequestRendering.in")
  private val out = Outlet[Http2SubStream]("Http2ClientRequestRendering.out")
  override val shape: FlowShape[HttpRequest, Http2SubStream] = FlowShape(in, out)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      private val render = new RequestRendering(settings, log, connectionScheme, connectionAuthority)
      private val lastStreamId = ClientStreamIds.last(inheritedAttributes)
      private val renderRequest: HttpRequest => Http2SubStream = request => {
        val stream = render(request)
        if (request.method.value == HttpMethods.HEAD.value) ResponseParsing.expectHeadResponse(stream) else stream
      }
      private lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      setHandlers(in, out, this)

      override def onPull(): Unit =
        // A downstream buffer can request again before the demux admits the last rendered stream.
        // Stop allocating, but leave both termination and the retirement result to admission.
        if (render.hasStreamId(lastStreamId)) pull(in)

      override def onPush(): Unit = {
        val request = grab(in)
        try push(out, renderRequest(request))
        catch {
          case NonFatal(ex) =>
            decider(ex) match {
              case Supervision.Stop => failStage(ex)
              // Restarting the rendering operator must not restart physical connection numbering.
              case Supervision.Resume | Supervision.Restart =>
                if (render.hasStreamId(lastStreamId)) pull(in)
            }
        }
      }
    }
}

/** INTERNAL API */
@InternalApi
private[http2] class RequestRendering(
    settings: ClientConnectionSettings, val log: LoggingAdapter,
    connectionScheme: String = "", connectionAuthority: Uri.Authority = Uri.Authority.Empty)
    extends MessageRendering[HttpRequest] {

  private val sendAsteriskOptions = settings.http2Settings.sendAsteriskOptions
  private var nextClientStreamId = ClientStreamIds.First.toLong

  def hasStreamId(last: Int): Boolean = nextClientStreamId <= last

  protected override def nextStreamId(r: HttpRequest): Int =
    if (hasStreamId(ClientStreamIds.Last)) nextClientStreamId.toInt
    else throw new IllegalStateException("The HTTP/2 client connection has no local stream identifiers left")

  override def apply(request: HttpRequest): Http2SubStream = {
    // Retain the same next ID when a request does not produce a substream, including on supervised drops.
    val rendered = super.apply(request)
    nextClientStreamId += 2L
    rendered
  }

  protected override def initialHeaderPairs(request: HttpRequest): VectorBuilder[(String, String)] = {
    val headerPairs = new VectorBuilder[(String, String)]()
    headerPairs += ":method" -> request.method.value
    // RFC 9113 8.3.1: ':scheme' is mandatory and ':authority', when present, must not be empty. A relative URI, as
    // used with the connection-level client API, carries neither, so they are taken from the connection.
    headerPairs += ":scheme" -> (if (request.uri.scheme.nonEmpty) request.uri.scheme else connectionScheme)
    headerPairs += ":authority" -> authority(request)
    // a `Raw-Request-URI` header supplies the request target verbatim, as it does in the HTTP/1.1 renderer. `Uri`
    // percent-decodes path segments when parsing and re-encodes them with a keep-set that leaves sub-delims raw, so
    // it cannot round-trip an encoded pchar (`%2B` renders as `+`). Callers that must reproduce the target
    // byte-for-byte -- AWS SigV4 signs the encoded path, for instance -- pass it through this header.
    headerPairs += ":path" -> rawRequestTarget(request).getOrElse {
      val uri = request.uri
      // RFC 9113 section 8.3.1 and erratum 9175: a query, even if empty, keeps the resource target.
      if (sendAsteriskOptions && request.method.value == HttpMethods.OPTIONS.value && uri.path.isEmpty &&
        uri.rawQueryString.isEmpty && (uri.scheme == "http" || uri.scheme == "https") && !uri.authority.host.isEmpty)
        "*"
      else uri.toHttpRequestTargetOriginForm.toString
    }
    headerPairs
  }

  private def authority(request: HttpRequest): String = {
    val uriAuthority = request.uri.authority
    val effectiveAuthority =
      if (uriAuthority.nonEmpty) uriAuthority
      else
        // A Host header names the authority of a relative URI ahead of the connection's authority.
        request.header[Host] match {
          case Some(host) if !host.isEmpty => Uri.Authority(host.host, host.port)
          case _                           => connectionAuthority
        }
    HttpMessageRendering.renderRequestAuthority(effectiveAuthority)
  }

  // `Raw-Request-URI` is a SyntheticHeader, so it is already excluded from the rendered header block by the
  // `renderInRequests` filter and is only consumed here. As in HTTP/1.1, the value is taken as given; the header
  // rejects anything but visible ASCII on construction, so it cannot carry a character the HPACK guard would drop
  // the `:path` field for. Whether it is a well-formed origin-form target is still the caller's responsibility.
  private def rawRequestTarget(request: HttpRequest): Option[String] =
    request.headers.collectFirst { case `Raw-Request-URI`(rawUri) => rawUri }

  // RFC 9110 section 8.6: match HTTP/1.1 by synthesizing zero only when the method anticipates content.
  protected override def contentLengthAllowed(request: HttpRequest): Boolean =
    request.method.requestEntityAcceptance == RequestEntityAcceptance.Expected || !request.entity.isKnownEmpty

  override lazy val peerIdHeader: Option[(String, String)] =
    settings.userAgentHeader.map(h => h.lowercaseName -> h.value)

  override protected def dateHeaderRendering: DateHeaderRendering = DateHeaderRendering.Unavailable
}

/** INTERNAL API */
@InternalApi
private[http2] sealed abstract class MessageRendering[R <: HttpMessage] extends (R => Http2SubStream) {

  protected def log: LoggingAdapter
  protected def nextStreamId(r: R): Int
  protected def initialHeaderPairs(r: R): VectorBuilder[(String, String)]
  protected def peerIdHeader: Option[(String, String)]
  protected def dateHeaderRendering: DateHeaderRendering

  /**
   * Whether to add an entity-derived `content-length` to this message.
   */
  protected def contentLengthAllowed(r: R): Boolean = true

  protected def endStreamOnEmptyEntity(r: R, hasTrailers: Boolean): Boolean = true

  def apply(r: R): Http2SubStream = {
    val headerPairs = initialHeaderPairs(r)

    HttpMessageRendering.addContentHeaders(headerPairs, r.entity, contentLengthAllowed(r))
    val nominatedFields = HttpMessageRendering.renderHeaders(r.headers, headerPairs, peerIdHeader, log,
      isServer = r.isResponse,
      shouldRenderAutoHeaders = true, isTrailer = false, dateHeaderRendering)

    val streamId = nextStreamId(r)
    val trailingHeadersFrame =
      r.attribute(AttributeKeys.trailer) match {
        case Some(trailer) if trailer.headers.nonEmpty =>
          val pairs = trailer.headers.flatMap { case (name, value) =>
            val header = pekko.http.scaladsl.model.headers.RawHeader(name, value)
            if (HttpMessageRendering.allowsHeader(header, r.isResponse, isTrailer = true, log) &&
              !HttpMessageRendering.isNominated(header.lowercaseName, nominatedFields, log))
              Some(header.lowercaseName -> value)
            else None
          }
          OptionVal.Some(ParsedHeadersFrame(streamId, endStream = true, pairs, None, None))
        case _ => OptionVal.None
      }

    val endStream = r.entity.isKnownEmpty && endStreamOnEmptyEntity(r,
      trailingHeadersFrame.isDefined && trailingHeadersFrame.get.keyValuePairs.nonEmpty)
    val headersFrame = ParsedHeadersFrame(streamId, endStream, headerPairs.result(), None, None)
    val entity =
      if (nominatedFields.isEmpty) r.entity
      else HttpMessageRendering.withoutNominatedTrailers(r.entity, nominatedFields, log)
    Http2SubStream(entity, headersFrame, trailingHeadersFrame,
      r.attributes.filter(_._2.isInstanceOf[RequestResponseAssociation]))
  }
}

/** INTERNAL API */
@InternalApi
private[http2] object HttpMessageRendering {

  // RFC 9113 Section 8.3.1 excludes userinfo from the HTTP(S) :authority field.
  def renderRequestAuthority(authority: Uri.Authority): String =
    if (authority.userinfo.isEmpty) authority.toString
    else authority.copy(userinfo = "").toString

  // Connection options without a field to look for: `close` is not a field name, and `allowsHeader` already decides
  // about the others. That includes `te`: an HTTP/1.1 sender has to nominate it (RFC 9110 section 10.1.4), while an
  // HTTP/2 request may contain `te: trailers` (RFC 9113 section 8.2.2).
  private val OptionsWithoutNominatedField =
    Set("", "close", "connection", "keep-alive", "proxy-connection", "te", "transfer-encoding", "upgrade")

  /** The lower-cased names of the hop-by-hop fields that a `Connection` field nominates (RFC 9110 section 7.6.1). */
  private def nominatedFieldsOf(connection: HttpHeader): Set[String] =
    connection.value.split(',').iterator.map(_.trim.toRootLowerCase).filterNot(OptionsWithoutNominatedField).toSet

  def isNominated(lowercaseName: String, nominatedFields: Set[String], log: LoggingAdapter): Boolean =
    nominatedFields.contains(lowercaseName) && {
      log.warning("Explicitly set HTTP header '{}' is ignored, the Connection header of the message nominates it",
        lowercaseName)
      true
    }

  /** Removes the nominated fields from the trailer of a chunked entity, which is rendered separately at its end. */
  def withoutNominatedTrailers(entity: HttpEntity, nominatedFields: Set[String], log: LoggingAdapter): HttpEntity =
    entity match {
      case HttpEntity.Chunked(contentType, chunks) =>
        HttpEntity.Chunked(contentType,
          chunks.map {
            case HttpEntity.LastChunk(extension, trailer) =>
              HttpEntity.LastChunk(extension,
                trailer.filterNot(h => isNominated(h.lowercaseName, nominatedFields, log)))
            case chunk => chunk
          })
      case other => other
    }

  // One policy for initial fields and both streamed and attribute-supplied trailers.
  def allowsHeader(header: HttpHeader, isServer: Boolean, isTrailer: Boolean,
      log: LoggingAdapter): Boolean = {
    def suppress(): Boolean = {
      log.warning("Explicitly set HTTP header '{}' is ignored, header is not allowed in this HTTP/2 field section",
        header)
      false
    }
    header.lowercaseName match {
      // RFC 9110 section 6.5.1: fields that cannot be processed outside the header section. The connection-specific
      // ones among them are not allowed in any HTTP/2 field section, see below.
      case name if isTrailer && TrailerFields.isForbidden(name) => suppress()

      // The modeled Content-Location field only opts into initial request headers.
      case "content-location"
          if !isServer && isTrailer && header.isInstanceOf[pekko.http.scaladsl.model.headers.`Content-Location`] =>
        false

      case "connection" | "keep-alive" | "proxy-connection" | "transfer-encoding" | "upgrade" => suppress()
      case "te"                                                                               =>
        if (!isServer && !isTrailer && header.value.trim.equalsIgnoreCase("trailers")) true
        else suppress()
      // The modeled Accept field only opts into initial response headers.
      case "accept" if isServer && isTrailer && header.isInstanceOf[pekko.http.scaladsl.model.headers.Accept] => false
      // The modeled Accept-Encoding field also opts into initial response headers only.
      case "accept-encoding"
          if isServer && isTrailer && header.isInstanceOf[pekko.http.scaladsl.model.headers.`Accept-Encoding`] =>
        false
      case _ => true
    }
  }

  /**
   * Mutates `headerPairs` adding headers related to content (type and length).
   */
  def addContentHeaders(headerPairs: VectorBuilder[(String, String)], entity: HttpEntity,
      contentLengthAllowed: Boolean): Unit = {
    if (entity.contentType ne ContentTypes.NoContentType)
      headerPairs += "content-type" -> entity.contentType.toString
    if (contentLengthAllowed)
      entity.contentLengthOption.foreach(headerPairs += "content-length" -> _.toString)
  }

  def renderHeaders(
      headers: Seq[HttpHeader],
      log: LoggingAdapter,
      isServer: Boolean,
      shouldRenderAutoHeaders: Boolean,
      isTrailer: Boolean,
      dateHeaderRendering: DateHeaderRendering): Seq[(String, String)] = {
    val headerPairs = new VectorBuilder[(String, String)]()
    renderHeaders(headers, headerPairs, None, log, isServer, shouldRenderAutoHeaders, isTrailer, dateHeaderRendering)
    headerPairs.result()
  }

  /**
   * Mutates `headerPairs` adding any valid header from `headersSeq`.
   * @param peerIdHeader a header providing extra information (e.g. vendor and version) about the
   *                     peer. For example, a User-Agent on the client or a Server header on the server.
   * @param isTrailer whether the headers are rendered for a trailer section rather than an initial one, which
   *                  changes which fields are allowed (see `allowsHeader`)
   * @return the names of the fields that a `Connection` header in `headersSeq` nominates. They have been left out
   *         here, and must also be left out of the trailer section of the message.
   */
  def renderHeaders(
      headersSeq: Seq[HttpHeader],
      headerPairs: VectorBuilder[(String, String)],
      peerIdHeader: Option[(String, String)],
      log: LoggingAdapter,
      isServer: Boolean,
      shouldRenderAutoHeaders: Boolean,
      isTrailer: Boolean,
      dateHeaderRendering: DateHeaderRendering): Set[String] = {
    def suppressionWarning(h: HttpHeader, msg: String): Unit =
      log.warning("Explicitly set HTTP header '{}' is ignored, {}", h, msg)

    val it = headersSeq.iterator
    val pairsBefore = headerPairs.size
    var nominatedFields = Set.empty[String]
    var peerIdSeen, dateSeen = false
    var lastModified: DateTime = null
    def addHeader(h: HttpHeader): Unit = headerPairs += h.lowercaseName -> h.value

    while (it.hasNext) {
      import pekko.http.scaladsl.model.headers._
      val header = it.next()
      if ((header.renderInResponses && isServer) || (header.renderInRequests && !isServer)) {
        if (allowsHeader(header, isServer, isTrailer, log)) {
          header match {
            case x if x.is("te") =>
              headerPairs += "te" -> "trailers"

            case x: Server if isServer =>
              addHeader(x)
              peerIdSeen = true

            case x: `User-Agent` if !isServer =>
              addHeader(x)
              peerIdSeen = true

            case raw: RawHeader if !isServer && !isTrailer && raw.is("user-agent") =>
              // Match HTTP/1.1 raw User-Agent overrides while enforcing RFC 9113 §8.2.1 field-value validity.
              val value = raw.value
              if (!HeaderCompression.hasIllegalChar(value) &&
                !HeaderCompression.hasSurroundingWhitespace(value)) {
                addHeader(raw)
                peerIdSeen = true
              } else suppressionWarning(raw, "illegal RawHeader")

            case x: Date if isServer =>
              addHeader(x)
              dateSeen = true

            case x: `Last-Modified` if isServer && shouldRenderAutoHeaders =>
              addHeader(x)
              if (lastModified eq null) lastModified = x.date

            case x: CustomHeader =>
              addHeader(x)

            case x: RawHeader
                if (x.is("content-type")) || (x.is("content-length")) ||
                (x.is("date")) || (x.is("server")) || (x.is("user-agent")) =>
              suppressionWarning(x, "illegal RawHeader")

            case x: `Content-Length` =>
              suppressionWarning(x,
                "explicit `Content-Length` header is not allowed. Use the appropriate HttpEntity subtype.")

            case x: `Content-Type` =>
              suppressionWarning(x,
                "explicit `Content-Type` header is not allowed. Set `HttpResponse.entity.contentType` instead.")

            case x =>
              addHeader(x)
          }
        } else if (!isTrailer && header.is("connection")) nominatedFields ++= nominatedFieldsOf(header)
      }
    }

    if (nominatedFields.nonEmpty) {
      // A nominated field can come before the Connection header, so all of them are taken out again here.
      val rendered = headerPairs.result()
      headerPairs.clear()
      headerPairs ++= rendered.take(pairsBefore)
      headerPairs ++= rendered.drop(pairsBefore).filterNot { case (name, _) => isNominated(name, nominatedFields, log) }
      dateSeen &&= !nominatedFields("date")
      peerIdSeen &&= !peerIdHeader.exists { case (name, _) => nominatedFields(name) }
    }

    if (shouldRenderAutoHeaders && !dateSeen && isServer) {
      headerPairs += DateHeaderRendering.forLastModified(dateHeaderRendering, lastModified).renderHeaderPair()
    }

    if (shouldRenderAutoHeaders && !peerIdSeen) {
      peerIdHeader match {
        case Some(peerIdTuple) => headerPairs += peerIdTuple
        case None              =>
      }
    }

    nominatedFields
  }

}
