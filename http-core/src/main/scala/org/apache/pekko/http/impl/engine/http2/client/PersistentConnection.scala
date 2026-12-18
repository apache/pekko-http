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
import pekko.http.impl.engine.http2.Http2Blueprint.{ ClientFailure, ClientResult }
import pekko.http.impl.engine.http2.Http2Demux
import pekko.http.scaladsl.Http.OutgoingConnection
import pekko.http.scaladsl.model.{ AttributeKey, HttpRequest, HttpResponse, RequestResponseAssociation, StatusCodes }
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
   *  * preserve the caller's request-response association attributes
   */
  def managedConnection(connectionFlow: Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]],
      settings: Http2ClientSettings): Flow[HttpRequest, HttpResponse, NotUsed] =
    managed(connectionFlow, settings, ResponseOnly)

  private[http2] def managedConnectionWithResult(
      connectionFlow: Flow[HttpRequest, ClientResult, Future[OutgoingConnection]],
      settings: Http2ClientSettings): Flow[HttpRequest, ClientResult, NotUsed] =
    managed(connectionFlow, settings, CorrelatedResult)

  private def managed[Out](
      connectionFlow: Flow[HttpRequest, Out, Future[OutgoingConnection]],
      settings: Http2ClientSettings,
      output: Output[Out]): Flow[HttpRequest, Out, NotUsed] =
    Flow.fromGraph(new Stage(connectionFlow, output,
      settings.maxPersistentAttempts match {
        case 0 => None
        case n => Some(n)
      }, settings.baseConnectionBackoff, settings.maxConnectionBackoff,
      settings.persistentConnectionMaxAge, settings.persistentConnectionMaxAgeJitter))

  private class AssociationTag extends RequestResponseAssociation
  private val associationTagKey = AttributeKey[AssociationTag]("PersistentConnection.associationTagKey")
  private val errorResponse =
    HttpResponse(
      StatusCodes.BadGateway,
      entity = "The server closed the connection before delivering a response.")

  private trait Output[Out] {
    def isCorrelated: Boolean
    def tag(value: Out): AssociationTag
    def removeTag(value: Out): Out
    def lost(attributes: Map[AttributeKey[?], RequestResponseAssociation], failure: Option[Throwable]): Out
    def attemptsExhausted(request: HttpRequest, maxAttempts: Option[Int], cause: Throwable): Out
  }

  private object ResponseOnly extends Output[HttpResponse] {
    override val isCorrelated = false
    override def tag(value: HttpResponse): AssociationTag = value.attribute(associationTagKey).get
    override def removeTag(value: HttpResponse): HttpResponse = value.removeAttribute(associationTagKey)
    override def lost(attributes: Map[AttributeKey[?], RequestResponseAssociation], failure: Option[Throwable])
        : HttpResponse =
      errorResponse.withAttributes(attributes)
    override def attemptsExhausted(request: HttpRequest, maxAttempts: Option[Int], cause: Throwable): HttpResponse =
      HttpResponse(StatusCodes.ServiceUnavailable, entity = s"Connection failed after $maxAttempts attempts")
        .withAttributes(request.attributes)
  }

  private object CorrelatedResult extends Output[ClientResult] {
    override val isCorrelated = true
    override def tag(value: ClientResult): AssociationTag = value match {
      case Right(response) => ResponseOnly.tag(response)
      case Left(failure)   => failure.correlationAttributes(associationTagKey).asInstanceOf[AssociationTag]
    }
    override def removeTag(value: ClientResult): ClientResult = value match {
      case Right(response) => Right(ResponseOnly.removeTag(response))
      case Left(_)         => value
    }
    override def lost(attributes: Map[AttributeKey[?], RequestResponseAssociation], failure: Option[Throwable])
        : ClientResult =
      // Without a failure, either side can have ended the connection, for example the client at its maximum age.
      Left(ClientFailure(failure.getOrElse(
          new StreamTcpException("The HTTP/2 connection ended before a response was delivered.")), attributes))
    override def attemptsExhausted(request: HttpRequest, maxAttempts: Option[Int], cause: Throwable): ClientResult =
      Left(ClientFailure(cause, request.attributes))
  }

  private class Stage[Out](connectionFlow: Flow[HttpRequest, Out, Future[OutgoingConnection]], output: Output[Out],
      maxAttempts: Option[Int], baseEmbargo: FiniteDuration, _maxBackoff: FiniteDuration,
      persistentConnectionMaxAge: Duration, persistentConnectionMaxAgeJitter: Double)
      extends GraphStage[FlowShape[HttpRequest, Out]] {
    val requestIn = Inlet[HttpRequest]("PersistentConnection.requestIn")
    val responseOut = Outlet[Out]("PersistentConnection.responseOut")
    val maxBaseEmbargo = _maxBackoff / 2 // because we'll add a random component of the same size to the base

    val shape: FlowShape[HttpRequest, Out] = FlowShape(requestIn, responseOut)
    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new TimerGraphStageLogic(shape) with StageLogging {
        private var currentConnection: Option[Connected] = None
        private var retiredDuringSetup = false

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
          override def onPush(): Unit =
            // Connect only when downstream asks for the next result. The outlet can still be busy with the results
            // generated for a failed connection, and a pull sent before the previous connection closed may fill the
            // inlet slot after its last result consumed downstream demand. Such a request stays parked until onPull.
            if (isAvailable(responseOut)) connect(maxAttempts, Duration.Zero)

          override def onPull(): Unit =
            if (isAvailable(requestIn)) connect(maxAttempts, Duration.Zero)
            else if (isClosed(requestIn)) completeStage()
            else if (!hasBeenPulled(requestIn)) // requestIn might already have been pulled when we failed and went back to Unconnected
              pull(requestIn)
        }

        // The request stays in the inlet during the embargo. Only its retry timer starts another attempt.
        object AwaitingRetry extends WaitingForConnection {
          override def onPush(): Unit = ()
          override def onPull(): Unit = ()
        }

        def connect(connectsLeft: Option[Int], lastEmbargo: FiniteDuration): Unit = {
          val requestOut = new SubSourceOutlet[HttpRequest]("PersistentConnection.requestOut")
          val responseIn = new SubSinkInlet[Out]("PersistentConnection.responseIn")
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
            responseIn: SubSinkInlet[Out],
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
          private var failureBeforeDispatch = Option.empty[Throwable]

          def onAdmissionRetired(): Unit =
            if (!attemptFinished) attemptRetired()
            else connectedState.foreach(_.onAdmissionRetired())

          private def rememberFailureBeforeDispatch(cause: Throwable): Unit =
            if (failureBeforeDispatch.isEmpty &&
              !cause.isInstanceOf[SubscriptionWithCancelException.NonFailureCancellation] &&
              (cause ne Http2Demux.IncomingReadComplete))
              failureBeforeDispatch = Some(cause)

          requestOut.setHandler(new OutHandler {
            override def onPull(): Unit =
              requestOutPulled = true
            override def onDownstreamFinish(cause: Throwable): Unit = rememberFailureBeforeDispatch(cause)
          })
          responseIn.setHandler(new InHandler {
            override def onPush(): Unit = throw new IllegalStateException("no response push expected while connecting")
            override def onUpstreamFinish(): Unit = ()
            override def onUpstreamFailure(ex: Throwable): Unit = rememberFailureBeforeDispatch(ex)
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
              // The substream terminal and the connect future use independent callbacks. The request is
              // still in the original inlet slot here, so a terminal already observed is an unsuccessful attempt.
              else if (requestOut.isClosed || responseIn.isClosed)
                attemptFailed(failureBeforeDispatch.getOrElse(closedBeforeDispatch()))
              else {
                attemptFinished = true
                val newState = new Connected(requestOut, responseIn, retirementSignal, connectsLeft, lastEmbargo)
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

          private def attemptRetired(): Unit = if (!attemptFinished) {
            finishAttempt()
            reconnectAfterRetirement(connectsLeft, lastEmbargo)
          }

          private def attemptFailed(cause: Throwable): Unit = if (!attemptFinished) {
            finishAttempt()
            retryOrFailPendingRequest(connectsLeft, lastEmbargo, cause)
          }

          private def finishAttempt(): Unit = {
            // The stream can retire before its materialized connection completes. Ignore the later
            // connection callback so it cannot replace the new attempt or consume the buffered request.
            attemptFinished = true
            if (!responseIn.isClosed) responseIn.cancel()
            if (!requestOut.isClosed) {
              if (retirementSignal.isRetired) requestOut.complete()
              else requestOut.fail(new StreamTcpException("connection broken"))
            }
          }
        }

        private def closedBeforeDispatch(): StreamTcpException =
          new StreamTcpException("HTTP/2 connection closed before request dispatch")

        /**
         * The server sent a GOAWAY before a request was dispatched on the connection. One orderly
         * rolling-restart hop reconnects at once without burning an attempt or backing off; consecutive
         * setup retirements before any request is dispatched count as failed attempts with normal backoff.
         */
        private def reconnectAfterRetirement(connectsLeft: Option[Int], lastEmbargo: FiniteDuration): Unit =
          if (!retiredDuringSetup) {
            retiredDuringSetup = true
            log.debug("HTTP/2 connection was retired by the server before request dispatch, reconnecting")
            // `connect` takes one attempt off again
            connect(connectsLeft.map(_ + 1), lastEmbargo)
          } else
            retryOrFailPendingRequest(connectsLeft, lastEmbargo,
              new StreamTcpException("HTTP/2 server retired consecutive connections before request dispatch"))

        private def retryOrFailPendingRequest(
            connectsLeft: Option[Int], lastEmbargo: FiniteDuration, cause: Throwable): Unit = {
          if (connectsLeft.contains(0)) {
            if (isAvailable(requestIn)) {
              // fail the triggering request before failing the stream
              val request = grab(requestIn)
              val exhausted = new RuntimeException(s"Connection failed after $maxAttempts attempts", cause)
              emit(responseOut, output.attemptsExhausted(request, maxAttempts, exhausted), () => failStage(exhausted))
            } else {
              failStage(new RuntimeException(s"Connection failed after $maxAttempts attempts", cause))
            }
          } else {
            if (baseEmbargo == Duration.Zero) {
              if (log.isInfoEnabled)
                log.info("Connection attempt failed: {}. Trying to connect again{}.", cause.getMessage,
                  connectsLeft.map(n => s" ($n attempts left)").getOrElse(""))
              connect(connectsLeft, Duration.Zero)
            } else {
              become(AwaitingRetry)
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
            responseIn: SubSinkInlet[Out],
            retirementSignal: Http2Demux.RequestAdmissionRetirement,
            connectsLeft: Option[Int],
            lastEmbargo: FiniteDuration) extends State {
          private var initialRequestDispatched = false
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
              else if (!hasBeenPulled(requestIn)) pull(requestIn)

            override def onDownstreamFinish(cause: Throwable): Unit =
              if (output.isCorrelated || (cause eq Http2Demux.IncomingReadComplete)) {
                // A closed request lane is not an output terminal. Preserve responses already queued by
                // the physical flow until its response lane closes, without dispatching another request.
                // For response-only clients this is limited to `IncomingReadComplete`. The demux cancels with it on a
                // clean read EOF if the retirement signal did not reach it, for example through a nested
                // materialization that does not inherit attributes.
                if (!disconnected) stopAcceptingRequests()
              } else if (!retiring && !retirementSignal.isRetired) onDisconnected(None)
          })
          responseIn.setHandler(new InHandler {
            override def onPush(): Unit = {
              val value = responseIn.grab()
              val tag = output.tag(value)
              require(ongoingRequests.contains(tag))
              ongoingRequests -= tag
              push(responseOut, output.removeTag(value))
            }

            override def onUpstreamFinish(): Unit = onDisconnected(None)
            override def onUpstreamFailure(ex: Throwable): Unit = onDisconnected(Some(ex))
          })
          def onDisconnected(failure: Option[Throwable]): Unit = if (!disconnected) {
            disconnected = true
            cancelTimer(MaxConnectionAgeReached)
            currentConnection = None

            if (output.isCorrelated) disconnectWithResults(failure)
            else disconnectResponseOnly()
          }

          private def closeSubstreams(): Unit = {
            responseIn.cancel()
            if (!requestOut.isClosed) {
              if (retiring || retirementSignal.isRetired) requestOut.complete()
              else requestOut.fail(new RuntimeException("connection broken"))
            }
          }

          private def disconnectWithResults(failure: Option[Throwable]): Unit = {
            closeSubstreams()
            stopAcceptingRequests()
            if (!initialRequestDispatched && isAvailable(requestIn)) {
              // Connection establishment alone does not reset the waiting request's attempt budget.
              if (retirementSignal.isRetired) reconnectAfterRetirement(connectsLeft, lastEmbargo)
              else retryOrFailPendingRequest(connectsLeft, lastEmbargo, failure.getOrElse(closedBeforeDispatch()))
            } else {
              val pending = ongoingRequests
              ongoingRequests = Map.empty
              emitMultiple(responseOut, pending.valuesIterator.map(output.lost(_, failure)).toVector,
                () => {
                  if (isClosed(requestIn) && !isAvailable(requestIn)) completeStage()
                  else {
                    become(Unconnected)
                    if (isAvailable(responseOut)) Unconnected.onPull()
                  }
                })
            }
          }

          private def disconnectResponseOnly(): Unit = {
            emitMultiple(responseOut,
              ongoingRequests.valuesIterator.map(output.lost(_, None)).toVector,
              () => setHandler(responseOut, Unconnected))
            closeSubstreams()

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

          // Also applies to a connection that the server is already retiring. Completing the requests starts
          // `completion-timeout`, so that a response that never ends cannot hold back new requests forever.
          def retire(): Unit =
            if (!requestOut.isClosed) {
              log.debug("Persistent HTTP/2 connection reached its configured maximum age, retiring it")
              stopAcceptingRequests()
              requestOut.complete()
            }

          def dispatchBufferedRequest(): Unit = {
            dispatchRequest(grab(requestIn))
            if (isClosed(requestIn)) requestOut.complete()
          }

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

          private def dispatchRequest(req: HttpRequest): Unit = {
            retiredDuringSetup = false
            // An attempt starts with a request in the inlet; only its actual dispatch retires the attempt budget.
            initialRequestDispatched = true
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
          // A completed application inlet can still hold the first request for this attempt.
          override def onUpstreamFinish(): Unit =
            if (!output.isCorrelated || initialRequestDispatched || !isAvailable(requestIn)) requestOut.complete()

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
