/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2020-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.engine.http2

import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.InflaterInputStream
import javax.net.ssl.SSLEngine

import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.concurrent.duration._
import scala.util.{ Try, Using }

import org.apache.pekko
import pekko.Done
import pekko.actor.ActorSystem
import pekko.http.impl.engine.HttpIdleTimeoutException
import pekko.http.impl.engine.http2.FrameEvent.{ PingFrame, SettingsAckFrame, SettingsFrame }
import pekko.http.impl.engine.ws.ByteStringSinkProbe
import pekko.http.impl.util.{ ExampleHttpContexts, PekkoSpecWithMaterializer }
import pekko.http.scaladsl.{ ClientTransport, ConnectionContext, Http, Http2ClientConnection }
import pekko.http.scaladsl.coding.Coders
import pekko.http.scaladsl.model.{
  headers,
  AttributeKey,
  AttributeKeys,
  ContentType,
  ContentTypes,
  HttpCharsets,
  HttpEntity,
  HttpHeader,
  HttpMethod,
  HttpMethods,
  HttpProtocol,
  HttpProtocols,
  HttpRequest,
  HttpResponse,
  MediaTypes,
  RequestResponseAssociation,
  StatusCode,
  StatusCodes,
  TransferEncodings,
  Uri
}
import pekko.http.scaladsl.model.headers.HttpEncodings
import pekko.http.scaladsl.model.http2.PeerClosedStreamException
import pekko.http.scaladsl.model.ws.{ Message, TextMessage, ValidUpgrade, WebSocketRequest }
import pekko.http.scaladsl.server.{ Directives, Route }
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.http.scaladsl.settings.ServerSettings
import pekko.http.scaladsl.unmarshalling.Unmarshal
import pekko.stream.{
  ActorAttributes,
  Attributes,
  Inlet,
  Materializer,
  SinkShape,
  StreamTcpException,
  Supervision,
  SystemMaterializer,
  TLSClosing
}
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source, TLS }
import pekko.stream.stage.{ GraphStageLogic, GraphStageWithMaterializedValue, InHandler }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.Utils.TE
import pekko.stream.testkit.scaladsl.{ StreamTestKit, TestSource }
import pekko.testkit.EventFilter
import pekko.testkit.ExplicitlyTriggeredScheduler
import pekko.testkit.TestKit
import pekko.testkit.TestProbe
import pekko.util.ByteString

import com.typesafe.config.ConfigFactory
import org.scalatest.concurrent.ScalaFutures

class Http2ClientServerSpec extends PekkoSpecWithMaterializer(
      """pekko.http.server.http2.log-frames = on
     pekko.http.server.log-unencrypted-network-bytes = 100
     pekko.http.client.http2.log-frames = on
     pekko.http.client.log-unencrypted-network-bytes = 100
     pekko.actor.serialize-messages = false
  """) with ScalaFutures {
  override protected def failOnSevereMessages: Boolean = true

  case class RequestId(id: String) extends RequestResponseAssociation
  val requestIdAttr = AttributeKey[RequestId]("requestId")

  "HTTP 2 implementation" should {
    "serve both explicitly negotiated ALPN protocols and a WebSocket on the same HTTPS binding" in {
      import system.dispatcher

      def capturingClientContext(offer: Option[String]) = {
        val clientEngine = Promise[SSLEngine]()
        val context = ConnectionContext.httpsClient { (host, port) =>
          val engine = ExampleHttpContexts.exampleClientContext.engineCreator(Some((host, port)))
          offer.foreach { alpn =>
            val parameters = engine.getSSLParameters
            parameters.setApplicationProtocols(Array(alpn))
            engine.setSSLParameters(parameters)
          }
          clientEngine.success(engine)
          engine
        }
        (context, clientEngine.future)
      }

      val http = Http()
      val hostname = "pekko.example.org"
      val receivedHttp2Uri = Promise[Uri]()
      val binding = http.newServerAt("localhost", 0)
        .enableHttps(ExampleHttpContexts.exampleServerContext)
        .withSettings(ServerSettings(system).withEnableHttp2(true))
        .bindSync { request =>
          if (request.protocol == HttpProtocols.`HTTP/2.0`) {
            val _ = receivedHttp2Uri.trySuccess(request.uri)
          }
          request.attribute(AttributeKeys.webSocketUpgrade) match {
            case Some(upgrade) => upgrade.handleMessages(Flow[Message], None)
            case None          => HttpResponse(entity = request.protocol.value)
          }
        }
        .futureValue

      val port = binding.localAddress.getPort
      val settings = ClientConnectionSettings(system)
        .withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress))
      try {
        for ((protocol, alpn) <- Seq(HttpProtocols.`HTTP/2.0` -> "h2", HttpProtocols.`HTTP/1.1` -> "http/1.1")) {
          val offer = if (protocol == HttpProtocols.`HTTP/1.1`) Some(alpn) else None
          val (context, clientEngine) = capturingClientContext(offer)
          val builder = http.connectionTo(hostname)
            .toPort(port)
            .withCustomHttpsConnectionContext(context)
            .withClientConnectionSettings(settings)
          val connection = if (protocol == HttpProtocols.`HTTP/2.0`) builder.http2() else builder.https()

          val result = Source.single(HttpRequest(uri = "/"))
            .via(connection)
            .mapAsync(1) { response =>
              Unmarshal(response.entity).to[String].map(body => (response.protocol, response.status, body))
            }
            .runWith(Sink.head)
            .futureValue

          clientEngine.futureValue.getApplicationProtocol shouldBe alpn
          result shouldBe ((protocol, StatusCodes.OK, protocol.value))
        }
        receivedHttp2Uri.future.futureValue shouldBe Uri(s"https://$hostname:$port/")

        // Use a separate TLS connection that offers only HTTP/1.1 for the classic WebSocket upgrade.
        val (context, clientEngine) = capturingClientContext(Some("http/1.1"))
        val greeting = "hello over WebSocket"
        val outgoing = Source.single[Message](TextMessage(greeting)).concatMat(Source.maybe[Message])(Keep.right)
        val incoming = Flow[Message]
          .mapAsync(1)(_.asTextMessage.asScala.toStrict(3.seconds))
          .toMat(Sink.head[TextMessage.Strict])(Keep.right)
        val (upgrade, (echo, finish)) = http.singleWebSocketRequest(
          WebSocketRequest(s"wss://$hostname:$port/"),
          Flow.fromSinkAndSourceMat(incoming, outgoing)(Keep.both),
          connectionContext = context,
          settings = settings)
        try {
          val result = upgrade.futureValue
          clientEngine.futureValue.getApplicationProtocol shouldBe "http/1.1"
          result shouldBe a[ValidUpgrade]
          result.response.protocol shouldBe HttpProtocols.`HTTP/1.1`
          result.response.status shouldBe StatusCodes.SwitchingProtocols
          echo.futureValue.text shouldBe greeting
        } finally {
          finish.trySuccess(None)
        }
      } finally binding.terminate(1.second).futureValue(timeout(3.seconds))
    }

    "prefer h2 when a TLS client offers HTTP/1.1 before h2" in {
      import system.dispatcher

      val host = "pekko.example.org"
      val serverRequest = Promise[HttpRequest]()
      val binding = Http().newServerAt("localhost", 0)
        .enableHttps(ExampleHttpContexts.exampleServerContext)
        .withSettings(ServerSettings(system).withEnableHttp2(true))
        .bindSync { request =>
          serverRequest.success(request)
          HttpResponse(entity = "negotiated response")
        }
        .futureValue

      try {
        val port = binding.localAddress.getPort
        val settings = ClientConnectionSettings(system)
          .withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress))
        val clientEngine = Promise[SSLEngine]()
        val tls = TLS(
          () => {
            val engine = ExampleHttpContexts.exampleClientContext.engineCreator(Some((host, port)))
            engine.setUseClientMode(true)
            val parameters = engine.getSSLParameters
            parameters.setApplicationProtocols(Array("http/1.1", "h2"))
            engine.setSSLParameters(parameters)
            clientEngine.success(engine)
            engine
          },
          closing = TLSClosing.eagerClose)

        // The public HTTP/2 builder would replace this client's offer with h2 only.
        val connection = Http2Blueprint
          .clientStack(settings, system.log, NoOpTelemetry, "https", Uri.Authority(Uri.Host(host), port))
          .atop(Http2Blueprint.unwrapTls)
          .atop(tls)
          .join(settings.transport.connectTo(host, port, settings))

        val result = Source.single(HttpRequest(uri = "/alpn-priority"))
          .via(connection)
          .mapAsync(1) { response =>
            Unmarshal(response.entity).to[String].map(body => (response.protocol, response.status, body))
          }
          .runWith(Sink.head)
          .futureValue

        val engine = clientEngine.future.futureValue
        engine.getSSLParameters.getApplicationProtocols.toList shouldBe List("http/1.1", "h2")
        engine.getApplicationProtocol shouldBe "h2"

        val request = serverRequest.future.futureValue
        request.protocol shouldBe HttpProtocols.`HTTP/2.0`
        request.uri.path.toString shouldBe "/alpn-priority"
        result shouldBe ((HttpProtocols.`HTTP/2.0`, StatusCodes.OK, "negotiated response"))
      } finally binding.terminate(1.second).futureValue
    }

    "support simple round-trips" in new TestSetup {
      sendClientRequest(
        HttpRequest(
          method = HttpMethods.POST,
          entity = "ping",
          headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil)
          .addAttribute(requestIdAttr, RequestId("request-1")))

      val serverRequest = expectServerRequest()
      serverRequest.request.attribute(Http2.streamId) shouldBe Symbol("nonEmpty")
      serverRequest.request.method shouldBe HttpMethods.POST
      serverRequest.request.header[headers.`Accept-Encoding`] should not be empty
      Unmarshal(serverRequest.request.entity).to[String].futureValue shouldBe "ping"
      serverRequest.sendResponse(HttpResponse(entity = "pong"))

      val response = expectClientResponse()
      Unmarshal(response.entity).to[String].futureValue shouldBe "pong"
      response.attribute(requestIdAttr).get.id shouldBe "request-1"
    }
    "keep the first stream ID local to each HTTP/2 connection" in new TestSetup {
      val otherRequests = TestPublisher.probe[HttpRequest]()
      val otherResponses = TestSubscriber.probe[HttpResponse]()
      val otherConnection = connectClient(otherRequests, otherResponses)

      def expectReport(responses: TestSubscriber.Probe[HttpResponse], expectedBody: String): Unit = {
        val response = responses.expectNext()
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.status shouldBe StatusCodes.OK
        Unmarshal(response.entity).to[String].futureValue shouldBe expectedBody
      }

      try {
        clientResponsesIn.request(1)
        otherResponses.request(1)
        sendClientRequest(HttpRequest(uri = "/reports/east"))
        otherRequests.sendNext(HttpRequest(uri = "/reports/west"))

        // Wait for both handlers before releasing either response, regardless of arrival order.
        val requests = List(expectServerRequest(), expectServerRequest()).map { observed =>
          observed.request.protocol shouldBe HttpProtocols.`HTTP/2.0`
          observed.request.attribute(Http2.streamId) shouldBe Some(1)
          observed.request.uri.path.toString -> observed.promise
        }.toMap
        requests.keySet shouldBe Set("/reports/east", "/reports/west")

        val first = clientConnection.futureValue
        val second = otherConnection.futureValue
        first.remoteAddress shouldBe second.remoteAddress
        first.localAddress should not be second.localAddress

        requests("/reports/east").success(HttpResponse(entity = "east report"))
        expectReport(clientResponsesIn, "east report")
        requests("/reports/west").success(HttpResponse(entity = "west report"))
        expectReport(otherResponses, "west report")
      } finally {
        try clientRequestsOut.sendComplete()
        finally {
          try otherRequests.sendComplete()
          finally binding.terminate(1.second).futureValue(timeout(3.seconds))
        }
      }
    }
    for ((transport, secure) <- List("TLS" -> true, "prior knowledge" -> false)) {
      s"preserve request contexts for out-of-order HTTP/2 results over $transport" in {
        val http = Http()
        val observedRequests = TestProbe()
        val server = http.newServerAt("127.0.0.1", 0)
        val builder = if (secure) server.enableHttps(ExampleHttpContexts.exampleServerContext) else server
        val binding = builder.bind { request =>
          val reply = Promise[HttpResponse]()
          observedRequests.ref ! ServerRequest(request, reply)
          reply.future
        }.futureValue

        try {
          val connection =
            if (secure)
              http.connectionTo("pekko.example.org")
                .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)
                .withClientConnectionSettings(
                  ClientConnectionSettings(system).withTransport(
                    ExampleHttpContexts.proxyTransport(binding.localAddress)))
                .http2WithResult[AnyRef]()
            else
              http.connectionTo("127.0.0.1").toPort(binding.localAddress.getPort).http2WithPriorKnowledgeAndResult[
                AnyRef]()

          val requests = TestPublisher.probe[(HttpRequest, AnyRef)]()
          val responses = TestSubscriber.probe[(Try[HttpResponse], AnyRef)]()
          val connected = Source.fromPublisher(requests)
            .viaMat(connection)(Keep.right)
            .toMat(Sink.fromSubscriber(responses))(Keep.left)
            .run()

          def sendAndObserve(path: String, context: AnyRef): ServerRequest = {
            requests.sendNext(HttpRequest(uri = path).addAttribute(requestIdAttr, RequestId(path)) -> context)
            val observed = observedRequests.expectMsgType[ServerRequest]
            observed.request.protocol shouldBe HttpProtocols.`HTTP/2.0`
            observed.request.uri.path.toString shouldBe path
            observed
          }

          def expectResponse(path: String, context: AnyRef, status: StatusCode, body: String): HttpResponse = {
            val (outcome, associated) = responses.expectNext()
            (associated eq context) shouldBe true
            outcome.isSuccess shouldBe true
            val response = outcome.get
            response.status shouldBe status
            response.attribute(requestIdAttr) shouldBe Some(RequestId(path))
            Unmarshal(response.entity).to[String].futureValue shouldBe body
            response
          }

          try {
            responses.request(2)
            connected.futureValue.remoteAddress.getPort shouldBe binding.localAddress.getPort
            val firstContext = new Object
            val secondContext = new Object
            val first = sendAndObserve("/first", firstContext)
            val second = sendAndObserve("/second", secondContext)

            second.promise.success(HttpResponse(
              StatusCodes.TooManyRequests, List(headers.`Retry-After`(7L)), entity = "slow down"))
            val secondResponse = expectResponse("/second", secondContext, StatusCodes.TooManyRequests, "slow down")
            secondResponse.header[headers.`Retry-After`].map(_.value) shouldBe Some("7")

            first.promise.success(HttpResponse(headers = List(headers.RawHeader("x-result", "first")), entity = "done"))
            val firstResponse = expectResponse("/first", firstContext, StatusCodes.OK, "done")
            firstResponse.header("x-result").map(_.value) shouldBe Some("first")

            requests.sendComplete()
            responses.request(1).expectComplete()
          } finally responses.cancel()
        } finally binding.terminate(1.second).futureValue(timeout(3.seconds))
      }
    }

    "decode a streamed request with built-in gzip over HTTP/2" in new TestSetup {
      import pekko.http.scaladsl.coding.Coders.Gzip
      import pekko.http.scaladsl.server.Directives._
      import pekko.http.scaladsl.server.Route

      val contentType = ContentTypes.`text/plain(UTF-8)`
      val first = ByteString("first part ")
      val second = ByteString("second part")
      val request = HttpRequest(
        method = HttpMethods.POST,
        entity = HttpEntity(contentType, Source(List(first, second))))

      try {
        sendClientRequest(Gzip.encodeMessage(request))

        val incoming = expectServerRequest()
        incoming.request.protocol shouldBe HttpProtocols.`HTTP/2.0`
        val encoding = incoming.request.header[headers.`Content-Encoding`]
        encoding shouldBe Some(headers.`Content-Encoding`(HttpEncodings.gzip))
        incoming.request.entity.isStrict shouldBe false

        val decode = Route.toFunction(decodeRequestWith(Gzip) {
          entity(as[ByteString]) { decoded => complete(HttpEntity(contentType, decoded)) }
        })
        incoming.sendResponse(decode(incoming.request).futureValue)

        val response = expectClientResponse()
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.status shouldBe StatusCodes.OK
        response.entity.toStrict(3.seconds).futureValue shouldBe HttpEntity(contentType, first ++ second)

        clientRequestsOut.sendComplete()
        clientResponsesIn.request(1).expectComplete()
      } finally binding.terminate(1.second).futureValue
    }
    "preserve a complete streamed response after the server closes a TLS connection" in new TestSetup {
      override def clientSettings: ClientConnectionSettings =
        super.clientSettings.withStreamCancellationDelay(100.millis)

      val first = ByteString("first part ")
      val last = ByteString("last part")

      try {
        sendClientRequest(HttpRequest(uri = "/drain"))
        val serverRequest = expectServerRequest()
        serverRequest.request.protocol shouldBe HttpProtocols.`HTTP/2.0`
        serverRequest.sendResponse(HttpResponse(
          entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source(List(first, last)))))

        val response = expectClientResponse()
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.status shouldBe StatusCodes.OK
        response.entity.isChunked shouldBe true

        binding.terminate(3.seconds).futureValue(timeout(5.seconds))
        clientResponsesIn.expectComplete()
        // No entity subscription until the server has terminated and the client's response stream has closed.
        response.entity.toStrict(3.seconds).futureValue(timeout(5.seconds)).data shouldBe (first ++ last)
      } finally {
        if (!binding.whenTerminated.isCompleted)
          binding.terminate(1.second).futureValue(timeout(5.seconds))
      }
    }
    "complete the HTTP/2 request entity only after the upload source completes" in new TestSetup {
      val body = ByteString("monthly summary")
      val trailer = headers.RawHeader("x-upload-result", "complete")
      val last = HttpEntity.LastChunk(trailer = Seq(trailer))
      val terminal = Promise[HttpEntity.ChunkStreamPart]()
      val entity = HttpEntity.Chunked(ContentTypes.`application/octet-stream`,
        Source.single[HttpEntity.ChunkStreamPart](HttpEntity.Chunk(body)).concat(Source.future(terminal.future)))

      try {
        sendClientRequest(HttpRequest(HttpMethods.POST, "/upload", headers.Trailer(Seq(trailer.name)) :: Nil, entity))
        val serverRequest = expectServerRequest()
        serverRequest.request.protocol shouldBe HttpProtocols.`HTTP/2.0`
        serverRequest.request.method shouldBe HttpMethods.POST
        val firstData = Promise[Done]()
        val received = serverRequest.request.entity.dataBytes.runFold(ByteString.empty) { (all, bytes) =>
          firstData.trySuccess(Done)
          all ++ bytes
        }

        val bodyCompletion = TestProbe()
        received.onComplete(_ => bodyCompletion.ref ! Done)(ExecutionContext.parasitic)
        firstData.future.futureValue
        // Having received data does not by itself complete the request stream.
        bodyCompletion.expectNoMessage(100.millis)
        received.isCompleted shouldBe false
        terminal.success(last)
        received.futureValue shouldBe body

        serverRequest.sendResponse(HttpResponse(entity = "received"))
        val response = expectClientResponse()
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.status shouldBe StatusCodes.OK
        Unmarshal(response.entity).to[String].futureValue shouldBe "received"
      } finally {
        terminal.trySuccess(last)
        try clientRequestsOut.sendComplete()
        finally binding.terminate(1.second).futureValue(timeout(3.seconds))
      }
    }
    "deliver a modeled TE trailers request field over TLS HTTP/2" in new TestSetup {
      try {
        val te = headers.TE(TransferEncodings.trailers)
        sendClientRequest(HttpRequest(uri = "/trailers-support", headers = List(te)))

        val serverRequest = expectServerRequest()
        val request = serverRequest.request
        request.protocol shouldBe HttpProtocols.`HTTP/2.0`
        request.headers.filter(_.is("te")).map(_.value) shouldBe Seq("trailers")
        request.header[headers.TE].map(_.value) shouldBe Some("trailers")
        request.headers.exists(_.is("connection")) shouldBe false

        serverRequest.sendResponse(HttpResponse(entity = "received"))
        val response = expectClientResponse()
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.status shouldBe StatusCodes.OK
        Unmarshal(response.entity).to[String].futureValue shouldBe "received"
      } finally {
        try clientRequestsOut.sendComplete()
        finally binding.terminate(1.second).futureValue(timeout(3.seconds))
      }
    }
    "preserve repeated Set-Cookie field order across an HTTP/2 response" in new TestSetup {
      try {
        val theme = headers.`Set-Cookie`(headers.HttpCookie("theme", "dark"))
        val language = headers.`Set-Cookie`(headers.HttpCookie("language", "en"))
        val marker = headers.RawHeader("x-example-marker", "kept")
        val http2 = pekko.http.scaladsl.model.HttpProtocols.`HTTP/2.0`

        sendClientRequest(HttpRequest(uri = "/preferences"))
        val serverRequest = expectServerRequest()
        serverRequest.request.protocol shouldBe http2
        serverRequest.sendResponse(HttpResponse(headers = List(theme, marker, language)))

        val response = expectClientResponse()
        response.protocol shouldBe http2
        response.status shouldBe StatusCodes.OK
        response.headers.filter(_.is("set-cookie")) shouldEqual Seq(theme, language)
        response.header(marker.name) shouldBe Some(marker)
      } finally {
        clientRequestsOut.sendComplete()
        binding.terminate(1.second).futureValue(timeout(3.seconds))
      }
    }
    "combine split Cookie fields at the HTTP/2 application boundary" in new TestSetup {
      val first = headers.Cookie("theme", "dark")
      val second = headers.Cookie("language", "en")

      try {
        sendClientRequest(HttpRequest(uri = "/preferences", headers = List(first, second)))
        val serverRequest = expectServerRequest()
        val request = serverRequest.request
        request.protocol shouldBe HttpProtocols.`HTTP/2.0`
        request.headers.count(_.is("cookie")) shouldBe 1
        val cookiePairs = request.header[headers.Cookie].map(_.cookies.map(pair => pair.name -> pair.value))
        cookiePairs shouldBe Some(Seq("theme" -> "dark", "language" -> "en"))
        serverRequest.sendResponse(HttpResponse())

        val response = expectClientResponse()
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.status shouldBe StatusCodes.OK
      } finally {
        try clientRequestsOut.sendComplete()
        finally binding.terminate(1.second).futureValue(timeout(3.seconds))
      }
    }

    "preserve Allow without sending content on an HTTP/2 HEAD 405 response" in new TestSetup {
      override def serverSettings: ServerSettings = super.serverSettings.withTransparentHeadRequests(false)

      override def handler: HttpRequest => Future[HttpResponse] = {
        import Directives._
        Route.toFunction(
          path("report") {
            post { complete("updated") }
          })
      }

      def rejected(method: HttpMethod): HttpResponse = {
        sendClientRequest(HttpRequest(method, "/report"))
        val response = expectClientResponse()
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.status shouldBe StatusCodes.MethodNotAllowed
        response.headers.count(_.is("allow")) shouldBe 1
        response.header[headers.Allow].map(_.methods.map(_.value)) shouldBe Some(Seq("POST"))
        response
      }

      try {
        rejected(HttpMethods.HEAD).entity.toStrict(3.seconds).futureValue.data shouldBe ByteString.empty
        val getBody = rejected(HttpMethods.GET).entity.toStrict(3.seconds).futureValue.data
        getBody shouldBe ByteString("HTTP method not allowed, supported methods: POST")
      } finally {
        try clientRequestsOut.sendComplete()
        finally binding.terminate(1.second).futureValue(timeout(3.seconds))
      }
    }
    "reuse the direct HTTP/2 connection after a 204 response" in new TestSetup {
      override def handler: HttpRequest => Future[HttpResponse] = request =>
        Future.successful {
          request.uri.path.toString match {
            case "/empty" => HttpResponse(StatusCodes.NoContent)
            case "/next"  => HttpResponse(entity = "next response")
            case _        => HttpResponse(StatusCodes.NotFound)
          }
        }

      def get(path: String, expectedStatus: StatusCode): ByteString = {
        sendClientRequest(HttpRequest(HttpMethods.GET, path))
        val response = expectClientResponse()
        val bytes = response.entity.toStrict(3.seconds).futureValue.data
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.status shouldBe expectedStatus
        bytes
      }

      try {
        get("/empty", StatusCodes.NoContent) shouldBe ByteString.empty
        // RFC 9110 section 15.3.5 and RFC 9113 section 8.1: the 204 ends its response, not the connection.
        get("/next", StatusCodes.OK) shouldBe ByteString("next response")
      } finally {
        try clientRequestsOut.sendComplete()
        finally binding.terminate(1.second).futureValue(timeout(3.seconds))
      }
    }
    "complete a 205 response without content and serve a subsequent GET on the same connection" in new TestSetup {
      try {
        sendClientRequest(HttpRequest(uri = "/reset"))
        val reset = expectServerRequest()
        reset.request.uri.path.toString shouldBe "/reset"
        val firstStreamId = reset.request.attribute(Http2.streamId).get
        reset.sendResponse(HttpResponse(StatusCodes.ResetContent))

        // RFC 9110 section 15.3.6: a 205 has no content, regardless of how HTTP/2 ends the stream.
        val first = expectClientResponse()
        first.protocol shouldBe HttpProtocols.`HTTP/2.0`
        first.status shouldBe StatusCodes.ResetContent
        first.entity.toStrict(3.seconds).futureValue.data shouldBe ByteString.empty

        sendClientRequest(HttpRequest(uri = "/next"))
        val next = expectServerRequest()
        next.request.uri.path.toString shouldBe "/next"
        next.request.attribute(Http2.streamId).get should be > firstStreamId
        next.sendResponse(HttpResponse(entity = "still connected"))

        val second = expectClientResponse()
        second.status shouldBe StatusCodes.OK
        second.entity.toStrict(3.seconds).futureValue.data shouldBe ByteString("still connected")
      } finally {
        try clientRequestsOut.sendComplete()
        finally binding.terminate(1.second).futureValue
      }
    }
    "wait for the streamed response to finish when discarding and then serve another request" in new TestSetup {
      sendClientRequest(HttpRequest(uri = "/discard"))
      val firstRequest = expectServerRequest()
      firstRequest.request.uri.path.toString shouldBe "/discard"
      firstRequest.request.attribute(Http2.streamId) shouldBe Some(1)
      val responseBytes = firstRequest.sendResponseWithEntityStream()

      val firstResponse = expectClientResponse()
      firstResponse.status shouldBe StatusCodes.OK
      val consumed = ByteStringSinkProbe()
      val observedEntity = firstResponse.entity.transformDataBytes(Flow[ByteString].alsoTo(consumed.sink))
      val completion = TestProbe()
      firstResponse.withEntity(observedEntity).discardEntityBytes().future
        .foreach(result => completion.ref ! result)(system.dispatcher)

      responseBytes.sendNext(ByteString("not "))
      responseBytes.sendNext(ByteString("needed"))
      consumed.expectUtf8EncodedString("not needed")
      // The producer stays open until the test sends EOF, so eager completion is not a successful drain.
      completion.expectNoMessage(100.millis)
      responseBytes.sendComplete()
      completion.expectMsg(Done)
      consumed.expectComplete()

      // Independently verify reuse of this direct connection; the small body does not block another stream.
      sendClientRequest(HttpRequest(uri = "/next"))
      val secondRequest = expectServerRequest()
      secondRequest.request.uri.path.toString shouldBe "/next"
      secondRequest.request.attribute(Http2.streamId) shouldBe Some(3)
      secondRequest.sendResponse(HttpResponse(entity = "next response"))

      val secondResponse = expectClientResponse()
      secondResponse.status shouldBe StatusCodes.OK
      Unmarshal(secondResponse.entity).to[String].futureValue shouldBe "next response"
    }
    "dispatch a request whose Host header carries the default port that :authority leaves out" in {
      val http = Http()
      val seen = Promise[HttpRequest]()
      val route: Route = {
        import Directives._
        (get & path("host") & host("pekko.example.org") & extractRequest) { request =>
          seen.trySuccess(request)
          complete("dispatched")
        }
      }
      val binding = http.newServerAt("127.0.0.1", 0).bind(Route.toFunction(route)).futureValue

      try {
        // the client renders ':authority' from the URI and the explicit Host header next to it
        val request =
          HttpRequest(uri = "http://pekko.example.org/host", headers = headers.Host("pekko.example.org", 80) :: Nil)
        val response = Source.single(request)
          .via(http.connectionTo("127.0.0.1").toPort(binding.localAddress.getPort).http2WithPriorKnowledge())
          .runWith(Sink.head)
          .futureValue

        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.status shouldBe StatusCodes.OK
        Unmarshal(response.entity).to[String].futureValue shouldBe "dispatched"

        val dispatched = seen.future.futureValue
        dispatched.protocol shouldBe HttpProtocols.`HTTP/2.0`
        // the URI authority comes from ':authority', which has no port
        dispatched.uri.authority shouldBe Uri.Authority(Uri.Host("pekko.example.org"))
        // the modelled Host header is still available to the route and is not replaced with ':authority'
        dispatched.headers.collect { case h: headers.Host => h } shouldBe Seq(headers.Host("pekko.example.org", 80))
      } finally binding.terminate(1.second).futureValue
    }
    "relay a streamed entity across HTTP/2 connections before the source completes" in {
      val http = Http()
      val prefix = ByteString("first part ")
      val suffix = ByteString("last part")
      val tail = Promise[ByteString]()
      val allowRead = Promise[Unit]()
      val downstreamRequest = Promise[HttpRequest]()
      val received = ByteStringSinkProbe()

      def bind(handler: HttpRequest => Future[HttpResponse]) =
        http.newServerAt("127.0.0.1", 0).bind(handler)

      def responses(binding: Http.ServerBinding, request: HttpRequest) =
        Source.single(request)
          .via(http.connectionTo("127.0.0.1").toPort(binding.localAddress.getPort).http2WithPriorKnowledge())
          .runWith(Sink.queue[HttpResponse]())

      val origin = bind { _ =>
        val entity = HttpEntity(ContentTypes.`application/octet-stream`,
          Source.single(prefix).concat(Source.future(tail.future)))
        Future.successful(HttpResponse(entity = entity))
      }
      val destination = bind { request =>
        downstreamRequest.success(request)
        allowRead.future.flatMap { _ =>
          request.entity.dataBytes
            .alsoTo(received.sink)
            .runFold(ByteString.empty)(_ ++ _)
            .map(bytes => HttpResponse(entity = HttpEntity(bytes)))(system.dispatcher)
        }(system.dispatcher)
      }

      try {
        val sourceResponses = responses(origin.futureValue, HttpRequest(uri = "/source"))
        try {
          val sourceResponse = sourceResponses.pull().futureValue.get
          sourceResponse.status shouldBe StatusCodes.OK
          sourceResponse.protocol shouldBe HttpProtocols.`HTTP/2.0`

          val forwardedEntity =
            HttpEntity(sourceResponse.entity.contentType, sourceResponse.entity.dataBytes)
          val request = HttpRequest(HttpMethods.POST, "/destination", entity = forwardedEntity)
          val destinationResponses = responses(destination.futureValue, request)
          try {
            downstreamRequest.future.futureValue.protocol shouldBe HttpProtocols.`HTTP/2.0`
            allowRead.success(())
            received.expectBytes(prefix)
            tail.success(suffix)
            received.expectBytes(suffix)
            received.expectComplete()

            val response = destinationResponses.pull().futureValue.get
            response.status shouldBe StatusCodes.OK
            response.entity.toStrict(3.seconds).futureValue.data shouldBe (prefix ++ suffix)
            destinationResponses.pull().futureValue shouldBe None
            sourceResponses.pull().futureValue shouldBe None
          } finally destinationResponses.cancel()
        } finally sourceResponses.cancel()
      } finally {
        allowRead.trySuccess(())
        tail.trySuccess(ByteString.empty)
        val terminated = Seq(origin, destination).map(_.flatMap(_.terminate(1.second))(system.dispatcher))
        try terminated.head.futureValue
        finally terminated.last.futureValue
      }
    }

    "stream a built-in deflate-coded request over HTTP/2" in {
      val http = Http()
      val first = ByteString("Summary for the first month\n" * 72)
      val last = ByteString("Summary for the second month\n" * 72)
      val tail = Promise[ByteString]()
      val firstData = Promise[Done]()
      val received = Promise[(HttpProtocol, Option[headers.`Content-Encoding`], ByteString)]()

      val binding = http.newServerAt("127.0.0.1", 0).bind { request =>
        request.entity.dataBytes
          .map { bytes =>
            firstData.trySuccess(Done)
            bytes
          }
          .runFold(ByteString.empty)(_ ++ _)
          .map { encoded =>
            received.success((request.protocol, request.header[headers.`Content-Encoding`], encoded))
            HttpResponse()
          }(system.dispatcher)
      }.futureValue

      try {
        val entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`,
          Source.single(first).concat(Source.future(tail.future)))
        val request = HttpRequest(HttpMethods.POST, "/summary", entity = entity)
        val responses = Source.single(Coders.Deflate.encodeMessage(request))
          .via(http.connectionTo("127.0.0.1").toPort(binding.localAddress.getPort).http2WithPriorKnowledge())
          .runWith(Sink.seq)

        // The compressor must deliver bytes before the application completes the request body.
        firstData.future.futureValue
        tail.success(last)

        val (protocol, encoding, encoded) = received.future.futureValue
        protocol shouldBe HttpProtocols.`HTTP/2.0`
        encoding shouldBe Some(headers.`Content-Encoding`(HttpEncodings.deflate))
        // Use an independent inflater to check the zlib wrapper as well as the full payload.
        val decoded = Using.resource(new InflaterInputStream(new ByteArrayInputStream(encoded.toArray))) { input =>
          ByteString(input.readAllBytes())
        }
        decoded shouldBe (first ++ last)
        responses.futureValue.map(response => response.protocol -> response.status) shouldBe
        Seq(HttpProtocols.`HTTP/2.0` -> StatusCodes.OK)
      } finally {
        tail.trySuccess(ByteString.empty)
        binding.terminate(1.second).futureValue
      }
    }

    "serve multipart byte ranges from a file over HTTP/2" in {
      val file = java.nio.file.Files.createTempFile("pekko-http2-multipart-ranges", ".bin")
      val contentType = ContentTypes.`application/octet-stream`
      try {
        java.nio.file.Files.write(file, ByteString("START" + ".".repeat(128) + "END").toArray)
        new TestSetup {
          override def handler: HttpRequest => Future[HttpResponse] =
            Route.toFunction(Directives.getFromFile(file.toFile, contentType))

          try {
            val range = headers.Range(headers.ByteRange(0, 4), headers.ByteRange(133, 135))
            sendClientRequest(HttpRequest(HttpMethods.GET, "/download.bin", headers = List(range)))
            val response = expectClientResponse()
            val body = response.entity.toStrict(3.seconds).futureValue

            response.protocol shouldBe HttpProtocols.`HTTP/2.0`
            response.status shouldBe StatusCodes.PartialContent
            val mediaType = body.contentType.mediaType
            mediaType.withParams(Map.empty) shouldBe MediaTypes.`multipart/byteranges`
            mediaType.params.get("boundary").exists(_.nonEmpty) shouldBe true
            // RFC 9110 section 15.3.7.2: multipart responses carry Content-Range on each part only.
            response.headers.exists(_.is("content-range")) shouldBe false

            val multipart = Unmarshal(body).to[pekko.http.scaladsl.model.Multipart.ByteRanges].futureValue
            val parts = multipart.toStrict(3.seconds).futureValue.strictParts
            parts.map(part => part.contentRange -> part.entity.data) shouldBe Seq(
              pekko.http.scaladsl.model.ContentRange(0, 4, 136) -> ByteString("START"),
              pekko.http.scaladsl.model.ContentRange(133, 135, 136) -> ByteString("END"))
            parts.forall(_.rangeUnit == headers.RangeUnits.Bytes) shouldBe true
            parts.forall(_.entity.contentType == contentType) shouldBe true
          } finally {
            try clientRequestsOut.sendComplete()
            finally binding.terminate(1.second).futureValue(timeout(3.seconds))
          }
        }
      } finally java.nio.file.Files.deleteIfExists(file)
    }

    "preserve the charset of a streamed HTTP/2 text response" in new TestSetup {
      try {
        val charset = HttpCharsets.`ISO-8859-1`
        val contentType = ContentType(MediaTypes.`text/plain`, charset)
        val body = Source(List(ByteString("caf"), ByteString("\u00e9", StandardCharsets.ISO_8859_1)))

        sendClientRequest(HttpRequest(uri = "/cafe"))
        val serverRequest = expectServerRequest()
        serverRequest.sendResponse(HttpResponse(entity = HttpEntity(contentType, body)))

        val response = expectClientResponse()
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.status shouldBe StatusCodes.OK
        response.entity shouldBe a[HttpEntity.Chunked]
        response.entity.contentType shouldBe contentType
        val javaEntity: pekko.http.javadsl.model.HttpEntity = response.entity
        javaEntity.getContentType.getCharsetOption shouldBe java.util.Optional.of(charset)
        Unmarshal(response.entity).to[String].futureValue shouldBe "caf\u00e9"
      } finally {
        try clientRequestsOut.sendComplete()
        finally binding.terminate(1.second).futureValue(timeout(3.seconds))
      }
    }

    "preserve negotiated metadata through a conditional transparent HTTP/2 HEAD" in {
      val contentType = ContentTypes.`text/plain(UTF-8)`
      val representation = ByteString("negotiated HTTP/2 report")
      val lastModified = pekko.http.scaladsl.model.DateTime(2020, 2, 2, 12, 0, 0)
      val earlier = pekko.http.scaladsl.model.DateTime(2020, 2, 1, 12, 0, 0)
      val vary = headers.RawHeader("Vary", "Accept-Encoding")
      val preferGzip = headers.`Accept-Encoding`(HttpEncodings.gzip, HttpEncodings.identity.withQValue(0.4f))
      val preferIdentity = headers.`Accept-Encoding`(HttpEncodings.identity, HttpEncodings.gzip.withQValue(0.4f))
      val gzipCoding = Some(headers.`Content-Encoding`(HttpEncodings.gzip))

      new TestSetup {
        override def serverSettings: ServerSettings =
          super.serverSettings.withEnableHttp2(true).withTransparentHeadRequests(true)

        override def handler: HttpRequest => Future[HttpResponse] = {
          import Directives._
          Route.toFunction {
            path("encoded-report") {
              get {
                respondWithHeader(vary) {
                  encodeResponseWith(Coders.Gzip, Coders.NoCoding) {
                    conditional(lastModified) {
                      complete(HttpEntity(contentType, representation))
                    }
                  }
                }
              }
            }
          }
        }

        def exchange(method: HttpMethod, fields: HttpHeader*): (HttpResponse, ByteString) = {
          sendClientRequest(HttpRequest(method, "/encoded-report", headers = fields.toList))
          val response = expectClientResponse()
          val body = response.entity.toStrict(3.seconds).futureValue.data
          response.protocol shouldBe HttpProtocols.`HTTP/2.0`
          val varyValues = response.headers.filter(_.is("vary")).map(_.value)
          varyValues.size shouldBe 1
          varyValues.head.equalsIgnoreCase("Accept-Encoding") shouldBe true
          (response, body)
        }

        def checkSelected(response: HttpResponse, coding: Option[headers.`Content-Encoding`]): Unit = {
          response.status shouldBe StatusCodes.OK
          response.entity.contentType shouldBe contentType
          response.headers.filter(_.is("content-encoding")) shouldBe coding.toList
        }

        try {
          val (gzipGet, encoded) = exchange(HttpMethods.GET, preferGzip)
          checkSelected(gzipGet, gzipCoding)
          val input = new ByteArrayInputStream(encoded.toArray)
          Using.resource(new java.util.zip.GZIPInputStream(input)) { decoder =>
            ByteString.fromArray(decoder.readAllBytes()) shouldBe representation
          }
          val observed = gzipGet.header[headers.`Last-Modified`].getOrElse(fail("Expected Last-Modified on GET"))
          observed.date shouldBe lastModified

          val (identityGet, plain) = exchange(HttpMethods.GET, preferIdentity)
          checkSelected(identityGet, None)
          plain shouldBe representation

          // RFC 9110 sections 9.3.2 and 15.4.5: HEAD carries no content,
          // and a 304 retains the Vary field that the corresponding 200 would have sent.
          val stale = headers.`If-Modified-Since`(earlier)
          val (gzipHead, noGzipBody) = exchange(HttpMethods.HEAD, preferGzip, stale)
          checkSelected(gzipHead, gzipCoding)
          noGzipBody shouldBe ByteString.empty

          val (identityHead, noIdentityBody) = exchange(HttpMethods.HEAD, preferIdentity, stale)
          checkSelected(identityHead, None)
          noIdentityBody shouldBe ByteString.empty

          val (notModified, emptyBody) =
            exchange(HttpMethods.HEAD, preferGzip, headers.`If-Modified-Since`(observed.date))
          notModified.status shouldBe StatusCodes.NotModified
          emptyBody shouldBe ByteString.empty
        } finally {
          try clientRequestsOut.sendComplete()
          finally binding.terminate(1.second).futureValue(timeout(3.seconds))
        }
      }
    }

    "keep typed Accept-Encoding out of streamed response trailers" in new TestSetup {
      val body = ByteString("monthly summary")
      val accepted = headers.`Accept-Encoding`(HttpEncodings.gzip)
      val completion = headers.RawHeader("x-rendering-result", "complete")
      val parts = Source(List(HttpEntity.Chunk(body), HttpEntity.LastChunk(trailer = List(accepted, completion))))
      val entity = HttpEntity.Chunked(ContentTypes.`application/octet-stream`, parts)

      try {
        sendClientRequest(HttpRequest(uri = "/reports"))
        expectServerRequest().sendResponse(HttpResponse(entity = entity))

        val response = expectClientResponse()
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.status shouldBe StatusCodes.OK
        val received = response.entity match {
          case HttpEntity.Chunked(_, chunks) => chunks.runWith(Sink.seq).futureValue
          case other                         => fail(s"Expected a chunked response, got ${other.getClass.getSimpleName}")
        }
        received.collect { case chunk: HttpEntity.Chunk => chunk.data }.foldLeft(ByteString.empty)(_ ++ _) shouldBe body
        received.collect { case HttpEntity.LastChunk(_, trailer) => trailer } shouldBe Seq(Seq(completion))
      } finally {
        try clientRequestsOut.sendComplete()
        finally binding.terminate(1.second).futureValue(timeout(3.seconds))
      }
    }

    "complete both halves of interleaved concurrent streams" in new TestSetup {
      def observeBody(entity: HttpEntity, prefixSize: Int): (Future[ByteString], Future[ByteString]) = {
        val prefix = Promise[ByteString]()
        val body = entity.dataBytes.runFold(ByteString.empty) { (all, bytes) =>
          val received = all ++ bytes
          if (received.size >= prefixSize) prefix.trySuccess(received.take(prefixSize))
          received
        }
        (prefix.future, body)
      }

      try {
        val reqPub1 = sendClientRequestWithEntityStream("request-1")
        val serverRequest1 = expectServerRequest()
        serverRequest1.request.attribute(Http2.streamId) shouldBe Symbol("nonEmpty")
        serverRequest1.request.method shouldBe HttpMethods.POST
        val ping = ByteString("ping")
        val (firstRequest1, request1Body) = observeBody(serverRequest1.request.entity, ping.size)
        reqPub1.sendNext(ping)
        firstRequest1.futureValue shouldBe ping

        val reqPub2 = sendClientRequestWithEntityStream("request-2")
        val serverRequest2 = expectServerRequest()
        serverRequest2.request.attribute(Http2.streamId) shouldBe Symbol("nonEmpty")
        serverRequest2.request.method shouldBe HttpMethods.POST
        val uploadPrefix = ByteString("blub")
        val (firstUpload, uploadBody) = observeBody(serverRequest2.request.entity, uploadPrefix.size)
        reqPub2.sendNext(uploadPrefix)
        firstUpload.futureValue shouldBe uploadPrefix

        // Start responding to the second request before either upload has ended.
        val resPub2 = serverRequest2.sendResponseWithEntityStream()
        val response2 = expectClientResponse()
        response2.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response2.attribute(requestIdAttr).get.id shouldBe "request-2"
        val responsePrefix = ByteString("blip blup")
        val (firstResponse, responseBody) = observeBody(response2.entity, responsePrefix.size)
        resPub2.sendNext(responsePrefix)
        firstResponse.futureValue shouldBe responsePrefix

        // Finish the sibling exchange on the same connection before resuming the second upload.
        reqPub1.sendComplete()
        request1Body.futureValue shouldBe ping
        serverRequest1.sendResponse(HttpResponse(entity = "pong"))
        val response1 = expectClientResponse()
        response1.attribute(requestIdAttr).get.id shouldBe "request-1"
        Unmarshal(response1.entity).to[String].futureValue shouldBe "pong"

        val uploadTail = ByteString(" and another request part")
        reqPub2.sendNext(uploadTail)
        reqPub2.sendComplete()
        uploadBody.futureValue shouldBe (uploadPrefix ++ uploadTail)

        // The request has completed normally, but its response can still carry data.
        val responseTail = ByteString(" and another response part")
        resPub2.sendNext(responseTail)
        resPub2.sendComplete()
        responseBody.futureValue shouldBe (responsePrefix ++ responseTail)

        clientRequestsOut.sendComplete()
        clientResponsesIn.request(1).expectComplete()
      } finally binding.terminate(1.second).futureValue(timeout(3.seconds))
    }
    "support server-side idle-timeout" in new TestSetup {
      override def serverSettings: ServerSettings = super.serverSettings.mapTimeouts(_.withIdleTimeout(100.millis))

      clientResponsesIn.ensureSubscription()
      Thread.sleep(500)
      clientRequestsOut.expectCancellation()
      // expect idle timeout connection abort exception to propagate to user
      clientResponsesIn.expectError() shouldBe a[StreamTcpException]
    }
    "support client-side idle-timeout" in new TestSetup {
      override def clientSettings: ClientConnectionSettings = super.clientSettings.withIdleTimeout(100.millis)

      clientResponsesIn.ensureSubscription()
      Thread.sleep(500)
      clientRequestsOut.expectCancellation()
      // expect idle timeout exception to propagate to user
      clientResponsesIn.expectError() shouldBe a[HttpIdleTimeoutException]
    }

    val extensionMethod = HttpMethod.custom("UNKNOWN_TO_SERVER")

    "return Not Implemented for an unregistered request method without dispatching it" in new TestSetup {
      val request = HttpRequest(method = extensionMethod, uri = "http://www.example.com/test")
      (1 to 2).foreach { _ =>
        sendClientRequest(request)
        val rejected = expectClientResponse()
        rejected.protocol shouldBe HttpProtocols.`HTTP/2.0`
        rejected.status shouldBe StatusCodes.NotImplemented
        rejected.entity.discardBytes().future.futureValue shouldBe Done
      }

      sendClientRequest(HttpRequest(uri = "http://www.example.com/afterwards"))
      val serverRequest = expectServerRequest()
      serverRequest.request.method shouldBe HttpMethods.GET
      serverRequest.request.uri.path.toString shouldBe "/afterwards"
      serverRequest.sendResponse(HttpResponse(entity = "pong"))
      val accepted = expectClientResponse()
      accepted.status shouldBe StatusCodes.OK
      accepted.entity.toStrict(3.seconds).futureValue.data shouldBe ByteString("pong")
    }

    "preserve the routing 405 and Allow for a registered method unavailable at the target" in new TestSetup {
      override def serverSettings: ServerSettings = {
        val settings = super.serverSettings
        settings.withParserSettings(settings.parserSettings.withCustomMethods(extensionMethod))
      }

      override def handler: HttpRequest => Future[HttpResponse] = {
        import Directives._
        Route.toFunction(
          concat(
            path("get-only") {
              get { complete("lookup") }
            },
            path("extension") {
              method(extensionMethod) { complete("extension handled") }
            }))
      }

      try {
        sendClientRequest(HttpRequest(extensionMethod, "/get-only"))
        val rejected = expectClientResponse()
        rejected.protocol shouldBe HttpProtocols.`HTTP/2.0`
        rejected.status shouldBe StatusCodes.MethodNotAllowed
        rejected.headers.count(_.is("allow")) shouldBe 1
        rejected.header[headers.Allow].map(_.methods.map(_.value)) shouldBe Some(Seq("GET"))
        rejected.entity.discardBytes().future.futureValue shouldBe Done

        sendClientRequest(HttpRequest(extensionMethod, "/extension"))
        val accepted = expectClientResponse()
        accepted.status shouldBe StatusCodes.OK
        accepted.entity.toStrict(3.seconds).futureValue.data shouldBe ByteString("extension handled")
      } finally {
        try clientRequestsOut.sendComplete()
        finally binding.terminate(1.second).futureValue(timeout(3.seconds))
      }
    }

    "dispatch the same request method when it is registered by the server" in new TestSetup {
      override def serverSettings: ServerSettings = {
        val settings = super.serverSettings
        settings.withParserSettings(settings.parserSettings.withCustomMethods(extensionMethod))
      }

      sendClientRequest(HttpRequest(method = extensionMethod, uri = "http://www.example.com/test"))
      val serverRequest = expectServerRequest()
      serverRequest.request.method shouldBe extensionMethod
      serverRequest.sendResponse(HttpResponse())
      expectClientResponse().status should be(StatusCodes.OK)
    }

    "keep the connection usable after a request header exceeds the configured name length" in new TestSetup {
      override def serverSettings: ServerSettings = {
        val settings = super.serverSettings
        settings.withParserSettings(settings.parserSettings.withMaxHeaderNameLength(20))
      }

      // Exercise ordinary parser policy without relying on a change to the HPACK dynamic table.
      override def clientSettings: ClientConnectionSettings =
        super.clientSettings.mapHttp2Settings(_.withHpackIndexingPolicy((_, _) => true))

      override def handler: HttpRequest => Future[HttpResponse] = {
        val handleAccepted = super.handler
        request =>
          if (request.uri.path.toString == "/over-limit")
            Future.successful(HttpResponse(entity = "unexpected dispatch"))
          else handleAccepted(request)
      }

      try {
        // A valid field name one character longer than the server's local limit.
        sendClientRequest(
          HttpRequest(uri = "/over-limit", headers = List(headers.RawHeader("x-test-policy-example", "ok"))))
        val rejected = expectClientResponse()
        rejected.protocol shouldBe HttpProtocols.`HTTP/2.0`
        rejected.status shouldBe StatusCodes.BadRequest
        val rejectedBody = rejected.entity.toStrict(3.seconds).futureValue(timeout(4.seconds)).data.utf8String
        rejectedBody should include("configured limit of 20 characters")

        sendClientRequest(
          HttpRequest(uri = "/at-limit", headers = List(headers.RawHeader("x-test-policy-exampl", "ok"))))
        val serverRequest = expectServerRequest()
        serverRequest.request.uri.path.toString shouldBe "/at-limit"
        serverRequest.request.headers.exists(h => h.is("x-test-policy-exampl") && h.value == "ok") shouldBe true
        serverRequest.sendResponse(HttpResponse(entity = "policy accepted"))
        val accepted = expectClientResponse()
        accepted.protocol shouldBe HttpProtocols.`HTTP/2.0`
        accepted.status shouldBe StatusCodes.OK
        accepted.entity.toStrict(3.seconds).futureValue(timeout(4.seconds)).data.utf8String shouldBe "policy accepted"
      } finally {
        try clientRequestsOut.sendComplete()
        finally binding.terminate(1.second).futureValue(timeout(3.seconds))
      }
    }

    "return internal server error when handler future fails" in new TestSetup {
      sendClientRequest()
      val serverRequest = expectServerRequest()

      EventFilter[TE](message = "boom", occurrences = 1).intercept {
        serverRequest.promise.failure(TE("boom"))
        val response = expectClientResponse()
        response.status should be(StatusCodes.InternalServerError)
      }

      sendClientRequest()
      val nextServerRequest = expectServerRequest()
      nextServerRequest.sendResponse(HttpResponse())
      expectClientResponse().status should be(StatusCodes.OK)
    }

    "complete a concurrent request when another route fails" in new TestSetup {
      override def handler: HttpRequest => Future[HttpResponse] = {
        import Directives._
        val applicationHandler = super.handler
        Route.toFunction(extractRequest(request => complete(applicationHandler(request))))
      }

      def sendAndObserve(path: String): ServerRequest = {
        sendClientRequest(HttpRequest(uri = path).addAttribute(requestIdAttr, RequestId(path)))
        val observed = expectServerRequest()
        observed.request.uri.path.toString shouldBe path
        observed
      }

      try {
        val failing = sendAndObserve("/failing")
        val healthy = sendAndObserve("/healthy")

        // Both requests reached the application before either response was released.
        EventFilter[TE](occurrences = 1).intercept {
          failing.promise.failure(TE("application failure"))
          val response = expectClientResponse()
          response.attribute(requestIdAttr) shouldBe Some(RequestId("/failing"))
          response.status shouldBe StatusCodes.InternalServerError
          response.discardEntityBytes().future.futureValue
        }

        healthy.sendResponse(HttpResponse(entity = "healthy response"))
        val response = expectClientResponse()
        response.attribute(requestIdAttr) shouldBe Some(RequestId("/healthy"))
        response.status shouldBe StatusCodes.OK
        Unmarshal(response.entity).to[String].futureValue shouldBe "healthy response"
      } finally {
        try clientRequestsOut.sendComplete()
        finally binding.terminate(1.second).futureValue(timeout(3.seconds))
      }
    }

    "return internal server error when handler throws synchronously" in new TestSetup {
      override def handler: HttpRequest => Future[HttpResponse] = _ => throw TE("boom-sync")

      EventFilter[TE](message = "boom-sync", occurrences = 1).intercept {
        sendClientRequest()
        expectClientResponse().status should be(StatusCodes.InternalServerError)
      }
    }

    "preserve a modeled Cache-Control field and the 404 body over HTTP/1.1 and HTTP/2" in new TestSetup {
      import system.dispatcher

      override def serverSettings: ServerSettings = super.serverSettings.withEnableHttp2(true)

      override def handler: HttpRequest => Future[HttpResponse] = {
        import Directives._
        Route.toFunction {
          path("missing-report") {
            get {
              respondWithHeader(headers.`Cache-Control`(headers.CacheDirectives.`max-age`(60))) {
                complete(StatusCodes.NotFound, "Report not found")
              }
            }
          }
        }
      }

      def verifiedBody(protocol: HttpProtocol)(response: HttpResponse): Future[String] = {
        response.protocol shouldBe protocol
        response.status shouldBe StatusCodes.NotFound
        response.headers.count(_.is("cache-control")) shouldBe 1
        response.header[headers.`Cache-Control`].map(_.value) shouldBe Some("max-age=60")
        Unmarshal(response.entity).to[String]
      }

      try {
        val request = HttpRequest(uri = "/missing-report")
        sendClientRequest(request)
        verifiedBody(HttpProtocols.`HTTP/2.0`)(expectClientResponse()).futureValue shouldBe "Report not found"

        val body = Source.single(request)
          .via(clientConnectionBuilder.https())
          .mapAsync(1)(verifiedBody(HttpProtocols.`HTTP/1.1`))
          .runWith(Sink.head)
          .futureValue
        body shouldBe "Report not found"
      } finally {
        try clientRequestsOut.sendComplete()
        finally binding.terminate(1.second).futureValue(timeout(3.seconds))
      }
    }

    "preserve response metadata on a conditional HTTP/2 304" in {
      val tag = headers.ETag("tls-cache-v1")
      val policy = List[HttpHeader](
        headers.`Cache-Control`(headers.CacheDirectives.`max-age`(90)),
        headers.Expires(pekko.http.scaladsl.model.DateTime(2038, 2, 1, 12, 0, 0)),
        headers.`Content-Location`(Uri("/representations/tls-cache-v1")),
        headers.RawHeader("Vary", "Accept-Language"))

      new TestSetup {
        override def serverSettings: ServerSettings = super.serverSettings.withEnableHttp2(true)

        override def handler: HttpRequest => Future[HttpResponse] = {
          import Directives._
          Route.toFunction {
            path("cached-report") {
              get {
                respondWithHeaders(policy) {
                  conditional(tag.etag) {
                    complete("current TLS representation")
                  }
                }
              }
            }
          }
        }

        // RFC 9110 section 15.4.5: include the cache metadata the full response would have sent.
        def checkMetadata(response: HttpResponse): Unit = {
          val fields = List(
            "cache-control" -> "max-age=90",
            "etag" -> "\"tls-cache-v1\"",
            "expires" -> "Mon, 01 Feb 2038 12:00:00 GMT",
            "content-location" -> "/representations/tls-cache-v1")
          for ((name, value) <- fields) {
            withClue(s"$name: ") {
              response.headers.filter(_.is(name)).map(_.value) shouldBe List(value)
            }
          }
          response.headers.count(_.is("date")) shouldBe 1
          response.header[headers.Date] should not be empty
          val varyValues = response.headers.filter(_.is("vary")).map(_.value)
          varyValues.size shouldBe 1
          varyValues.head.equalsIgnoreCase("Accept-Language") shouldBe true
        }

        try {
          val request = HttpRequest(uri = "/cached-report")
          sendClientRequest(request)
          val full = expectClientResponse()
          val fullBody = full.entity.toStrict(3.seconds).futureValue
          full.protocol shouldBe HttpProtocols.`HTTP/2.0`
          full.status shouldBe StatusCodes.OK
          fullBody.data shouldBe ByteString("current TLS representation")
          checkMetadata(full)
          val receivedTag = full.header[headers.ETag].getOrElse(fail("Expected a modeled ETag on the 200 response"))
          sendClientRequest(request.addHeader(headers.`If-None-Match`(headers.EntityTagRange(receivedTag.etag))))
          val notModified = expectClientResponse()
          val emptyBody = notModified.entity.toStrict(3.seconds).futureValue
          notModified.protocol shouldBe HttpProtocols.`HTTP/2.0`
          notModified.status shouldBe StatusCodes.NotModified
          emptyBody.data shouldBe ByteString.empty
          checkMetadata(notModified)
        } finally {
          try clientRequestsOut.sendComplete()
          finally binding.terminate(1.second).futureValue(timeout(3.seconds))
        }
      }
    }

    "isolate an application-cancelled upload in direct HTTP/2 results" in {
      val http = Http()
      class WirePeer extends Http2FrameHpackSupport {
        val fromNet = TestPublisher.probe[ByteString]()
        val frameProbeDelegate = Http2FrameProbe()
        def sendBytes(bytes: ByteString): Unit = fromNet.sendNext(bytes)
      }
      val peer = new WirePeer
      val peerFlow = Flow.fromSinkAndSource(peer.sink, Source.fromPublisher(peer.fromNet))
      val binding = pekko.stream.scaladsl.Tcp(system).bindAndHandle(peerFlow, "127.0.0.1", 0).futureValue

      try {
        val connection = http.connectionTo("127.0.0.1").toPort(binding.localAddress.getPort)
          .http2WithPriorKnowledgeAndResult[AnyRef]()
        val requests = TestPublisher.probe[(HttpRequest, AnyRef)]()
        val responses = TestSubscriber.probe[(Try[HttpResponse], AnyRef)]()
        Source.fromPublisher(requests).via(connection).runWith(Sink.fromSubscriber(responses))

        try {
          responses.request(2)
          peer.expectBytes(Http2Protocol.ClientConnectionPreface)
          peer.expectSETTINGS()
          peer.sendFrame(FrameEvent.SettingsFrame(Nil))
          peer.sendFrame(FrameEvent.SettingsAckFrame(Nil))
          peer.expectSettingsAck()

          val uploadContext = new Object
          val healthyContext = new Object
          val upload = TestPublisher.probe[ByteString]()
          val entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))
          requests.sendNext(HttpRequest(method = HttpMethods.POST, uri = "/upload", entity = entity) -> uploadContext)

          val uploadHeaders = peer.decodeHeaders(peer.expectHeaderBlock(1, endStream = false)).toMap
          uploadHeaders(":method") shouldBe "POST"
          uploadHeaders(":path") shouldBe "/upload"

          requests.sendNext(HttpRequest(uri = "/healthy") -> healthyContext)
          val healthyHeaders = peer.decodeHeaders(peer.expectHeaderBlock(3, endStream = true)).toMap
          healthyHeaders(":method") shouldBe "GET"
          healthyHeaders(":path") shouldBe "/healthy"

          // Peer reads the first upload DATA chunk and resets only stream 1 with RST_STREAM(CANCEL).
          upload.sendNext(ByteString("first upload chunk"))
          peer.expectDATA(1, endStream = false, ByteString("first upload chunk"))
          peer.sendRST_STREAM(1, Http2Protocol.ErrorCode.CANCEL)

          val (uploadResult, returnedUploadContext) = responses.expectNext()
          (returnedUploadContext eq uploadContext) shouldBe true
          uploadResult match {
            case scala.util.Failure(closed: pekko.http.scaladsl.model.http2.PeerClosedStreamException) =>
              closed.numericErrorCode shouldBe 0x8
            case other =>
              fail(s"Expected an upload cancellation result, got $other")
          }
          upload.expectCancellation()

          peer.sendHEADERS(3, endStream = false, Seq(headers.RawHeader(":status", "200")))
          peer.sendDATA(3, endStream = true, ByteString("healthy response"))
          val (healthyResult, returnedHealthyContext) = responses.expectNext()
          (returnedHealthyContext eq healthyContext) shouldBe true
          healthyResult.isSuccess shouldBe true
          val response = healthyResult.get
          response.status shouldBe StatusCodes.OK
          Unmarshal(response.entity).to[String].futureValue shouldBe "healthy response"

          requests.sendComplete()
          responses.request(1).expectComplete()
        } finally {
          responses.cancel()
          peer.fromNet.sendComplete()
          peer.plainDataProbe.cancel()
        }
      } finally binding.unbind().futureValue(timeout(3.seconds))
    }
  }

  case class ServerRequest(request: HttpRequest, promise: Promise[HttpResponse]) {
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
  }
  class TestSetup {
    def serverSettings: ServerSettings = ServerSettings(system)
    def clientSettings: ClientConnectionSettings = ClientConnectionSettings(system)
    private lazy val serverRequestProbe = TestProbe()
    def handler: HttpRequest => Future[HttpResponse] = { req =>
      val p = Promise[HttpResponse]()
      serverRequestProbe.ref ! ServerRequest(req, p)
      p.future
    }
    lazy val binding =
      Http().newServerAt("localhost", 0)
        .enableHttps(ExampleHttpContexts.exampleServerContext)
        .withSettings(serverSettings)
        .bind(handler).futureValue
    lazy val clientConnectionBuilder =
      Http().connectionTo("pekko.example.org")
        .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)
        .withClientConnectionSettings(
          clientSettings.withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress)))
    lazy val clientFlow = clientConnectionBuilder.http2()
    lazy val clientRequestsOut = TestPublisher.probe[HttpRequest]()
    lazy val clientResponsesIn = TestSubscriber.probe[HttpResponse]()
    val clientConnection = connectClient(clientRequestsOut, clientResponsesIn)

    def connectClient(
        requests: TestPublisher.Probe[HttpRequest],
        responses: TestSubscriber.Probe[HttpResponse]): Future[Http.OutgoingConnection] =
      Source.fromPublisher(requests)
        .viaMat(clientFlow)(Keep.right)
        .to(Sink.fromSubscriber(responses))
        .run()

    // client-side
    def sendClientRequestWithEntityStream(
        requestId: String,
        method: HttpMethod = HttpMethods.POST,
        uri: Uri = Uri./,
        headers: Seq[HttpHeader] = Nil): TestPublisher.Probe[ByteString] = {
      val probe = TestPublisher.probe[ByteString]()
      sendClientRequest(
        HttpRequest(method, uri, headers,
          HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(probe)))
          .addAttribute(requestIdAttr, RequestId(requestId)))
      probe
    }
    def sendClientRequest(request: HttpRequest = HttpRequest()): Unit = clientRequestsOut.sendNext(request)
    def expectClientResponse(): HttpResponse = clientResponsesIn.requestNext()
    def expectClientResponseWithStream(): (HttpResponse, ByteStringSinkProbe) = {
      val res = expectClientResponse()
      val probe = ByteStringSinkProbe()
      res.entity.dataBytes.runWith(probe.sink)
      res -> probe
    }

    // server-side
    def expectServerRequest(): ServerRequest = serverRequestProbe.expectMsgType[ServerRequest]
  }

  "HTTP/2 client local admission retirement" should {
    for {
      (lastStreamId, tls) <- Seq((1, false), (3, false), (3, true))
      observed <- Seq(false, true)
    } {
      s"deliver every admitted response through a coupled application with limit $lastStreamId and TLS=$tls (observed=$observed)" in {
        val http = Http()
        val observedRequests = TestProbe()
        val observedResponses = TestProbe()
        val writerCompleted = Promise[Done]()
        val pending = Vector.newBuilder[Promise[HttpResponse]]
        val tail = Promise[ByteString]()
        val serverSettings = ServerSettings(system).withEnableHttp2(true).mapTimeouts(_.withIdleTimeout(Duration.Inf))
        val bindingBuilder = http.newServerAt("127.0.0.1", 0).withSettings(serverSettings)
        val binding =
          (if (tls) bindingBuilder.enableHttps(ExampleHttpContexts.exampleServerContext) else bindingBuilder).bind {
            request =>
              val reply = Promise[HttpResponse]()
              observedRequests.ref ! ServerRequest(request, reply)
              reply.future
          }.futureValue

        try {
          val transport = new ClientTransport {
            override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
                implicit actorSystem: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] =
              Flow[ByteString].watchTermination { (_, completion) =>
                completion.onComplete(_ => writerCompleted.trySuccess(Done))(ExecutionContext.parasitic)
              }.viaMat(ClientTransport.TCP.connectTo("127.0.0.1", port, settings)(actorSystem))(Keep.right)
          }
          val settings = ClientConnectionSettings(system).withIdleTimeout(Duration.Inf)
            .withStreamCancellationDelay(Duration.Zero)
            .withTransport(transport)
            .mapHttp2Settings(_.withCompletionTimeout(30.seconds))
          val connectionBuilder = http.connectionTo(if (tls) "pekko.example.org" else "127.0.0.1")
            .toPort(binding.localAddress.getPort)
            .withClientConnectionSettings(settings)
          val builder =
            if (tls) connectionBuilder.withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)
            else connectionBuilder
          val base =
            if (observed) {
              val flow =
                if (tls) Http2ClientConnection.http2(builder)
                else Http2ClientConnection.http2WithPriorKnowledge(builder)
              flow.get.mapMaterializedValue(c => (c.connection, Option(c.retirement)))
            } else {
              val flow = if (tls) builder.http2() else builder.http2WithPriorKnowledge()
              flow.mapMaterializedValue(c => (c, Option.empty[Future[Http2ClientConnection.Retirement]]))
            }
          val connection = base.addAttributes(Attributes(ClientStreamIds.Limit(lastStreamId)))
          val (((requestOne, stop), requests), (connected, notice)) =
            Flow.fromSinkAndSourceCoupledMat(retirementResponseSink(observedResponses), TestSource[HttpRequest]())(
              Keep.both)
              .joinMat(connection)(Keep.both).run()

          def admit(path: String, id: Int): ServerRequest = {
            requests.sendNext(HttpRequest(uri = path).addAttribute(requestIdAttr, RequestId(path)))
            val observed = observedRequests.expectMsgType[ServerRequest]
            pending += observed.promise
            observed.request.protocol shouldBe HttpProtocols.`HTTP/2.0`
            observed.request.uri.path.toString shouldBe path
            observed.request.attribute(Http2.streamId) shouldBe Some(id)
            observed
          }

          try {
            requestOne().futureValue shouldBe Done
            connected.futureValue.remoteAddress.getPort shouldBe binding.localAddress.getPort
            val earlier = if (lastStreamId == 3) Some(admit("/earlier", 1)) else None
            notice.foreach(_.isCompleted shouldBe false)
            val last = admit("/last", lastStreamId)
            notice.foreach(_.futureValue shouldBe Http2ClientConnection.StreamIdsExhausted)
            val firstBytes = ByteString("first ")
            val lastBytes = ByteString("last")
            last.sendResponse(HttpResponse(StatusCodes.Accepted,
              entity =
                HttpEntity(ContentTypes.`application/octet-stream`,
                  Source.single(firstBytes).concat(Source.future(tail.future)))))

            val streamed = observedResponses.expectMsgType[HttpResponse]
            streamed.status shouldBe StatusCodes.Accepted
            streamed.attribute(requestIdAttr) shouldBe Some(RequestId("/last"))
            streamed.entity.isChunked shouldBe true
            val body = streamed.entity.toStrict(3.seconds)
            tail.success(lastBytes)
            body.futureValue.data shouldBe (firstBytes ++ lastBytes)

            earlier.foreach { request =>
              request.sendResponse(HttpResponse(StatusCodes.NoContent,
                headers = List(headers.RawHeader("x-reply", "earlier response"))))
              // In this healthy connection the last active stream ends before its response is requested.
              // Observe the write lane ending before pulling the buffered no-content response; this
              // independent lifecycle probe cannot distinguish ordinary completion from cancellation.
              writerCompleted.future.futureValue(timeout(3.seconds)) shouldBe Done
              requestOne().futureValue shouldBe Done
              val response = observedResponses.expectMsgType[HttpResponse]
              response.status shouldBe StatusCodes.NoContent
              response.attribute(requestIdAttr) shouldBe Some(RequestId("/earlier"))
              response.header("x-reply").map(_.value) shouldBe Some("earlier response")
              response.entity.isKnownEmpty shouldBe true
            }
            // The producer is still open. Only successful output completion may shut down the coupled application.
            observedResponses.expectMsg(Done)
            requests.expectCancellation()
          } finally stop()
        } finally {
          tail.trySuccess(ByteString.empty)
          pending.result().foreach(_.trySuccess(HttpResponse()))
          binding.terminate(1.second).futureValue(timeout(3.seconds))
        }
      }
    }

    for ((mode, directive) <- Seq("Resume" -> Supervision.Resume, "Restart" -> Supervision.Restart)) {
      s"keep stream IDs and drain admitted responses after a local rendering failure under $mode" in {
        import system.dispatcher

        val http = Http()
        val observed = TestProbe()
        val dropped = Promise[Supervision.Directive]()
        val firstReply = Promise[HttpResponse]()
        val finalReply = Promise[HttpResponse]()
        val failure = new IllegalStateException("application header value unavailable")
        // This local application callback fails before any bytes from the dropped request can reach the peer.
        val localHeader = new headers.CustomHeader {
          override def name: String = "X-Local"
          override def value: String = throw failure
          override def renderInRequests: Boolean = true
          override def renderInResponses: Boolean = false
        }

        val serverSettings = ServerSettings(system).withEnableHttp2(true)
        val binding = http.newServerAt("127.0.0.1", 0).withSettings(serverSettings).bind { request =>
          val path = request.uri.path.toString
          observed.ref ! ((request.protocol, path, request.attribute(Http2.streamId)))
          path match {
            case "/first" => firstReply.future
            case "/last"  => finalReply.future
            case _        => Future.successful(HttpResponse(StatusCodes.NotFound))
          }
        }.futureValue

        def request(path: String): HttpRequest =
          HttpRequest(uri = path).addAttribute(requestIdAttr, RequestId(path))

        try {
          val supervision = ActorAttributes.supervisionStrategy {
            case ex if ex eq failure =>
              val _ = dropped.trySuccess(directive)
              directive
            case _ => Supervision.Stop
          }
          val connection = http.connectionTo("127.0.0.1").toPort(binding.localAddress.getPort).http2WithPriorKnowledge()
            .addAttributes(Attributes(ClientStreamIds.Limit(3)).and(supervision))
          val ((requests, _), responses) = TestSource[HttpRequest]()
            .viaMat(connection)(Keep.both)
            .mapAsync(1) { response =>
              response.entity.toStrict(3.seconds).map { entity =>
                (response.attribute(requestIdAttr), response.status, entity.data)
              }
            }
            .toMat(Sink.seq)(Keep.both).run()

          requests.sendNext(request("/first"))
          observed.expectMsg((HttpProtocols.`HTTP/2.0`, "/first", Some(1)))
          requests.sendNext(request("/drop").addHeader(localHeader))
          dropped.future.futureValue shouldBe directive

          requests.sendNext(request("/last"))
          observed.expectMsg((HttpProtocols.`HTTP/2.0`, "/last", Some(3)))
          responses.isCompleted shouldBe false
          requests.sendComplete()

          firstReply.success(HttpResponse(entity = "first response"))
          finalReply.success(HttpResponse(StatusCodes.Accepted, entity = "last response"))
          responses.futureValue should contain theSameElementsAs Seq(
            (Some(RequestId("/first")), StatusCodes.OK, ByteString("first response")),
            (Some(RequestId("/last")), StatusCodes.Accepted, ByteString("last response")))
        } finally {
          firstReply.trySuccess(HttpResponse(StatusCodes.NoContent))
          finalReply.trySuccess(HttpResponse(StatusCodes.NoContent))
          binding.terminate(1.second).futureValue
        }
      }
    }

    "complete the opt-in result without retirement on a normally closed connection" in {
      val http = Http()
      val binding = http.newServerAt("127.0.0.1", 0)
        .bindSync(_ => HttpResponse(StatusCodes.NoContent)).futureValue
      try {
        val flow = Http2ClientConnection.http2WithPriorKnowledge(
          http.connectionTo("127.0.0.1").toPort(binding.localAddress.getPort)).get
          .addAttributes(Attributes(ClientStreamIds.Limit(3)))
        def connect(path: String) = Source.single(HttpRequest(uri = path))
          .viaMat(flow)(Keep.right)
          .toMat(Sink.seq)(Keep.both)
          .run()

        val first = connect("/one")
        val second = connect("/two")
        (first._1.retirement eq second._1.retirement) shouldBe false
        Seq(first, second).foreach { case (control, response) =>
          response.futureValue.map(_.status) shouldBe Seq(StatusCodes.NoContent)
          control.retirement.futureValue shouldBe Http2ClientConnection.NotRetired
        }
      } finally binding.terminate(1.second).futureValue
    }

    for (termination <- Seq("local upload failure", "peer reset during upload", "peer reset after upload completion")) {
      s"deliver a queued response before a retiring request's $termination" in
      withIsolatedRetirementStages { retirementMaterializer =>
        val frames = Http2FrameProbe()
        val fromPeer = TestPublisher.probe[ByteString]()
        val peer = new Http2FrameHpackSupport {
          override def frameProbeDelegate: Http2FrameProbe = frames
          override def sendBytes(bytes: ByteString): Unit = fromPeer.sendNext(bytes)
        }
        val opened = new AtomicInteger()
        val transport = new ClientTransport {
          override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
              implicit actorSystem: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] =
            Flow.fromSinkAndSource(frames.sink, Source.fromPublisher(fromPeer)).mapMaterializedValue { _ =>
              val _ = opened.incrementAndGet()
              val local = new InetSocketAddress(0)
              val remote = InetSocketAddress.createUnresolved(host, port)
              Future.successful(Http.OutgoingConnection(local, remote))
            }
        }

        val settings = ClientConnectionSettings(system).withTransport(transport)
          .withIdleTimeout(Duration.Inf)
          .withStreamCancellationDelay(Duration.Zero)
          .mapHttp2Settings(_.withCompletionTimeout(30.seconds))
        val client = Http2ClientConnection.http2WithPriorKnowledge(
          Http().connectionTo("example.test").withClientConnectionSettings(settings)).get
          .addAttributes(Attributes(ClientStreamIds.Limit(3)))
        val observed = TestProbe()
        val (((requestOne, stop), requests), control) =
          Flow.fromSinkAndSourceCoupledMat(retirementResponseSink(observed), TestSource[HttpRequest]())(Keep.both)
            .joinMat(client)(Keep.both).run()(retirementMaterializer)
        val earlier = RequestId("/healthy")
        val prefix = ByteString("ordinary upload")
        val uploadTail = Promise[ByteString]()
        val failure = new IllegalStateException("application upload stopped")
        try {
          peer.expectBytes(Http2Protocol.ClientConnectionPreface)
          peer.expectSETTINGS()
          peer.sendFrame(SettingsFrame(Nil))
          peer.sendFrame(SettingsAckFrame(Nil))
          peer.expectSettingsAck()

          requests.sendNext(HttpRequest(uri = "/healthy").addAttribute(requestIdAttr, earlier))
          (peer.expectDecodedResponseHEADERSPairs(1) should contain).allOf(":method" -> "GET", ":path" -> "/healthy")
          control.retirement.isCompleted shouldBe false
          val entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`,
            Source.single(prefix).concat(Source.future(uploadTail.future)))
          requests.sendNext(HttpRequest(HttpMethods.POST, "/upload", entity = entity))
          (peer.expectDecodedResponseHEADERSPairs(3, endStream = false) should contain).allOf(
            ":method" -> "POST", ":path" -> "/upload")
          peer.expectDATAFrame(3) shouldBe (false -> prefix)
          control.retirement.futureValue shouldBe Http2ClientConnection.StreamIdsExhausted
          if (termination == "peer reset after upload completion") {
            uploadTail.success(ByteString.empty)
            peer.expectDATA(3, endStream = true, ByteString.empty)
          }

          // The sink has not requested a response. An ACK proves the codec saw the preceding final headers.
          peer.sendHEADERS(1, endStream = true,
            Seq(headers.RawHeader(":status", "200"),
              headers.RawHeader("x-retirement-result", "healthy")))
          val ping = ByteString("get-ack!")
          peer.sendFrame(PingFrame(ack = false, ping))
          peer.expect[PingFrame]() shouldBe PingFrame(ack = true, ping)

          if (termination == "local upload failure") {
            EventFilter[IllegalStateException](pattern = "Substream 3 failed with .*", occurrences = 1).intercept {
              val _ = uploadTail.failure(failure)
              peer.expectRST_STREAM(3, Http2Protocol.ErrorCode.INTERNAL_ERROR)
            }
          } else peer.sendRST_STREAM(3, Http2Protocol.ErrorCode.CANCEL)
          peer.expectComplete()

          requestOne().futureValue shouldBe Done
          val response = observed.expectMsgType[HttpResponse]
          response.status shouldBe StatusCodes.OK
          response.attribute(requestIdAttr) shouldBe Some(earlier)
          response.header("x-retirement-result").map(_.value) shouldBe Some("healthy")
          response.entity.isKnownEmpty shouldBe true
          val _ = requestOne()
          val reported = observed.expectMsgType[scala.util.Failure[?]]
          if (termination == "local upload failure") (reported.exception eq failure) shouldBe true
          else {
            val cancelled = reported.exception.asInstanceOf[PeerClosedStreamException]
            cancelled.streamId shouldBe 3
            cancelled.numericErrorCode shouldBe Http2Protocol.ErrorCode.CANCEL.id
          }
          requests.expectCancellation()
          opened.get() shouldBe 1
        } finally {
          stop()
          uploadTail.trySuccess(ByteString.empty)
          fromPeer.sendComplete()
          frames.plainDataProbe.cancel()
        }
      }
    }

    "report the retirement deadline instead of successful EOF when a final response is still outstanding" in {
      val http = Http()
      val handled = Promise[Done]()
      val withheld = Promise[HttpResponse]()
      val binding = http.newServerAt("127.0.0.1", 0).bind { _ =>
        val _ = handled.trySuccess(Done)
        withheld.future
      }.futureValue
      try {
        val settings = ClientConnectionSettings(system).mapHttp2Settings(_.withCompletionTimeout(1.second))
        val flow = Http2ClientConnection.http2WithPriorKnowledge(
          http.connectionTo("127.0.0.1").toPort(binding.localAddress.getPort).withClientConnectionSettings(
            settings)).get
          .addAttributes(Attributes(ClientStreamIds.Limit(1)))
        val (control, result) = Source.single(HttpRequest(uri = "/wait-for-final-headers"))
          .viaMat(flow)(Keep.right)
          .toMat(Sink.seq)(Keep.both)
          .run()
        handled.future.futureValue shouldBe Done
        control.retirement.futureValue shouldBe Http2ClientConnection.StreamIdsExhausted
        result.failed.futureValue shouldBe a[java.util.concurrent.TimeoutException]
      } finally {
        withheld.trySuccess(HttpResponse(StatusCodes.NoContent))
        binding.terminate(1.second).futureValue
      }
    }

    "fail the entity rather than an already delivered response at the retirement deadline" in {
      val clientConfig = ConfigFactory.parseString(s"""
        pekko.actor.provider = local
        pekko.scheduler.implementation = "${classOf[ExplicitlyTriggeredScheduler].getName}"
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        pekko.coordinated-shutdown.run-by-jvm-shutdown-hook = off
        """).withFallback(system.settings.config)
      val clientSystem = ActorSystem("http2-retirement-entity-clock", clientConfig)
      try {
        val clientMaterializer = SystemMaterializer(clientSystem).materializer
        val scheduler = clientSystem.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler]
        val completionTimeout = 1.second
        val tail = Promise[ByteString]()
        val seen = Promise[HttpResponse]()
        val binding = Http().newServerAt("127.0.0.1", 0).bindSync { _ =>
          HttpResponse(StatusCodes.Accepted,
            entity = HttpEntity(ContentTypes.`application/octet-stream`,
              Source.single(ByteString("prefix")).concat(Source.future(tail.future))))
        }.futureValue
        try {
          val settings =
            ClientConnectionSettings(clientSystem).mapHttp2Settings(_.withCompletionTimeout(completionTimeout))
          val flow = Http2ClientConnection.http2WithPriorKnowledge(
            Http()(clientSystem).connectionTo("127.0.0.1").toPort(binding.localAddress.getPort)
              .withClientConnectionSettings(settings)).get
            .addAttributes(Attributes(ClientStreamIds.Limit(1)))
          val (control, responsesDone) = Source.single(HttpRequest(uri = "/wait-for-body"))
            .viaMat(flow)(Keep.right)
            .toMat(Sink.foreach[HttpResponse] { response =>
              val _ = seen.trySuccess(response)
            })(Keep.both)
            .run()(clientMaterializer)

          val response = seen.future.futureValue
          response.status shouldBe StatusCodes.Accepted
          control.retirement.futureValue shouldBe Http2ClientConnection.StreamIdsExhausted
          val consumed = ByteStringSinkProbe()(clientSystem)
          val observed = response.entity.transformDataBytes(Flow[ByteString].alsoTo(consumed.sink))
          val strictEntity = observed.toStrict(5.seconds)(clientMaterializer)
          consumed.expectUtf8EncodedString("prefix")
          strictEntity.value shouldBe None
          // The actual retirement signal follows timer registration. Advance only after seeing the response.
          scheduler.timePasses(completionTimeout)
          strictEntity.failed.futureValue shouldBe a[java.util.concurrent.TimeoutException]
          responsesDone.futureValue shouldBe Done
        } finally {
          tail.trySuccess(ByteString.empty)
          binding.terminate(1.second).futureValue
        }
      } finally TestKit.shutdownActorSystem(clientSystem, verifySystemShutdown = true)
    }
  }

  private def withIsolatedRetirementStages[T](body: Materializer => T): T = {
    // assertAllStagesStopped stops existing children first. Do not stop stages from other tests.
    val retirementMaterializer = Materializer.createMaterializer(system)
    try StreamTestKit.assertAllStagesStopped(body(retirementMaterializer))(retirementMaterializer)
    finally retirementMaterializer.shutdown()
  }

  private def retirementResponseSink(observer: TestProbe)
      : Sink[HttpResponse, (() => Future[Done], () => Unit)] =
    // Avoid a publisher boundary with prefetch: only this callback starts response demand.
    Sink.fromGraph(new GraphStageWithMaterializedValue[SinkShape[HttpResponse], (() => Future[Done], () => Unit)] {
      private val input = Inlet[HttpResponse]("RetirementResponseSink.in")
      override val shape: SinkShape[HttpResponse] = SinkShape(input)

      override def createLogicAndMaterializedValue(attributes: Attributes)
          : (GraphStageLogic, (() => Future[Done], () => Unit)) = {
        final class Logic extends GraphStageLogic(shape) with InHandler {
          val requestOne = getAsyncCallback[Unit](_ => pull(input))
          val stop = getAsyncCallback[Unit](_ => completeStage())
          setHandler(input, this)
          override def onPush(): Unit = observer.ref ! grab(input)
          override def onUpstreamFinish(): Unit = {
            observer.ref ! Done
            completeStage()
          }
          override def onUpstreamFailure(ex: Throwable): Unit = {
            observer.ref ! scala.util.Failure(ex)
            failStage(ex)
          }
        }
        val logic = new Logic
        (logic, (() => logic.requestOne.invokeWithFeedback(()), () => logic.stop.invoke(())))
      }
    })
}
