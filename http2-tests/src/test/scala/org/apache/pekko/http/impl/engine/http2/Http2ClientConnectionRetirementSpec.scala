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

import scala.concurrent.Future
import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.http.impl.engine.http2.FrameEvent.{ GoAwayFrame, SettingsAckFrame, SettingsFrame }
import pekko.http.impl.engine.http2.Http2Protocol.ErrorCode
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.{ ClientTransport, Http, Http2ClientConnectionRetirement }
import pekko.http.scaladsl.model.{ HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.Attributes
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source }
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.util.ByteString

class Http2ClientConnectionRetirementSpec extends PekkoSpecWithMaterializer {

  "The retirement signal of a direct HTTP/2 client connection" should {
    "report the last stream ID before the responses arrive" in assertAllStagesStopped {
      val client = new Client(lastStreamId = 3)
      client.send("/first", streamId = 1)
      client.control.retirement.isCompleted shouldBe false
      client.send("/last", streamId = 3)
      client.control.retirement.futureValue shouldBe Http2ClientConnectionRetirement.StreamIdsExhausted

      client.answer(streamId = 1)
      client.answer(streamId = 3)
      client.expectEnd()
    }

    for (code <- Seq(ErrorCode.NO_ERROR, ErrorCode.ENHANCE_YOUR_CALM))
      s"report a GOAWAY with $code before the accepted response arrives" in assertAllStagesStopped {
        val client = new Client()
        client.send("/accepted", streamId = 1)
        client.peer.sendFrame(GoAwayFrame(1, code))
        client.control.retirement.futureValue shouldBe Http2ClientConnectionRetirement.GoAwayReceived

        client.answer(streamId = 1)
        client.expectEnd()
      }

    "keep the first reason when a GOAWAY follows the last stream ID" in assertAllStagesStopped {
      val client = new Client(lastStreamId = 1)
      client.send("/last", streamId = 1)
      client.peer.sendFrame(GoAwayFrame(1, ErrorCode.NO_ERROR))
      client.answer(streamId = 1)
      client.expectEnd()
      client.control.retirement.futureValue shouldBe Http2ClientConnectionRetirement.StreamIdsExhausted
    }

    "report a GOAWAY of a server that failed and closes the connection" in assertAllStagesStopped {
      val client = new Client()
      client.send("/failed", streamId = 1)
      client.peer.sendFrame(GoAwayFrame(0, ErrorCode.INTERNAL_ERROR))
      client.fromPeer.sendComplete()
      client.control.retirement.futureValue shouldBe Http2ClientConnectionRetirement.GoAwayReceived
      client.responses.expectSubscriptionAndError()
      client.peer.expectGOAWAY()
      client.requests.expectCancellation()
    }

    "report the end of the transport before the received response is read" in assertAllStagesStopped {
      val client = new Client()
      client.send("/unread", streamId = 1)
      client.peer.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "200")))
      client.peer.sendDATA(1, endStream = true, ByteString("body"))
      val response = client.responses.requestNext()
      client.fromPeer.sendComplete()
      client.control.retirement.futureValue shouldBe Http2ClientConnectionRetirement.NotRetired

      response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe ByteString("body")
      client.responses.expectComplete()
      client.peer.plainDataProbe.cancel()
    }

    "report the normal end of a connection" in assertAllStagesStopped {
      val client = new Client()
      client.send("/only", streamId = 1)
      client.requests.sendComplete()
      client.answer(streamId = 1)
      client.responses.expectComplete()
      client.control.retirement.futureValue shouldBe Http2ClientConnectionRetirement.NotRetired
      client.fromPeer.sendComplete()
    }

    "report the normal end of a connection before the received responses are read" in assertAllStagesStopped {
      val client = new Client()
      val streamIds = Seq(1, 3, 5)
      streamIds.foreach(streamId => client.send(s"/$streamId", streamId))
      client.requests.sendComplete()
      streamIds.foreach(client.sendResponse)
      client.control.retirement.futureValue shouldBe Http2ClientConnectionRetirement.NotRetired

      streamIds.foreach(_ => client.responses.requestNext().status shouldBe StatusCodes.NoContent)
      client.responses.expectComplete()
      client.fromPeer.sendComplete()
    }

    "report a connection that could not be opened" in assertAllStagesStopped {
      val failure = new RuntimeException("connection refused") with NoStackTrace
      val transport = Flow.fromSinkAndSource(Sink.cancelled[ByteString], Source.failed[ByteString](failure))
        .mapMaterializedValue(_ => Future.failed(failure))
      val (control, response) = Source.single(HttpRequest(uri = "/"))
        .viaMat(connection(transport))(Keep.right)
        .toMat(Sink.head)(Keep.both)
        .run()

      control.connection.failed.futureValue shouldBe failure
      control.retirement.futureValue shouldBe Http2ClientConnectionRetirement.NotRetired
      response.failed.futureValue shouldBe failure
    }
  }

  private def connection(transport: Flow[ByteString, ByteString, Future[Http.OutgoingConnection]]) =
    Http().connectionTo("example.test")
      .withClientConnectionSettings(ClientConnectionSettings(system).withTransport(new ClientTransport {
        override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
            implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] = transport
      }))
      .http2WithPriorKnowledgeAndRetirement()

  private class Client(lastStreamId: Int = ClientStreamIds.Last) {
    private val frames = Http2FrameProbe()
    val fromPeer = TestPublisher.probe[ByteString]()
    val peer = new Http2FrameHpackSupport {
      override def frameProbeDelegate: Http2FrameProbe = frames
      override def sendBytes(bytes: ByteString): Unit = fromPeer.sendNext(bytes)
    }
    private val address = new InetSocketAddress("127.0.0.1", 0)
    private val transport = Flow.fromSinkAndSource(frames.sink, Source.fromPublisher(fromPeer))
      .mapMaterializedValue(_ => Future.successful(Http.OutgoingConnection(address, address)))
    val ((requests, control), responses) = TestSource[HttpRequest]()
      .viaMat(connection(transport).addAttributes(Attributes(ClientStreamIds.Limit(lastStreamId))))(Keep.both)
      .toMat(TestSink[HttpResponse]())(Keep.both)
      .run()

    peer.expectBytes(Http2Protocol.ClientConnectionPreface)
    peer.expectSETTINGS()
    peer.sendFrame(SettingsFrame(Nil))
    peer.expectSettingsAck()
    peer.sendFrame(SettingsAckFrame(Nil))

    def send(path: String, streamId: Int): Unit = {
      requests.sendNext(HttpRequest(uri = path))
      peer.expectDecodedResponseHEADERSPairs(streamId) should contain(":path" -> path)
    }

    def sendResponse(streamId: Int): Unit =
      peer.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "204")))

    def answer(streamId: Int): Unit = {
      sendResponse(streamId)
      responses.requestNext().status shouldBe StatusCodes.NoContent
    }

    def expectEnd(): Unit = {
      responses.expectComplete()
      val (lastStreamId, errorCode) = peer.expectGOAWAY()
      lastStreamId shouldBe 0
      errorCode shouldBe ErrorCode.NO_ERROR
      requests.expectCancellation()
      fromPeer.sendComplete()
    }
  }
}
