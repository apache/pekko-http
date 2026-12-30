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
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import RenderSupport._
import ResponseRenderingContext.CloseRequested
import pekko.http.impl.engine.server.{ ProtocolSwitchResponseHeader, WebSocketUpgradeResponseHeader }
import pekko.http.impl.util._
import pekko.http.scaladsl.model.HttpProtocols._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers._
import pekko.stream.scaladsl.{ Flow, Sink, Source }
import pekko.stream.stage._
import pekko.stream.{ Attributes, FlowShape, Inlet, Outlet, SubscriptionWithCancelException }
import pekko.util.{ ByteString, OptionVal }

/**
 * INTERNAL API
 */
@InternalApi
private[http] class HttpResponseRendererFactory(
    serverHeader: Option[headers.Server],
    responseHeaderSizeHint: Int,
    log: LoggingAdapter,
    dateHeaderRendering: DateHeaderRendering) {

  private val renderDefaultServerHeader: Rendering => Unit =
    serverHeader match {
      case Some(h) =>
        val bytes = (new ByteArrayRendering(128) ~~ h).get
        _ ~~ bytes
      case None => _ => ()
    }

  def renderer: Flow[ResponseRenderingContext, ResponseRenderingOutput, NotUsed] = Flow.fromGraph(HttpResponseRenderer)

  object HttpResponseRenderer extends GraphStage[FlowShape[ResponseRenderingContext, ResponseRenderingOutput]] {
    val in = Inlet[ResponseRenderingContext]("HttpResponseRenderer.in")
    val out = Outlet[ResponseRenderingOutput]("HttpResponseRenderer.out")
    val shape: FlowShape[ResponseRenderingContext, ResponseRenderingOutput] = FlowShape(in, out)

    def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler {
        var closeMode: CloseMode = DontClose // signals what to do after the current response
        def close: Boolean = closeMode != DontClose
        def closeIf(cond: Boolean): Unit = if (cond) closeMode = CloseConnection
        var transferSink: Option[SubSinkInlet[ByteString]] = None
        def transferring: Boolean = transferSink.isDefined

        override def onPush(): Unit =
          render(grab(in)) match {
            case Strict(outElement) =>
              push(out, outElement)
              if (close) completeAfterLastResponse()
            case HeadersAndStreamedEntity(headerData, outStream) =>
              try transfer(headerData, outStream)
              catch {
                case NonFatal(e) =>
                  log.error(e,
                    "Rendering of response failed because response entity stream materialization failed with '{}'. " +
                    "Sending out 500 response instead.",
                    e.getMessage)
                  push(out,
                    render(ResponseRenderingContext(HttpResponse(500,
                      entity = StatusCodes.InternalServerError.defaultMessage))).asInstanceOf[Strict].bytes)
                  if (close) completeAfterLastResponse()
              }
          }

        override def onUpstreamFinish(): Unit =
          if (transferring) closeMode = CloseConnection
          else completeStage()

        override def onUpstreamFailure(ex: Throwable): Unit = {
          // the application can tell from the cause that the connection failed before the entity was sent
          stopTransfer(ex)
          failStage(ex)
        }

        setHandler(in, this)

        /** The demand tells the controller that the response was sent. The cancellation can reach it much later. */
        def completeAfterLastResponse(): Unit = {
          tryPull(in)
          completeStage()
        }

        private val waitForDemandHandler = new OutHandler {
          def onPull(): Unit = if (!hasBeenPulled(in)) tryPull(in)
        }
        def stopTransfer(cause: Throwable): Unit = {
          setHandler(out, waitForDemandHandler)
          if (isAvailable(out) && !hasBeenPulled(in)) tryPull(in)
          transferSink.foreach(_.cancel(cause))
          transferSink = None
        }

        setHandler(out, waitForDemandHandler)
        def transfer(headerData: ByteString, outStream: Source[ByteString, Any]): Unit = {
          val sinkIn = new SubSinkInlet[ByteString]("RenderingSink")
          transferSink = Some(sinkIn)

          sinkIn.setHandler(new InHandler {
            override def onPush(): Unit = push(out, ResponseRenderingOutput.HttpData(sinkIn.grab()))
            override def onUpstreamFinish(): Unit =
              if (close) completeAfterLastResponse()
              else stopTransfer(SubscriptionWithCancelException.NoMoreElementsNeeded)
          })

          var headersSent = false
          def sendHeaders(): Unit = {
            push(out, ResponseRenderingOutput.HttpData(headerData))
            headersSent = true
          }
          setHandler(out,
            new OutHandler {
              override def onPull(): Unit =
                if (!headersSent) sendHeaders()
                else sinkIn.pull()
              override def onDownstreamFinish(cause: Throwable): Unit = {
                // completing the stage first would cancel the entity without the cause
                stopTransfer(cause)
                completeStage()
              }
            })

          try {
            outStream.runWith(sinkIn.sink)(interpreter.subFusingMaterializer)
            if (isAvailable(out)) sendHeaders()
          } catch {
            case NonFatal(e) =>
              // The error response is pushed next, so the next response must not be pulled before there is new demand.
              setHandler(out, waitForDemandHandler)
              sinkIn.cancel()
              transferSink = None
              throw e
          }
        }

        def render(ctx: ResponseRenderingContext): StrictOrStreamed = {
          val r = new ByteArrayRendering(responseHeaderSizeHint, log.warning)

          import ctx.response._
          val noEntity = entity.isKnownEmpty || ctx.requestMethod == HttpMethods.HEAD

          // RFC 9112 section 6.1 prohibits transfer coding on 1xx and 204 responses, even for HEAD.
          // Keep this change to bodyless responses. Simply removing the header from a custom status
          // that allows content would leave its body framing inconsistent. Other statuses are not
          // changed by this check.
          val omitTransferEncoding =
            noEntity && (status.intValue < 200 || status.intValue == StatusCodes.NoContent.intValue)

          def renderStatusLine(): Unit =
            protocol match {
              case `HTTP/1.1` => if (status eq StatusCodes.OK) r ~~ DefaultStatusLineBytes
                else r ~~ StatusLineStartBytes ~~ status ~~ CrLf
              case `HTTP/1.0` => r ~~ protocol ~~ ' ' ~~ status ~~ CrLf
              case other      => throw new IllegalStateException(s"Unexpected protocol '$other'")
            }

          def render(h: HttpHeader) = r ~~ h

          def isNonEmptyUpgradeAdvertisement(header: HttpHeader): Boolean =
            header match {
              case x: Upgrade   => x.protocols.nonEmpty
              case x: RawHeader => x.is("upgrade") && x.value.nonEmpty
              case _            => false
            }

          def mustRenderTransferEncodingChunkedHeader =
            !omitTransferEncoding && entity.isChunked &&
            (!entity.isKnownEmpty || ctx.requestMethod == HttpMethods.HEAD) &&
            (ctx.requestProtocol == `HTTP/1.1`)

          // RFC 9112 section 6.2 forbids Content-Length in a message with Transfer-Encoding, so a transfer coding
          // that the application adds to an entity with a known length takes the place of the length. HTTP/1.0
          // exchanges, which have no transfer codings, are not changed here.
          def transferCodingReplacesLength = protocol == `HTTP/1.1` && ctx.requestProtocol == `HTTP/1.1`

          // Whether the response has a body section (RFC 9112 section 6.3), which a HEAD request merely leaves out:
          // every response but a 2xx to CONNECT and those with a 1xx, 204 or 304 status code.
          def hasBodySection = {
            val code = status.intValue
            code >= 200 && code != StatusCodes.NoContent.intValue && code != StatusCodes.NotModified.intValue &&
            !(code < 300 && ctx.requestMethod == HttpMethods.CONNECT)
          }

          // RFC 9112 section 6.1 then needs chunked as the final transfer coding, unless the connection is closed
          // after the response. This applies to every response with a body section. A chunked entity that is known
          // to be empty is rendered without chunks otherwise, so it is included here.
          def chunkedReplacesLength =
            transferCodingReplacesLength && (!entity.isChunked || entity.isKnownEmpty) && !entity.isCloseDelimited &&
            hasBodySection

          // Returns whether a transfer coding was rendered that takes the place of the Content-Length.
          // `closeWithoutLength` asks to close after a body that is not framed by chunks, see
          // `closeInsteadOfContentLength`.
          def renderHeaders(headers: Seq[HttpHeader], alwaysClose: Boolean = false,
              closeWithoutLength: Boolean = false): Boolean = {
            var connHeader: Connection = null
            var serverSeen: Boolean = false
            var transferEncoding: `Transfer-Encoding` = null
            var dateSeen: Boolean = false
            var lastModified: DateTime = null
            var upgradeAdvertisementRendered: Boolean = false

            val it = headers.iterator
            while (it.hasNext)
              it.next() match {
                case x: Server =>
                  render(x)
                  serverSeen = true

                case x: Date =>
                  render(x)
                  dateSeen = true

                case x: `Last-Modified` =>
                  render(x)
                  if (lastModified eq null) lastModified = x.date

                case x: `Content-Length` =>
                  suppressionWarning(log, x,
                    "explicit `Content-Length` header is not allowed. Use the appropriate HttpEntity subtype.")

                case x: `Content-Type` =>
                  suppressionWarning(log, x,
                    "explicit `Content-Type` header is not allowed. Set `HttpResponse.entity.contentType` instead.")

                case x: `Transfer-Encoding` if omitTransferEncoding =>
                  suppressionWarning(log, x, "`Transfer-Encoding` is not allowed on a 1xx or 204 response.")

                case x: `Transfer-Encoding` =>
                  x.withChunkedPeeled match {
                    case None =>
                      suppressionWarning(log, x)
                    case Some(te) =>
                      // if the user applied some custom transfer-encoding we need to keep the header
                      transferEncoding = if (transferEncoding eq null) te else transferEncoding.append(te.encodings)
                  }

                case x: Connection =>
                  connHeader = HttpResponseRendererFactory.mergeConnectionHeaders(connHeader, x)

                case x: CustomHeader =>
                  if (x.renderInResponses) render(x)

                case x: RawHeader
                    if (x.is("content-type")) || (x.is("content-length")) || (x.is("transfer-encoding")) ||
                    (x.is("date")) || (x.is("server")) || (x.is("connection")) =>
                  suppressionWarning(log, x, "illegal RawHeader")

                case x
                    if !upgradeAdvertisementRendered && isNonEmptyUpgradeAdvertisement(x) &&
                    protocol == `HTTP/1.1` && ctx.requestProtocol == `HTTP/1.1` &&
                    status.intValue != StatusCodes.SwitchingProtocols.intValue =>
                  upgradeAdvertisementRendered = r.renderHeaderAndCheckWritten(x)

                case x =>
                  if (x.renderInResponses) render(x)
                  else log.warning("HTTP header '{}' is not allowed in responses", x)
              }

            // All Transfer-Encoding headers in one field, so that chunked is added once, as the final coding.
            val transferEncodingSeen = (transferEncoding ne null) &&
              r.renderHeaderAndCheckWritten(
                if (mustRenderTransferEncodingChunkedHeader || chunkedReplacesLength) transferEncoding.withChunked
                else transferEncoding)

            if (!serverSeen) renderDefaultServerHeader(r)
            if (!dateSeen) r ~~
            DateHeaderRendering.forLastModified(dateHeaderRendering, lastModified).renderHeaderBytes()

            // Do we close the connection after this response?
            closeIf {
              // if we are prohibited to keep-alive by the spec
              alwaysClose ||
              // chunks delimit the body as a length does, so only a body without both ends with the connection
              (closeWithoutLength && !(transferEncodingSeen && chunkedReplacesLength)) ||
              HttpResponseRendererFactory.closeRequested(ctx, connHeader)
            }

            // Do we render an explicit Connection header?
            val renderConnectionHeader =
              protocol == `HTTP/1.0` &&
              (!close || ctx.closeRequested == CloseRequested.RequestExplicitlyAskedForClosing) ||
              protocol == `HTTP/1.1` && close ||
              close != ctx.closeRequested.shouldClose || // if we override an implicit HTTP/1.0 close
              protocol != ctx.requestProtocol // if we reply with a mismatching protocol (let's be very explicit in this case)

            if (renderConnectionHeader) {
              r ~~ Connection ~~ (if (close) CloseBytes else KeepAliveBytes)
              // RFC 9110 section 7.8 requires the upgrade option alongside a sent Upgrade field.
              if (close && upgradeAdvertisementRendered && (connHeader ne null) && connHeader.hasUpgrade)
                r ~~ ", upgrade"
              r ~~ CrLf
            } else if (connHeader != null && connHeader.hasUpgrade) {
              r ~~ connHeader
              HttpHeader.fastFind(classOf[ProtocolSwitchResponseHeader], headers) match {
                case OptionVal.Some(header) => closeMode = SwitchToOtherProtocol(header.handlerFor(ctx.response))
                case _                      => // nothing to do here...
              }
            }
            if (mustRenderTransferEncodingChunkedHeader && !transferEncodingSeen)
              r ~~ `Transfer-Encoding` ~~ ChunkedBytes ~~ CrLf

            transferEncodingSeen && transferCodingReplacesLength
          }

          // RFC 9112 section 6.3 rule 1 exempts responses to HEAD requests from body framing, so a Content-Length
          // is pure metadata there and cannot desync the connection. Only render a length the application actually
          // declared: a zero length nearly always means that there was no body to hand over rather than that the
          // resource is empty, and our own client only honours a HEAD Content-Length when it is greater than zero
          // (see HttpResponseParser).
          def renderContentLengthHeader(contentLength: Long) =
            if (ctx.requestMethod.contentLengthAllowed(status) &&
              (contentLength > 0 || ctx.requestMethod != HttpMethods.HEAD) &&
              !omitContentLengthForStatus)
              r ~~ ContentLengthBytes ~~ contentLength ~~ CrLf
            else r

          // A method can forbid Content-Length for a response that still has a body section (RFC 9112 section 6.3),
          // which is every response but the ones to HEAD, a 2xx to CONNECT and those with a 1xx, 204 or 304 status
          // code. Without a length the body, even an empty one, ends where the connection ends, so the connection
          // has to be closed after it, unless a transfer coding of the application has it framed by chunks.
          def closeInsteadOfContentLength: Boolean =
            !ctx.requestMethod.contentLengthAllowed(status) && ctx.requestMethod != HttpMethods.HEAD && hasBodySection

          // RFC 9110 section 8.6 forbids Content-Length on a 1xx or 204 response even when the method allows it. On a
          // 304 the field states the length of the selected representation, which an empty entity does not know, so
          // only the zero that such an entity would add is left out there.
          def omitContentLengthForStatus: Boolean = {
            val code = status.intValue
            if (code == StatusCodes.NotModified.intValue) entity.isKnownEmpty
            else noEntity && (code < 200 || code == StatusCodes.NoContent.intValue)
          }

          def headersAndEntity(entityBytes: => Source[ByteString, Any]): StrictOrStreamed =
            if (noEntity) {
              entityBytes.runWith(Sink.cancelled)(subFusingMaterializer)
              Strict(ResponseRenderingOutput.HttpData(r.asByteString))
            } else {
              HeadersAndStreamedEntity(
                r.asByteString,
                entityBytes)
            }

          // frames an entity with a known length, or one known to be empty, by chunks, see `chunkedReplacesLength`
          def headersAndChunkedEntity(entityBytes: Source[ByteString, Any]): StrictOrStreamed =
            if (ctx.requestMethod == HttpMethods.HEAD) headersAndEntity(entityBytes)
            else
              // also for an empty entity, which is then the last chunk alone
              HeadersAndStreamedEntity(
                r.asByteString,
                HttpEntity.Chunked.fromData(entity.contentType, entityBytes).chunks.via(ChunkTransformer.flow))

          @tailrec def completeResponseRendering(entity: ResponseEntity): StrictOrStreamed =
            entity match {
              case HttpEntity.Strict(_, data) =>
                val headersToRender =
                  if (status.intValue == StatusCodes.SwitchingProtocols.intValue)
                    HttpHeader.fastFind(classOf[WebSocketUpgradeResponseHeader], headers) match {
                      case OptionVal.Some(webSocket) => webSocket.headersWithGeneratedAccept(headers)
                      case _                         => headers
                    }
                  else headers
                val transferCoded = renderHeaders(headersToRender, closeWithoutLength = closeInsteadOfContentLength)
                renderEntityContentType(r, entity)
                (if (transferCoded) r else renderContentLengthHeader(data.length)) ~~ CrLf

                if (transferCoded && chunkedReplacesLength && ctx.requestMethod != HttpMethods.HEAD)
                  headersAndChunkedEntity(Source.single(data))
                else {
                  val finalBytes = {
                    if (!noEntity)
                      if (data.size < r.remainingCapacity) (r ~~ data).asByteString
                      else r.asByteString ++ data
                    else
                      r.asByteString
                  }

                  Strict {
                    closeMode match {
                      case SwitchToOtherProtocol(handler) =>
                        ResponseRenderingOutput.SwitchToOtherProtocol(finalBytes, handler)
                      case _ => ResponseRenderingOutput.HttpData(finalBytes)
                    }
                  }
                }

              case HttpEntity.Default(_, contentLength, data) =>
                val transferCoded = renderHeaders(headers, closeWithoutLength = closeInsteadOfContentLength)
                renderEntityContentType(r, entity)
                (if (transferCoded) r else renderContentLengthHeader(contentLength)) ~~ CrLf
                val checked = data.via(CheckContentLengthTransformer.flow(contentLength))
                if (transferCoded && chunkedReplacesLength) headersAndChunkedEntity(checked)
                else headersAndEntity(checked)

              case HttpEntity.CloseDelimited(_, data) =>
                renderHeaders(headers, alwaysClose = ctx.requestMethod != HttpMethods.HEAD)
                renderEntityContentType(r, entity) ~~ CrLf
                headersAndEntity(data)

              case HttpEntity.Chunked(contentType, chunks) =>
                if (ctx.requestProtocol == `HTTP/1.0`)
                  completeResponseRendering(HttpEntity.CloseDelimited(contentType, chunks.map(_.data)))
                else {
                  val transferCoded = renderHeaders(headers)
                  renderEntityContentType(r, entity) ~~ CrLf
                  // only for an entity that is known to be empty, which otherwise gets no chunk at all
                  if (transferCoded && chunkedReplacesLength) headersAndChunkedEntity(Source.empty)
                  else headersAndEntity(chunks.via(ChunkTransformer.flow))
                }
            }

          renderStatusLine()
          completeResponseRendering(entity)
        }
      }

    sealed trait StrictOrStreamed
    case class Strict(bytes: ResponseRenderingOutput) extends StrictOrStreamed
    case class HeadersAndStreamedEntity(headerBytes: ByteString, remainingData: Source[ByteString, Any])
        extends StrictOrStreamed
  }

  sealed trait CloseMode
  case object DontClose extends CloseMode
  case object CloseConnection extends CloseMode
  case class SwitchToOtherProtocol(handler: Flow[ByteString, ByteString, Any]) extends CloseMode
}

/**
 * INTERNAL API
 */
@InternalApi
private[http] object HttpResponseRendererFactory {

  /**
   * Whether the renderer closes the connection after the given response, as far as the request, the entity type and the
   * `Connection` headers tell. A custom method that forbids `Content-Length` can lead to a close that is not seen here.
   */
  def closesConnection(ctx: ResponseRenderingContext): Boolean = {
    val entity = ctx.response.entity
    // HTTP/1.0 has no chunks, so there the end of the connection delimits a chunked entity as well
    val closeDelimited = entity.isCloseDelimited || (entity.isChunked && ctx.requestProtocol == `HTTP/1.0`)

    ctx.closeRequested.wasForced || (closeDelimited && ctx.requestMethod != HttpMethods.HEAD) || {
      var connHeader: Connection = null
      val headers = ctx.response.headers.iterator
      while (headers.hasNext) headers.next() match {
        case x: Connection => connHeader = mergeConnectionHeaders(connHeader, x)
        case _             =>
      }
      closeRequested(ctx, connHeader)
    }
  }

  private def mergeConnectionHeaders(seen: Connection, next: Connection): Connection =
    if (seen eq null) next else Connection(next.tokens ++ seen.tokens)

  /** Whether the request or the `Connection` header of the response, `null` if there is none, asks for a close. */
  private def closeRequested(ctx: ResponseRenderingContext, connHeader: Connection): Boolean =
    // an explicit client close or a forced close from the controller cannot be overridden
    ctx.closeRequested.wasForced ||
    // an implicit HTTP/1.0 close can still be overridden
    (ctx.closeRequested.shouldClose && ((connHeader eq null) || !connHeader.hasKeepAlive)) ||
    // if the application wants to close explicitly
    (ctx.response.protocol match {
      case `HTTP/1.0` =>
        if (connHeader eq null) ctx.requestProtocol == `HTTP/1.1` else !connHeader.hasKeepAlive
      case _ => (connHeader ne null) && connHeader.hasClose
    })
}

/**
 * INTERNAL API
 */
@InternalApi
private[http] final case class ResponseRenderingContext(
    response: HttpResponse,
    requestMethod: HttpMethod = HttpMethods.GET,
    requestProtocol: HttpProtocol = HttpProtocols.`HTTP/1.1`,
    closeRequested: CloseRequested = CloseRequested.Unspecified)

/**
 * INTERNAL API
 */
@InternalApi
private[http] object ResponseRenderingContext {
  sealed trait CloseRequested {
    def shouldClose: Boolean
    def wasForced: Boolean
  }
  object CloseRequested {
    case object Unspecified extends CloseRequested {
      override def shouldClose: Boolean = false
      override def wasForced: Boolean = false
    }
    case object RequestAskedForClosing extends CloseRequested {
      override def shouldClose: Boolean = true
      override def wasForced: Boolean = false
    }
    case object RequestExplicitlyAskedForClosing extends CloseRequested {
      override def shouldClose: Boolean = true
      override def wasForced: Boolean = true
    }
    case object ForceClose extends CloseRequested {
      override def shouldClose: Boolean = true
      override def wasForced: Boolean = true
    }
  }
}

/** INTERNAL API */
@InternalApi
private[http] sealed trait ResponseRenderingOutput

/** INTERNAL API */
@InternalApi
private[http] object ResponseRenderingOutput {
  private[http] case class HttpData(bytes: ByteString) extends ResponseRenderingOutput
  private[http] case class SwitchToOtherProtocol(httpResponseBytes: ByteString,
      newHandler: Flow[ByteString, ByteString, Any]) extends ResponseRenderingOutput
}
