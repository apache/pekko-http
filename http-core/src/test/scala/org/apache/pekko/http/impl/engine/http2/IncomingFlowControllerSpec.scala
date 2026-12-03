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

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class IncomingFlowControllerSpec extends AnyWordSpec with Matchers {
  "The default incoming flow controller" should {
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
    "never advertise credit for bytes already buffered or credited" in {
      val budget = Int.MaxValue
      val controller = IncomingFlowController.isolated(budget, budget / 2)
      val freeSpace = Vector(0, 1, 32767, 65535, budget)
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
      controller.onConnectionDataReceived(0, budget - 1) shouldBe 1
      controller.onStreamDataDispatched(0, budget - 1, 0, budget / 2 - 1) shouldBe
      IncomingFlowController.WindowIncrements(1, 1)
    }
  }
}
