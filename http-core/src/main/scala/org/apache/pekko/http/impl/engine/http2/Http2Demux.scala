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

import java.util.concurrent.ThreadLocalRandom

import scala.concurrent.duration.Deadline
import scala.concurrent.duration.Duration
import scala.concurrent.duration.DurationInt
import scala.concurrent.duration.DurationLong
import scala.concurrent.duration.FiniteDuration
import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.impl.engine.http2.FrameEvent._
import pekko.http.impl.engine.http2.Http2Protocol.ErrorCode
import pekko.http.impl.engine.http2.Http2Protocol.ErrorCode.FLOW_CONTROL_ERROR
import pekko.http.impl.engine.http2.Http2Protocol.SettingIdentifier
import pekko.http.impl.engine.http2.RequestParsing.parseHeaderPair
import pekko.http.impl.engine.http2.client.PersistentConnection
import pekko.http.impl.engine.http2.hpack.Http2HeaderParsing.ContentLength
import pekko.http.impl.engine.parsing.HttpHeaderParser
import pekko.http.impl.engine.server.ServerTerminator
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.HttpEntity.ChunkStreamPart
import pekko.http.scaladsl.model.HttpEntity.LastChunk
import pekko.http.scaladsl.model.headers.Expect
import pekko.http.scaladsl.model.http2.{ LocallyResetStreamException, PeerClosedStreamException }
import pekko.http.scaladsl.model.{ AttributeKey, EarlyHintsObserver, HttpEntity, HttpHeader, HttpMethod, StatusCode }
import pekko.http.scaladsl.settings.{ Http2ClientSettings, Http2CommonSettings, Http2ServerSettings, ServerSettings }
import pekko.macros.LogHelper
import pekko.stream.ActorAttributes
import pekko.stream.Attributes
import pekko.stream.BidiShape
import pekko.stream.Inlet
import pekko.stream.Outlet
import pekko.stream.StreamSubscriptionTimeoutTerminationMode
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.stream.stage.{
  GraphStageLogic,
  GraphStageWithMaterializedValue,
  InHandler,
  OutHandler,
  StageLogging,
  TimerGraphStageLogic
}
import pekko.util.ByteString
import pekko.util.OptionVal

/**
 * INTERNAL API
 */
@InternalApi
private[http2] class Http2ClientDemux(
    http2Settings: Http2ClientSettings,
    masterHttpHeaderParser: HttpHeaderParser,
    customStatusCodes: Int => Option[StatusCode],
    trackEarlyHintsOffers: Boolean = false)
    extends Http2ClientDemuxBase[Http2SubStream](
      http2Settings, masterHttpHeaderParser, None, customStatusCodes, trackEarlyHintsOffers)

@InternalApi
private[http2] final class Http2ClientResultDemux(
    http2Settings: Http2ClientSettings,
    masterHttpHeaderParser: HttpHeaderParser,
    customStatusCodes: Int => Option[StatusCode])
    extends Http2ClientDemuxBase[Http2IncomingStreamEvent](
      http2Settings,
      masterHttpHeaderParser,
      Some(implicitly[Http2ClientStreamFailure <:< Http2IncomingStreamEvent]),
      customStatusCodes,
      trackEarlyHintsOffers = false)

@InternalApi
private[http2] abstract class Http2ClientDemuxBase[Out >: Http2SubStream <: Http2IncomingStreamEvent](
    http2Settings: Http2ClientSettings,
    masterHttpHeaderParser: HttpHeaderParser,
    failureOutput: Option[Http2ClientStreamFailure <:< Out],
    customStatusCodes: Int => Option[StatusCode],
    trackEarlyHintsOffers: Boolean = false)
    extends Http2Demux[Out](http2Settings, Nil, false, false, failureOutput, trackEarlyHintsOffers) {

  def wrapTrailingHeaders(headers: ParsedHeadersFrame): Option[ChunkStreamPart] = {
    val headerParser = masterHttpHeaderParser.createShallowCopy()
    Some(LastChunk(extension = "",
      headers.keyValuePairs.map {
        case (name, value: HttpHeader) => value
        case (name, value)             => parseHeaderPair(headerParser, name, value.asInstanceOf[String])
      }.toList))
  }

  override def isContentFreeFinalStatus(status: String): Boolean =
    Http2ResponseStatus.isContentFreeFinal(status, customStatusCodes)

  override def completionTimeout: FiniteDuration = http2Settings.completionTimeout

  // the client side limits the age of managed persistent connections in PersistentConnection instead,
  // see `persistent-connection-max-age`
  def maxConnectionAge: Duration = Duration.Inf
  def maxConnectionAgeGrace: Duration = Duration.Inf
  def maxConnectionAgeJitter: Double = 0.0
}

/**
 * INTERNAL API
 */
@InternalApi
private[http2] class Http2ServerDemux(
    http2Settings: Http2ServerSettings,
    initialRemoteSettings: Seq[Setting],
    upgraded: Boolean,
    requestParser: Option[(ServerSettings, HttpHeaderParser)] = None)
    extends Http2Demux[Http2SubStream](http2Settings, initialRemoteSettings, upgraded, isServer = true) {
  // We don't provide access to incoming trailing request headers on the server side
  def wrapTrailingHeaders(headers: ParsedHeadersFrame): Option[ChunkStreamPart] = None

  override def createContinuePredicate(attributes: Attributes): ParsedHeadersFrame => Boolean = requestParser match {
    case Some((settings, masterParser)) =>
      lazy val parse = RequestParsing.parseRequest(masterParser.createShallowCopy(), settings, attributes)
      frame =>
        frame.headerParseErrorDetails.isEmpty &&
        frame.keyValuePairs.exists { case (name, value) => name == "expect" && (value eq Expect.`100-continue`) } &&
        frame.keyValuePairs.exists {
          // Use the method actually on the wire (transparent HEAD may turn it into GET for routing).
          case (":method", method: HttpMethod) => method.isEntityAccepted
          case _                               => false
        } &&
        !frame.keyValuePairs.exists { case (name, value) =>
          name == "content-length" && ContentLength.get(value).toLongOption.contains(0L)
        } && {
          // A placeholder with unknown length also exercises the request model's entity checks.
          // It is never materialized; the normal parser still constructs the real entity.
          val head = Http2SubStream(frame, OptionVal.None, Right(Source.maybe[Any]), Map.empty)
          try parse(head).isInstanceOf[RequestParsing.OkRequest]
          catch {
            // Preserve the normal request parser's existing error path.
            case NonFatal(_) => false
          }
        }
    case None => _ => false
  }

  def completionTimeout: FiniteDuration =
    throw new IllegalArgumentException("Completion timeout not supported for servers")

  def maxConnectionAge: Duration = http2Settings.maxConnectionAge
  def maxConnectionAgeGrace: Duration = http2Settings.maxConnectionAgeGrace
  def maxConnectionAgeJitter: Double = http2Settings.maxConnectionAgeJitter

  override protected def applicationEarlyHintsEnabled: Boolean = http2Settings.earlyHintsEnabled
}

/**
 * INTERNAL API
 */
@InternalApi
private[http2] object ConfigurablePing {
  case object Tick
  // single instance used each time, only a single ping in flight ever so no need to use changing payloads
  val Ping = PingFrame(false, ByteString("abcdefgh"))

  object PingState {
    def apply(settings: Http2CommonSettings): PingState = {
      if (settings.pingInterval == 0.seconds) DisabledPingState
      else {
        // The tick interval is the configured acknowledgment timeout (or ping interval when zero).
        val tickInterval =
          if (settings.pingTimeout == Duration.Zero) settings.pingInterval
          else settings.pingInterval.min(settings.pingTimeout)
        new EnabledPingState(
          tickInterval,
          pingEveryNTickWithoutData = settings.pingInterval.toMillis / tickInterval.toMillis)
      }
    }
  }
  trait PingState {
    def tickInterval(): Option[FiniteDuration]
    def onDataFrameSeen(): Unit
    def onPingAck(): Unit
    def onTick(): Unit
    def clear(): Unit
    def shouldEmitPing(): Boolean
    def sendingPing(): Unit
    def pingAckOverdue(): Boolean
  }
  object DisabledPingState extends PingState {
    def tickInterval(): Option[FiniteDuration] = None
    def onDataFrameSeen(): Unit = ()
    def onPingAck(): Unit = ()
    def onTick(): Unit = ()
    def clear(): Unit = ()
    def shouldEmitPing(): Boolean = false
    def sendingPing(): Unit = ()
    def pingAckOverdue(): Boolean = false
  }
  final class EnabledPingState(
      _tickInterval: FiniteDuration,
      pingEveryNTickWithoutData: Long,
      nanoTime: () => Long = () => System.nanoTime()) extends PingState {
    private var ticksWithoutData = 0L
    private var pingSentAtNanos = 0L
    private var pingInFlight = false

    def tickInterval(): Option[FiniteDuration] = Some(_tickInterval)

    def onDataFrameSeen(): Unit = {
      ticksWithoutData = 0L
    }
    def onPingAck(): Unit = {
      pingInFlight = false
    }
    def onTick(): Unit = {
      ticksWithoutData += 1L
    }
    def clear(): Unit = {
      ticksWithoutData = 0L
      if (pingInFlight) pingSentAtNanos = nanoTime()
    }
    def shouldEmitPing(): Boolean =
      !pingInFlight && ticksWithoutData > 0L && ticksWithoutData % pingEveryNTickWithoutData == 0

    def sendingPing(): Unit = {
      pingSentAtNanos = nanoTime()
      pingInFlight = true
    }

    def pingAckOverdue(): Boolean = {
      // Tick callbacks may queue while the stage is delayed. Count elapsed monotonic time, not callbacks.
      pingInFlight && nanoTime() - pingSentAtNanos > _tickInterval.toNanos
    }
  }
}

/**
 * INTERNAL API
 *
 * This stage contains all control logic for handling frames and (de)muxing data to/from substreams.
 *
 * The BidiStage consumes and produces FrameEvents from the network. It will output one Http2SubStream
 * for incoming frames per substream and likewise accepts a single Http2SubStream per substream with
 * outgoing frames.
 *
 * (An alternative API would just push a BidiHttp2SubStream(subStreamFlow: Flow[StreamFrameEvent, StreamFrameEvent])
 *  similarly to IncomingConnection. This would more accurately model the one-to-one relation between incoming and
 *  outgoing Http2Substream directions but wouldn't stack so nicely with other BidiFlows.)
 *
 * Backpressure logic:
 *
 *  * read all incoming frames without applying backpressure
 *    * this ensures that all "control" frames are read in a timely manner
 *    * though, make sure limits are not exceeded
 *      * max connection limit (which limits number of parallel requests)
 *      * window sizes for incoming data frames
 *    * that means we need to buffer incoming substream data until the user handler (consuming the source in the Http2SubStream)
 *      will read it
 *    * per-connection and per-stream window updates should reflect how much data was (not) yet passed
 *      into the user handler and therefore are the main backpressure mechanism towards the peer
 *  * for the outgoing frame side we need to decide which frames to send per incoming demand
 *    * control frames (settings, ping, acks, window updates etc.) -> responses to incoming frames
 *    * substream frames -> incoming frame data from substreams
 *    * to be able to make a decision some data must already be buffered for those two sources of incoming frames
 *
 * Demultiplexing:
 *  * distribute incoming frames to their respective targets:
 *    * control frames: handled internally, may generate outgoing control frames directly
 *    * incoming HEADERS frames: creates a new Http2SubStream including a SubSource that will receive all upcoming
 *      data frames
 *    * incoming data frames: buffered and pushed to the SubSource of the respective substream
 *
 * Multiplexing:
 *  * schedule incoming frames from multiple sources to be pushed onto the shared medium
 *    * control frames: as generated from the stage itself (should probably preferred over everything else)
 *    * Http2SubStream produced by the user handler: read and push initial frame ASAP
 *    * outgoing data frames for each of the substreams: will comprise the bulk of the data and is
 *      where any clever, prioritizing, etc. i.e. tbd later sending strategies will apply
 *
 * In the best case we could just flattenMerge the outgoing side (hoping for the best) but this will probably
 * not work because the sending decision relies on dynamic window size and settings information that will be
 * only available in this stage.
 *
 * @param initialRemoteSettings sequence of settings received on the initial header sent from
 *                              the client in an ' HTTP2-Settings:' header. This parameter should only be used
 *                              on the server end of a connection.
 */
@InternalApi
private[http2] abstract class Http2Demux[Out >: Http2SubStream <: Http2IncomingStreamEvent](
    http2Settings: Http2CommonSettings,
    initialRemoteSettings: Seq[Setting],
    upgraded: Boolean,
    isServer: Boolean,
    failureOutput: Option[Http2ClientStreamFailure <:< Out] = None,
    trackEarlyHintsOffers: Boolean = false)
    extends GraphStageWithMaterializedValue[BidiShape[Http2SubStream, FrameEvent, FrameEvent, Out],
      Http2Demux.Materialized] {
  stage =>
  val frameIn = Inlet[FrameEvent]("Demux.frameIn")
  val frameOut = Outlet[FrameEvent]("Demux.frameOut")

  val substreamOut = Outlet[Out]("Demux.substreamOut")
  val substreamIn = Inlet[Http2SubStream]("Demux.substreamIn")

  override val shape =
    BidiShape(substreamIn, frameOut, frameIn, substreamOut)

  def wrapTrailingHeaders(headers: ParsedHeadersFrame): Option[HttpEntity.ChunkStreamPart]
  def completionTimeout: FiniteDuration
  def maxConnectionAge: Duration
  def maxConnectionAgeGrace: Duration
  def maxConnectionAgeJitter: Double

  // Only clients interpret response status codes.
  def isContentFreeFinalStatus(status: String): Boolean = false
  protected def applicationEarlyHintsEnabled: Boolean = false

  def createContinuePredicate(attributes: Attributes): ParsedHeadersFrame => Boolean = _ => false

  override def createLogicAndMaterializedValue(inheritedAttributes: Attributes)
      : (GraphStageLogic, Http2Demux.Materialized) = {
    object Logic extends TimerGraphStageLogic(shape) with Http2MultiplexerSupport with Http2StreamHandling
        with GenericOutletSupport with StageLogging with LogHelper with Http2Demux.Materialized {
      logic =>

      import Http2Demux.{ CompletionTimeout, MaxConnectionAge, ReadCompletionTimeout, RequestEntitySubscriptionTimeout }

      override val earlyHintsHandoff: EarlyHintsDelivery.Handoff =
        if (trackEarlyHintsOffers) new EarlyHintsDelivery.Handoff else null

      def wrapTrailingHeaders(headers: ParsedHeadersFrame): Option[HttpEntity.ChunkStreamPart] =
        stage.wrapTrailingHeaders(headers)

      override def isContentFreeFinalStatus(status: String): Boolean = stage.isContentFreeFinalStatus(status)

      override def isServer: Boolean = stage.isServer

      // The time an application has to start reading a request entity after the response has been sent is the one
      // that applies to substreams in general. It is only acted upon in the mode that cancels such substreams.
      private val requestEntitySubscriptionTimeout: Option[FiniteDuration] =
        inheritedAttributes.get[ActorAttributes.StreamSubscriptionTimeout] match {
          case Some(ActorAttributes.StreamSubscriptionTimeout(timeout,
                StreamSubscriptionTimeoutTerminationMode.CancelTermination)) =>
            Some(timeout)
          case _ => None
        }

      override protected def scheduleRequestEntitySubscriptionTimeout(streamId: Int): Boolean =
        requestEntitySubscriptionTimeout match {
          case Some(timeout) =>
            scheduleOnce(RequestEntitySubscriptionTimeout(streamId), timeout)
            true
          case None => false
        }

      override protected def cancelRequestEntitySubscriptionTimeout(streamId: Int): Unit =
        cancelTimer(RequestEntitySubscriptionTimeout(streamId))

      override def isClientResultAware: Boolean = failureOutput.isDefined

      override lazy val shouldSendContinue: ParsedHeadersFrame => Boolean =
        stage.createContinuePredicate(inheritedAttributes)

      override def settings: Http2CommonSettings = http2Settings

      override def isUpgraded: Boolean = upgraded

      override protected def logSource: Class[?] =
        if (isServer) classOf[Http2ServerDemux] else classOf[Http2ClientDemux]

      // cache debug state at the beginning to avoid that this has to be queried all the time
      override lazy val isDebugEnabled: Boolean = super.isDebugEnabled

      private val terminationPromise = Promise[Http.HttpTerminated]()
      private var terminating: Boolean = false
      private var clientReadClosed = false
      private var readDrainEarlyHints: List[EarlyHintsObserver] = Nil
      private var managedReadDrainEarlyHints: List[EarlyHintsObserver] = Nil
      private var closingClientStreams = false
      private var unansweredAtReadCompletion = false
      private var clientResponseAwaitingPull = false
      override def isClientReadClosed: Boolean = clientReadClosed
      private var lastIdBeforeTermination: Int = 0
      // when the forced close of a terminating connection is due, unset while no forced close is scheduled
      private var forcedCloseDeadline: OptionVal[Deadline] = OptionVal.None
      private val terminateCallback = getAsyncCallback[FiniteDuration](triggerTermination)
      override def terminate(deadline: FiniteDuration)(implicit ex: ExecutionContext): Future[Http.HttpTerminated] = {
        terminateCallback.invoke(deadline)
        terminationPromise.future
      }
      private def triggerTermination(deadline: Duration): Unit = {
        if (!terminating) {
          log.debug(
            "Termination of this connection was triggered. Sending GOAWAY and waiting for open requests to complete for {}.",
            deadline)
          terminating = true
          pushGOAWAY(ErrorCode.NO_ERROR, "Voluntary connection close.")
          lastIdBeforeTermination = lastStreamId()
          completeIfDone()
        }
        scheduleForcedCloseIfEarlier(deadline)
      }
      private def scheduleForcedCloseIfEarlier(deadline: Duration): Unit = deadline match {
        case deadline: FiniteDuration if !isClosed(frameOut) =>
          val due = Deadline.now + deadline
          val earlier = forcedCloseDeadline match {
            case OptionVal.Some(scheduled) => due < scheduled
            case _                         => true
          }
          if (earlier) {
            forcedCloseDeadline = OptionVal.Some(due)
            scheduleOnce(CompletionTimeout, deadline)
          }
        case _ => // no deadline, wait for open requests to complete
      }

      private var earlyHints: ServerEarlyHints = null

      override protected def beforeStreamClosed(streamId: Int): Unit =
        if (earlyHints ne null) earlyHints.close(streamId)

      def frameOutFinished(): Unit = {
        if (earlyHints ne null) earlyHints.shutdown()
        // Fail the client response outlet before cleanup: closing the last stream can otherwise
        // complete it normally when the request input has already completed.
        if (!isServer && !isClosed(substreamOut))
          bufferedSubStreamOutput.fail(Http2StreamHandling.ConnectionWasAbortedException)
        // make sure we clean up/fail substreams with a custom failure before stage is canceled
        // and substream autoclean kicks in
        shutdownStreamHandling()
      }

      override def pushFrameOut(event: FrameEvent): Unit =
        // A client draining after read EOF has already closed the writer, e.g. when a termination
        // requested during the drain tries to send its GOAWAY. Nothing can be sent to the peer any more.
        if (!clientReadClosed) {
          pingState.onDataFrameSeen()
          push(frameOut, event)
          if (earlyHints ne null) earlyHints.onFrameOutput(event)
        }

      val multiplexer: Http2Multiplexer with OutHandler = createMultiplexer(StreamPrioritizer.First)
      setHandler(frameOut, multiplexer)

      val pingState = ConfigurablePing.PingState(http2Settings)

      // Send initial settings based on the local application.conf. For simplicity, these settings are
      // enforced immediately even before the acknowledgement is received.
      // Reminder: the receiver of a SETTINGS frame must process them in the order they are received.
      val initialLocalSettings: Seq[Setting] = Seq(
        Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, http2Settings.maxConcurrentStreams),
        Setting(SettingIdentifier.SETTINGS_MAX_HEADER_LIST_SIZE, http2Settings.maxHeaderListSize)) ++
        Seq(Setting(SettingIdentifier.SETTINGS_ENABLE_PUSH, 0)).filter(_ => !isServer) // only on client

      // whether this is a client that has not received the first SETTINGS of the server yet
      private var awaitingServerSettings = !isServer

      override def preStart(): Unit = {
        if (isServer && stage.applicationEarlyHintsEnabled)
          earlyHints = new ServerEarlyHints(f => getAsyncCallback(f), () => multiplexer, log)

        if (initialRemoteSettings.nonEmpty) {
          debug(s"Applying ${initialRemoteSettings.length} initial settings!")
          applyRemoteSettings(initialRemoteSettings)
          closeOnConnectionError()
        }

        if (awaitingServerSettings) setMaxConcurrentStreams(Http2Protocol.MaxConcurrentStreamsBeforeSettings)

        pullFrameIn()
        tryPullSubStreams()

        // both client and server must send a settings frame as first frame
        multiplexer.pushControlFrame(SettingsFrame(initialLocalSettings))

        pingState.tickInterval().foreach(interval =>
          // Use periodic ticks instead of reading the clock for every frame. Fixed delay avoids
          // catching up missed ticks after a pause and timing out a newly sent ping.
          scheduleWithFixedDelay(ConfigurablePing.Tick, interval, interval))

        maxConnectionAge match {
          case age: FiniteDuration =>
            // The age of each connection is jittered so that connections that were opened together are not
            // all closed at the same time, see `max-connection-age-jitter` in the configuration.
            val jitterFactor = 1.0 + maxConnectionAgeJitter * (2 * ThreadLocalRandom.current().nextDouble() - 1)
            scheduleOnce(MaxConnectionAge, (age.toMillis * jitterFactor).toLong.max(1L).millis)
          case _ => // no maximum connection age configured
        }
      }

      // The first connection error seen while handling the current event, see `closeOnConnectionError`.
      private var connectionError: OptionVal[Http2Compliance.Http2ConnectionErrorException] = OptionVal.None

      override def pushGOAWAY(errorCode: ErrorCode, debug: String): Unit =
        if (errorCode == ErrorCode.NO_ERROR)
          multiplexer.pushControlFrame(GoAwayFrame(lastStreamId(), errorCode, ByteString(debug)))
        else if (connectionError.isEmpty)
          // A connection error also closes the connection (RFC 9113, section 5.4.1). It is often detected in the
          // middle of the stream state machine, so only record it here and let the handler that is running close the
          // connection once it is done.
          connectionError =
            OptionVal.Some(new Http2Compliance.Http2ConnectionErrorException(errorCode, debug, lastStreamId()))

      /**
       * Closes the connection if handling the current event raised a connection error. Failing the stage shuts down
       * all active streams, and `Http2Blueprint.errorHandling` sends the GOAWAY before it closes the transport.
       */
      private def closeOnConnectionError(): Unit =
        connectionError match {
          case OptionVal.Some(error) => failStage(error)
          case _                     =>
        }
      private var allowReadingIncomingFrames: Boolean = true
      override def allowReadingIncomingFrames(allow: Boolean): Unit =
        if (allow != allowReadingIncomingFrames) {
          allowReadingIncomingFrames = allow
          if (allow) {
            debug("Resume reading incoming frames")
            // Retained data can still drain after the client frame inlet has closed.
            pullFrameIn()
          } else debug("Suspended reading incoming frames") // can't retract pending pull but that's ok
        }
      def pullFrameIn(): Unit =
        if (allowReadingIncomingFrames && !hasBeenPulled(frameIn) && !isClosed(frameIn)) pull(frameIn)

      // The stage owns the pulled request and its unmaterialized entity until admission or shutdown.
      private var pendingSubstream: OptionVal[Http2SubStream] = OptionVal.None
      private var resumingPendingSubstream = false

      // A closed stream can leave a failure result queued for downstream. Pause new admissions
      // while these results wait for demand; only already-admitted streams can then add failures.
      private var queuedFailureResults = 0
      private def canAdmitOutgoingSubstream: Boolean =
        queuedFailureResults == 0 && hasCapacityToCreateStreams

      private lazy val resumePendingSubstream = getAsyncCallback[Unit] { _ =>
        resumingPendingSubstream = false
        if (!clientReadClosed && pendingSubstream.isDefined && canAdmitOutgoingSubstream) {
          val sub = pendingSubstream.get
          pendingSubstream = OptionVal.None
          admitOutgoingSubstream(sub)
        }
      }

      def tryPullSubStreams(): Unit = {
        if (!clientReadClosed && !hasBeenPulled(substreamIn) && (isServer || canAdmitOutgoingSubstream)) {
          // Only clients initiate streams. One pulled request may already be waiting for capacity.
          if (pendingSubstream.isDefined) {
            // Capacity can return while another stream is being closed. Do not re-enter its state machine.
            if (!resumingPendingSubstream) {
              resumingPendingSubstream = true
              resumePendingSubstream.invoke(())
            }
          } else if (!isClosed(substreamIn)) pull(substreamIn)
        }
      }

      private def admitOutgoingSubstream(sub: Http2SubStream): Unit = {
        if (earlyHints ne null) earlyHints.close(sub.streamId)
        handleOutgoingCreated(sub)
        tryPullSubStreams()
      }

      // -----------------------------------------------------------------
      setHandler(frameIn,
        new InHandler {

          override def onUpstreamFinish(): Unit =
            if (isServer) super.onUpstreamFinish()
            else finishClientRead()

          def onPush(): Unit = {
            val frame = grab(frameIn)
            frame match {
              case _: PingFrame => // handle later
              case _            => pingState.onDataFrameSeen()
            }
            frame match {
              case WindowUpdateFrame(streamId, increment)
                  if streamId == 0 /* else fall through to StreamFrameEvent */ =>
                if (!multiplexer.updateConnectionLevelWindow(increment))
                  pushGOAWAY(ErrorCode.FLOW_CONTROL_ERROR,
                    "WINDOW_UPDATE would exceed maximum connection-level flow-control window size")
              case p: PriorityFrame    => multiplexer.updatePriority(p)
              case s: StreamFrameEvent =>
                if (!terminating)
                  handleStreamEvent(s)
                else if (s.streamId <= lastIdBeforeTermination)
                  handleStreamEvent(s)
                else {
                  // make clear that we are not accepting any more data on other streams
                  val exceedsWindow = s match {
                    case data: DataFrameEvent => exceedsConnectionWindow(data)
                    case _                    => false
                  }
                  // DATA beyond the connection window is a connection error, which drops the frames that are still
                  // queued. Do not queue the RST_STREAM then: it would be sent or not depending on the demand.
                  if (!exceedsWindow)
                    multiplexer.pushControlFrame(RstStreamFrame(s.streamId, ErrorCode.REFUSED_STREAM))
                  // The refused stream never enters the state machine, but its DATA was still charged to the
                  // connection window by the peer. Without this, uploads on the streams still being served stall.
                  s match {
                    case data: DataFrameEvent => handleDiscardedData(data)
                    case _                    =>
                  }
                }

              case SettingsFrame(settings) =>
                if (settings.nonEmpty) debug(s"Got ${settings.length} settings!")

                if (multiplexer.applyAndAcknowledgeSettings(settings)(applyRemoteSettings(settings)))
                  tryPullSubStreams()

              case SettingsAckFrame(_) =>
              // Currently, we only expect an ack for the initial settings frame, sent
              // above in preStart. Since only some settings are supported, and those
              // settings are non-modifiable and known at construction time, these settings
              // are enforced from the start of the connection so there's no need to invoke
              // `enforceSettings(initialLocalSettings)`

              case PingFrame(true, data) =>
                if (data != ConfigurablePing.Ping.data) {
                  // We only ever push static data, so this does not acknowledge one of our pings. RFC 9113,
                  // section 6.7 does not make that a connection error, which would close the connection: ignore it.
                  debug("Ignoring PING ack with unexpected data")
                } else {
                  pingState.onPingAck()
                }
              case PingFrame(false, data) =>
                multiplexer.pushControlFrame(PingFrame(ack = true, data))

              case e =>
                debug(s"Got unhandled event $e")
              // ignore unknown frames
            }
            closeOnConnectionError()
            pullFrameIn()
          }

          override def onUpstreamFailure(ex: Throwable): Unit = {
            ex match {
              case e: Http2Compliance.InvalidConnectionPreface =>
                failStage(e)

              // every IllegalHttp2StreamIdException will be a GOAWAY with PROTOCOL_ERROR
              case e: Http2Compliance.IllegalHttp2StreamIdException =>
                pushGOAWAY(ErrorCode.PROTOCOL_ERROR, e.getMessage)

              case e: Http2Compliance.Http2ProtocolException =>
                pushGOAWAY(e.errorCode, e.getMessage)

              case e: Http2Compliance.Http2ProtocolStreamException =>
                resetStream(e.streamId, e.errorCode)

              // handle every unhandled exception
              case NonFatal(e) =>
                super.onUpstreamFailure(e)
            }
            closeOnConnectionError()
          }
        })

      private def directEarlyHintsObserverOrNull(attributes: Map[AttributeKey[?], ?]): EarlyHintsObserver =
        attributes.get(EarlyHintsObserver.attributeKey) match {
          case Some(candidate) if !PersistentConnection.hasManagedAssociation(attributes) =>
            EarlyHintsObserver.materializedObserverOrNull(candidate)
          case _ => null
        }

      private def completeDirectEarlyHintsObserver(attributes: Map[AttributeKey[?], ?]): Unit = {
        val observer = directEarlyHintsObserverOrNull(attributes)
        if (observer ne null) observer.complete()
      }

      private def completeReadDrainEarlyHints(): Unit = {
        val observers = readDrainEarlyHints
        readDrainEarlyHints = Nil
        observers.foreach(_.complete())
      }

      private def abandonBufferedEarlyHints(): Unit =
        if ((earlyHintsHandoff ne null) && earlyHintsHandoff.isTracking)
          bufferedSubStreamOutput.buffer.iterator().asScala.foreach {
            case subStream: Http2SubStream =>
              val receipt = EarlyHintsDelivery.receiptOf(subStream)
              if (receipt ne null) receipt.settle()
            case _ =>
          }

      // -----------------------------------------------------------------
      // FIXME: What if user handler doesn't pull in new substreams? Should we reject them
      //        after a while or buffer only a limited amount?
      val bufferedSubStreamOutput = new BufferedOutlet[Out](fromOutlet(substreamOut)) {
        override protected def doPush(event: Out): Unit = {
          if (!isServer) clientResponseAwaitingPull = true
          if (queuedFailureResults > 0 && event.isInstanceOf[Http2ClientStreamFailure]) queuedFailureResults -= 1
          event match {
            case subStream: Http2SubStream if (earlyHintsHandoff ne null) && earlyHintsHandoff.isTracking =>
              val receipt = EarlyHintsDelivery.receiptOf(subStream)
              if (receipt eq null) super.doPush(event)
              else {
                if (!earlyHintsHandoff.transfer(subStream)) receipt.settle()
                try super.doPush(event)
                catch {
                  case NonFatal(ex) =>
                    if (earlyHintsHandoff.claim(subStream)) receipt.settle()
                    throw ex
                }
              }
            case _ =>
              super.doPush(event)
          }
        }

        override def fail(cause: Throwable): Unit = {
          abandonBufferedEarlyHints()
          super.fail(cause)
        }

        override def onPull(): Unit = {
          clientResponseAwaitingPull = false
          val before = queuedFailureResults
          super.onPull()
          if (clientReadClosed) completeIfDone()
          else if (before > 0 && queuedFailureResults == 0) tryPullSubStreams()
        }

        override def onDownstreamFinish(cause: Throwable): Unit = {
          if (!isServer) {
            // The response consumer left: these models are still owned here and can no longer be delivered.
            // Paired client stages retire admitted observers at their actual state/FIFO ownership boundaries.
            if (earlyHintsHandoff eq null) {
              foreachClientAwaitingFinal(completeDirectEarlyHintsObserver)
              buffer.iterator().asScala.foreach(sub => completeDirectEarlyHintsObserver(sub.correlationAttributes))
            }
            if (pendingSubstream.isDefined)
              completeDirectEarlyHintsObserver(pendingSubstream.get.correlationAttributes)
            if (clientReadClosed) {
              managedReadDrainEarlyHints = Nil
              completeReadDrainEarlyHints()
            }
          }
          if (!clientReadClosed) super.onDownstreamFinish(cause)
          else {
            // Only close streams that are still queued here; a pushed response may already have reached the application.
            val discardedIds = buffer.iterator().asScala.map(_.streamId).toVector
            abandonBufferedEarlyHints()
            buffer.clear()
            closingClientStreams = true
            try discardedIds.foreach(discardUndeliveredClientEntity)
            finally closingClientStreams = false
            completeIfDone()
          }
        }
      }
      override def dispatchSubstream(initialHeaders: ParsedHeadersFrame, data: Either[ByteString, Source[Any, Any]],
          correlationAttributes: Map[AttributeKey[?], ?]): Unit = {
        val attributes =
          if (earlyHints eq null) correlationAttributes
          else earlyHints.attributesFor(initialHeaders.streamId, correlationAttributes)
        bufferedSubStreamOutput.push(Http2SubStream(initialHeaders, OptionVal.None, data, attributes))
      }

      override def dispatchStreamingSubstream(initialHeaders: ParsedHeadersFrame, source: Source[Any, Any],
          correlationAttributes: Map[AttributeKey[?], ?], buffer: IncomingStreamBuffer): Unit =
        if (!isServer)
          bufferedSubStreamOutput.push(new Http2ClientResponseSubStream(
            initialHeaders, Right(source), correlationAttributes, buffer.clientResponseBodyRecipient))
        else super.dispatchStreamingSubstream(initialHeaders, source, correlationAttributes, buffer)

      override def dispatchClientStreamFailure(frame: RstStreamFrame,
          correlationAttributes: Map[AttributeKey[?], ?]): Unit = {
        val cause = new PeerClosedStreamException(frame.streamId, frame.errorCode)
        failureOutput match {
          case Some(output) =>
            completeDirectEarlyHintsObserver(correlationAttributes)
            val _ = enqueueClientFailure(output(Http2PeerReset(frame.streamId, cause, correlationAttributes)))
          case None =>
            // This flow can only emit responses, so the request is completed with a generated one. The entity fails
            // with the reason, which also tells the response apart from one that the server has sent.
            val status = if (frame.errorCode == ErrorCode.REFUSED_STREAM) "503" else "502"
            dispatchSubstream(
              ParsedHeadersFrame(frame.streamId, endStream = false, Seq(":status" -> status), None, None),
              Right(Source.failed(cause)), correlationAttributes)
        }
      }

      override def dispatchClientUploadFailure(streamId: Int, cause: Throwable,
          correlationAttributes: Map[AttributeKey[?], ?]): Boolean =
        failureOutput match {
          case Some(output) =>
            completeDirectEarlyHintsObserver(correlationAttributes)
            enqueueClientFailure(output(Http2LocalUploadFailure(streamId, cause, correlationAttributes)))
          case None => false
        }

      override def dispatchClientLocalReset(streamId: Int, code: ErrorCode,
          correlationAttributes: Map[AttributeKey[?], ?]): Unit =
        if (!isClosed(substreamOut)) failureOutput.foreach { output =>
          completeDirectEarlyHintsObserver(correlationAttributes)
          val cause = new LocallyResetStreamException(streamId, code)
          val _ = enqueueClientFailure(output(Http2LocalReset(streamId, cause, correlationAttributes)))
        }

      private def enqueueClientFailure(failure: Out): Boolean = {
        queuedFailureResults += 1
        bufferedSubStreamOutput.push(failure)
        true
      }

      // -----------------------------------------------------------------
      override def onAllStreamsClosed(): Unit = completeIfDone()
      override def onAllDataFlushed(): Unit = completeIfDone()

      private def finishClientRead(): Unit = {
        clientReadClosed = true
        closingClientStreams = true
        // The response stream and transport may end before a delivered entity has been consumed.
        setKeepGoing(true)
        cancelTimer(ConfigurablePing.Tick)
        if (!isClosed(substreamIn)) cancel(substreamIn, Http2Demux.IncomingReadComplete)
        // A request held before admission could not have received any hints.
        if (pendingSubstream.isDefined)
          completeDirectEarlyHintsObserver(pendingSubstream.get.correlationAttributes)
        discardPendingSubstream()
        // Retire the writer at the same time; retained response buffers no longer need to send frames.
        if (!isClosed(frameOut)) complete(frameOut)
        // For an unpaired stage, keep the existing observer handling while earlier responses drain.
        if (earlyHintsHandoff eq null)
          foreachClientAwaitingFinal { attributes =>
            attributes.get(EarlyHintsObserver.attributeKey).foreach { candidate =>
              val observer = EarlyHintsObserver.materializedObserverOrNull(candidate)
              if (observer ne null) {
                if (PersistentConnection.hasManagedAssociation(attributes)) managedReadDrainEarlyHints ::= observer
                else readDrainEarlyHints ::= observer
              }
            }
          }
        unansweredAtReadCompletion = retainCompletedClientEntities()
        closingClientStreams = false
        scheduleOnce(ReadCompletionTimeout, completionTimeout)
        completeIfDone()
      }

      private def abortClientReadDrain(): Unit = {
        debug("HTTP/2 client response drain reached its deadline after read completion " +
          "(the 'completion-timeout' setting or an earlier graceful close deadline).")
        // A deadline can still leave unparsed hints for managed requests.
        managedReadDrainEarlyHints = Nil
        completeReadDrainEarlyHints()
        if (!isClosed(substreamOut))
          bufferedSubStreamOutput.fail(Http2StreamHandling.ConnectionWasAbortedException)
        shutdownStreamHandling()
        completeStage()
      }

      private def completeIfDone(): Unit = {
        // Closing the last stream gets here before the running handler reaches `closeOnConnectionError`. The
        // connection error has to fail the stage, a normal completion would close the connection without the GOAWAY.
        if (connectionError.isDefined) return
        if (clientReadClosed) {
          if (!closingClientStreams) {
            if (bufferedSubStreamOutput.buffer.isEmpty && !isClosed(substreamOut)) {
              if (!unansweredAtReadCompletion) complete(substreamOut)
              // Failing a graph outlet can overtake an element just pushed to it. Let the response advance
              // before failing on more demand; the drain deadline also applies if no further demand arrives.
              else if (!clientResponseAwaitingPull) {
                completeReadDrainEarlyHints()
                // These managed requests were admitted, and the manager will report them as unanswered, not retry them.
                val observers = managedReadDrainEarlyHints
                managedReadDrainEarlyHints = Nil
                observers.foreach(_.complete())
                fail(substreamOut, Http2StreamHandling.ConnectionWasAbortedException)
              }
            }
            if (activeStreamCount() == 0 && isClosed(substreamOut)) completeStage()
          }
          return
        }
        val noMoreOutgoingStreams =
          (terminating || (isClosed(substreamIn) && pendingSubstream.isEmpty)) && activeStreamCount() == 0
        def allOutgoingDataFlushed = isClosed(frameOut) || multiplexer.hasFlushedAllData
        if (noMoreOutgoingStreams && allOutgoingDataFlushed) {
          log.debug("Closing connection after all streams are done and all data has been flushed.")
          if (isServer)
            completeStage()
          else {
            cancel(frameIn)
            complete(frameOut)
            cancel(substreamIn)

            // Using complete here (instead of a simpler `completeStage`) will make sure the buffer can be
            // drained by the user before completely shutting down the stage finally.
            // This is only relevant on the client side where `activeStreamCount` can already be 0 because
            // from the HTTP/2 implementation side all streams have been handled, i.e. all responses have been
            // dispatched. However, some of the dispatched responses might still be stuck in the buffer for the user
            // to be fetched. To avoid losing them, we schedule completion here and rely on the final completion of the buffer
            // to terminate the whole stage.
            bufferedSubStreamOutput.complete()
          }
        }
      }

      // -----------------------------------------------------------------
      setHandler(substreamIn,
        new InHandler {
          def onPush(): Unit = {
            val sub = grab(substreamIn)
            // SETTINGS can lower the peer's limit after we have pulled. Keep that single request until
            // a SETTINGS update or a closed stream permits opening it.
            if (isServer || canAdmitOutgoingSubstream) admitOutgoingSubstream(sub)
            else pendingSubstream = OptionVal.Some(sub)
          }

          override def onUpstreamFinish(): Unit =
            if (isServer) // on the server side conservatively shut everything down if user handler completes prematurely
              super.onUpstreamFinish()
            else { // on the client side allow ongoing responses to be delivered for a while even if requests are done
              completeIfDone()
              scheduleOnce(CompletionTimeout, completionTimeout)
            }
        })

      /**
       * Tune this peer to the remote Settings.
       *
       * @param settings settings sent from the other peer (or injected via the
       *                 "HTTP2-Settings" in "h2c").
       * @return true if settings were applied successfully, false if some ERROR
       *         was raised. When raising an ERROR, this method already pushes the
       *         error back to the peer.
       */
      private def applyRemoteSettings(settings: Seq[Setting]): Boolean = {
        var settingsAppliedOk = true

        if (awaitingServerSettings) {
          // a server that does not set a limit has none
          awaitingServerSettings = false
          setMaxConcurrentStreams(Http2Protocol.InitialMaxConcurrentStreams)
        }

        settings.foreach {
          case Setting(Http2Protocol.SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, value) =>
            if (value >= 0) {
              debug(s"Setting initial window to $value")
              try multiplexer.updateDefaultWindow(value)
              catch {
                case ex: Http2Compliance.Http2ProtocolException =>
                  // Fail the stage, rather than only pushing a GOAWAY, so that all active streams are shut down and the
                  // connection is closed. `Http2Blueprint.errorHandling` renders the GOAWAY; pass on the last stream id,
                  // so the peer knows which streams were processed and does not retry them.
                  failStage(new Http2Compliance.Http2ProtocolException(ex.errorCode, ex.getMessage, lastStreamId()))
                  settingsAppliedOk = false
              }
            } else {
              pushGOAWAY(FLOW_CONTROL_ERROR, s"Invalid value for SETTINGS_INITIAL_WINDOW_SIZE: $value")
              settingsAppliedOk = false
            }
          case Setting(Http2Protocol.SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, value) =>
            multiplexer.updateMaxFrameSize(value)
          case Setting(Http2Protocol.SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, value) =>
            setMaxConcurrentStreams(value)
          case Setting(id, value) =>
            debug(s"Ignoring setting $id -> $value (in Demux)")
        }
        settingsAppliedOk
      }

      override protected def onTimer(timerKey: Any): Unit = timerKey match {
        case ConfigurablePing.Tick =>
          // don't do anything unless there are active streams
          if (activeStreamCount() > 0) {
            pingState.onTick()
            if (pingState.pingAckOverdue()) {
              pushGOAWAY(ErrorCode.PROTOCOL_ERROR, "Ping ack timeout")
            } else if (pingState.shouldEmitPing()) {
              pingState.sendingPing()
              multiplexer.pushControlFrame(ConfigurablePing.Ping)
            }
            closeOnConnectionError()
          } else {
            pingState.clear()
          }
        case MaxConnectionAge =>
          // the max-connection-age and its grace period must not shorten the deadline of a termination
          // that is already in progress
          if (terminating)
            debug(
              "Connection reached the configured max-connection-age while a termination is already in progress, nothing to do")
          else {
            debug("Connection reached the configured max-connection-age, closing it gracefully")
            triggerTermination(maxConnectionAgeGrace)
          }
        case RequestEntitySubscriptionTimeout(streamId) =>
          requestEntitySubscriptionTimeout.foreach(requestEntitySubscriptionTimedOut(streamId, _))
        case ReadCompletionTimeout =>
          abortClientReadDrain()
        case CompletionTimeout if clientReadClosed =>
          abortClientReadDrain()
        case CompletionTimeout =>
          if (isServer)
            info(
              "Timeout: requests in flight did not complete within the termination deadline (the deadline passed to terminate, or the 'max-connection-age-grace' setting). Closing pending HTTP/2 streams.")
          else
            info(
              "Timeout: Peer didn't finish in-flight requests. Closing pending HTTP/2 streams. Increase this timeout via the 'completion-timeout' setting.")

          if (earlyHints ne null) earlyHints.shutdown()
          shutdownStreamHandling()
          completeStage()
      }

      private def discardPendingSubstream(): Unit = {
        if (pendingSubstream.isDefined) {
          val sub = pendingSubstream.get
          pendingSubstream = OptionVal.None
          // Admission never materialized this entity. Cancel its source in a separate graph.
          try sub.data.foreach(_.runWith(Sink.cancelled)(materializer))
          catch {
            case NonFatal(ex) =>
              log.debug("Could not cancel the pending HTTP/2 request entity during connection shutdown: {}",
                ex.getClass.getSimpleName)
          }
        }
      }

      override def postStop(): Unit = {
        try {
          abandonBufferedEarlyHints()
          if (earlyHintsHandoff ne null) bufferedSubStreamOutput.buffer.clear()
          discardPendingSubstream()
        } finally {
          if (clientReadClosed) {
            managedReadDrainEarlyHints = Nil
            completeReadDrainEarlyHints()
          }
          if (earlyHints ne null) earlyHints.shutdown()
          shutdownStreamHandling()
          terminationPromise.success(Http.HttpConnectionTerminated)
        }
      }
    }
    (Logic, Logic)
  }
}

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] object Http2Demux {
  private[http2] trait Materialized extends ServerTerminator {
    def earlyHintsHandoff: EarlyHintsDelivery.Handoff
  }

  case object IncomingReadComplete
      extends RuntimeException("HTTP/2 peer completed its input") with scala.util.control.NoStackTrace

  case object CompletionTimeout
  final case class RequestEntitySubscriptionTimeout(streamId: Int)
  case object ReadCompletionTimeout
  case object MaxConnectionAge
}
