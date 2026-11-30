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

import java.util.concurrent.atomic.AtomicInteger

import scala.collection.immutable.VectorBuilder

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.impl.engine.http2.FrameEvent.{ OutboundPushStart, ParsedHeadersFrame }
import pekko.http.impl.engine.rendering.DateHeaderRendering
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.{ Host, `Raw-Request-URI` }
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.http.scaladsl.settings.Http2ServerSettings
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.Attributes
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

  // Admission, same-origin target validation and stream-ID ownership belong to the connection, not the renderer.
  private[http2] def preparePushStart(
      parentStreamId: Int,
      promisedStreamId: Int,
      origin: Uri,
      target: Uri,
      response: HttpResponse): ResponseRendering.PreparedPush = {
    val promisedFields = Vector(
      ":method" -> HttpMethods.GET.value,
      ":scheme" -> origin.scheme,
      ":authority" -> HttpMessageRendering.renderRequestAuthority(origin.authority),
      ":path" -> target.toHttpRequestTargetOriginForm.toString)
    val rendered = assembleOnStream(response, promisedStreamId, prepareInitialHeaderPairs(response))
    val child =
      if (rendered.correlationAttributes.isEmpty) rendered else rendered.withCorrelationAttributes(Map.empty)
    new ResponseRendering.PreparedPush(OutboundPushStart(parentStreamId, promisedFields, child.initialHeaders), child)
  }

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
private[http2] object ResponseRendering {
  final class PreparedPush(val start: OutboundPushStart, val response: Http2SubStream)
}

/** Connection-local admission state for an explicitly enabled native server. INTERNAL API. */
@InternalApi
private[http2] object Http2ServerPush {
  // The graph shares a renderer, never the stateful connection owner.
  final class Metadata(val renderer: ResponseRendering, val deliver: Boolean = false) extends Attributes.Attribute

  private final class Origin(val parent: AdmittedParent, val uri: Uri)
  final class Offer private[Http2ServerPush] (
      val parent: AdmittedParent, val origin: Uri, val target: Uri, val response: HttpResponse)

  private val admittedParentKey = AttributeKey[AdmittedParent]("pekko.http2.push-admitted-parent")
  private val originKey = AttributeKey[Origin]("pekko.http2.push-origin")
  private val offerKey = AttributeKey[Offer]("pekko.http2.push-offer")

  def markAdmitted(owner: Owner, substream: Http2SubStream): Http2SubStream =
    owner.admittedParent(substream.initialHeaders) match {
      case Some(parent) =>
        substream.withCorrelationAttributes(substream.correlationAttributes.updated(admittedParentKey, parent))
      case None => substream
    }

  def markParsed(substream: Http2SubStream, parsed: RequestParsing.ParseRequestResult)
      : RequestParsing.ParseRequestResult =
    parsed match {
      case ok @ RequestParsing.OkRequest(request) =>
        val uri = request.uri
        substream.correlationAttributes.get(admittedParentKey) match {
          case Some(parent: AdmittedParent)
              if request.attribute(Http2.streamId).contains(parent.streamId) &&
              request.method == HttpMethods.GET && request.entity.isKnownEmpty &&
              (uri.scheme == "http" || uri.scheme == "https") &&
              !uri.authority.host.isEmpty && uri.authority.userinfo.isEmpty =>
            RequestParsing.OkRequest(request.addAttribute(originKey, new Origin(parent, uri)))
          case _ => ok
        }
      case other => other
    }

  // An offer is only immutable local metadata. It acknowledges no reservation, write or peer acceptance.
  def offer(request: HttpRequest, plan: Http2ServerPushPlan, primary: HttpResponse): HttpResponse =
    request.attribute(originKey) match {
      case Some(origin) =>
        primary.addAttribute(offerKey, new Offer(origin.parent, origin.uri, plan.target, plan.response))
      case _ => primary
    }

  def renderPrimary(renderer: ResponseRendering, response: HttpResponse): Http2SubStream = {
    val primary = renderer(response)
    response.attribute(offerKey) match {
      case Some(offer) if response.status.intValue >= 200 && offer.parent.streamId == primary.streamId =>
        primary.withCorrelationAttributes(primary.correlationAttributes.updated(offerKey, offer))
      case _ => primary
    }
  }

  def pendingOffer(substream: Http2SubStream): Option[Offer] =
    substream.correlationAttributes.get(offerKey) match {
      case Some(offer: Offer) => Some(offer)
      case _                  => None
    }

  def withoutOffer(substream: Http2SubStream): Http2SubStream =
    if (substream.correlationAttributes.contains(offerKey))
      substream.withCorrelationAttributes(substream.correlationAttributes - offerKey)
    else substream

  def forBinding(
      settings: Http2ServerSettings,
      upgraded: Boolean,
      renderer: ResponseRendering): Option[Owner] =
    if (!upgraded && settings.serverPushEnabled) Some(new Owner(renderer)) else None

  final class AdmittedParent private[Http2ServerPush] (
      private[Http2ServerPush] val connection: AnyRef,
      val streamId: Int)

  final class Reservation private[Http2ServerPush] (val prepared: ResponseRendering.PreparedPush) {
    def streamId: Int = prepared.response.streamId
  }

  // All mutations belong to the one materialized server connection.
  final class Owner private[Http2ServerPush] (renderer: ResponseRendering) {
    private val connection = new Object
    private var acceptedPeerSettings = false
    private var peerAllowsPush = true
    private var peerHasCapacity = true
    private var accepting = true
    private var lastAssignedId = 0
    private var reserved: Reservation = null
    private var active: Reservation = null

    // Call only for a successful peer SETTINGS application. Omitted settings retain the previous values.
    def peerSettingsApplied(enablePush: Option[Boolean], maxConcurrentStreams: Option[Int]): Unit = {
      enablePush.foreach(value => peerAllowsPush = value)
      // We open at most one child, so only zero of the unsigned values prevents a new child here.
      maxConcurrentStreams.foreach(value => peerHasCapacity = value != 0)
      acceptedPeerSettings = true
    }

    // This latches new admission only; an already started child is still owned by the connection.
    def stopOpening(): Unit = accepting = false

    // Called by the server only after the peer has been admitted; inspect the wire method rather than transparent HEAD.
    def admittedParent(headers: ParsedHeadersFrame): Option[AdmittedParent] = {
      val id = headers.streamId
      if (id > 0 && (id & 1) == 1 && headers.endStream && headers.headerParseErrorDetails.isEmpty &&
        headers.keyValuePairs.exists { case (name, value) => name == ":method" && (value eq HttpMethods.GET) })
        Some(new AdmittedParent(connection, id))
      else None
    }

    // The enabled caller supplies an already parsed origin and checked push plan, and holds an outbound handoff slot.
    // Check the current parent state, not just the earlier token. Reserve only after the renderer prepares both parts.
    def tryReserve(parent: AdmittedParent, origin: Uri, target: Uri, response: HttpResponse)(
        parentAwaitsFinal: => Boolean): Option[Reservation] =
      if (accepting && acceptedPeerSettings && peerAllowsPush && peerHasCapacity && !hasLiveOrReserved &&
        (parent.connection eq connection) && lastAssignedId < Int.MaxValue - 1 && parentAwaitsFinal) {
        val id = lastAssignedId + 2
        val prepared = renderer.preparePushStart(parent.streamId, id, origin, target, response)
        val child = new Reservation(prepared)
        lastAssignedId = id
        reserved = child
        Some(child)
      } else None

    def hasLiveOrReserved: Boolean = (reserved ne null) || (active ne null)

    // Known retired IDs remain in the local namespace; they are not eligible peer-initiated request IDs.
    def owns(streamId: Int): Boolean = streamId > 0 && (streamId & 1) == 0 && streamId <= lastAssignedId

    // Call after the composite control item has been committed, outside the multiplexer transition.
    def activate(child: Reservation): Unit = {
      require((child ne null) && (reserved eq child) && (active eq null))
      reserved = null
      active = child
    }

    def clearOnShutdown(): Unit = {
      reserved = null
      active = null
    }

    def retire(streamId: Int): Boolean =
      if ((active ne null) && active.streamId == streamId) {
        active = null
        true
      } else if ((reserved ne null) && reserved.streamId == streamId) {
        reserved = null
        true
      } else false
  }
}

/** INTERNAL API */
@InternalApi
private[http2] class RequestRendering(
    settings: ClientConnectionSettings, val log: LoggingAdapter,
    connectionScheme: String = "", connectionAuthority: Uri.Authority = Uri.Authority.Empty)
    extends MessageRendering[HttpRequest] {

  private val sendAsteriskOptions = settings.http2Settings.sendAsteriskOptions
  private val streamId = new AtomicInteger(1)
  protected override def nextStreamId(r: HttpRequest): Int = streamId.getAndAdd(2)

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
    val headerPairs = prepareInitialHeaderPairs(r)
    assembleOnStream(r, nextStreamId(r), headerPairs)
  }

  protected final def prepareInitialHeaderPairs(r: R): VectorBuilder[(String, String)] = {
    val headerPairs = initialHeaderPairs(r)

    HttpMessageRendering.addContentHeaders(headerPairs, r.entity, contentLengthAllowed(r))
    HttpMessageRendering.renderHeaders(r.headers, headerPairs, peerIdHeader, log,
      isServer = r.isResponse,
      shouldRenderAutoHeaders = true, isTrailer = false, dateHeaderRendering)
    headerPairs
  }

  protected final def assembleOnStream(
      r: R,
      streamId: Int,
      headerPairs: VectorBuilder[(String, String)]): Http2SubStream = {
    val trailingHeadersFrame =
      r.attribute(AttributeKeys.trailer) match {
        case Some(trailer) if trailer.headers.nonEmpty =>
          val pairs = trailer.headers.flatMap { case (name, value) =>
            val header = pekko.http.scaladsl.model.headers.RawHeader(name, value)
            if (HttpMessageRendering.allowsHeader(header, r.isResponse, isTrailer = true, log))
              Some(header.lowercaseName -> value)
            else None
          }
          OptionVal.Some(ParsedHeadersFrame(streamId, endStream = true, pairs, None, None))
        case _ => OptionVal.None
      }

    val endStream = r.entity.isKnownEmpty && endStreamOnEmptyEntity(r,
      trailingHeadersFrame.isDefined && trailingHeadersFrame.get.keyValuePairs.nonEmpty)
    val headersFrame = ParsedHeadersFrame(streamId, endStream, headerPairs.result(), None, None)
    Http2SubStream(r.entity, headersFrame, trailingHeadersFrame,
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

  // One policy for initial fields and both streamed and attribute-supplied trailers.
  def allowsHeader(header: HttpHeader, isServer: Boolean, isTrailer: Boolean,
      log: LoggingAdapter): Boolean = {
    def suppress(): Boolean = {
      log.warning("Explicitly set HTTP header '{}' is ignored, header is not allowed in this HTTP/2 field section",
        header)
      false
    }
    header.lowercaseName match {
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
   */
  def renderHeaders(
      headersSeq: Seq[HttpHeader],
      headerPairs: VectorBuilder[(String, String)],
      peerIdHeader: Option[(String, String)],
      log: LoggingAdapter,
      isServer: Boolean,
      shouldRenderAutoHeaders: Boolean,
      isTrailer: Boolean,
      dateHeaderRendering: DateHeaderRendering): Unit = {
    def suppressionWarning(h: HttpHeader, msg: String): Unit =
      log.warning("Explicitly set HTTP header '{}' is ignored, {}", h, msg)

    val it = headersSeq.iterator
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
        }
      }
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

  }

}
