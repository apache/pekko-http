/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2020-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.engine.http2.client

import java.util.concurrent.ThreadLocalRandom

import scala.concurrent.duration.{ Duration, DurationLong, FiniteDuration }
import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.util.{ Failure, Success }

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.http.impl.engine.http2.Http2Demux
import pekko.http.scaladsl.Http.OutgoingConnection
import pekko.http.scaladsl.model.{
  AttributeKey,
  EarlyHintsObserver,
  HttpRequest,
  HttpResponse,
  RequestResponseAssociation,
  StatusCodes
}
import pekko.http.scaladsl.settings.Http2ClientSettings
import pekko.stream.scaladsl.{ Flow, Keep, Source }
import pekko.stream.stage.TimerGraphStageLogic
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler, StageLogging }
import pekko.stream.{ Attributes, FlowShape, Inlet, Outlet, StreamTcpException, SubscriptionWithCancelException }
import pekko.util.PrettyDuration

/** INTERNAL API */
@InternalApi
private[http2] object PersistentConnection {

  private case class EmbargoEnded(connectsLeft: Option[Int], embargo: FiniteDuration)
  private case object MaxConnectionAgeReached

  /**
   * Wraps a connection flow with transparent reconnection support.
   *
   * Backpressure logic:
   *
   *  * when unconnected wait for pull on response side to pull request side
   *  * when first request comes in, establish connection and send initial request to connection
   *  * connection then drives backpressure logic, i.e.
   *    * it may pull regardless of outer demand
   *    * if it pulls and runs multiple requests concurrently, it must also buffer them internally
   *    * this stage will only ever buffer requests directly in the incoming request slot
   *    * outgoing responses are never buffer but we pull the connection only if there is outer demand
   *
   * Error reporting logic when connection breaks while requests are running:
   *  * generate error responses with 502 status code
   *  * custom attribute contains internal error information
   */
  def managedConnection(connectionFlow: Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]],
      settings: Http2ClientSettings): Flow[HttpRequest, HttpResponse, NotUsed] =
    Flow.fromGraph(new Stage(connectionFlow,
      settings.maxPersistentAttempts match {
        case 0 => None
        case n => Some(n)
      }, settings.baseConnectionBackoff, settings.maxConnectionBackoff,
      settings.persistentConnectionMaxAge, settings.persistentConnectionMaxAgeJitter))

  private class AssociationTag extends RequestResponseAssociation
  private final class EarlyHintsAssociationTag(private var observer: EarlyHintsObserver) extends AssociationTag {
    private var receivedEarlyHints = false

    def markReceived(expected: EarlyHintsObserver): Unit = synchronized {
      if (observer eq expected) receivedEarlyHints = true
    }

    def detach(expected: EarlyHintsObserver): Boolean = synchronized {
      if (observer eq expected) {
        observer = null
        true
      } else false
    }

    def takeIfReceived(): EarlyHintsObserver = synchronized {
      if (receivedEarlyHints) {
        val result = observer
        observer = null
        result
      } else null
    }
  }
  private val associationTagKey = AttributeKey[AssociationTag]("PersistentConnection.associationTagKey")

  private[http2] def hasManagedAssociation(attributes: Map[AttributeKey[?], ?]): Boolean =
    attributes.get(associationTagKey) match {
      case Some(_: AssociationTag) => true
      case _                       => false
    }

  // An actual 103 proves admission when the physical connection has not already claimed the observer.
  private[client] def markEarlyHintsReceived(attributes: Map[AttributeKey[?], ?], observer: EarlyHintsObserver): Unit =
    attributes.get(associationTagKey) match {
      case Some(tag: EarlyHintsAssociationTag) => tag.markReceived(observer)
      case _                                   =>
    }

  // Only the admitted stream's owner can take the observer. The existing managed result keeps its association.
  private[http2] def takeAdmittedEarlyHintsObserver(
      attributes: Map[AttributeKey[?], ?], observer: EarlyHintsObserver): Boolean =
    attributes.get(associationTagKey) match {
      case Some(tag: EarlyHintsAssociationTag) => tag.detach(observer)
      case Some(_: AssociationTag)             => false
      case _                                   => true // direct connection owns the request observer
    }

  private val errorResponse =
    HttpResponse(
      StatusCodes.BadGateway,
      entity = "The server closed the connection before delivering a response.")

  private class Stage(connectionFlow: Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]],
      maxAttempts: Option[Int], baseEmbargo: FiniteDuration, _maxBackoff: FiniteDuration,
      persistentConnectionMaxAge: Duration, persistentConnectionMaxAgeJitter: Double)
      extends GraphStage[FlowShape[HttpRequest, HttpResponse]] {
    val requestIn = Inlet[HttpRequest]("PersistentConnection.requestIn")
    val responseOut = Outlet[HttpResponse]("PersistentConnection.responseOut")
    val maxBaseEmbargo = _maxBackoff / 2 // because we'll add a random component of the same size to the base

    val shape: FlowShape[HttpRequest, HttpResponse] = FlowShape(requestIn, responseOut)
    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new TimerGraphStageLogic(shape) with StageLogging {
        private var currentConnection: Option[Connected] = None

        become(Unconnected)

        def become(state: State): Unit = setHandlers(requestIn, responseOut, state)

        trait State extends InHandler with OutHandler

        // A connection attempt, including one in backoff, can still have an unsent request in the inlet
        // after the source has completed. Keep the stage alive until that request is dispatched or failed.
        trait WaitingForConnection extends State {
          final override def onUpstreamFinish(): Unit =
            if (!isAvailable(requestIn)) completeStage()
        }

        object Unconnected extends WaitingForConnection {
          override def onPush(): Unit = connect(maxAttempts, Duration.Zero)
          override def onPull(): Unit =
            if (isAvailable(requestIn)) connect(maxAttempts, Duration.Zero)
            else if (isClosed(requestIn)) completeStage()
            else if (!hasBeenPulled(requestIn)) // requestIn might already have been pulled when we failed and went back to Unconnected
              pull(requestIn)
        }

        def connect(connectsLeft: Option[Int], lastEmbargo: FiniteDuration): Unit = {
          val requestOut = new SubSourceOutlet[HttpRequest]("PersistentConnection.requestOut")
          val responseIn = new SubSinkInlet[HttpResponse]("PersistentConnection.responseIn")
          val connection = Promise[OutgoingConnection]()

          become(new Connecting(connection.future, requestOut, responseIn, connectsLeft.map(_ - 1), lastEmbargo))

          connection.completeWith(Source.fromGraph(requestOut.source)
            .viaMat(connectionFlow)(Keep.right)
            .toMat(responseIn.sink)(Keep.left)
            .run()(subFusingMaterializer))
        }

        class Connecting(
            connected: Future[OutgoingConnection],
            requestOut: SubSourceOutlet[HttpRequest],
            responseIn: SubSinkInlet[HttpResponse],
            connectsLeft: Option[Int],
            lastEmbargo: FiniteDuration) extends WaitingForConnection {
          connected.onComplete {
            case Success(_) =>
              onConnected.invoke(())
            case Failure(cause) =>
              onFailed.invoke(cause)
          }(ExecutionContext.parasitic)

          var requestOutPulled = false
          requestOut.setHandler(new OutHandler {
            override def onPull(): Unit =
              requestOutPulled = true
            override def onDownstreamFinish(cause: Throwable): Unit = ()
          })
          responseIn.setHandler(new InHandler {
            override def onPush(): Unit = throw new IllegalStateException("no response push expected while connecting")
            override def onUpstreamFinish(): Unit = ()
            override def onUpstreamFailure(ex: Throwable): Unit = ()
          })

          override def onPush(): Unit = () // Pull might have happened before the connection failed. Element is kept in slot.

          override def onPull(): Unit = {
            if (!isAvailable(requestIn) && !isClosed(requestIn) && !hasBeenPulled(requestIn)) // requestIn might already have been pulled when we failed and went back to Unconnected
              pull(requestIn)
          }

          val onConnected = getAsyncCallback[Unit] { _ =>
            val newState = new Connected(requestOut, responseIn)
            currentConnection = Some(newState)
            become(newState)
            if (requestOutPulled) {
              if (isAvailable(requestIn)) newState.dispatchBufferedRequest()
              else if (!hasBeenPulled(requestIn)) pull(requestIn)
            }
          }
          val onFailed = getAsyncCallback[Throwable] { cause =>
            // If the materialized value is failed, then the stream should be broken by design.
            // Nevertheless also kick our ends of the stream.
            responseIn.cancel()
            requestOut.fail(new StreamTcpException("connection broken"))

            if (connectsLeft.contains(0)) {
              if (isAvailable(requestIn)) {
                // fail the triggering request before failing the stream
                val request = grab(requestIn)
                request.attribute(EarlyHintsObserver.attributeKey).foreach { candidate =>
                  val observer = EarlyHintsObserver.materializedObserverOrNull(candidate)
                  if (observer ne null) observer.complete()
                }
                val response = HttpResponse(
                  StatusCodes.ServiceUnavailable,
                  entity = s"Connection failed after $maxAttempts attempts")
                  .withAttributes(request.attributes - EarlyHintsObserver.attributeKey)
                emit(responseOut, response,
                  () => failStage(new RuntimeException(s"Connection failed after $maxAttempts attempts", cause)))
              } else {
                failStage(new RuntimeException(s"Connection failed after $maxAttempts attempts", cause))
              }
            } else {
              setHandler(requestIn, Unconnected)
              if (baseEmbargo == Duration.Zero) {
                if (log.isInfoEnabled)
                  log.info("Connection attempt failed: {}. Trying to connect again{}.", cause.getMessage,
                    connectsLeft.map(n => s" ($n attempts left)").getOrElse(""))
                connect(connectsLeft, Duration.Zero)
              } else {
                val embargo = lastEmbargo match {
                  case Duration.Zero => baseEmbargo
                  case otherValue    => (otherValue * 2).min(maxBaseEmbargo)
                }
                val minMillis = embargo.toMillis
                val maxMillis = minMillis * 2
                val backoff = ThreadLocalRandom.current().nextLong(minMillis, maxMillis).millis
                if (log.isInfoEnabled)
                  log.info("Connection attempt failed: {}. Trying to connect again after backoff {} {}.",
                    cause.getMessage, PrettyDuration.format(backoff),
                    connectsLeft.map(n => s" ($n attempts left)").getOrElse(""))
                scheduleOnce(EmbargoEnded(connectsLeft, embargo), backoff)
              }
            }
          }
        }

        override def onTimer(timerKey: Any): Unit = {
          timerKey match {
            case EmbargoEnded(connectsLeft, nextEmbargo) =>
              log.debug("Reconnecting after backoff")
              connect(connectsLeft, nextEmbargo)
            case MaxConnectionAgeReached =>
              currentConnection.foreach(_.retire())
          }
        }

        class Connected(
            requestOut: SubSourceOutlet[HttpRequest],
            responseIn: SubSinkInlet[HttpResponse]) extends State {
          private var ongoingRequests: Map[AssociationTag, Map[AttributeKey[?], RequestResponseAssociation]] = Map.empty
          private var hasEarlyHintsAssociations = false
          private var retiring = false
          private var disconnected = false

          persistentConnectionMaxAge match {
            case age: FiniteDuration =>
              // The age of each connection is jittered so that connections that were opened together are not
              // all retired at the same time, see `persistent-connection-max-age-jitter` in the configuration.
              val jitterFactor =
                1.0 + persistentConnectionMaxAgeJitter * (2 * ThreadLocalRandom.current().nextDouble() - 1)
              scheduleOnce(MaxConnectionAgeReached, (age.toMillis * jitterFactor).toLong.max(1L).millis)
            case _ => // no maximum connection age configured
          }

          responseIn.pull()

          requestOut.setHandler(new OutHandler {
            override def onPull(): Unit =
              if (isAvailable(requestIn)) dispatchBufferedRequest()
              else if (isClosed(requestIn)) requestOut.complete()
              else if (!hasBeenPulled(requestIn)) pull(requestIn)

            override def onDownstreamFinish(cause: Throwable): Unit =
              if (cause eq Http2Demux.IncomingReadComplete) {
                if (!disconnected) stopAcceptingRequests()
              } else onDisconnected()
          })
          responseIn.setHandler(new InHandler {
            override def onPush(): Unit = {
              val response = responseIn.grab()
              val tag = response.attribute(associationTagKey).get
              require(ongoingRequests.contains(tag))
              ongoingRequests -= tag
              push(responseOut, response.removeAttribute(associationTagKey))
            }

            override def onUpstreamFinish(): Unit = onDisconnected()
            override def onUpstreamFailure(ex: Throwable): Unit = onDisconnected() // FIXME: log error
          })
          def onDisconnected(): Unit = if (!disconnected) {
            disconnected = true
            cancelTimer(MaxConnectionAgeReached)
            currentConnection = None

            emitMultiple[HttpResponse](responseOut,
              ongoingRequests.values.map(errorResponse.withAttributes(_)).toVector,
              () => setHandler(responseOut, Unconnected))
            responseIn.cancel()
            requestOut.fail(new RuntimeException("connection broken"))

            if (isClosed(requestIn) && !isAvailable(requestIn)) {
              // user closed PersistentConnection before and there is no buffered request left to dispatch
              completeStage()
            } else {
              // become(Unconnected) doesn't work because of using emit
              // so we need to do it more carefully here
              setHandler(requestIn, Unconnected)
              if (isAvailable(responseOut)) {
                if (isAvailable(requestIn)) connect(maxAttempts, Duration.Zero)
                else if (!hasBeenPulled(requestIn)) pull(requestIn)
              }
            }
          }

          def retire(): Unit =
            if (!retiring) {
              retiring = true
              log.debug("Persistent HTTP/2 connection reached its configured maximum age, retiring it")
              stopAcceptingRequests()
              requestOut.complete()
            }

          def dispatchBufferedRequest(): Unit = {
            dispatchRequest(grab(requestIn))
            if (isClosed(requestIn)) requestOut.complete()
          }

          private def stopAcceptingRequests(): Unit = {
            cancelTimer(MaxConnectionAgeReached)
            setHandler(requestIn,
              new InHandler {
                override def onPush(): Unit = () // keep at most one next request in the inlet slot for reconnection
                override def onUpstreamFinish(): Unit = ()
                override def onUpstreamFailure(ex: Throwable): Unit = {
                  completeObserversWithReceivedEarlyHints()
                  responseIn.cancel()
                  failStage(ex)
                }
              })
          }

          private def dispatchRequest(req: HttpRequest): Unit = {
            val observer = req.attributes.get(EarlyHintsObserver.attributeKey) match {
              case Some(candidate) => EarlyHintsObserver.materializedObserverOrNull(candidate)
              case _               => null
            }
            val tag: AssociationTag =
              if (observer eq null) new AssociationTag
              else {
                hasEarlyHintsAssociations = true
                new EarlyHintsAssociationTag(observer)
              }
            // Some cross-compilation woes here:
            // Explicit type ascription is needed to make both 2.12 and 2.13 compile.
            ongoingRequests = ongoingRequests.updated(tag,
              req.attributes.collect({
                case (key, value: RequestResponseAssociation) if key != EarlyHintsObserver.attributeKey => key -> value
              }: PartialFunction[(AttributeKey[?], Any), (AttributeKey[?], RequestResponseAssociation)]))
            requestOut.push(req.addAttribute(associationTagKey, tag))
          }

          override def onPush(): Unit = dispatchRequest(grab(requestIn))
          override def onPull(): Unit = responseIn.pull()

          // onUpstreamFinish expects "reasonable behavior" from downstream stages, i.e. that
          // the downstream stage will eventually close all remaining inputs/outputs. Note
          // that the PersistentConnection is often used in combination with HTTP/2 connections
          // which to timeout if the stage completion stalls.
          override def onUpstreamFinish(): Unit = requestOut.complete()

          // Only this connection's still-owned requests with a parsed 103 are eligible.
          private def completeObserversWithReceivedEarlyHints(): Unit =
            if (!disconnected && hasEarlyHintsAssociations)
              ongoingRequests.keysIterator.foreach {
                case tag: EarlyHintsAssociationTag =>
                  val observer = tag.takeIfReceived()
                  if (observer ne null) observer.complete()
                case _ =>
              }

          override def onUpstreamFailure(ex: Throwable): Unit = {
            completeObserversWithReceivedEarlyHints()
            requestOut.fail(ex)
            responseIn.cancel()
            failStage(ex)
          }
          override def onDownstreamFinish(cause: Throwable): Unit = {
            if (cause eq SubscriptionWithCancelException.NoMoreElementsNeeded)
              completeObserversWithReceivedEarlyHints()
            requestOut.complete()
            responseIn.cancel()
            super.onDownstreamFinish(cause)
          }
        }
      }
  }
}
