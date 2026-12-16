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

import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.engine.http2.FrameEvent.{ SettingsAckFrame, SettingsFrame }
import pekko.http.impl.engine.http2.Http2Protocol.SettingIdentifier.SETTINGS_HEADER_TABLE_SIZE
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ HttpResponse, StatusCodes }
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.stream.scaladsl.{ Source, Tcp }
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.scaladsl.StreamTestKit
import pekko.util.ByteString

class Http2HeaderTableResizeAckSpec extends Http2SpecWithMaterializer("") {
  "The HTTP/2 server" should {
    "acknowledge each peer table size and encode only the minimum and final size before the next fields on a TCP connection" in
    StreamTestKit.assertAllStagesStopped {
      val reply = HttpResponse(StatusCodes.NoContent, headers = List(RawHeader("x-inventory", "ready")))
      val binding = Http().newServerAt("127.0.0.1", 0)
        .adaptSettings(_.withServerHeader(None))
        .bindSync(_ => reply).futureValue
      val address = binding.localAddress
      val frames = Http2FrameProbe()
      val network = new NetworkSide(TestPublisher.probe[ByteString](), frames.plainDataProbe, frames)
        with Http2FrameHpackSupport
      val requestFields = List(
        RawHeader(":method", "GET"),
        RawHeader(":scheme", "http"),
        RawHeader(":authority", s"${address.getHostString}:${address.getPort}"),
        RawHeader(":path", "/inventory"))

      def responseBlock(streamId: Int): ByteString = {
        network.sendHEADERS(streamId, endStream = true, requestFields)
        network.expectHeaderBlock(streamId)
      }

      def expectReply(block: ByteString): Unit = {
        val fields = network.decodeHeaders(block)
        fields.filterNot(_._1 == "date") shouldBe Seq(":status" -> "204", "x-inventory" -> "ready")
        network.decoder.endHeaderBlock() shouldBe false
      }

      try {
        Source.fromPublisher(network.fromNet)
          .via(Tcp(system).outgoingConnection(address.getHostString, address.getPort)).runWith(network.sink)
        network.sendBytes(Http2Protocol.ClientConnectionPreface)
        network.sendFrame(SettingsFrame(Nil))
        network.expectSETTINGS()
        network.expectSettingsAck()
        network.sendFrame(SettingsAckFrame(Nil))
        expectReply(responseBlock(1))

        // Observe each SETTINGS acknowledgement (RFC 9113 §6.5.3) before sending the next change.
        for (size <- List(128, 32, 4096)) {
          network.sendSETTING(SETTINGS_HEADER_TABLE_SIZE, size)
          network.expectSettingsAck()
          network.decoder.setMaxHeaderTableSize(size)
        }

        val resized = responseBlock(3)
        // RFC 7541 §4.2: only the minimum (32) and final size (4096) precede the indexed :status 204.
        resized.take(6) shouldBe ByteString(0x3F, 0x01, 0x3F, 0xE1, 0x1F, 0x89)
        expectReply(resized)

        val next = responseBlock(5)
        next.head shouldBe 0x89.toByte
        expectReply(next)
        network.fromNet.sendComplete()
        network.toNet.expectComplete()
      } finally {
        try network.toNet.cancel()
        finally binding.terminate(1.second).futureValue
      }
    }
  }
}
