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
import scala.concurrent.duration.Duration

import org.apache.pekko
import pekko.http.impl.engine.http2.FrameEvent.{ Setting, SettingsFrame }
import pekko.http.impl.engine.http2.Http2Blueprint.ClientResult
import pekko.http.impl.engine.http2.Http2Protocol.{ ErrorCode, SettingIdentifier }
import pekko.http.impl.engine.http2.client.PersistentConnection
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.http.scaladsl.model.http2.PeerClosedStreamException
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.scaladsl.{ BidiFlow, Flow, Sink, Source }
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

  /** Runs `stack` over a new `Network`, which is sent to `connections`, each time a connection is opened. */
  private def connectionFlow[Out](connections: TestProbe)(
      stack: => BidiFlow[HttpRequest, ByteString, ByteString, Out, Any])
      : Flow[HttpRequest, Out, Future[Http.OutgoingConnection]] = {
    val address = new InetSocketAddress("localhost", 12345)
    Flow.fromMaterializer { (_, _) =>
      val network = new Network
      connections.ref ! network
      stack.join(Flow.fromSinkAndSource(network.sink, Source.fromPublisher(network.fromNet)))
        .mapMaterializedValue(_ => Future.successful(Http.OutgoingConnection(address, address)))
    }.mapMaterializedValue(_.flatten)
  }

  "A managed HTTP/2 connection" should {
    for (bodyPending <- Seq(false, true)) {
      val requestState = if (bodyPending) "is still being sent" else "was fully sent"
      s"fail only the request whose stream the peer refuses when the request $requestState" in
      StreamTestKit.assertAllStagesStopped {
        val connections = TestProbe()
        val settings = ClientConnectionSettings(system)
        val connection =
          connectionFlow(connections)(Http2Blueprint.clientStack(settings, system.log, NoOpTelemetry))
        val input = TestPublisher.probe[HttpRequest]()
        val output = TestSubscriber.probe[HttpResponse]()
        val refusedBody = TestPublisher.probe[ByteString]()
        Source.fromPublisher(input)
          .via(PersistentConnection.managedConnection(connection, settings.http2Settings))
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

    "report a reset request and a lost request once each as failures of a result-aware flow" in
    StreamTestKit.assertAllStagesStopped {
      val connections = TestProbe()
      val settings =
        ClientConnectionSettings(system).mapHttp2Settings(_.withBaseConnectionBackoff(Duration.Zero))
      val connection = connectionFlow(connections)(
        Http2Blueprint.clientResultStack(settings, system.log, "https", Uri.Authority(Uri.Host("example.com"))))
      val input = TestPublisher.probe[HttpRequest]()
      val output = TestSubscriber.probe[ClientResult]()
      Source.fromPublisher(input)
        .via(PersistentConnection.managedConnectionWithResult(connection, settings.http2Settings))
        .runWith(Sink.fromSubscriber(output))
      output.request(5)

      def sendRequest(id: Int): Unit =
        input.sendNext(HttpRequest(uri = s"/$id").addAttribute(requestId, RequestId(id)))
      def expectConnection(): Network = {
        val network = connections.expectMsgType[Network]
        network.expectBytes(Http2Protocol.ClientConnectionPreface)
        network.expectSETTINGS()
        network
      }
      def acceptSettings(network: Network): Unit = {
        network.sendFrame(SettingsFrame(Nil))
        network.expectSettingsAck()
      }
      def expectFailure(id: Int): Throwable = output.expectNext() match {
        case Left(failure) =>
          failure.correlationAttributes.get(requestId) shouldBe Some(RequestId(id))
          failure.cause
        case Right(response) => fail(s"Unexpected response: $response")
      }
      def expectOk(network: Network, streamId: Int, id: Int): Unit = {
        network.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "200")))
        output.expectNext() match {
          case Right(response) =>
            response.status shouldBe StatusCodes.OK
            response.attribute(requestId) shouldBe Some(RequestId(id))
          case Left(failure) => fail("Unexpected failure", failure.cause)
        }
      }

      sendRequest(1)
      val network = expectConnection()
      network.expectDecodedResponseHEADERSPairs(1)
      acceptSettings(network)
      sendRequest(2)
      network.expectDecodedResponseHEADERSPairs(3)

      // only the reset request fails, its sibling and the next request complete on the same connection
      network.sendRST_STREAM(1, ErrorCode.REFUSED_STREAM)
      expectFailure(1) match {
        case ex: PeerClosedStreamException => ex.numericErrorCode shouldBe ErrorCode.REFUSED_STREAM.id
        case other                         => fail("Unexpected failure", other)
      }
      expectOk(network, streamId = 3, id = 2)

      // the request in flight fails with its connection and is not sent again on the replacement
      sendRequest(3)
      network.expectDecodedResponseHEADERSPairs(5)
      network.fromNet.sendComplete()
      expectFailure(3)

      sendRequest(4)
      val replacement = expectConnection()
      replacement.expectDecodedResponseHEADERSPairs(1).toMap should contain(":path" -> "/4")
      acceptSettings(replacement)
      expectOk(replacement, streamId = 1, id = 4)
      connections.expectNoMessage()

      input.sendComplete()
      replacement.fromNet.sendComplete()
      output.expectComplete()
    }
  }
}
