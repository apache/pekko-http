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
import pekko.http.impl.engine.http2.FrameEvent.{ SettingsAckFrame, SettingsFrame }
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.model.{ HttpProtocols, HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.scaladsl.{ Flow, Keep, Source }
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.scaladsl.{ StreamTestKit, TestSink, TestSource }
import pekko.util.ByteString

class Http2UnregisteredStatusSpec extends PekkoSpecWithMaterializer {
  "The HTTP/2 client" should {
    "preserve the number and body of an unregistered success status" in StreamTestKit.assertAllStagesStopped {
      val inbound = TestPublisher.probe[ByteString]()
      val outbound = Http2FrameProbe()
      val peer = new Http2FrameHpackSupport {
        override def frameProbeDelegate: Http2FrameProbe = outbound
        override def sendBytes(bytes: ByteString): Unit = inbound.sendNext(bytes)
      }

      // Keep unrelated connection credit updates out of the probe between these small responses.
      val settings = ClientConnectionSettings(system)
        .mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))
      val client = Http2Blueprint.clientStack(settings, system.log, NoOpTelemetry)
      val transport = Flow.fromSinkAndSource(outbound.sink, Source.fromPublisher(inbound))
      val (requests, responses) = TestSource[HttpRequest]()
        .via(client.join(transport))
        .toMat(TestSink[HttpResponse]())(Keep.both)
        .run()

      try {
        outbound.expectBytes(Http2Protocol.ClientConnectionPreface)
        outbound.expectSETTINGS()
        peer.sendFrame(SettingsFrame(Nil))
        outbound.expectSettingsAck()
        peer.sendFrame(SettingsAckFrame(Nil))

        responses.request(1)
        requests.sendNext(HttpRequest(uri = "https://example.test/unregistered"))
        outbound.expectHeaderBlock(1)
        val body = ByteString("unregistered success body")
        peer.sendHEADERS(1, endStream = false, List(RawHeader(":status", "299")))
        peer.sendDATA(1, endStream = true, body)

        val response = responses.expectNext()
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.status.intValue shouldBe 299
        response.status.isSuccess shouldBe true
        response.status.reason shouldBe ""
        response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe body

        responses.request(1)
        requests.sendNext(HttpRequest(uri = "https://example.test/registered"))
        outbound.expectHeaderBlock(3)
        val registeredBody = ByteString("registered success body")
        peer.sendHEADERS(3, endStream = false, List(RawHeader(":status", "200")))
        peer.sendDATA(3, endStream = true, registeredBody)

        val registeredResponse = responses.expectNext()
        registeredResponse.protocol shouldBe HttpProtocols.`HTTP/2.0`
        registeredResponse.status shouldBe StatusCodes.OK
        registeredResponse.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe registeredBody
      } finally {
        inbound.sendComplete()
        outbound.plainDataProbe.cancel()
        responses.cancel()
      }
    }
  }
}
