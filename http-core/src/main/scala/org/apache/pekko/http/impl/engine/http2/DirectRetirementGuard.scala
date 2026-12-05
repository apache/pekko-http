/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.http.impl.engine.http2

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.Duration

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.http.scaladsl.Http2ClientConnection
import pekko.http.scaladsl.model.{ AttributeKey, HttpRequest, HttpResponse }
import pekko.stream.scaladsl.{ BidiFlow, GraphDSL }
import pekko.stream.stage.{
  GraphStageLogic,
  GraphStageWithMaterializedValue,
  InHandler,
  OutHandler,
  TimerGraphStageLogic
}
import pekko.stream.{ Attributes, BidiShape, Inlet, Outlet }

/** Bounds the response lane of an observed direct connection with custom telemetry. */
@InternalApi
private[http2] object DirectRetirementGuard {
  type Bind = ClientRetirement => Unit

  // A provider can reorder responses or make attribute-preserving copies. It must not drop the receipt
  // from a response it forwards. Neither caller association keys nor entities are used for accounting.
  private final class Receipt(val owner: AnyRef) {
    var delivered = false
  }
  private val receiptKey = AttributeKey[Receipt]("pekko.http.internal.http2.direct-retirement-receipt")
  private case object Cutoff

  def wrap(telemetry: BidiFlow[HttpRequest, HttpRequest, HttpResponse, HttpResponse, NotUsed])
      : BidiFlow[HttpRequest, HttpRequest, HttpResponse, HttpResponse, Bind] =
    BidiFlow.fromGraph(GraphDSL.createGraph(new ResponseGuard) { implicit builder => guard =>
      import GraphDSL.Implicits._

      val provider = builder.add(telemetry)
      guard.out1    ~> provider.in2
      provider.out2 ~> guard.in2
      BidiShape(provider.in1, provider.out1, guard.in1, guard.out2)
    })

  private final class ResponseGuard
      extends GraphStageWithMaterializedValue[BidiShape[HttpResponse, HttpResponse, HttpResponse, HttpResponse], Bind] {
    private val preIn = Inlet[HttpResponse]("DirectRetirementGuard.preIn")
    private val preOut = Outlet[HttpResponse]("DirectRetirementGuard.preOut")
    private val postIn = Inlet[HttpResponse]("DirectRetirementGuard.postIn")
    private val postOut = Outlet[HttpResponse]("DirectRetirementGuard.postOut")
    override val shape = BidiShape(preIn, preOut, postIn, postOut)

    override def createLogicAndMaterializedValue(attributes: Attributes): (GraphStageLogic, Bind) = {
      final class Logic extends TimerGraphStageLogic(shape) {
        private val owner = new Object
        private var retirement: ClientRetirement = null
        private var undelivered = 0
        private var orderedFailure: Throwable = null

        private val onRetirement = getAsyncCallback[Unit](_ => checkCutoff())

        val bind = getAsyncCallback[ClientRetirement] { control =>
          retirement = control
          control.result.foreach {
            case Http2ClientConnection.StreamIdsExhausted => onRetirement.invoke(())
            case Http2ClientConnection.NotRetired         =>
          }(ExecutionContext.parasitic)
          if (isAvailable(preOut)) tryPull(preIn)
          if (isAvailable(postOut)) tryPull(postIn)
        }

        private def deadlineReached: Boolean =
          retirement.deadline.exists(_.timeLeft <= Duration.Zero)

        private def expire(): Unit = {
          val timeout = retirement.markDeadlineExpired()
          // The selected application error belongs to the response lane; the codec and its bodies
          // must still see the retirement timeout when the absolute drain deadline expires.
          retirement.prefinalResponseFailure.foreach(cause => fail(postOut, cause))
          failStage(timeout)
        }

        private def checkCutoff(): Unit =
          if (!isClosed(postOut))
            retirement.deadline.foreach { deadline =>
              val remaining = deadline.timeLeft
              if (remaining > Duration.Zero) {
                if (!isTimerActive(Cutoff)) scheduleOnce(Cutoff, remaining)
              } else if (undelivered != 0 || retirement.prefinalResponseFailure.isDefined) expire()
            }

        override protected def onTimer(timerKey: Any): Unit =
          if (timerKey == Cutoff) checkCutoff()

        setHandler(preIn,
          new InHandler {
            override def onPush(): Unit = {
              val response = grab(preIn)
              // A final response can arrive before the timer callback, but after the absolute cutoff.
              if (isClosed(postOut)) push(preOut, response)
              else if (deadlineReached) expire()
              else {
                undelivered += 1
                push(preOut, response.addAttribute(receiptKey, new Receipt(owner)))
              }
            }
            override def onUpstreamFinish(): Unit = complete(preOut)
            override def onUpstreamFailure(ex: Throwable): Unit =
              if (!isClosed(postOut) && (retirement ne null) && retirement.prefinalResponseFailure.exists(_ eq ex)) {
                // A failure sent through e.g. mapAsync would drop successful responses still held there.
                orderedFailure = ex
                if (deadlineReached) expire()
                else {
                  complete(preOut)
                  checkCutoff()
                }
              } else fail(preOut, ex)
          })
        setHandler(preOut,
          new OutHandler {
            override def onPull(): Unit = if (retirement ne null) tryPull(preIn)
            override def onDownstreamFinish(cause: Throwable): Unit = cancel(preIn, cause)
          })

        setHandler(postIn,
          new InHandler {
            override def onPush(): Unit = {
              val response = grab(postIn)
              if (undelivered != 0 && deadlineReached) expire()
              else
                response.attribute(receiptKey) match {
                  case Some(receipt) =>
                    if ((receipt.owner eq owner) && !receipt.delivered) {
                      receipt.delivered = true
                      undelivered -= 1
                    }
                    push(postOut, response.removeAttribute(receiptKey))
                  case None => push(postOut, response)
                }
            }
            override def onUpstreamFinish(): Unit =
              if (undelivered != 0 && retirement.isExhausted) checkCutoff()
              else if (orderedFailure ne null) fail(postOut, orderedFailure)
              else complete(postOut)
            override def onUpstreamFailure(ex: Throwable): Unit = fail(postOut, ex)
          })
        setHandler(postOut,
          new OutHandler {
            override def onPull(): Unit = if (retirement ne null) tryPull(postIn)
            override def onDownstreamFinish(cause: Throwable): Unit = cancel(postIn, cause)
          })
      }
      val logic = new Logic
      (logic, control => logic.bind.invoke(control))
    }
  }
}
