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

import scala.annotation.tailrec
import scala.concurrent.Future

import org.apache.pekko
import pekko.http.impl.engine.http2.Http2Protocol.{ Flags, FrameType }
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{
  AttributeKey,
  HttpEntity,
  HttpMethods,
  HttpRequest,
  HttpResponse,
  RequestResponseAssociation,
  StatusCodes
}
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source, Tcp }
import pekko.stream.testkit.scaladsl.{ StreamTestKit, TestSink }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.testkit.TestProbe
import pekko.util.ByteString

import org.scalatest.concurrent.ScalaFutures

class Http2PersistentNoContentSpec extends PekkoSpecWithMaterializer with ScalaFutures {
  import pekko.http.impl.engine.http2.client.PersistentConnection
  import pekko.http.scaladsl.model.headers.RawHeader

  case class RequestId(id: Int) extends RequestResponseAssociation
  val requestId = AttributeKey[RequestId]("no-content-request-id")
  implicit val executionContext: scala.concurrent.ExecutionContext = system.dispatcher

  "A managed HTTP/2 connection receiving a content-free response" should {
    for (status <- Seq(StatusCodes.NoContent, StatusCodes.NotModified)) {
      s"keep ${status.intValue} correlation and reuse the connection while its wire end is pending" in
      StreamTestKit.assertAllStagesStopped {
        class Network extends Http2FrameHpackSupport {
          val fromNet = TestPublisher.probe[ByteString]()
          val frameProbeDelegate = Http2FrameProbe()
          def sendBytes(bytes: ByteString): Unit = fromNet.sendNext(bytes)
        }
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
        Source.fromPublisher(input)
          .via(PersistentConnection.managedConnection(connectionFlow, settings.http2Settings))
          .runWith(Sink.fromSubscriber(output))
        output.request(3)
        input.sendNext(HttpRequest(uri = "https://example.com/one",
          headers = List(RawHeader("if-none-match", "\"cached\""))).addAttribute(requestId, RequestId(1)))
        val network = connections.expectMsgType[Network]
        network.expectBytes(Http2Protocol.ClientConnectionPreface)
        network.expectSETTINGS()
        network.expectDecodedResponseHEADERSPairs(1)
        network.sendFrame(FrameEvent.SettingsFrame(Nil))
        network.expectSettingsAck()
        network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", status.intValue.toString)))
        val first = output.expectNext()
        first.status shouldBe status
        first.attribute(requestId) shouldBe Some(RequestId(1))
        first.entity shouldBe HttpEntity.Empty
        input.sendNext(HttpRequest(uri = "https://example.com/two").addAttribute(requestId, RequestId(2)))
        network.expectDecodedResponseHEADERSPairs(3)
        network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "200")))
        val second = output.expectNext()
        second.status shouldBe StatusCodes.OK
        second.attribute(requestId) shouldBe Some(RequestId(2))
        network.sendDATA(1, endStream = true, ByteString.empty)
        network.expect[FrameEvent.WindowUpdateFrame]().streamId shouldBe 0
        input.sendNext(HttpRequest(uri = "https://example.com/three").addAttribute(requestId, RequestId(3)))
        network.expectDecodedResponseHEADERSPairs(5)
        network.sendHEADERS(5, endStream = true, Seq(RawHeader(":status", "200")))
        output.expectNext().attribute(requestId) shouldBe Some(RequestId(3))
        input.sendComplete()
        network.fromNet.sendComplete()
        output.expectComplete()
      }
    }

    "accept representation lengths on HEAD and 304 responses and reuse the same TCP connection" in
    StreamTestKit.assertAllStagesStopped {
      val host = "127.0.0.1"
      val (bound, connections) = Tcp().bind(host, 0).toMat(TestSink[Tcp.IncomingConnection]())(Keep.both).run()
      val binding = bound.futureValue
      val input = TestPublisher.probe[HttpRequest]()
      val output = TestSubscriber.probe[HttpResponse]()
      val path = "/cached"
      val entityTag = "\"cached\""
      val representationHeaders = Seq(RawHeader("content-length", "5"), RawHeader("etag", entityTag))
      val body = ByteString("hello")

      def sendRequest(id: Int, request: HttpRequest): Unit =
        input.sendNext(request.addAttribute(requestId, RequestId(id)))

      def readBody(response: HttpResponse, id: Int): ByteString = {
        response.attribute(requestId) shouldBe Some(RequestId(id))
        response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue
      }

      class Peer extends Http2FrameHpackSupport {
        val outgoing = TestPublisher.probe[ByteString]()
        override val frameProbeDelegate: Http2FrameProbe = Http2FrameProbe()
        override def sendBytes(bytes: ByteString): Unit = outgoing.sendNext(bytes)

        def expectRequest(streamId: Int, method: String): Seq[(String, String)] = {
          @tailrec def readHeaderBlock(): ByteString = {
            val frame = expectFrameHeader()
            val payload = expectBytes(frame.payloadLength)
            if (frame.frameType == FrameType.WINDOW_UPDATE && frame.streamId == 0) readHeaderBlock()
            else {
              frame.frameType shouldBe FrameType.HEADERS
              frame.streamId shouldBe streamId
              frame.flags shouldBe (Flags.END_HEADERS | Flags.END_STREAM)
              payload
            }
          }
          val fields = decodeHeaders(readHeaderBlock())
          fields should contain(":method" -> method)
          fields should contain(":path" -> path)
          fields
        }

        def sendResponse(streamId: Int, status: String, bytes: ByteString): Unit = {
          sendHEADERS(streamId, endStream = false, RawHeader(":status", status) +: representationHeaders)
          sendDATA(streamId, endStream = true, bytes)
        }
      }

      try {
        val flow = Http().connectionTo(host).toPort(binding.localAddress.getPort)
          .managedPersistentHttp2WithPriorKnowledge()
        Source.fromPublisher(input).via(flow).runWith(Sink.fromSubscriber(output))

        connections.request(1)
        output.request(3)
        sendRequest(1, HttpRequest(method = HttpMethods.HEAD, uri = path))
        val accepted = connections.expectNext()
        val peer = new Peer
        accepted.handleWith(Flow.fromSinkAndSource(peer.sink, Source.fromPublisher(peer.outgoing)))
        try {
          peer.expectBytes(Http2Protocol.ClientConnectionPreface)
          peer.expectSETTINGS()
          peer.expectRequest(1, "HEAD")
          peer.sendFrame(FrameEvent.SettingsFrame(Nil))
          peer.sendFrame(FrameEvent.SettingsAckFrame(Nil))
          peer.expectSettingsAck()

          sendRequest(2, HttpRequest(uri = path, headers = List(RawHeader("if-none-match", entityTag))))
          peer.expectRequest(3, "GET") should contain("if-none-match" -> entityTag)

          // RFC 9110 section 8.6 and RFC 9113 section 8.1.1: this length describes the
          // representation a GET would carry, not the content-free HEAD or 304 response.
          peer.sendResponse(3, "304", ByteString.empty)
          peer.sendResponse(1, "200", ByteString.empty)

          val responses = Seq(output.expectNext(), output.expectNext()).map(r => r.status -> r).toMap
          responses.keySet shouldBe Set(StatusCodes.OK, StatusCodes.NotModified)
          readBody(responses(StatusCodes.OK), 1) shouldBe ByteString.empty
          readBody(responses(StatusCodes.NotModified), 2) shouldBe ByteString.empty

          // The same accepted socket must receive another request, not a replacement connection.
          sendRequest(3, HttpRequest(uri = path))
          peer.expectRequest(5, "GET")
          peer.sendResponse(5, "200", body)
          val get = output.expectNext()
          get.status shouldBe StatusCodes.OK
          readBody(get, 3) shouldBe body

          input.sendComplete()
          output.expectComplete()
        } finally {
          try peer.outgoing.sendComplete()
          finally peer.plainDataProbe.cancel()
        }
      } finally {
        try output.cancel()
        finally binding.unbind().futureValue
      }
    }
  }
}
