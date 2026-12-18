/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2020-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.engine.http2

import java.net.InetSocketAddress

import scala.concurrent.{ Await, Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.actor.ActorSystem
import pekko.event.Logging
import pekko.http.impl.engine.ws.ByteStringSinkProbe
import pekko.http.impl.util.{ ExampleHttpContexts, PekkoSpecWithMaterializer }
import pekko.http.scaladsl.{ ClientTransport, Http }
import pekko.http.scaladsl.model.{
  headers,
  AttributeKey,
  AttributeKeys,
  ContentTypes,
  HttpEntity,
  HttpHeader,
  HttpMethod,
  HttpMethods,
  HttpProtocols,
  HttpRequest,
  HttpResponse,
  RequestResponseAssociation,
  StatusCode,
  StatusCodes,
  Uri
}
import pekko.http.scaladsl.model.headers.HttpEncodings
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.http.scaladsl.settings.Http2ClientSettings
import pekko.http.scaladsl.settings.ServerSettings
import pekko.http.scaladsl.unmarshalling.Unmarshal
import pekko.stream.{ KillSwitches, StreamTcpException, UniqueKillSwitch }
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.scaladsl.StreamTestKit
import pekko.testkit.TestProbe
import pekko.util.ByteString

import org.scalatest.concurrent.ScalaFutures

class Http2PersistentClientTlsSpec extends Http2PersistentClientSpec(true) {
  "The managed HTTP/2 TLS connection" should {
    "mask the direct GOAWAY opt-in across TLS retirement and replacement" in StreamTestKit.assertAllStagesStopped {
      final class TransportObservation(
          val connection: Future[Http.OutgoingConnection],
          val terminated: Future[Done],
          val sendGoAwayOnGracefulClose: Boolean)

      val physicalConnections = TestProbe()
      val setup = new TestSetup(tls = true) {
        override def clientSettings: ClientConnectionSettings = {
          val original = super.clientSettings
          val transport = new ClientTransport {
            override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
                implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] =
              original.transport.connectTo(host, port, settings).watchTermination { (connection, terminated) =>
                physicalConnections.ref ! new TransportObservation(
                  connection, terminated, settings.http2Settings.sendGoAwayOnGracefulClose)
                connection
              }
          }
          val configured = original.withTransport(transport).withHttp2Settings(
            Http2ClientSettings("""
              pekko.http.client.http2.persistent-connection-max-age = 1s
              pekko.http.client.http2.persistent-connection-max-age-jitter = 0
            """).withSendGoAwayOnGracefulClose(true))
          configured.http2Settings.sendGoAwayOnGracefulClose shouldBe true
          configured
        }
      }

      def roundTrip(uri: String): (ServerRequest, TransportObservation) = {
        setup.client.sendRequest(HttpRequest(uri = uri))
        val transport = physicalConnections.expectMsgType[TransportObservation]
        val request = setup.server.expectRequest()
        request.clientPort shouldBe transport.connection.futureValue.localAddress.getPort
        setup.server.sendResponseFor(request, HttpResponse(StatusCodes.NoContent))
        val response = setup.client.responsesIn.expectNext()
        response.status shouldBe StatusCodes.NoContent
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        request -> transport
      }

      try {
        setup.client.responsesIn.request(2)
        val (first, firstTransport) = roundTrip("/first")
        firstTransport.sendGoAwayOnGracefulClose shouldBe false

        // Wait for the production transport to end before sending the next request.
        Await.result(firstTransport.terminated, 10.seconds) shouldBe Done

        val (second, secondTransport) = roundTrip("/second")
        second.clientPort should not be first.clientPort
        secondTransport.sendGoAwayOnGracefulClose shouldBe false
      } finally setup.shutdown()
    }
  }
}
class Http2PersistentClientPlaintextSpec extends Http2PersistentClientSpec(false)

abstract class Http2PersistentClientSpec(tls: Boolean) extends PekkoSpecWithMaterializer(
      """pekko.http.server.remote-address-attribute = on
     pekko.http.client.http2.log-frames = on
     pekko.http.client.http2.max-persistent-attempts = 5
     pekko.http.client.log-unencrypted-network-bytes = 100
     pekko.actor.serialize-messages = false
     pekko.http.server.http2.completion-timeout=100ms
     pekko.http.client.http2.completion-timeout=100ms
  """) with ScalaFutures {
  override def failOnSevereMessages: Boolean = true
  private val notSevere = Set("ChannelReadable", "WriteAck",
    // previous test case shutting stuff down race condition
    // https://github.com/akka/akka-http/issues/4244
    "Unexpected termination of TLS actor")
  override protected def isSevere(event: Logging.LogEvent): Boolean =
    event.level <= Logging.WarningLevel &&
    // fix for https://github.com/akka/akka-http/issues/3732 / https://github.com/akka/akka/issues/29330
    !notSevere.exists(cand => event.message.toString.contains(cand))

  case class RequestId(id: String) extends RequestResponseAssociation
  val requestIdAttr = AttributeKey[RequestId]("requestId")

  s"HTTP 2 managed persistent connection (tls = $tls)" should {
    "establish a connection on first request and support simple round-trips".inAssertAllStagesStopped(
      new TestSetup(tls) {
        client.sendRequest(
          HttpRequest(
            method = HttpMethods.POST,
            entity = "ping",
            headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil)
            .addAttribute(requestIdAttr, RequestId("request-1")))
        // need some demand on response side, otherwise, no requests will be pulled in
        client.responsesIn.request(1)

        val serverRequest = server.expectRequest()
        serverRequest.request.attribute(Http2.streamId) should not be empty
        serverRequest.request.method shouldBe HttpMethods.POST
        serverRequest.request.header[headers.`Accept-Encoding`] should not be empty
        serverRequest.entityAsString shouldBe "ping"

        // now respond
        server.sendResponseFor(serverRequest, HttpResponse(entity = "pong"))

        val response = client.expectResponse()
        Unmarshal(response.entity).to[String].futureValue shouldBe "pong"
        response.attribute(requestIdAttr).get.id shouldBe "request-1"
      })

    "retire an aged connection after in-flight requests complete".inAssertAllStagesStopped(new TestSetup(tls) {
      override def clientSettings: ClientConnectionSettings =
        super.clientSettings.withHttp2Settings(Http2ClientSettings(
          """
            pekko.http.client.http2.persistent-connection-max-age = 500ms
            pekko.http.client.http2.persistent-connection-max-age-jitter = 0
            pekko.http.client.http2.completion-timeout = 2s
          """))

      client.responsesIn.request(2)
      client.sendRequest(HttpRequest(uri = "/first").addAttribute(requestIdAttr, RequestId("request-1")))

      val first = server.expectRequest()
      val firstClientPort = first.clientPort
      killProbe.expectMsgType[UniqueKillSwitch]

      // Let the configured age elapse while the first request is still in flight. Use a wide margin so this
      // remains stable on slow CI workers.
      server.expectNoRequest(1500.millis)

      client.sendRequest(HttpRequest(uri = "/second").addAttribute(requestIdAttr, RequestId("request-2")))
      // Closing the request source with a buffered request must not drop that request during retirement.
      client.requestsOut.sendComplete()
      // A request arriving after retirement starts must wait for the current in-flight request.
      server.expectNoRequest(300.millis)

      server.sendResponseFor(first, HttpResponse(entity = "first-response"))
      val firstResponse = client.expectResponse()
      Unmarshal(firstResponse.entity).to[String].futureValue shouldBe "first-response"
      firstResponse.attribute(requestIdAttr).get.id shouldBe "request-1"

      val second = server.expectRequest()
      second.clientPort should not be firstClientPort
      server.sendResponseFor(second, HttpResponse(entity = "second-response"))

      val secondResponse = client.expectResponse()
      Unmarshal(secondResponse.entity).to[String].futureValue shouldBe "second-response"
      secondResponse.attribute(requestIdAttr).get.id shouldBe "request-2"
    })

    "retire an idle aged connection and reconnect lazily for the next request".inAssertAllStagesStopped(
      new TestSetup(tls) {
        override def clientSettings: ClientConnectionSettings =
          super.clientSettings.withHttp2Settings(Http2ClientSettings(
            """
              pekko.http.client.http2.persistent-connection-max-age = 500ms
              pekko.http.client.http2.persistent-connection-max-age-jitter = 0
            """))

        client.responsesIn.request(2)
        client.sendRequest(HttpRequest(uri = "/first"))
        val first = server.expectRequest()
        val firstClientPort = first.clientPort
        server.sendResponseFor(first, HttpResponse())
        client.expectResponse()

        // Allow the idle connection to reach its configured age with a generous scheduling margin.
        server.expectNoRequest(1500.millis)

        client.sendRequest(HttpRequest(uri = "/second"))
        val second = server.expectRequest()
        second.clientPort should not be firstClientPort
        server.sendResponseFor(second, HttpResponse())
        client.expectResponse()
        client.requestsOut.sendComplete()
      })

    def reconnectionTests(withBackoff: Boolean): Unit = {
      val changeSettings: Http2ClientSettings => Http2ClientSettings =
        if (withBackoff) s => s.withBaseConnectionBackoff(300.millis).withMaxConnectionBackoff(800.millis)
        else s => s.withBaseConnectionBackoff(Duration.Zero)

      s"transparently reconnect when connection is closed (with backoff: ${withBackoff})" should {
        "when no requests are running".inAssertAllStagesStopped(new TestSetup(tls) {
          override def clientSettings: ClientConnectionSettings = super.clientSettings.mapHttp2Settings(changeSettings)
          client.sendRequest(
            HttpRequest(
              method = HttpMethods.POST,
              uri = "/ping1",
              entity = "ping",
              headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil)
              .addAttribute(requestIdAttr, RequestId("request-1")))
          // need some demand on response side, otherwise, no requests will be pulled in
          client.responsesIn.request(1)

          val serverRequest = server.expectRequest()
          serverRequest.request.attribute(Http2.streamId) should not be empty
          serverRequest.request.method shouldBe HttpMethods.POST
          serverRequest.request.header[headers.`Accept-Encoding`] should not be empty
          serverRequest.entityAsString shouldBe "ping"
          val clientPort = serverRequest.clientPort

          // now respond
          server.sendResponseFor(serverRequest, HttpResponse(entity = "pong"))

          val response = client.expectResponse()
          Unmarshal(response.entity).to[String].futureValue shouldBe "pong"
          response.attribute(requestIdAttr).get.id shouldBe "request-1"

          // now kill connection from outside
          killConnection()

          // wait a bit to avoid race condition
          Thread.sleep(100)

          // requests should now be handled on new connection
          client.sendRequest(
            HttpRequest(
              method = HttpMethods.POST,
              uri = "/ping2",
              entity = "ping2",
              headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil)
              .addAttribute(requestIdAttr, RequestId("request-2")))
          client.responsesIn.request(1)

          val serverRequest2 = server.expectRequest()
          serverRequest2.entityAsString shouldBe "ping2"
          // request should have come in through another connection
          serverRequest2.clientPort should not be clientPort

          client.requestsOut.sendComplete()
          server.sendResponseFor(serverRequest2, HttpResponse(entity = "pong2"))
          val clientResponse2 = client.expectResponse()
          Unmarshal(clientResponse2.entity).to[String].futureValue shouldBe "pong2"
        })

        "when some requests are waiting for a response".inAssertAllStagesStopped(new TestSetup(tls) {
          override def clientSettings: ClientConnectionSettings = super.clientSettings.mapHttp2Settings(changeSettings)
          client.sendRequest(
            HttpRequest(
              method = HttpMethods.POST,
              uri = "/ping1",
              entity = "ping",
              headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil)
              .addAttribute(requestIdAttr, RequestId("request-1")))
          client.responsesIn.request(1)

          val serverRequest = server.expectRequest()
          val clientPort = serverRequest.clientPort

          client.sendRequest(
            HttpRequest(
              method = HttpMethods.POST,
              uri = "/ping2",
              entity = "ping2",
              headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil)
              .addAttribute(requestIdAttr, RequestId("request-2")))
          client.responsesIn.request(1)

          server.expectRequest()

          // now kill connection from outside. This will make some demux stages to start a
          // timeout trigger and eventually complete
          killConnection()

          // check that ongoing requests are properly dealt with
          val response = client.expectResponse()
          response.status shouldBe StatusCodes.BadGateway
          response.attribute(requestIdAttr).get.id shouldBe "request-1"
          Unmarshal(response.entity).to[
            String].futureValue shouldBe "The server closed the connection before delivering a response."

          val response2 = client.expectResponse()
          response2.status shouldBe StatusCodes.BadGateway
          response2.attribute(requestIdAttr).get.id shouldBe "request-2"
          Unmarshal(response2.entity).to[
            String].futureValue shouldBe "The server closed the connection before delivering a response."

          Thread.sleep(100)

          client.sendRequest(
            HttpRequest(
              method = HttpMethods.POST,
              entity = "ping2",
              headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil)
              .addAttribute(requestIdAttr, RequestId("request-2")))
          client.responsesIn.request(1)

          val serverRequest2 = server.expectRequest()
          serverRequest2.entityAsString shouldBe "ping2"
          // request should have come in through another connection
          serverRequest2.clientPort should not be clientPort
        })
        "when the first connection fails to materialize".inAssertAllStagesStopped(new TestSetup(tls) {
          var first = true
          override def clientSettings: ClientConnectionSettings =
            super.clientSettings.withTransport(ClientTransport.withCustomResolver((host, port) => {
              if (first) {
                first = false
                // First request returns an address where we are not listening
                Future.successful(new InetSocketAddress("example.invalid", 80))
              } else
                Future.successful(server.binding.localAddress)
            })).mapHttp2Settings(changeSettings)

          client.sendRequest(
            HttpRequest(
              method = HttpMethods.POST,
              entity = "ping",
              headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil)
              .addAttribute(requestIdAttr, RequestId("request-1")))
          // need some demand on response side, otherwise, no requests will be pulled in
          client.responsesIn.request(1)
          client.requestsOut.ensureSubscription()

          val serverRequest = server.expectRequest()
          serverRequest.request.attribute(Http2.streamId) should not be empty
          serverRequest.request.method shouldBe HttpMethods.POST
          serverRequest.request.header[headers.`Accept-Encoding`] should not be empty
          serverRequest.entityAsString shouldBe "ping"

          // now respond
          server.sendResponseFor(serverRequest, HttpResponse(entity = "pong"))

          val response = client.expectResponse()
          Unmarshal(response.entity).to[String].futureValue shouldBe "pong"
          response.attribute(requestIdAttr).get.id shouldBe "request-1"
        })
      }

      s"eventually fail (with backoff: ${withBackoff})" should {
        "when connecting keeps failing".inAssertAllStagesStopped(new TestSetup(tls) {
          override def clientSettings = super.clientSettings
            .withTransport(ClientTransport.withCustomResolver((_, _) => {
              Future.successful(new InetSocketAddress("example.invalid", 80))
            })).mapHttp2Settings(changeSettings)

          client.sendRequest(
            HttpRequest(
              method = HttpMethods.POST,
              entity = "ping",
              headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil)
              .addAttribute(requestIdAttr, RequestId("request-1")))
          // need some demand on response side, otherwise, no requests will be pulled in
          client.responsesIn.request(1)

          def expectFailedResponse(max: FiniteDuration): Unit = {
            val response: HttpResponse = client.responsesIn.expectNext(max)
            response.attribute(requestIdAttr) should be(Some(RequestId("request-1")))
            response.status should be(StatusCodes.ServiceUnavailable)
          }

          if (withBackoff) {
            // not immediate when using backoff, 4 retries before failing, backoff is 300-800ms (so at least 1.2s)
            client.responsesIn.expectNoMessage(clientSettings.http2Settings.baseConnectionBackoff * 4)
            // total max backoff for 4 tries with the random factor could worst case be
            // 600 + 800 + 800 + 800 - those 1200 ms = 1800 ms, plus the time for the failing connection attempts
            expectFailedResponse(3.seconds)
          } else {
            expectFailedResponse(remainingOrDefault)
          }
          // failed response then failed stream
          client.responsesIn.expectError()
          client.requestsOut.expectCancellation()

        })
      }

    }

    reconnectionTests(false)
    reconnectionTests(true)

    "not hammer the service with reconnects when backoff is enabled" in new TestSetup(tls) {
      val probe = TestProbe()
      override def clientSettings: ClientConnectionSettings =
        super.clientSettings.withTransport(ClientTransport.withCustomResolver { (_, _) =>
          probe.ref ! "saw-reconnect"
          Future.successful(new InetSocketAddress("example.invalid", 80))
        }).mapHttp2Settings(_.withBaseConnectionBackoff(300.millis)
          .withMaxConnectionBackoff(1500.millis)
          .withMaxPersistentAttempts(4))

      client.sendRequest(HttpRequest(method = HttpMethods.POST, uri = "/ping1", entity = "ping")
        .addAttribute(requestIdAttr, RequestId("request-1")))

      // need some demand on response side, otherwise, no requests will be pulled in
      client.responsesIn.request(1)

      // first try is immediate
      probe.expectMsg("saw-reconnect")
      probe.expectNoMessage(250.millis) // 300 ms - 600 ms (using slightly lower values than expected to have some slack when expectation is run a little late)
      probe.expectMsg("saw-reconnect")
      probe.expectNoMessage(550.millis) // 600 ms - 1200 ms
      probe.expectMsg("saw-reconnect")
      probe.expectNoMessage(700.millis) // 750 ms - 1500 ms // (capped at 750ms (half of 1500 ms) - 1500ms)
      probe.expectMsg("saw-reconnect")

      // max 4 attempts, giving up after that
      val error = client.responsesIn.expectNext() // error response
      error.status should ===(StatusCodes.ServiceUnavailable)
      client.responsesIn.expectError()
      client.requestsOut.expectCancellation()
    }

    "not leak any stages if completed" should {
      "when waiting for a response".inAssertAllStagesStopped(new TestSetup(tls) {
        client.sendRequest(
          HttpRequest(
            method = HttpMethods.POST,
            uri = "/ping1",
            entity = "ping",
            headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil)
            .addAttribute(requestIdAttr, RequestId("ping")))
        client.responsesIn.request(1)

        server.expectRequest()

        client.requestsOut.sendComplete()
        // await for all demux stages to timeout and complete (see completion-timeout on settings)
        Thread.sleep(150)
      })
    }
  }

  case class ServerRequest(request: HttpRequest, promise: Promise[HttpResponse]) {
    lazy val entityAsString = Unmarshal(request.entity).to[String].futureValue

    def sendResponse(response: HttpResponse): Unit =
      promise.success(response.addAttribute(Http2.streamId, request.attribute(Http2.streamId).get))

    def sendResponseWithEntityStream(
        status: StatusCode = StatusCodes.OK,
        headers: Seq[HttpHeader] = Nil): TestPublisher.Probe[ByteString] = {
      val probe = TestPublisher.probe[ByteString]()
      sendResponse(HttpResponse(status, headers,
        HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(probe))))
      probe
    }

    def expectRequestEntityStream(): ByteStringSinkProbe = {
      val probe = ByteStringSinkProbe()
      request.entity.dataBytes.runWith(probe.sink)
      probe
    }

    /** Port of tcp connection as determined by remote-address attribute */
    def clientPort: Int = request.attribute(AttributeKeys.remoteAddress).get.getPort
  }

  class TestSetup(tls: Boolean) {
    def serverSettings: ServerSettings = ServerSettings(system)
    def clientSettings: ClientConnectionSettings =
      ClientConnectionSettings(system).withTransport(new ClientTransport {
        override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
            implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] = {
          Flow.fromGraph(KillSwitches.single[ByteString])
            .mapMaterializedValue { killer =>
              killProbe.ref ! killer
            }
            .viaMat(ClientTransport.TCP.connectTo(server.binding.localAddress.getHostString,
              server.binding.localAddress.getPort, settings)(system))(Keep.right)
        }
      })

    val killProbe = TestProbe()
    def killConnection(): Unit =
      killProbe.expectMsgType[UniqueKillSwitch].abort(new StreamTcpException("connection was killed"))

    object server {
      private lazy val requestProbe = TestProbe()
      private lazy val handler: HttpRequest => Future[HttpResponse] = { req =>
        val p = Promise[HttpResponse]()
        requestProbe.ref ! ServerRequest(req, p)
        p.future
      }
      lazy val binding = {
        val builder = Http().newServerAt("localhost", 0)
          .withSettings(serverSettings)

        (if (tls)
           builder.enableHttps(ExampleHttpContexts.exampleServerContext)
         else builder).bind(handler).futureValue
      }

      def expectRequest(): ServerRequest = requestProbe.expectMsgType[ServerRequest]
      def expectNoRequest(duration: FiniteDuration): Unit = requestProbe.expectNoMessage(duration)
      def sendResponseFor(request: ServerRequest, response: HttpResponse): Unit =
        request.sendResponse(response)
    }
    object client {

      lazy val clientFlow = {
        val builder = Http().connectionTo("pekko.example.org")
          .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)
          .withClientConnectionSettings(clientSettings)

        if (tls) builder.managedPersistentHttp2()
        else builder.managedPersistentHttp2WithPriorKnowledge()
      }

      lazy val requestsOut = TestPublisher.probe[HttpRequest]()
      lazy val responsesIn = TestSubscriber.probe[HttpResponse]()
      Source.fromPublisher(requestsOut)
        .via(clientFlow)
        .runWith(Sink.fromSubscriber(responsesIn))

      def sendRequestWithEntityStream(
          requestId: String,
          method: HttpMethod = HttpMethods.POST,
          uri: Uri = Uri./,
          headers: Seq[HttpHeader] = Nil): TestPublisher.Probe[ByteString] = {
        val probe = TestPublisher.probe[ByteString]()
        sendRequest(
          HttpRequest(method, uri, headers,
            HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(probe)))
            .addAttribute(requestIdAttr, RequestId(requestId)))
        probe
      }
      def sendRequest(request: HttpRequest = HttpRequest()): Unit = requestsOut.sendNext(request)
      def expectResponse(): HttpResponse = responsesIn.requestNext()
      def expectResponseWithStream(): (HttpResponse, ByteStringSinkProbe) = {
        val res = expectResponse()
        val probe = ByteStringSinkProbe()
        res.entity.dataBytes.runWith(probe.sink)
        res -> probe
      }
    }

    def shutdown(): Unit = {
      client.requestsOut.sendComplete()
      // persistent connection should propagate close signal eventually

      server.binding.terminate(100.millis).futureValue
    }
  }

  implicit class InWithStoppedStages(name: String) {
    def inAssertAllStagesStopped(runTest: => TestSetup) =
      name in StreamTestKit.assertAllStagesStopped {
        val setup = runTest
        setup.shutdown()
        // and then assert that all stages, substreams in particular, are stopped
      }
  }
}

class Http2PersistentInterimSpec extends PekkoSpecWithMaterializer with ScalaFutures {
  import pekko.http.impl.engine.http2.client.PersistentConnection
  import pekko.http.scaladsl.model.headers.RawHeader

  case class RequestId(id: Int) extends RequestResponseAssociation
  val requestId = AttributeKey[RequestId]("interim-request-id")
  implicit val executionContext: scala.concurrent.ExecutionContext = system.dispatcher

  "A managed HTTP/2 connection" should {
    "retain request associations across ordinary interim statuses" in StreamTestKit.assertAllStagesStopped {
      class Network extends Http2FrameHpackSupport {
        val fromNet = TestPublisher.probe[ByteString]()
        val frameProbeDelegate = Http2FrameProbe()
        def sendBytes(bytes: ByteString): Unit = fromNet.sendNext(bytes)
      }
      val settings = ClientConnectionSettings(system)
      val address = new InetSocketAddress("localhost", 12345)
      val connections = TestProbe()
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
      input.sendNext(HttpRequest(uri = "https://example.com/one").addAttribute(requestId, RequestId(1)))
      val network = connections.expectMsgType[Network]
      try {
        network.expectBytes(Http2Protocol.ClientConnectionPreface)
        network.expectSETTINGS()
        network.expectDecodedResponseHEADERSPairs(1)
        network.sendFrame(FrameEvent.SettingsFrame(Nil))
        network.expectSettingsAck()
        input.sendNext(HttpRequest(uri = "https://example.com/two").addAttribute(requestId, RequestId(2)))
        network.expectDecodedResponseHEADERSPairs(3)
        network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "103")))
        network.sendHEADERS(3, endStream = false, Seq(RawHeader(":status", "102")))
        network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "103")))
        network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "201")))
        network.sendHEADERS(1, endStream = true, Seq(RawHeader(":status", "200")))
        val second = output.expectNext()
        second.status shouldBe StatusCodes.Created
        second.attribute(requestId) shouldBe Some(RequestId(2))
        val first = output.expectNext()
        first.status shouldBe StatusCodes.OK
        first.attribute(requestId) shouldBe Some(RequestId(1))
        input.sendComplete()
        output.expectComplete()
      } finally {
        output.cancel()
        network.fromNet.sendComplete()
        network.frameProbeDelegate.plainDataProbe.cancel()
      }
    }
  }
}

class Http2OptionsDefaultClientSpec
    extends Http2OptionsClientSpec("", "/", overrideEnabled = true, expectedOverridePath = "*")
class Http2OptionsOptInClientSpec extends Http2OptionsClientSpec(
      "pekko.http.client.http2.send-asterisk-options = on",
      "*",
      overrideEnabled = false,
      expectedOverridePath = "/")

abstract class Http2OptionsClientSpec(
    configOverrides: String,
    expectedPath: String,
    overrideEnabled: Boolean,
    expectedOverridePath: String)
    extends PekkoSpecWithMaterializer(configOverrides) {

  "The HTTP/2 client" should {
    val cases: Seq[(Option[Boolean], String)] = Seq(None -> expectedPath, Some(overrideEnabled) -> expectedOverridePath)
    for {
      managed <- Seq(false, true)
      (connectionOverride, wirePath) <- cases
    } {
      val mode = if (managed) "managed" else "direct"
      val source = if (connectionOverride.isDefined) "connection-specific" else "configured"

      s"send the $source OPTIONS target over a $mode connection" in StreamTestKit.assertAllStagesStopped {
        class Peer extends Http2FrameHpackSupport {
          val fromNet = TestPublisher.probe[ByteString]()
          val frameProbeDelegate = Http2FrameProbe()
          def sendBytes(bytes: ByteString): Unit = fromNet.sendNext(bytes)
        }
        val peer = new Peer
        val transport = new ClientTransport {
          override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
              implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] = {
            val address = InetSocketAddress.createUnresolved(host, port)
            Flow.fromSinkAndSource(peer.sink, Source.fromPublisher(peer.fromNet))
              .mapMaterializedValue(_ => Future.successful(Http.OutgoingConnection(address, address)))
          }
        }
        val defaults = ClientConnectionSettings(system).withTransport(transport)
        val settings = connectionOverride.fold(defaults) { enabled =>
          defaults.withHttp2Settings(defaults.http2Settings.withSendAsteriskOptions(enabled))
        }
        val client = Http().connectionTo("example.test").withClientConnectionSettings(settings)
        val flow =
          if (managed) client.managedPersistentHttp2WithPriorKnowledge()
          else client.http2WithPriorKnowledge()
        val requests = TestPublisher.probe[HttpRequest]()
        val responses = TestSubscriber.probe[HttpResponse]()
        Source.fromPublisher(requests).via(flow).runWith(Sink.fromSubscriber(responses))

        try {
          responses.request(1)
          requests.sendNext(HttpRequest(method = HttpMethods.OPTIONS, uri = "http://example.test"))
          peer.expectBytes(Http2Protocol.ClientConnectionPreface)
          peer.expectSETTINGS()
          peer.expectDecodedResponseHEADERSPairs(1).filter(_._1.startsWith(":")) should contain theSameElementsAs Seq(
            ":method" -> "OPTIONS",
            ":scheme" -> "http",
            ":authority" -> "example.test",
            ":path" -> wirePath)
          peer.sendFrame(FrameEvent.SettingsFrame(Nil))
          peer.expectSettingsAck()
          peer.sendFrame(FrameEvent.SettingsAckFrame(Nil))
          peer.sendHEADERS(1, endStream = true, Seq(headers.RawHeader(":status", "204")))
          responses.expectNext().status shouldBe StatusCodes.NoContent
          requests.sendComplete()
          responses.expectComplete()
        } finally {
          responses.cancel()
          peer.fromNet.sendComplete()
          peer.frameProbeDelegate.plainDataProbe.cancel()
        }
      }
    }
  }
}

class Http2PersistentGoAwaySpec extends PekkoSpecWithMaterializer with ScalaFutures {
  private class Network extends Http2FrameHpackSupport {
    val fromNet = TestPublisher.probe[ByteString]()
    val frameProbeDelegate = Http2FrameProbe()
    def sendBytes(bytes: ByteString): Unit = fromNet.sendNext(bytes)
  }

  "A managed HTTP/2 connection" should {
    "not send client GOAWAY when the application cancels the response stream" in StreamTestKit.assertAllStagesStopped {
      val network = new Network
      val effectiveGoAway = Promise[Boolean]()
      val address = new InetSocketAddress("127.0.0.1", 12345)
      val transport = new ClientTransport {
        override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
            implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] =
          Flow.fromSinkAndSource(network.sink, Source.fromPublisher(network.fromNet))
            .mapMaterializedValue { _ =>
              effectiveGoAway.success(settings.http2Settings.sendGoAwayOnGracefulClose)
              Future.successful(Http.OutgoingConnection(address, address))
            }
      }
      val settings = ClientConnectionSettings(system)
        .mapHttp2Settings(_.withSendGoAwayOnGracefulClose(true))
        .withTransport(transport)
      val input = TestPublisher.probe[HttpRequest]()
      val output = TestSubscriber.probe[HttpResponse]()
      Source.fromPublisher(input)
        .via(Http().connectionTo("example.com").withClientConnectionSettings(
          settings).managedPersistentHttp2WithPriorKnowledge())
        .runWith(Sink.fromSubscriber(output))

      try {
        output.request(1)
        input.sendNext(HttpRequest(uri = "http://example.com/summary"))
        network.expectBytes(Http2Protocol.ClientConnectionPreface)
        network.expectSETTINGS()
        network.expectDecodedResponseHEADERSPairs(1)
        network.sendFrame(FrameEvent.SettingsFrame(Nil))
        network.expectSettingsAck()
        network.sendHEADERS(1, endStream = true, Seq(headers.RawHeader(":status", "204")))
        val response = output.expectNext()
        response.status shouldBe StatusCodes.NoContent
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`

        network.plainDataProbe.request(1)
        output.cancel()
        input.expectCancellation()
        network.expectComplete()
        // The cancellation can race with graceful source completion; verify the managed connection
        // also disables the direct-connection setting rather than relying on that ordering.
        effectiveGoAway.future.futureValue shouldBe false
      } finally {
        output.cancel()
        network.fromNet.sendComplete()
        network.plainDataProbe.cancel()
      }
    }

    "not send GOAWAY when retiring a managed connection after persistent-connection-max-age" in
    StreamTestKit.assertAllStagesStopped {
      val firstNet = new Network
      val secondNet = new Network
      val connections = new java.util.concurrent.atomic.AtomicInteger(0)
      val transport = new ClientTransport {
        override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
            implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] = {
          val address = new InetSocketAddress("127.0.0.1", port)
          Flow.fromMaterializer { (_, _) =>
            val net = if (connections.getAndIncrement() == 0) firstNet else secondNet
            Flow.fromSinkAndSource(net.sink, Source.fromPublisher(net.fromNet))
          }.mapMaterializedValue(_ => Future.successful(Http.OutgoingConnection(address, address)))
        }
      }
      val settings = ClientConnectionSettings(system)
        .mapHttp2Settings(_
          .withSendGoAwayOnGracefulClose(true)
          .withPersistentConnectionMaxAge(150.millis))
        .withTransport(transport)
      val input = TestPublisher.probe[HttpRequest]()
      val output = TestSubscriber.probe[HttpResponse]()
      Source.fromPublisher(input)
        .via(Http().connectionTo("example.com").withClientConnectionSettings(
          settings).managedPersistentHttp2WithPriorKnowledge())
        .runWith(Sink.fromSubscriber(output))

      try {
        output.request(2)
        input.sendNext(HttpRequest(uri = "http://example.com/first"))
        firstNet.expectBytes(Http2Protocol.ClientConnectionPreface)
        firstNet.expectSETTINGS()
        firstNet.expectDecodedResponseHEADERSPairs(1)
        firstNet.sendFrame(FrameEvent.SettingsFrame(Nil))
        firstNet.expectSettingsAck()
        firstNet.sendHEADERS(1, endStream = true, Seq(headers.RawHeader(":status", "204")))
        output.expectNext().status shouldBe StatusCodes.NoContent

        Thread.sleep(220)
        firstNet.plainDataProbe.request(1)
        input.sendNext(HttpRequest(uri = "http://example.com/second"))
        // First connection retires on max-age with EOF only (no GOAWAY frame).
        firstNet.expectComplete()

        secondNet.expectBytes(Http2Protocol.ClientConnectionPreface)
        secondNet.expectSETTINGS()
        secondNet.expectDecodedResponseHEADERSPairs(1)
        secondNet.sendFrame(FrameEvent.SettingsFrame(Nil))
        secondNet.expectSettingsAck()
        secondNet.sendHEADERS(1, endStream = true, Seq(headers.RawHeader(":status", "204")))
        output.expectNext().status shouldBe StatusCodes.NoContent
      } finally {
        output.cancel()
        firstNet.fromNet.sendComplete()
        firstNet.plainDataProbe.cancel()
        secondNet.fromNet.sendComplete()
        secondNet.plainDataProbe.cancel()
      }
    }
  }
}
