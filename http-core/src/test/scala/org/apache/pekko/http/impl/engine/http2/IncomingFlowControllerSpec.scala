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

import org.apache.pekko
import pekko.http.scaladsl.settings.{ Http2CommonSettings, Http2ServerSettings }
import pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class IncomingFlowControllerSpec extends AnyWordSpec with Matchers {
  "The default incoming flow controller" should {
    "credit discarded padding while keeping the entity bytes reserved" in {
      val body = ByteString("data")
      val frame = FrameEvent.PaddedDataFrame(1, endStream = false, body, paddingSize = 3)
      frame.payload shouldBe body
      frame.sizeInWindow shouldBe 7

      val targetWindow = 32
      val controller = IncomingFlowController.default(targetWindow, targetWindow)
      val remainingWindow = 18 - frame.sizeInWindow

      controller.onStreamDataDispatched(
        outstandingConnectionLevelWindow = remainingWindow,
        totalBufferedData = frame.payload.length,
        outstandingStreamLevelWindow = remainingWindow,
        streamBufferedData = frame.payload.length) shouldBe IncomingFlowController.WindowIncrements(17, 17)

      // The same state after the batch is applied must not advertise the bytes a second time.
      controller.onStreamDataDispatched(
        remainingWindow + 17, body.length, remainingWindow + 17, body.length) shouldBe
      IncomingFlowController.WindowIncrements.NoIncrements
    }

    "account for padding-only DATA without inventing any entity bytes" in {
      val controller = IncomingFlowController.default(32, 32)
      for (endStream <- Seq(false, true)) {
        val frame = FrameEvent.PaddedDataFrame(1, endStream, ByteString.empty, paddingSize = 3)
        frame.payload shouldBe ByteString.empty
        frame.sizeInWindow shouldBe 3
        val remainingWindow = 18 - frame.sizeInWindow
        controller.onConnectionDataReceived(remainingWindow, frame.payload.length) shouldBe 17
        controller.onStreamDataDispatched(remainingWindow, 0, remainingWindow, 0) shouldBe
        IncomingFlowController.WindowIncrements(17, 17)
      }
    }

    "account for discarded DATA at connection level without reserving its entity bytes" in {
      val controller = IncomingFlowController.default(32, 32)
      val data = FrameEvent.PaddedDataFrame(1, endStream = false, ByteString("data"), paddingSize = 3)

      // Other streams' buffered bytes are still reserved. Neither the discarded body nor padding is added to them.
      val receipt = IncomingFlowController.onDiscardedData(data, 18, totalBufferedData = 3, controller)
      receipt shouldBe IncomingFlowController.DiscardedDataReceipt(11, 18)
      controller.onConnectionDataReceived(
        receipt.remainingConnectionWindow + receipt.connectionWindowIncrement, totalBufferedData = 3) shouldBe 0
    }

    "debit discarded unpadded DATA even when available capacity does not trigger a window update" in {
      val controller = IncomingFlowController.default(32, 32)
      val data = FrameEvent.DataFrame(1, endStream = true, ByteString("data"))

      IncomingFlowController.onDiscardedData(data, 20, totalBufferedData = 0, controller) shouldBe
      IncomingFlowController.DiscardedDataReceipt(16, 0)
    }

    "not grant credit when a discarded DATA receipt exceeds the available connection window" in {
      val controller = IncomingFlowController.default(32, 32)
      val data = FrameEvent.DataFrame(1, endStream = true, ByteString("data"))

      IncomingFlowController.onDiscardedData(data, 3, totalBufferedData = 0, controller) shouldBe
      IncomingFlowController.DiscardedDataReceipt(-1, 0)
    }

    "restore shared receive credit after two streams consume data without restoring either stream window" in {
      val windowSize = Http2Protocol.InitialWindowSize
      val controller = IncomingFlowController.default(windowSize, windowSize)
      val bytesPerStream = 20 * 1024
      val outstandingConnectionWindow = windowSize - 2 * bytesPerStream
      val outstandingStreamWindow = windowSize - bytesPerStream

      // The first stream has consumed its data, but the second stream's data is still buffered.
      controller.onStreamDataDispatched(
        outstandingConnectionLevelWindow = outstandingConnectionWindow,
        totalBufferedData = bytesPerStream,
        outstandingStreamLevelWindow = outstandingStreamWindow,
        streamBufferedData = 0) shouldBe IncomingFlowController.WindowIncrements.NoIncrements

      // Consumption by the second stream releases enough shared capacity, but its own credit is still sufficient.
      controller.onStreamDataDispatched(
        outstandingConnectionLevelWindow = outstandingConnectionWindow,
        totalBufferedData = 0,
        outstandingStreamLevelWindow = outstandingStreamWindow,
        streamBufferedData = 0) shouldBe IncomingFlowController.WindowIncrements(2 * bytesPerStream, 0)
    }
  }

  "Isolated incoming flow control" should {
    "keep refilling the default connection window while paused streams retain half of the connection buffer" in {
      val defaults = Http2ServerSettings("")
      val connectionBudget = defaults.incomingConnectionLevelBufferSize
      val isolatedSettings = defaults.withIncomingFlowControlIsolatedStreams(1)
      // Ten streams that each retain a full stream buffer are far below the default concurrency limit.
      val buffered = 10 * defaults.incomingStreamLevelBufferSize
      buffered should be >= connectionBudget / 2
      buffered should be < connectionBudget
      Http2CommonSettings.isolatedReceiveStreamBudget(isolatedSettings) shouldBe defaults.incomingStreamLevelBufferSize

      // An independent stream has used up the connection window, so only a refill lets it continue.
      IncomingFlowController(defaults).onConnectionDataReceived(0, buffered) shouldBe 0
      IncomingFlowController(isolatedSettings).onConnectionDataReceived(0, buffered) shouldBe
      connectionBudget - buffered
    }

    "never advertise credit for bytes already buffered or credited and batch small refills" in {
      val budget = Int.MaxValue
      val minBatch = Http2Protocol.InitialWindowSize / 2
      val controller = IncomingFlowController.isolated(budget, budget / 2)
      val freeSpace = Vector(0, 1, minBatch - 1, minBatch, 65535, budget)
      for {
        free <- freeSpace
        outstanding <- Vector(0, free / 2, free).distinct
      } {
        val buffered = budget - free
        val increment = controller.onConnectionDataReceived(outstanding, buffered)
        increment should be >= 0
        (increment.toLong + outstanding + buffered) should be <= budget.toLong
      }
      controller.onConnectionDataReceived(0, budget) shouldBe 0
      // Freeing fewer than minBatch bytes near a full buffer does not emit tiny WINDOW_UPDATE frames.
      controller.onConnectionDataReceived(0, budget - 1) shouldBe 0
      controller.onConnectionDataReceived(0, budget - (minBatch - 1)) shouldBe 0
      controller.onStreamDataDispatched(0, budget - 1, 0, budget / 2 - 1) shouldBe
      IncomingFlowController.WindowIncrements.NoIncrements
      // Once free space reaches the batching floor, the full free increment is granted.
      controller.onConnectionDataReceived(0, budget - minBatch) shouldBe minBatch
      controller.onStreamDataDispatched(0, budget - minBatch, 0, budget / 2 - minBatch) shouldBe
      IncomingFlowController.WindowIncrements(minBatch, minBatch)
    }

    "batch discarded DATA connection-window refills near capacity and replenish when headroom exists" in {
      val connectionBudget = 2 * Http2Protocol.InitialWindowSize
      val streamBudget = Http2Protocol.InitialWindowSize
      val controller = IncomingFlowController.isolated(connectionBudget, streamBudget)
      val tinyDiscarded = FrameEvent.DataFrame(1, endStream = false, ByteString("x"))

      // When buffered bytes leave less than the batching floor free, a tiny discarded DATA frame does not spam updates.
      IncomingFlowController.onDiscardedData(
        tinyDiscarded,
        outstandingConnectionLevelWindow = 10,
        totalBufferedData = connectionBudget - 100,
        controller) shouldBe IncomingFlowController.DiscardedDataReceipt(9, 0)

      // When one paused stream occupies its share (65535 bytes), discarded DATA still replenishes once credit drops
      // to at most half of the remaining 65535-byte share.
      val chunk = FrameEvent.DataFrame(1, endStream = false, ByteString("x" * 1024))
      val receipt = IncomingFlowController.onDiscardedData(
        chunk,
        outstandingConnectionLevelWindow = 32768,
        totalBufferedData = streamBudget,
        controller)
      receipt shouldBe IncomingFlowController.DiscardedDataReceipt(31744, streamBudget - 31744)
    }
  }
}
