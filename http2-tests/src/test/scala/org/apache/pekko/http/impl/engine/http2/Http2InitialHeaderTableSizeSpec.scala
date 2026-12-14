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
import pekko.http.impl.engine.http2.FrameEvent.SettingsAckFrame
import pekko.http.impl.engine.http2.Http2Protocol.SettingIdentifier.SETTINGS_HEADER_TABLE_SIZE
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.model.{ HttpProtocols, HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.scaladsl.{ Flow, Sink, Source }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.scaladsl.StreamTestKit
import pekko.util.ByteString

class Http2InitialHeaderTableSizeSpec extends PekkoSpecWithMaterializer {
  "An HTTP/2 client" should {
    "honor a zero table size in the peer's initial SETTINGS" in StreamTestKit.assertAllStagesStopped {
      val requests = TestPublisher.probe[HttpRequest]()
      val responses = TestSubscriber.probe[HttpResponse]()
      val inbound = TestPublisher.probe[ByteString]()
      val outbound = Http2FrameProbe()
      val peer = new Http2FrameHpackSupport {
        override def frameProbeDelegate: Http2FrameProbe = outbound
        override def sendBytes(bytes: ByteString): Unit = inbound.sendNext(bytes)
      }

      val settings = ClientConnectionSettings(system).withUserAgentHeader(None)
      val transport = Flow.fromSinkAndSource(outbound.sink, Source.fromPublisher(inbound))
      Source.fromPublisher(requests)
        .via(Http2Blueprint.clientStack(settings, system.log, NoOpTelemetry).join(transport))
        .runWith(Sink.fromSubscriber(responses))

      try {
        outbound.expectBytes(Http2Protocol.ClientConnectionPreface)
        outbound.expectSETTINGS()
        peer.decoder.setMaxHeaderTableSize(0)
        peer.sendSETTING(SETTINGS_HEADER_TABLE_SIZE, 0)
        outbound.expectSettingsAck()
        peer.sendFrame(SettingsAckFrame(Nil))

        val request = HttpRequest(uri = "https://example.test/", headers = List(RawHeader("x-a", "v")))
        // RFC 7541 section 6.2.2: literal without indexing with a new name. Here raw and Huffman have the same size.
        val literal = ByteString(0x00, 3, 0x78, 0x2D, 0x61, 1, 0x76)
        for (streamId <- List(1, 3)) {
          responses.request(1)
          requests.sendNext(request)

          val block = outbound.expectHeaderBlock(streamId)
          // Update to zero once, then the static entry for GET remains available.
          if (streamId == 1) block.take(2) shouldBe ByteString(0x20, 0x82)
          else block.take(1) shouldBe ByteString(0x82)
          block.takeRight(literal.length) shouldBe literal
          val fields = peer.decodeHeaders(block)
          fields should contain(":authority" -> "example.test")
          fields.filter(_._1 == "x-a") shouldBe Seq("x-a" -> "v")
          peer.decoder.endHeaderBlock() shouldBe false
          peer.decoder.getMaxHeaderTableSize shouldBe 0

          peer.sendHEADERS(streamId, endStream = true, List(RawHeader(":status", "204")))
          val response = responses.expectNext()
          response.status shouldBe StatusCodes.NoContent
          response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        }
      } finally {
        inbound.sendComplete()
        outbound.plainDataProbe.cancel()
        responses.cancel()
      }
    }
  }
}
