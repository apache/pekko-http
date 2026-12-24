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

import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.duration.{ Duration, FiniteDuration }
import scala.concurrent.{ ExecutionContext, Future }
import scala.util.Success
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.impl.engine.http2.FrameEvent._
import pekko.http.impl.engine.http2.client.ResponseParsing
import pekko.http.impl.engine.http2.framing.{ FrameRenderer, Http2FrameParsing }
import pekko.http.impl.engine.http2.hpack.{ HeaderCompression, HeaderDecompression }
import pekko.http.impl.engine.parsing.HttpHeaderParser
import pekko.http.impl.engine.rendering.DateHeaderRendering
import pekko.http.impl.engine.server.ServerTerminator
import pekko.http.impl.engine.{ HttpConnectionIdleTimeoutBidi, HttpIdleTimeoutException }
import pekko.http.impl.util.LogByteStringTools.logTLSBidiBySetting
import pekko.http.impl.util.StreamUtils
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.settings.Http2CommonSettings.HpackPolicyOptions
import pekko.http.scaladsl.settings.{
  ClientConnectionSettings,
  Http2ClientSettings,
  Http2ServerSettings,
  ParserSettings,
  ServerSettings
}
import pekko.stream.TLSProtocol._
import pekko.stream.scaladsl.{ BidiFlow, Flow, Keep, Source }
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }
import pekko.stream.{
  Attributes,
  BidiShape,
  FlowShape,
  Graph,
  Inlet,
  Outlet,
  RateExceededException,
  StreamTcpException,
  ThrottleMode
}
import pekko.util.Helpers.toRootLowerCase
import pekko.util.{ ByteString, OptionVal }

/** INTERNAL API: Output of the opt-in client demultiplexer. */
@InternalApi
private[http2] sealed trait Http2IncomingStreamEvent {
  def streamId: Int
}

/** INTERNAL API */
@InternalApi
private[http2] sealed trait Http2ClientStreamFailure extends Http2IncomingStreamEvent {
  def cause: Throwable
  def correlationAttributes: Map[AttributeKey[?], ?]
}

@InternalApi
private[http2] final case class Http2PeerReset(
    streamId: Int,
    cause: pekko.http.scaladsl.model.http2.PeerClosedStreamException,
    correlationAttributes: Map[AttributeKey[?], ?]) extends Http2ClientStreamFailure

/** INTERNAL API */
@InternalApi
private[http2] final case class Http2LocalUploadFailure(
    streamId: Int,
    cause: Throwable,
    correlationAttributes: Map[AttributeKey[?], ?]) extends Http2ClientStreamFailure

/** INTERNAL API */
@InternalApi
private[http2] final case class Http2LocalReset(
    streamId: Int,
    cause: pekko.http.scaladsl.model.http2.LocallyResetStreamException,
    correlationAttributes: Map[AttributeKey[?], ?]) extends Http2ClientStreamFailure

/** INTERNAL API */
@InternalApi
private[http2] final case class Http2RetiredRequest(
    streamId: Int,
    cause: Throwable,
    correlationAttributes: Map[AttributeKey[?], ?]) extends Http2ClientStreamFailure

/** INTERNAL API */
@InternalApi
private[http2] trait ClientResponseBodyRecipient {
  def onBodyNotExposed(): Unit
}

/** INTERNAL API */
@InternalApi
private[http2] final class Http2ClientResponseSubStream(
    headers: ParsedHeadersFrame,
    streamData: Right[ByteString, Source[Any, Any]],
    attributes: Map[AttributeKey[?], ?],
    val bodyRecipient: ClientResponseBodyRecipient)
    extends Http2SubStream(headers, OptionVal.None, streamData, attributes)

/**
 * Represents one direction of an Http2 substream.
 */
@InternalApi
private[http2] case class Http2SubStream(
    initialHeaders: ParsedHeadersFrame,
    // outgoing response trailing headers can either be passed in eagerly via an attribute
    // or streaming as the LastChunk of a chunked data stream
    trailingHeaders: OptionVal[ParsedHeadersFrame],
    data: Either[ByteString, Source[Any /* ByteString | HttpEntity.ChunkStreamPart */, Any]],
    correlationAttributes: Map[AttributeKey[?], ?],
    private val requestTrailers: OptionVal[IncomingRequestTrailers] = OptionVal.None)
    extends Http2IncomingStreamEvent {
  def streamId: Int = initialHeaders.streamId
  def hasEntity: Boolean = !initialHeaders.endStream

  def withCorrelationAttributes(newAttributes: Map[AttributeKey[?], ?]): Http2SubStream =
    copy(correlationAttributes = newAttributes)

  /**
   * Returns a copy that carries no data and ends the stream with its initial headers. The header pairs are kept as
   * they are, so that a response keeps advertising the `content-length` the peer would have received otherwise.
   *
   * Used for responses to HEAD requests, which must not carry content (RFC 9110 section 9.3.2). The caller is
   * responsible for cancelling `data` if it is a stream.
   */
  def withoutData: Http2SubStream =
    copy(
      initialHeaders = initialHeaders.copy(endStream = true),
      trailingHeaders = OptionVal.None,
      data = Left(ByteString.empty),
      requestTrailers = OptionVal.None)

  /**
   * Create the request entity (when we're the server) or response entity (when we're the client) for this substream
   */
  def createEntity(contentLength: Long, contentTypeOption: OptionVal[ContentType]): RequestEntity =
    createEntity(contentTypeOption, knownEmpty = contentLength == 0)

  /**
   * Like [[createEntity]], but with the `max-content-length` of the parser settings attached to an entity whose
   * message declared a `content-length` (`contentLength` is -1 if it did not).
   *
   * The limit is attached the way the HTTP/1.1 engines attach it: it is only checked once the entity data is read,
   * and the application can still replace it with `withSizeLimit` or `withoutSizeLimit` before that. An entity
   * without a declared length is left alone. Such a message is an open-ended stream more often than not over
   * HTTP/2 - a gRPC call, for one - and a default limit on the total of its bytes would end it at some point.
   *
   * With `contentLengthEnforced` the caller states that the DATA of the stream cannot add up to more than
   * `contentLength`, which the stream handling makes sure of for a request and for a response other than one to HEAD. The declared length is then checked
   * against the limit when the entity data is first read, as for an HTTP/1.1 entity with a `Content-Length`,
   * rather than after the limit's worth of data has been passed on.
   */
  def createEntity(
      contentLength: Long,
      contentTypeOption: OptionVal[ContentType],
      maxContentLength: Long,
      contentLengthEnforced: Boolean): RequestEntity =
    if (contentLength < 0) createEntity(contentLength, contentTypeOption)
    else
      createEntity(contentLength, contentTypeOption) match {
        case chunked: HttpEntity.Chunked if contentLengthEnforced =>
          HttpEntity.limitChunkedWithContentLength(chunked, maxContentLength, contentLength)
        case entity => entity.withSizeLimit(maxContentLength)
      }

  def createResponseEntityWithTrailers(contentTypeOption: OptionVal[ContentType]): ResponseEntity =
    createEntity(contentTypeOption, knownEmpty = false)

  private def createEntity(contentTypeOption: OptionVal[ContentType], knownEmpty: Boolean): RequestEntity = {
    def contentType: ContentType = contentTypeOption.getOrElse(ContentTypes.`application/octet-stream`)

    data match {
      case Right(data) =>
        if (data == Source.empty || knownEmpty || !hasEntity) {
          if (contentTypeOption.isEmpty) HttpEntity.Empty
          else HttpEntity.Strict(contentType, ByteString.empty)
        } else {
          val chunkSource = requestTrailers match {
            case OptionVal.Some(trailers) => data.via(new Http2SubStream.RequestChunks(trailers))
            case OptionVal.None           => data.map(Http2SubStream.toChunkStreamPart)
          }
          HttpEntity.Chunked(contentType, chunkSource)
        }
      case Left(dataBytes) =>
        if (dataBytes.isEmpty && contentTypeOption.isEmpty) HttpEntity.Empty
        else HttpEntity.Strict(contentType, dataBytes)
    }
  }
}
@InternalApi
private[http2] object Http2SubStream {
  private def toChunkStreamPart(value: Any): HttpEntity.ChunkStreamPart = value match {
    case b: ByteString                 => HttpEntity.Chunk(b)
    case p: HttpEntity.ChunkStreamPart => p
    case x                             => throw new IllegalStateException(s"Only ByteString or ChunkStreamPart expected but got $x")
  }

  private final class RequestChunks(trailers: IncomingRequestTrailers)
      extends GraphStage[FlowShape[Any, HttpEntity.ChunkStreamPart]] {
    private val in = Inlet[Any]("Http2RequestChunks.in")
    private val out = Outlet[HttpEntity.ChunkStreamPart]("Http2RequestChunks.out")
    override val shape: FlowShape[Any, HttpEntity.ChunkStreamPart] = FlowShape(in, out)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler {
        override def onPull(): Unit = pull(in)
        override def onPush(): Unit = push(out, toChunkStreamPart(grab(in)))
        override def onUpstreamFinish(): Unit =
          trailers.takeLastChunk() match {
            case OptionVal.Some(chunk) => emit(out, chunk, () => completeStage())
            case OptionVal.None        => completeStage()
          }

        override def onDownstreamFinish(cause: Throwable): Unit = {
          trailers.abandon()
          super.onDownstreamFinish(cause)
        }

        setHandlers(in, out, this)
      }
  }

  def apply(entity: HttpEntity, headers: ParsedHeadersFrame, trailingHeaders: OptionVal[ParsedHeadersFrame],
      correlationAttributes: Map[AttributeKey[?], ?]): Http2SubStream = {
    val data =
      entity match {
        case HttpEntity.Chunked(_, chunks) => Right(chunks)
        case HttpEntity.Strict(_, data)    => Left(data)
        case x                             => Right(x.dataBytes)
      }
    Http2SubStream(headers, trailingHeaders, data, correlationAttributes)
  }
}

/** INTERNAL API: Detached terminal metadata that does not keep the connection stage alive. */
@InternalApi
private[http2] final class IncomingRequestTrailers extends AtomicReference[Seq[(String, AnyRef)]](Nil) {
  // Only the demux writes pending. The atomic slot is empty (Nil), published, or closed (null).
  private var pending: Seq[(String, AnyRef)] = Nil

  // The receive state has already validated the decoded trailer section.
  def record(fields: Seq[(String, AnyRef)]): Unit =
    pending = fields

  def discardPending(): Unit = pending = Nil

  // Do not publish until the raw body is about to complete normally.
  def publish(): Unit = {
    val fields = pending
    pending = Nil
    if (fields.nonEmpty) {
      val _ = compareAndSet(Nil, fields) // The application can have abandoned its chunk stream already.
    }
  }

  def abandon(): Unit = set(null)

  def takeLastChunk(): OptionVal[HttpEntity.LastChunk] = {
    val received = getAndSet(null)
    if ((received eq null) || received.isEmpty) OptionVal.None
    else {
      val trailers = received.collect {
        case (name, header: HttpHeader) if exposeAsRequestTrailer(name) => header
      }
      if (trailers.isEmpty) OptionVal.None
      else OptionVal.Some(HttpEntity.LastChunk(trailer = trailers))
    }
  }

  // RFC 9110 section 6.5.1: do not expose these known request controls as trailer metadata.
  // Match the normalized received name for both modeled and raw fields, independently of the transport checks.
  // This is not a registry of eligible names: extensions and digests are preserved.
  private def exposeAsRequestTrailer(name: String): Boolean = name match {
    case "content-length" | "content-type" | "content-encoding" | "content-range" | "content-location"   => false
    case "te" | "trailer" | "host" | "forwarded" | "max-forwards" | "expect" | "range"                   => false
    case "x-forwarded-for" | "x-forwarded-host" | "x-forwarded-proto" | "x-forwarded-port" | "x-real-ip" => false
    case "authorization" | "proxy-authorization" | "cookie" | "origin"                                   => false
    case "accept" | "accept-charset" | "accept-encoding" | "accept-language"                             => false
    case "cache-control" | "pragma"                                                                      => false
    case "if-match" | "if-none-match" | "if-modified-since" | "if-unmodified-since" | "if-range"         => false
    case _                                                                                               => true
  }
}

/** INTERNAL API */
@InternalApi
private[http] object Http2Blueprint {

  def serverStackTls(settings: ServerSettings, log: LoggingAdapter, telemetry: TelemetrySpi,
      dateHeaderRendering: DateHeaderRendering)
      : BidiFlow[HttpResponse, SslTlsOutbound, SslTlsInbound, HttpRequest, ServerTerminator] =
    serverStack(settings, log, telemetry = telemetry, dateHeaderRendering = dateHeaderRendering).atop(
      unwrapTls).atop(
      logTLSBidiBySetting("server-plain-text", settings.logUnencryptedNetworkBytes))

  // format: OFF
  def serverStack(
      settings: ServerSettings,
      log: LoggingAdapter,
      initialDemuxerSettings: Seq[Setting] = Nil,
      upgraded: Boolean = false,
      telemetry: TelemetrySpi,
    dateHeaderRendering: DateHeaderRendering,
      upgradedFromHead: Boolean = false): BidiFlow[HttpResponse, ByteString, ByteString, HttpRequest, ServerTerminator] = {
    val masterHttpHeaderParser = HttpHeaderParser(settings.parserSettings, log) // FIXME: reuse for framing
    
    val initialFlow = (telemetry.serverConnection atop
      httpLayer(settings, log, dateHeaderRendering))
      .atopKeepRight(serverDemux(settings.http2Settings, initialDemuxerSettings, upgraded,
        Some((settings, masterHttpHeaderParser)), upgradedFromHead)) atop
      FrameLogger.logFramesIfEnabled(settings.http2Settings.logFrames) atop // enable for debugging
      hpackCoding(masterHttpHeaderParser, settings.parserSettings, settings.http2Settings.maxHeaderListSize,
        settings.http2Settings.hpackPolicyOptions, acceptUnregisteredRequestMethods = true,
        initialRemoteSettings = initialDemuxerSettings)

    val http2Settings = settings.http2Settings
    val frameTypesForThrottle = getFrameTypesForThrottle(http2Settings.frameTypeThrottleFrameTypes)
    
    val flowWithPossibleThrottle = if (frameTypesForThrottle.nonEmpty) {
      (initialFlow atop frameTypeThrottle(frameTypesForThrottle, http2Settings.frameTypeThrottleCost,
        http2Settings.frameTypeThrottleInterval, http2Settings.frameTypeThrottleBurst))
        .atopKeepLeft(framing(log, http2Settings.maxFrameSize))
    } else initialFlow atop framing(log, http2Settings.maxFrameSize)

    flowWithPossibleThrottle atop
      errorHandling(log) atop
      idleTimeoutIfConfigured(settings.idleTimeout)
  }

  // LogByteStringTools.logToStringBidi("framing") atop // enable for debugging
  // format: ON

  def clientStack(settings: ClientConnectionSettings, log: LoggingAdapter, telemetry: TelemetrySpi)
      : BidiFlow[HttpRequest, ByteString, ByteString, HttpResponse, NotUsed] =
    clientStack(settings, log, telemetry, "", Uri.Authority.Empty)

  /**
   * @param connectionScheme    the ':scheme' rendered for a request whose URI has none
   * @param connectionAuthority the ':authority' rendered for a request whose URI and `Host` header have none
   */
  def clientStack(settings: ClientConnectionSettings, log: LoggingAdapter, telemetry: TelemetrySpi,
      connectionScheme: String, connectionAuthority: Uri.Authority)
      : BidiFlow[HttpRequest, ByteString, ByteString, HttpResponse, NotUsed] = {
    // This is master header parser, every other usage should do .createShallowCopy()
    // HttpHeaderParser is not thread safe and should not be called concurrently,
    // the internal trie, however, has built-in protection and will do copy-on-write
    val masterHttpHeaderParser = HttpHeaderParser(settings.parserSettings, log)
    telemetry.client.atop(
      httpLayerClient(masterHttpHeaderParser, settings, log, connectionScheme, connectionAuthority)).atop(
      clientDemux(settings, masterHttpHeaderParser)).atop(
      clientWireStack(masterHttpHeaderParser, settings, log))
  }

  /** INTERNAL API */
  @InternalApi
  private[http2] final case class ClientFailure(cause: Throwable, correlationAttributes: Map[AttributeKey[?], ?])
  private[http2] type ClientResult = Either[ClientFailure, HttpResponse]

  private[http2] def clientResultStack(settings: ClientConnectionSettings, log: LoggingAdapter,
      connectionScheme: String, connectionAuthority: Uri.Authority)
      : BidiFlow[HttpRequest, ByteString, ByteString, ClientResult, NotUsed] = {
    val masterHttpHeaderParser = HttpHeaderParser(settings.parserSettings, log)
    val parsed = StreamUtils.statefulAttrsMap[Http2IncomingStreamEvent, ClientResult] { attrs =>
      val parseResponse = clientResponseParsing(masterHttpHeaderParser, settings, attrs)
      (event: Http2IncomingStreamEvent) =>
        event match {
          case substream: Http2SubStream         => Right(parseResponse(substream))
          case failure: Http2ClientStreamFailure => Left(ClientFailure(failure.cause, failure.correlationAttributes))
        }
    }.filterNot {
      case Right(response) => Http2ResponseStatus.isInformational(response.status.intValue)
      case Left(_)         => false
    }
    BidiFlow.fromFlows(
      clientRequestRendering(settings, log, connectionScheme, connectionAuthority),
      parsed).atop(clientResultDemux(settings, masterHttpHeaderParser)).atop(
      clientWireStack(masterHttpHeaderParser, settings, log))
  }

  private def clientWireStack(masterHttpHeaderParser: HttpHeaderParser, settings: ClientConnectionSettings,
      log: LoggingAdapter): BidiFlow[FrameEvent, ByteString, ByteString, FrameEvent, NotUsed] = {
    val http2Settings = settings.http2Settings
    val frameTypesForThrottle = getFrameTypesForThrottle(http2Settings.frameTypeThrottleFrameTypes)
    val possibleThrottle =
      if (frameTypesForThrottle.nonEmpty)
        frameTypeThrottle(frameTypesForThrottle, http2Settings.frameTypeThrottleCost,
          http2Settings.frameTypeThrottleInterval, http2Settings.frameTypeThrottleBurst)
      else BidiFlow.identity[FrameEvent, FrameEvent]
    FrameLogger.logFramesIfEnabled(http2Settings.logFrames).atop( // enable for debugging
      hpackCoding(masterHttpHeaderParser, settings.parserSettings, http2Settings.maxHeaderListSize,
        http2Settings.hpackPolicyOptions)).atop(
      possibleThrottle).atop(
      framingClient(log, http2Settings.maxFrameSize)).atop(
      errorHandling(log)).atop(
      idleTimeoutIfConfigured(settings.idleTimeout))
  }

  def httpLayerClient(masterHttpHeaderParser: HttpHeaderParser, settings: ClientConnectionSettings, log: LoggingAdapter)
      : BidiFlow[HttpRequest, Http2SubStream, Http2SubStream, HttpResponse, NotUsed] =
    httpLayerClient(masterHttpHeaderParser, settings, log, "", Uri.Authority.Empty)

  def httpLayerClient(masterHttpHeaderParser: HttpHeaderParser, settings: ClientConnectionSettings, log: LoggingAdapter,
      connectionScheme: String, connectionAuthority: Uri.Authority)
      : BidiFlow[HttpRequest, Http2SubStream, Http2SubStream, HttpResponse, NotUsed] =
    BidiFlow.fromFlows(
      clientRequestRendering(settings, log, connectionScheme, connectionAuthority),
      StreamUtils.statefulAttrsMap[Http2SubStream, HttpResponse](
        clientResponseParsing(masterHttpHeaderParser, settings, _))
        .filterNot(response => Http2ResponseStatus.isInformational(response.status.intValue)))

  private def clientResponseParsing(masterHttpHeaderParser: HttpHeaderParser, settings: ClientConnectionSettings,
      attrs: Attributes): Http2SubStream => HttpResponse = {
    val parseResponse = ResponseParsing.parseResponse(
      masterHttpHeaderParser.createShallowCopy(),
      settings.parserSettings,
      attrs,
      settings.http2Settings.exposeZeroLengthResponseTrailers)
    substream => {
      val response = parseResponse(substream)
      substream match {
        // The parser, not the wire state, knows whether it used the transport-owned source.
        case streamed: Http2ClientResponseSubStream if response.entity.isStrict =>
          streamed.bodyRecipient.onBodyNotExposed()
        case _ =>
      }
      response
    }
  }

  private def clientRequestRendering(settings: ClientConnectionSettings, log: LoggingAdapter,
      connectionScheme: String, connectionAuthority: Uri.Authority): Flow[HttpRequest, Http2SubStream, NotUsed] = {
    Flow.fromGraph(new ClientRequestRendering(settings, log, connectionScheme, connectionAuthority))
  }

  def idleTimeoutIfConfigured(timeout: Duration): BidiFlow[ByteString, ByteString, ByteString, ByteString, NotUsed] =
    timeout match {
      case f: FiniteDuration => HttpConnectionIdleTimeoutBidi(f, None)
      case _                 => BidiFlow.identity[ByteString, ByteString]
    }

  def errorHandling(log: LoggingAdapter): BidiFlow[ByteString, ByteString, ByteString, ByteString, NotUsed] =
    BidiFlow.fromFlows(
      StreamUtils.encodeErrorAndComplete {
        case ex: Http2Compliance.Http2ProtocolException =>
          // protocol errors are most likely provoked by peer, so we don't log them noisily
          log.debug(
            "HTTP2 connection failed with error [{}]. Sending {} and closing connection.",
            ex.getMessage, ex.errorCode)
          val debug = ex match {
            case _: Http2Compliance.Http2ConnectionErrorException if ex.getMessage ne null => ByteString(ex.getMessage)
            case _                                                                         => ByteString.empty
          }
          FrameRenderer.render(GoAwayFrame(ex.lastStreamId, ex.errorCode, debug))
        case ex: StreamTcpException       => throw ex // TCP connection is probably broken: just forward exception
        case ex: HttpIdleTimeoutException =>
          // idle timeout stage is propagating this error but since it is already coming back we just propagate without logging
          throw ex
        case NonFatal(ex) =>
          log.error(
            "HTTP2 connection failed with error [{}]. Sending INTERNAL_ERROR and closing connection.",
            ex.getMessage)
          FrameRenderer.render(GoAwayFrame(0, Http2Protocol.ErrorCode.INTERNAL_ERROR))
      },
      Flow[ByteString])

  def framing(log: LoggingAdapter, maxFrameSize: Int)
      : BidiFlow[FrameEvent, ByteString, ByteString, FrameEvent, NotUsed] =
    BidiFlow.fromFlows(
      Flow[FrameEvent].map(FrameRenderer.render),
      Flow[ByteString].via(new Http2FrameParsing(shouldReadPreface = true, log, maxFrameSize,
        requireInitialSettings = true)))

  def framingClient(log: LoggingAdapter,
      maxFrameSize: Int): BidiFlow[FrameEvent, ByteString, ByteString, FrameEvent, NotUsed] =
    BidiFlow.fromFlows(
      Flow[FrameEvent].map(FrameRenderer.render).prepend(Source.single(Http2Protocol.ClientConnectionPreface)),
      Flow[ByteString].via(new Http2FrameParsing(shouldReadPreface = false, log, maxFrameSize,
        requireInitialSettings = true)))

  /**
   * Fails the connection when incoming frames of the throttled types exceed the configured rate.
   *
   * Exceeding the throttle is provoked by the peer, so it is reported as a protocol error with ENHANCE_YOUR_CALM
   * (RFC 9113, section 7: "the endpoint detected that its peer is exhibiting a behavior that might be generating
   * excessive load"), which [[errorHandling]] logs at DEBUG level, rather than as an internal error.
   */
  private def frameTypeThrottle(frameTypesForThrottle: Set[String], cost: Int, interval: FiniteDuration,
      burst: Int): BidiFlow[FrameEvent, FrameEvent, FrameEvent, FrameEvent, NotUsed] =
    BidiFlow.fromFlows(
      Flow[FrameEvent],
      Flow[FrameEvent]
        .throttle(cost, interval, burst, frameCost(frameTypesForThrottle, _), ThrottleMode.Enforcing)
        .mapError {
          case _: RateExceededException =>
            new Http2Compliance.Http2ProtocolException(Http2Protocol.ErrorCode.ENHANCE_YOUR_CALM,
              s"Peer exceeded the configured frame-type-throttle rate of $cost per $interval (burst $burst) " +
              s"for frame types ${frameTypesForThrottle.mkString(", ")}")
        })

  private def getFrameTypesForThrottle(frameTypeAliases: Set[String]): Set[String] =
    frameTypeAliases.flatMap(frameTypeAliasToFrameTypeName)

  /**
   * Not a real `frameTypeName`, so it never matches one directly: [[frameCost]] uses this alias to count DATA
   * frames with no application data, with or without padding.
   *
   * This frame count is independent of flow control: the Pad Length and Padding fields, when present, still
   * consume flow-control window space. This alias excludes frames with application data to avoid throttling their
   * throughput by frame count.
   */
  private[http2] val EmptyDataFrameThrottleName = "EmptyDataFrame"

  /**
   * As [[EmptyDataFrameThrottleName]], but only for the empty DATA frames that do not carry END_STREAM. An empty
   * DATA frame with END_STREAM is how a client closes a request body whose length it did not know up front, so it is
   * both legitimate and self-limiting: one per stream, after which the stream is half-closed. An empty DATA frame
   * that does not end its stream is allowed by HTTP/2 but carries nothing and closes nothing, so a well-behaved peer
   * sends few if any, which is why this is the alias that is throttled by default (see CVE-2019-9518).
   */
  private[http2] val EmptyDataFrameNoEndStreamThrottleName = "EmptyDataFrameNoEndStream"

  private[http2] def frameCost(frameTypesForThrottle: Set[String], event: FrameEvent): Int =
    if (frameTypesForThrottle.contains(event.frameTypeName)) 1
    else event match {
      case d: DataFrameEvent if d.payload.isEmpty && isThrottledEmptyDataFrame(frameTypesForThrottle, d) => 1
      case _                                                                                             => 0
    }

  private def isThrottledEmptyDataFrame(frameTypesForThrottle: Set[String], frame: DataFrameEvent): Boolean =
    frameTypesForThrottle.contains(EmptyDataFrameThrottleName) ||
    (!frame.endStream && frameTypesForThrottle.contains(EmptyDataFrameNoEndStreamThrottleName))

  private val FrameTypeAliases: Map[String, String] = Map(
    "empty-data" -> EmptyDataFrameThrottleName,
    "empty-data-no-end-stream" -> EmptyDataFrameNoEndStreamThrottleName,
    "reset" -> "RstStreamFrame",
    "headers" -> "HeadersFrame",
    "continuation" -> "ContinuationFrame",
    "go-away" -> "GoAwayFrame",
    "priority" -> "PriorityFrame",
    "ping" -> "PingFrame",
    "push-promise" -> "PushPromiseFrame",
    "window-update" -> "WindowUpdateFrame")

  private[http2] def frameTypeAliasToFrameTypeName(frameType: String): Option[String] =
    FrameTypeAliases.get(toRootLowerCase(frameType))

  /** Whether RST_STREAM frames are among the throttled frame types. */
  private[http2] def throttlesResets(frameTypeAliases: Set[String]): Boolean =
    getFrameTypesForThrottle(frameTypeAliases).contains("RstStreamFrame")

  /**
   * Runs hpack encoding and decoding. Incoming frames that are processed are HEADERS and CONTINUATION.
   * Outgoing frame is ParsedHeadersFrame.
   * Other frames are propagated unchanged.
   *
   * TODO: introduce another FrameEvent type that exclude HeadersFrame and ContinuationFrame from
   * reaching the higher-level.
   */
  def hpackCoding(masterHttpHeaderParser: HttpHeaderParser, parserSettings: ParserSettings, maxHeaderListSize: Int)
      : BidiFlow[FrameEvent, FrameEvent, FrameEvent, FrameEvent, NotUsed] =
    hpackCoding(masterHttpHeaderParser, parserSettings, maxHeaderListSize, None)

  private def hpackCoding(
      masterHttpHeaderParser: HttpHeaderParser,
      parserSettings: ParserSettings,
      maxHeaderListSize: Int,
      policy: Option[HpackPolicyOptions],
      acceptUnregisteredRequestMethods: Boolean = false,
      initialRemoteSettings: Seq[Setting] = Nil): BidiFlow[FrameEvent, FrameEvent, FrameEvent, FrameEvent, NotUsed] =
    BidiFlow.fromFlows(
      Flow[FrameEvent].via(HeaderCompression.withPolicy(policy, initialRemoteSettings)),
      Flow[FrameEvent].via(new HeaderDecompression(masterHttpHeaderParser, parserSettings, maxHeaderListSize,
        acceptUnregisteredRequestMethods)))

  /**
   * Creates substreams for every stream and manages stream state machines
   * and handles priorization (TODO: later)
   */
  def serverDemux(
      settings: Http2ServerSettings,
      initialDemuxerSettings: Seq[Setting],
      upgraded: Boolean,
      requestParser: Option[(ServerSettings, HttpHeaderParser)] = None,
      upgradedFromHead: Boolean = false)
      : BidiFlow[Http2SubStream, FrameEvent, FrameEvent, Http2SubStream, ServerTerminator] =
    BidiFlow.fromGraph(new Http2ServerDemux(settings, initialDemuxerSettings, upgraded, requestParser,
      upgradedFromHead))

  /**
   * Creates substreams for every stream and manages stream state machines
   * and handles priorization (TODO: later)
   */
  def clientDemux(settings: ClientConnectionSettings, masterHttpHeaderParser: HttpHeaderParser)
      : BidiFlow[Http2SubStream, FrameEvent, FrameEvent, Http2SubStream, ServerTerminator] =
    BidiFlow.fromGraph(
      new Http2ClientDemux(settings.http2Settings, masterHttpHeaderParser, settings.parserSettings.customStatusCodes))

  /** Builds a demux with only built-in status metadata when client parser settings are unavailable. */
  def clientDemux(settings: Http2ClientSettings, masterHttpHeaderParser: HttpHeaderParser)
      : BidiFlow[Http2SubStream, FrameEvent, FrameEvent, Http2SubStream, ServerTerminator] =
    BidiFlow.fromGraph(new Http2ClientDemux(settings, masterHttpHeaderParser, _ => None))

  private[http2] def clientResultDemux(settings: ClientConnectionSettings, masterHttpHeaderParser: HttpHeaderParser)
      : BidiFlow[Http2SubStream, FrameEvent, FrameEvent, Http2IncomingStreamEvent, ServerTerminator] =
    BidiFlow.fromGraph(new Http2ClientResultDemux(
      settings.http2Settings, masterHttpHeaderParser, settings.parserSettings.customStatusCodes))

  /**
   * Translation between substream frames and Http messages (both directions)
   *
   * To make use of parallelism requests and responses need to be associated (other than by ordering), suggestion
   * is to add a special (virtual) header containing the streamId (or any other kind of token) is added to the HttRequest
   * that must be reproduced in an HttpResponse. This can be done automatically for the `bind` API but for
   * `bindFlow` the user needs to take of this manually.
   */
  def httpLayer(settings: ServerSettings, log: LoggingAdapter, dateHeaderRendering: DateHeaderRendering)
      : BidiFlow[HttpResponse, Http2SubStream, Http2SubStream, HttpRequest, NotUsed] = {
    val parserSettings = settings.parserSettings
    // This is master header parser, every other usage should do .createShallowCopy()
    // HttpHeaderParser is not thread safe and should not be called concurrently,
    // the internal trie, however, has built-in protection and will do copy-on-write
    val masterHttpHeaderParser = HttpHeaderParser(parserSettings, log)
    RequestErrorFlow().atop(
      BidiFlow.fromFlows(
        Flow[HttpResponse].map(new ResponseRendering(settings, log, dateHeaderRendering)),
        Flow[Http2SubStream].via(StreamUtils.statefulAttrsMap { attrs =>
          val headerParser = masterHttpHeaderParser.createShallowCopy()
          RequestParsing.parseRequest(headerParser, settings, attrs)
        }))
    )
  }

  /**
   * Returns a flow that handles `parallelism` requests in parallel, automatically keeping track of the
   * Http2StreamIdHeader between request and responses.
   */
  @noinline // Not inlined so that we can instrument the produced flow with e.g. tracing downstream
  def handleWithStreamIdHeader(parallelism: Int)(handler: HttpRequest => Future[HttpResponse])(
      implicit ec: ExecutionContext): Flow[HttpRequest, HttpResponse, NotUsed] =
    Flow[HttpRequest]
      .mapAsyncUnordered(parallelism) { req =>
        // The handler itself may do significant work so make sure to schedule it separately. This is especially important for HTTP/2 where it is expected that
        // multiple requests are handled concurrently on the same connection. The complete stream including `mapAsyncUnordered` shares one GraphInterpreter, so
        // that this extra indirection will guard the GraphInterpreter from being starved by user code.
        Future {
          val response = handler(req)

          req.attribute(Http2.streamId) match {
            case Some(streamIdHeader) =>
              // Already on the handler dispatcher. Avoid queuing another callback for an immediately
              // successful response; a pending response still attaches its stream ID on this dispatcher.
              response.value match {
                case Some(Success(reply)) => Future.successful(reply.addAttribute(Http2.streamId, streamIdHeader))
                case _                    => response.map(_.addAttribute(Http2.streamId, streamIdHeader))
              }
            case None => response
          }
        }.flatten
      }

  private[http2] def logParsingError(info: ErrorInfo, log: LoggingAdapter,
      setting: ParserSettings.ErrorLoggingVerbosity): Unit =
    setting match {
      case ParserSettings.ErrorLoggingVerbosity.Off    => // nothing to do
      case ParserSettings.ErrorLoggingVerbosity.Simple => log.warning(info.summary)
      case ParserSettings.ErrorLoggingVerbosity.Full   => log.warning(info.formatPretty)
    }

  private[http] val unwrapTls: BidiFlow[ByteString, SslTlsOutbound, SslTlsInbound, ByteString, NotUsed] =
    BidiFlow.fromFlows(Flow[ByteString].map(SendBytes(_)),
      Flow[SslTlsInbound].collect {
        case SessionBytes(_, bytes) => bytes
      })

  implicit class BidiFlowExt[I1, O1, I2, O2, Mat](bidi: BidiFlow[I1, O1, I2, O2, Mat]) {
    def atopKeepRight[OO1, II2, Mat2](
        other: Graph[BidiShape[O1, OO1, II2, I2], Mat2]): BidiFlow[I1, OO1, II2, O2, Mat2] =
      bidi.atopMat(other)(Keep.right)

    def atopKeepLeft[OO1, II2, Mat2](
        other: Graph[BidiShape[O1, OO1, II2, I2], Mat2]): BidiFlow[I1, OO1, II2, O2, Mat] =
      bidi.atopMat(other)(Keep.left)
  }
}
