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

import java.util.concurrent.atomic.{ AtomicBoolean, AtomicReference }

import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.actor.ActorSystem
import pekko.http.impl.engine.http2.FrameEvent.{ GoAwayFrame, HeadersFrame, PingFrame, RstStreamFrame }
import pekko.http.impl.engine.http2.Http2Protocol.ErrorCode
import pekko.http.impl.engine.http2.framing.Http2FrameParsing
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.{ ClientTransport, Http }
import pekko.http.scaladsl.model.{ HttpRequest, HttpResponse, StatusCode, StatusCodes }
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ServerSettings }
import pekko.http.scaladsl.unmarshalling.Unmarshal
import pekko.stream.OverflowStrategy
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.testkit.TestProbe
import pekko.util.ByteString

import org.scalatest.concurrent.ScalaFutures

/** A managed client and `graceful-shutdown-advisory-timeout` on the server, connected over TCP. */
class Http2TwoPhaseShutdownSpec extends PekkoSpecWithMaterializer with ScalaFutures {

  "A managed HTTP/2 client of a server with two-phase shutdown" should {
    "get the response to a request in transit and send the next request to another server" in
    rollingRestart(advisoryTimeout = 30.seconds) { setup =>
      import setup._

      send("/first")
      val first = oldServer.expectRequest("/first")

      holdClientBytes()
      send("/in-transit")
      expectHeadersFromClient(streamId = 3)

      val terminated = oldServer.binding.terminate(1.minute)
      expectGoAwayFromServer() shouldBe Int.MaxValue
      // The client answers the PING only after it has handled the GOAWAY that precedes it.
      expectPingAckFromClient()
      send("/next")

      releaseClientBytes()
      val inTransit = oldServer.expectRequest("/in-transit")
      expectGoAwayFromServer() shouldBe 3

      first.success(HttpResponse(entity = "first response"))
      expectResponse(StatusCodes.OK, "first response")
      inTransit.success(HttpResponse(entity = "response in transit"))
      expectResponse(StatusCodes.OK, "response in transit")

      newServer.expectRequest("/next").success(HttpResponse(entity = "next response"))
      expectResponse(StatusCodes.OK, "next response")
      terminated.futureValue
      oldServer.requests.expectNoMessage(100.millis)
    }

    "fail only the request in transit when the final GOAWAY excludes it" in
    rollingRestart(advisoryTimeout = 200.millis) { setup =>
      import setup._

      send("/first")
      val first = oldServer.expectRequest("/first")

      holdClientBytes()
      send("/in-transit")
      expectHeadersFromClient(streamId = 3)

      // Neither the request nor the PING acknowledgment reaches the server before the advisory times out.
      val terminated = oldServer.binding.terminate(1.minute)
      expectGoAwayFromServer() shouldBe Int.MaxValue
      expectGoAwayFromServer() shouldBe 1
      releaseClientBytes()
      expectRefusedStreamFromServer(streamId = 3)

      first.success(HttpResponse(entity = "first response"))
      expectResponse(StatusCodes.OK, "first response")
      expectResponse(StatusCodes.BadGateway, "The server closed the connection before delivering a response.")

      send("/next")
      newServer.expectRequest("/next").success(HttpResponse(entity = "next response"))
      expectResponse(StatusCodes.OK, "next response")
      terminated.futureValue
      oldServer.requests.expectNoMessage(100.millis)
    }
  }

  private class Server(advisoryTimeout: FiniteDuration) {
    val requests = TestProbe()
    val binding: Http.ServerBinding =
      Http().newServerAt("127.0.0.1", 0)
        .withSettings(ServerSettings(system)
          .withEnableHttp2(true)
          .mapHttp2Settings(_.withGracefulShutdownAdvisoryTimeout(advisoryTimeout)))
        .bind { request =>
          val response = Promise[HttpResponse]()
          requests.ref ! (request.uri.path.toString -> response)
          response.future
        }
        .futureValue

    def expectRequest(path: String): Promise[HttpResponse] = {
      val (receivedPath, response) = requests.expectMsgType[(String, Promise[HttpResponse])]
      receivedPath shouldBe path
      response
    }
  }

  private def rollingRestart(advisoryTimeout: FiniteDuration)(test: RollingRestart => Unit): Unit =
    assertAllStagesStopped {
      val setup = new RollingRestart(advisoryTimeout)
      try {
        test(setup)
        setup.requests.sendComplete()
        setup.responses.expectComplete()
        setup.newServer.binding.terminate(1.second).futureValue
      } finally setup.responses.cancel()
    }

  /** The client connects to `oldServer` first, over a transport that is observed and can be stopped, then to `newServer`. */
  private class RollingRestart(advisoryTimeout: FiniteDuration) {
    val oldServer = new Server(advisoryTimeout)
    val newServer = new Server(advisoryTimeout)
    val requests = TestPublisher.probe[HttpRequest]()
    val responses = TestSubscriber.probe[HttpResponse]()

    private val framesFromClient = TestProbe()
    private val framesFromServer = TestProbe()
    private val clientBytesReleased = new AtomicReference(Promise.successful[Done](Done))

    private val transport = new ClientTransport {
      private val firstConnection = new AtomicBoolean(true)

      override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
          implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] = {
        def tcp(server: Server) = {
          val address = server.binding.localAddress
          ClientTransport.TCP.connectTo(address.getHostString, address.getPort, settings)
        }
        // `connectTo` is called once per client, the flow is materialized once per connection.
        Flow.fromMaterializer { (_, _) =>
          if (firstConnection.compareAndSet(true, false))
            observe(framesFromClient, shouldReadPreface = true)
              .buffer(16, OverflowStrategy.backpressure)
              .mapAsync(1)(bytes => clientBytesReleased.get.future.map(_ => bytes)(ExecutionContext.parasitic))
              .viaMat(tcp(oldServer))(Keep.right)
              .via(observe(framesFromServer, shouldReadPreface = false))
          else tcp(newServer)
        }.mapMaterializedValue(_.flatten)
      }

      private def observe(probe: TestProbe, shouldReadPreface: Boolean): Flow[ByteString, ByteString, Any] =
        Flow[ByteString].alsoTo(
          Flow[ByteString].via(new Http2FrameParsing(shouldReadPreface, system.log)).to(Sink.foreach(probe.ref ! _)))
    }

    Source.fromPublisher(requests)
      .via(Http().connectionTo("example.test")
        .withClientConnectionSettings(ClientConnectionSettings(system).withTransport(transport))
        .managedPersistentHttp2WithPriorKnowledge())
      .runWith(Sink.fromSubscriber(responses))
    responses.request(10)

    def send(path: String): Unit = requests.sendNext(HttpRequest(uri = path))

    def expectResponse(status: StatusCode, body: String): Unit = {
      val response = responses.expectNext()
      response.status shouldBe status
      Unmarshal(response.entity).to[String].futureValue shouldBe body
    }

    def holdClientBytes(): Unit = clientBytesReleased.set(Promise[Done]())
    def releaseClientBytes(): Unit = clientBytesReleased.get.success(Done)

    def expectHeadersFromClient(streamId: Int): Unit =
      framesFromClient.fishForSpecificMessage() { case HeadersFrame(`streamId`, _, _, _, _) => () }
    def expectPingAckFromClient(): Unit =
      framesFromClient.fishForSpecificMessage() { case PingFrame(true, _) => () }
    def expectGoAwayFromServer(): Int =
      framesFromServer.fishForSpecificMessage() { case GoAwayFrame(lastStreamId, ErrorCode.NO_ERROR, _) =>
        lastStreamId
      }
    def expectRefusedStreamFromServer(streamId: Int): Unit =
      framesFromServer.fishForSpecificMessage() { case RstStreamFrame(`streamId`, ErrorCode.REFUSED_STREAM) => () }
  }
}
