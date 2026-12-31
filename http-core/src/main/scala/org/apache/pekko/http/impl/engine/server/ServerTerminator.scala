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
import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.Http.{ HttpConnectionTerminated, HttpServerTerminated, HttpTerminated }
import pekko.http.scaladsl.model.headers.Connection
import pekko.http.scaladsl.model.{ HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream._
import pekko.stream.scaladsl.BidiFlow
import pekko.stream.stage._
import pekko.util.{ ByteString, PrettyDuration }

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

/**
 * INTERNAL API
 *
 * The terminator fails the response side of the HTTP/1.1 stages with this when no other response will follow. The
 * controller then ends the connection when the responses that it got before were sent, at the latest at the deadline.
 * A completion does not tell the deadline, and a cancellation of the request side would be delayed at every stage, see
 * `pekko.http.server.stream-cancellation-delay`.
 */
@InternalApi
private[http] final class NoMoreResponses(val deadline: Deadline)
    extends RuntimeException("The server is terminating") with NoStackTrace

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
      // The connection itself lives on if a response has switched it to HTTP/2 or WebSocket: the value is the terminator
      // of the stages that take over, if any.
      val terminationOfStageDone = Promise[Option[Future[ServerTerminator]]]()

      // set once the response that switches the connection is sent, see `ProtocolSwitchResponseHeader.terminator`
      private var switchedTo: Option[Future[ServerTerminator]] = None

      /** Whether the response that switches the connection was sent, but the next stages have not taken over yet. */
      private def isSwitching: Boolean = switchedTo.exists(!_.isCompleted)

      private def switchOf(response: HttpResponse): Option[Future[ServerTerminator]] =
        if (response.status eq StatusCodes.SwitchingProtocols)
          response.header[ProtocolSwitchResponseHeader].flatMap(_.terminator)
        else None

      // the number of requests that were delivered to the user-handler, and to which no response was sent yet
      // if there are any when the termination timeout triggers, we will need to render a synthetic response to the client.
      var pendingUserHandlerResponses: Int = 0

      private var requestReceived: Boolean = false

      override def preStart(): Unit = {
        val terminateSignal = getAsyncCallback[FiniteDuration] { deadline =>
          log.debug("[terminator] Initializing termination of server, deadline: {}", PrettyDuration.format(deadline))
          installTerminationHandlers(deadline.fromNow)

          scheduleOnce(TerminationDeadlineTimerKey, deadline)
        }

        // this way we expose the termination signal invocation to the external world, in a type safe fashion
        triggerTermination.success { d =>
          val deadline = d.fromNow
          terminateSignal.invoke(d)
          // will be completed once termination has completed (in postStop)
          terminationOfStageDone.future.flatMap {
            case Some(nextTerminator) =>
              val connectionTerminated =
                nextTerminator.flatMap(_.terminate(deadline.timeLeft.max(Duration.Zero))(ExecutionContext.parasitic))(
                  ExecutionContext.parasitic)
              // the connection was closed before the switch if no other stages have taken over by now
              if (nextTerminator.isCompleted) connectionTerminated else Future.successful(HttpConnectionTerminated)
            case None => Future.successful(HttpConnectionTerminated)
          }(ExecutionContext.parasitic)
        }
      }

      setHandler(fromUser,
        new InHandler {
          override def onPush(): Unit = {
            val response = grab(fromUser)
            pendingUserHandlerResponses -= 1
            // Keep it if another response follows, to an HTTP/1.1 request that was sent together with the upgrade request.
            if (switchedTo.isEmpty) switchedTo = switchOf(response)
            push(toNet, response)
          }

          override def onUpstreamFinish(): Unit =
            // The client has closed its side. The network side cancels `toNet` when the last response is sent.
            if (isClosed(fromNet) && pendingUserHandlerResponses == 0) awaitConnectionEnd(() => completeStage())
            // don't finish the whole bidi stage, just propagate the completion:
            else complete(toNet)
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

            requestReceived = true
            pendingUserHandlerResponses += 1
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
       * Tells the next stages about the termination as soon as they are there. This stage can end considerably later,
       * if another HTTP/1.1 request followed the upgrade request.
       */
      private def terminateSwitched(deadline: Deadline): Unit =
        switchedTo.foreach(_.foreach(
          _.terminate(deadline.timeLeft.max(Duration.Zero))(ExecutionContext.parasitic))(ExecutionContext.parasitic))

      def installTerminationHandlers(deadline: Deadline): Unit = {
        terminateSwitched(deadline)

        // A switch under way ends this stage once the next stages have taken over.
        if (pendingUserHandlerResponses > 0 || isSwitching) installPendingResponseHandlers(deadline)
        else if (requestReceived) {
          // Only responses that were passed on before can be left to be sent. The controller closes an idle connection at once.
          awaitConnectionEnd(() => failStage(new ServerTerminationDeadlineReached))
          signalNoMoreResponses(deadline)
        } else
          // Nothing was sent yet. An orderly end could take long if the TLS handshake has not finished.
          failStage(new ServerTerminationDeadlineReached)
      }

      private def installPendingResponseHandlers(deadline: Deadline): Unit = {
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

              pendingUserHandlerResponses -= 1

              val switch = if (switchedTo.isEmpty) switchOf(response) else None
              if (switch.isDefined) {
                // It switches the connection to HTTP/2 or WebSocket, so it is not the last response. This stage ends when
                // the next stages have taken over, or at the deadline, as if the response had been sent before the
                // termination.
                switchedTo = switch
                terminateSwitched(deadline)
                emit(toNet, response)
              } else if (pendingUserHandlerResponses > 0 && !overdue) emit(toNet, response) // others follow
              else {
                // send response to pending in-flight request with Connection: close
                val lastResponse = response.withHeaders(
                  Connection("close") +: response.headers.filterNot(_.is(Connection.lowercaseName)))
                awaitConnectionEnd(() => completeStage())
                complete(toUser)
                emit(toNet, lastResponse, () => signalNoMoreResponses(deadline))
              }
            }

            override def onUpstreamFinish(): Unit =
              // The client has closed its side while the response that switches the connection waits behind an earlier
              // one. The deadline still applies to that one, and to the switch.
              if (isSwitching && pendingUserHandlerResponses == 0) awaitConnectionEnd(() => completeStage())
              else completeStage()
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
              // Responses are sent in the order of the requests, so a termination response would take the place of the reply
              // to an earlier request. The request is dropped instead, so that pending replies can still be sent until the
              // deadline. Once the response that switches the connection is sent, no other HTTP/1.1 response must follow
              // either. This stage then ends when the next stages take over, or at the deadline.
              log.warning("Terminating server ({}), dropping incoming [{} {}]",
                formatTimeLeft(deadline), request.method, request.uri.path)

              discardEntity(request)
            }

            // keep the response side open for the pending reply until the termination deadline
            override def onUpstreamFinish(): Unit = complete(toUser)
          })

        // we continue pulling from user, to make sure we'd get the "final user reply" that may be sent during termination
        setHandler(toNet,
          new OutHandler {
            override def onPull(): Unit = {
              if (pendingUserHandlerResponses > 0) {
                if (!hasBeenPulled(fromUser)) pull(fromUser)
              }
            }
          })
      }

      /**
       * Discards all incoming bytes of a request that is dropped, on purpose without a limit: to stop in the middle of the
       * entity would close the connection, while replies to earlier requests can still be pending.
       */
      private def discardEntity(request: HttpRequest): Unit =
        request.entity.withoutSizeLimit.discardBytes()(interpreter.subFusingMaterializer)

      /**
       * Tells the controller that no other response follows. If the request side is closed already, there is no idle
       * connection to be closed, and this stage takes care of the deadline itself, so `toNet` stays open to see its end.
       */
      private def signalNoMoreResponses(deadline: Deadline): Unit =
        if (!isClosed(fromNet)) fail(toNet, new NoMoreResponses(deadline))

      /**
       * Keeps this stage, and so its deadline timer, until the last response was sent or the connection is closed. The
       * controller closes the request side then if it got the signal above. Otherwise the network side cancels `toNet`.
       * If a response has switched the connection to another protocol, this stage ends once the next stages have taken over.
       */
      private def awaitConnectionEnd(onEnd: () => Unit): Unit = {
        setHandler(toNet,
          new OutHandler {
            override def onPull(): Unit = ()
            override def onDownstreamFinish(cause: Throwable): Unit = onEnd()
          })
        setHandler(fromNet,
          new InHandler {
            // no other response can follow, so drop a request that was requested before
            override def onPush(): Unit = discardEntity(grab(fromNet))
            override def onUpstreamFinish(): Unit = if (isClosed(toNet)) onEnd()
            override def onUpstreamFailure(ex: Throwable): Unit = if (isClosed(toNet)) onEnd()
          })
        setHandler(fromUser,
          new InHandler {
            override def onPush(): Unit = () // never pulled again
            override def onUpstreamFinish(): Unit = ()
            override def onUpstreamFailure(ex: Throwable): Unit = ()
          })
        setHandler(toUser,
          new OutHandler {
            override def onPull(): Unit = ()
            override def onDownstreamFinish(cause: Throwable): Unit = ()
          })
        if (isClosed(toNet)) onEnd()
        else {
          // The next stages have taken over the connection, or will do so. The cancellation of `toNet` can come much later than the switch, see `pekko.http.server.stream-cancellation-delay`.
          val onSwitched = getAsyncCallback[Unit](_ => completeStage())
          switchedTo.foreach(_.foreach(_ => onSwitched.invoke(()))(ExecutionContext.parasitic))
        }
      }

      override def postStop(): Unit = {
        terminationOfStageDone.success(switchedTo)
      }

      override protected def onTimer(timerKey: Any): Unit = timerKey match {
        case TerminationDeadlineTimerKey =>
          val ex = new ServerTerminationDeadlineReached
          // Without demand an earlier response is still waiting to be sent, or the response side is closed already.
          // Demand may never come then, for example behind an infinite response, so fail right away to keep the deadline.
          if (pendingUserHandlerResponses > 0 && isAvailable(toNet)) {
            // sending the reply here is a "nice to try", but the stage failure will likely overtake it and terminate the connection first
            emit(toNet, settings.terminationDeadlineExceededResponse, () => failStage(ex))
          } else failStage(ex)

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

/**
 * INTERNAL API
 *
 * Terminates a connection that was switched to WebSocket. The WebSocket stays open until it is closed or until the
 * deadline is reached, like a streamed response. The application can close it earlier when it sees that the server is
 * terminating.
 */
@InternalApi
private[http] object WebSocketTerminatorStage
    extends GraphStageWithMaterializedValue[BidiShape[ByteString, ByteString, ByteString, ByteString],
      ServerTerminator] {
  private case object DeadlineTimerKey

  private val fromNet = Inlet[ByteString]("WebSocketTerminatorStage.fromNet")
  private val toWebSocket = Outlet[ByteString]("WebSocketTerminatorStage.toWebSocket")
  private val fromWebSocket = Inlet[ByteString]("WebSocketTerminatorStage.fromWebSocket")
  private val toNet = Outlet[ByteString]("WebSocketTerminatorStage.toNet")

  override val shape = BidiShape(fromNet, toWebSocket, fromWebSocket, toNet)

  val flow: BidiFlow[ByteString, ByteString, ByteString, ByteString, ServerTerminator] = BidiFlow.fromGraph(this)

  override def createLogicAndMaterializedValue(inheritedAttributes: Attributes): (GraphStageLogic, ServerTerminator) = {
    object Logic extends TimerGraphStageLogic(shape) with ServerTerminator {
      private val terminated = Promise[HttpTerminated]()
      private val terminateCallback = getAsyncCallback[FiniteDuration](scheduleOnce(DeadlineTimerKey, _))

      override def terminate(deadline: FiniteDuration)(implicit ex: ExecutionContext): Future[HttpTerminated] = {
        terminateCallback.invoke(deadline)
        terminated.future
      }

      override protected def onTimer(timerKey: Any): Unit = failStage(new ServerTerminationDeadlineReached)
      override def postStop(): Unit = terminated.success(HttpConnectionTerminated)

      private def passThrough(in: Inlet[ByteString], out: Outlet[ByteString]): Unit =
        setHandlers(in, out,
          new InHandler with OutHandler {
            override def onPush(): Unit = push(out, grab(in))
            override def onPull(): Unit = pull(in)
            // the other direction can still be open
            override def onUpstreamFinish(): Unit = complete(out)
            override def onUpstreamFailure(ex: Throwable): Unit = fail(out, ex)
            override def onDownstreamFinish(cause: Throwable): Unit = cancel(in, cause)
          })
      passThrough(fromNet, toWebSocket)
      passThrough(fromWebSocket, toNet)
    }
    (Logic, Logic)
  }
}
