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
import pekko.http.impl.engine.http2.{ ClientRetirement, ClientStreamIds, Http2Demux }
import pekko.http.scaladsl.Http.OutgoingConnection
import pekko.http.scaladsl.model.{ AttributeKey, HttpRequest, HttpResponse, RequestResponseAssociation, StatusCodes }
import pekko.http.scaladsl.settings.Http2ClientSettings
import pekko.stream.scaladsl.{ Flow, Keep, Source }
import pekko.stream.stage.TimerGraphStageLogic
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler, StageLogging }
import pekko.stream.{ Attributes, FlowShape, Inlet, Outlet, StreamTcpException }
import pekko.util.PrettyDuration

/** INTERNAL API */
@InternalApi
private[http2] object PersistentConnection {

  private case class EmbargoEnded(connectsLeft: Option[Int], embargo: FiniteDuration)
  private case class TelemetryDrainDeadline(retirement: ClientRetirement)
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
   *  * preserve the caller's request-response association attributes
   */
  def managedConnection(connectionFlow: Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]],
      settings: Http2ClientSettings, closeRequestLaneOnExhaustion: Boolean = false)
      : Flow[HttpRequest, HttpResponse, NotUsed] =
    Flow.fromGraph(new Stage(connectionFlow.addAttributes(Attributes(Http2Demux.ManagedRequestAdmission)),
      settings.maxPersistentAttempts match {
        case 0 => None
        case n => Some(n)
      }, settings.baseConnectionBackoff, settings.maxConnectionBackoff,
      settings.persistentConnectionMaxAge, settings.persistentConnectionMaxAgeJitter, closeRequestLaneOnExhaustion))

  private class AssociationTag extends RequestResponseAssociation
  private val associationTagKey = AttributeKey[AssociationTag]("PersistentConnection.associationTagKey")
  private val errorResponse =
    HttpResponse(
      StatusCodes.BadGateway,
      entity = "The server closed the connection before delivering a response.")

  private class Stage(connectionFlow: Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]],
      maxAttempts: Option[Int], baseEmbargo: FiniteDuration, _maxBackoff: FiniteDuration,
      persistentConnectionMaxAge: Duration, persistentConnectionMaxAgeJitter: Double,
      closeRequestLaneOnExhaustion: Boolean)
      extends GraphStage[FlowShape[HttpRequest, HttpResponse]] {
    val requestIn = Inlet[HttpRequest]("PersistentConnection.requestIn")
    val responseOut = Outlet[HttpResponse]("PersistentConnection.responseOut")
    val maxBaseEmbargo = _maxBackoff / 2 // because we'll add a random component of the same size to the base

    val shape: FlowShape[HttpRequest, HttpResponse] = FlowShape(requestIn, responseOut)
    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new TimerGraphStageLogic(shape) with StageLogging {
        private var currentConnection: Option[Connected] = None

        private val streamLimit = inheritedAttributes.get[ClientStreamIds.Limit]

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
          val retirement = new ClientRetirement
          val attrs = streamLimit.fold(Attributes(retirement))(limit => Attributes(retirement).and(Attributes(limit)))

          become(new Connecting(connection.future, requestOut, responseIn, retirement, connectsLeft.map(_ - 1),
            lastEmbargo))

          connection.completeWith(Source.fromGraph(requestOut.source)
            .viaMat(connectionFlow.addAttributes(attrs))(Keep.right)
            .toMat(responseIn.sink)(Keep.left)
            .run()(subFusingMaterializer))
        }

        class Connecting(
            connected: Future[OutgoingConnection],
            requestOut: SubSourceOutlet[HttpRequest],
            responseIn: SubSinkInlet[HttpResponse],
            retirement: ClientRetirement,
            connectsLeft: Option[Int],
            lastEmbargo: FiniteDuration) extends WaitingForConnection {
          connected.onComplete {
            case Success(_) =>
              onConnected.invoke(())
            case Failure(cause) =>
              onFailed.invoke(cause)
          }(ExecutionContext.parasitic)

          var requestOutPulled = false
          private var attemptFinished = false

          requestOut.setHandler(new OutHandler {
            override def onPull(): Unit =
              requestOutPulled = true
            override def onDownstreamFinish(cause: Throwable): Unit =
              if (cause eq Http2Demux.RequestAdmissionClosed)
                attemptFailed(new StreamTcpException("HTTP/2 connection retired before request dispatch"))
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
            if (!attemptFinished) {
              if (requestOut.isClosed || responseIn.isClosed)
                attemptFailed(new StreamTcpException("HTTP/2 connection closed before request dispatch"))
              else {
                attemptFinished = true
                val newState = new Connected(requestOut, responseIn, retirement)
                currentConnection = Some(newState)
                become(newState)
                if (requestOutPulled) {
                  if (isAvailable(requestIn)) newState.dispatchBufferedRequest()
                  else if (!hasBeenPulled(requestIn)) pull(requestIn)
                }
              }
            }
          }
          val onFailed = getAsyncCallback[Throwable](attemptFailed)

          private def attemptFailed(cause: Throwable): Unit = if (!attemptFinished) {
            // The stream can retire before its materialized connection completes. Ignore the later
            // connection callback so it cannot replace the new attempt or consume the buffered request.
            attemptFinished = true
            if (!responseIn.isClosed) responseIn.cancel()
            if (!requestOut.isClosed) requestOut.fail(new StreamTcpException("connection broken"))

            if (connectsLeft.contains(0)) {
              if (isAvailable(requestIn)) {
                // fail the triggering request before failing the stream
                val request = grab(requestIn)
                val response = HttpResponse(
                  StatusCodes.ServiceUnavailable,
                  entity = s"Connection failed after $maxAttempts attempts")
                  .withAttributes(request.attributes)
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
            case TelemetryDrainDeadline(retirement) =>
              currentConnection.foreach(_.onTelemetryDrainDeadline(retirement))
          }
        }

        class Connected(
            requestOut: SubSourceOutlet[HttpRequest],
            responseIn: SubSinkInlet[HttpResponse],
            retirement: ClientRetirement) extends State {
          private var ongoingRequests: Map[AssociationTag, Map[AttributeKey[?], RequestResponseAssociation]] = Map.empty
          private var retiring = false
          private var exhaustionObserved = false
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

          // Only this physical generation can stop its request lane.
          private val onExhaustion = getAsyncCallback[Unit](_ => retireForExhaustion())
          retirement.result.foreach {
            case ClientRetirement.StreamIdsExhausted => onExhaustion.invoke(())
            case ClientRetirement.NotRetired         =>
          }(ExecutionContext.parasitic)

          responseIn.pull()

          requestOut.setHandler(new OutHandler {
            override def onPull(): Unit =
              if (retirement.isExhausted) retireForExhaustion()
              else if (isAvailable(requestIn)) dispatchBufferedRequest()
              else if (isClosed(requestIn)) requestOut.complete()
              else if (!hasBeenPulled(requestIn)) pull(requestIn)

            override def onDownstreamFinish(cause: Throwable): Unit =
              if (retirement.isExhausted) retireForExhaustion()
              else if ((cause eq Http2Demux.RequestAdmissionClosed) || (cause eq Http2Demux.IncomingReadComplete)) {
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

            override def onUpstreamFinish(): Unit = onDisconnected(cleanResponseCompletion = true)
            override def onUpstreamFailure(ex: Throwable): Unit = onDisconnected() // FIXME: log error
          })
          def onDisconnected(
              cleanResponseCompletion: Boolean = false,
              retirementTimeout: Option[ClientRetirement.Timeout] = None): Unit = if (!disconnected) {
            disconnected = true
            cancelTimer(MaxConnectionAgeReached)
            if (!closeRequestLaneOnExhaustion && exhaustionObserved) cancelTimer(TelemetryDrainDeadline(retirement))
            currentConnection = None

            retirementTimeout.orElse(retirement.deadlineExpiryCause) match {
              case Some(cause) =>
                if (!responseIn.isClosed) responseIn.cancel(cause)
                if (!requestOut.isClosed) requestOut.fail(cause)
              case None =>
                responseIn.cancel()
                if (!requestOut.isClosed) {
                  // A response entity already delivered to the application may still be draining in the codec.
                  if (cleanResponseCompletion && !closeRequestLaneOnExhaustion && retirement.isExhausted)
                    requestOut.complete()
                  else requestOut.fail(new RuntimeException("connection broken"))
                }
            }

            val failures = ongoingRequests.valuesIterator.map(errorResponse.withAttributes(_)).toVector
            if (retirement.isExhausted) {
              // Anything handed to the connection flow is not safe to replay. Only the
              // inlet slot can still contain a request that belongs to the next connection.
              stopAcceptingRequests()
              emitMultiple[HttpResponse](responseOut, failures,
                () => {
                  become(Unconnected)
                  if (isClosed(requestIn) && !isAvailable(requestIn)) completeStage()
                  else if (isAvailable(responseOut)) Unconnected.onPull()
                })
            } else {
              emitMultiple[HttpResponse](responseOut, failures, () => setHandler(responseOut, Unconnected))
              if (isClosed(requestIn) && !isAvailable(requestIn)) completeStage()
              else {
                setHandler(requestIn, Unconnected)
                if (isAvailable(responseOut)) Unconnected.onPull()
              }
            }
            ongoingRequests = Map.empty
          }

          private def retireForExhaustion(): Unit =
            if (!disconnected && !exhaustionObserved) {
              exhaustionObserved = true
              if (!retiring) {
                retiring = true
                stopAcceptingRequests()
                if (closeRequestLaneOnExhaustion && !requestOut.isClosed) requestOut.complete()
              }
              if (!closeRequestLaneOnExhaustion) {
                // Do not complete a custom provider's request lane: it may couple the two directions.
                // Even if ageing already completed it, telemetry can still admit a buffered final request
                // and retain its response after the codec has shut down.
                checkTelemetryDrainDeadline()
              }
            }

          private def checkTelemetryDrainDeadline(): Unit =
            if (!disconnected)
              retirement.deadline.foreach { deadline =>
                val remaining = deadline.timeLeft
                if (remaining > Duration.Zero) scheduleOnce(TelemetryDrainDeadline(retirement), remaining)
                else {
                  // Set the cause before either telemetry lane can tear down the codec.
                  val cause = retirement.markDeadlineExpired()
                  onDisconnected(retirementTimeout = Some(cause))
                }
              }

          def onTelemetryDrainDeadline(connection: ClientRetirement): Unit =
            if (retirement eq connection) checkTelemetryDrainDeadline()

          def retire(): Unit =
            if (retirement.isExhausted) retireForExhaustion()
            else if (!retiring) {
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
                  responseIn.cancel()
                  failStage(ex)
                }
              })
          }

          private def dispatchRequest(req: HttpRequest): Unit = {
            val tag = new AssociationTag
            // Some cross-compilation woes here:
            // Explicit type ascription is needed to make both 2.12 and 2.13 compile.
            ongoingRequests = ongoingRequests.updated(tag,
              req.attributes.collect({
                case (key, value: RequestResponseAssociation) => key -> value
              }: PartialFunction[(AttributeKey[?], Any), (AttributeKey[?], RequestResponseAssociation)]))
            requestOut.push(req.addAttribute(associationTagKey, tag))
          }

          override def onPush(): Unit =
            if (retirement.isExhausted) retireForExhaustion()
            else if (requestOut.isAvailable) dispatchBufferedRequest()
          override def onPull(): Unit = responseIn.pull()

          // onUpstreamFinish expects "reasonable behavior" from downstream stages, i.e. that
          // the downstream stage will eventually close all remaining inputs/outputs. Note
          // that the PersistentConnection is often used in combination with HTTP/2 connections
          // which to timeout if the stage completion stalls.
          override def onUpstreamFinish(): Unit =
            if (retirement.isExhausted) retireForExhaustion()
            else if (!isAvailable(requestIn)) requestOut.complete()

          override def onUpstreamFailure(ex: Throwable): Unit = {
            requestOut.fail(ex)
            responseIn.cancel()
            failStage(ex)
          }
          override def onDownstreamFinish(cause: Throwable): Unit = {
            requestOut.complete()
            responseIn.cancel()
            super.onDownstreamFinish(cause)
          }
        }
      }
  }
}
