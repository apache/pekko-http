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

package org.apache.pekko.http.impl.engine.client

import scala.annotation.tailrec
import scala.collection.mutable.ListBuffer
import scala.concurrent.{ Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.impl.engine.parsing._
import pekko.http.impl.engine.rendering.{ HttpRequestRendererFactory, RequestEntityProgress, RequestRenderingContext }
import pekko.http.impl.util.LogByteStringTools._
import pekko.http.impl.util._
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.headers
import pekko.http.scaladsl.model.{ HttpEntity, HttpRequest, HttpResponse, IllegalResponseException, ResponseEntity }
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ParserSettings }
import pekko.stream.Attributes.CancellationStrategy
import pekko.stream.Attributes.CancellationStrategy.{ AfterDelay, PropagateFailure }
import pekko.stream.TLSProtocol._
import pekko.stream._
import pekko.stream.scaladsl._
import pekko.stream.stage.GraphStage
import pekko.stream.stage.GraphStageLogic
import pekko.stream.stage.{ InHandler, OutHandler, TimerGraphStageLogic }
import pekko.util.ByteString
import pekko.util.ConstantFun

/**
 * INTERNAL API
 */
@InternalApi
private[http] object OutgoingConnectionBlueprint {

  type BypassData = HttpResponseParser.ResponseContext

  /*
    Stream Setup
    ============

    requestIn                                            +----------+
    +-----------------------------------------------+--->|  Termi-  |   requestRendering
                                                    |    |  nation  +---------------------> |
                 +-------------------------------------->|  Merge   |                       |
                 | Termination Backchannel          |    +----------+                       |  TCP-
                 |                                  |                                       |  level
                 |                                  | BypassData                            |  client
                 |                +------------+    |                                       |  flow
    responseOut  |  responsePrep  |  Response  |<---+                                       |
    <------------+----------------|  Parsing   |                                            |
                                  |  Merge     |<------------------------------------------ V
                                  +------------+
   */
  def apply(
      hostHeader: headers.Host,
      settings: ClientConnectionSettings,
      log: LoggingAdapter): Http.ClientLayer = {
    import settings._

    val drainCancelledEntities =
      cancelledResponseEntityDrainTimeout > Duration.Zero && cancelledResponseEntityDrainMaxBytes > 0

    val core = BidiFlow.fromGraph(GraphDSL.create() { implicit b =>
      import GraphDSL.Implicits._

      val renderingContextCreation = b.add {
        Flow[HttpRequest].map { request =>
          val sendEntityTrigger =
            request.headers.collectFirst { case headers.Expect.`100-continue` => Promise[NotUsed]().future }
          val entityProgress =
            if (drainCancelledEntities) {
              val closesConnection = requestClosesConnection(request)
              if (closesConnection || !request.entity.isStrict) new RequestEntityProgress(closesConnection) else null
            } else null
          RequestRenderingContext(request, hostHeader, sendEntityTrigger, entityProgress)
        }
      }

      // When the peer closes a TLS connection, the request side is cancelled right away, but the end of a response may
      // still wait to be read. The cancellation is only passed on to the response side if it is caused by a failure.
      // Otherwise, `responseParsingMerge` is just told that there are no more requests, so that it finishes the response.
      val bypassFanout = b.add(Broadcast[RequestRenderingContext](2, eagerCancel = true)
        .addAttributes(Attributes(CancellationStrategy(streamCancellationDelay match {
          case Duration.Zero => PropagateFailure
          case delay         => AfterDelay(delay, PropagateFailure)
        }))))

      val terminationMerge = b.add(TerminationMerge)

      val requestRendering: Flow[RequestRenderingContext, ByteString, NotUsed] = {
        val requestRendererFactory = new HttpRequestRendererFactory(userAgentHeader, requestHeaderSizeHint, log)
        Flow[RequestRenderingContext].flatMapConcat(requestRendererFactory.renderToSource).named("renderer")
          // the request entity can contain other connections
          .addAttributes(ResponseEntityEnd.hidden)
      }

      val bypass = Flow[RequestRenderingContext].map { ctx =>
        HttpResponseParser.ResponseContext(ctx.request.method,
          ctx.sendEntityTrigger.map(_.asInstanceOf[Promise[Unit]]), ctx.entityProgress)
      }

      val responseParsingMerge = b.add {
        // the initial header parser we initially use for every connection,
        // will not be mutated, all "shared copy" parsers copy on first-write into the header cache
        val rootParser = new HttpResponseParser(parserSettings, HttpHeaderParser(parserSettings, log))
        new ResponseParsingMerge(rootParser)
      }

      val responsePrep = Flow[List[ParserOutput.ResponseOutput]]
        .mapConcat(ConstantFun.scalaIdentityFunction)
        .via(new PrepareResponse(parserSettings, cancelledResponseEntityDrainTimeout,
          cancelledResponseEntityDrainMaxBytes))

      val terminationFanout = b.add(Broadcast[HttpResponse](2))

      val logger =
        b.add(Flow[ByteString].mapError { case t => log.debug("Outgoing request stream error {}", t); t }.named(
          "errorLogger"))
      val wrapTls = b.add(Flow[ByteString].map(SendBytes(_)))

      val collectSessionBytes = b.add(Flow[SslTlsInbound].collect { case s: SessionBytes => s })

      renderingContextCreation.out ~> bypassFanout.in
      bypassFanout.out(0)          ~> terminationMerge.in0
      terminationMerge.out         ~> requestRendering ~> logger ~> wrapTls

      bypassFanout.out(1) ~> bypass ~> responseParsingMerge.in1
      collectSessionBytes ~> responseParsingMerge.in0

      responseParsingMerge.out ~> responsePrep ~> terminationFanout.in
      terminationFanout.out(0) ~> terminationMerge.in1

      BidiShape(
        renderingContextCreation.in,
        wrapTls.out,
        collectSessionBytes.in,
        terminationFanout.out(1))
    })

    One2OneBidiFlow[HttpRequest, HttpResponse](
      -1,
      outputTruncationException = new UnexpectedConnectionClosureException(_)).atop(
      core).atop(
      logTLSBidiBySetting("client-plain-text", settings.logUnencryptedNetworkBytes))
  }

  /**
   * Whether the request told the server that the connection is closed after the response. The client must not send
   * another request on the connection then, whatever the response says (RFC 9112, section 9.6).
   */
  private[client] def requestClosesConnection(request: HttpRequest): Boolean =
    request.headers.exists {
      case c: headers.Connection => c.hasClose
      case h                     => h.is("connection") && h.value.split(',').exists(_.trim.equalsIgnoreCase("close"))
    }

  // a simple merge stage that simply forwards its first input and ignores its second input
  // (the terminationBackchannelInput), but applies a special completion handling
  private object TerminationMerge
      extends GraphStage[FanInShape2[RequestRenderingContext, HttpResponse, RequestRenderingContext]] {
    private val requestIn = Inlet[RequestRenderingContext]("TerminationMerge.requestIn")
    private val responseOut = Inlet[HttpResponse]("TerminationMerge.responseOut")
    private val requestContextOut = Outlet[RequestRenderingContext]("TerminationMerge.requestContextOut")

    override def initialAttributes = Attributes.name("TerminationMerge")

    val shape = new FanInShape2(requestIn, responseOut, requestContextOut)

    override def createLogic(effectiveAttributes: Attributes) = new GraphStageLogic(shape) {
      // of the request that was passed on last
      private var entityProgress: RequestEntityProgress = null

      // The renderer only pulls again after it has rendered the previous request completely.
      private def previousRequestSent(): Unit =
        if (entityProgress ne null) {
          entityProgress.isSent = true
          entityProgress = null
        }

      setHandler(requestIn,
        new InHandler {
          override def onPush(): Unit = {
            val ctx = grab(requestIn)
            emit(requestContextOut, ctx,
              () => {
                previousRequestSent()
                entityProgress = ctx.entityProgress
                tryPull(requestIn)
              })
          }
          override def onUpstreamFinish(): Unit = () // wait for the last response
        })
      setHandler(requestContextOut,
        new OutHandler {
          override def onPull(): Unit = previousRequestSent()
        })

      setHandler(responseOut,
        new InHandler {
          override def onPush(): Unit = pull(responseOut)
        })

      override def preStart(): Unit = {
        pull(requestIn)
        pull(responseOut)
      }
    }
  }

  import ParserOutput._

  /**
   * This is essentially a three state state machine, it is either 'idle' - waiting for a response to come in
   * or has seen the start of a response and is waiting for either chunks followed by MessageEnd if chunked
   * or just MessageEnd in the case of a strict response.
   *
   * For chunked responses a new substream into the response entity is opened and data is streamed there instead
   * of downstream until end of chunks has been reached.
   *
   * When the substream is cancelled, the rest of the entity is read and discarded if it ends within the given limits,
   * so that the connection can be reused. Otherwise, the stage is cancelled, which closes the connection.
   */
  private[client] final class PrepareResponse(
      parserSettings: ParserSettings,
      drainTimeout: FiniteDuration = Duration.Zero,
      drainMaxBytes: Long = 0L)
      extends GraphStage[FlowShape[ResponseOutput, HttpResponse]] {
    import PrepareResponse._

    private val responseOutputIn = Inlet[ResponseOutput]("PrepareResponse.responseOutputIn")
    private val httpResponseOut = Outlet[HttpResponse]("PrepareResponse.httpResponseOut")

    val shape = new FlowShape(responseOutputIn, httpResponseOut)

    override def createLogic(effectiveAttributes: Attributes) =
      new TimerGraphStageLogic(shape) with InHandler with OutHandler {
        private val drainEnabled = drainTimeout > Duration.Zero && drainMaxBytes > 0
        private val entityEnd: ResponseEntityEnd =
          if (drainEnabled) effectiveAttributes.get[ResponseEntityEnd].orNull else null
        private var reachedEntityEnd: Promise[Boolean] = null // of the current response, for `entityEnd`

        private var entitySource: SubSourceOutlet[ResponseOutput] = null
        private def entitySubstreamStarted = entitySource ne null
        private def idle = this
        private var completionDeferred = false
        private var completeOnMessageEnd = false

        // about the current response, only maintained if draining is enabled
        private var requestEntityProgress: RequestEntityProgress = null
        private var isCloseDelimited = false
        private var unreadLength: Long = UnknownLength // the rest of Content-Length

        private var drain: Drain = null // while a cancelled entity is being drained

        def setIdleHandlers(): Unit =
          if (completeOnMessageEnd || completionDeferred) completeStage()
          else setHandlers(responseOutputIn, httpResponseOut, idle)

        def onPush(): Unit = grab(responseOutputIn) match {
          case start @ ResponseStart(statusCode, protocol, attributes, headers, entityCreator, closeRequested) =>
            requestEntityProgress = start.requestEntityProgress
            val entity = createEntity(entityCreator).withSizeLimit(parserSettings.maxContentLength)
            push(httpResponseOut, new HttpResponse(statusCode, headers, attributes, entity, protocol))
            completeOnMessageEnd = closeRequested

          case MessageStartError(_, info, _) =>
            throw IllegalResponseException(info)

          case other =>
            throw new IllegalStateException(s"ResponseStart expected but $other received.")
        }

        def onPull(): Unit = {
          if (!entitySubstreamStarted) pull(responseOutputIn)
        }

        override def onDownstreamFinish(cause: Throwable): Unit = {
          // if downstream cancels while streaming entity,
          // make sure we also cancel the entity source, but
          // after being done with streaming the entity
          if (entitySubstreamStarted) {
            completionDeferred = true
          } else {
            completeStage()
          }
        }

        setIdleHandlers()

        // with a strict message there still is a MessageEnd to wait for
        lazy val waitForMessageEnd = new InHandler with OutHandler {
          def onPush(): Unit = grab(responseOutputIn) match {
            case MessageEnd =>
              if (isAvailable(httpResponseOut)) pull(responseOutputIn)
              setIdleHandlers()
            case other => throw new IllegalStateException(s"MessageEnd expected but $other received.")
          }

          override def onPull(): Unit = {
            // ignore pull as we will anyways pull when we get MessageEnd
          }
        }

        // with a streamed entity we push the chunks into the substream
        // until we reach MessageEnd
        private lazy val substreamHandler = new InHandler with OutHandler {
          override def onPush(): Unit = grab(responseOutputIn) match {
            case MessageEnd =>
              // already completed after a last chunk, see below
              if (!entitySource.isClosed) entitySource.complete()
              onEntityEnd()

            case chunk: EntityChunk if chunk.chunk.isLastChunk =>
              // A consumer can stop at the last chunk, as the rendering of a relayed entity does. Complete the entity
              // together with that chunk, so that this does not count as a response entity that was not read to its
              // end. The parser always sends the `MessageEnd` right after the last chunk.
              entitySource.push(chunk)
              entitySource.complete()
              pull(responseOutputIn)

            case messagePart =>
              if (unreadLength > 0) unreadLength -= dataLength(messagePart)
              entitySource.push(messagePart)
          }

          override def onPull(): Unit = pull(responseOutputIn)

          override def onUpstreamFinish(): Unit = {
            entitySource.complete()
            completeStage()
          }

          override def onUpstreamFailure(reason: Throwable): Unit = {
            entitySource.fail(reason)
            failStage(reason)
          }

          override def onDownstreamFinish(cause: Throwable): Unit =
            if (canDrain) {
              drain = new Drain(cause)
              setHandler(responseOutputIn, drain)
              setHandler(httpResponseOut, drain)
              scheduleOnce(DrainTimerKey, drainTimeout)
              if (!hasBeenPulled(responseOutputIn)) pull(responseOutputIn)
            } else {
              completeEntityEnd(reachedEnd = false)
              cancelStage(cause)
            }
        }

        private def onEntityEnd(): Unit = {
          entitySource = null
          completeEntityEnd(reachedEnd = true)
          // there was a deferred pull from upstream
          // while we were streaming the entity
          if (isAvailable(httpResponseOut)) pull(responseOutputIn)
          setIdleHandlers()
        }

        private def completeEntityEnd(reachedEnd: Boolean): Unit =
          if (reachedEntityEnd ne null) {
            reachedEntityEnd.trySuccess(reachedEnd)
            reachedEntityEnd = null
          }

        private def dataLength(messagePart: ResponseOutput): Int = messagePart match {
          case EntityPart(data)   => data.length
          case EntityChunk(chunk) => chunk.data.length
          case _                  => 0
        }

        // whether the connection can be reused if the end of the entity is reached, and it may be reached within the limit
        private def canDrain: Boolean =
          drainEnabled && !completeOnMessageEnd && !completionDeferred && !isCloseDelimited &&
          unreadLength <= drainMaxBytes &&
          ((requestEntityProgress eq null) || (requestEntityProgress.isSent && !requestEntityProgress.closesConnection))

        // Discards the rest of an entity after the application has cancelled it. The application must not notice when
        // that fails, so whatever the reason is, the stage is cancelled with the cause that the application gave.
        private final class Drain(cause: Throwable) extends InHandler with OutHandler {
          private var drainedBytes = 0L

          override def onPush(): Unit = grab(responseOutputIn) match {
            case MessageEnd =>
              stop()
              onEntityEnd()
            case part @ (_: EntityPart | _: EntityChunk) =>
              drainedBytes += dataLength(part)
              if (drainedBytes <= drainMaxBytes) pull(responseOutputIn)
              else giveUp()
            case _ => giveUp()
          }
          override def onUpstreamFinish(): Unit = giveUp()
          override def onUpstreamFailure(ex: Throwable): Unit = giveUp()

          override def onPull(): Unit = () // will pull when we get MessageEnd
          override def onDownstreamFinish(cause: Throwable): Unit = giveUp()

          def giveUp(): Unit = {
            stop()
            completeEntityEnd(reachedEnd = false)
            cancelStage(cause)
          }
          private def stop(): Unit = {
            cancelTimer(DrainTimerKey)
            drain = null
          }
        }

        override protected def onTimer(timerKey: Any): Unit = if (drain ne null) drain.giveUp()

        override def postStop(): Unit = completeEntityEnd(reachedEnd = false)

        private def createEntity(creator: EntityCreator[ResponseOutput, ResponseEntity]): ResponseEntity = {
          creator match {
            case StrictEntityCreator(entity) =>
              // upstream demanded one element, which it just got
              // but we want MessageEnd as well
              pull(responseOutputIn)
              setHandler(responseOutputIn, waitForMessageEnd)
              setHandler(httpResponseOut, waitForMessageEnd)
              entity

            case StreamedEntityCreator(creator) =>
              entitySource = new SubSourceOutlet[ResponseOutput]("EntitySource")
              entitySource.setHandler(substreamHandler)
              setHandler(responseOutputIn, substreamHandler)
              val entity = creator(Source.fromGraph(entitySource.source))
              if (drainEnabled) {
                isCloseDelimited = entity.isInstanceOf[HttpEntity.CloseDelimited]
                unreadLength = entity match {
                  case HttpEntity.Default(_, contentLength, _) => contentLength
                  case _                                       => UnknownLength
                }
                if (entityEnd ne null) reachedEntityEnd = entityEnd.start()
              }
              entity
          }
        }
      }
  }
  private[client] object PrepareResponse {
    private final val UnknownLength = -1L
    private case object DrainTimerKey
  }

  /**
   * Tells a connection pool whether the connection has read the entity of a response to its end, which can happen after
   * the application has cancelled the entity. The pool passes an instance as an attribute of the connection flow.
   *
   * The connection must complete each response before it starts the next one, so there is no pipelining.
   */
  private[http] sealed class ResponseEntityEnd extends Attributes.Attribute {
    // written by the connection, and read by the pool after it has received the response
    @volatile private var current: Future[Boolean] = Future.successful(false)

    /** The connection completes the promise when it knows whether it has read the entity of this response to its end. */
    def start(): Promise[Boolean] = {
      val reachedEnd = Promise[Boolean]()
      current = reachedEnd.future
      reachedEnd
    }

    /** Is `false` if the connection does not keep reading cancelled entities. */
    def ofCurrentResponse: Future[Boolean] = current
  }
  private[http] object ResponseEntityEnd {

    /**
     * For the parts of a connection flow that run streams of the application, like the request entity and the transport.
     * Connections in these streams would inherit the attribute, and report the end of their entities to the wrong pool.
     */
    val hidden: Attributes = Attributes(new ResponseEntityEnd {
      override def start(): Promise[Boolean] = Promise()
    })
  }

  /**
   * A merge that follows this logic:
   * 1. Wait on the methodBypass for the method of the request corresponding to the next response to be received
   * 2. Read from the dataInput until exactly one response has been fully received
   * 3. Go back to 1.
   */
  private[client] final class ResponseParsingMerge(rootParser: HttpResponseParser)
      extends GraphStage[FanInShape2[SessionBytes, BypassData, List[ResponseOutput]]] {
    private val dataIn = Inlet[SessionBytes]("ResponseParsingMerge.dataIn")
    private val bypassIn = Inlet[BypassData]("ResponseParsingMerge.bypassIn")
    private val responseOut = Outlet[List[ResponseOutput]]("ResponseParsingMerge.responseOut")

    override def initialAttributes = Attributes.name("ResponseParsingMerge")

    val shape = new FanInShape2(dataIn, bypassIn, responseOut)

    override def createLogic(effectiveAttributes: Attributes) = new GraphStageLogic(shape) {
      // each connection uses a single (private) response parser instance for all its responses
      // which builds a cache of all header instances seen on that connection
      val parser = rootParser.createShallowCopy()
      var waitingForMethod = true
      var completeStagePending = false

      setHandler(bypassIn,
        new InHandler {
          override def onPush(): Unit = {
            val responseContext = grab(bypassIn)
            parser.setContextForNextResponse(responseContext)
            val output = parser.parseBytes(ByteString.empty)
            drainParser(output)
          }
          override def onUpstreamFinish(): Unit =
            if (waitingForMethod) completeStage()
        })

      setHandler(dataIn,
        new InHandler {
          override def onPush(): Unit = {
            val bytes = grab(dataIn)
            val output = parser.parseSessionBytes(bytes)
            drainParser(output)
          }
          override def onUpstreamFinish(): Unit =
            if (waitingForMethod) completeStage()
            else {
              if (parser.onUpstreamFinish()) {
                completeStage()
              } else {
                completeStagePending = true
                emit(responseOut, parser.onPull() :: Nil, () => completeStage())
              }
            }
        })

      setHandler(responseOut, eagerTerminateOutput)

      val getNextMethod = () => {
        waitingForMethod = true
        if (isClosed(bypassIn)) completeStage()
        else pull(bypassIn)
      }

      val getNextData = () => {
        waitingForMethod = false
        if (isClosed(dataIn)) {
          if (!completeStagePending)
            completeStage()
        } else pull(dataIn)
      }

      @tailrec def drainParser(current: ResponseOutput, b: ListBuffer[ResponseOutput] = ListBuffer.empty): Unit = {
        def e(output: List[ResponseOutput], andThen: () => Unit): Unit =
          if (output.nonEmpty) emit(responseOut, output, andThen)
          else andThen()
        current match {
          case NeedNextRequestMethod => e(b.result(), getNextMethod)
          case StreamEnd             => e(b.result(), () => completeStage())
          case NeedMoreData          => e(b.result(), getNextData)
          case x                     => drainParser(parser.onPull(), b += x)
        }
      }

      override def preStart(): Unit = getNextMethod()
    }
  }

  class UnexpectedConnectionClosureException(outstandingResponses: Int)
      extends RuntimeException(
        s"The http server closed the connection unexpectedly before delivering responses for $outstandingResponses outstanding requests")
}
