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

package org.apache.pekko.http.impl.engine.ws

import scala.concurrent.duration._
import scala.concurrent.{ Await, Future, Promise }

import org.apache.pekko
import pekko.http.impl.engine.ws.FrameHandler.{ PeerClosed, UserHandlerCompleted }
import pekko.stream.scaladsl.{ Keep, Sink, Source }
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.stream.{ Materializer, SystemMaterializer }
import pekko.testkit.{ CallingThreadDispatcher, ExplicitlyTriggeredScheduler, PekkoSpec, TestDuration }
import pekko.util.ByteString

class FrameOutHandlerSpec extends PekkoSpec(s"""
  pekko.scheduler.implementation = "${classOf[ExplicitlyTriggeredScheduler].getName}"
  pekko.stream.materializer.dispatcher = "${CallingThreadDispatcher.Id}"
  """) {

  private implicit val materializer: Materializer = SystemMaterializer(system).materializer

  "The client WebSocket frame output" should {
    "keep one close deadline across a normal peer acknowledgement" in assertAllStagesStopped {
      type Input = FrameOutHandler.Input
      val scheduler = system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler]
      val closeTimeout = 100.millis
      val normalClose = FrameEvent.closeFrame(Protocol.CloseCodes.Regular)
      val outgoingClose = Promise[FrameStart]()
      val peerReply = Promise[Option[(Int, Input)]]()
      val waitingForTransport = Promise[Unit]()
      val transportEof = Promise[Option[(Int, Input)]]()

      val output = Source
        .unfoldAsync[Int, Input](0) {
          case 0 => Future.successful(Some((1, UserHandlerCompleted)))
          case 1 => peerReply.future
          case _ =>
            // Direct fusion means this demand came from FrameOutHandler after it consumed PeerClosed.
            waitingForTransport.success(())
            transportEof.future
        }
        .via(FrameOutHandler.create(serverSide = false, closeTimeout, log))
        .map { frame =>
          outgoingClose.trySuccess(frame)
          frame
        }
        .runWith(Sink.seq)

      try {
        Await.result(outgoingClose.future, 3.seconds.dilated) shouldBe normalClose
        scheduler.timePasses(50.millis)
        output.isCompleted shouldBe false

        peerReply.success(Some((2, PeerClosed(Some(Protocol.CloseCodes.Regular)))))
        Await.result(waitingForTransport.future, 3.seconds.dilated)

        // With a 1 ms shorter timer, completion was already visible when timePasses returned.
        scheduler.timePasses(49.millis)
        output.isCompleted shouldBe false

        scheduler.timePasses(1.milli)
        Await.result(output, 3.seconds.dilated) shouldBe Seq(normalClose)
      } finally {
        peerReply.trySuccess(None)
        transportEof.trySuccess(None)
      }
    }
  }

  "The WebSocket frame output after a regular peer Close" should {
    type Input = FrameOutHandler.Input
    def scheduler = system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler]
    val peerClose = PeerClosed(Some(Protocol.CloseCodes.GoingAway), "bye")
    val closeEcho = FrameEvent.closeFrame(Protocol.CloseCodes.GoingAway, "bye")
    val dataFrame = FrameEvent.fullFrame(Protocol.Opcode.Text, None, ByteString("late"), fin = true)

    def run(serverSide: Boolean, handlerTimeout: Duration, closeTimeout: FiniteDuration = 1.second) =
      TestSource[Input]()
        .via(FrameOutHandler.create(serverSide, closeTimeout, handlerTimeout, log))
        .toMat(TestSink[FrameStart]())(Keep.both)
        .run()

    "answer the Close on the server when the handler does not complete within peer-close-handler-timeout" in
    assertAllStagesStopped {
      val (handler, network) = run(serverSide = true, handlerTimeout = 100.millis)
      network.request(1)
      handler.sendNext(peerClose)

      scheduler.timePasses(99.millis)
      network.expectNoMessage(50.millis)

      scheduler.timePasses(1.milli)
      network.expectNext(closeEcho)
      network.expectComplete()
      handler.expectCancellation()
    }

    "answer the Close on the server after the timeout once the network accepts it" in assertAllStagesStopped {
      val (handler, network) = run(serverSide = true, handlerTimeout = 100.millis)
      network.request(1)
      handler.sendNext(peerClose)
      // the handler may still send frames while it is being waited for
      handler.sendNext(dataFrame)
      network.expectNext(dataFrame)

      // no demand from the network when the timeout expires
      scheduler.timePasses(100.millis)
      network.expectNoMessage(50.millis)

      network.request(1)
      network.expectNext(closeEcho)
      network.expectComplete()
      handler.expectCancellation()
    }

    "answer the Close on the client after the timeout and then wait for the transport close" in
    assertAllStagesStopped {
      val (handler, network) = run(serverSide = false, handlerTimeout = 100.millis, closeTimeout = 200.millis)
      network.request(1)
      handler.sendNext(peerClose)

      scheduler.timePasses(100.millis)
      network.expectNext(closeEcho)

      // what the handler still sends is dropped
      network.request(1)
      handler.sendNext(dataFrame)
      handler.sendNext(UserHandlerCompleted)
      network.expectNoMessage(50.millis)

      scheduler.timePasses(199.millis)
      network.expectNoMessage(50.millis)
      scheduler.timePasses(1.milli)
      network.expectComplete()
      handler.expectCancellation()
    }

    "not use the timeout when the handler completes in time" in assertAllStagesStopped {
      val (handler, network) = run(serverSide = true, handlerTimeout = 100.millis)
      network.request(2)
      handler.sendNext(peerClose)
      handler.sendNext(dataFrame)
      network.expectNext(dataFrame)
      handler.sendNext(UserHandlerCompleted)
      network.expectNext(closeEcho)
      network.expectComplete()
      handler.expectCancellation()
    }

    "keep waiting for the handler by default" in assertAllStagesStopped {
      val (handler, network) = run(serverSide = true, handlerTimeout = Duration.Inf)
      network.request(1)
      handler.sendNext(peerClose)

      scheduler.timePasses(1.hour)
      network.expectNoMessage(50.millis)

      handler.sendNext(UserHandlerCompleted)
      network.expectNext(closeEcho)
      network.expectComplete()
      handler.expectCancellation()
    }
  }
}
