/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.engine.ws

import java.util.Random

import scala.concurrent.{ ExecutionContext, Future }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.impl.engine.ws.FrameOutHandler.Input
import pekko.http.impl.engine.ws.Protocol.Opcode
import pekko.http.impl.settings.WebSocketSettingsImpl
import pekko.http.impl.util.StreamUtils
import pekko.http.scaladsl.model.ws._
import pekko.http.scaladsl.settings.WebSocketSettings
import pekko.stream._
import pekko.stream.scaladsl._
import pekko.stream.stage._
import pekko.util.ByteString

/**
 * INTERNAL API
 *
 * Defines components of the websocket stack.
 */
@InternalApi
private[http] object WebSocket {
  import FrameHandler._

  /**
   * A stack of all the higher WS layers between raw frames and the user API.
   */
  def stack(
      serverSide: Boolean,
      websocketSettings: WebSocketSettings,
      log: LoggingAdapter): BidiFlow[FrameEvent, Message, Message, FrameEvent, NotUsed] =
    stack(serverSide, websocketSettings, None, websocketSettings.closeTimeout, log)

  def stack(
      serverSide: Boolean,
      websocketSettings: WebSocketSettings,
      perMessageDeflate: Option[PerMessageDeflate.Negotiated],
      log: LoggingAdapter): BidiFlow[FrameEvent, Message, Message, FrameEvent, NotUsed] =
    stack(serverSide, websocketSettings, perMessageDeflate, websocketSettings.closeTimeout, log)

  def stack(
      serverSide: Boolean,
      websocketSettings: WebSocketSettings,
      perMessageDeflate: Option[PerMessageDeflate.Negotiated] = None,
      closeTimeout: FiniteDuration,
      log: LoggingAdapter): BidiFlow[FrameEvent, Message, Message, FrameEvent, NotUsed] =
    stack(serverSide, websocketSettings, perMessageDeflate, closeTimeout, log, _ => true)

  def stack(
      serverSide: Boolean,
      websocketSettings: WebSocketSettings,
      perMessageDeflate: Option[PerMessageDeflate.Negotiated],
      log: LoggingAdapter,
      shouldCompress: Message => Boolean): BidiFlow[FrameEvent, Message, Message, FrameEvent, NotUsed] =
    stack(serverSide, websocketSettings, perMessageDeflate, websocketSettings.closeTimeout, log, shouldCompress)

  def stack(
      serverSide: Boolean,
      websocketSettings: WebSocketSettings,
      perMessageDeflate: Option[PerMessageDeflate.Negotiated],
      closeTimeout: FiniteDuration,
      log: LoggingAdapter,
      shouldCompress: Message => Boolean): BidiFlow[FrameEvent, Message, Message, FrameEvent, NotUsed] =
    stackWithExtension(serverSide, websocketSettings,
      perMessageDeflate.map(_.messageBidiFlow).getOrElse(BidiFlow.identity),
      closeTimeout, log, perMessageDeflate.map(_ => shouldCompress))

  private type ExtensionLayer = BidiFlow[FrameEventOrError, FrameEventOrError, FrameEvent, FrameEvent, NotUsed]

  def clientStack(
      settings: WebSocketSettings,
      compression: Future[Option[PerMessageDeflate.Negotiated]],
      log: LoggingAdapter): BidiFlow[FrameEvent, Message, Message, FrameEvent, NotUsed] =
    stackWithExtension(false, settings, clientExtension(compression), settings.closeTimeout, log, None)

  private def clientExtension(compression: Future[Option[PerMessageDeflate.Negotiated]]): ExtensionLayer = {
    implicit val ec: ExecutionContext = ExecutionContext.parasitic
    // Both directions wait for the same negotiated value. Deflation selects data frames before client masking.
    BidiFlow.fromFlows(
      Flow.futureFlow(compression.map(_.fold(Flow[FrameEventOrError])(_.clientInflaterFlow))),
      Flow.futureFlow(compression.map(_.fold(Flow[FrameEvent])(_.clientDeflaterFlow))))
  }

  private def stackWithExtension(
      serverSide: Boolean,
      websocketSettings: WebSocketSettings,
      extension: ExtensionLayer,
      closeTimeout: FiniteDuration,
      log: LoggingAdapter,
      shouldCompress: Option[Message => Boolean]): BidiFlow[FrameEvent, Message, Message, FrameEvent, NotUsed] =
    wireLayers(serverSide, websocketSettings, extension)
      .atop(frameHandling(serverSide, closeTimeout, log))
      .atop(periodicKeepAlive(websocketSettings))
      .atop(messageAPI(serverSide, shouldCompress))

  def stackWithCommands(
      serverSide: Boolean,
      websocketSettings: WebSocketSettings,
      perMessageDeflate: Option[PerMessageDeflate.Negotiated],
      log: LoggingAdapter,
      shouldCompress: Message => Boolean)
      : BidiFlow[FrameEvent, Message, WebSocketCommand, FrameEvent, Future[Option[WebSocketPeerClose]]] =
    commandStackWithExtension(serverSide, websocketSettings,
      perMessageDeflate.map(_.messageBidiFlow).getOrElse(BidiFlow.identity), log,
      perMessageDeflate.map(_ => shouldCompress))

  def clientStackWithCommands(
      settings: WebSocketSettings,
      compression: Future[Option[PerMessageDeflate.Negotiated]],
      log: LoggingAdapter)
      : BidiFlow[FrameEvent, Message, WebSocketCommand, FrameEvent, Future[Option[WebSocketPeerClose]]] =
    commandStackWithExtension(false, settings, clientExtension(compression), log, None)

  private def commandStackWithExtension(
      serverSide: Boolean,
      websocketSettings: WebSocketSettings,
      extension: ExtensionLayer,
      log: LoggingAdapter,
      shouldCompress: Option[Message => Boolean])
      : BidiFlow[FrameEvent, Message, WebSocketCommand, FrameEvent, Future[Option[WebSocketPeerClose]]] = {
    val handling = BidiFlow.fromFlowsMat(
      FrameHandler.createWithPeerClose(serverSide),
      FrameOutHandler.create(serverSide, websocketSettings.closeTimeout, log, replyToPeerCloseImmediately = true))(
      Keep.left)
    val rendering = MessageToFrameRenderer.createWithCommands(serverSide, shouldCompress).via(LiftCommandCompletions)
    wireLayers(serverSide, websocketSettings, extension)
      .atopMat(handling)(Keep.right)
      .atop(periodicKeepAlive(websocketSettings))
      .atop(messageAPIWithRenderer(rendering, CommandBypassRouter, CommandBypassMerge))
  }

  private def wireLayers(serverSide: Boolean, websocketSettings: WebSocketSettings, extension: ExtensionLayer) =
    masking(serverSide, websocketSettings.randomFactory)
      .atop(idleTimeout(websocketSettings))
      .atop(FrameLogger.logFramesIfEnabled(websocketSettings.logFrames))
      .atop(extension)

  /** The lowest layer that implements the binary protocol */
  def framing: BidiFlow[ByteString, FrameEvent, FrameEvent, ByteString, NotUsed] =
    BidiFlow.fromFlows(
      Flow[ByteString].via(FrameEventParser),
      Flow[FrameEvent].via(new FrameEventRenderer))
      .named("ws-framing")

  /** The layer that handles masking using the rules defined in the specification */
  def masking(serverSide: Boolean, maskingRandomFactory: () => Random)
      : BidiFlow[FrameEvent, FrameEventOrError, FrameEvent, FrameEvent, NotUsed] =
    Masking(serverSide, maskingRandomFactory)
      .named("ws-masking")

  /**
   * The layer that transparently monitors frames in both directions and fails the flow
   * with a [[WebSocketIdleTimeoutException]] if no frame is passed within the configured time.
   *
   * It sits below frame handling, so that control frames (e.g. a Pong replying to a keep-alive Ping) count as activity.
   */
  def idleTimeout(settings: WebSocketSettings)
      : BidiFlow[FrameEventOrError, FrameEventOrError, FrameEvent, FrameEvent, NotUsed] = {
    if (settings.receiveIdleTimeout == Duration.Inf && settings.sendIdleTimeout == Duration.Inf) BidiFlow.identity
    else {
      val receiveIdleTimeoutFlow = settings.receiveIdleTimeout match {
        case receiveIdleTimeout: FiniteDuration =>
          Flow.fromGraph(new IdleTimeout[FrameEventOrError](receiveIdleTimeout, "received", "receive-idle-timeout"))
        case _ => Flow[FrameEventOrError]
      }
      val sendIdleTimeoutFlow = settings.sendIdleTimeout match {
        case sendIdleTimeout: FiniteDuration =>
          Flow.fromGraph(new IdleTimeout[FrameEvent](sendIdleTimeout, "sent", "send-idle-timeout"))
        case _ => Flow[FrameEvent]
      }
      BidiFlow.fromFlows(receiveIdleTimeoutFlow, sendIdleTimeoutFlow)
    }
  }

  /**
   * Like `Flow.idleTimeout`, but fails with a [[WebSocketIdleTimeoutException]] in both directions (downstream failure
   * and upstream cancellation). The `StreamIdleTimeoutException` of `Flow.idleTimeout`, like any other `TimeoutException`,
   * would be reported as a TCP idle timeout by the client side TCP connection.
   */
  private final class IdleTimeout[T](timeout: FiniteDuration, direction: String, setting: String)
      extends GraphStage[FlowShape[T, T]] {
    val in: Inlet[T] = Inlet("WebSocketIdleTimeout.in")
    val out: Outlet[T] = Outlet("WebSocketIdleTimeout.out")
    override val shape: FlowShape[T, T] = FlowShape(in, out)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new TimerGraphStageLogic(shape) with InHandler with OutHandler {
        private val timeoutNanos = timeout.toNanos
        private var nextDeadline: Long = System.nanoTime + timeoutNanos

        setHandlers(in, out, this)

        override def preStart(): Unit = {
          // same check interval as the `Flow.idleTimeout` implementation
          val checkInterval =
            math.min(math.max(timeoutNanos / 8, 100.millis.toNanos), timeoutNanos / 2).nanos
          scheduleWithFixedDelay(None, checkInterval, checkInterval)
        }

        override def onPush(): Unit = {
          nextDeadline = System.nanoTime + timeoutNanos
          push(out, grab(in))
        }

        override def onPull(): Unit = pull(in)

        override protected def onTimer(timerKey: Any): Unit =
          if (nextDeadline - System.nanoTime < 0)
            failStage(new WebSocketIdleTimeoutException(
              s"No WebSocket frame $direction within the $setting of ${timeout.toCoarsest}"))
      }
  }

  /** The layer that transparently injects (if enabled) keepAlive Ping or Pong messages when connection is idle */
  def periodicKeepAlive(settings: WebSocketSettings)
      : BidiFlow[FrameHandler.Output, FrameHandler.Output, FrameOutHandler.Input, FrameOutHandler.Input, NotUsed] = {
    settings.periodicKeepAliveMaxIdle match {
      case maxIdle: FiniteDuration =>
        val noCustomData = WebSocketSettingsImpl.hasNoCustomPeriodicKeepAliveData(settings)
        val mkFrame = settings.periodicKeepAliveMode match {
          case "ping" if noCustomData => mkDirectAnswerPing // sending Ping should result in a Pong back
          case "ping"                 =>
            () => DirectAnswer(FrameEvent.fullFrame(Opcode.Ping, None, periodicKeepAliveData(settings), fin = true))

          case "pong" if noCustomData => mkDirectAnswerPong // sending Pong means we do not expect a reply
          case "pong"                 =>
            () => DirectAnswer(FrameEvent.fullFrame(Opcode.Pong, None, periodicKeepAliveData(settings), fin = true))

          case other => throw new IllegalArgumentException(s"Unsupported periodic-keep-alive-mode. " +
              s"Found: [$other] however only [ping] and [pong] are supported")
        }

        BidiFlow.fromFlows(
          Flow[FrameHandler.Output].keepAlive(maxIdle, mkFrame),
          Flow[Input])
      case _ =>
        BidiFlow.identity
    }
  }

  /** RFC 6455 section 5.5: all control frames must have a payload length of 125 bytes or less. */
  private final val MaxControlFramePayloadLength = 125

  private def periodicKeepAliveData(settings: WebSocketSettings): ByteString = {
    val data = settings.periodicKeepAliveData()
    if (data.length > MaxControlFramePayloadLength)
      throw new IllegalArgumentException(
        s"WebSocket periodic keep-alive data must be at most $MaxControlFramePayloadLength bytes " +
        s"(the control frame payload limit), but the configured supplier returned ${data.length} bytes")
    data
  }

  private final val PingFullFrame: FrameStart =
    FrameEvent.fullFrame(Opcode.Ping, None, ByteString.empty, fin = true)
  private final val mkDirectAnswerPing = () => DirectAnswer(PingFullFrame)

  private final val PongFullFrame: FrameStart =
    FrameEvent.fullFrame(Opcode.Pong, None, ByteString.empty, fin = true)
  private final val mkDirectAnswerPong = () => DirectAnswer(PongFullFrame)

  /**
   * The layer that implements all low-level frame handling, like handling control frames, collecting messages
   * from frames, decoding text messages, close handling, etc.
   */
  def frameHandling(
      serverSide: Boolean,
      closeTimeout: FiniteDuration,
      log: LoggingAdapter)
      : BidiFlow[FrameEventOrError, FrameHandler.Output, FrameOutHandler.Input, FrameStart, NotUsed] =
    BidiFlow.fromFlows(
      FrameHandler.create(server = serverSide),
      FrameOutHandler.create(serverSide, closeTimeout, log))
      .named("ws-frame-handling")

  /* Completes this branch of the flow if no more messages are expected and converts close codes into errors */
  private object PrepareForUserHandler extends GraphStage[FlowShape[MessagePart, MessagePart]] {
    val in = Inlet[MessagePart]("PrepareForUserHandler.in")
    val out = Outlet[MessagePart]("PrepareForUserHandler.out")
    override val shape = FlowShape(in, out)
    override def initialAttributes: Attributes = Attributes.name("PrepareForUserHandler")

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler {
        var inMessage = false
        override def onPush(): Unit = grab(in) match {
          case PeerClosed(code, reason) =>
            if (code.exists(Protocol.CloseCodes.isError)) failStage(new PeerClosedConnectionException(code.get, reason))
            else if (inMessage)
              failStage(new ProtocolException(s"Truncated message, peer closed connection in the middle of message."))
            else completeStage()
          case ActivelyCloseWithCode(code, reason) =>
            if (code.exists(Protocol.CloseCodes.isError))
              failStage(new ProtocolException(s"Closing connection with error code $code"))
            else failStage(new IllegalStateException("Regular close from FrameHandler is unexpected"))
          case x: MessageDataPart =>
            inMessage = !x.last
            push(out, x)
          case x => push(out, x)
        }
        override def onPull(): Unit = pull(in)
        setHandlers(in, out, this)
      }
  }

  /**
   * The layer that provides the high-level user facing API on top of frame handling.
   */
  private def messageAPI(
      serverSide: Boolean,
      shouldCompress: Option[Message => Boolean])
      : BidiFlow[FrameHandler.Output, Message, Message, FrameOutHandler.Input, NotUsed] = {
    val rendering = shouldCompress
      .map(MessageToFrameRenderer.create(serverSide, _))
      .getOrElse(MessageToFrameRenderer.create(serverSide))
      .named("ws-render-messages")
      .via(LiftRenderedCompletions)
    messageAPIWithRenderer(rendering, BypassRouter, LegacyBypassMerge)
  }

  private def messageAPIWithRenderer[T](
      rendering: Flow[T, FrameOutHandler.Input, NotUsed],
      bypassRouter: Graph[FanOutShape2[Output, BypassEvent, MessagePart], NotUsed],
      bypassMerge: BypassMerge)
      : BidiFlow[FrameHandler.Output, Message, T, FrameOutHandler.Input, NotUsed] = {
    /* Collects user-level API messages from MessageDataParts */
    val collectMessage: Flow[MessageDataPart, Message, NotUsed] =
      Flow[MessageDataPart]
        .prefixAndTail(1)
        .map {
          case (TextMessagePart(text, true) +: Nil, remaining) =>
            StreamUtils.cancelSource(remaining)(StreamUtils.OnlyRunInGraphInterpreterContext)
            TextMessage.Strict(text)
          case ((first @ TextMessagePart(_, false)) +: Nil, remaining) =>
            TextMessage(
              (Source.single(first) ++ remaining)
                .collect { case t: TextMessagePart if t.data.nonEmpty => t.data })
          case (BinaryMessagePart(data, true) +: Nil, remaining) =>
            StreamUtils.cancelSource(remaining)(StreamUtils.OnlyRunInGraphInterpreterContext)
            BinaryMessage.Strict(data)
          case ((first @ BinaryMessagePart(_, false)) +: Nil, remaining) =>
            BinaryMessage(
              (Source.single(first) ++ remaining)
                .collect { case b: BinaryMessagePart if b.data.nonEmpty => b.data })
        }

    def prepareMessages: Flow[MessagePart, Message, NotUsed] =
      Flow[MessagePart]
        .via(PrepareForUserHandler)
        .splitAfter(_.isMessageEnd)
        .collect {
          case m: MessageDataPart => m
        }
        .via(collectMessage)
        .concatSubstreams
        .named("ws-prepare-messages")

    BidiFlow.fromGraph(GraphDSL.create() { implicit b =>
      import GraphDSL.Implicits._

      val split = b.add(bypassRouter)
      val merge = b.add(bypassMerge)
      val messagePreparation = b.add(prepareMessages)
      val messageRendering = b.add(rendering)

      // user handler
      split.out1              ~> messagePreparation
      messageRendering.outlet ~> merge.in1

      // bypass
      split.out0 ~> merge.in0

      BidiShape(
        split.in,
        messagePreparation.out,
        messageRendering.in,
        merge.out)
    }.named("ws-message-api"))
  }

  private case object BypassRouter extends GraphStage[FanOutShape2[Output, BypassEvent, MessagePart]] {
    private val outputIn = Inlet[Output]("BypassRouter.outputIn")
    private val bypassOut = Outlet[BypassEvent]("BypassRouter.bypassOut")
    private val messageOut = Outlet[MessagePart]("BypassRouter.messageOut")

    override def initialAttributes = Attributes.name("BypassRouter")

    val shape = new FanOutShape2(outputIn, bypassOut, messageOut)

    def createLogic(effectiveAttributes: Attributes) = new GraphStageLogic(shape) with InHandler {

      override def onPush(): Unit = {
        grab(outputIn) match {
          case b: BypassEvent with MessagePart => emit(bypassOut, b, () => emitMessage(b))
          case b: BypassEvent                  => emit(bypassOut, b, pullIn)
          case m: MessagePart                  => emitMessage(m)
        }
      }

      // Drop messages after the user handler cancelled its input, but go on reading to handle control frames.
      private def emitMessage(part: MessagePart): Unit =
        if (isClosed(messageOut)) pullIn() else emit(messageOut, part, pullIn)

      val pullIn = () => if (!hasBeenPulled(outputIn)) tryPull(outputIn)

      setHandler(outputIn, this)

      setHandler(bypassOut, eagerTerminateOutput)
      setHandler(messageOut,
        new OutHandler {
          override def onPull(): Unit = ()
          // a part that waits for demand here is never going to be delivered
          override def onDownstreamFinish(cause: Throwable): Unit = pullIn()
        })

      override def preStart(): Unit = tryPull(outputIn)
    }
  }

  private object CommandBypassRouter extends GraphStage[FanOutShape2[Output, BypassEvent, MessagePart]] {
    private val in = Inlet[Output]("CommandBypassRouter.in")
    private val bypass = Outlet[BypassEvent]("CommandBypassRouter.bypass")
    private val messages = Outlet[MessagePart]("CommandBypassRouter.messages")

    override val shape = new FanOutShape2(in, bypass, messages)

    override def createLogic(attributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
      private var nextBypass: BypassEvent = null
      private var nextMessage: MessagePart = null
      private var upstreamFinished = false

      private def dispatch(): Unit = {
        if ((nextBypass ne null) && isAvailable(bypass)) {
          val event = nextBypass
          nextBypass = null
          push(bypass, event)
        }

        // Keep bypass delivery ahead of any matching app notification. If the app has canceled its
        // inbound stream during closing, discard app-only data and continue reading peer control frames.
        if ((nextBypass eq null) && (nextMessage ne null)) {
          if (isClosed(messages)) nextMessage = null
          else if (isAvailable(messages)) {
            val message = nextMessage
            nextMessage = null
            push(messages, message)
          }
        }

        if ((nextBypass eq null) && (nextMessage eq null)) {
          if (upstreamFinished) completeStage()
          else if (!hasBeenPulled(in) && !isAvailable(in)) tryPull(in)
        }
      }

      setHandler(in,
        new InHandler {
          override def onPush(): Unit = {
            grab(in) match {
              case event: BypassEvent with MessagePart =>
                nextBypass = event
                nextMessage = event
              case event: BypassEvent => nextBypass = event
              case part: MessagePart  => nextMessage = part
            }
            dispatch()
          }

          override def onUpstreamFinish(): Unit = {
            upstreamFinished = true
            dispatch()
          }
        })

      setHandler(bypass,
        new OutHandler {
          override def onPull(): Unit = dispatch()
        })

      setHandler(messages,
        new OutHandler {
          override def onPull(): Unit = dispatch()
          override def onDownstreamFinish(cause: Throwable): Unit = dispatch()
        })

      override def preStart(): Unit = tryPull(in)
    }
  }

  private val LegacyBypassMerge = new BypassMerge(cancelMessagesOnPeerClose = false)
  private val CommandBypassMerge = new BypassMerge(cancelMessagesOnPeerClose = true)

  private final class BypassMerge(cancelMessagesOnPeerClose: Boolean)
      extends GraphStage[FanInShape2[BypassEvent, AnyRef, AnyRef]] {
    private val bypassIn = Inlet[BypassEvent]("BypassMerge.bypassIn")
    private val messageIn = Inlet[AnyRef]("BypassMerge.messageIn")
    private val messageOut = Outlet[AnyRef]("BypassMerge.messageOut")

    override def initialAttributes = Attributes.name("BypassMerge")

    val shape = new FanInShape2(bypassIn, messageIn, messageOut)

    def createLogic(effectiveAttributes: Attributes) = new GraphStageLogic(shape) {

      class PassAlong[T <: AnyRef](from: Inlet[T]) extends InHandler with (() => Unit) {
        override def apply(): Unit = tryPull(from)
        override def onPush(): Unit = emit(messageOut, grab(from), this)
        override def onUpstreamFinish(): Unit =
          if (isClosed(bypassIn) && isClosed(messageIn)) completeStage()
      }
      if (cancelMessagesOnPeerClose) {
        var messageInCancelled = false
        setHandler(bypassIn,
          new PassAlong(bypassIn) {
            override def onPush(): Unit = {
              val event = grab(bypassIn)
              event match {
                case _: PeerClosed | _: ActivelyCloseWithCode if !messageInCancelled && !isClosed(messageIn) =>
                  // The session owns the closing handshake even if the application source remains open.
                  messageInCancelled = true
                  cancel(messageIn)
                  // Under CancellationStrategy.AfterDelay, cancel() installs EagerTerminateInput for the delay
                  // window. Ignore completion/failure on the abandoned application branch so a coupled handler
                  // cannot tear down bypassIn and FrameOutHandler before the peer closes TCP.
                  if (!isClosed(messageIn)) setHandler(messageIn, totallyIgnorantInput)
                case _ =>
              }
              emit(messageOut, event, this)
            }

            override def onUpstreamFinish(): Unit =
              // Delayed application cancellation does not deliver another upstream-finish event.
              if (messageInCancelled || isClosed(messageIn)) complete(messageOut)
              else super.onUpstreamFinish()
          })
        setHandler(messageIn,
          new PassAlong(messageIn) {
            override def apply(): Unit =
              if (!messageInCancelled) super.apply()
          })
      } else {
        setHandler(bypassIn, new PassAlong(bypassIn))
        setHandler(messageIn, new PassAlong(messageIn))
      }

      setHandler(messageOut, eagerTerminateOutput)

      override def preStart(): Unit = {
        pull(bypassIn)
        pull(messageIn)
      }
    }
  }

  private val LiftRenderedCompletions = new LiftCompletions[FrameStart]
  private val LiftCommandCompletions = new LiftCompletions[FrameOutHandler.Input]

  private final class LiftCompletions[T <: AnyRef] extends GraphStage[FlowShape[T, AnyRef]] {
    private val in = Inlet[T]("LiftCompletions.in")
    private val out = Outlet[AnyRef]("LiftCompletions.out")

    override def initialAttributes = Attributes.name("LiftCompletions")

    val shape = new FlowShape(in, out)

    def createLogic(effectiveAttributes: Attributes) = new GraphStageLogic(shape) with InHandler with OutHandler {
      override def onPull(): Unit = pull(in)
      override def onPush(): Unit = push(out, grab(in))
      override def onUpstreamFinish(): Unit = emit(out, UserHandlerCompleted, () => completeStage())
      override def onUpstreamFailure(ex: Throwable): Unit = emit(out, UserHandlerErredOut(ex), () => completeStage())

      setHandlers(in, out, this)
    }
  }

}
