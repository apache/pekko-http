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

import java.util.concurrent.{ ThreadLocalRandom, TimeoutException }
import java.util.concurrent.atomic.AtomicBoolean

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
import pekko.http.impl.engine.http2.hpack.Http2HeaderParsing.ContentLength
import pekko.http.impl.engine.parsing.HttpHeaderParser
import pekko.http.impl.engine.server.ServerTerminator
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.HttpEntity.ChunkStreamPart
import pekko.http.scaladsl.model.HttpEntity.LastChunk
import pekko.http.scaladsl.model.headers.Expect
import pekko.http.scaladsl.model.http2.{
  GoAwayExcludedStreamException,
  GoAwayUncertainStreamException,
  LocallyResetStreamException,
  PeerClosedStreamException
}
import pekko.http.scaladsl.model.{ AttributeKey, HttpEntity, HttpHeader, HttpMethod, StatusCode }
import pekko.http.scaladsl.settings.{ Http2ClientSettings, Http2CommonSettings, Http2ServerSettings, ServerSettings }
import pekko.macros.LogHelper
import pekko.stream.ActorAttributes
import pekko.stream.Attributes
import pekko.stream.BidiShape
import pekko.stream.Inlet
import pekko.stream.Outlet
import pekko.stream.StreamSubscriptionTimeoutTerminationMode
import pekko.stream.SubscriptionWithCancelException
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
import pekko.util.NanoTimeTokenBucket
import pekko.util.OptionVal

/**
 * INTERNAL API
 */
@InternalApi
private[http2] class Http2ClientDemux(
    http2Settings: Http2ClientSettings,
    masterHttpHeaderParser: HttpHeaderParser,
    customStatusCodes: Int => Option[StatusCode])
    extends Http2ClientDemuxBase[Http2SubStream](http2Settings, masterHttpHeaderParser, None, customStatusCodes)

@InternalApi
private[http2] final class Http2ClientResultDemux(
    http2Settings: Http2ClientSettings,
    masterHttpHeaderParser: HttpHeaderParser,
    customStatusCodes: Int => Option[StatusCode])
    extends Http2ClientDemuxBase[Http2IncomingStreamEvent](
      http2Settings,
      masterHttpHeaderParser,
      Some(implicitly[Http2ClientStreamFailure <:< Http2IncomingStreamEvent]),
      customStatusCodes)

@InternalApi
private[http2] abstract class Http2ClientDemuxBase[Out >: Http2SubStream <: Http2IncomingStreamEvent](
    http2Settings: Http2ClientSettings,
    masterHttpHeaderParser: HttpHeaderParser,
    failureOutput: Option[Http2ClientStreamFailure <:< Out],
    customStatusCodes: Int => Option[StatusCode])
    extends Http2Demux[Out](http2Settings, Nil, false, false, failureOutput) {

  def wrapTrailingHeaders(headers: ParsedHeadersFrame): Option[ChunkStreamPart] = {
    val headerParser = masterHttpHeaderParser.createShallowCopy()
    Some(LastChunk(extension = "",
      headers.keyValuePairs.map {
        case (_, value: HttpHeader) => value
        case (name, value: String)  => parseHeaderPair(headerParser, name, value)
        // Decompression parses `content-type` into a `ContentType`. Pseudo-header fields, whose values it parses as
        // well, do not get here: the stream handling rejects trailers that have one.
        case (name, value) => parseHeaderPair(headerParser, name, value.toString)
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
  def gracefulShutdownAdvisoryTimeout: FiniteDuration = Duration.Zero
}

/**
 * INTERNAL API
 */
@InternalApi
private[http2] class Http2ServerDemux(
    http2Settings: Http2ServerSettings,
    initialRemoteSettings: Seq[Setting],
    upgraded: Boolean,
    requestParser: Option[(ServerSettings, HttpHeaderParser)] = None,
    upgradedFromHead: Boolean = false)
    extends Http2Demux[Http2SubStream](http2Settings, initialRemoteSettings, upgraded, isServer = true,
      upgradedFromHead = upgradedFromHead) {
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

  override def createStreamErrorThrottle(): Option[Http2Demux.StreamErrorThrottle] =
    if (Http2Blueprint.throttlesResets(http2Settings.frameTypeThrottleFrameTypes))
      Some(new Http2Demux.StreamErrorThrottle(http2Settings))
    else None

  def maxConnectionAge: Duration = http2Settings.maxConnectionAge
  def maxConnectionAgeGrace: Duration = http2Settings.maxConnectionAgeGrace
  def maxConnectionAgeJitter: Double = http2Settings.maxConnectionAgeJitter
  def gracefulShutdownAdvisoryTimeout: FiniteDuration = http2Settings.gracefulShutdownAdvisoryTimeout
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
 * @param upgradedFromHead whether the request that upgraded the connection from HTTP/1.1 is a HEAD request. It is
 *                         stream 1, but its header section is never seen here.
 */
@InternalApi
private[http2] abstract class Http2Demux[Out >: Http2SubStream <: Http2IncomingStreamEvent](
    http2Settings: Http2CommonSettings,
    initialRemoteSettings: Seq[Setting],
    upgraded: Boolean,
    isServer: Boolean,
    failureOutput: Option[Http2ClientStreamFailure <:< Out] = None,
    upgradedFromHead: Boolean = false)
    extends GraphStageWithMaterializedValue[BidiShape[Http2SubStream, FrameEvent, FrameEvent, Out], ServerTerminator] {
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
  def gracefulShutdownAdvisoryTimeout: FiniteDuration

  // Only clients interpret response status codes.
  def isContentFreeFinalStatus(status: String): Boolean = false

  /** Called once per connection. Only servers limit the streams that they reset for stream errors of the peer. */
  def createStreamErrorThrottle(): Option[Http2Demux.StreamErrorThrottle] = None

  def createContinuePredicate(attributes: Attributes): ParsedHeadersFrame => Boolean = _ => false

  override def createLogicAndMaterializedValue(inheritedAttributes: Attributes): (GraphStageLogic, ServerTerminator) = {
    object Logic extends TimerGraphStageLogic(shape) with Http2MultiplexerSupport with Http2StreamHandling
        with GenericOutletSupport with StageLogging with LogHelper with ServerTerminator {
      logic =>

      import Http2Demux._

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

      override protected def logSource: Class[?] =
        if (isServer) classOf[Http2ServerDemux] else classOf[Http2ClientDemux]

      // cache debug state at the beginning to avoid that this has to be queried all the time
      override lazy val isDebugEnabled: Boolean = super.isDebugEnabled

      private val terminationPromise = Promise[Http.HttpTerminated]()
      private var terminating: Boolean = false
      // Set by a GOAWAY of the server and by the last local stream ID. Closes admission, not the transport.
      private var clientRetiring = false
      // Not derived from `peerLastStreamId`: a first GOAWAY usually names the maximum stream ID.
      private var goAwayReceived = false
      private val lastClientStreamId = if (isServer) 0 else ClientStreamIds.last(inheritedAttributes)
      private var peerLastStreamId = Int.MaxValue
      private var retirementDrainCheckPending = false
      private var retirementGoAwayQueued = false
      private val requestAdmissionRetirement =
        OptionVal(inheritedAttributes.get[Http2Demux.RequestAdmissionRetirement].orNull)
      private var clientReadClosed = false // logical read drain; the physical transport may still be closing
      private var closingClientStreams = false
      private var unansweredAtRetirement = false
      private var clientPrefinalFailure: Throwable = null
      private var clientResponseAwaitingPull = false
      override def isClientReadClosed: Boolean = clientReadClosed
      override def isClientRetiring: Boolean = clientRetiring

      // A result-aware connection reports pre-header upload failures per request instead of failing its result stream.
      override def onClientUploadFailedBeforeFinalHeaders(cause: Throwable): Unit =
        if (clientRetiring && !isClientResultAware && (clientPrefinalFailure eq null)) {
          unansweredAtRetirement = true
          clientPrefinalFailure = cause
        }

      private def notifyRequestAdmissionRetired(): Unit =
        requestAdmissionRetirement match {
          case OptionVal.Some(signal) => signal.retire()
          case OptionVal.None         => ()
        }

      /** Stops opening streams and lets the ones that are open finish, see `checkRetirementDrain`. */
      private def retireClient(): Unit = if (!clientRetiring) {
        clientRetiring = true
        setKeepGoing(true)
        // Notify a managed parent without cancelling substreamIn: cancelling under
        // CancellationStrategy.AfterDelay delays cutoff and can fail coupled stages.
        notifyRequestAdmissionRetired()
        discardPendingSubstream()
      }
      private var lastIdBeforeTermination: Int = 0
      // when the advisory round trip has to end, only set while one is in progress
      private var advisoryDeadline: OptionVal[Deadline] = OptionVal.None
      private def advisoryPending: Boolean = advisoryDeadline.isDefined
      private val shutdownBoundary =
        if (gracefulShutdownAdvisoryTimeout > Duration.Zero)
          OptionVal.Some(new ServerShutdownBoundary(if (upgraded) 1 else 0))
        else OptionVal.None

      override protected def admitPeerStream(streamId: Int, hasCapacity: Boolean): Boolean =
        shutdownBoundary match {
          case OptionVal.Some(boundary) => boundary.admit(streamId, hasCapacity)
          case _                        => hasCapacity
        }

      // when the forced close of a terminating connection is due, unset while no forced close is scheduled
      private var forcedCloseDeadline: OptionVal[Deadline] = OptionVal.None
      private val terminateCallback = getAsyncCallback[FiniteDuration](triggerTermination(_))
      override def terminate(deadline: FiniteDuration)(implicit ex: ExecutionContext): Future[Http.HttpTerminated] = {
        terminateCallback.invoke(deadline)
        terminationPromise.future
      }
      private def triggerTermination(deadline: Duration, skipAdvisory: Boolean = false): Unit = {
        if (!terminating) {
          log.debug(
            "Termination of this connection was triggered. Sending GOAWAY and waiting for open requests to complete for {}.",
            deadline)
          terminating = true
          val canStartAdvisory = shutdownBoundary match {
            // If the hard deadline is too close, the single-phase path sets the real boundary now.
            case OptionVal.Some(boundary) =>
              !skipAdvisory && boundary.isOpen && deadline > gracefulShutdownAdvisoryTimeout
            case _ => false
          }
          if (canStartAdvisory) {
            // Spend one budget on both handing off the PING and waiting for its ACK.
            advisoryDeadline = OptionVal.Some(Deadline.now + gracefulShutdownAdvisoryTimeout)
            scheduleOnce(AdvisoryTimeout, gracefulShutdownAdvisoryTimeout)
            multiplexer.pushControlFrame(
              GoAwayFrame(Int.MaxValue, ErrorCode.NO_ERROR, ByteString(VoluntaryClose)))
            multiplexer.pushControlFrame(AdvisoryPing)
          } else sendFinalShutdownGoAway()
          completeIfDone()
        }
        if (!isClosed(frameOut)) scheduleForcedCloseIfEarlier(deadline)
      }
      private def scheduleForcedCloseIfEarlier(deadline: Duration): Unit = deadline match {
        case deadline: FiniteDuration =>
          val due = Deadline.now + deadline
          val earlier = forcedCloseDeadline match {
            case OptionVal.Some(scheduled) => due < scheduled
            case _                         => true
          }
          if (earlier) {
            forcedCloseDeadline = OptionVal.Some(due)
            scheduleOnce(CompletionTimeout, deadline)
            advisoryDeadline match {
              // Announce the final boundary while there is still time to flush it and drain accepted streams.
              case OptionVal.Some(advisoryDue) if due <= advisoryDue => completeAdvisory()
              case _                                                 =>
            }
          }
        case _ => // no deadline, wait for open requests to complete
      }

      def frameOutFinished(cause: Throwable): Unit = {
        connectionAbortedBy(cause)
        // Fail the client response outlet before cleanup: closing the last stream can otherwise
        // complete it normally when the request input has already completed.
        if (!isServer && !isClosed(substreamOut))
          bufferedSubStreamOutput.fail(connectionWasAbortedException)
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
        if (initialRemoteSettings.nonEmpty) {
          debug(s"Applying ${initialRemoteSettings.length} initial settings!")
          applyRemoteSettings(initialRemoteSettings)
          closeOnConnectionError()
        }

        if (upgraded) openUpgradeRequestStream()

        if (awaitingServerSettings) setMaxConcurrentStreams(Http2Protocol.MaxConcurrentStreamsBeforeSettings)

        if (upgradedFromHead) registerHeadRequest(streamId = 1)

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

      // Reporting the last stream ID to the peer closes admission, so that no later request can exceed it.
      private def goAwayLastStreamId(): Int = shutdownBoundary match {
        case OptionVal.Some(boundary) => boundary.finish()
        case _                        => lastStreamId()
      }

      private def sendFinalShutdownGoAway(): Unit = {
        advisoryDeadline = OptionVal.None
        cancelTimer(AdvisoryTimeout)
        if (!retirementGoAwayQueued) pushGOAWAY(ErrorCode.NO_ERROR, VoluntaryClose)
        lastIdBeforeTermination = goAwayLastStreamId()
      }

      private def completeAdvisory(): Unit = if (advisoryPending) {
        sendFinalShutdownGoAway()
        completeIfDone()
      }

      override def pushGOAWAY(errorCode: ErrorCode, debug: String): Unit =
        if (errorCode == ErrorCode.NO_ERROR)
          multiplexer.pushControlFrame(GoAwayFrame(goAwayLastStreamId(), errorCode, ByteString(debug)))
        else if (connectionError.isEmpty) {
          // A connection error also closes the connection (RFC 9113, section 5.4.1). It is often detected in the
          // middle of the stream state machine, so only record it here and let the handler that is running close the
          // connection once it is done.
          val error = new Http2Compliance.Http2ConnectionErrorException(errorCode, debug, goAwayLastStreamId())
          connectionError = OptionVal.Some(error)
          connectionAbortedBy(error)
        }

      private val streamErrorThrottle: Option[Http2Demux.StreamErrorThrottle] = stage.createStreamErrorThrottle()
      override def onClientStreamError(): Unit =
        streamErrorThrottle.foreach { throttle =>
          if (!throttle.tryAcquire()) pushGOAWAY(ErrorCode.ENHANCE_YOUR_CALM, throttle.exceededMessage)
        }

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
        if (!clientReadClosed && allowReadingIncomingFrames && !hasBeenPulled(frameIn) && !isClosed(frameIn))
          pull(frameIn)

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
        if (!clientReadClosed && !clientRetiring && pendingSubstream.isDefined && canAdmitOutgoingSubstream) {
          val sub = pendingSubstream.get
          pendingSubstream = OptionVal.None
          admitOutgoingSubstream(sub)
        }
      }

      def tryPullSubStreams(): Unit = {
        if (!clientReadClosed && !clientRetiring && !hasBeenPulled(substreamIn) &&
          (isServer || canAdmitOutgoingSubstream)) {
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
        // No stream can follow the one with the last ID. Retire before opening it, which can already end it.
        if (sub.streamId == lastClientStreamId) retireClient()
        handleOutgoingCreated(sub)
        tryPullSubStreams()
      }

      // -----------------------------------------------------------------
      setHandler(frameIn,
        new InHandler {

          override def onUpstreamFinish(): Unit =
            if (isServer) {
              // Completing the stage would complete the request entities that are still open, so that an upload which
              // was cut off would look complete to the application.
              shutdownStreamHandling()
              super.onUpstreamFinish()
            } else beginClientReadDrain()

          def onPush(): Unit = {
            val frame = grab(frameIn)
            // A pending pull can still complete while a retired transport closes.
            if (clientReadClosed) return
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
              case p: PriorityFrame => multiplexer.updatePriority(p)

              // A late response to a request that the server excluded with a GOAWAY. Do not let it fail the connection,
              // which still serves the accepted requests. The state machine ignores the other frames of such a stream.
              case h: ParsedHeadersFrame if h.streamId > peerLastStreamId && h.streamId <= lastStreamId() =>

              case s: StreamFrameEvent =>
                if (!terminating || advisoryPending)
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

              case _: GoAwayFrame if isServer =>
                // The client's last stream ID covers server-initiated streams (push is not supported).
                // Start draining on any client GOAWAY (matching Go's HTTP/2 server): our own GOAWAY
                // reports the highest incoming stream ID recorded so far without implying acceptance.
                // Streams that are already open may finish (RFC 9113, section 6.8), so there is no deadline.
                // Everything that the client sent before its GOAWAY has already arrived, so there are no requests
                // in flight that an advisory round trip would have to wait for.
                if (!terminating) triggerTermination(Duration.Inf, skipAdvisory = true)

              // The error code makes no difference here (RFC 9113, section 6.8). It needs no deadline either: after an
              // error the server has to close the connection (section 5.4.1), which ends the streams that are still open.
              // A complete response stays readable, whatever its stream ID: a server that fails can report 0 although it
              // has sent one, see `Http2Blueprint.errorHandling`.
              case GoAwayFrame(lastStreamId, errorCode, _) if !isServer =>
                debug(s"Got $frame")
                goAwayReceived = true
                retireClient()
                peerLastStreamId = multiplexer.retireClientRequests(math.min(peerLastStreamId, lastStreamId))
                // For the same reason an error with stream ID 0 does not tell that the server has processed nothing.
                val excluded = lastStreamId > 0 || errorCode == ErrorCode.NO_ERROR
                val rejected = retainCompletedClientEntities(peerLastStreamId, excluded,
                  id =>
                    if (excluded) new GoAwayExcludedStreamException(id) else new GoAwayUncertainStreamException(id))
                unansweredAtRetirement ||= rejected

              case PingFrame(true, data) =>
                if (data == AdvisoryPing.data) {
                  completeAdvisory() // does nothing if the ACK arrives after the advisory has timed out
                } else if (data != ConfigurablePing.Ping.data) {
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
            // The drain only advances once every accepted response has ended, so skip the check for all other frames.
            if (clientRetiring && clientResponsesFinished) completeIfDone()
            closeOnConnectionError()
            pullFrameIn()
          }

          override def onUpstreamFailure(ex: Throwable): Unit = {
            if (clientReadClosed) return // the accepted response data is already owned by the drain
            ex match {
              case e: Http2Compliance.InvalidConnectionPreface =>
                failStage(e)

              // every IllegalHttp2StreamIdException will be a GOAWAY with PROTOCOL_ERROR
              case e: Http2Compliance.IllegalHttp2StreamIdException =>
                pushGOAWAY(ErrorCode.PROTOCOL_ERROR, e.getMessage)

              case e: Http2Compliance.Http2ProtocolException =>
                pushGOAWAY(e.errorCode, e.getMessage)

              // handle every unhandled exception
              case NonFatal(e) =>
                super.onUpstreamFailure(e)
            }
            closeOnConnectionError()
          }
        })

      // -----------------------------------------------------------------
      // FIXME: What if user handler doesn't pull in new substreams? Should we reject them
      //        after a while or buffer only a limited amount?
      val bufferedSubStreamOutput = new BufferedOutlet[Out](fromOutlet(substreamOut)) {
        override protected def doPush(event: Out): Unit = {
          if (!isServer) clientResponseAwaitingPull = true
          if (queuedFailureResults > 0 && event.isInstanceOf[Http2ClientStreamFailure]) queuedFailureResults -= 1
          super.doPush(event)
        }

        override def onPull(): Unit = {
          clientResponseAwaitingPull = false
          val before = queuedFailureResults
          super.onPull()
          if (clientReadClosed || clientRetiring) completeIfDone()
          else if (before > 0 && queuedFailureResults == 0) tryPullSubStreams()
        }

        override def onDownstreamFinish(cause: Throwable): Unit =
          if (!clientReadClosed) super.onDownstreamFinish(cause)
          else {
            // Only close streams that are still queued here; a pushed response may already have reached the application.
            val discardedIds = buffer.iterator().asScala.map(_.streamId).toVector
            buffer.clear()
            closingClientStreams = true
            try discardedIds.foreach(discardUndeliveredClientEntity)
            finally closingClientStreams = false
            completeIfDone()
          }
      }
      override def dispatchSubstream(initialHeaders: ParsedHeadersFrame, data: Either[ByteString, Source[Any, Any]],
          correlationAttributes: Map[AttributeKey[?], ?]): Unit =
        bufferedSubStreamOutput.push(Http2SubStream(initialHeaders, OptionVal.None, data, correlationAttributes))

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
            enqueueClientFailure(output(Http2LocalUploadFailure(streamId, cause, correlationAttributes)))
          case None => false
        }

      override def dispatchClientLocalReset(streamId: Int, code: ErrorCode,
          correlationAttributes: Map[AttributeKey[?], ?]): Unit =
        if (!isClosed(substreamOut)) failureOutput.foreach { output =>
          val cause = new LocallyResetStreamException(streamId, code)
          val _ = enqueueClientFailure(output(Http2LocalReset(streamId, cause, correlationAttributes)))
        }

      override def dispatchClientRetirementFailure(streamId: Int, correlationAttributes: Map[AttributeKey[?], ?],
          excluded: Boolean): Boolean =
        failureOutput match {
          // A connection that ran out of stream IDs also retires, but then nothing tells what the peer has processed.
          case Some(output) if goAwayReceived && !isClosed(substreamOut) =>
            // Each caller owns its Throwable, including its mutable cause and suppressed exceptions.
            val cause: Throwable =
              if (excluded) new GoAwayExcludedStreamException(streamId)
              else new GoAwayUncertainStreamException(streamId)
            enqueueClientFailure(output(Http2RetiredRequest(streamId, cause, correlationAttributes)))
          case _ => false
        }

      private def enqueueClientFailure(failure: Out): Boolean = {
        queuedFailureResults += 1
        bufferedSubStreamOutput.push(failure)
        true
      }

      // -----------------------------------------------------------------
      override def onAllStreamsClosed(): Unit = completeIfDone()
      override def onRetiringStreamClosed(): Unit = if (!clientReadClosed) completeIfDone()
      override def onAllDataFlushed(): Unit = completeIfDone()

      /**
       * Cancels an inlet of a client connection that can still have something to deliver. A `stream-cancellation-delay`
       * keeps the inlet open for that time, and `cancel` installs a handler that completes the stage if the upstream
       * ends in the meantime. That would drop buffered responses and truncate retained response entities.
       *
       * The end of the upstream still closes the inlet. A draining connection ends its responses earlier once the
       * request source is closed, see `finishClientResponses`, so it looks again then, as it would without a delay.
       */
      private def cancelInput(
          in: Inlet[?], cause: Throwable = SubscriptionWithCancelException.NoMoreElementsNeeded): Unit =
        if (!isClosed(in)) {
          cancel(in, cause)
          setHandler(in,
            new InHandler {
              override def onPush(): Unit = ()
              override def onUpstreamFinish(): Unit = if (clientReadClosed) completeIfDone()
              override def onUpstreamFailure(ex: Throwable): Unit = if (clientReadClosed) completeIfDone()
            })
        }

      private def beginClientReadDrain(): Unit = if (!clientReadClosed) {
        clientReadClosed = true
        closingClientStreams = true
        // The response stream and transport may end before a delivered entity has been consumed.
        setKeepGoing(true)
        cancelTimer(ConfigurablePing.Tick)
        notifyRequestAdmissionRetired()
        // On bare peer EOF for a direct connection, cancel request admission immediately as before.
        // Managed connections use the non-cancelling retirement signal, and retiring direct connections
        // defer cancellation until drain completes so coupled consumers are not cut off.
        if (requestAdmissionRetirement.isEmpty && !clientRetiring)
          cancelInput(substreamIn, Http2Demux.IncomingReadComplete)
        discardPendingSubstream()
        // Retire the writer at the same time; retained response buffers no longer need to send frames.
        if (!isClosed(frameOut)) complete(frameOut)
        val unansweredAtEof = retainCompletedClientEntities()
        unansweredAtRetirement ||= unansweredAtEof
        closingClientStreams = false
        scheduleOnce(ReadCompletionTimeout, completionTimeout)
        completeIfDone()
      }

      private def abortClientDrain(): Unit = {
        val message =
          if (clientReadClosed)
            "HTTP/2 client response drain reached its deadline after read completion " +
            "(the 'completion-timeout' setting or an earlier graceful close deadline)."
          else "HTTP/2 client response drain reached its deadline during connection retirement."
        debug(message)
        connectionAbortedBy(new TimeoutException(message))
        if (clientReadClosed || clientResponsesFinished) finishClientResponses(atDeadline = true)
        if (!isClosed(substreamOut))
          bufferedSubStreamOutput.fail(connectionWasAbortedException)
        shutdownStreamHandling()
        completeStage()
      }

      private def finishClientResponses(atDeadline: Boolean = false): Unit =
        if (bufferedSubStreamOutput.buffer.isEmpty && !isClosed(substreamOut)) {
          if (!unansweredAtRetirement) {
            // The last response can still wait for demand in a later stage. Ending this stage before that response is
            // read cancels substreamIn, which would stop a coupled application.
            if (atDeadline || !clientResponseAwaitingPull || isClosed(substreamIn)) complete(substreamOut)
          }
          // Failing an outlet can overtake a just-pushed element; wait for the next pull or the drain deadline.
          else if (!clientResponseAwaitingPull) {
            val cause =
              if (clientPrefinalFailure ne null) clientPrefinalFailure
              else connectionWasAbortedException
            fail(substreamOut, cause)
          }
        }

      // Multiplexer and stream callbacks may run in the middle of a transition. Observe their committed states.
      private val checkRetirementDrain = getAsyncCallback[Unit] { _ =>
        retirementDrainCheckPending = false
        if (!clientReadClosed && clientResponsesFinished) {
          // The server decides how long the responses it accepted take, so there is no deadline before this point.
          // What is left depends on the application or on the peer's flow control: responses that wait for demand,
          // entities that are not read yet and unfinished uploads.
          scheduleForcedCloseIfEarlier(completionTimeout)
          finishClientResponses()
          // Finish the writer without canceling the transport's read side while a retained
          // response entity still needs this stage. Actual read EOF may arrive during this drain.
          if (clientUploadsFinished && multiplexer.hasFlushedAllData) {
            if (terminating || retirementGoAwayQueued || isClosed(frameIn) || isClosed(frameOut))
              beginClientReadDrain()
            else {
              // A subsequent committed flush check closes the writer after the frame reaches its outlet.
              retirementGoAwayQueued = true
              // This client disables server push, so it has no peer-initiated stream to acknowledge.
              multiplexer.pushControlFrame(GoAwayFrame(0, ErrorCode.NO_ERROR, ByteString.empty))
            }
          }
        }
      }

      private def completeIfDone(): Unit = {
        // Closing the last stream gets here before the running handler reaches `closeOnConnectionError`. The
        // connection error has to fail the stage, a normal completion would close the connection without the GOAWAY.
        if (connectionError.isDefined) return
        if (clientReadClosed) {
          if (!closingClientStreams) {
            finishClientResponses()
            // This also cancels a request side that is still open. The stages in front of this one hold that
            // cancellation back for `stream-cancellation-delay`, so that a coupled application can complete first.
            if (activeStreamCount() == 0 && isClosed(substreamOut)) completeStage()
          }
          return
        }
        if (clientRetiring) {
          if (!retirementDrainCheckPending) {
            retirementDrainCheckPending = true
            checkRetirementDrain.invoke(())
          }
          return
        }
        val noMoreOutgoingStreams =
          (terminating || (isClosed(substreamIn) && pendingSubstream.isEmpty)) && activeStreamCount() == 0
        def allOutgoingDataFlushed = isClosed(frameOut) || multiplexer.hasFlushedAllData
        if (!advisoryPending && noMoreOutgoingStreams && allOutgoingDataFlushed) {
          log.debug("Closing connection after all streams are done and all data has been flushed.")
          if (isServer)
            completeStage()
          else {
            cancelInput(frameIn)
            complete(frameOut)
            cancelInput(substreamIn)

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
            // Retirement may leave one outstanding pull on a direct connection. It must not open a stream.
            if (clientReadClosed || clientRetiring) settleUnadmittedSubstream(sub)
            // SETTINGS can lower the peer's limit after we have pulled. Keep that single request until
            // a SETTINGS update or a closed stream permits opening it.
            else if (isServer || canAdmitOutgoingSubstream) admitOutgoingSubstream(sub)
            else pendingSubstream = OptionVal.Some(sub)
          }

          override def onUpstreamFinish(): Unit =
            if (isServer) // on the server side conservatively shut everything down if user handler completes prematurely
              super.onUpstreamFinish()
            else { // on the client side allow ongoing responses to be delivered for a while even if requests are done
              completeIfDone()
              // Keep the deadline even if the writer closed while a response waits for downstream demand.
              scheduleForcedCloseIfEarlier(completionTimeout)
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
                  failStage(new Http2Compliance.Http2ProtocolException(ex.errorCode, ex.getMessage,
                    goAwayLastStreamId()))
                  settingsAppliedOk = false
              }
            } else {
              pushGOAWAY(FLOW_CONTROL_ERROR, s"Invalid value for SETTINGS_INITIAL_WINDOW_SIZE: $value")
              settingsAppliedOk = false
            }
          case Setting(Http2Protocol.SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, value) =>
            // RFC 9113, section 6.5.2: a value outside of 2^14 to 2^24-1 is a connection error of type
            // PROTOCOL_ERROR. The frame is not acknowledged then, and the value is not adopted.
            try {
              Http2Compliance.validateMaxFrameSize(value)
              multiplexer.updateMaxFrameSize(value)
            } catch {
              case ex: Http2Compliance.Http2ProtocolException =>
                pushGOAWAY(ex.errorCode, ex.getMessage)
                settingsAppliedOk = false
            }
          case Setting(Http2Protocol.SettingIdentifier.SETTINGS_ENABLE_PUSH, value) =>
            // RFC 9113, section 6.5.2: any value other than 0 or 1 is a connection error of type PROTOCOL_ERROR.
            // A server cannot be pushed to, so a client treats a server that sets it to 1 the same way. A valid
            // value needs no further handling: this implementation never pushes.
            if (value != 0 && (value != 1 || !isServer)) {
              pushGOAWAY(ErrorCode.PROTOCOL_ERROR, s"Invalid value for SETTINGS_ENABLE_PUSH: $value")
              settingsAppliedOk = false
            }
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
          // that is already in progress. A drain that a client GOAWAY started has no deadline of its own, so
          // the grace period applies to it.
          if (terminating && forcedCloseDeadline.isDefined)
            debug(
              "Connection reached the configured max-connection-age while a termination is already in progress, nothing to do")
          else {
            debug("Connection reached the configured max-connection-age, closing it gracefully")
            triggerTermination(maxConnectionAgeGrace)
          }
        case RequestEntitySubscriptionTimeout(streamId) =>
          requestEntitySubscriptionTimeout.foreach(requestEntitySubscriptionTimedOut(streamId, _))
        case AdvisoryTimeout =>
          completeAdvisory()
        case ReadCompletionTimeout =>
          abortClientDrain()
        case CompletionTimeout if clientReadClosed || clientRetiring =>
          abortClientDrain()
        case CompletionTimeout =>
          // If the earlier timer callback was delayed, try to deliver the final boundary without delaying close.
          if (advisoryPending && !isClosed(frameOut))
            sendFinalShutdownGoAway()
          val message =
            if (isServer)
              "Timeout: requests in flight did not complete within the termination deadline (the deadline passed to terminate, or the 'max-connection-age-grace' setting). Closing pending HTTP/2 streams."
            else
              "Timeout: Peer didn't finish in-flight requests. Closing pending HTTP/2 streams. Increase this timeout via the 'completion-timeout' setting."
          info(message)

          connectionAbortedBy(new TimeoutException(message))
          shutdownStreamHandling()
          completeStage()
      }

      private def discardPendingSubstream(): Unit = {
        if (pendingSubstream.isDefined) {
          val sub = pendingSubstream.get
          pendingSubstream = OptionVal.None
          settleUnadmittedSubstream(sub)
        }
      }

      /** Ends a request that was pulled but never opened a stream, with a result if this connection can deliver one. */
      private def settleUnadmittedSubstream(sub: Http2SubStream): Unit = {
        val _ = dispatchClientRetirementFailure(sub.streamId, sub.correlationAttributes, excluded = true)
        // Admission never materialized this entity. Cancel its source in a separate graph.
        try sub.data.foreach(_.runWith(Sink.cancelled)(materializer))
        catch {
          case NonFatal(ex) =>
            log.debug("Could not cancel the pending HTTP/2 request entity during connection shutdown: {}",
              ex.getClass.getSimpleName)
        }
      }

      override def postStop(): Unit = {
        try discardPendingSubstream()
        finally {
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

  /**
   * The cause with which a client cancels its request input on a clean transport read EOF when no
   * [[RequestAdmissionRetirement]] reached it. `PersistentConnection` stops dispatching on it instead of
   * treating it as a broken connection.
   */
  case object IncomingReadComplete
      extends RuntimeException("HTTP/2 peer completed its input") with scala.util.control.NoStackTrace

  /**
   * Per-connection non-cancelling retirement signal owned by `PersistentConnection`.
   * Written once by `Http2Demux` when the connection stops admitting new requests; read by
   * `PersistentConnection` to park further requests for a replacement connection without
   * cancelling `substreamIn` while accepted work drains.
   */
  final class RequestAdmissionRetirement(onRetired: () => Unit) extends Attributes.Attribute {
    private val retired = new AtomicBoolean(false)
    def isRetired: Boolean = retired.get()
    def retire(): Unit =
      if (retired.compareAndSet(false, true)) onRetired()
  }

  /**
   * Limits how many streams of a connection a server resets for stream errors of the client, with the rate of
   * `frame-type-throttle`. This budget is separate from the one for the frames of the client, which
   * `Http2Blueprint.frameTypeThrottle` counts before they get to the demux.
   */
  final class StreamErrorThrottle(settings: Http2ServerSettings) {
    import settings.{
      frameTypeThrottleBurst => burst,
      frameTypeThrottleCost => cost,
      frameTypeThrottleInterval => interval
    }

    private val budget = new NanoTimeTokenBucket(burst, interval.toNanos / cost)
    budget.init()

    /** Counts one more stream. Returns `false` if that is more than the budget allows. */
    def tryAcquire(): Boolean = budget.offer(1) == 0

    def exceededMessage: String =
      s"Peer exceeded the configured frame-type-throttle rate of $cost per $interval (burst $burst) " +
      "for streams reset because of a stream error"
  }

  case object CompletionTimeout
  final case class RequestEntitySubscriptionTimeout(streamId: Int)
  case object ReadCompletionTimeout
  case object MaxConnectionAge
  case object AdvisoryTimeout

  // Distinct from the keepalive PING, and sent at most once per connection.
  private val AdvisoryPing = PingFrame(ack = false, ByteString("shutdown"))
  private val VoluntaryClose = "Voluntary connection close."

  // Track only requests which could be processed, not all stream IDs observed by the connection.
  // Announcing the final boundary closes admission before any later GOAWAY or request can change it.
  private[http2] final class ServerShutdownBoundary(initialStreamId: Int) {
    private var largestAdmittedStreamId = initialStreamId
    private var open = true

    def isOpen: Boolean = open

    def admit(streamId: Int, hasCapacity: Boolean): Boolean =
      if (open && hasCapacity) {
        largestAdmittedStreamId = math.max(largestAdmittedStreamId, streamId)
        true
      } else false

    def finish(): Int = {
      open = false
      largestAdmittedStreamId
    }
  }
}
