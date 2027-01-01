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

import scala.collection.mutable
import scala.concurrent.duration.FiniteDuration
import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.impl.engine.http2.FrameEvent._
import pekko.http.impl.engine.http2.Http2Protocol.ErrorCode
import pekko.http.impl.engine.rendering.DateHeaderRendering
import pekko.http.scaladsl.model.http2.{ LocallyResetStreamException, PeerClosedStreamException }
import pekko.http.scaladsl.model.{
  AttributeKey,
  EntityStreamException,
  ErrorInfo,
  Http2ConnectData,
  HttpEntity,
  HttpMethods
}
import pekko.http.scaladsl.settings.Http2CommonSettings
import pekko.macros.LogHelper
import pekko.stream.SubscriptionWithCancelException
import pekko.stream.impl.SubscriptionTimeoutException
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.stream.stage.{ GraphStageLogic, InHandler, OutHandler }
import pekko.util.ByteString
import pekko.util.OptionVal

/**
 * INTERNAL API
 *
 * Handles HTTP/2 stream states
 * Accepts `FrameEvent`s from the network side and emits `ByteHttp2SubStream`s for streams
 * to be handled by the Pekko HTTP layer.
 *
 * Mixed into the Http2ServerDemux graph logic.
 */
@InternalApi
private[http2] trait Http2StreamHandling extends GraphStageLogic with LogHelper { self =>
  // required API from demux
  def isContentFreeFinalStatus(status: String): Boolean =
    Http2ResponseStatus.isContentFreeFinal(status, _ => None)
  def isServer: Boolean
  def multiplexer: Http2Multiplexer
  def settings: Http2CommonSettings
  def pushGOAWAY(errorCode: ErrorCode, debug: String): Unit
  def dispatchSubstream(initialHeaders: ParsedHeadersFrame, data: Either[ByteString, Source[Any, Any]],
      correlationAttributes: Map[AttributeKey[?], ?]): Unit
  def dispatchStreamingSubstream(initialHeaders: ParsedHeadersFrame, source: Source[Any, Any],
      correlationAttributes: Map[AttributeKey[?], ?], buffer: IncomingStreamBuffer): Unit =
    dispatchSubstream(initialHeaders, Right(source), correlationAttributes)

  /** Completes a client request whose stream the peer reset before the final response headers. */
  def dispatchClientStreamFailure(frame: RstStreamFrame, correlationAttributes: Map[AttributeKey[?], ?]): Unit = ()
  def dispatchClientUploadFailure(streamId: Int, cause: Throwable,
      correlationAttributes: Map[AttributeKey[?], ?]): Boolean = false
  def dispatchClientLocalReset(streamId: Int, code: ErrorCode, correlationAttributes: Map[AttributeKey[?], ?]): Unit =
    ()
  def dispatchClientRetirementFailure(streamId: Int, correlationAttributes: Map[AttributeKey[?], ?],
      excluded: Boolean): Boolean = false
  def isClientResultAware: Boolean = false

  /**
   * Called on a server for every stream it resets for a stream error of the client (RFC 9113, section 5.4.2). Not
   * reported are streams that the server refuses, streams that it resets on behalf of the application, and streams
   * that it resets after it has answered a malformed request with an error response. Such a request never reaches the
   * application, and its stream counts towards the concurrent streams until the response has been sent.
   *
   * This runs while a frame of the client is being handled, so an implementation can fail the connection from here.
   */
  def onClientStreamError(): Unit = ()
  def shouldSendContinue: ParsedHeadersFrame => Boolean
  def acceptConnectRequests: Boolean = false

  def wrapTrailingHeaders(headers: ParsedHeadersFrame): Option[HttpEntity.ChunkStreamPart]

  def flowController: IncomingFlowController = IncomingFlowController.default(settings)

  private def isHeadRequest(frame: ParsedHeadersFrame): Boolean =
    frame.keyValuePairs.exists { case (name, value) => name == ":method" && (value eq HttpMethods.HEAD) }

  /**
   * Tries to generate demand of SubStreams on the inlet from the user handler. The
   * attemp to demand will succeed if the inlet is open and has no pending pull, and,
   * in the case of a client, if we're not exceedingthe number of active streams.
   * This method must be invoked any time the collection of active streams or the
   * value of maxConcurrentStreams are modified but the invocation must happen _after_
   * the collection or the limit are modified.
   */
  def tryPullSubStreams(): Unit

  private val streamStates = new mutable.LongMap[StreamState](settings.maxConcurrentStreams)
  // Stream ids of HEAD requests. The response to a HEAD request must not carry content (RFC 9110 section 9.3.2).
  // On the server the response path only ever sees an HttpResponse and so cannot know the request method. On the
  // client the `content-length` of the response must not be compared with the DATA received. Entries are removed when
  // the response is created (server) or when the stream is closed.
  private val headRequestStreamIds = mutable.Set.empty[Int]

  /** Called for a HEAD request whose header section is not received as a frame of this connection. */
  protected def registerHeadRequest(streamId: Int): Unit = headRequestStreamIds += streamId

  // Server side: stream ids whose response is the 400 generated for a malformed request and is still being sent.
  // Entries are removed when that response has been sent or when the stream is closed.
  private val malformedRequestStreamIds = mutable.Set.empty[Int]
  // Server streams with a pending `scheduleRequestEntitySubscriptionTimeout`, so that it can be cancelled.
  private val requestEntitySubscriptionTimeoutStreamIds = mutable.Set.empty[Int]

  /**
   * For a stream on which the peer declared a `content-length` and which is still receiving DATA, the number of bytes
   * the peer may still send. RFC 9113 section 8.1.1 makes a request or response whose DATA payload lengths do not add
   * up to its `content-length` malformed, and that is a stream error of type PROTOCOL_ERROR.
   */
  private val remainingContentLength = mutable.Map.empty[Int, Long]

  /**
   * The `content-length` of a request or response, or -1 if it has none or one that `RequestParsing` or
   * `ResponseParsing` rejects. All use the same parser, so every length those accept is accounted for here.
   */
  private def declaredContentLength(frame: ParsedHeadersFrame): Long =
    frame.keyValuePairs.collectFirst { case ("content-length", value: String) => value } match {
      case Some(value) => RequestParsing.parseContentLength(value)
      case None        => -1L
    }

  /**
   * Accounts `payloadLength` received bytes against the declared `content-length` of the stream, if it has one, and
   * returns whether they exceed it or, if the stream ends here, fall short of it.
   */
  private def violatesContentLength(streamId: Int, payloadLength: Int, endStream: Boolean): Boolean =
    remainingContentLength.get(streamId) match {
      case Some(remaining) =>
        val left = remaining - payloadLength
        if (left < 0 || (endStream && left != 0)) true
        else {
          if (endStream) remainingContentLength -= streamId
          else remainingContentLength.update(streamId, left)
          false
        }
      case None => false
    }

  // Regular CONNECT requests without a final response so far, and what the response has to carry to accept the tunnel.
  private val connectRequests = mutable.Map.empty[Int, Http2ConnectData.Acceptance]
  private var unacceptedConnectSuccessWarned = false

  private var largestIncomingStreamId = 0
  private var outstandingConnectionLevelWindow = Http2Protocol.InitialWindowSize
  private var totalBufferedData = 0

  private def advertiseConnectionReceiveCredit(increment: Int): Unit =
    if (increment > 0) {
      multiplexer.pushControlFrame(WindowUpdateFrame(Http2Protocol.NoStreamId, increment))
      outstandingConnectionLevelWindow += increment
    }

  private def reconcileConnectionReceiveCredit(): Unit =
    advertiseConnectionReceiveCredit(
      flowController.onConnectionDataReceived(outstandingConnectionLevelWindow, totalBufferedData))

  /**
   * Same accounting as [[reconcileConnectionReceiveCredit]], for a caller that runs while the multiplexer is emitting
   * a frame and so cannot push a control frame: the credit is recorded as granted here and the caller has to get the
   * returned frame sent.
   */
  private def takeConnectionReceiveCredit(): Option[WindowUpdateFrame] = {
    val increment = flowController.onConnectionDataReceived(outstandingConnectionLevelWindow, totalBufferedData)
    if (increment > 0) {
      outstandingConnectionLevelWindow += increment
      Some(WindowUpdateFrame(Http2Protocol.NoStreamId, increment))
    } else None
  }

  /**
   * The "last peer-initiated stream that was or might be processed on the sending endpoint in this connection"
   *
   * @see https://www.rfc-editor.org/rfc/rfc9113.html#section-6.8
   */
  def lastStreamId(): Int = largestIncomingStreamId

  private var maxConcurrentStreams = Http2Protocol.InitialMaxConcurrentStreams
  def setMaxConcurrentStreams(newValue: Int): Unit =
    // RFC 9113 permits an unsigned 32-bit value. The upper half of that range arrives as a negative Int
    // and is effectively unbounded for the nonnegative Int active-stream count.
    maxConcurrentStreams = if (newValue < 0) Int.MaxValue else newValue

  /**
   * @return true if the number of outgoing Active streams (Active includes Open
   *         and any variant of HalfClosedXxx) doesn't exceed MaxConcurrentStreams
   */
  def hasCapacityToCreateStreams: Boolean = {
    // Include responses that still need to be drained. A closed wire stream can hold an entity outlet and trailers
    // even without pending DATA bytes, so connection-level flow control alone would not bound that retention.
    activeStreamCount() < maxConcurrentStreams
  }

  def isClientReadClosed: Boolean
  def isClientRetiring: Boolean

  /** Called when all streams in StreamHandling buffers are closed and the stage is completing. */
  def onAllStreamsClosed(): Unit

  /** Called when a stream of a retiring client connection is closed while other streams are still active. */
  def onRetiringStreamClosed(): Unit = ()

  private def streamFor(streamId: Int): StreamState =
    streamStates.getOrNull(streamId) match {
      case null =>
        if (streamId <= largestIncomingStreamId) Closed // closed streams are never put into the map
        else {
          largestIncomingStreamId = streamId
          streamStates.put(streamId, Idle)
          Idle
        }
      case state => state
    }

  /**
   * Called on a server connection that was upgraded from HTTP/1.1 before any frame is read. RFC 7540, section 3.2: the
   * upgrade request is stream 1, which is implicitly "half-closed" from the client toward the server, since the request
   * is completed as an HTTP/1.1 request. The stream is open from the start, so that neither a later stream of the client
   * nor a graceful shutdown of the connection drops the response while the request is still being handled.
   */
  protected def openUpgradeRequestStream(): Unit = {
    require(isServer)
    largestIncomingStreamId = 1
    streamStates.put(1, HalfClosedRemoteWaitingForOutgoingStream(0))
  }

  def activeStreamCount(): Int = streamStates.size

  /** Called by Http2ServerDemux to let the state machine handle StreamFrameEvents */
  def handleStreamEvent(e: StreamFrameEvent): Unit =
    if (e.streamId > largestIncomingStreamId && e.isInstanceOf[ParsedHeadersFrame] && !peerMayOpenStream(e.streamId))
      // RFC 9113, section 5.1.1: an unexpected stream identifier is a connection error of type PROTOCOL_ERROR.
      // Rejected before the stream enters the state machine, so that the GOAWAY does not report it as processed.
      pushGOAWAY(ErrorCode.PROTOCOL_ERROR,
        s"Received HEADERS frame for stream ${e.streamId}, which " +
        (if (isServer) "is not a client-initiated stream" else "this client has not opened"))
    else
      updateState(e.streamId, _.handle(e), "handleStreamEvent", e.frameTypeName)

  /**
   * Whether the peer may open the idle stream `streamId` with a HEADERS frame. RFC 9113, section 5.1.1: streams
   * initiated by a client have odd identifiers. A server can only open a stream by promising it with PUSH_PROMISE,
   * which is not supported (a client disables it with SETTINGS_ENABLE_PUSH), so a client expects HEADERS only on
   * streams it has opened itself.
   */
  private def peerMayOpenStream(streamId: Int): Boolean =
    isServer && Http2Compliance.isClientInitiatedStreamId(streamId)

  /** Whether `data` is more than the peer may send, which `handleDiscardedData` turns into a connection error. */
  def exceedsConnectionWindow(data: DataFrameEvent): Boolean = data.sizeInWindow > outstandingConnectionLevelWindow

  /**
   * Accounts for DATA that is discarded without reaching a stream: the stream is closed, or it was refused and never
   * entered the state machine. RFC 9113 sections 5.1 and 6.9: such DATA still consumes connection credit.
   */
  def handleDiscardedData(data: DataFrameEvent): Unit = {
    val receipt = IncomingFlowController.onDiscardedData(
      data, outstandingConnectionLevelWindow, totalBufferedData, flowController)
    if (receipt.remainingConnectionWindow < 0)
      // Same connection error as for a live stream in ReceivingData.
      pushGOAWAY(ErrorCode.FLOW_CONTROL_ERROR, "Received more data than connection-level window would allow")
    else {
      outstandingConnectionLevelWindow = receipt.remainingConnectionWindow
      advertiseConnectionReceiveCredit(receipt.connectionWindowIncrement)
    }
  }

  /** Called before a locally failed client upload loses its pre-final-response stream state. */
  def onClientUploadFailedBeforeFinalHeaders(cause: Throwable): Unit = ()

  /** Called by Http2ServerDemux when a stream comes in from the user-handler */
  def handleOutgoingCreated(outgoing: Http2SubStream): Unit = {
    val connectStatus =
      if (connectRequests.contains(outgoing.streamId))
        outgoing.initialHeaders.keyValuePairs.collectFirst { case (":status", value: String) => value }
      else None
    val connect =
      if (connectStatus.exists(Http2ResponseStatus.isInformational)) None
      else connectRequests.remove(outgoing.streamId)
    val successfulConnect = connect.nonEmpty && connectStatus.exists(_.startsWith("2"))
    val acceptedConnect = successfulConnect &&
      connect == outgoing.correlationAttributes.get(Http2ConnectData.acceptance)
    if (connect.nonEmpty) streamFor(outgoing.streamId) match {
      case receiving: ReceivingDataWithBuffer =>
        if (!acceptedConnect) receiving.rejectConnect()
        else if (!receiving.acceptConnect()) {
          // The application has already cancelled the input of the tunnel, which aborts the tunnel.
          multiplexer.pushControlFrame(RstStreamFrame(outgoing.streamId, ErrorCode.CANCEL))
          updateState(outgoing.streamId, _ => receiving.settleAfterLocalReset(outgoing.streamId, ErrorCode.CANCEL),
            "connectInputCancelled")
        }
      case _ => // the peer has already ended or reset the stream
    }

    // A response to a HEAD request must not carry content (RFC 9110 section 9.3.2), but it can advertise the
    // representation length a GET would have received (section 8.6).
    val stream =
      if (headRequestStreamIds.remove(outgoing.streamId)) {
        val headResponse =
          if (outgoing.hasEntity) {
            outgoing.data.foreach(_.runWith(Sink.cancelled)(subFusingMaterializer))
            outgoing.withoutData
          } else outgoing
        omitZeroHeadContentLength(headResponse)
      } else if (acceptedConnect) {
        // After success DATA bytes belong to the tunnel; they are not HTTP response content.
        outgoing.copy(
          initialHeaders = outgoing.initialHeaders.copy(
            endStream = false,
            keyValuePairs = outgoing.initialHeaders.keyValuePairs.filterNot { case (name, _) =>
              name == "content-length" || name == "content-type"
            }),
          trailingHeaders = OptionVal.None,
          data = outgoing.data match {
            case Left(bytes) if bytes.isEmpty => Right(Source.empty)
            case data                         => data.map(_.filterNot(_.isInstanceOf[HttpEntity.LastChunk]))
          })
      } else if (successfulConnect) {
        // A generic application success is not permission to establish a tunnel. Warn once per
        // connection: this is a handler configuration error, not a deliberate client rejection.
        if (!unacceptedConnectSuccessWarned && streamFor(outgoing.streamId) != Closed) {
          unacceptedConnectSuccessWarned = true
          warning("HTTP/2 CONNECT handler returned success without explicitly accepting the tunnel")
        }
        outgoing.data.foreach(_.runWith(Sink.cancelled)(subFusingMaterializer))
        outgoing.withoutData.copy(initialHeaders =
          outgoing.initialHeaders.copy(endStream = true, keyValuePairs = Vector(":status" -> "500")))
      } else outgoing

    stream.initialHeaders.priorityInfo.foreach(multiplexer.updatePriority)
    if (streamFor(stream.streamId) != Closed) {
      if (!isServer && stream.initialHeaders.keyValuePairs.contains(":method" -> HttpMethods.HEAD.value))
        headRequestStreamIds += stream.streamId
      multiplexer.pushControlFrame(stream.initialHeaders)
      val malformedRequest = stream.correlationAttributes.contains(RequestErrorFlow.MalformedRequestKey)

      if (stream.initialHeaders.endStream) {
        updateState(stream.streamId, _.handleOutgoingCreatedAndFinished(stream.correlationAttributes),
          "handleOutgoingCreatedAndFinished")
        if (malformedRequest) retireRequestStream(stream.streamId, ErrorCode.PROTOCOL_ERROR)
        else retireAbandonedRequestStream(stream.streamId)
      } else {
        if (malformedRequest) malformedRequestStreamIds += stream.streamId
        val outStream = OutStream(stream)
        updateState(stream.streamId, _.handleOutgoingCreated(outStream, stream.correlationAttributes),
          "handleOutgoingCreated")
        // A strict empty entity has no DATA to schedule and no upstream completion callback to send its trailers.
        outStream.endStreamIfPossible().foreach { frame =>
          multiplexer.pushControlFrame(frame)
          handleOutgoingEnded(stream.streamId)
        }
      }
    } else
      // stream was cancelled by peer before our response was ready
      stream.data.foreach(_.runWith(Sink.cancelled)(subFusingMaterializer))

  }

  private def omitZeroHeadContentLength(outgoing: Http2SubStream): Http2SubStream = {
    val headers = outgoing.initialHeaders
    val pairs = headers.keyValuePairs
    // Like HTTP/1.1, omit a synthesized zero: even an empty entity with a content type might be a placeholder.
    val zeroIndex = pairs.indexWhere { case (name, value) => name == "content-length" && value == "0" }
    if (zeroIndex < 0) outgoing
    else outgoing.copy(initialHeaders = headers.copy(keyValuePairs = pairs.patch(zeroIndex, Nil, 1)))
  }

  // Called by the outgoing stream multiplexer when that side of the stream is ended.
  def handleOutgoingEnded(streamId: Int): Unit = {
    updateState(streamId, _.handleOutgoingEnded(), "handleOutgoingEnded")
    if (malformedRequestStreamIds.remove(streamId)) retireRequestStream(streamId, ErrorCode.PROTOCOL_ERROR)
    else retireAbandonedRequestStream(streamId)
  }

  /**
   * Called on a server when the response of a request has ended while its entity is still open for the application.
   * To be answered with a call to `requestEntitySubscriptionTimedOut` for that stream once the time in which the
   * application has to start reading the entity is over. Returns whether a timeout was scheduled: not scheduling
   * anything keeps the entity open for good.
   */
  protected def scheduleRequestEntitySubscriptionTimeout(streamId: Int): Boolean = false

  /** Cancels a timeout that `scheduleRequestEntitySubscriptionTimeout` scheduled for the stream. */
  protected def cancelRequestEntitySubscriptionTimeout(streamId: Int): Unit = ()

  private def requestEntitySubscriptionTimeoutNoLongerDue(streamId: Int): Unit =
    if (requestEntitySubscriptionTimeoutStreamIds.remove(streamId)) cancelRequestEntitySubscriptionTimeout(streamId)

  /**
   * The response of the request has been sent for `timeout`, and the stream is still open for the request entity. If
   * the application has not started to read the entity by now it is taken not to be interested in it - an early
   * response, which RFC 9113, section 8.1 lets a server follow up with a NO_ERROR reset. The entity is failed for a
   * late reader, and the stream is closed like one whose entity was cancelled. Without this the stream of a request
   * that is answered without its entity being read or discarded would stay open, and count against
   * `max-concurrent-streams`, for as long as the connection lives.
   *
   * An entity that the application is reading is left alone, however slowly it is read.
   */
  def requestEntitySubscriptionTimedOut(streamId: Int, timeout: FiniteDuration): Unit = {
    requestEntitySubscriptionTimeoutStreamIds -= streamId
    streamStates.getOrNull(streamId) match {
      case HalfClosedLocal(buffer) if isServer && buffer.failIfUnsubscribed(timeout) =>
        debug(s"Request entity of stream [$streamId] was not subscribed to within $timeout after its response ended")
        retireRequestStream(streamId, ErrorCode.NO_ERROR)
      case _ => // closed in the meantime, or the entity is being read
    }
  }

  /**
   * Whether `state` is that of a request whose response has been sent completely while the application has given up
   * on the rest of the request entity (see `IncomingStreamBuffer.onDownstreamFinish`).
   */
  private def isAbandonedRequest(state: StreamState): Boolean = state match {
    case HalfClosedLocal(buffer) => isServer && buffer.abandonedByApplication
    case _                       => false
  }

  /**
   * RFC 9113, section 8.1: once the complete response has been sent, a request that nobody is going to read any
   * further is ended with NO_ERROR, which asks the client to stop sending it and tells it that the response stands.
   */
  private def retireAbandonedRequestStream(streamId: Int): Unit =
    if (isAbandonedRequest(streamStates.getOrNull(streamId))) retireRequestStream(streamId, ErrorCode.NO_ERROR)

  /**
   * Called once the response to a request that nobody is going to read any further has been handed to the
   * multiplexer: the 400 response to a malformed request, or the response to a request whose entity the application
   * has cancelled. Two things are decided here, independently of each other:
   *
   *  - On the wire: if the peer has not finished its request the stream is still open for it, so it is reset with
   *    `errorCode`: `PROTOCOL_ERROR` for a malformed request (RFC 9113 section 8.1.1), `NO_ERROR` otherwise (section
   *    8.1). Nothing is sent if the peer has already ended its request (see `StreamState.peerEndedStream`).
   *  - Locally: nobody will ever read what is left of the request entity.
   *    Whatever is left of the stream is released here in either case, including request data that is still buffered,
   *    instead of being kept until that data is read. Released data no longer counts against the connection-level
   *    receive window, so that window is reconciled once, as on the other paths that drop buffered data. The window
   *    of the stream itself is not replenished: the stream is closed.
   */
  private def retireRequestStream(streamId: Int, errorCode: ErrorCode): Unit = {
    val state = streamFor(streamId)
    if (state != Closed) {
      if (!state.peerEndedStream) multiplexer.pushControlFrame(RstStreamFrame(streamId, errorCode))
      updateState(streamId,
        { state =>
          val bufferedBeforeRelease = totalBufferedData
          state.shutdown()
          // Reconcile before the stream is removed, and only if something was released.
          if (totalBufferedData < bufferedBeforeRelease) reconcileConnectionReceiveCredit()
          Closed
        }, "retireRequestStream")
    }
  }

  def handleOutgoingFailed(streamId: Int, cause: Throwable): Unit =
    updateState(streamId, _.handleOutgoingFailed(cause), "handleOutgoingFailed")

  /** Called by multiplexer to distribute changes from INITIAL_WINDOW_SIZE to all streams */
  def distributeWindowDeltaToAllStreams(delta: Int): Unit = {
    var overflow = false
    def overflowsWithInitialWindow(extraInitialWindow: Int): Boolean =
      multiplexer.currentInitialWindow.toLong + extraInitialWindow > Http2Protocol.MaxWindowSize
    updateAllStates({
        case s: Sending =>
          if (!s.applyInitialWindowDelta(delta)) overflow = true
          s
        // Before the response starts, WINDOW_UPDATE credit is stored separately; a future OutStream will use
        // the new initial window. Validate that sum now rather than deferring the error until the response.
        case s: CollectingIncomingData =>
          if (overflowsWithInitialWindow(s.extraInitialWindow)) overflow = true
          s
        case s: OpenReceivingDataFirst =>
          if (overflowsWithInitialWindow(s.extraInitialWindow)) overflow = true
          s
        case s: HalfClosedRemoteWaitingForOutgoingStream =>
          if (overflowsWithInitialWindow(s.extraInitialWindow)) overflow = true
          s
        case x => x
      }, "distributeWindowDeltaToAllStreams")
    // SETTINGS changes have connection error scope, unlike a stream's WINDOW_UPDATE. Throw only after the
    // state machine has completed its update, so that postStop can still shut down all remaining streams.
    if (overflow)
      throw new Http2Compliance.Http2ProtocolException(ErrorCode.FLOW_CONTROL_ERROR,
        "SETTINGS_INITIAL_WINDOW_SIZE would exceed maximum stream-level flow-control window size")
  }

  /**
   * Whether a WINDOW_UPDATE with `increment` takes the send window of a stream that has no outgoing side yet above
   * the maximum. Such a stream only collects its credit in `extraInitialWindow`, on top of the initial window size its
   * `OutStream` is going to start with. RFC 9113, section 6.9.1: a WINDOW_UPDATE that takes a flow-control window
   * above 2^31-1 is a stream error of type FLOW_CONTROL_ERROR. Computed as a `Long`: as an `Int`, the sum of two
   * large increments wraps to a negative value, which every later check would accept.
   */
  private def overflowsExtraInitialWindow(extraInitialWindow: Int, increment: Int): Boolean =
    multiplexer.currentInitialWindow.toLong + extraInitialWindow + increment > Http2Protocol.MaxWindowSize

  /** Called by the multiplexer if ready to send a data frame */
  def pullNextFrame(streamId: Int, maxSize: Int): PullFrameResult =
    updateStateAndReturn(streamId, _.pullNextFrame(maxSize), "pullNextFrame")

  /** Entry-point to handle IncomingStreamBuffer.onPull through the state machine */
  def incomingStreamPulled(streamId: Int): Unit =
    updateState(streamId, _.incomingStreamPulled(), "incomingStreamPulled")

  private def updateAllStates(handle: StreamState => StreamState, event: String, eventArg: AnyRef = null): Unit =
    streamStates.keys.foreach(streamId => updateState(streamId.toInt, handle, event, eventArg))

  private def updateState(
      streamId: Int, handle: StreamState => StreamState, event: String, eventArg: AnyRef = null): Unit =
    updateStateAndReturn(streamId, x => (handle(x), ()), event, eventArg)

  // Calling multiplexer.enqueueOutStream directly out of the state machine is not allowed, because it might try to
  // reenter the state machine with `pullNextState`. This call defers enqueuing until the current state machine operation
  // is done.
  private var deferredStreamToEnqueue: Int = -1
  private def enqueueOutStream(streamId: Int): Unit = if (stateMachineRunning) {
    require(deferredStreamToEnqueue == -1, "Only one stream can be enqueued during a single state change")
    deferredStreamToEnqueue = streamId
  } else
    multiplexer.enqueueOutStream(streamId)

  /**
   * Removes a closed stream, then reports when the last stream has closed and pulls more substreams if the freed
   * capacity allows. Shared by the state machine and the incoming-entity cancellation path, which bypasses it.
   */
  private def streamClosed(streamId: Int): Unit = {
    streamStates.remove(streamId)
    headRequestStreamIds -= streamId
    malformedRequestStreamIds -= streamId
    requestEntitySubscriptionTimeoutNoLongerDue(streamId)
    remainingContentLength -= streamId
    connectRequests -= streamId
    if (streamStates.isEmpty) onAllStreamsClosed()
    else if (isClientRetiring) onRetiringStreamClosed()
    tryPullSubStreams()
  }

  private var stateMachineRunning = false
  private def updateStateAndReturn[R](streamId: Int, handle: StreamState => (StreamState, R), event: String,
      eventArg: AnyRef = null): R = {
    require(!stateMachineRunning, "State machine already running")
    stateMachineRunning = true

    val result = try {
      val oldState = streamFor(streamId)

      val (newState, ret) = handle(oldState)
      newState match {
        case Closed   => streamClosed(streamId)
        case newState => streamStates.put(streamId, newState)
      }

      debug(
        s"Incoming side of stream [$streamId] changed state: ${oldState.stateName} -> ${newState.stateName} after handling [$event${if (eventArg ne
            null)
            s"($eventArg)"
          else ""}]")
      ret
    } finally stateMachineRunning = false

    if (deferredStreamToEnqueue != -1) {
      val streamId = deferredStreamToEnqueue
      deferredStreamToEnqueue = -1
      if (streamStates.contains(streamId))
        multiplexer.enqueueOutStream(streamId)
    }
    result
  }

  /**
   * Whether `state` belongs to a request without a dispatched response that this connection cannot report on its own.
   * A response already dispatched to the application owns the rest of its outcome through its entity.
   * Streams above the effective retirement boundary cannot have been processed. At a subsequent clean EOF,
   * a stream within that boundary may have been processed.
   */
  private def unreportedClientRequest(streamId: Int, state: StreamState, excluded: Boolean): Boolean = {
    def unreported(attributes: Map[AttributeKey[?], ?]): Boolean =
      !dispatchClientRetirementFailure(streamId, attributes, excluded)

    state match {
      case s: OpenSendingData                     => unreported(s.correlationAttributes)
      case s: HalfClosedLocalWaitingForPeerStream => unreported(s.correlationAttributes)
      case s: CollectingIncomingData              => unreported(s.correlationAttributes)
      case _                                      => false
    }
  }

  /** Whether every accepted response is finished on the wire, independently of application entity consumption. */
  def clientResponsesFinished: Boolean = streamStates.valuesIterator.forall {
    case receiving: ReceivingDataWithBuffer => receiving.hasCompletedResponseToDrain
    case _: HalfClosedRemoteSendingData     => true
    case _                                  => false
  }

  def clientUploadsFinished: Boolean = !streamStates.valuesIterator.exists(_.isInstanceOf[Sending])

  /**
   * Of the streams above `afterStreamId`, retain only complete incoming client entities and report whether a request
   * was left without a response. Never replay the application sources of the others: a request entity that is still
   * being sent is cancelled with `cancelUploadWith` for its stream ID.
   */
  def retainCompletedClientEntities(afterStreamId: Int = 0, excluded: Boolean = false,
      cancelUploadWith: Int => Throwable = _ => connectionCancellationCause): Boolean = {
    var unanswered = false
    val bufferedBefore = totalBufferedData
    streamStates.keysIterator.filter(_ > afterStreamId).toVector.foreach { id =>
      updateState(id.toInt,
        {
          case draining: DrainingCompletedClientResponse                                   => draining
          case receiving: ReceivingDataWithBuffer if receiving.hasCompletedResponseToDrain =>
            receiving.finishSendingForClientReadClosed()
          case state =>
            if (unreportedClientRequest(id.toInt, state, excluded)) unanswered = true
            state.shutdown(cancelUploadWith(id.toInt))
            Closed
        }, "retainCompletedClientEntities")
    }
    // The accepted responses still need the connection window that the dropped data took.
    if (totalBufferedData < bufferedBefore && !isClientReadClosed) reconcileConnectionReceiveCredit()
    unanswered
  }

  private lazy val responseBodyNotExposed = getAsyncCallback[IncomingStreamBuffer] { buffer =>
    streamStates.getOrNull(buffer.streamId) match {
      case receiving: ReceivingDataWithBuffer if receiving.ownsBuffer(buffer) =>
        updateState(buffer.streamId, _ => receiving.handleResponseBodyNotExposed(), "responseBodyNotExposed")
      case _ => // no longer owned by this stream
    }
  }

  /** Release a retained stream whose response was still queued when the client response outlet was cancelled. */
  def discardUndeliveredClientEntity(streamId: Int): Unit = streamStates.getOrNull(streamId) match {
    case retained @ (_: HalfClosedLocal | _: DrainingCompletedClientResponse) =>
      retained.shutdown()
      streamClosed(streamId)
    case _ =>
  }

  // What the entities of streams that are still open fail with when the connection is torn down
  private var abortException: IllegalStateException = Http2StreamHandling.ConnectionWasAbortedException
  protected def connectionWasAbortedException: IllegalStateException = abortException

  /**
   * To be called before `shutdownStreamHandling` if the reason why the connection is torn down is known, so that the
   * entities of the streams that are still open fail with that reason as the cause. The first reason is kept.
   */
  protected def connectionAbortedBy(reason: Throwable): Unit = reason match {
    case _: SubscriptionWithCancelException.NonFailureCancellation => // a regular cancellation, not a failure
    case _                                                         =>
      if (abortException eq Http2StreamHandling.ConnectionWasAbortedException)
        abortException = Http2StreamHandling.connectionWasAborted(reason)
  }

  /**
   * What the entities that are still being sent are cancelled with when the connection is torn down: the failure of the
   * connection, as for HTTP/1.1. A connection that is closed without a failure is a regular cancellation.
   */
  private def connectionCancellationCause: Throwable = abortException.getCause match {
    case null   => SubscriptionWithCancelException.NoMoreElementsNeeded
    case reason => reason
  }

  /**
   * What the entity that is still being sent on a stream is cancelled with when the peer resets the stream. Two codes
   * are not a failure. RFC 9113, section 8.1 lets a server ask with NO_ERROR to stop sending a request that it has
   * answered. CANCEL says that the stream is no longer needed (section 7). It is routine: a browser sends it when the
   * user leaves the page, and a gRPC client when it cancels a call.
   */
  private def resetCancellationCause(rst: RstStreamFrame): Throwable = rst.errorCode match {
    case ErrorCode.NO_ERROR | ErrorCode.CANCEL => SubscriptionWithCancelException.NoMoreElementsNeeded
    case errorCode                             => new PeerClosedStreamException(rst.streamId, errorCode)
  }

  /** Called to cleanup any state when the connection is torn down */
  def shutdownStreamHandling(): Unit = updateAllStates({ id => id.shutdown(); Closed }, "shutdownStreamHandling")

  /** Resets a stream for a stream error of the peer. */
  private def resetForPeerError(streamId: Int, code: ErrorCode): Unit = {
    multiplexer.pushControlFrame(RstStreamFrame(streamId, code))
    if (isServer) onClientStreamError()
  }

  private def closeOnLocalReset(state: StreamState, streamId: Int, code: ErrorCode): StreamState = {
    // Queue the reset and the result before closing the last stream can complete the outlets or admit a sibling.
    resetForPeerError(streamId, code)
    state match {
      case sending: Sending => sending.cancelSending(new LocallyResetStreamException(streamId, code))
      case _                => // no response yet
    }
    if (isClientResultAware) state match {
      // Of the states that can still send, only this one owns a request result. Informational headers leave that intact.
      case waiting: OpenSendingData =>
        dispatchClientLocalReset(streamId, code, waiting.correlationAttributes)
      case _ => // Final headers already created the result, or no outstanding result.
    }
    state match {
      case receiving: ReceivingDataWithBuffer => receiving.settleAfterLocalReset(streamId, code)
      case _                                  => Closed
    }
  }

  /**
   * States roughly correspond to states as given in https://http2.github.io/http2-spec/#StreamStates.
   *
   * Substates were introduced to also track the state of our user-side
   *
   * States:
   *   * Idle                                     | server | client <- Idle, initial state, usually not tracked explicitly
   *   * OpenReceivingDataFirst                   | server          <- Open, got (request) HEADERS but didn't send (response) HEADERS yet
   *   * OpenSendingData                          |          client <- Open, sent (request) HEADERS but didn't receive (response) HEADERS yet
   *   * Open                                     | server | client <- Open, bidirectional, both sides sent HEADERS
   *   * HalfClosedLocalWaitingForPeerStream      |          client <- HalfClosedLocal, our stream side done, waiting for peer HEADERS
   *   * HalfClosedLocal                          | server | client <- HalfClosedLocal, all HEADERS sent, sent our endStream = true, receiving DATA from peer
   *   * HalfClosedRemoteWaitingForOutgoingStream | server          <- HalfClosedRemote, waiting for our HEADERS from user
   *   * HalfClosedRemoteSendingData              | server | client <- HalfClosedRemote, sent our HEADERS, now sending out DATA
   *   * Closed                                   | server | client <- Closed, final state, not tracked explicitly
   *
   * Server states:
   *   * Idle -> OpenReceivingDataFirst: on receiving request HEADERS with endStream = false
   *   * Idle -> HalfClosedRemoteWaitingForOutgoingStream: on receiving HEADERS with endStream = true
   *   * OpenReceivingDataFirst -> HalfClosedRemoteWaitingForOutgoingStream: after receiving endStream
   *   * OpenReceivingDataFirst -> Open: after user provided response before request was fully streamed in
   *   * HalfClosedRemoteWaitingForOutgoingStream -> HalfClosedRemoteSendingData: we sent response HEADERS with endStream = false
   *   * HalfClosedRemoteWaitingForOutgoingStream -> Closed: we sent response HEADERS with endStream = true
   *   * HalfClosedRemoteSendingData -> Closed: we sent DATA with endStream = true
   *   * Open -> HalfClosedRemoteSendingData: on receiving request DATA with endStream = true
   *   * Open -> HalfClosedLocal: on receiving response DATA with endStream = true before request has been fully received (uncommon)
   *   * HalfClosedLocal -> Closed: on receiving request DATA with endStream = true
   *
   * Client states:
   *   * Idle -> OpenSendingData: on sending out (request) HEADERS with endStream = false
   *   * Idle -> HalfClosedLocalWaitingForPeerStream: on sending out (request) HEADERS with endStream = true
   *   * OpenSendingData -> HalfClosedLocalWaitingForPeerStream: on sending out DATA with endStream = true
   *   * OpenSendingData -> Open: on receiving response HEADERS before request DATA was fully sent out
   *   * HalfClosedLocalWaitingForPeerStream -> HalfClosedLocal: on receiving response HEADERS with endStream = false
   *   * HalfClosedLocalWaitingForPeerStream -> Closed: on receiving response HEADERS with endStream = true
   *   * HalfClosedLocal -> Closed: on receiving response DATA with endStream = true
   *   * OpenSendingData -> OpenReceivingNoContent: on receiving content-free (HEAD or 204/205/304) HEADERS without END_STREAM
   *   * HalfClosedLocalWaitingForPeerStream -> HalfClosedLocalReceivingNoContent: same, after the upload ended
   *   * OpenReceivingNoContent -> HalfClosedLocalReceivingNoContent: on ending the upload before the response wire end
   *   * OpenReceivingNoContent -> HalfClosedRemoteSendingData: on receiving the empty response DATA (or HEAD trailer) with END_STREAM
   *   * HalfClosedLocalReceivingNoContent -> Closed: on receiving the empty response DATA (or HEAD trailer) with END_STREAM
   *   * Open -> HalfClosedLocal: on sending out request DATA with endStream = true
   *   * Open -> HalfClosedRemoteSendingData: on receiving response DATA with endStream = true before request has been fully sent out (uncommon)
   *   * HalfClosedRemoteSendingData -> Closed: on sending out request DATA with endStream = true
   */
  sealed abstract class StreamState { self: Product =>
    def handle(event: StreamFrameEvent): StreamState

    def stateName: String = productPrefix

    /**
     * Whether the peer has ended its side of the stream on the wire (END_STREAM received, or the stream is closed).
     * This is about the wire only: a state can still hold buffered data of the peer that has not been read yet.
     */
    def peerEndedStream: Boolean = false

    /** Called when we receive a user-created stream (that is open for more data) */
    def handleOutgoingCreated(outStream: OutStream, correlationAttributes: Map[AttributeKey[?], ?]): StreamState = {
      warning(
        s"handleOutgoingCreated received unexpectedly in state $stateName. This indicates a bug in Pekko HTTP, please report it to the issue tracker.")
      this
    }

    /** Called when we receive a user-created stream that is already closed */
    def handleOutgoingCreatedAndFinished(correlationAttributes: Map[AttributeKey[?], ?]): StreamState = {
      warning(
        s"handleOutgoingCreatedAndFinished received unexpectedly in state $stateName. This indicates a bug in Pekko HTTP, please report it to the issue tracker.")
      this
    }
    def handleOutgoingEnded(): StreamState = {
      warning(
        s"handleOutgoingEnded received unexpectedly in state $stateName. This indicates a bug in Pekko HTTP, please report it to the issue tracker.")
      this
    }
    def handleOutgoingFailed(cause: Throwable): StreamState = {
      warning(
        s"handleOutgoingFailed received unexpectedly in state $stateName. This indicates a bug in Pekko HTTP, please report it to the issue tracker.")
      this
    }
    def receivedUnexpectedFrame(e: StreamFrameEvent): StreamState = {
      debug(s"Received unexpected frame of type ${e.frameTypeName} for stream ${e.streamId} in state $stateName")
      pushGOAWAY(ErrorCode.PROTOCOL_ERROR,
        s"Received unexpected frame of type ${e.frameTypeName} for stream ${e.streamId} in state $stateName")
      shutdown()
      Closed
    }

    /**
     * For a final response that carries no content, returns whether a trailing HEADERS frame is permitted:
     * - `Some(false)` when the status itself forbids content (`allowsEntity == false`, e.g. 204, 205 or 304);
     * - `Some(true)` for a final response to a HEAD request (RFC 9110 section 9.3.2) whose status otherwise allows
     *   content and optional trailers (RFC 9113 section 8.1);
     * - `None` otherwise (including informational 1xx responses and missing/duplicate `:status` blocks, which fall
     *   through to `ResponseParsing`).
     */
    protected def contentFreeResponseAllowsTrailers(frame: ParsedHeadersFrame): Option[Boolean] =
      if (frame.headerParseErrorDetails.isDefined) None
      else {
        var status: String = null
        var duplicateStatus = false
        val it = frame.keyValuePairs.iterator
        while (it.hasNext && !duplicateStatus) {
          it.next() match {
            case (":status", value: String) =>
              if (status eq null) status = value
              else duplicateStatus = true
            case _ =>
          }
        }
        if ((status eq null) || duplicateStatus) None
        else if (isContentFreeFinalStatus(status)) Some(false)
        else if (headRequestStreamIds.contains(frame.streamId) && Http2ResponseStatus.isFinal(status)) Some(true)
        else None
      }

    /**
     * The number of DATA bytes the `content-length` of a response announces, or -1 if it announces none. The
     * `content-length` of a response to HEAD and of a 304 describes the content a GET would have received (RFC 9110
     * section 8.6), and all content-free final responses are handled by `ReceivingNoContent`. An informational (1xx)
     * response announces nothing either: one that ends the stream is malformed, which `ResponseParsing` reports as a
     * connection error once it sees the END_STREAM flag.
     */
    private def announcedResponseLength(frame: ParsedHeadersFrame, contentFree: Boolean): Long =
      if (contentFree || headRequestStreamIds.contains(frame.streamId) ||
        isInformationalResponse(frame)) -1L
      else declaredContentLength(frame)

    private def isInformationalResponse(frame: ParsedHeadersFrame): Boolean =
      frame.keyValuePairs.exists {
        case (":status", status: String) => Http2ResponseStatus.isInformational(status)
        case _                           => false
      }

    protected def contentLengthMismatch(streamId: Int): EntityStreamException =
      EntityStreamException(ErrorInfo(
        s"HTTP/2 ${if (isServer) "request" else "response"} content does not match its content-length",
        s"The DATA frames received on stream $streamId do not add up to the declared content-length."))

    protected def expectIncomingStream(
        event: StreamFrameEvent,
        nextStateEmpty: StreamState,
        nextStateStream: IncomingStreamBuffer => StreamState,
        correlationAttributes: Map[AttributeKey[?], ?] = Map.empty,
        noContentState: Boolean => Option[StreamState] = _ => None): StreamState =
      event match {
        case frame: ParsedHeadersFrame if !isServer && !frame.endStream && frame.keyValuePairs.exists {
              case (":status", status: String) =>
                Http2ResponseStatus.isInformational(status) && status != "101"
              case _ => false
            } =>
          // Fully parse each informational section in the HTTP layer before filtering it from delivery.
          // There is no per-stream count limit on informational responses before the final response.
          // Keep waiting for the final response without changing an ongoing request upload.
          dispatchSubstream(frame, Left(ByteString.empty), correlationAttributes)
          this

        case frame @ ParsedHeadersFrame(streamId, endStream, _, _, _) =>
          val isConnect = isServer && acceptConnectRequests && frame.keyValuePairs.exists {
            case (name, value) => name == ":method" && (value eq HttpMethods.CONNECT)
          }
          if (isServer && isHeadRequest(frame)) headRequestStreamIds += streamId
          // Looked up once, as it scans the field block.
          val contentFree = if (isServer) None else contentFreeResponseAllowsTrailers(frame)
          val noContentAllowsTrailers = if (endStream) None else contentFree
          val contentLength =
            if (isServer) if (isConnect) -1L else declaredContentLength(frame)
            else announcedResponseLength(frame, contentFree.isDefined)
          if (!endStream && contentLength >= 0) remainingContentLength.update(streamId, contentLength)
          // Resolve the expectation before collecting or exposing any entity data. It is an
          // informational field block, not the start of the final response substream.
          if (isServer && !endStream && shouldSendContinue(frame))
            multiplexer.pushControlFrame(
              ParsedHeadersFrame(streamId, endStream = false, Seq(":status" -> "100"), None, None))
          if (endStream && contentLength > 0 && !isServer) {
            // The response ends without the content its `content-length` announces. The request is still waiting for
            // a response, so hand it over with an entity that fails, as if the stream had ended a moment later.
            dispatchSubstream(frame.copy(endStream = false), Right(Source.failed(contentLengthMismatch(streamId))),
              correlationAttributes)
            if (nextStateEmpty != Closed) {
              // the request is still being sent: stop it
              nextStateEmpty.shutdown(contentLengthMismatch(streamId))
              multiplexer.pushControlFrame(RstStreamFrame(streamId, ErrorCode.PROTOCOL_ERROR))
            }
            Closed
          } else if (endStream && contentLength > 0) {
            // the request ends without the content its `content-length` announces, so it is malformed
            resetForPeerError(streamId, ErrorCode.PROTOCOL_ERROR)
            Closed
          } else {
            val messageAttributes =
              if (isConnect) {
                val token = new Http2ConnectData.Acceptance
                connectRequests.put(streamId, token)
                correlationAttributes.updated(Http2ConnectData.acceptance, token)
              } else correlationAttributes
            if (endStream) {
              dispatchSubstream(frame, Left(ByteString.empty), messageAttributes)
              nextStateEmpty
            } else
              noContentAllowsTrailers.flatMap(noContentState) match {
                case Some(noContent) =>
                  // A content-free response can end in a later empty DATA frame (or, for HEAD, a trailing HEADERS frame).
                  // Expose its known-empty entity now, but keep the wire stream alive until END_STREAM, without creating
                  // an unconsumed entity source.
                  dispatchSubstream(frame, Left(ByteString.empty), correlationAttributes)
                  noContent
                case None =>
                  if (!isConnect && settings.minCollectStrictEntitySize > 0)
                    CollectingIncomingData(frame, correlationAttributes, ByteString.empty, extraInitialWindow = 0)
                  else
                    dispatchStream(streamId, frame, messageAttributes, nextStateStream)
              }
          }

        case x => receivedUnexpectedFrame(x)
      }

    protected def dispatchStream(
        streamId: Int,
        headers: ParsedHeadersFrame,
        correlationAttributes: Map[AttributeKey[?], ?],
        nextStateStream: IncomingStreamBuffer => StreamState): StreamState =
      dispatchCollectedStream(streamId, headers, ByteString.empty, Http2Protocol.InitialWindowSize,
        correlationAttributes,
        nextStateStream)

    protected def dispatchCollectedStream(
        streamId: Int,
        headers: ParsedHeadersFrame,
        initialData: ByteString,
        initialStreamWindow: Int,
        correlationAttributes: Map[AttributeKey[?], ?],
        nextStateStream: IncomingStreamBuffer => StreamState): StreamState = {
      val subSource = new SubSourceOutlet[Any](s"substream-out-$streamId")
      val buffer = new IncomingStreamBuffer(streamId, subSource,
        correlationAttributes.contains(Http2ConnectData.acceptance))
      if (initialData.nonEmpty || initialStreamWindow != Http2Protocol.InitialWindowSize)
        buffer.initWithCollectedData(initialData, initialStreamWindow)
      dispatchStreamingSubstream(headers, Source.fromGraph(subSource.source), correlationAttributes, buffer)
      nextStateStream(buffer)
    }

    def pullNextFrame(maxSize: Int): (StreamState, PullFrameResult) =
      throw new IllegalStateException(s"pullNextFrame not supported in state $stateName")
    def incomingStreamPulled(): StreamState =
      throw new IllegalStateException(s"incomingStreamPulled not supported in state $stateName")

    /** Called to cleanup any state when the connection is torn down */
    final def shutdown(): Unit = shutdown(connectionCancellationCause)

    /** Called to cleanup any state. An entity that is still being sent is cancelled with `cancellationCause`. */
    def shutdown(cancellationCause: Throwable): Unit = ()
  }

  case object Idle extends StreamState {
    def handle(event: StreamFrameEvent): StreamState =
      if (event.isInstanceOf[ParsedHeadersFrame] && activeStreamCount() > settings.maxConcurrentStreams) {
        // When trying to open a new Stream, if that op would exceed the maxConcurrentStreams, then refuse the op
        debug("Peer trying to open stream that would exceed `maxConcurrentStreams`, refusing stream")
        multiplexer.pushControlFrame(RstStreamFrame(event.streamId, ErrorCode.REFUSED_STREAM))
        Closed
      } else
        expectIncomingStream(event, HalfClosedRemoteWaitingForOutgoingStream(0), OpenReceivingDataFirst(_, 0))

    override def handleOutgoingCreated(
        outStream: OutStream, correlationAttributes: Map[AttributeKey[?], ?]): StreamState =
      OpenSendingData(outStream, correlationAttributes)
    override def handleOutgoingCreatedAndFinished(correlationAttributes: Map[AttributeKey[?], ?]): StreamState =
      HalfClosedLocalWaitingForPeerStream(correlationAttributes)
  }

  /** Special state that allows collecting some incoming data before dispatching it either as strict or streamed entity */
  case class CollectingIncomingData(
      headers: ParsedHeadersFrame,
      correlationAttributes: Map[AttributeKey[?], ?],
      collectedData: ByteString,
      extraInitialWindow: Int,
      outstandingStreamWindow: Int = Http2Protocol.InitialWindowSize) extends ReceivingData {

    override protected def onDataFrame(dataFrame: DataFrameEvent): StreamState = {
      val remainingWindow = outstandingStreamWindow - dataFrame.sizeInWindow
      if (remainingWindow < 0) {
        totalBufferedData -= collectedData.length + dataFrame.payload.length
        rejectStreamWindow(dataFrame.streamId)
      } else {
        val newData = collectedData ++ dataFrame.payload
        if (dataFrame.endStream)
          finishCollectedData(newData)
        else {
          val nextWindow = replenishDiscardedPadding(dataFrame, remainingWindow, newData.length)
          if (newData.length >= settings.minCollectStrictEntitySize)
            dispatchCollectedStream(dataFrame.streamId, headers, newData, nextWindow, correlationAttributes,
              OpenReceivingDataFirst(_, extraInitialWindow))
          else
            copy(collectedData = newData, outstandingStreamWindow = nextWindow)
        }
      }
    }

    override protected def onTrailer(parsedHeadersFrame: ParsedHeadersFrame): StreamState =
      if (!parsedHeadersFrame.endStream) {
        totalBufferedData -= collectedData.length
        pushGOAWAY(ErrorCode.PROTOCOL_ERROR, "Got unexpected mid-stream HEADERS frame")
        Closed
      } else if (isMalformedTrailer(parsedHeadersFrame)) {
        // RFC 9113 section 8.1.1: a malformed trailer section is a stream error of type PROTOCOL_ERROR.
        totalBufferedData -= collectedData.length
        resetForPeerError(parsedHeadersFrame.streamId, ErrorCode.PROTOCOL_ERROR)
        if (collectedData.nonEmpty) reconcileConnectionReceiveCredit()
        Closed
      } else {
        // RFC 9113 section 8.1: trailing HEADERS end the stream without adding to its strict entity.
        val hadCollectedData = collectedData.nonEmpty
        val nextState = finishCollectedData(collectedData)
        // Unlike the final DATA path, the caller does not reconcile connection credit.
        if (hadCollectedData) reconcileConnectionReceiveCredit()
        nextState
      }

    private def finishCollectedData(data: ByteString): StreamState = {
      totalBufferedData -= data.length
      dispatchSubstream(headers, Left(data), correlationAttributes)
      HalfClosedRemoteWaitingForOutgoingStream(extraInitialWindow)
    }

    override protected def incrementWindow(delta: Int): StreamState =
      if (overflowsExtraInitialWindow(extraInitialWindow, delta)) {
        // the data collected so far is dropped with the stream
        totalBufferedData -= collectedData.length
        val nextState = rejectStreamWindow(headers.streamId)
        if (collectedData.nonEmpty) reconcileConnectionReceiveCredit()
        nextState
      } else copy(extraInitialWindow = extraInitialWindow + delta)
    // the data collected so far is dropped together with this state, so stop reserving connection-level window for it
    override protected def onRstStreamFrame(rstStreamFrame: RstStreamFrame): StreamState = {
      totalBufferedData -= collectedData.length
      Closed
    }
    // nothing has been dispatched yet, only the collected data has to be released
    override protected def failIncoming(cause: Throwable): Unit =
      totalBufferedData -= collectedData.length
  }
  case class OpenReceivingDataFirst(buffer: IncomingStreamBuffer, extraInitialWindow: Int = 0)
      extends ReceivingDataWithBuffer(HalfClosedRemoteWaitingForOutgoingStream(extraInitialWindow)) {
    override def handleOutgoingCreated(
        outStream: OutStream, correlationAttributes: Map[AttributeKey[?], ?]): StreamState =
      // cannot overflow, the sum was checked for every WINDOW_UPDATE and for every change of the initial window
      Open(buffer, outStream).increaseWindow(extraInitialWindow)
    override def handleOutgoingCreatedAndFinished(correlationAttributes: Map[AttributeKey[?], ?]): StreamState =
      buffer.responseEnded(correlationAttributes.contains(RequestErrorFlow.MalformedRequestKey))
    override def handleOutgoingEnded(): StreamState = Closed

    override def incrementWindow(delta: Int): StreamState =
      if (overflowsExtraInitialWindow(extraInitialWindow, delta))
        closeOnLocalReset(this, buffer.streamId, ErrorCode.FLOW_CONTROL_ERROR)
      else copy(extraInitialWindow = extraInitialWindow + delta)
  }
  trait Sending extends StreamState { self: Product =>
    protected def outStream: OutStream

    final def cancelSending(cause: Throwable): Unit = outStream.cancelStream(cause)

    override def pullNextFrame(maxSize: Int): (StreamState, PullFrameResult) = {
      val frame = outStream.nextFrame(maxSize)

      val res =
        outStream.endStreamIfPossible() match {
          case Some(trailer) =>
            PullFrameResult.SendFrameAndTrailer(frame, trailer)
          case None =>
            PullFrameResult.SendFrame(frame, outStream.canSend)
        }

      val nextState =
        if (outStream.isDone) this.handleOutgoingEnded()
        else this

      // The code to end the request with if the response ends with this frame and nobody is going to read the rest of
      // the request, see `retireRequestStream`.
      val retireWith: Option[ErrorCode] =
        if (!outStream.isDone || nextState == Closed) None
        else if (malformedRequestStreamIds.remove(outStream.streamId)) Some(ErrorCode.PROTOCOL_ERROR)
        else if (isAbandonedRequest(nextState)) Some(ErrorCode.NO_ERROR)
        else None

      retireWith match {
        case Some(errorCode) =>
          // This runs while the multiplexer is pulling the frame, so nothing can be pushed from here: the RST_STREAM
          // and the connection-level WINDOW_UPDATE for the released data are returned with the frame, and are sent
          // after it - and after the trailer of the response, if it has one - in this order.
          val (lastFrame, trailer) = res match {
            case PullFrameResult.SendFrameAndTrailer(frame, trailer) => (frame, trailer :: Nil)
            case PullFrameResult.SendFrame(frame, _)                 => (frame, Nil)
            case PullFrameResult.SendFrameAndControlFrames(frame, _) => (frame, Nil) // not produced above
          }
          val bufferedBeforeRelease = totalBufferedData
          nextState.shutdown()
          val reset =
            if (nextState.peerEndedStream) Nil
            else RstStreamFrame(outStream.streamId, errorCode) :: Nil
          val credit =
            if (totalBufferedData < bufferedBeforeRelease) takeConnectionReceiveCredit().toList
            else Nil
          trailer ::: reset ::: credit match {
            case Nil           => (Closed, res)
            case controlFrames => (Closed, PullFrameResult.SendFrameAndControlFrames(lastFrame, controlFrames))
          }
        case None => (nextState, res)
      }
    }

    def handleWindowUpdate(windowUpdate: WindowUpdateFrame): StreamState =
      increaseWindow(windowUpdate.windowSizeIncrement)

    override def handleOutgoingFailed(cause: Throwable): StreamState = Closed

    abstract override def shutdown(cancellationCause: Throwable): Unit = {
      outStream.cancelStream(cancellationCause)
      super.shutdown(cancellationCause)
    }

    def applyInitialWindowDelta(delta: Int): Boolean = outStream.increaseWindow(delta)

    def increaseWindow(delta: Int): StreamState = {
      if (outStream.increaseWindow(delta)) this
      else closeOnLocalReset(this, outStream.streamId, ErrorCode.FLOW_CONTROL_ERROR)
    }
  }

  case class OpenSendingData(outStream: OutStream, correlationAttributes: Map[AttributeKey[?], ?]) extends StreamState
      with Sending {
    override def handle(event: StreamFrameEvent): StreamState = event match {
      case _: ParsedHeadersFrame =>
        expectIncomingStream(event, HalfClosedRemoteSendingData(outStream), Open(_, outStream), correlationAttributes,
          allowTrailers => Some(OpenReceivingNoContent(outStream, allowTrailers)))
      case w: WindowUpdateFrame =>
        handleWindowUpdate(w)
      case r: RstStreamFrame =>
        outStream.cancelStream(resetCancellationCause(r))
        dispatchClientStreamFailure(r, correlationAttributes)
        Closed
      case _ => receivedUnexpectedFrame(event)
    }

    override def handleOutgoingFailed(cause: Throwable): StreamState = {
      if (!isServer) onClientUploadFailedBeforeFinalHeaders(cause)
      super.handleOutgoingFailed(cause)
    }

    override def handleOutgoingEnded(): StreamState = HalfClosedLocalWaitingForPeerStream(correlationAttributes)
  }
  case class HalfClosedLocalWaitingForPeerStream(correlationAttributes: Map[AttributeKey[?], ?]) extends StreamState {
    override def handle(event: StreamFrameEvent): StreamState = event match {
      case _: WindowUpdateFrame =>
        // We're not planning on sending any data on this stream anymore, so we don't care about window updates.
        this
      case r: RstStreamFrame =>
        // An error of this stream only (RFC 9113 section 5.4.2), the connection and its other streams carry on.
        dispatchClientStreamFailure(r, correlationAttributes)
        Closed
      case _ =>
        expectIncomingStream(event, Closed, HalfClosedLocal(_), correlationAttributes,
          allowTrailers => Some(HalfClosedLocalReceivingNoContent(event.streamId, allowTrailers)))
    }
  }

  /** Receives the wire termination of a content-free (HEAD or 204/205/304) response whose known-empty entity has already been delivered. */
  sealed abstract class ReceivingNoContent extends ReceivingData { self: Product =>
    protected def streamId: Int
    protected def allowTrailers: Boolean
    protected def afterRemoteEnd: StreamState
    protected def outstandingStreamWindow: Int
    protected def withStreamWindow(window: Int): StreamState

    private def closeAbruptly(cause: Throwable): StreamState = {
      shutdown(cause)
      multiplexer.dequeueOutStream(streamId)
      Closed
    }

    private def rejectContent(): StreamState = {
      shutdown(new LocallyResetStreamException(streamId, ErrorCode.PROTOCOL_ERROR))
      multiplexer.pushControlFrame(RstStreamFrame(streamId, ErrorCode.PROTOCOL_ERROR))
      multiplexer.dequeueOutStream(streamId)
      Closed
    }

    override protected def onDataFrame(frame: DataFrameEvent): StreamState = {
      // ReceivingData accounted for these bytes; this state does not retain a body buffer.
      totalBufferedData -= frame.payload.length
      if (frame.payload.nonEmpty) rejectContent()
      else {
        val remainingWindow = outstandingStreamWindow - frame.sizeInWindow
        if (remainingWindow < 0) rejectStreamWindow(frame.streamId)
        else if (frame.endStream) afterRemoteEnd
        else if (frame.paddingSize == 0) this
        else withStreamWindow(replenishDiscardedPadding(frame, remainingWindow, bufferedData = 0))
      }
    }

    override protected def onTrailer(frame: ParsedHeadersFrame): StreamState =
      if (!allowTrailers) rejectContent()
      else if (!frame.endStream) {
        pushGOAWAY(ErrorCode.PROTOCOL_ERROR, "Got unexpected mid-stream HEADERS frame")
        closeAbruptly(connectionCancellationCause)
      } else {
        // RFC 9113 section 8.1 allows an optional trailing HEADERS frame with END_STREAM on a HEAD response;
        // its known-empty entity was already delivered on the initial HEADERS frame, so drop the trailer fields.
        // `handle` has already reset the stream if the trailer section is malformed.
        afterRemoteEnd
      }
    override protected def onRstStreamFrame(frame: RstStreamFrame): StreamState =
      closeAbruptly(resetCancellationCause(frame))
  }

  case class HalfClosedLocalReceivingNoContent(
      streamId: Int,
      allowTrailers: Boolean,
      outstandingStreamWindow: Int = Http2Protocol.InitialWindowSize) extends ReceivingNoContent {
    override protected def afterRemoteEnd: StreamState = Closed
    override protected def withStreamWindow(window: Int): StreamState = copy(outstandingStreamWindow = window)
    override protected def incrementWindow(delta: Int): StreamState = this
  }

  case class OpenReceivingNoContent(
      outStream: OutStream,
      allowTrailers: Boolean,
      outstandingStreamWindow: Int = Http2Protocol.InitialWindowSize) extends ReceivingNoContent with Sending {
    override protected def streamId: Int = outStream.streamId
    override protected def afterRemoteEnd: StreamState = HalfClosedRemoteSendingData(outStream)
    override protected def withStreamWindow(window: Int): StreamState = copy(outstandingStreamWindow = window)
    override protected def incrementWindow(delta: Int): StreamState = increaseWindow(delta)
    override def handleOutgoingEnded(): StreamState =
      HalfClosedLocalReceivingNoContent(streamId, allowTrailers, outstandingStreamWindow)
  }

  sealed abstract class ReceivingData extends StreamState { self: Product =>
    def handle(event: StreamFrameEvent): StreamState = event match {
      case d: DataFrameEvent =>
        outstandingConnectionLevelWindow -= d.sizeInWindow
        totalBufferedData += d.payload.length // padding is not retained in the entity buffer

        if (outstandingConnectionLevelWindow < 0) {
          pushGOAWAY(ErrorCode.FLOW_CONTROL_ERROR, "Received more data than connection-level window would allow")
          shutdown()
          Closed
        } else {
          val nextState =
            if (violatesContentLength(d.streamId, d.payload.length, d.endStream)) {
              // ReceivingData accounted for these bytes, but they are dropped with the stream
              totalBufferedData -= d.payload.length
              rejectContentLength(d.streamId, d.endStream)
            } else onDataFrame(d)

          reconcileConnectionReceiveCredit()
          nextState
        }
      case r: RstStreamFrame =>
        val bufferedBeforeReset = totalBufferedData
        val nextState = onRstStreamFrame(r)
        // Both a collecting request and a dispatched entity may release buffered bytes here.
        if (totalBufferedData < bufferedBeforeReset && !isClientReadClosed) reconcileConnectionReceiveCredit()
        nextState

      case h: ParsedHeadersFrame if h.endStream && violatesContentLength(h.streamId, 0, endStream = true) =>
        val nextState = rejectContentLength(h.streamId, endStream = true)
        // Reconcile shared credit after local cleanup, before the stream is removed.
        reconcileConnectionReceiveCredit()
        nextState

      case h: ParsedHeadersFrame if !isServer && h.endStream && !peerEndedStream && isMalformedTrailer(h) =>
        // RFC 9113 section 8.1.1: a malformed trailer section is a stream error of type PROTOCOL_ERROR. A HEADERS frame
        // that does not end the stream, or that follows its end, is a connection error and is left to `onTrailer`.
        // A server only checks the trailers of a request it collects, see `CollectingIncomingData`.
        val nextState = rejectIncoming(h.streamId, malformedResponseTrailers(h), resetStream = !closedByBothSides)
        reconcileConnectionReceiveCredit()
        nextState

      case h: ParsedHeadersFrame =>
        onTrailer(h)

      case w: WindowUpdateFrame =>
        incrementWindow(w.windowSizeIncrement)

      case _ => receivedUnexpectedFrame(event)
    }

    /**
     * RFC 9113 section 8.1: trailers must not include pseudo-header fields. Sections 8.2.1 and 8.2.2: neither an
     * invalid field, which decompression reports as a parse error, nor a connection-specific one may be accepted.
     * Decompression already checks the TE value of a request; a response must not have the field at all.
     */
    protected final def isMalformedTrailer(parsedHeadersFrame: ParsedHeadersFrame): Boolean =
      parsedHeadersFrame.headerParseErrorDetails.isDefined ||
      parsedHeadersFrame.keyValuePairs.exists {
        case ("connection" | "proxy-connection" | "keep-alive" | "transfer-encoding" | "upgrade", _) => true
        case ("te", _)                                                                               => !isServer
        case (name, _)                                                                               => name.startsWith(":")
      }

    private def malformedResponseTrailers(frame: ParsedHeadersFrame): EntityStreamException = {
      val detail = frame.headerParseErrorDetails match {
        case Some(error) => error.summary
        case None        =>
          frame.keyValuePairs.collectFirst {
            case (name, _) if name.startsWith(":") => s"Pseudo-header '$name' is not allowed in a trailer section."
          }.getOrElse("A connection-specific header field is not allowed in a trailer section.")
      }
      EntityStreamException(ErrorInfo("Malformed HTTP/2 response trailer section", detail))
    }

    /** A client that has sent its whole request and now sees the end of the response: the stream is closed. */
    private def closedByBothSides: Boolean = !isServer && this.isInstanceOf[HalfClosedLocal]

    /**
     * The DATA received does not add up to the declared `content-length` (RFC 9113 section 8.1.1): fail the entity,
     * stop sending on the stream and reset it with PROTOCOL_ERROR. The connection and its other streams carry on.
     *
     * A client that has sent its whole request does not reset a response that has ended as well: the stream is closed
     * on the wire then, and nothing but PRIORITY may be sent on it (section 5.1).
     */
    private def rejectContentLength(streamId: Int, endStream: Boolean): StreamState =
      rejectIncoming(streamId, contentLengthMismatch(streamId), resetStream = !(endStream && closedByBothSides))

    private def rejectIncoming(streamId: Int, cause: Throwable, resetStream: Boolean): StreamState = {
      failIncoming(cause)
      shutdown(cause)
      if (resetStream) resetForPeerError(streamId, ErrorCode.PROTOCOL_ERROR)
      multiplexer.dequeueOutStream(streamId)
      Closed
    }

    /** Replenishes receive credit for discarded padding without waiting for application demand. */
    protected final def replenishDiscardedPadding(frame: DataFrameEvent, window: Int, bufferedData: Int): Int =
      if (frame.paddingSize == 0) window
      else {
        // The connection part is updated after handling DATA, whether or not an entity has been dispatched.
        val increment = flowController.onStreamDataDispatched(
          outstandingConnectionLevelWindow, totalBufferedData, window, bufferedData).streamLevel
        if (increment > 0) multiplexer.pushControlFrame(WindowUpdateFrame(frame.streamId, increment))
        window + increment
      }

    protected final def rejectStreamWindow(streamId: Int): StreamState = {
      shutdown(new LocallyResetStreamException(streamId, ErrorCode.FLOW_CONTROL_ERROR))
      resetForPeerError(streamId, ErrorCode.FLOW_CONTROL_ERROR)
      multiplexer.dequeueOutStream(streamId)
      Closed
    }

    /** Fails what the application sees of the incoming data with `cause`, and releases what is buffered of it */
    protected def failIncoming(cause: Throwable): Unit = ()

    protected def onDataFrame(dataFrame: DataFrameEvent): StreamState
    protected def onTrailer(parsedHeadersFrame: ParsedHeadersFrame): StreamState
    protected def incrementWindow(delta: Int): StreamState
    protected def onRstStreamFrame(rstStreamFrame: RstStreamFrame): StreamState
  }
  sealed abstract class ReceivingDataWithBuffer(afterEndStreamReceived: StreamState) extends ReceivingData {
    self: Product =>
    protected def buffer: IncomingStreamBuffer

    /** Hands the tunnel to the application, unless it has already cancelled the input of the tunnel. */
    final def acceptConnect(): Boolean = buffer.acceptConnect()

    final def rejectConnect(): Unit = buffer.rejectConnect()

    // A reset or downstream cancellation can also mark the buffer closed, but closes its outlet as well.
    final def hasCompletedResponseToDrain: Boolean = buffer.receivedEndStream && !buffer.isDone

    final def ownsBuffer(other: IncomingStreamBuffer): Boolean = buffer eq other

    /**
     * The parser dropped the source of this response, so the application can never pull or cancel it. The wire side
     * still has to end before the stream can be released, see `IncomingStreamBuffer.markResponseBodyNotExposed`.
     */
    final def handleResponseBodyNotExposed(): StreamState = {
      buffer.markResponseBodyNotExposed()
      afterBufferEvent
    }

    /**
     * Settles the buffer after a local reset instead of orphaning it: a completed unread response stays readable in
     * the draining state, anything else is failed so a later pull cannot hit the closed state machine. That includes
     * every request entity of a server.
     */
    final def settleAfterLocalReset(streamId: Int, code: ErrorCode): StreamState =
      if (!isServer && hasCompletedResponseToDrain) DrainingCompletedClientResponse(buffer)
      else {
        val bufferedBeforeReset = totalBufferedData
        buffer.fail(new LocallyResetStreamException(streamId, code))
        // The other streams of the connection need the credit of the data that is dropped here.
        if (totalBufferedData < bufferedBeforeReset && !isClientReadClosed) reconcileConnectionReceiveCredit()
        Closed
      }

    // the state is kept until the buffered data has been read, which can be after the peer's END_STREAM
    override def peerEndedStream: Boolean = buffer.receivedEndStream

    final def finishSendingForClientReadClosed(): StreamState = {
      this match {
        case sending: Sending => sending.cancelSending(connectionCancellationCause)
        case _                =>
      }
      HalfClosedLocal(buffer)
    }

    override protected def onDataFrame(dataFrame: DataFrameEvent): StreamState =
      if (buffer.onDataFrame(dataFrame)) afterBufferEvent
      else {
        // The frame did not fit the stream-level window. That is an error of this stream only (RFC 9113, section
        // 6.9.1), and resetting the stream closes it in both directions (section 5.1): whatever this state still
        // holds is shut down - the entity, and a response that is being sent or still expected from the application
        // - so that nothing else goes out on the stream after its RST_STREAM. Going on to the state that follows the
        // end of the peer's data would instead keep the stream open for the response.
        // ReceivingData accounted for these bytes, but they are dropped with the stream
        totalBufferedData -= dataFrame.payload.length
        rejectStreamWindow(dataFrame.streamId)
      }
    override protected def onTrailer(parsedHeadersFrame: ParsedHeadersFrame): StreamState =
      if (buffer.isRegularConnect) {
        val bufferedBeforeRelease = totalBufferedData
        val cause = new Http2Compliance.Http2ProtocolException(
          ErrorCode.PROTOCOL_ERROR,
          s"Peer sent trailing headers on CONNECT stream ${parsedHeadersFrame.streamId}")
        failIncoming(cause)
        this match {
          case sending: Sending => sending.cancelSending(cause)
          case _                =>
        }
        if (totalBufferedData < bufferedBeforeRelease) reconcileConnectionReceiveCredit()
        resetForPeerError(parsedHeadersFrame.streamId, ErrorCode.PROTOCOL_ERROR)
        Closed
      } else {
        buffer.onTrailingHeaders(parsedHeadersFrame)
        afterBufferEvent
      }

    override protected def onRstStreamFrame(rstStreamFrame: RstStreamFrame): StreamState =
      if (!isServer && rstStreamFrame.errorCode == ErrorCode.NO_ERROR && hasCompletedResponseToDrain) {
        // RFC 9113 section 8.1: the peer can stop the request upload after sending a complete response.
        DrainingCompletedClientResponse(buffer)
      } else {
        buffer.onRstStreamFrame(rstStreamFrame)
        Closed
      }

    override protected def failIncoming(cause: Throwable): Unit = buffer.fail(cause)

    override def incomingStreamPulled(): StreamState = {
      buffer.dispatchNextChunk()
      afterBufferEvent
    }

    override def shutdown(cancellationCause: Throwable): Unit = {
      buffer.shutdown()
      super.shutdown(cancellationCause)
    }

    def incrementWindow(delta: Int): StreamState

    def afterBufferEvent: StreamState = if (buffer.isDone) afterEndStreamReceived else this
  }

  // on the incoming side there's (almost) no difference between Open and HalfClosedLocal
  case class Open(buffer: IncomingStreamBuffer, outStream: OutStream)
      extends ReceivingDataWithBuffer(HalfClosedRemoteSendingData(outStream)) with Sending {
    override def handleOutgoingEnded(): StreamState =
      buffer.responseEnded(malformedRequestStreamIds.contains(buffer.streamId))

    override def handleOutgoingFailed(cause: Throwable): StreamState = {
      // The reset sent for the failure ends the tunnel in both directions, so tell the application's reader as well.
      if (buffer.isRegularConnect) buffer.failFromLocalUpload(cause)
      super.handleOutgoingFailed(cause)
    }

    override protected def onRstStreamFrame(rstStreamFrame: RstStreamFrame): StreamState = {
      val nextState = super.onRstStreamFrame(rstStreamFrame)
      outStream.cancelStream(resetCancellationCause(rstStreamFrame))
      nextState
    }
    override def incrementWindow(delta: Int): StreamState = {
      if (outStream.increaseWindow(delta)) this
      else closeOnLocalReset(this, outStream.streamId, ErrorCode.FLOW_CONTROL_ERROR)
    }
  }

  /**
   * We have closed the outgoing stream, but the incoming stream is still going.
   */
  case class HalfClosedLocal(buffer: IncomingStreamBuffer) extends ReceivingDataWithBuffer(Closed) {
    override def incrementWindow(delta: Int): StreamState = this // no op, already finished sending
  }

  // Wire-closed but still owns a completed response. Keep the usual closed-stream handling for peer frames:
  // the application can still consume its complete response after a local upload failure.
  case class DrainingCompletedClientResponse(buffer: IncomingStreamBuffer)
      extends ReceivingDataWithBuffer(Closed) {
    override def handle(event: StreamFrameEvent): StreamState = {
      val _ = Closed.handle(event)
      this
    }
    override def incrementWindow(delta: Int): StreamState = this
  }

  case class HalfClosedRemoteWaitingForOutgoingStream(extraInitialWindow: Int) extends StreamState {
    override def peerEndedStream: Boolean = true
    // FIXME: DRY with below
    override def handle(event: StreamFrameEvent): StreamState = event match {
      case r: RstStreamFrame    => Closed
      case w: WindowUpdateFrame =>
        if (overflowsExtraInitialWindow(extraInitialWindow, w.windowSizeIncrement)) {
          resetForPeerError(w.streamId, ErrorCode.FLOW_CONTROL_ERROR)
          Closed
        } else copy(extraInitialWindow = extraInitialWindow + w.windowSizeIncrement)
      case _ => receivedUnexpectedFrame(event)
    }

    override def handleOutgoingCreated(
        outStream: OutStream, correlationAttributes: Map[AttributeKey[?], ?]): StreamState =
      // cannot overflow, the sum was checked for every WINDOW_UPDATE and for every change of the initial window
      HalfClosedRemoteSendingData(outStream).increaseWindow(extraInitialWindow)
    override def handleOutgoingCreatedAndFinished(correlationAttributes: Map[AttributeKey[?], ?]): StreamState = Closed
  }

  /**
   * They have closed the incoming stream, but the outgoing stream is still going.
   */
  case class HalfClosedRemoteSendingData(outStream: OutStream) extends StreamState with Sending {
    override def peerEndedStream: Boolean = true
    def handle(event: StreamFrameEvent): StreamState = event match {
      case r: RstStreamFrame =>
        outStream.cancelStream(resetCancellationCause(r))
        Closed
      case w: WindowUpdateFrame => handleWindowUpdate(w)
      case _                    => receivedUnexpectedFrame(event)
    }

    override def handleOutgoingEnded(): StreamState = Closed
  }
  case object Closed extends StreamState {
    override def peerEndedStream: Boolean = true
    override def handleOutgoingEnded(): StreamState = this
    override def handleOutgoingFailed(cause: Throwable): StreamState = this

    def handle(event: StreamFrameEvent): StreamState = event match {
      case data: DataFrameEvent =>
        handleDiscardedData(data)
        this
      // Ignore these frames in the closed state (RFC 9113 section 5.1).
      case _: RstStreamFrame | _: WindowUpdateFrame =>
        this
      case _ =>
        receivedUnexpectedFrame(event)
    }
  }

  class IncomingStreamBuffer(val streamId: Int, outlet: SubSourceOutlet[Any], val isRegularConnect: Boolean = false)
      extends OutHandler with ClientResponseBodyRecipient {
    private var buffer: ByteString = ByteString.empty
    private var trailingHeaders: Option[HttpEntity.ChunkStreamPart] = None
    private var wasClosed: Boolean = false
    private var responseBodyNotExposedToApplication: Boolean = false
    private var connectAccepted: Boolean = false
    private var outstandingStreamWindow: Int = Http2Protocol.InitialWindowSize // adapt if we negotiate greater sizes by settings
    // set when a server application cancels the entity of a request it has not completely responded to yet
    private var abandoned: Boolean = false
    // set once the application has pulled the entity, which means that it has subscribed to it
    private var pulled: Boolean = false
    outlet.setHandler(this)

    def clientResponseBodyRecipient: ClientResponseBodyRecipient = {
      // Initialize the callback on the owning stage, before handing this recipient to the parser.
      val _ = responseBodyNotExposed
      this
    }

    override def onBodyNotExposed(): Unit = responseBodyNotExposed.invoke(this)

    /**
     * Nobody is going to read this response, so it must not wait for demand to finish: it is done as soon as the
     * peer has ended the stream, which can be before or after this is called (see `dispatchNextChunk`). Otherwise
     * the stream would take up one of the peer's concurrent streams for as long as the connection lives.
     */
    def markResponseBodyNotExposed(): Unit = {
      responseBodyNotExposedToApplication = true
      if (wasClosed) discardUnexposedCompletedResponse()
    }

    /** Returns `false` if the application has cancelled this side of the stream before it accepted the tunnel. */
    def acceptConnect(): Boolean = {
      connectAccepted = !abandoned
      connectAccepted
    }

    /**
     * Drops what the peer has sent and still sends, like for a request entity that the application has cancelled. The
     * stream is retired once the rejection has been sent. An application that still reads must not take the dropped
     * bytes for the end of the tunnel, so its source is failed.
     */
    def rejectConnect(): Unit = {
      if (!outlet.isClosed)
        outlet.fail(new IllegalStateException(s"The CONNECT request of stream [$streamId] was rejected")
          with NoStackTrace)
      abandonRequestEntity()
    }

    /** Whether the application cancelled the request entity while the stream was kept for the response. */
    def abandonedByApplication: Boolean = abandoned

    /**
     * The state after our side of the stream has ended while the peer's side is still open or unread. A malformed
     * request is retired right after this, so it does not need the timeout, nor does an entity that is being read or
     * that the application has cancelled.
     */
    def responseEnded(malformedRequest: Boolean): StreamState = {
      if (isServer && !isRegularConnect && !malformedRequest && !abandoned && !pulled && !outlet.isClosed &&
        scheduleRequestEntitySubscriptionTimeout(streamId))
        requestEntitySubscriptionTimeoutStreamIds += streamId
      HalfClosedLocal(this)
    }

    /**
     * Fails the entity for whoever subscribes to it later if nobody has subscribed to it so far, and reports whether
     * it did. `timeout` is only used for the message of that failure.
     */
    def failIfUnsubscribed(timeout: FiniteDuration): Boolean =
      !pulled && !outlet.isClosed && {
        outlet.timeout(timeout)
        if (outlet.isClosed) {
          // `SubSourceOutlet.timeout` marks the outlet closed without deregistering it from this stage, which would
          // keep it, and this buffer, referenced for as long as the connection lives. `fail` deregisters it; the
          // failure itself does not replace the subscription timeout a late subscriber gets.
          outlet.fail(new SubscriptionTimeoutException(s"Request entity of stream [$streamId] was not subscribed to"))
          true
        } else false
      }

    def onPull(): Unit = {
      if (!pulled) {
        pulled = true
        requestEntitySubscriptionTimeoutNoLongerDue(streamId)
      }
      incomingStreamPulled(streamId)
    }
    override def onDownstreamFinish(cause: Throwable): Unit = {
      debug(s"Incoming side of stream [$streamId]: cancelling because downstream finished")
      if (connectAccepted) abortAcceptedTunnel(cause)
      else
        streamStates.getOrNull(streamId) match {
          case _: OpenReceivingDataFirst | _: Open if isServer => abandonRequestEntity()
          case state                                           => resetCancelledStream(state, cause)
        }
    }

    /**
     * The application of a server does not want the rest of the request entity, and has not completely responded yet.
     * Resetting the stream now would close it for the response as well (RFC 9113, section 5.1), so that a response
     * the application comes up with next - like the 413 for an entity that turned out to be too large - could not be
     * sent. The stream is kept instead: what is buffered and what still arrives of the request is dropped, and the
     * stream is ended once the response has been sent (see `retireRequestStream`).
     *
     * The stream-level window is not replenished for dropped data, so the peer can send no more than what is left of
     * that window until then. Dropped data is given back to the connection-level window as usual.
     */
    private def abandonRequestEntity(): Unit = {
      abandoned = true
      val hadBufferedData = buffer.nonEmpty
      discardBuffer()
      trailingHeaders = None
      if (hadBufferedData) reconcileConnectionReceiveCredit()
      // the peer may have ended its request already, with data still waiting to be read: then this side is done
      updateState(streamId,
        {
          case receiving: ReceivingDataWithBuffer => receiving.afterBufferEvent
          case other                              => other
        }, "requestEntityCancelled")
    }

    private def resetCancelledStream(state: StreamState, cause: Throwable): Unit = {
      val readClosed = isClientReadClosed
      // Do not send another reset for an already wire-closed response or after a client read EOF.
      // RFC 9113, section 5.1: the stream is closed once both sides have ended it, and nothing but PRIORITY may be
      // sent on a closed stream. `state eq null` means the stream was already closed and removed from `streamStates`.
      // `HalfClosedLocal` means that this side has ended it, and `wasClosed` that the peer has as well - the stream is
      // only still here because data of it is buffered and unread. In the other states with `wasClosed` set this side
      // has not ended the stream, so the reset is still due there. A drained completed response (e.g. retained after a
      // local upload failure) has no live wire stream either.
      val closedByBothSides = wasClosed && state.isInstanceOf[HalfClosedLocal]
      if ((state ne null) && !isClientReadClosed && !state.isInstanceOf[DrainingCompletedClientResponse] &&
        !closedByBothSides) {
        // RFC 9113, section 8.1: a server that has sent a complete response asks the client to stop sending the rest
        // of the request with NO_ERROR. The client then knows that the response it got stands, which another code
        // does not tell it. A server is in `HalfClosedLocal` exactly when its response has ended.
        val errorCode =
          if (isServer && state.isInstanceOf[HalfClosedLocal]) ErrorCode.NO_ERROR
          else ErrorCode.CANCEL
        multiplexer.pushControlFrame(RstStreamFrame(streamId, errorCode))
      }
      // The stream is closed for the request as well, so stop sending a request entity. An `OutStream` that still produced
      // data for a stream that is gone would fail the connection. On a server `onDownstreamFinish` keeps a stream whose
      // response is not finished.
      state match {
        case sending: Sending => sending.cancelSending(cause)
        case _                =>
      }
      wasClosed = true
      val hadBufferedData = buffer.nonEmpty
      discardBuffer()
      trailingHeaders = None
      // Reconcile before removing the stream, which can finish a draining connection.
      if (hadBufferedData && !readClosed) reconcileConnectionReceiveCredit()
      // FIXME: go through state machine and don't manipulate vars directly here
      streamClosed(streamId)
    }

    private def abortAcceptedTunnel(cause: Throwable): Unit = {
      // A late subscriber may cancel after the stream has already been retired. Only its current owner
      // may stop the writer, use the stream ID on the wire, or release its slot.
      streamStates.getOrNull(streamId) match {
        case owner: ReceivingDataWithBuffer if owner.ownsBuffer(this) =>
          val localStillSending = owner match {
            case sending: Sending =>
              sending.cancelSending(cause)
              true
            case _ => false
          }
          val peerStillSending = !wasClosed
          val hadBufferedData = buffer.nonEmpty
          wasClosed = true
          discardBuffer()
          trailingHeaders = None
          if (!isClientReadClosed) {
            // If both directions have already finished on the wire, only local buffered input remains.
            if (localStillSending || peerStillSending)
              multiplexer.pushControlFrame(RstStreamFrame(streamId, ErrorCode.CANCEL))
            if (hadBufferedData) reconcileConnectionReceiveCredit()
          }
          streamClosed(streamId)
        case _ =>
      }
    }

    /**
     * Drops what is still buffered and releases the connection-level window it reserved. Without the release the
     * connection-level flow controller keeps counting these bytes as buffered forever, so it stops replenishing the
     * connection window and every stream on the connection eventually stalls.
     */
    private def discardBuffer(): Unit = {
      totalBufferedData -= buffer.length
      buffer = ByteString.empty
    }

    // an abandoned entity has no outlet any more, but the peer may still be sending the request
    def isDone: Boolean = outlet.isClosed && (!abandoned || wasClosed)
    def receivedEndStream: Boolean = wasClosed

    /** Transfer collected entity bytes and their already-accounted receive window without a second debit. */
    def initWithCollectedData(data: ByteString, window: Int): Unit = {
      buffer = data
      outstandingStreamWindow = window
    }

    /**
     * Returns `false` if the frame exceeds the stream-level window. The frame is not buffered then, and it is up to
     * the caller to reset and close the stream.
     */
    def onDataFrame(data: DataFrameEvent): Boolean =
      if (wasClosed) {
        pushGOAWAY(ErrorCode.PROTOCOL_ERROR, s"Received unexpected DATA frame after stream was already (half-)closed")
        shutdown()
        true
      } else {
        wasClosed = data.endStream

        outstandingStreamWindow -= data.sizeInWindow
        if (outstandingStreamWindow < 0) false
        else if (abandoned) {
          // nobody reads the entity any more: the data is dropped right away and no longer counts as buffered
          totalBufferedData -= data.payload.length
          true
        } else {
          buffer ++= data.payload
          debug(
            s"Received DATA ${data.sizeInWindow} for stream [$streamId], remaining window space now $outstandingStreamWindow, buffered: ${buffer.length}")
          dispatchNextChunk(replenishPadding = data.paddingSize != 0)
          true
        }
      }
    def onTrailingHeaders(headers: ParsedHeadersFrame): Unit = {
      if (!abandoned) trailingHeaders = wrapTrailingHeaders(headers)
      if (headers.endStream)
        // simulate end stream by empty dataframe, which takes nothing from the stream-level window
        onDataFrame(DataFrame(headers.streamId, endStream = true, ByteString.empty)): Unit
      else
        pushGOAWAY(Http2Protocol.ErrorCode.PROTOCOL_ERROR, "Got unexpected mid-stream HEADERS frame")
    }
    def onRstStreamFrame(rst: RstStreamFrame): Unit = {
      if (!outlet.isClosed) outlet.fail(new PeerClosedStreamException(rst.streamId, rst.errorCode))
      discardBuffer()
      trailingHeaders = None
      wasClosed = true
    }

    def dispatchNextChunk(): Unit = dispatchNextChunk(replenishPadding = false)

    private def dispatchNextChunk(replenishPadding: Boolean): Unit = {
      if (buffer.nonEmpty && outlet.isAvailable) {
        val dataSize = buffer.length min settings.requestEntityChunkSize
        outlet.push(buffer.take(dataSize))
        buffer = buffer.drop(dataSize)

        totalBufferedData -= dataSize

        debug(
          s"Dispatched chunk of $dataSize for stream [$streamId], remaining window space now $outstandingStreamWindow, buffered: ${buffer.length}")
        if (!isClientReadClosed) updateWindows()
      } else if (replenishPadding && !wasClosed && !isClientReadClosed) {
        updateWindows()
      }
      if (wasClosed && responseBodyNotExposedToApplication) discardUnexposedCompletedResponse()
      else if (buffer.isEmpty && wasClosed) {
        trailingHeaders match {
          case Some(trailer) =>
            if (outlet.isAvailable) {
              outlet.push(trailer)
              trailingHeaders = None
              outlet.complete()
            }
          case None =>
            outlet.complete()
        }

      }
    }

    private def updateWindows(): Unit = {
      val IncomingFlowController.WindowIncrements(connectionLevel, streamLevel) = flowController.onStreamDataDispatched(
        outstandingConnectionLevelWindow, totalBufferedData,
        outstandingStreamWindow, buffer.length)

      advertiseConnectionReceiveCredit(connectionLevel)
      if (streamLevel > 0 && !wasClosed /* No reason to update window on closed streams */ ) {
        multiplexer.pushControlFrame(WindowUpdateFrame(streamId, streamLevel))
        outstandingStreamWindow += streamLevel
      }

      debug(
        s"adjusting con-level window by $connectionLevel, stream-level window by $streamLevel, " +
        s"remaining window space now $outstandingStreamWindow, buffered: ${buffer.length}, " +
        s"remaining connection window space now $outstandingConnectionLevelWindow, total buffered: $totalBufferedData")
    }

    /**
     * Tears the incoming side of the stream down. Everything still buffered is dropped here, so it has to be released
     * from the connection-level accounting like on the other discard paths: the stream-level flow control error in
     * `onDataFrame` resets a single stream and leaves the connection running, so anything kept counted there would
     * stall the whole connection for good.
     */
    def shutdown(): Unit = fail(connectionWasAbortedException)

    def fail(cause: Throwable): Unit = {
      discardBuffer()
      trailingHeaders = None
      if (!outlet.isClosed) outlet.fail(cause)
    }

    def failFromLocalUpload(cause: Throwable): Unit = {
      val discardedData = buffer.nonEmpty
      fail(cause)
      // A live connection can advertise the freed connection credit to its other streams.
      if (discardedData && !isClientReadClosed) reconcileConnectionReceiveCredit()
    }

    private def discardUnexposedCompletedResponse(): Unit = {
      val discardedData = buffer.nonEmpty
      discardBuffer()
      trailingHeaders = None
      if (!outlet.isClosed) outlet.complete()
      if (discardedData && !isClientReadClosed) reconcileConnectionReceiveCredit()
    }
  }

  trait OutStream {
    def streamId: Int
    def canSend: Boolean

    /** Drops what is still buffered and cancels the entity with `cause` */
    def cancelStream(cause: Throwable): Unit
    def endStreamIfPossible(): Option[FrameEvent]
    def nextFrame(maxBytesToSend: Int): DataFrame
    def increaseWindow(delta: Int): Boolean
    def isDone: Boolean
  }
  object OutStream {
    def apply(sub: Http2SubStream): OutStream = {
      val info = new OutStreamImpl(sub.streamId, OptionVal.None, multiplexer.currentInitialWindow, sub.trailingHeaders)
      sub.data match {
        case Right(data) =>
          val subIn = new SubSinkInlet[Any](s"substream-in-${sub.streamId}")
          info.registerIncomingData(subIn)
          data.runWith(subIn.sink)(subFusingMaterializer)
        case Left(data) =>
          info.addAllData(data)
      }
      info
    }
  }
  final class OutStreamImpl(
      val streamId: Int,
      private var maybeInlet: OptionVal[SubSinkInlet[?]],
      var outboundWindowLeft: Int,
      var trailer: OptionVal[ParsedHeadersFrame]) extends InHandler with OutStream {
    private def inlet: SubSinkInlet[?] = maybeInlet.get

    private var buffer: ByteString = ByteString.empty
    private var upstreamClosed: Boolean = false
    private var isEnqueued: Boolean = false
    var endStreamSent: Boolean = false

    /** Designates whether nextFrame can be called to get the next frame. */
    def canSend: Boolean = buffer.nonEmpty && outboundWindowLeft > 0
    def isDone: Boolean = endStreamSent

    def enqueueIfPossible(): Unit =
      if (canSend && !isEnqueued) {
        isEnqueued = true
        enqueueOutStream(streamId)
      }

    def registerIncomingData(inlet: SubSinkInlet[?]): Unit = {
      require(!maybeInlet.isDefined)

      this.maybeInlet = OptionVal.Some(inlet)
      inlet.pull()
      inlet.setHandler(this)
    }
    def addAllData(data: ByteString): Unit = {
      require(buffer.isEmpty)
      buffer = data
      upstreamClosed = true
      enqueueIfPossible()
    }

    def nextFrame(maxBytesToSend: Int): DataFrame = {
      val toTake = maxBytesToSend min buffer.length min outboundWindowLeft
      val toSend = buffer.take(toTake)
      require(toSend.nonEmpty)

      outboundWindowLeft -= toTake
      buffer = buffer.drop(toTake)

      val endStream = upstreamClosed && buffer.isEmpty && trailer.isEmpty
      if (endStream) {
        endStreamSent = true
      } else
        maybePull()

      debug(
        s"[$streamId] sending ${toSend.length} bytes, endStream = $endStream, remaining buffer [${buffer.length}], remaining stream-level WINDOW [$outboundWindowLeft]")

      // Multiplexer will enqueue for us if we report more data being available
      // We cannot call `multiplexer.enqueueOutStream` from here because this is called from the multiplexer.
      isEnqueued = !isDone && canSend

      DataFrame(streamId, endStream, toSend)
    }

    private def readyToSendFinalFrame: Boolean = upstreamClosed && !endStreamSent && buffer.isEmpty

    def endStreamIfPossible(): Option[FrameEvent] =
      if (readyToSendFinalFrame) {
        val finalFrame = trailer.getOrElse(DataFrame(streamId, endStream = true, ByteString.empty))
        endStreamSent = true
        Some(finalFrame)
      } else
        None

    private def maybePull(): Unit =
      // TODO: Check that buffer is not too much over the limit (which we might warn the user about)
      //       The problem here is that backpressure will only work properly if batch elements like
      //       ByteString have a reasonable size.
      if (!upstreamClosed && buffer.length < multiplexer.maxBytesToBufferPerSubstream && !inlet.hasBeenPulled &&
        !inlet.isClosed)
        inlet.pull()

    /** Cleans up internal state (but not external) */
    private def cleanupStream(cause: Throwable): Unit = {
      buffer = ByteString.empty
      upstreamClosed = true
      endStreamSent = true
      maybeInlet match {
        case OptionVal.Some(inlet) => inlet.cancel(cause)
        case OptionVal.None        => // nothing to clean up
      }
    }

    def cancelStream(cause: Throwable): Unit = {
      cleanupStream(cause)
      if (isEnqueued) multiplexer.dequeueOutStream(streamId)
    }
    def bufferedBytes: Int = buffer.length

    // `increment` is negative only for a SETTINGS_INITIAL_WINDOW_SIZE decrease (via `applyInitialWindowDelta`).
    // WINDOW_UPDATE increments are always positive: frame parsing rejects others (`requirePositiveWindowUpdateIncrement`).
    override def increaseWindow(increment: Int): Boolean = {
      val newWindow = outboundWindowLeft.toLong + increment
      if (newWindow > Http2Protocol.MaxWindowSize) {
        false
      } else {
        outboundWindowLeft = newWindow.toInt
        debug(s"Updating window for $streamId by $increment to $outboundWindowLeft buffered bytes: $bufferedBytes")
        if (outboundWindowLeft <= 0 && isEnqueued) {
          // nothing can be sent until the window grows again: stop scheduling the stream, `enqueueIfPossible`
          // enqueues it again once a later increase makes it sendable
          multiplexer.dequeueOutStream(streamId)
          isEnqueued = false
        }
        enqueueIfPossible()
        true
      }
    }

    // external callbacks, need to make sure that potential stream state changing events are run through the state machine
    override def onPush(): Unit = {
      inlet.grab() match {
        case newData: ByteString              => buffer ++= newData
        case HttpEntity.Chunk(newData, _)     => buffer ++= newData
        case HttpEntity.LastChunk(_, headers) =>
          if (headers.nonEmpty && !trailer.isEmpty)
            log.warning(
              "Found both an attribute with trailing headers, and headers in the `LastChunk`. This is not supported.")
          trailer = OptionVal.Some(ParsedHeadersFrame(streamId, endStream = true,
            HttpMessageRendering.renderHeaders(headers, log, isServer, shouldRenderAutoHeaders = false,
              isTrailer = true, dateHeaderRendering = DateHeaderRendering.Unavailable), None, None))
      }

      maybePull()

      // else wait for more data being drained
      enqueueIfPossible() // multiplexer might call pullNextFrame which goes through the state machine => OK
    }

    override def onUpstreamFinish(): Unit = {
      upstreamClosed = true

      endStreamIfPossible().foreach { frame =>
        multiplexer.pushControlFrame(frame)
        // also notify state machine that stream is done
        handleOutgoingEnded(streamId)
        cleanupStream(SubscriptionWithCancelException.NoMoreElementsNeeded)
      }
    }
    override def onUpstreamFailure(ex: Throwable): Unit = {
      log.error(ex, "Substream {} failed with {}", streamId, ex)
      multiplexer.pushControlFrame(RstStreamFrame(streamId, Http2Protocol.ErrorCode.INTERNAL_ERROR))
      // Retire the exact sender before closing its state and admitting another request.
      val senderRetired = streamStates.getOrNull(streamId) match {
        case waiting: OpenSendingData if waiting.outStream eq this =>
          val reported = dispatchClientUploadFailure(streamId, ex, waiting.correlationAttributes)
          if (reported) cancelStream(ex)
          reported
        case receiving: Open if (receiving.outStream eq this) && !receiving.buffer.isDone =>
          cancelStream(ex)
          val buffer = receiving.buffer
          // The RST_STREAM also ends the incoming side of the stream, so whoever reads its entity has to be told.
          // A server fails the request entity even if the request has been received completely: its response is the
          // outcome of the exchange, and that has failed. The request data that is still buffered is released, as
          // on the other paths where a server ends a stream early (see `retireRequestStream`).
          if (isServer || !buffer.receivedEndStream) buffer.failFromLocalUpload(ex)
          else {
            // A complete response is an outcome that does not depend on the rest of the request (RFC 9113, section
            // 8.1), so the application can still read a response that has already been received completely.
            updateState(streamId, _ => DrainingCompletedClientResponse(buffer), "handleOutgoingFailed")
            return
          }
          true
        case _ => false
      }
      handleOutgoingFailed(streamId, ex)
      if (!senderRetired) cleanupStream(ex)
    }
  }
  // needed once PUSH_PROMISE support was added
  // case object ReservedLocal extends IncomingStreamState
  // case object ReservedRemote extends IncomingStreamState
}
private[http2] object Http2StreamHandling {

  /** Used if the reason why the connection was shut down is not known. */
  val ConnectionWasAbortedException: IllegalStateException = connectionWasAborted(null)

  def connectionWasAborted(reason: Throwable): IllegalStateException =
    new IllegalStateException("The HTTP/2 connection was shut down while the request was still ongoing", reason)
      with NoStackTrace
}
