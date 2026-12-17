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

import java.net.InetSocketAddress

import scala.concurrent.{ ExecutionContext, Future }

import org.apache.pekko
import pekko.http.impl.engine.http2.FrameEvent.{ Setting, SettingsFrame }
import pekko.http.impl.engine.http2.Http2Protocol.{ ErrorCode, SettingIdentifier }
import pekko.http.impl.engine.http2.client.PersistentConnection
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.http.scaladsl.model.http2.PeerClosedStreamException
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.scaladsl.{ Flow, Sink, Source }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.scaladsl.StreamTestKit
import pekko.testkit.TestProbe
import pekko.util.ByteString

import org.scalatest.concurrent.ScalaFutures

class Http2PersistentStreamResetSpec extends PekkoSpecWithMaterializer with ScalaFutures {
  private case class RequestId(id: Int) extends RequestResponseAssociation
  private val requestId = AttributeKey[RequestId]("stream-reset-request-id")
  private implicit val executionContext: ExecutionContext = system.dispatcher

  private class Network extends Http2FrameHpackSupport {
    val fromNet = TestPublisher.probe[ByteString]()
    val frameProbeDelegate = Http2FrameProbe()
    def sendBytes(bytes: ByteString): Unit = fromNet.sendNext(bytes)
  }

  "A managed HTTP/2 connection" should {
    for (bodyPending <- Seq(false, true)) {
      val requestState = if (bodyPending) "is still being sent" else "was fully sent"
      s"fail only the request whose stream the peer refuses when the request $requestState" in
      StreamTestKit.assertAllStagesStopped {
        val connections = TestProbe()
        val settings = ClientConnectionSettings(system)
        val address = new InetSocketAddress("localhost", 12345)
        val connectionFlow = Flow.fromMaterializer { (_, _) =>
          val network = new Network
          connections.ref ! network
          val transport = Flow.fromSinkAndSource(network.sink, Source.fromPublisher(network.fromNet))
          Http2Blueprint.clientStack(settings, system.log, NoOpTelemetry).join(transport)
            .mapMaterializedValue(_ => Future.successful(Http.OutgoingConnection(address, address)))
        }.mapMaterializedValue(_.flatten)
        val input = TestPublisher.probe[HttpRequest]()
        val output = TestSubscriber.probe[HttpResponse]()
        val refusedBody = TestPublisher.probe[ByteString]()
        Source.fromPublisher(input)
          .via(PersistentConnection.managedConnection(connectionFlow, settings.http2Settings))
          .runWith(Sink.fromSubscriber(output))
        output.request(7)

        def request(id: Int): HttpRequest = {
          val base = HttpRequest(uri = s"https://example.com/$id").addAttribute(requestId, RequestId(id))
          if (id == 6 && bodyPending)
            base.withMethod(HttpMethods.POST).withEntity(
              HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(refusedBody)))
          else base
        }

        // six streams are opened before the peer announces that it only allows five
        input.sendNext(request(1))
        val network = connections.expectMsgType[Network]
        network.expectBytes(Http2Protocol.ClientConnectionPreface)
        network.expectSETTINGS()
        network.expectDecodedResponseHEADERSPairs(1)
        (2 to 6).foreach { id =>
          input.sendNext(request(id))
          network.expectDecodedResponseHEADERSPairs(2 * id - 1, endStream = !(id == 6 && bodyPending))
        }
        network.sendFrame(SettingsFrame(Seq(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 5))))
        network.expectSettingsAck()

        network.sendRST_STREAM(11, ErrorCode.REFUSED_STREAM)
        val refused = output.expectNext()
        refused.status shouldBe StatusCodes.ServiceUnavailable
        refused.attribute(requestId) shouldBe Some(RequestId(6))
        refused.entity.dataBytes.runWith(Sink.ignore).failed.futureValue match {
          case ex: PeerClosedStreamException => ex.numericErrorCode shouldBe ErrorCode.REFUSED_STREAM.id
          case other                         => fail(s"Unexpected entity failure: $other")
        }
        if (bodyPending) refusedBody.expectCancellation()

        // the other requests are not affected
        (1 to 5).foreach { id =>
          network.sendHEADERS(2 * id - 1, endStream = true, Seq(RawHeader(":status", "200")))
          val response = output.expectNext()
          response.status shouldBe StatusCodes.OK
          response.attribute(requestId) shouldBe Some(RequestId(id))
        }

        // and the same connection takes the next request
        input.sendNext(request(7))
        network.expectDecodedResponseHEADERSPairs(13)
        network.sendHEADERS(13, endStream = true, Seq(RawHeader(":status", "200")))
        output.expectNext().attribute(requestId) shouldBe Some(RequestId(7))
        connections.expectNoMessage()

        input.sendComplete()
        network.fromNet.sendComplete()
        output.expectComplete()
      }
    }
  }
}
