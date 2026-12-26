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

import scala.concurrent.{ Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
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
  EarlyHints,
  EarlyHintsObserver,
  HttpEntity,
  HttpHeader,
  HttpMethod,
  HttpMethods,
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

class Http2PersistentClientTlsSpec extends Http2PersistentClientSpec(true)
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
    // the delayed ack write of a coalesced write can reach a TCP connection actor that is already stopping
    "WriteDelayAck",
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

    "complete an admitted Early Hints observer when the managed connection fails" in
    StreamTestKit.assertAllStagesStopped {
      val setup = new TestSetup(tls)
      val hints = TestSubscriber.probe[EarlyHints]()
      val observer = EarlyHintsObserver.source(1).toMat(Sink.fromSubscriber(hints))(Keep.left).run()
      try {
        val id = RequestId("observed")
        hints.request(1)
        setup.client.responsesIn.request(1)
        setup.client.sendRequest(HttpRequest(uri = "/observed")
          .addAttribute(requestIdAttr, id)
          .addAttribute(EarlyHintsObserver.attributeKey, observer))

        // The real HTTP/2 server received the request, but has not sent a final response.
        val admitted = setup.server.expectRequest().request
        admitted.uri.path.toString shouldBe "/observed"
        admitted.attribute(Http2.streamId) should not be empty
        setup.killConnection()

        val response = setup.client.responsesIn.expectNext()
        response.status shouldBe StatusCodes.BadGateway
        response.attribute(requestIdAttr) shouldBe Some(id)
        response.attribute(EarlyHintsObserver.attributeKey) shouldBe None
        val body = Unmarshal(response.entity).to[String].futureValue
        body shouldBe "The server closed the connection before delivering a response."
        hints.expectComplete()
      } finally {
        hints.cancel()
        setup.shutdown()
      }
    }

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
    "retain request associations across ordinary interim statuses" in checkInterimResponses(observeHints = false)
    "notify the opted-in request before final HTTP/2 responses" in checkInterimResponses(observeHints = true)
    "complete the observer when managed connection attempts are exhausted before dispatch" in
    StreamTestKit.assertAllStagesStopped {
      val hints = TestSubscriber.probe[EarlyHints]()
      val observer = EarlyHintsObserver.source(2).toMat(Sink.fromSubscriber(hints))(Keep.left).run()
      val failingConnection = Flow.fromSinkAndSource(Sink.ignore, Source.maybe[HttpResponse])
        .mapMaterializedValue(_ => Future.failed[Http.OutgoingConnection](new IllegalStateException("no connection")))
      val settings = ClientConnectionSettings(system).http2Settings.withMaxPersistentAttempts(1)
      val request = HttpRequest(uri = "https://example.com/unavailable").addAttribute(requestId, RequestId(1))
        .addAttribute(EarlyHintsObserver.attributeKey, observer)
      val requests = TestPublisher.probe[HttpRequest]()
      val responses = TestSubscriber.probe[HttpResponse]()
      Source.fromPublisher(requests).via(PersistentConnection.managedConnection(failingConnection, settings))
        .runWith(Sink.fromSubscriber(responses))
      try {
        hints.request(1)
        responses.request(1)
        requests.sendNext(request)
        val response = responses.expectNext()
        response.status shouldBe StatusCodes.ServiceUnavailable
        response.attribute(requestId) shouldBe Some(RequestId(1))
        response.attribute(EarlyHintsObserver.attributeKey) shouldBe None
        responses.expectError()
        requests.expectCancellation()
        hints.expectComplete()
      } finally {
        hints.cancel()
        responses.cancel()
      }
    }

    "drain Early Hints before reporting a managed request lost on peer EOF" in StreamTestKit.assertAllStagesStopped {
      val settings = ClientConnectionSettings(system).withIdleTimeout(Duration.Inf)
        .mapHttp2Settings(_.withCompletionTimeout(5.seconds))
      val connections = TestProbe()
      val input = TestPublisher.probe[HttpRequest]()
      val output = TestSubscriber.probe[HttpResponse]()
      val siblingHints = TestSubscriber.probe[EarlyHints]()
      val hints = TestSubscriber.probe[EarlyHints]()
      val siblingObserver = EarlyHintsObserver.source(1).toMat(Sink.fromSubscriber(siblingHints))(Keep.left).run()
      val observer = EarlyHintsObserver.source(2).toMat(Sink.fromSubscriber(hints))(Keep.left).run()
      val firstLink = "</managed-first.css>; rel=preload"
      val secondLink = "</managed-second.css>; rel=preload"
      Source.fromPublisher(input)
        .via(PersistentConnection.managedConnection(connectToProbe(settings, connections), settings.http2Settings))
        .runWith(Sink.fromSubscriber(output))

      var network: Network = null
      var peerInputCompleted = false
      try {
        // Spend the manager's first response pull, then leave no further demand.
        output.request(1)
        input.sendNext(HttpRequest(uri = "http://example.com/bootstrap").addAttribute(requestId, RequestId(1)))
        network = connections.expectMsgType[Network]
        network.expectBytes(Http2Protocol.ClientConnectionPreface)
        network.expectSETTINGS()
        network.expectDecodedResponseHEADERSPairs(1) should contain(":path" -> "/bootstrap")
        network.sendFrame(FrameEvent.SettingsFrame(Nil))
        network.expectSettingsAck()
        network.sendFrame(FrameEvent.SettingsAckFrame(Nil))
        network.sendHEADERS(1, endStream = true, Seq(RawHeader(":status", "204")))
        val bootstrap = output.expectNext()
        bootstrap.status shouldBe StatusCodes.NoContent
        bootstrap.attribute(requestId) shouldBe Some(RequestId(1))

        input.sendNext(HttpRequest(uri = "http://example.com/completed").addAttribute(requestId, RequestId(2))
          .addAttribute(EarlyHintsObserver.attributeKey, siblingObserver))
        network.expectDecodedResponseHEADERSPairs(3) should contain(":path" -> "/completed")
        input.sendNext(HttpRequest(uri = "http://example.com/awaiting").addAttribute(requestId, RequestId(3))
          .addAttribute(EarlyHintsObserver.attributeKey, observer))
        network.expectDecodedResponseHEADERSPairs(5) should contain(":path" -> "/awaiting")

        // The parser finishes the sibling while its final model waits in the filter's one-element slot.
        network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "204")))
        siblingHints.request(1).expectComplete()
        network.sendHEADERS(5, endStream = false, Seq(RawHeader(":status", "103"), RawHeader("link", firstLink)))
        network.sendHEADERS(5, endStream = false, Seq(RawHeader(":status", "103"), RawHeader("link", secondLink)))
        network.fromNet.sendComplete()
        peerInputCompleted = true

        // Observe retirement of the real writer before letting the filter drain the buffered hints.
        network.expectComplete()
        output.request(2)
        val retained = output.expectNext()
        retained.status shouldBe StatusCodes.NoContent
        retained.attribute(requestId) shouldBe Some(RequestId(2))
        val lost = output.expectNext()
        lost.status shouldBe StatusCodes.BadGateway
        lost.attribute(requestId) shouldBe Some(RequestId(3))
        lost.attribute(EarlyHintsObserver.attributeKey) shouldBe None

        hints.request(3)
        hints.expectNext().headers.map(header => header.lowercaseName -> header.value) shouldBe Seq("link" -> firstLink)
        hints.expectNext().headers.map(header => header.lowercaseName -> header.value) shouldBe
        Seq("link" -> secondLink)
        hints.expectComplete()
        input.sendComplete()
        output.expectComplete()
      } finally {
        output.cancel()
        siblingHints.cancel()
        hints.cancel()
        if (network ne null) {
          if (!peerInputCompleted) network.fromNet.sendComplete()
          network.frameProbeDelegate.plainDataProbe.cancel()
        }
      }
    }

    "drain offered Early Hints when the managed response subscriber cancels" in StreamTestKit.assertAllStagesStopped {
      val settings = ClientConnectionSettings(system)
      val connections = TestProbe()
      val input = TestPublisher.probe[HttpRequest]()
      val output = TestSubscriber.probe[HttpResponse]()
      val hints = TestSubscriber.probe[EarlyHints]()
      val observer = EarlyHintsObserver.source(2).toMat(Sink.fromSubscriber(hints))(Keep.left).run()
      val firstLink = "</cancel-first.css>; rel=preload"
      val secondLink = "</cancel-second.css>; rel=preload"
      Source.fromPublisher(input)
        .via(PersistentConnection.managedConnection(connectToProbe(settings, connections), settings.http2Settings))
        .runWith(Sink.fromSubscriber(output))

      var network: Network = null
      try {
        output.request(1)
        input.sendNext(HttpRequest(uri = "http://example.com/cancelled").addAttribute(requestId, RequestId(1))
          .addAttribute(EarlyHintsObserver.attributeKey, observer))
        network = connections.expectMsgType[Network]
        network.expectBytes(Http2Protocol.ClientConnectionPreface)
        network.expectSETTINGS()
        network.expectDecodedResponseHEADERSPairs(1) should contain(":path" -> "/cancelled")
        network.sendFrame(FrameEvent.SettingsFrame(Nil))
        network.expectSettingsAck()
        network.sendFrame(FrameEvent.SettingsAckFrame(Nil))
        input.sendNext(HttpRequest(uri = "http://example.com/sibling").addAttribute(requestId, RequestId(2)))
        network.expectDecodedResponseHEADERSPairs(3) should contain(":path" -> "/sibling")

        hints.request(1)
        network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "103"), RawHeader("link", firstLink)))
        hints.expectNext().headers.map(header => header.lowercaseName -> header.value) shouldBe Seq("link" -> firstLink)

        // The later sibling response proves that the same parser has already offered the preceding second hint.
        network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "103"), RawHeader("link", secondLink)))
        network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "204")))
        val sibling = output.expectNext()
        sibling.status shouldBe StatusCodes.NoContent
        sibling.attribute(requestId) shouldBe Some(RequestId(2))

        output.cancel()
        input.expectCancellation()
        hints.request(2)
        hints.expectNext().headers.map(header => header.lowercaseName -> header.value) shouldBe
        Seq("link" -> secondLink)
        hints.expectComplete()
      } finally {
        output.cancel()
        hints.cancel()
        if (network ne null) {
          network.fromNet.sendComplete()
          network.frameProbeDelegate.plainDataProbe.cancel()
        }
      }
    }

    "drain offered Early Hints when the managed request source fails" in StreamTestKit.assertAllStagesStopped {
      val settings = ClientConnectionSettings(system)
      val connections = TestProbe()
      val input = TestPublisher.probe[HttpRequest]()
      val output = TestSubscriber.probe[HttpResponse]()
      val hints = TestSubscriber.probe[EarlyHints]()
      val observer = EarlyHintsObserver.source(1).toMat(Sink.fromSubscriber(hints))(Keep.left).run()
      val link = "</failed-source.css>; rel=preload"
      val sourceFailure = new IllegalStateException("application request source failed")
      Source.fromPublisher(input)
        .via(PersistentConnection.managedConnection(connectToProbe(settings, connections), settings.http2Settings))
        .runWith(Sink.fromSubscriber(output))

      var network: Network = null
      try {
        output.request(1)
        input.sendNext(HttpRequest(uri = "http://example.com/awaiting")
          .addAttribute(EarlyHintsObserver.attributeKey, observer))
        network = connections.expectMsgType[Network]
        network.expectBytes(Http2Protocol.ClientConnectionPreface)
        network.expectSETTINGS()
        network.expectDecodedResponseHEADERSPairs(1) should contain(":path" -> "/awaiting")
        network.sendFrame(FrameEvent.SettingsFrame(Nil))
        network.expectSettingsAck()
        network.sendFrame(FrameEvent.SettingsAckFrame(Nil))
        input.sendNext(HttpRequest(uri = "http://example.com/sibling").addAttribute(requestId, RequestId(2)))
        network.expectDecodedResponseHEADERSPairs(3) should contain(":path" -> "/sibling")

        // The later sibling response proves that the same parser has offered the preceding hint.
        network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "103"), RawHeader("link", link)))
        network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "204")))
        val sibling = output.expectNext()
        sibling.status shouldBe StatusCodes.NoContent
        sibling.attribute(requestId) shouldBe Some(RequestId(2))

        input.sendError(sourceFailure)
        (output.expectError() eq sourceFailure) shouldBe true
        hints.request(2)
        hints.expectNext().headers.map(header => header.lowercaseName -> header.value) shouldBe Seq("link" -> link)
        hints.expectComplete()
      } finally {
        output.cancel()
        hints.cancel()
        if (network ne null) {
          network.fromNet.sendComplete()
          network.frameProbeDelegate.plainDataProbe.cancel()
        }
      }
    }
  }

  private class Network extends Http2FrameHpackSupport {
    val fromNet = TestPublisher.probe[ByteString]()
    val frameProbeDelegate = Http2FrameProbe()
    def sendBytes(bytes: ByteString): Unit = fromNet.sendNext(bytes)
  }

  private def connectToProbe(settings: ClientConnectionSettings, connections: TestProbe)
      : Flow[HttpRequest, HttpResponse, Future[Http.OutgoingConnection]] = {
    val address = new InetSocketAddress("localhost", 12345)
    Flow.fromMaterializer { (_, _) =>
      val network = new Network
      connections.ref ! network
      val transport = Flow.fromSinkAndSource(network.sink, Source.fromPublisher(network.fromNet))
      Http2Blueprint.clientStack(settings, system.log, NoOpTelemetry).join(transport)
        .mapMaterializedValue(_ => Future.successful(Http.OutgoingConnection(address, address)))
    }.mapMaterializedValue(_.flatten)
  }

  private def checkInterimResponses(observeHints: Boolean): Unit = StreamTestKit.assertAllStagesStopped {
    val settings = ClientConnectionSettings(system)
    val connections = TestProbe()
    val input = TestPublisher.probe[HttpRequest]()
    val output = TestSubscriber.probe[HttpResponse]()
    val hints = TestSubscriber.probe[EarlyHints]()
    val observer = if (observeHints)
      Some(EarlyHintsObserver.source(2).toMat(Sink.fromSubscriber(hints))(Keep.left).run())
    else None
    Source.fromPublisher(input)
      .via(PersistentConnection.managedConnection(connectToProbe(settings, connections), settings.http2Settings))
      .runWith(Sink.fromSubscriber(output))
    output.request(3)
    val request = HttpRequest(uri = "https://example.com/one").addAttribute(requestId, RequestId(1))
    input.sendNext(observer.fold(request)(request.addAttribute(EarlyHintsObserver.attributeKey, _)))
    val network = connections.expectMsgType[Network]
    try {
      network.expectBytes(Http2Protocol.ClientConnectionPreface)
      network.expectSETTINGS()
      network.expectDecodedResponseHEADERSPairs(1)
      network.sendFrame(FrameEvent.SettingsFrame(Nil))
      network.expectSettingsAck()
      input.sendNext(HttpRequest(uri = "https://example.com/two").addAttribute(requestId, RequestId(2)))
      network.expectDecodedResponseHEADERSPairs(3)
      network.sendHEADERS(1, endStream = false,
        Seq(RawHeader(":status", "103"), RawHeader("link", "</first.css>; rel=preload")))
      network.sendHEADERS(3, endStream = false, Seq(RawHeader(":status", "102")))
      network.sendHEADERS(1, endStream = false,
        Seq(RawHeader(":status", "103"), RawHeader("link", "</second.css>; rel=preload")))
      if (observeHints) {
        hints.request(2)
        hints.expectNext().headers.map(_.value) shouldBe Seq("</first.css>; rel=preload")
        hints.expectNext().headers.map(_.value) shouldBe Seq("</second.css>; rel=preload")
      }
      network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "201")))
      network.sendHEADERS(1, endStream = true, Seq(RawHeader(":status", "200")))
      val second = output.expectNext()
      second.status shouldBe StatusCodes.Created
      second.attribute(requestId) shouldBe Some(RequestId(2))
      val first = output.expectNext()
      first.status shouldBe StatusCodes.OK
      first.attribute(requestId) shouldBe Some(RequestId(1))
      first.attribute(EarlyHintsObserver.attributeKey) shouldBe None
      input.sendComplete()
      output.expectComplete()
    } finally {
      if (observeHints) hints.cancel()
      output.cancel()
      network.fromNet.sendComplete()
      network.frameProbeDelegate.plainDataProbe.cancel()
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
