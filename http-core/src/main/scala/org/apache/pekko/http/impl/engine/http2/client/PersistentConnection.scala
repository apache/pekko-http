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
      settings: Http2ClientSettings): Flow[HttpRequest, HttpResponse, NotUsed] =
    Flow.fromGraph(stage(connectionFlow, settings, onReady = None))

  /**
   * Spreads requests over a fixed number of managed connections. Each of them behaves like one created by
   * [[managedConnection]], except that the last connection to use up its attempts is the one that fails the flow.
   * See [[MultiConnectionStage]] for how requests are assigned.
   */
  def managedConnections(connections: Int, connectionFlow: Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]],
      settings: Http2ClientSettings): Flow[HttpRequest, HttpResponse, NotUsed] = {
    require(connections > 0, s"connections must be greater than 0, but was $connections")
    if (connections == 1) managedConnection(connectionFlow, settings)
    else Flow.fromGraph(new MultiConnectionStage(connections, connectionFlow, settings))
  }

  private def stage(connectionFlow: Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]],
      settings: Http2ClientSettings, onReady: Option[Connection => Unit]): Stage =
    new Stage(connectionFlow, maxAttempts(settings), settings.baseConnectionBackoff, settings.maxConnectionBackoff,
      settings.persistentConnectionMaxAge, settings.persistentConnectionMaxAgeJitter, onReady)

  private def maxAttempts(settings: Http2ClientSettings): Option[Int] =
    settings.maxPersistentAttempts match {
      case 0 => None
      case n => Some(n)
    }

  private class AssociationTag extends RequestResponseAssociation
  private val associationTagKey = AttributeKey[AssociationTag]("PersistentConnection.associationTagKey")
  private val errorResponse =
    HttpResponse(
      StatusCodes.BadGateway,
      entity = "The server closed the connection before delivering a response.")

  private def attemptsExhaustedResponse(request: HttpRequest, maxAttempts: Option[Int]): HttpResponse =
    HttpResponse(
      StatusCodes.ServiceUnavailable,
      entity = s"Connection failed after $maxAttempts attempts")
      .withAttributes(request.attributes)

  /** An established connection as seen by [[MultiConnectionStage]] */
  private trait Connection {

    /** Whether the connection is up, is not being retired and has demand for a request */
    def canDispatch: Boolean
    def dispatchRequest(request: HttpRequest): Unit
  }

  /**
   * @param onReady If defined, the stage does not take requests from its inlet but reports each time that its connection
   *                has demand, and requests are dispatched on the reported [[Connection]]. The inlet is then only pulled
   *                while there is no connection, and an element in it asks for one.
   */
  private class Stage(connectionFlow: Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]],
      maxAttempts: Option[Int], baseEmbargo: FiniteDuration, _maxBackoff: FiniteDuration,
      persistentConnectionMaxAge: Duration, persistentConnectionMaxAgeJitter: Double,
      onReady: Option[Connection => Unit])
      extends GraphStage[FlowShape[HttpRequest, HttpResponse]] {
    val requestIn = Inlet[HttpRequest]("PersistentConnection.requestIn")
    val responseOut = Outlet[HttpResponse]("PersistentConnection.responseOut")
    val maxBaseEmbargo = _maxBackoff / 2 // because we'll add a random component of the same size to the base

    val shape: FlowShape[HttpRequest, HttpResponse] = FlowShape(requestIn, responseOut)
    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new TimerGraphStageLogic(shape) with StageLogging {
        private var currentConnection: Option[Connected] = None
        private var retiredDuringSetup = false

        become(Unconnected)

        def become(state: State): Unit = setHandlers(requestIn, responseOut, state)

        trait State extends InHandler with OutHandler

        // With `onReady`, an element in the inlet only asks for a connection and must not keep the stage alive.
        def hasBufferedRequest: Boolean = onReady.isEmpty && isAvailable(requestIn)

        // A connection attempt, including one in backoff, can still have an unsent request in the inlet
        // after the source has completed. Keep the stage alive until that request is dispatched or failed.
        trait WaitingForConnection extends State {
          final override def onUpstreamFinish(): Unit =
            if (!hasBufferedRequest) completeStage()
        }

        object Unconnected extends WaitingForConnection {
          override def onPush(): Unit = if (isAvailable(responseOut)) connect(maxAttempts, Duration.Zero)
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
          var onRetiredAction: () => Unit = () => ()
          val admissionRetiredCallback = getAsyncCallback[Unit](_ => onRetiredAction())
          val retirementSignal = new Http2Demux.RequestAdmissionRetirement(() => admissionRetiredCallback.invoke(()))
          val connecting =
            new Connecting(connection.future, requestOut, responseIn, retirementSignal, connectsLeft.map(_ - 1),
              lastEmbargo)
          onRetiredAction = () => connecting.onAdmissionRetired()

          become(connecting)

          connection.completeWith(Source.fromGraph(requestOut.source)
            .viaMat(connectionFlow.addAttributes(Attributes(retirementSignal)))(Keep.right)
            .toMat(responseIn.sink)(Keep.left)
            .run()(subFusingMaterializer))
        }

        class Connecting(
            connected: Future[OutgoingConnection],
            requestOut: SubSourceOutlet[HttpRequest],
            responseIn: SubSinkInlet[HttpResponse],
            retirementSignal: Http2Demux.RequestAdmissionRetirement,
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
          private var connectedState: Option[Connected] = None

          def onAdmissionRetired(): Unit =
            if (!attemptFinished) attemptRetired()
            else connectedState.foreach(_.onAdmissionRetired())

          /**
           * The server sent a GOAWAY before the connection was ready for requests. One orderly
           * rolling-restart hop reconnects at once without burning an attempt or backing off; consecutive
           * setup retirements before any request is dispatched count as failed attempts with normal backoff.
           */
          private def attemptRetired(): Unit = if (!attemptFinished) {
            if (!retiredDuringSetup) {
              retiredDuringSetup = true
              attemptFinished = true
              log.debug("HTTP/2 connection was retired by the server before request dispatch, reconnecting")
              if (!responseIn.isClosed) responseIn.cancel()
              if (!requestOut.isClosed) requestOut.complete()
              setHandler(requestIn, Unconnected)
              // `connect` takes one attempt off again
              connect(connectsLeft.map(_ + 1), lastEmbargo)
            } else {
              attemptFailed(
                new StreamTcpException("HTTP/2 server retired consecutive connections before request dispatch"))
            }
          }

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
            if (!attemptFinished) {
              // the retirement callback may not have run yet
              if (retirementSignal.isRetired) attemptRetired()
              else if (requestOut.isClosed || responseIn.isClosed)
                attemptFailed(new StreamTcpException("HTTP/2 connection closed before request dispatch"))
              else {
                attemptFinished = true
                val newState = new Connected(requestOut, responseIn, retirementSignal)
                connectedState = Some(newState)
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
            if (!requestOut.isClosed) {
              if (retirementSignal.isRetired) requestOut.complete()
              else requestOut.fail(new StreamTcpException("connection broken"))
            }

            if (connectsLeft.contains(0)) {
              if (hasBufferedRequest) {
                // fail the triggering request before failing the stream
                emit(responseOut, attemptsExhaustedResponse(grab(requestIn), maxAttempts),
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
            responseIn: SubSinkInlet[HttpResponse],
            retirementSignal: Http2Demux.RequestAdmissionRetirement) extends State with Connection {
          private var ongoingRequests: Map[AssociationTag, Map[AttributeKey[?], RequestResponseAssociation]] = Map.empty
          private var retiring = false
          private var disconnected = false

          def onAdmissionRetired(): Unit =
            if (!disconnected) stopAcceptingRequests()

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
              if (retiring || retirementSignal.isRetired) {
                if (!disconnected) stopAcceptingRequests()
              } else if (isAvailable(requestIn)) dispatchBufferedRequest()
              else if (isClosed(requestIn)) requestOut.complete()
              else if (onReady.isDefined) onReady.get(Connected.this)
              else if (!hasBeenPulled(requestIn)) pull(requestIn)

            override def onDownstreamFinish(cause: Throwable): Unit =
              // The demux cancels with `IncomingReadComplete` on a clean read EOF if the retirement signal did not
              // reach it, for example through a nested materialization that does not inherit attributes.
              if (cause eq Http2Demux.IncomingReadComplete) { if (!disconnected) stopAcceptingRequests() }
              else if (!retiring && !retirementSignal.isRetired) onDisconnected()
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
            val wasRetiring = retiring || retirementSignal.isRetired
            disconnected = true
            cancelTimer(MaxConnectionAgeReached)
            currentConnection = None

            emitMultiple[HttpResponse](responseOut,
              ongoingRequests.values.map(errorResponse.withAttributes(_)).toVector,
              () => setHandler(responseOut, Unconnected))
            responseIn.cancel()
            if (!requestOut.isClosed) {
              if (wasRetiring) requestOut.complete()
              else requestOut.fail(new RuntimeException("connection broken"))
            }

            if (isClosed(requestIn) && !hasBufferedRequest) {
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

          // Also applies to a connection that the server is already retiring. Completing the requests starts
          // `completion-timeout`, so that a response that never ends cannot hold back new requests forever.
          def retire(): Unit =
            if (!requestOut.isClosed) {
              log.debug("Persistent HTTP/2 connection reached its configured maximum age, retiring it")
              stopAcceptingRequests()
              requestOut.complete()
            }

          def dispatchBufferedRequest(): Unit = {
            val request = grab(requestIn)
            onReady match {
              case Some(report) => report(this) // the element only asked for the connection
              case None         => dispatchRequest(request)
            }
            if (isClosed(requestIn)) requestOut.complete()
          }

          override def canDispatch: Boolean =
            !disconnected && !retiring && !retirementSignal.isRetired && requestOut.isAvailable

          private def stopAcceptingRequests(): Unit = if (!retiring) {
            retiring = true
            setHandler(requestIn,
              new InHandler {
                override def onPush(): Unit = () // keep at most one next request in the inlet slot for reconnection
                // Closing the client bounds the old connection by `completion-timeout`, as without a retirement.
                override def onUpstreamFinish(): Unit = if (!requestOut.isClosed) requestOut.complete()
                override def onUpstreamFailure(ex: Throwable): Unit = {
                  responseIn.cancel()
                  failStage(ex)
                }
              })
          }

          override def dispatchRequest(req: HttpRequest): Unit = {
            retiredDuringSetup = false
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
            if (retiring || retirementSignal.isRetired) stopAcceptingRequests()
            else dispatchRequest(grab(requestIn))
          override def onPull(): Unit = responseIn.pull()

          // onUpstreamFinish expects "reasonable behavior" from downstream stages, i.e. that
          // the downstream stage will eventually close all remaining inputs/outputs. Note
          // that the PersistentConnection is often used in combination with HTTP/2 connections
          // which to timeout if the stage completion stalls.
          override def onUpstreamFinish(): Unit = requestOut.complete()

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

  // Any element serves to ask a managed connection stage for its connection, it is never sent
  private val connectRequest = HttpRequest()

  /**
   * Spreads requests over several managed connections:
   *
   *  * A request goes to the established connection with the fewest requests that are waiting for a response. Between
   *    equally loaded ones, the connections take turns. A connection that is down, waiting to reconnect or being retired
   *    gets no requests.
   *  * As with a single managed connection, nothing is connected before there is a request. The first request opens all
   *    connections, so that the load is spread from the start, and any later request opens the ones that were lost.
   *  * While no connection is established, one request is held back until there is one.
   *  * A connection that has used up its attempts is given up. If it was the last one, the request that is held back and
   *    then the flow fail as they do for a single managed connection.
   *  * Responses are only pulled if there is outer demand. If several connections respond to the same demand, their
   *    responses are passed on in the order of their arrival.
   *
   * The connections are run by one [[Stage]] each. These are fused with this stage and therefore run in the same actor.
   * That is why this stage can look at the state of a connection and dispatch a request on it with plain method calls,
   * in one step. A request that was sent to the inlet of a `Stage` instead could find the connection lost on arrival,
   * and would then have to wait there for as long as reconnecting takes, even if other connections are available.
   */
  private class MultiConnectionStage(connections: Int,
      connectionFlow: Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]], settings: Http2ClientSettings)
      extends GraphStage[FlowShape[HttpRequest, HttpResponse]] {
    val requestIn = Inlet[HttpRequest]("MultiConnection.requestIn")
    val responseOut = Outlet[HttpResponse]("MultiConnection.responseOut")
    private val attempts = maxAttempts(settings)

    val shape: FlowShape[HttpRequest, HttpResponse] = FlowShape(requestIn, responseOut)
    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler with StageLogging {
        private val slots = Vector.fill(connections)(new Slot)
        private val slotsWithResponse = new java.util.ArrayDeque[Slot](connections)
        private var nextSlot = 0

        setHandlers(requestIn, responseOut, this)

        override def preStart(): Unit = slots.foreach(_.start())

        override def onPush(): Unit = dispatch()
        override def onUpstreamFinish(): Unit = if (!isAvailable(requestIn)) completeSlots()
        override def onUpstreamFailure(ex: Throwable): Unit = {
          slots.foreach(_.fail(ex))
          failStage(ex)
        }

        override def onPull(): Unit = slotsWithResponse.poll() match {
          case null => slots.foreach(_.pullResponse())
          case slot =>
            push(responseOut, slot.grabResponse())
            completeIfDone()
        }
        override def onDownstreamFinish(cause: Throwable): Unit = {
          slots.foreach(_.cancel())
          super.onDownstreamFinish(cause)
        }

        private def dispatch(): Unit = {
          if (isAvailable(requestIn)) {
            slots.foreach(_.connectIfNeeded())
            leastLoadedSlot().foreach { slot =>
              slot.dispatchRequest(grab(requestIn))
              if (isClosed(requestIn)) completeSlots()
            }
          }
          if (!isClosed(requestIn) && !isAvailable(requestIn) && !hasBeenPulled(requestIn) &&
            slots.exists(slot => slot.canDispatch || slot.canConnect)) pull(requestIn)
        }

        private def leastLoadedSlot(): Option[Slot] =
          Iterator.range(0, connections).map(n => (nextSlot + n) % connections)
            .filter(slots(_).canDispatch)
            .minByOption(slots(_).outstanding)
            .map { index =>
              nextSlot = (index + 1) % connections
              slots(index)
            }

        private def completeSlots(): Unit = slots.foreach(_.complete())

        private def completeIfDone(): Unit =
          if (slotsWithResponse.isEmpty && slots.forall(_.hasEnded)) completeStage()

        private final class Slot extends InHandler with OutHandler {
          private val requestOut = new SubSourceOutlet[HttpRequest]("MultiConnection.requestOut")
          private val responseIn = new SubSinkInlet[HttpResponse]("MultiConnection.responseIn")
          private var connection: Option[Connection] = None
          private val connectionReady = getAsyncCallback[Connection] { ready =>
            connection = Some(ready)
            dispatch()
          }

          /** Number of requests that are waiting for a response */
          var outstanding = 0

          def start(): Unit = {
            requestOut.setHandler(this)
            responseIn.setHandler(this)
            Source.fromGraph(requestOut.source)
              .via(stage(connectionFlow, settings, onReady = Some(connectionReady.invoke)))
              .runWith(responseIn.sink)(subFusingMaterializer)
          }

          def hasEnded: Boolean = responseIn.isClosed

          /** The connection is down, and nobody has asked for it to be established again */
          def canConnect: Boolean = requestOut.isAvailable
          def connectIfNeeded(): Unit = if (canConnect) requestOut.push(connectRequest)

          def canDispatch: Boolean = !hasEnded && connection.exists(_.canDispatch)
          def dispatchRequest(request: HttpRequest): Unit = {
            outstanding += 1
            connection.get.dispatchRequest(request)
          }

          def complete(): Unit = if (!requestOut.isClosed) requestOut.complete()
          def fail(cause: Throwable): Unit = if (!requestOut.isClosed) requestOut.fail(cause)
          def cancel(): Unit = {
            complete()
            responseIn.cancel()
          }

          def pullResponse(): Unit = if (!hasEnded && !responseIn.hasBeenPulled) responseIn.pull()
          def grabResponse(): HttpResponse = responseIn.grab()

          override def onPull(): Unit = {
            connection = None
            dispatch()
          }
          override def onDownstreamFinish(cause: Throwable): Unit = () // the response side tells how the slot ended

          override def onPush(): Unit = {
            outstanding -= 1
            if (isAvailable(responseOut)) push(responseOut, grabResponse())
            else slotsWithResponse.add(this)
          }
          override def onUpstreamFinish(): Unit = completeIfDone()
          override def onUpstreamFailure(cause: Throwable): Unit =
            // A slot that has used up its attempts has no outstanding requests. Any other failure is unexpected.
            if (attempts.isEmpty || outstanding > 0) failStage(cause)
            else if (!slots.forall(_.hasEnded))
              log.warning("Giving up one of {} HTTP/2 connections: {}", connections, cause.getMessage)
            else if (isAvailable(requestIn))
              emit(responseOut, attemptsExhaustedResponse(grab(requestIn), attempts), () => failStage(cause))
            else if (isClosed(requestIn)) completeIfDone()
            else failStage(cause)
        }
      }
  }
}
