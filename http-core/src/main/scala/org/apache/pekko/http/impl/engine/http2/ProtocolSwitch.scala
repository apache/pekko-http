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

import javax.net.ssl.SSLException

import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.concurrent.duration.FiniteDuration

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.impl.engine.http2.Http2.HttpImplementation
import pekko.http.impl.engine.server.{ HttpAttributes, ServerTerminationDeadlineReached, ServerTerminator }
import pekko.http.scaladsl.Http.{ HttpConnectionTerminated, HttpTerminated }
import pekko.stream.ActorAttributes.Dispatcher
import pekko.stream.TLSProtocol.{ SessionBytes, SessionTruncated, SslTlsInbound, SslTlsOutbound }
import pekko.stream._
import pekko.stream.scaladsl.Flow
import pekko.stream.stage.{ GraphStageLogic, GraphStageWithMaterializedValue, InHandler, OutHandler }

/** INTERNAL API */
@InternalApi
private[http] object ProtocolSwitch {
  def apply(
      chosenProtocolAccessor: SessionBytes => String,
      http1Stack: HttpImplementation,
      http2Stack: HttpImplementation): Flow[SslTlsInbound, SslTlsOutbound, ServerTerminator] =
    Flow.fromGraph(
      new GraphStageWithMaterializedValue[FlowShape[SslTlsInbound, SslTlsOutbound], ServerTerminator] {

        // --- outer ports ---
        val netIn = Inlet[SslTlsInbound]("AlpnSwitch.netIn")
        val netOut = Outlet[SslTlsOutbound]("AlpnSwitch.netOut")
        // --- end of outer ports ---

        val shape: FlowShape[SslTlsInbound, SslTlsOutbound] =
          FlowShape(netIn, netOut)

        override def createLogicAndMaterializedValue(
            inheritedAttributes: Attributes): (GraphStageLogic, ServerTerminator) = {
          object Logic extends GraphStageLogic(shape) with ServerTerminator {
            // the terminator of the chosen server implementation, or `None` if the connection has ended before
            private val installedTerminator = Promise[Option[ServerTerminator]]()

            // Without any bytes from the client there is no server implementation yet that could be terminated.
            private val terminateCallback = getAsyncCallback[Unit] { _ =>
              if (!installedTerminator.isCompleted) failStage(new ServerTerminationDeadlineReached)
            }

            override def terminate(deadline: FiniteDuration)(implicit ex: ExecutionContext): Future[HttpTerminated] = {
              terminateCallback.invoke(())
              installedTerminator.future.flatMap {
                case Some(terminator) => terminator.terminate(deadline)
                case None             => Future.successful(HttpConnectionTerminated)
              }
            }

            override def postStop(): Unit = installedTerminator.trySuccess(None)

            // --- inner ports, bound to actual server in install call ---
            val serverDataIn = new SubSinkInlet[SslTlsOutbound]("ServerImpl.netIn")
            val serverDataOut = new SubSourceOutlet[SslTlsInbound]("ServerImpl.netOut")
            // --- end of inner ports ---

            override def preStart(): Unit = pull(netIn)

            setHandler(netIn,
              new InHandler {
                def onPush(): Unit =
                  grab(netIn) match {
                    case first: SessionBytes =>
                      val chosen = chosenProtocolAccessor(first)
                      chosen match {
                        case "h2" =>
                          install(http2Stack.addAttributes(HttpAttributes.tlsSessionInfo(first.session)), first)
                        case _ => install(http1Stack, first)
                      }
                    case SessionTruncated =>
                      failStage(new SSLException("TLS session was truncated (probably missing a close_notify packet)."))
                  }
              })

            setHandler(netOut, GraphStageLogic.EagerTerminateOutput)

            def install(serverImplementation: HttpImplementation, firstElement: SslTlsInbound): Unit = {
              val networkSide = Flow.fromSinkAndSource(serverDataIn.sink, serverDataOut.source)

              connect(netIn, serverDataOut, Some(firstElement))

              connect(serverDataIn, netOut)

              val attrs =
                Attributes(
                  // don't (re)set dispatcher attribute to avoid adding an explicit async boundary
                  // between low-level and high-level stages
                  inheritedAttributes.attributeList.filterNot(_.isInstanceOf[Dispatcher]))

              val serverTerminator =
                serverImplementation
                  .addAttributes(attrs) // propagate attributes to "real" server (such as HttpAttributes)
                  .join(networkSide)
                  .run()(interpreter.subFusingMaterializer)
              installedTerminator.success(Some(serverTerminator))
            }

            // helpers to connect inlets and outlets also binding completion signals of given ports
            //
            // The two directions of the connection complete independently of each other, as they do without this stage:
            // the server may still have to send a response when the client has finished sending, and what the server has
            // sent last may still be on its way when it is done. The stage stops when both directions are done.
            def connect[T](in: Inlet[T], out: SubSourceOutlet[T], initialElement: Option[T]): Unit = {
              def cancelReading(): Unit = {
                cancel(in)
                // While the cancellation is delayed, the end of the input must not stop the other direction.
                if (!isClosed(in)) setHandler(in, GraphStageLogic.IgnoreTerminateInput)
              }

              val propagatePull =
                new OutHandler {
                  override def onPull(): Unit = pull(in)

                  override def onDownstreamFinish(cause: Throwable): Unit = cancelReading()
                }
              var initialElementPending = false

              val firstHandler =
                initialElement match {
                  case Some(initial) if out.isAvailable =>
                    out.push(initial)
                    propagatePull
                  case Some(initial) =>
                    initialElementPending = true
                    new OutHandler {
                      override def onPull(): Unit = {
                        initialElementPending = false
                        out.push(initial)
                        if (isClosed(in)) out.complete()
                        else out.setHandler(propagatePull)
                      }

                      override def onDownstreamFinish(cause: Throwable): Unit = cancelReading()
                    }
                  case None => propagatePull
                }

              out.setHandler(firstHandler)
              setHandler(in,
                new InHandler {
                  override def onPush(): Unit = out.push(grab(in))

                  // otherwise completed after the initial element
                  override def onUpstreamFinish(): Unit = if (!initialElementPending) out.complete()

                  override def onUpstreamFailure(ex: Throwable): Unit = {
                    out.fail(ex)
                    super.onUpstreamFailure(ex)
                  }
                })

              if (out.isAvailable) pull(in) // to account for lost pulls during initialization
            }

            def connect[T](in: SubSinkInlet[T], out: Outlet[T]): Unit = {
              val handler = new InHandler {
                override def onPush(): Unit = push(out, in.grab())

                override def onUpstreamFinish(): Unit = complete(out)
              }

              val outHandler = new OutHandler {
                override def onPull(): Unit = in.pull()

                override def onDownstreamFinish(cause: Throwable): Unit = {
                  in.cancel(cause)
                  super.onDownstreamFinish(cause)
                }
              }
              in.setHandler(handler)
              setHandler(out, outHandler)

              if (isAvailable(out)) in.pull() // to account for lost pulls during initialization
            }
          }

          (Logic, Logic)
        }
      })

  def byPreface(http1Stack: HttpImplementation, http2Stack: HttpImplementation)
      : Flow[SslTlsInbound, SslTlsOutbound, ServerTerminator] = {
    def chooseProtocol(sessionBytes: SessionBytes): String =
      if (sessionBytes.bytes.startsWith(Http2Protocol.ClientConnectionPreface)) "h2" else "http/1.1"
    ProtocolSwitch(chooseProtocol, http1Stack, http2Stack)
  }
}
