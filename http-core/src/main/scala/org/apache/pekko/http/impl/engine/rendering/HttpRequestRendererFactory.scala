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

package org.apache.pekko.http.impl.engine.rendering

import scala.annotation.tailrec
import scala.concurrent.Future

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.impl.engine.parsing.HttpResponseParser
import RenderSupport._
import pekko.http.impl.util._
import pekko.http.scaladsl.model.RequestEntityAcceptance._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.scaladsl.Source
import pekko.util.ByteString

/**
 * INTERNAL API
 */
@InternalApi
private[http] class HttpRequestRendererFactory(
    userAgentHeader: Option[headers.`User-Agent`],
    requestHeaderSizeHint: Int,
    log: LoggingAdapter) {
  import HttpRequestRendererFactory.RequestRenderingOutput

  def renderToSource(ctx: RequestRenderingContext): Source[ByteString, Any] = render(ctx).byteStream

  def render(ctx: RequestRenderingContext): RequestRenderingOutput = {
    val r = new ByteStringRendering(requestHeaderSizeHint, log.warning)
    import ctx.request._

    def renderRequestLine(): Unit = {
      r ~~ method ~~ ' '
      val rawRequestUriRendered = headers.exists {
        case `Raw-Request-URI`(rawUri) =>
          r ~~ rawUri; true
        case _ => false
      }
      if (!rawRequestUriRendered) {
        // RFC 9112 section 3.2.1: an origin-form target with no path starts at the root.
        // Preserve the original query and leave absolute, authority and asterisk forms alone.
        if (uri.path.isEmpty && uri.isRelative && uri.authority.isEmpty && method.value != HttpMethods.CONNECT.value)
          r ~~ '/'
        UriRendering.renderUriWithoutFragment(r, uri, UTF8)
      }
      r ~~ ' ' ~~ protocol ~~ CrLf
    }

    def render(h: HttpHeader) = r ~~ h

    // RFC 9112 section 6.2 forbids Content-Length in a message with Transfer-Encoding, and section 6.1 needs chunked
    // as the final transfer coding of a request. So a transfer coding that the application adds to an entity with a
    // known length takes the place of the length, and the body is framed by chunks. HTTP/1.0 requests, which have
    // no transfer codings, and methods that have no request content are not changed here.
    def transferCodingReplacesLength = protocol == HttpProtocols.`HTTP/1.1` && method.isEntityAccepted

    // returns whether a `Transfer-Encoding` header of the application was rendered
    @tailrec def renderHeaders(remaining: List[HttpHeader], hostHeaderSeen: Boolean = false,
        userAgentSeen: Boolean = false, transferEncoding: `Transfer-Encoding` = null): Boolean =
      remaining match {
        case head :: tail => head match {
            case x: `Content-Length` =>
              suppressionWarning(log, x,
                "explicit `Content-Length` header is not allowed. Use the appropriate HttpEntity subtype.")
              renderHeaders(tail, hostHeaderSeen, userAgentSeen, transferEncoding)

            case x: `Content-Type` =>
              suppressionWarning(log, x,
                "explicit `Content-Type` header is not allowed. Set `HttpRequest.entity.contentType` instead.")
              renderHeaders(tail, hostHeaderSeen, userAgentSeen, transferEncoding)

            case x: `Transfer-Encoding` =>
              x.withChunkedPeeled match {
                case None =>
                  suppressionWarning(log, head)
                  renderHeaders(tail, hostHeaderSeen, userAgentSeen, transferEncoding)
                case Some(te) =>
                  // if the user applied some custom transfer-encoding we need to keep the header
                  renderHeaders(tail, hostHeaderSeen, userAgentSeen,
                    if (transferEncoding eq null) te else transferEncoding.append(te.encodings))
              }

            case x: `Host` =>
              render(x)
              renderHeaders(tail, hostHeaderSeen = true, userAgentSeen, transferEncoding)

            case x: `User-Agent` =>
              render(x)
              renderHeaders(tail, hostHeaderSeen, userAgentSeen = true, transferEncoding)

            case x: `Raw-Request-URI` => // we never render this header
              renderHeaders(tail, hostHeaderSeen, userAgentSeen, transferEncoding)

            case x: CustomHeader =>
              if (x.renderInRequests) render(x)
              renderHeaders(tail, hostHeaderSeen, userAgentSeen, transferEncoding)

            case x: RawHeader
                if (x.is("content-type")) || (x.is("content-length")) ||
                (x.is("transfer-encoding")) =>
              suppressionWarning(log, x, "illegal RawHeader")
              renderHeaders(tail, hostHeaderSeen, userAgentSeen, transferEncoding)

            case x: RawHeader if x.is("user-agent") =>
              render(x)
              renderHeaders(tail, hostHeaderSeen, userAgentSeen = true, transferEncoding)

            case x: RawHeader if x.is("host") =>
              render(x)
              renderHeaders(tail, hostHeaderSeen = true, userAgentSeen, transferEncoding)

            case x =>
              if (x.renderInRequests) render(x)
              else log.warning("HTTP header '{}' is not allowed in requests", x)
              renderHeaders(tail, hostHeaderSeen, userAgentSeen, transferEncoding)
          }

        case Nil =>
          // All Transfer-Encoding headers in one field, so that chunked is added once, as the final coding.
          val transferEncodingSeen = (transferEncoding ne null) &&
            r.renderHeaderAndCheckWritten(
              if ((entity.isChunked && !entity.isKnownEmpty) || transferCodingReplacesLength)
                transferEncoding.withChunked
              else transferEncoding)
          if (!hostHeaderSeen) r ~~ ctx.hostHeader
          if (!userAgentSeen && userAgentHeader.isDefined) r ~~ userAgentHeader.get
          if (entity.isChunked && !entity.isKnownEmpty && !transferEncodingSeen)
            r ~~ `Transfer-Encoding` ~~ ChunkedBytes ~~ CrLf
          transferEncodingSeen
      }

    def renderContentLength(contentLength: Long) =
      if (method.isEntityAccepted && (contentLength > 0 || method.requestEntityAcceptance == Expected))
        r ~~ `Content-Length` ~~ contentLength ~~ CrLf
      else r

    def chunked(data: Source[ByteString, Any]): Source[ByteString, Any] =
      HttpEntity.Chunked.fromData(entity.contentType, data).chunks.via(ChunkTransformer.flow)

    def renderStreamed(body: Source[ByteString, Any]): RequestRenderingOutput = {
      val headerPart = Source.single(r.get)
      val stream = ctx.sendEntityTrigger match {
        case None         => headerPart ++ body
        case Some(future) =>
          val barrier = Source.future(future).drop(1).asInstanceOf[Source[ByteString, Any]]
          (headerPart ++ barrier ++ body).recoverWithRetries(-1,
            { case HttpResponseParser.OneHundredContinueError => Source.empty })
      }
      RequestRenderingOutput.Streamed(stream)
    }

    def completeRequestRendering(chunkedReplacesLength: Boolean): RequestRenderingOutput =
      entity match {
        case x if chunkedReplacesLength && x.isKnownEmpty =>
          // an empty body is the last chunk alone
          r ~~ CrLf ~~ defaultLastChunkBytes
          RequestRenderingOutput.Strict(r.get)

        case HttpEntity.Strict(_, data) if chunkedReplacesLength =>
          r ~~ CrLf
          renderStreamed(chunked(Source.single(data)))

        case HttpEntity.Default(_, contentLength, data) if chunkedReplacesLength =>
          r ~~ CrLf
          renderStreamed(chunked(data.via(CheckContentLengthTransformer.flow(contentLength))))

        case x if x.isKnownEmpty =>
          renderContentLength(0) ~~ CrLf
          RequestRenderingOutput.Strict(r.get)

        case HttpEntity.Strict(_, data) =>
          renderContentLength(data.length) ~~ CrLf
          if (ctx.sendEntityTrigger.isDefined) renderStreamed(Source.single(data))
          else RequestRenderingOutput.Strict(r.get ++ data)

        case HttpEntity.Default(_, contentLength, data) =>
          renderContentLength(contentLength) ~~ CrLf
          renderStreamed(data.via(CheckContentLengthTransformer.flow(contentLength)))

        case HttpEntity.Chunked(_, chunks) =>
          r ~~ CrLf
          renderStreamed(chunks.via(ChunkTransformer.flow))
      }

    renderRequestLine()
    val transferCoded = renderHeaders(headers.toList)
    renderEntityContentType(r, entity)
    completeRequestRendering(chunkedReplacesLength = transferCoded && transferCodingReplacesLength)
  }

  def renderStrict(ctx: RequestRenderingContext): ByteString =
    render(ctx) match {
      case RequestRenderingOutput.Strict(bytes) => bytes
      case _: RequestRenderingOutput.Streamed   =>
        throw new IllegalArgumentException(
          s"Request entity was not Strict but ${ctx.request.entity.getClass.getSimpleName}")
    }
}

private[http] object HttpRequestRendererFactory {
  def renderStrict(ctx: RequestRenderingContext, settings: ClientConnectionSettings, log: LoggingAdapter): ByteString =
    new HttpRequestRendererFactory(settings.userAgentHeader, settings.requestHeaderSizeHint, log).renderStrict(ctx)

  sealed trait RequestRenderingOutput {
    def byteStream: Source[ByteString, Any]
  }
  object RequestRenderingOutput {
    case class Strict(bytes: ByteString) extends RequestRenderingOutput {
      def byteStream: Source[ByteString, Any] = Source.single(bytes)
    }
    case class Streamed(byteStream: Source[ByteString, Any]) extends RequestRenderingOutput
  }
}

/**
 * INTERNAL API
 *
 * @param request the request to be rendered
 * @param hostHeader the host header to render (not necessarily contained in the request.headers)
 * @param sendEntityTrigger defined when the request has a `Expect: 100-continue` header; in this case the future will
 *                          be completed successfully when the request entity is allowed to go out onto the wire;
 *                          if the future is completed with an error the connection is to be closed.
 * @param entityProgress what the response handling needs to know about this request, `null` if there is nothing
 */
@InternalApi
private[http] final case class RequestRenderingContext(
    request: HttpRequest,
    hostHeader: Host,
    sendEntityTrigger: Option[Future[NotUsed]] = None,
    entityProgress: RequestEntityProgress = null)

/**
 * INTERNAL API
 *
 * Tells the stages that handle the response what they need to know about the request: whether it closes the connection
 * and, if its entity is streamed, whether that entity has been sent completely. `isSent` stays `false` for a request
 * with a strict entity.
 * Only to be used within the stages of one connection, which all run in the same actor.
 *
 * @param closesConnection whether the request has a `Connection: close` header, so that no other request must follow
 */
@InternalApi
private[http] final class RequestEntityProgress(val closesConnection: Boolean) {
  var isSent: Boolean = false
}
