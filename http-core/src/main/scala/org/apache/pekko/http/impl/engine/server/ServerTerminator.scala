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

package org.apache.pekko.http.impl.engine.server

import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec
import scala.concurrent.duration.{ Deadline, Duration, FiniteDuration }
import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.util.{ Failure, Success }

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.impl.util.StreamUtils
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.Http.{ HttpConnectionTerminated, HttpServerTerminated, HttpTerminated }
import pekko.http.scaladsl.model.headers.Connection
import pekko.http.scaladsl.model.{ HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream._
import pekko.stream.scaladsl.BidiFlow
import pekko.stream.stage._
import pekko.util.PrettyDuration

/**
 * INTERNAL API: Used to start the termination process of a Pekko HTTP server.
 */
// "Hasta la vista, baby."
@InternalApi
private[http] trait ServerTerminator {

  /**
   * Initiate the termination sequence of this server.
   */
  def terminate(deadline: FiniteDuration)(implicit ex: ExecutionContext): Future[HttpTerminated]

  /**
   * Completes when the stages of this terminator have started. If they never do, because the materialization of the
   * stream failed, then the result of `terminate` does not complete either.
   */
  def whenStarted: Future[Any] = Future.unit
}

/** INTERNAL API */
@InternalApi
private[http] object MasterServerTerminator {
  sealed trait State
  final case class AliveConnectionTerminators(ts: Set[ServerTerminator]) extends State
  final case class Terminating(deadline: Deadline) extends State
}

/** INTERNAL API: Collects signals from per-connection terminators and manages the termination process kickoff */
@InternalApi
private[http] final class MasterServerTerminator(log: LoggingAdapter) extends ServerTerminator {
  import MasterServerTerminator._

  // if we get a termination signal from the outer (user-land) it has to send this signal to all existing connection
  // terminators such that they can initiate the termination (draining, failing) of their respective connections.

  private val terminators =
    new AtomicReference[MasterServerTerminator.State](MasterServerTerminator.AliveConnectionTerminators(Set.empty))
  private val termination = Promise[HttpTerminated]()

  /**
   * Registers an per-connection terminator.
   * Once the master terminator gets the termination signal,
   * it will delegate the signal to all registered terminators (existing connections).
   *
   * @return true if registered successfully and not terminating, false if termination in-flight
   *         (and the terminators `terminate()` will be invoked in that case automatically)
   */
  @tailrec def registerConnection(terminator: ServerTerminator)(implicit ec: ExecutionContext): Boolean = {
    terminators.get() match {
      case v @ AliveConnectionTerminators(ts) =>
        terminators.compareAndSet(v, v.copy(ts = ts + terminator)) ||
        registerConnection(terminator) // retry

      case Terminating(deadline) =>
        terminator.terminate(deadline.timeLeft)(ec)
        false // termination is in progress already, we did not register but immediately issue termination
    }
  }

  /**
   * Removes a previously registered per-connection terminator.
   * Terminators must remove themselves like this once their respective connection is closed,
   * otherwise they would leak and remain in the set indefinitely.
   *
   * @return true if the terminator has been successfully removed.
   */
  @tailrec def removeConnection(terminator: ServerTerminator): Unit = {
    terminators.get() match {
      case v @ AliveConnectionTerminators(ts) =>
        if (!terminators.compareAndSet(v, v.copy(ts = ts - terminator)))
          removeConnection(terminator) // retry

      case _: Terminating =>
      // the `terminator` that we are being called with can only be one that already was registered,
      // due to the register call happening during materialization, and the remove call happening during
      // connection stream completion. Since we are in Terminating state, this means `terminate()` was called,
      // and all existing terminators were invoked to `terminate()`. So if this is an existing one, we must not call
      // terminate on it, as it would be the 2nd invocation.
    }
  }

  // If a connection attempts to register once termination has started, it will immediately be rejected (though
  // since termination also implies unbinding such new connections should not really happen).
  def terminate(timeout: FiniteDuration)(implicit ex: ExecutionContext): Future[HttpTerminated] = {
    terminators.get() match {
      case v @ AliveConnectionTerminators(emptyTs) if emptyTs.isEmpty =>
        if (terminators.compareAndSet(v, Terminating(timeout.fromNow))) {
          // no connections exist to be terminated, and if some arrive after us, they will see the Terminating and terminate
          termination.trySuccess(HttpServerTerminated)
          termination.future
        } else terminate(timeout)(ex) // retry

      case v @ AliveConnectionTerminators(ts) =>
        if (terminators.compareAndSet(v, Terminating(timeout.fromNow))) {
          // cause the termination for all connections
          val connectionsTerminated = Future.sequence(ts.map { t =>
            // termination in general always succeeds, but we make sure here in order
            // to not accidentally short-circuit terminating the other connection-terminators -- all must be terminated
            t.terminate(timeout).recover {
              case ex =>
                log.warning("Ignoring termination failure of {}, failure was: {}", t, ex.getMessage)
                HttpServerTerminated
            }
          })
          val serverTerminated = connectionsTerminated.map(_ => HttpServerTerminated)
          termination.completeWith(serverTerminated)
          termination.future
        } else terminate(timeout)(ex) // retry

      case Terminating(existingDeadline) =>
        log.warning(
          "Issued terminate({}) while termination is in progress already (with deadline: time left: {}",
          timeout, PrettyDuration.format(existingDeadline.timeLeft))
        termination.future
    }
  }
}

/**
 * INTERNAL API
 *
 * Used to fail when terminating connections forcefully at end of termination deadline.
 * Not intended to be recovered from or caught by user error handlers.
 */
@InternalApi
private[http] final class ServerTerminationDeadlineReached()
    extends RuntimeException(
      "Server termination deadline reached, shutting down all connections and terminating server...")

object GracefulTerminatorStage {
  def apply(system: ActorSystem, serverSettings: ServerSettings)
      : BidiFlow[HttpResponse, HttpResponse, HttpRequest, HttpRequest, ServerTerminator] = {
    val stage = new GracefulTerminatorStage(serverSettings)
    BidiFlow.fromGraph(stage)
  }
}

/**
 * INTERNAL API: See detailed docs termination process on [[org.apache.pekko.http.scaladsl.Http.ServerBinding]].
 *
 * Stage shape diagram:
 *
 * {{{
 *                      +---+
 * fromNet Request   -> | G | -> toUser Request
 *                      | T |
 * toNet   Response  <- | S | <- fromUser Response
 *                      +---+
 * }}}
 */
@InternalApi
private[http] final class GracefulTerminatorStage(settings: ServerSettings)
    extends GraphStageWithMaterializedValue[BidiShape[HttpResponse, HttpResponse, HttpRequest, HttpRequest],
      ServerTerminator] {

  val fromNet: Inlet[HttpRequest] = Inlet("netIn")
  val toUser: Outlet[HttpRequest] = Outlet("userOut")

  val fromUser: Inlet[HttpResponse] = Inlet("userIn")
  val toNet: Outlet[HttpResponse] = Outlet("netOut")
  override def shape = BidiShape(fromUser, toNet, fromNet, toUser)

  final val TerminationDeadlineTimerKey = "TerminationDeadlineTimerKey"

  final class ConnectionTerminator(
      triggerTermination: Promise[FiniteDuration => Future[HttpTerminated]]) extends ServerTerminator {
    override def terminate(deadline: FiniteDuration)(implicit ec: ExecutionContext): Future[HttpTerminated] = {
      triggerTermination.future.flatMap(callback => {
        callback(deadline)
      })
    }

    override def whenStarted: Future[Any] = triggerTermination.future
  }

  override def createLogicAndMaterializedValue(inheritedAttributes: Attributes): (GraphStageLogic, ServerTerminator) = {
    val triggerTermination = Promise[FiniteDuration => Future[HttpTerminated]]() // result here means termination of this connection has completed

    // responsible for terminating this connection
    val selfTerminator = new ConnectionTerminator(triggerTermination)

    val logic = new TimerGraphStageLogic(shape) with StageLogging {
      override protected def logSource: Class[?] = classOf[GracefulTerminatorStage]

      // this promise will be completed once this stage is done;
      // e.g. we replied with "go away" to pending requests, and no new ones were incoming etc
      // The connection itself lives on if a response has upgraded it to HTTP/2: the value is that upgrade, if any.
      val terminationOfStageDone = Promise[Option[Future[ServerTerminator]]]()

      // set once the response that upgrades the connection to HTTP/2 is sent, see `Http2UpgradeResponseHeader`
      private var http2Upgrade: Option[Future[ServerTerminator]] = None

      /** Whether the response that upgrades the connection was sent, but the HTTP/2 stages have not taken over yet. */
      private def isUpgrading: Boolean = http2Upgrade.exists(!_.isCompleted)

      private def upgradeOf(response: HttpResponse): Option[Future[ServerTerminator]] =
        if (response.status eq StatusCodes.SwitchingProtocols)
          response.header[Http2UpgradeResponseHeader].map(_.terminator)
        else None

      // error callback, in case an asynchronous operation needs to pipe back a failure back to this stage
      // this could happen during draining of incoming http requests during termination phase for example
      lazy val failureCallback: AsyncCallback[Throwable] = getAsyncCallback((ex: Throwable) => failStage(ex))

      // true, if a request was delivered to the user-handler, and no response was sent yet
      // in that case, if the termination timeout triggers, we will need to render a synthetic response to the client.
      var pendingUserHandlerResponse: Boolean = false

      // stops the entity of a streamed response that was sent during the termination
      var lastResponseKillSwitch: Option[KillSwitch] = None

      override def preStart(): Unit = {
        val terminateSignal = getAsyncCallback[FiniteDuration] { deadline =>
          log.debug("[terminator] Initializing termination of server, deadline: {}", PrettyDuration.format(deadline))
          installTerminationHandlers(deadline.fromNow)

          scheduleOnce(TerminationDeadlineTimerKey, deadline)
        }

        // force initialization of lazy val:
        val _ = failureCallback

        // this way we expose the termination signal invocation to the external world, in a type safe fashion
        triggerTermination.success { d =>
          val deadline = d.fromNow
          terminateSignal.invoke(d)
          // will be completed once termination has completed (in postStop)
          terminationOfStageDone.future.flatMap {
            case Some(upgrade) =>
              val http2Terminated =
                upgrade.flatMap(_.terminate(deadline.timeLeft.max(Duration.Zero))(ExecutionContext.parasitic))(
                  ExecutionContext.parasitic)
              // the connection was closed before the upgrade if there is no HTTP/2 stage by now
              if (upgrade.isCompleted) http2Terminated else Future.successful(HttpConnectionTerminated)
            case None => Future.successful(HttpConnectionTerminated)
          }(ExecutionContext.parasitic)
        }
      }

      setHandler(fromUser,
        new InHandler {
          override def onPush(): Unit = {
            val response = grab(fromUser)
            pendingUserHandlerResponse = false
            // Keep it if another response follows, to an HTTP/1.1 request that was sent together with the upgrade request.
            if (http2Upgrade.isEmpty) http2Upgrade = upgradeOf(response)
            push(toNet, response)
          }

          override def onUpstreamFinish(): Unit = {
            // don't finish the whole bidi stage, just propagate the completion:
            complete(toNet)
          }
        })
      setHandler(toUser,
        new OutHandler {
          override def onPull(): Unit = {
            pull(fromNet)
          }
        })
      setHandler(fromNet,
        new InHandler {
          override def onPush(): Unit = {
            val request = grab(fromNet)

            pendingUserHandlerResponse = true
            push(toUser, request)
          }

          override def onUpstreamFinish(): Unit = {
            // don't finish the whole bidi stage, just propagate the completion:
            complete(toUser)
          }
        })
      setHandler(toNet,
        new OutHandler {
          override def onPull(): Unit = {
            pull(fromUser)
          }
        })

      /**
       * Tells the HTTP/2 stages about the termination as soon as they are there. This stage can end considerably later,
       * if another HTTP/1.1 request followed the upgrade request.
       */
      private def terminateUpgraded(deadline: Deadline): Unit =
        http2Upgrade.foreach(_.foreach(
          _.terminate(deadline.timeLeft.max(Duration.Zero))(ExecutionContext.parasitic))(ExecutionContext.parasitic))

      def installTerminationHandlers(deadline: Deadline): Unit = {
        terminateUpgraded(deadline)

        // when no inflight requests, fail stage right away, could probably be a complete
        // when https://github.com/akka/akka-http/issues/3209 is fixed
        // An upgrade under way ends this stage once the HTTP/2 stages have taken over.
        if (!pendingUserHandlerResponse && !isUpgrading) failStage(new ServerTerminationDeadlineReached)

        setHandler(fromUser,
          new InHandler {
            override def onPush(): Unit = {
              val overdue = deadline.isOverdue()
              val response =
                if (overdue) {
                  log.warning("Terminating server ({}), discarding user reply since arrived after deadline expiration",
                    formatTimeLeft(deadline))
                  settings.terminationDeadlineExceededResponse
                } else grab(fromUser)

              pendingUserHandlerResponse = false

              val upgrade = if (http2Upgrade.isEmpty) upgradeOf(response) else None
              if (upgrade.isDefined) {
                // It upgrades the connection to HTTP/2, so it is not the last response. This stage ends when the HTTP/2
                // stages have taken over, or at the deadline, as if the response had been sent before the termination.
                http2Upgrade = upgrade
                terminateUpgraded(deadline)
                emit(toNet, response)
              } else {
                // send response to pending in-flight request with Connection: close
                val lastResponse = response.withHeaders(
                  Connection("close") +: response.headers.filterNot(_.is(Connection.lowercaseName)))
                if (lastResponse.entity.isStrict || lastResponse.entity.isKnownEmpty)
                  emit(toNet, lastResponse, () => completeStage())
                else emitLastStreamedResponse(lastResponse)
              }
            }
          })

        // once termination deadline hits, we stop pulling from network
        setHandler(toUser,
          new OutHandler {
            override def onPull(): Unit = {
              // if (deadline.hasTimeLeft()) // we pull always as we want to reply errors to everyone
              pull(fromNet)
            }
          })

        setHandler(fromNet,
          new InHandler {
            override def onPush(): Unit = {
              val request = grab(fromNet)
              // Without demand an earlier response is still waiting to be sent, so there is no room for a termination
              // response. The request is dropped then, so that the pending reply can still be sent until the deadline.
              // Once the response that upgrades the connection is sent, no other HTTP/1.1 response must follow either.
              // This stage then ends when the HTTP/2 stages take over, or at the deadline.
              val canReply = isAvailable(toNet) && http2Upgrade.isEmpty
              log.warning(
                if (canReply) "Terminating server ({}), attempting to send termination reply to incoming [{} {}]"
                else "Terminating server ({}), dropping incoming [{} {}]",
                formatTimeLeft(deadline), request.method, request.uri.path)

              // on purpose discard all incoming bytes for requests
              // could discard with the deadline.timeLeft completion timeout, but not necessarily needed
              request.entity.discardBytes()(interpreter.subFusingMaterializer).future.onComplete {
                case Success(_)  => // ignore
                case Failure(ex) =>
                  // we do want to cause this failure to fail the termination eagerly
                  failureCallback.invoke(ex)
              }(interpreter.materializer.executionContext)

              if (canReply) {
                // we can reply right away with a termination response since the user handler will never emit a response anymore
                push(toNet, settings.terminationDeadlineExceededResponse.withHeaders(Connection("close")))
                completeStage()
              }
            }

            // keep the response side open for the pending reply until the termination deadline
            override def onUpstreamFinish(): Unit = complete(toUser)
          })

        // we continue pulling from user, to make sure we'd get the "final user reply" that may be sent during termination
        setHandler(toNet,
          new OutHandler {
            override def onPull(): Unit = {
              if (pendingUserHandlerResponse) {
                if (!hasBeenPulled(fromUser)) pull(fromUser)
              }
            }
          })
      }

      // Keeps the deadline timer active until the entity of the response has ended. The ports do not tell: the network
      // side can cancel `toNet` while it is still sending the entity.
      def emitLastStreamedResponse(response: HttpResponse): Unit = {
        val (entity, control) =
          StreamUtils.transformEntityStream(response.entity, StreamUtils.CaptureMaterializationAndTerminationOp)
        lastResponseKillSwitch = control.killSwitch
        val entityEnded = getAsyncCallback[Unit](_ => completeStage())
        control.whenTerminated.onComplete(_ => entityEnded.invoke(()))(ExecutionContext.parasitic)

        setKeepGoing(true)
        setHandler(toNet,
          new OutHandler {
            override def onPull(): Unit = ()
            override def onDownstreamFinish(cause: Throwable): Unit =
              // An entity that was not started by now was most likely dropped, so do not wait for its end.
              if (!control.whenMaterialized.isCompleted) completeStage()
          })
        setHandler(fromNet,
          new InHandler {
            // no other response can follow, so drop a request that was requested before
            override def onPush(): Unit = grab(fromNet).entity.discardBytes()(interpreter.subFusingMaterializer)
            override def onUpstreamFinish(): Unit = ()
            override def onUpstreamFailure(ex: Throwable): Unit = ()
          })
        setHandler(fromUser,
          new InHandler {
            override def onPush(): Unit = () // never pulled again
            override def onUpstreamFinish(): Unit = ()
            override def onUpstreamFailure(ex: Throwable): Unit = ()
          })
        emit(toNet, response.mapEntity(_ => entity))
        complete(toUser)
      }

      override def postStop(): Unit = {
        terminationOfStageDone.success(http2Upgrade)
      }

      override protected def onTimer(timerKey: Any): Unit = timerKey match {
        case TerminationDeadlineTimerKey =>
          val ex = new ServerTerminationDeadlineReached
          // Without demand an earlier response is still waiting to be sent, or the response side is closed already.
          // Demand may never come then, for example behind an infinite response, so fail right away to keep the deadline.
          if (pendingUserHandlerResponse && isAvailable(toNet)) {
            // sending the reply here is a "nice to try", but the stage failure will likely overtake it and terminate the connection first
            emit(toNet, settings.terminationDeadlineExceededResponse, () => failStage(ex))
          } else {
            // the failure does not reach the response if the network side has cancelled `toNet` already
            val networkSideCancelled = isClosed(toNet)
            failStage(ex)
            if (networkSideCancelled) lastResponseKillSwitch.foreach(_.abort(ex))
          }

        case unexpected =>
          // should not happen
          throw new IllegalArgumentException(s"Unexpected timer key [$unexpected] in ${getClass.getName}!")
      }

      def formatTimeLeft(d: Deadline): String = {
        val left = d.timeLeft
        if (left.toMillis < 0) "deadline exceeded"
        else PrettyDuration.format(left) + " remaining"
      }
    }

    logic -> selfTerminator
  }
}
