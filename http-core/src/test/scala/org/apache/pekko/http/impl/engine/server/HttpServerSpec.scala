/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.engine.server

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.ActorSystem
import pekko.event.LoggingAdapter
import pekko.http.{ IllegalRequestContext, ParsingErrorHandler }
import pekko.http.impl.engine.parsing.ParserOutput
import pekko.http.impl.engine.rendering.RenderSupport
import pekko.http.impl.engine.ws.ByteStringSinkProbe
import pekko.http.impl.util._
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.Http.ServerLayer
import pekko.http.scaladsl.model.HttpEntity._
import pekko.http.scaladsl.model.HttpMethods._
import pekko.http.scaladsl.model.MediaTypes._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.model.ws.{ Message, TextMessage, WebSocketRequest }
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.TLSProtocol.{ SslTlsInbound, SslTlsOutbound }
import pekko.stream.scaladsl._
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.stream.testkit._
import pekko.stream.{ Attributes, Materializer, Outlet, SourceShape }
import pekko.stream.stage.GraphStage
import pekko.stream.stage.GraphStageLogic
import pekko.testkit._
import pekko.util.ByteString
import org.scalatest.Inside

import java.io.{ BufferedReader, InputStreamReader }
import java.net.{ InetAddress, InetSocketAddress, Socket }
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicInteger
import scala.annotation.tailrec
import scala.collection.mutable.ListBuffer
import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration._
import scala.reflect.ClassTag
import scala.util.{ Random, Using }
import scala.util.control.NoStackTrace

object TestParsingErrorHandler extends ParsingErrorHandler {
  override def handle(
      status: StatusCode, error: ErrorInfo, log: LoggingAdapter, settings: ServerSettings): HttpResponse =
    HttpResponse(StatusCodes.ImATeapot, entity = HttpEntity("Tea hea"))
}

/** Renders what the handler was told about the request that was rejected */
object ContextReportingParsingErrorHandler extends ParsingErrorHandler {
  override def handle(
      status: StatusCode, error: ErrorInfo, log: LoggingAdapter, settings: ServerSettings): HttpResponse =
    HttpResponse(status, entity = HttpEntity("no context"))

  override def handle(status: StatusCode, error: ErrorInfo, log: LoggingAdapter, settings: ServerSettings,
      context: IllegalRequestContext): HttpResponse =
    HttpResponse(status,
      entity = HttpEntity(
        s"${context.method.map(_.value).getOrElse("-")} ${context.rawRequestTarget.getOrElse("-")} " +
        s"${context.protocol.map(_.value).getOrElse("-")}"))
}

class HttpServerSpec extends PekkoSpec(
      """pekko.loggers = ["org.apache.pekko.http.impl.util.SilenceAllTestEventListener"]
     pekko.loglevel = DEBUG
     pekko.http.server.log-unencrypted-network-bytes = 100
     pekko.http.server.request-timeout = infinite
  """) with Inside with WithLogCapturing { spec =>
  implicit val materializer: Materializer = Materializer(system)

  private val exampleProtocol = Http1UpgradeProtocol("example-probe")

  "The server implementation" should {
    "deliver an empty request as soon as all headers are received" in assertAllStagesStopped(new TestSetup {
      send("""GET / HTTP/1.1
             |Host: example.com
             |
             |""")

      expectRequest().mapHeaders(_.filterNot(_.is("timeout-access"))) shouldEqual HttpRequest(
        uri = "http://example.com/", headers = List(Host("example.com")))

      shutdownBlueprint()
    })

    "deliver a PUT with its request target and relative Content-Location intact" in
    assertAllStagesStopped(new TestSetup {
      try {
        send("""PUT /documents/current HTTP/1.1
               |Host: example.test
               |Content-Location: previous
               |Content-Type: text/plain; charset=UTF-8
               |Content-Length: 11
               |
               |replacement""")

        val request = expectRequest()
        request.method shouldBe PUT
        request.uri.toString shouldBe "http://example.test/documents/current"
        request.header[`Content-Location`].map(_.uri.toString) shouldBe Some("previous")
        val body = request.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated)
        body.data shouldBe ByteString("replacement")

        simpleResponse()
      } finally shutdownBlueprint()
    })

    for {
      captureRaw <- Seq(false, true)
      (target, path) <- Seq("*" -> Uri.Path.Empty, "/" -> Uri.Path./)
    } {
      s"derive the HTTP/1.1 OPTIONS authority from Host (target=$target, raw capture=$captureRaw)" in
      assertAllStagesStopped(new TestSetup {
        override def settings: ServerSettings = super.settings.withRawRequestUriHeader(captureRaw)

        try {
          send(s"""OPTIONS $target HTTP/1.1
                  |Host: example.test:8080
                  |
                  |""")

          val request = expectRequest()
          request.method shouldBe OPTIONS
          request.uri shouldBe Uri(s"http://example.test:8080$path")
          request.uri.path shouldBe path
          request.uri.rawQueryString shouldBe None
          request.header[Host] shouldBe Some(Host("example.test", 8080))
          request.header[`Raw-Request-URI`].map(_.uri) shouldBe (if (captureRaw) Some(target) else None)
          simpleResponse()
        } finally shutdownBlueprint()
      })
    }

    // RFC 9112 section 9.6: a server must not process any further requests on a connection after a close option
    "not deliver a request that follows a request with `Connection: close`" should {
      def test(pipeliningLimit: Int, firstRequest: String) =
        assertAllStagesStopped(new TestSetup {
          override def settings = super.settings.withPipeliningLimit(pipeliningLimit)

          requests.request(2)
          send(firstRequest +
            """GET /second HTTP/1.1
              |Host: example.com
              |
              |""".stripMarginWithNewline("\r\n"))

          requests.expectNext().uri shouldEqual Uri("http://example.com/first")
          requests.expectNoMessage(50.millis)
          responses.sendNext(HttpResponse(entity = "first"))
          expectResponseWithWipedDate(
            """HTTP/1.1 200 OK
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: close
              |Content-Type: text/plain; charset=UTF-8
              |Content-Length: 5
              |
              |first""")
          netOut.expectComplete()
          requests.expectError() // and no second request before that
          netIn.sendComplete()
        })
      for (limit <- Seq(1, 2)) {
        s"without an entity (pipelining limit $limit)" in
        test(limit, "GET /first HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n")

        s"with a strict entity (pipelining limit $limit)" in
        test(limit,
          "POST /first HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\nContent-Length: 3\r\n\r\nabc")
      }
    }

    // The client is still connected, and reads the response, when the server has read the last request
    "not complete the requests while it sends the response to a request that closes the connection" should {
      def test(requestHead: String, requestBody: String, chunkedResponse: Boolean) =
        assertAllStagesStopped(new TestSetup {
          requests.request(2)
          send(requestHead)
          send(requestBody)

          val request = requests.expectNext()
          val body = request.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).awaitResult(3.seconds.dilated)
          body.utf8String shouldEqual "abc"

          val data = TestPublisher.probe[ByteString]()
          responses.sendNext(HttpResponse(entity =
            HttpEntity.Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, Source.fromPublisher(data))))
          expectResponseWithWipedDate(
            s"""HTTP/1.1 200 OK
               |Server: pekko-http/test
               |Date: XXXX
               |Connection: close
               |${if (chunkedResponse) "Transfer-Encoding: chunked\n" else ""}Content-Type: text/plain; charset=UTF-8
               |
               |""")
          data.sendNext(ByteString("one"))
          netOut.expectUtf8EncodedString(if (chunkedResponse) "3\r\none\r\n" else "one")

          // the server is asked for the next request as soon as the response is started
          requests.expectNoMessage(100.millis.dilated)

          data.sendNext(ByteString("two"))
          netOut.expectUtf8EncodedString(if (chunkedResponse) "3\r\ntwo\r\n" else "two")
          data.sendComplete()
          if (chunkedResponse) netOut.expectUtf8EncodedString("0\r\n\r\n")
          netOut.expectComplete()
          requests.expectError()
          netIn.sendComplete()
        })

      "with a fixed-length entity that comes after the header" in
      test("POST /first HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\nContent-Length: 3\r\n\r\n", "abc",
        chunkedResponse = true)

      "with a chunked entity" in
      test("POST /first HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\nTransfer-Encoding: chunked\r\n\r\n",
        "3\r\nabc\r\n0\r\n\r\n", chunkedResponse = true)

      "with the fixed-length entity of an HTTP/1.0 request that comes after the header" in
      test("POST /first HTTP/1.0\r\nHost: example.com\r\nContent-Length: 3\r\n\r\n", "abc", chunkedResponse = false)
    }

    "deliver one pending request per response when the HTTP/1 pipelining limit is reached" in
    assertAllStagesStopped(new TestSetup {
      override def settings = super.settings.withPipeliningLimit(2)

      val paths = List("/first", "/second", "/third", "/fourth")
      val input = paths.map(path => s"GET $path HTTP/1.1\nHost: example.com\n\n").mkString

      try {
        // Demand for all four requests is already present; only the HTTP pipeline should bound delivery.
        requests.request(paths.size.toLong)
        send(input)
        requests.expectNextN(2).map(_.uri.path.toString) shouldEqual paths.take(2)
        paths.drop(2).foreach { path =>
          expectNoRequest(100.millis.dilated)
          simpleResponse()
          requests.expectNext().uri.path.toString shouldEqual path
        }
        simpleResponse()
        simpleResponse()
      } finally {
        closeNetworkInput()
        requests.cancel()
        responses.sendComplete()
        netOut.cancel()
      }
    })

    "deliver a normal request when its optional protocol upgrade is unsupported" in assertAllStagesStopped(
      new TestSetup {
        send("""GET /hello HTTP/1.1
               |Host: example.com
               |Connection: Upgrade
               |Upgrade: example-protocol
               |
               |""")

        val request = expectRequest()
        request.method shouldBe GET
        request.uri shouldBe Uri("http://example.com/hello")
        request.header[Connection].exists(_.hasUpgrade) shouldBe true
        request.header[Upgrade].map(_.protocols) shouldBe Some(Seq(UpgradeProtocol("example-protocol")))
        request.attribute(AttributeKeys.webSocketUpgrade) shouldBe None
        request.entity.isKnownEmpty shouldBe true

        responses.sendNext(HttpResponse(entity = "ordinary"))
        expectResponseWithWipedDate(
          """HTTP/1.1 200 OK
            |Server: pekko-http/test
            |Date: XXXX
            |Content-Type: text/plain; charset=UTF-8
            |Content-Length: 8
            |
            |ordinary""")

        shutdownBlueprint()
      })

    "accept a registered HTTP/1.1 OPTIONS upgrade at the request boundary" in
    assertAllStagesStopped(new CustomUpgradeTestSetup {
      val materializations = new AtomicInteger
      try {
        val offer = optionsOffer
        val split = offer.indexOfSlice(ByteString("Connection:"))
        send(offer.take(split))
        // Keep one complete protocol line with the final header chunk to exercise the parser handoff.
        send(offer.drop(split) ++ ByteString("capability?\n"))
        val request = expectRequest()
        val upgrade = Http1ProtocolUpgrade.fromRequest(request)
        upgrade should not be empty
        val response = upgrade.get.accept { original =>
          original.method shouldBe OPTIONS
          original.protocol shouldBe HttpProtocols.`HTTP/1.1`
          original.uri shouldBe Uri("http://example.com/capabilities")
          original.header[Connection].exists(_.hasUpgrade) shouldBe true
          original.header[Upgrade].map(_.protocols) shouldBe Some(Seq(UpgradeProtocol("EXAMPLE-PROBE")))
          original.entity.isKnownEmpty shouldBe true

          // Answer the original OPTIONS before waiting for any new protocol message.
          Flow[ByteString]
            .via(Framing.delimiter(ByteString("\n"), maximumFrameLength = 64))
            .take(2)
            .map(bytes => ByteString("echo: ") ++ bytes)
            .prepend(Source.single(ByteString(s"features for ${original.uri.path}: echo")))
            .mapMaterializedValue { value =>
              materializations.incrementAndGet()
              value
            }
        }
        responses.sendNext(response.addHeader(RawHeader("X-Upgrade-Feature", "echo")))
        expectResponseWithWipedDate(
          """HTTP/1.1 101 Switching Protocols
            |Upgrade: example-probe
            |X-Upgrade-Feature: echo
            |Server: pekko-http/test
            |Date: XXXX
            |Connection: Upgrade
            |
            |""")
        requests.expectComplete()
        netOut.expectUtf8EncodedString("features for /capabilities: echo")
        netOut.expectUtf8EncodedString("echo: capability?")
        send(ByteString("status\n"))
        netOut.expectUtf8EncodedString("echo: status")
        netOut.expectComplete()
        materializations.get() shouldBe 1
      } finally {
        try closeNetworkInput()
        finally {
          try netOut.cancel()
          finally requests.cancel()
        }
      }
    })

    "resume ordinary HTTP on the same connection after declining a registered OPTIONS upgrade" in
    assertAllStagesStopped(new CustomUpgradeTestSetup {
      offerProtocol()
      val request = expectRequest()
      request.method shouldBe OPTIONS
      val proposed = Http1ProtocolUpgrade.fromRequest(request).get
        .accept(_ => fail("a declined handler must not be created"))
      responses.sendNext(proposed.withStatus(StatusCodes.OK))
      expectResponseWithWipedDate(
        """HTTP/1.1 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Content-Length: 0
          |
          |""")

      send("""GET /next HTTP/1.1
             |Host: example.com
             |
             |""")
      val next = expectRequest()
      next.uri shouldBe Uri("http://example.com/next")
      Http1ProtocolUpgrade.fromRequest(next) shouldBe None
      simpleResponse()
      shutdownBlueprint()
    })

    "resume buffered ordinary HTTP after declining an OPTIONS * offer" in
    assertAllStagesStopped(new CustomUpgradeTestSetup {
      val nextRequest = ByteString("""GET /next HTTP/1.1
                                   |Host: example.com
                                   |
                                   |""".stripMarginWithNewline("\r\n"))
      send(optionsOfferFor("*") ++ nextRequest)
      val request = expectRequest()
      request.method shouldBe OPTIONS
      request.uri.path shouldBe Uri.Path.Empty
      val upgrade = Http1ProtocolUpgrade.fromRequest(request).get
      upgrade.protocol.name shouldBe "example-probe"
      upgrade.protocol.version shouldBe None
      val proposed = upgrade.accept(_ => fail("a declined handler must not be created"))
      responses.sendNext(proposed.withStatus(StatusCodes.OK))
      expectResponseWithWipedDate(
        """HTTP/1.1 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Content-Length: 0
          |
          |""")

      val next = expectRequest()
      next.method shouldBe GET
      next.uri shouldBe Uri("http://example.com/next")
      Http1ProtocolUpgrade.fromRequest(next) shouldBe None
      simpleResponse()
      shutdownBlueprint()
    })

    "drain buffered HTTP after the peer closes its input during a declined custom offer" in {
      val transportReadClosed = Promise[pekko.Done]()
      assertAllStagesStopped(new CustomUpgradeTestSetup {
        override def modifyServer(server: ServerLayer): ServerLayer = {
          val read = Flow[SslTlsInbound].watchTermination(Keep.right)
          val transport = BidiFlow.fromFlowsMat(Flow[SslTlsOutbound], read)(Keep.right)
          super.modifyServer(server).atopMat(transport) { (materialized, readClosed) =>
            transportReadClosed.completeWith(readClosed)
            materialized
          }
        }

        val nextRequest = ByteString("""GET /status HTTP/1.1
                                     |Host: example.com
                                     |
                                     |""".stripMarginWithNewline("\r\n"))
        try {
          send(optionsOfferFor("*") ++ nextRequest)
          val request = expectRequest()
          request.method shouldBe OPTIONS
          request.uri.path shouldBe Uri.Path.Empty
          val offer = Http1ProtocolUpgrade.fromRequest(request).get
          offer.protocol.name shouldBe "example-probe"
          offer.protocol.version shouldBe None

          closeNetworkInput()
          // Observe transport EOF before declining, without assuming the parser callback ordering.
          transportReadClosed.future.futureValue
          val proposed = offer.accept(_ => fail("a declined handler must not be created"))
          responses.sendNext(proposed.withStatus(StatusCodes.OK))
          expectResponseWithWipedDate(
            """HTTP/1.1 200 OK
              |Server: pekko-http/test
              |Date: XXXX
              |Content-Length: 0
              |
              |""")

          val next = expectRequest()
          next.method shouldBe GET
          next.uri shouldBe Uri("http://example.com/status")
          // As with an ordinary connection, answer its last request before asking for the next one.
          responses.sendNext(HttpResponse(entity = "still HTTP"))
          expectResponseWithWipedDate(
            """HTTP/1.1 200 OK
              |Server: pekko-http/test
              |Date: XXXX
              |Content-Type: text/plain; charset=UTF-8
              |Content-Length: 10
              |
              |still HTTP""")
          requests.request(1)
          requests.expectComplete()
          netOut.expectComplete()
        } finally {
          responses.sendComplete()
          requests.cancel()
          netOut.cancel()
        }
      })
    }

    "keep a custom HTTP/1.1 OPTIONS offer in HTTP when the connection has not opted in" in
    assertAllStagesStopped(new TestSetup {
      sendOptionsOffer(this)
      val request = expectRequest()
      request.method shouldBe OPTIONS
      request.header[Upgrade].map(_.protocols) shouldBe Some(Seq(UpgradeProtocol("EXAMPLE-PROBE")))
      Http1ProtocolUpgrade.fromRequest(request) shouldBe None
      simpleResponse()
      shutdownBlueprint()
    })

    "not offer a registered upgrade for an HTTP/1.0 OPTIONS request" in
    assertAllStagesStopped(new CustomUpgradeTestSetup {
      send(ByteString(optionsOffer.utf8String.replace("HTTP/1.1", "HTTP/1.0")
        .replace("Connection: Upgrade", "Connection: Upgrade, keep-alive")))
      val request = expectRequest()
      request.header[Upgrade].map(_.protocols) shouldBe Some(Seq(UpgradeProtocol("EXAMPLE-PROBE")))
      Http1ProtocolUpgrade.fromRequest(request) shouldBe None
      responses.sendNext(HttpResponse())
      expectResponseWithWipedDate(
        """HTTP/1.1 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Connection: Keep-Alive
          |Content-Length: 0
          |
          |""")
      shutdownBlueprint()
    })

    "return retained input to the HTTP owner only once when declining an upgrade" in {
      val originalInput = ByteString("uninterpreted retained data")
      val decisions = ListBuffer.empty[Http1Upgrade.ParserDecision]
      val boundary = new Http1Upgrade.Boundary(exampleProtocol, originalInput,
        decision => {
          decisions += decision
          ()
        })

      val normalResponse = HttpResponse()
      Http1Upgrade.decide(Some(boundary), normalResponse, canSwitch = true) shouldBe normalResponse
      boundary.decline()
      decisions.toList shouldBe List(Http1Upgrade.ContinueHttp(originalInput))
    }

    "deliver retained input before live input only to the committed protocol owner" in assertAllStagesStopped {
      val first = ByteString("initial protocol capabilities")
      val next = ByteString("subsequent protocol message")
      val decision = Promise[Http1Upgrade.ParserDecision]()
      val boundary = new Http1Upgrade.Boundary(exampleProtocol, first,
        result => {
          val _ = decision.trySuccess(result)
        })
      val request = Http1Upgrade.attachOffer(HttpRequest(OPTIONS, "/capabilities")
        .addAttribute(Http1Upgrade.boundaryKey, boundary))
      val intent = Http1ProtocolUpgrade.fromRequest(request).get.accept(_ => Flow[ByteString])
      val accepted = Http1Upgrade.decide(Some(boundary), intent, canSwitch = true)
      accepted.status shouldBe StatusCodes.SwitchingProtocols
      decision.isCompleted shouldBe false
      boundary.decline()
      decision.isCompleted shouldBe false

      val selected = accepted.header[UpgradeToOtherProtocolResponseHeader].get
      Source.single(next).via(selected.handler).runWith(Sink.seq).futureValue shouldBe Seq(first, next)
      decision.future.futureValue shouldBe Http1Upgrade.SwitchCommitted
    }

    "reject null protocol registrations and null upgrade handler factories" in {
      intercept[NullPointerException](Http1Upgrade.Registration.from(null))
      intercept[NullPointerException](Http1Upgrade.Registration.from(Seq(null)))
      intercept[NullPointerException](Http().newServerAt("127.0.0.1", 0, Seq(null)))

      val boundary = new Http1Upgrade.Boundary(exampleProtocol, ByteString.empty, _ => ())
      val request = Http1Upgrade.attachOffer(HttpRequest(OPTIONS, "/capabilities")
        .addAttribute(Http1Upgrade.boundaryKey, boundary))
      val offer = Http1ProtocolUpgrade.fromRequest(request).get
      intercept[NullPointerException](offer.accept(null))
    }

    "return 500 and close the connection when a custom upgrade handler factory throws" in
    assertAllStagesStopped(new CustomUpgradeTestSetup {
      offerProtocol()
      val request = expectRequest()
      val upgrade = Http1ProtocolUpgrade.fromRequest(request).get
      val accepted = upgrade.accept(_ => throw new IllegalStateException("upgrade handler boom"))

      EventFilter[IllegalStateException](
        message = "Internal server error, sending 500 response",
        occurrences = 1).intercept {
        responses.sendNext(accepted)
      }

      expectResponseWithWipedDate(
        """HTTP/1.1 500 Internal Server Error
          |Server: pekko-http/test
          |Date: XXXX
          |Connection: close
          |Content-Length: 0
          |
          |""")
      requests.expectComplete()
      responses.expectCancellation()
      netIn.sendComplete()
      netOut.expectComplete()
    })

    "return 500 and close the connection when a custom upgrade handler factory returns null" in
    assertAllStagesStopped(new CustomUpgradeTestSetup {
      offerProtocol()
      val request = expectRequest()
      val upgrade = Http1ProtocolUpgrade.fromRequest(request).get
      val accepted = upgrade.accept(_ => null)

      EventFilter[NullPointerException](
        message = "Internal server error, sending 500 response",
        occurrences = 1).intercept {
        responses.sendNext(accepted)
      }

      expectResponseWithWipedDate(
        """HTTP/1.1 500 Internal Server Error
          |Server: pekko-http/test
          |Date: XXXX
          |Connection: close
          |Content-Length: 0
          |
          |""")
      requests.expectComplete()
      responses.expectCancellation()
      netIn.sendComplete()
      netOut.expectComplete()
    })

    "leave a custom HTTP/1.1 offer in ordinary HTTP on the default public binding" in {
      val http = Http()
      val binding = http.newServerAt("127.0.0.1", 0).bindSync { request =>
        val ordinaryOffer = request.method == OPTIONS &&
          request.header[Connection].exists(_.hasUpgrade) &&
          request.header[Upgrade].map(_.protocols).contains(Seq(UpgradeProtocol("example-probe", Some("2")))) &&
          Http1ProtocolUpgrade.fromRequest(request).isEmpty
        HttpResponse(status = if (ordinaryOffer) StatusCodes.OK else StatusCodes.InternalServerError)
      }.awaitResult(8.seconds)
      try {
        val offer = HttpRequest(OPTIONS, "/capabilities",
          headers = List(
            Connection("Upgrade"), Upgrade(Seq(UpgradeProtocol("example-probe", Some("2"))))))
        val response = Source.single(offer)
          .via(http.connectionTo("127.0.0.1").toPort(binding.localAddress.getPort).http())
          .runWith(Sink.head)
          .awaitResult(8.seconds)
        response.status shouldBe StatusCodes.OK
        response.discardEntityBytes()
      } finally {
        binding.terminate(1.second).awaitResult(8.seconds)
      }
    }

    "enable a custom HTTP/1.1 protocol on a public server binding alongside WebSocket and HTTP/2" in {
      // #typed-custom-http1-upgrade
      val builder = Http().newServerAt(
        "127.0.0.1", 0, Seq(Http1UpgradeProtocol("example-probe", "1"), Http1UpgradeProtocol("example-probe", "2")))
      // #typed-custom-http1-upgrade

      // #accept-custom-http1-upgrade
      def acceptCustomProtocol(request: HttpRequest): HttpResponse = {
        val accepted = for {
          offer <- Http1ProtocolUpgrade.fromRequest(request)
          selected = offer.protocol
          if selected.name == "example-probe"
          version <- selected.version if version == "1" || version == "2"
        } yield offer.accept { original =>
          val originalAnswer = ByteString(s"v$version features for ${original.uri.path}: echo\n")
          Flow[ByteString]
            .via(Framing.delimiter(ByteString("\n"), maximumFrameLength = 64))
            .take(1)
            .map(line => ByteString("echo: ") ++ line ++ ByteString("\n"))
            .prepend(Source.single(originalAnswer))
        }.addHeader(RawHeader("X-Upgrade-Feature", "echo"))

        accepted.getOrElse(HttpResponse().addHeader(RawHeader("X-Http-Fallback", "ordinary")))
      }
      // #accept-custom-http1-upgrade

      val binding = builder
        .withSettings(ServerSettings(system).withEnableHttp2(true))
        .bindSync { request =>
          request.uri.path.toString match {
            case "/capabilities" => acceptCustomProtocol(request)
            case "/websocket"    =>
              request.attribute(AttributeKeys.webSocketUpgrade).get.handleMessages(Flow[Message].take(1))
            case _ => HttpResponse()
          }
        }.awaitResult(8.seconds)
      val versionedOffer = optionsOffer.utf8String.replace("EXAMPLE-PROBE", "EXAMPLE-PROBE/2, example-probe/1")
      try {
        Using.resource(new Socket()) { socket =>
          socket.connect(binding.localAddress, 5000)
          socket.setSoTimeout(5000)
          val input = new BufferedReader(new InputStreamReader(socket.getInputStream, UTF_8))
          def send(bytes: ByteString): Unit = {
            socket.getOutputStream.write(bytes.toArray)
            socket.getOutputStream.flush()
          }
          val host = s"127.0.0.1:${binding.localAddress.getPort}"
          val offer = versionedOffer.replace("example.com", host)
          send(ByteString(offer))
          input.readLine() shouldBe "HTTP/1.1 101 Switching Protocols"
          val headers = Iterator.continually(input.readLine()).takeWhile(line => line != null && line.nonEmpty).toList
          headers should contain("Upgrade: example-probe/2")
          headers should contain("Connection: Upgrade")
          headers should contain("X-Upgrade-Feature: echo")
          input.readLine() shouldBe "v2 features for /capabilities: echo"
          send(ByteString("status\n"))
          input.readLine() shouldBe "echo: status"
        }
        Using.resource(new Socket()) { socket =>
          socket.connect(binding.localAddress, 5000)
          socket.setSoTimeout(5000)
          val input = new BufferedReader(new InputStreamReader(socket.getInputStream, UTF_8))
          val host = s"127.0.0.1:${binding.localAddress.getPort}"
          def request(message: String): List[String] = {
            socket.getOutputStream.write(message.getBytes(UTF_8))
            socket.getOutputStream.flush()
            input.readLine() shouldBe "HTTP/1.1 200 OK"
            Iterator.continually(input.readLine()).takeWhile(line => line != null && line.nonEmpty).toList
          }
          val ordinaryHeaders =
            request(versionedOffer.replace("example.com", host).replace("/capabilities", "/ordinary"))
          ordinaryHeaders should not contain "X-Http-Fallback: ordinary"
          // An ordinary request to the upgrade endpoint still takes the handler's HTTP fallback.
          val fallbackHeaders = request(s"GET /capabilities HTTP/1.1\r\nHost: $host\r\n\r\n")
          fallbackHeaders should contain("X-Http-Fallback: ordinary")
        }
        val message = TextMessage.Strict("hello")
        val wsUri = s"ws://127.0.0.1:${binding.localAddress.getPort}/websocket"
        val (upgrade, received) = Http().singleWebSocketRequest(WebSocketRequest(wsUri),
          Flow.fromSinkAndSourceMat(Sink.head[Message], Source.single(message))(Keep.left))
        upgrade.awaitResult(8.seconds).response.status shouldBe StatusCodes.SwitchingProtocols
        received.awaitResult(8.seconds) shouldBe message

        val response = Source.single(HttpRequest(uri = "/http2"))
          .via(Http().connectionTo("127.0.0.1").toPort(binding.localAddress.getPort).http2WithPriorKnowledge())
          .runWith(Sink.head)
          .awaitResult(8.seconds)
        response.status shouldBe StatusCodes.OK
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.discardEntityBytes()
      } finally binding.terminate(1.second).awaitResult(8.seconds)
    }

    "accept a custom HTTP/1.1 upgrade after an asynchronous application decision" in {
      val requestSeen = Promise[HttpRequest]()
      val response = Promise[HttpResponse]()

      val binding = Http().newServerAt("127.0.0.1", 0, Seq(Http1UpgradeProtocol("example-probe", "2")))
        .withSettings(ServerSettings(system).withEnableHttp2(false))
        .bind { request =>
          val _ = requestSeen.trySuccess(request)
          response.future
        }.awaitResult(8.seconds)
      try {
        Using.resource(new Socket()) { socket =>
          socket.connect(binding.localAddress, 5000)
          socket.setSoTimeout(5000)
          val input = new BufferedReader(new InputStreamReader(socket.getInputStream, UTF_8))
          val host = s"127.0.0.1:${binding.localAddress.getPort}"
          val offerText = optionsOffer.utf8String.replace("EXAMPLE-PROBE", "EXAMPLE-PROBE/2")
          socket.getOutputStream.write(offerText.replace("example.com", host).getBytes(UTF_8))
          socket.getOutputStream.flush()

          val request = requestSeen.future.awaitResult(8.seconds)
          val offer = Http1ProtocolUpgrade.fromRequest(request).getOrElse(fail("Expected a registered upgrade offer"))
          offer.protocol.name shouldBe "example-probe"
          offer.protocol.version shouldBe Some("2")
          val accepted = offer.accept { original =>
            original.method shouldBe OPTIONS
            original.protocol shouldBe HttpProtocols.`HTTP/1.1`
            original.uri.path.toString shouldBe "/capabilities"
            original.entity.isKnownEmpty shouldBe true
            val greeting = ByteString(s"${original.method.value} ${original.uri.path}\n")
            Flow[ByteString].take(0).prepend(Source.single(greeting))
          }
          val _ = response.success(accepted.addHeader(RawHeader("X-Upgrade-Feature", "async")))

          input.readLine() shouldBe "HTTP/1.1 101 Switching Protocols"
          val headers = Iterator.continually(input.readLine()).takeWhile(line => line != null && line.nonEmpty).toList
          headers should contain("Upgrade: example-probe/2")
          headers should contain("Connection: Upgrade")
          headers should contain("X-Upgrade-Feature: async")
          input.readLine() shouldBe "OPTIONS /capabilities"
        }
      } finally {
        val _ = response.trySuccess(HttpResponse())
        binding.terminate(1.second).awaitResult(8.seconds)
      }
    }

    "publish ordered Connection options on an ordinary HTTP/1.1 request" in
    assertAllStagesStopped(new TestSetup {
      try {
        // Let the parser consume both Connection fields before finishing the empty line in a separate chunk.
        send(ByteString("GET /hello HTTP/1.1\r\nHost: example.com\r\n" +
          "Connection: keep-alive\r\nUpgrade: example-protocol\r\nConnection: Upgrade\r\n\r"))
        send(ByteString("\n"))
        val request = expectRequest()
        request.headers.collect { case connection: Connection => connection.tokens } shouldBe
        Seq(Seq("keep-alive", "Upgrade"))
        request.headers.map(_.lowercaseName).filter(name => name == "connection" || name == "upgrade") shouldBe
        Seq("connection", "upgrade")
        request.attribute(AttributeKeys.webSocketUpgrade) shouldBe None
        simpleResponse()

        // The next request on the same connection has one field line.
        send("""GET /next HTTP/1.1
               |Host: example.com
               |Connection: keep-alive
               |
               |""")
        val next = expectRequest()
        next.uri.path shouldBe Uri.Path("/next")
        next.headers.collect { case connection: Connection => connection.tokens } shouldBe Seq(Seq("keep-alive"))
        simpleResponse()
      } finally shutdownBlueprint()
    })

    "write the entire chunked response before closing when the application asks to close" in
    assertAllStagesStopped(new TestSetup {
      send("""GET /stream HTTP/1.1
             |Host: example.com
             |
             |""")

      val request = expectRequest()
      request.method shouldBe GET
      request.uri shouldBe Uri("http://example.com/stream")
      request.header[Connection] shouldBe None

      val body = TestPublisher.probe[ChunkStreamPart]()
      responses.sendNext(HttpResponse(
        headers = List(Connection("close")),
        entity = Chunked(ContentTypes.`text/plain(UTF-8)`, Source.fromPublisher(body))))
      expectResponseWithWipedDate(
        """HTTP/1.1 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Connection: close
          |Transfer-Encoding: chunked
          |Content-Type: text/plain; charset=UTF-8
          |
          |""")

      body.sendNext(Chunk("hello"))
      netOut.expectUtf8EncodedString("5\r\nhello\r\n")
      body.sendNext(Chunk("world"))
      netOut.expectUtf8EncodedString("5\r\nworld\r\n")
      body.sendComplete()
      netOut.expectUtf8EncodedString("0\r\n\r\n")
      netOut.expectComplete()

      netIn.sendComplete()
      requests.expectComplete()
      responses.sendComplete()
    })

    // RFC 9112 section 9.6: a server must not process any further requests on a connection after it has sent a close option
    "not deliver a pipelined request after the application asked to close the connection" should {
      def get(path: String) = s"GET $path HTTP/1.1\r\nHost: example.com\r\n\r\n"

      def test(pipeliningLimit: Int, streamedResponse: Boolean) =
        assertAllStagesStopped(new TestSetup {
          override def settings = super.settings.withPipeliningLimit(pipeliningLimit)

          val delivered = (1 to pipeliningLimit).map(ix => s"/$ix")
          requests.request(pipeliningLimit + 1L)
          send((delivered :+ "/not-delivered").map(get).mkString)
          requests.expectNextN(pipeliningLimit.toLong).map(_.uri.path.toString) shouldEqual delivered
          requests.expectNoMessage(50.millis)

          val body = TestPublisher.probe[ByteString]()
          val entity =
            if (streamedResponse) HttpEntity.Default(ContentTypes.`text/plain(UTF-8)`, 5, Source.fromPublisher(body))
            else HttpEntity("first")
          responses.sendNext(HttpResponse(headers = List(Connection("close")), entity = entity))
          if (streamedResponse) {
            requests.expectNoMessage(50.millis)
            body.sendNext(ByteString("first"))
            body.sendComplete()
          }
          expectResponseWithWipedDate(
            """HTTP/1.1 200 OK
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: close
              |Content-Type: text/plain; charset=UTF-8
              |Content-Length: 5
              |
              |first""")
          netOut.expectComplete()
          requests.expectError() // and no further request before that
          netIn.sendComplete()
          responses.sendComplete()
        })

      for (limit <- Seq(1, 2)) {
        s"with a strict response (pipelining limit $limit)" in test(limit, streamedResponse = false)
        s"with a streamed response (pipelining limit $limit)" in test(limit, streamedResponse = true)
      }

      "that arrives while the last response is sent" in assertAllStagesStopped(new TestSetup {
        requests.request(2)
        send(get("/1"))
        requests.expectNext().uri.path.toString shouldEqual "/1"

        val body = TestPublisher.probe[ByteString]()
        responses.sendNext(HttpResponse(entity = CloseDelimited(ContentTypes.`text/plain(UTF-8)`,
          Source.fromPublisher(body))))
        expectResponseWithWipedDate(
          """HTTP/1.1 200 OK
            |Server: pekko-http/test
            |Date: XXXX
            |Connection: close
            |Content-Type: text/plain; charset=UTF-8
            |
            |""")
        send(get("/not-delivered"))
        requests.expectNoMessage(50.millis)

        body.sendNext(ByteString("body"))
        netOut.expectUtf8EncodedString("body")
        body.sendComplete()
        netOut.expectComplete()
        requests.expectError() // and no further request before that
        netIn.sendComplete()
        responses.sendComplete()
      })

      "but the rest of the current request entity" in assertAllStagesStopped(new TestSetup {
        requests.request(2)
        send("""POST /1 HTTP/1.1
               |Host: example.com
               |Content-Length: 6
               |
               |abc""")
        val requestBody = TestSubscriber.probe[ByteString]()
        requests.expectNext().entity.dataBytes.runWith(Sink.fromSubscriber(requestBody))
        requestBody.requestNext(ByteString("abc"))

        val body = TestPublisher.probe[ByteString]()
        responses.sendNext(HttpResponse(headers = List(Connection("close")),
          entity = HttpEntity.Default(ContentTypes.`text/plain(UTF-8)`, 4, Source.fromPublisher(body))))
        expectResponseWithWipedDate(
          """HTTP/1.1 200 OK
            |Server: pekko-http/test
            |Date: XXXX
            |Connection: close
            |Content-Type: text/plain; charset=UTF-8
            |Content-Length: 4
            |
            |""")

        requestBody.request(2)
        send("def" + get("/not-delivered"))
        requestBody.expectNext(ByteString("def"))
        requestBody.expectComplete()
        requests.expectNoMessage(50.millis)

        body.sendNext(ByteString("body"))
        body.sendComplete()
        netOut.expectUtf8EncodedString("body")
        netOut.expectComplete()
        requests.expectError() // and no further request before that
        netIn.sendComplete()
        responses.sendComplete()
      })
    }

    "deliver a pipelined HTTP/1.0 request after a response that keeps the connection open" in
    assertAllStagesStopped(new TestSetup {
      def getHttp10(path: String) = s"GET $path HTTP/1.0\r\nHost: example.com\r\n\r\n"
      requests.request(2)
      send(getHttp10("/1") + getHttp10("/2"))
      requests.expectNext().uri.path.toString shouldEqual "/1"
      responses.sendNext(HttpResponse(headers = List(Connection("Keep-Alive"))))
      requests.expectNext().uri.path.toString shouldEqual "/2"
      responses.sendNext(HttpResponse())
      netOut.request(10)
      netIn.sendComplete()
      responses.sendComplete()
      netOut.cancel()
    })

    "deliver a request as soon as all headers are received" in assertAllStagesStopped(new TestSetup {
      send("""POST / HTTP/1.1
             |Host: example.com
             |Content-Length: 12
             |
             |""")

      inside(expectRequest()) {
        case HttpRequest(POST, _, _, HttpEntity.Default(_, 12, data), _) =>
          val dataProbe = TestSubscriber.manualProbe[ByteString]()
          data.to(Sink.fromSubscriber(dataProbe)).run()
          val sub = dataProbe.expectSubscription()
          sub.request(10)
          dataProbe.expectNoMessage(50.millis)

          send("abcdef")
          dataProbe.expectNext(ByteString("abcdef"))

          send("ghijk")
          dataProbe.expectNext(ByteString("ghijk"))
          dataProbe.expectNoMessage(50.millis)
      }

      shutdownBlueprint()
    })

    "deliver an error response as soon as a parsing error occurred" in assertAllStagesStopped(new TestSetup {
      send("""GET / HTTP/1.2
             |Host: example.com
             |
             |""")

      requests.request(1)

      expectResponseWithWipedDate(
        """HTTP/1.1 505 HTTP Version Not Supported
          |Server: pekko-http/test
          |Date: XXXX
          |Connection: close
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 74
          |
          |The server does not support the HTTP protocol version used in the request.""")

      netOut.expectComplete()
      netIn.sendComplete()
    })

    "report an invalid Chunked stream" in assertAllStagesStopped(new TestSetup {
      send("""POST / HTTP/1.1
             |Host: example.com
             |Transfer-Encoding: chunked
             |
             |6
             |abcdef
             |""")

      inside(expectRequest()) {
        case HttpRequest(POST, _, _, HttpEntity.Chunked(_, data), _) =>
          val dataProbe = TestSubscriber.manualProbe[ChunkStreamPart]()
          data.to(Sink.fromSubscriber(dataProbe)).run()
          val sub = dataProbe.expectSubscription()
          sub.request(10)
          dataProbe.expectNext(Chunk(ByteString("abcdef")))
          dataProbe.expectNoMessage(50.millis)

          send("3ghi\r\n") // missing "\r\n" after the number of bytes
          val error = dataProbe.expectError()
          error.getMessage shouldEqual "Illegal character 'g' in chunk start"
          requests.expectComplete()

          responses.expectRequest()
          responses.sendError(error.asInstanceOf[Exception])

          expectResponseWithWipedDate(
            """HTTP/1.1 400 Bad Request
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: close
              |Content-Type: text/plain; charset=UTF-8
              |Content-Length: 36
              |
              |Illegal character 'g' in chunk start""")
      }

      netOut.expectComplete()
      netIn.sendComplete()
    })

    "deliver the request entity as it comes in strictly for an immediately completed Strict entity" in
    assertAllStagesStopped(
      new TestSetup {
        send("""POST /strict HTTP/1.1
             |Host: example.com
             |Content-Length: 12
             |
             |abcdefghijkl""")

        expectRequest().mapHeaders(_.filterNot(_.is("timeout-access"))) shouldEqual
        HttpRequest(
          method = POST,
          uri = "http://example.com/strict",
          headers = List(Host("example.com")),
          entity = HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString("abcdefghijkl")))

        shutdownBlueprint()
      })

    "deliver the request entity as it comes in for a Default entity" in assertAllStagesStopped(new TestSetup {
      send("""POST / HTTP/1.1
             |Host: example.com
             |Content-Length: 12
             |
             |abcdef""")

      inside(expectRequest()) {
        case HttpRequest(POST, _, _, HttpEntity.Default(_, 12, data), _) =>
          val dataProbe = TestSubscriber.manualProbe[ByteString]()
          data.to(Sink.fromSubscriber(dataProbe)).run()
          val sub = dataProbe.expectSubscription()
          sub.request(10)
          dataProbe.expectNext(ByteString("abcdef"))

          send("ghijk")
          dataProbe.expectNext(ByteString("ghijk"))
          dataProbe.expectNoMessage(50.millis)
      }

      shutdownBlueprint()
    })

    "deliver the request entity as it comes in for a chunked entity" in assertAllStagesStopped(new TestSetup {
      send("""POST / HTTP/1.1
             |Host: example.com
             |Transfer-Encoding: chunked
             |
             |6
             |abcdef
             |""")

      inside(expectRequest()) {
        case HttpRequest(POST, _, _, HttpEntity.Chunked(_, data), _) =>
          val dataProbe = TestSubscriber.manualProbe[ChunkStreamPart]()
          data.to(Sink.fromSubscriber(dataProbe)).run()
          val sub = dataProbe.expectSubscription()
          sub.request(10)
          dataProbe.expectNext(Chunk(ByteString("abcdef")))

          send("3\r\nghi\r\n")
          dataProbe.expectNext(Chunk(ByteString("ghi")))
          dataProbe.expectNoMessage(50.millis)
      }
      shutdownBlueprint()
    })

    // The rendering of a relayed entity stops at the last chunk, without waiting for the end of the stream.
    "keep the connection open when the consumer of a chunked request entity stops at the last chunk" in
    assertAllStagesStopped(new TestSetup {
      for (i <- 1 to 2) {
        send("""POST / HTTP/1.1
               |Host: example.com
               |Transfer-Encoding: chunked
               |
               |6
               |abcdef
               |0
               |
               |""")

        inside(expectRequest()) {
          case HttpRequest(POST, _, _, HttpEntity.Chunked(_, data), _) =>
            Await.result(
              data.via(RenderSupport.ChunkTransformer.flow).runWith(Sink.fold(ByteString.empty)(_ ++ _)),
              3.seconds.dilated) shouldEqual ByteString("6\r\nabcdef\r\n0\r\n\r\n")
        }

        // the application answers later, e.g. when it has the response of the server that it relayed the request to
        netOut.expectNoBytes(50.millis)
        responses.sendNext(HttpResponse(entity = s"response $i"))
        expectResponseWithWipedDate(
          s"""HTTP/1.1 200 OK
             |Server: pekko-http/test
             |Date: XXXX
             |Content-Type: text/plain; charset=UTF-8
             |Content-Length: 10
             |
             |response $i""")
      }
      shutdownBlueprint()
    })

    // https://www.rfc-editor.org/rfc/rfc9112.html#section-2.2
    "deliver the second message properly after an empty line that follows a Strict entity" in
    assertAllStagesStopped(new TestSetup {
      // some clients send an extra CRLF after the body of a request
      send("""POST /strict HTTP/1.1
             |Host: example.com
             |Content-Length: 12
             |
             |abcdefghijkl
             |""")

      expectRequest().mapHeaders(_.filterNot(_.is("timeout-access"))) shouldEqual
      HttpRequest(
        method = POST,
        uri = "http://example.com/strict",
        headers = List(Host("example.com")),
        entity = HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString("abcdefghijkl")))

      simpleResponse()

      send("""GET /next HTTP/1.1
             |Host: example.com
             |
             |""")

      expectRequest().mapHeaders(_.filterNot(_.is("timeout-access"))) shouldEqual
      HttpRequest(uri = "http://example.com/next", headers = List(Host("example.com")))

      simpleResponse()

      // an empty line and nothing after it: the connection ends between two requests, without an error response
      requests.request(1)
      send("\r\n")
      shutdownBlueprint()
    })

    "deliver the second message properly after a Strict entity" in assertAllStagesStopped(new TestSetup {
      send("""POST /strict HTTP/1.1
             |Host: example.com
             |Content-Length: 12
             |
             |abcdefghijkl""")

      expectRequest().mapHeaders(_.filterNot(_.is("timeout-access"))) shouldEqual
      HttpRequest(
        method = POST,
        uri = "http://example.com/strict",
        headers = List(Host("example.com")),
        entity = HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString("abcdefghijkl")))

      simpleResponse()

      send("""POST /next-strict HTTP/1.1
             |Host: example.com
             |Content-Length: 12
             |
             |mnopqrstuvwx""")

      expectRequest().mapHeaders(_.filterNot(_.is("timeout-access"))) shouldEqual
      HttpRequest(
        method = POST,
        uri = "http://example.com/next-strict",
        headers = List(Host("example.com")),
        entity = HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString("mnopqrstuvwx")))
      shutdownBlueprint()
    })

    "deliver the second message properly after a Default entity" in assertAllStagesStopped(new TestSetup {
      send("""POST / HTTP/1.1
             |Host: example.com
             |Content-Length: 12
             |
             |abcdef""")

      inside(expectRequest()) {
        case HttpRequest(POST, _, _, HttpEntity.Default(_, 12, data), _) =>
          val dataProbe = TestSubscriber.manualProbe[ByteString]()
          data.to(Sink.fromSubscriber(dataProbe)).run()
          val sub = dataProbe.expectSubscription()
          sub.request(10)
          dataProbe.expectNext(ByteString("abcdef"))

          send("ghij")
          dataProbe.expectNext(ByteString("ghij"))

          send("kl")
          dataProbe.expectNext(ByteString("kl"))
          dataProbe.expectComplete()
      }

      simpleResponse()

      send("""POST /next-strict HTTP/1.1
             |Host: example.com
             |Content-Length: 5
             |
             |abcde""")

      inside(expectRequest()) {
        case HttpRequest(POST, _, _, HttpEntity.Strict(_, data), _) =>
          data shouldEqual ByteString("abcde")
      }
      shutdownBlueprint()
    })

    "deliver the second message properly after a Chunked entity" in assertAllStagesStopped(new TestSetup {
      send("""POST /chunked HTTP/1.1
             |Host: example.com
             |Transfer-Encoding: chunked
             |
             |6
             |abcdef
             |""")

      inside(expectRequest()) {
        case HttpRequest(POST, _, _, HttpEntity.Chunked(_, data), _) =>
          val dataProbe = TestSubscriber.manualProbe[ChunkStreamPart]()
          data.to(Sink.fromSubscriber(dataProbe)).run()
          val sub = dataProbe.expectSubscription()
          sub.request(10)
          dataProbe.expectNext(Chunk(ByteString("abcdef")))

          send("3\r\nghi\r\n")
          dataProbe.expectNext(ByteString("ghi"))
          dataProbe.expectNoMessage(50.millis)

          send("0\r\n\r\n")
          dataProbe.expectNext(LastChunk)
          dataProbe.expectComplete()
      }

      simpleResponse()

      send("""POST /next-strict HTTP/1.1
             |Host: example.com
             |Content-Length: 5
             |
             |abcde""")

      inside(expectRequest()) {
        case HttpRequest(POST, _, _, HttpEntity.Strict(_, data), _) =>
          data shouldEqual ByteString("abcde")
      }
      shutdownBlueprint()
    })

    "close the request entity stream when the entity is complete for a Default entity" in assertAllStagesStopped(
      new TestSetup {
        send("""POST / HTTP/1.1
             |Host: example.com
             |Content-Length: 12
             |
             |abcdef""")

        inside(expectRequest()) {
          case HttpRequest(POST, _, _, HttpEntity.Default(_, 12, data), _) =>
            val dataProbe = TestSubscriber.manualProbe[ByteString]()
            data.to(Sink.fromSubscriber(dataProbe)).run()
            val sub = dataProbe.expectSubscription()
            sub.request(10)
            dataProbe.expectNext(ByteString("abcdef"))

            send("ghijkl")
            dataProbe.expectNext(ByteString("ghijkl"))
            dataProbe.expectComplete()
        }
        shutdownBlueprint()
      })

    "close the request entity stream when the entity is complete for a Chunked entity" in assertAllStagesStopped(
      new TestSetup {
        send("""POST / HTTP/1.1
             |Host: example.com
             |Transfer-Encoding: chunked
             |
             |6
             |abcdef
             |""")

        inside(expectRequest()) {
          case HttpRequest(POST, _, _, HttpEntity.Chunked(_, data), _) =>
            val dataProbe = TestSubscriber.manualProbe[ChunkStreamPart]()
            data.to(Sink.fromSubscriber(dataProbe)).run()
            val sub = dataProbe.expectSubscription()
            sub.request(10)
            dataProbe.expectNext(Chunk(ByteString("abcdef")))
            dataProbe.expectNoMessage(50.millis)

            send("0\r\n\r\n")
            dataProbe.expectNext(LastChunk)
            dataProbe.expectComplete()
        }
        shutdownBlueprint()
      })

    "close the connection if request entity stream has been cancelled" in assertAllStagesStopped(new TestSetup {
      // two chunks sent by client
      send("""POST / HTTP/1.1
             |Host: example.com
             |Transfer-Encoding: chunked
             |
             |6
             |abcdef
             |6
             |abcdef
             |0
             |
             |""")

      netOut.ensureSubscription()

      inside(expectRequest()) {
        case HttpRequest(POST, _, _, HttpEntity.Chunked(_, data), _) =>
          val dataProbe = TestSubscriber.manualProbe[ChunkStreamPart]()
          // but only one consumed by server
          data.take(1).to(Sink.fromSubscriber(dataProbe)).run()
          val sub = dataProbe.expectSubscription()
          sub.request(1)
          dataProbe.expectNext(Chunk(ByteString("abcdef")))
          dataProbe.expectComplete()
          netOut.expectError()
      }
      shutdownBlueprint()
    })

    "cancel the response entity with the failure of the connection" in assertAllStagesStopped(new TestSetup {
      send("""GET / HTTP/1.1
             |Host: example.com
             |
             |""")
      expectRequest()

      val data = TestPublisher.probe[ByteString]()
      responses.sendNext(HttpResponse(entity =
        HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(data))))
      netOut.expectUtf8EncodedString("HTTP/1.1 200 OK")
      data.sendNext(ByteString("abc"))

      val cause = new RuntimeException("Connection reset by peer") with NoStackTrace
      netIn.sendError(cause)
      data.expectCancellationWithCause[RuntimeException]() shouldBe theSameInstanceAs(cause)

      requests.expectError(cause)
      netOut.cancel()
    })

    "proceed to next request once previous request's entity has been drained" in assertAllStagesStopped(new TestSetup {
      def twice(action: => Unit): Unit = { action; action }

      twice {
        send("""POST / HTTP/1.1
               |Host: example.com
               |Transfer-Encoding: chunked
               |
               |6
               |abcdef
               |0
               |
               |""")

        val whenComplete = expectRequest().entity.dataBytes.runWith(Sink.ignore)
        whenComplete.futureValue should be(pekko.Done)

        simpleResponse()
      }
      shutdownBlueprint()
    })

    "report a truncated entity stream on the entity data stream and the main stream for a Default entity" in
    assertAllStagesStopped(
      new TestSetup {
        send("""POST / HTTP/1.1
             |Host: example.com
             |Content-Length: 12
             |
             |abcdef""")
        inside(expectRequest()) {
          case HttpRequest(POST, _, _, HttpEntity.Default(_, 12, data), _) =>
            val dataProbe = TestSubscriber.manualProbe[ByteString]()
            data.to(Sink.fromSubscriber(dataProbe)).run()
            val sub = dataProbe.expectSubscription()
            sub.request(10)
            dataProbe.expectNext(ByteString("abcdef"))
            dataProbe.expectNoMessage(50.millis)
            closeNetworkInput()
            dataProbe.expectError().getMessage shouldEqual
            "Entity stream truncation. The HTTP parser was receiving an entity when the underlying connection was closed unexpectedly."
        }
        shutdownBlueprint()
      })

    "report a truncated entity stream on the entity data stream and the main stream for a Chunked entity" in
    assertAllStagesStopped(
      new TestSetup {
        send("""POST / HTTP/1.1
             |Host: example.com
             |Transfer-Encoding: chunked
             |
             |6
             |abcdef
             |""")
        inside(expectRequest()) {
          case HttpRequest(POST, _, _, HttpEntity.Chunked(_, data), _) =>
            val dataProbe = TestSubscriber.manualProbe[ChunkStreamPart]()
            data.to(Sink.fromSubscriber(dataProbe)).run()
            val sub = dataProbe.expectSubscription()
            sub.request(10)
            dataProbe.expectNext(Chunk(ByteString("abcdef")))
            dataProbe.expectNoMessage(50.millis)
            closeNetworkInput()
            dataProbe.expectError().getMessage shouldEqual
            "Entity stream truncation. The HTTP parser was receiving an entity when the underlying connection was closed unexpectedly."
        }
        shutdownBlueprint()
      })

    "translate HEAD request to GET request when transparent-head-requests are enabled" in assertAllStagesStopped(
      new TestSetup {
        override def settings = ServerSettings(system).withTransparentHeadRequests(true)
        send("""HEAD / HTTP/1.1
             |Host: example.com
             |
             |""")
        expectRequest().mapHeaders(_.filterNot(_.is("timeout-access"))) shouldEqual HttpRequest(GET,
          uri = "http://example.com/", headers = List(Host("example.com")))
          .addAttribute(ParserOutput.TranslatedHeadRequest, ())
        shutdownBlueprint()
      })

    "keep HEAD request when transparent-head-requests are disabled" in assertAllStagesStopped(new TestSetup {
      override def settings = ServerSettings(system).withTransparentHeadRequests(false)
      send("""HEAD / HTTP/1.1
             |Host: example.com
             |
             |""")
      expectRequest().mapHeaders(_.filterNot(_.is("timeout-access"))) shouldEqual HttpRequest(HEAD,
        uri = "http://example.com/", headers = List(Host("example.com")))
      shutdownBlueprint()
    })

    "associate responses with outstanding GET, HEAD and GET requests in order" in assertAllStagesStopped(
      new TestSetup {
        override def settings = super.settings.withPipeliningLimit(3).withTransparentHeadRequests(false)

        val exchanges = List(
          (GET, "/first", "first", "first GET body"),
          (HEAD, "/metadata", "metadata", "HEAD representation"),
          (GET, "/last", "last", "last GET body"))
        val input = exchanges.map { case (method, path, _, _) =>
          s"${method.value} $path HTTP/1.1\nHost: example.com\n\n"
        }.mkString

        try {
          requests.request(exchanges.size)
          send(input)
          // All three method contexts are outstanding before the application emits its first response.
          requests.expectNextN(exchanges.size).map(req => req.method -> req.uri.path.toString) shouldEqual
          exchanges.map { case (method, path, _, _) => method -> path }

          for ((method, _, tag, body) <- exchanges) {
            val entity = HttpEntity(body)
            responses.sendNext(HttpResponse(headers = List(ETag(tag)), entity = entity))
            val content = if (method == HEAD) "" else body
            expectResponseWithWipedDate(
              s"""HTTP/1.1 200 OK
                 |ETag: "$tag"
                 |Server: pekko-http/test
                 |Date: XXXX
                 |Content-Type: text/plain; charset=UTF-8
                 |Content-Length: ${entity.data.length}
                 |
                 |$content""")
          }
        } finally {
          netIn.sendComplete()
          requests.cancel()
          responses.sendComplete()
          netOut.cancel()
        }
      })

    "preserve a relative Content-Location on GET and HEAD responses" in assertAllStagesStopped(new TestSetup {
      val response = HttpResponse(headers = List(`Content-Location`(Uri("variants/manual.en"))), entity = "manual")

      try {
        for ((method, expectedBody) <- List("HEAD" -> "", "GET" -> "manual")) {
          send(s"""$method /manual HTTP/1.1
                  |Host: example.test
                  |
                  |""")
          expectRequest().uri.path.toString shouldBe "/manual"
          responses.sendNext(response)
          expectResponseWithWipedDate(
            s"""HTTP/1.1 200 OK
               |Content-Location: variants/manual.en
               |Server: pekko-http/test
               |Date: XXXX
               |Content-Type: text/plain; charset=UTF-8
               |Content-Length: 6
               |
               |$expectedBody""")
        }
      } finally shutdownBlueprint()
    })

    "keep known-empty 204 and 304 responses distinct from an empty chunked 200" in
    assertAllStagesStopped(new TestSetup {
      try {
        val entity = Chunked(ContentTypes.NoContentType, Source.empty)
        send("GET /empty HTTP/1.1\nHost: example.com\n\n")
        expectRequest().method shouldBe GET
        responses.sendNext(HttpResponse(StatusCodes.NoContent, entity = entity))
        expectResponseWithWipedDate("HTTP/1.1 204 No Content\nServer: pekko-http/test\nDate: XXXX\n\n")

        send("GET /cached HTTP/1.1\nHost: example.com\nIf-None-Match: *\n\n")
        expectRequest().method shouldBe GET
        responses.sendNext(HttpResponse(StatusCodes.NotModified, entity = entity))
        expectResponseWithWipedDate("HTTP/1.1 304 Not Modified\nServer: pekko-http/test\nDate: XXXX\n\n")

        send("GET /next HTTP/1.1\nHost: example.com\n\n")
        expectRequest().uri.path shouldBe Uri.Path("/next")
        responses.sendNext(HttpResponse(StatusCodes.OK, entity = entity))
        expectResponseWithWipedDate(
          "HTTP/1.1 200 OK\nServer: pekko-http/test\nDate: XXXX\nTransfer-Encoding: chunked\n\n0\n\n")
      } finally shutdownBlueprint()
    })

    "delimit a known-empty chunked 205 in response to an HTTP/1.0 request" in
    assertAllStagesStopped(new TestSetup {
      send("GET /reset HTTP/1.0\nHost: example.com\n\n")
      expectRequest().protocol shouldBe HttpProtocols.`HTTP/1.0`
      responses.sendNext(HttpResponse(StatusCodes.ResetContent,
        entity = Chunked(ContentTypes.`application/octet-stream`, Source.empty)))
      expectResponseWithWipedDate(
        """HTTP/1.1 205 Reset Content
          |Server: pekko-http/test
          |Date: XXXX
          |Connection: close
          |Content-Type: application/octet-stream
          |Content-Length: 0
          |
          |""")
      expectNetworkClose()
      closeNetworkInput()
    })

    "delimit a known-empty chunked response with a custom status code that does not allow an entity" in
    assertAllStagesStopped(new TestSetup {
      val entity = Chunked(ContentTypes.`application/octet-stream`, Source.empty)
      try
        // the last one is not the predefined 205
        for (code <- List(299, 499, 205)) {
          val status = StatusCodes.custom(code, "Custom", "", isSuccess = code < 300, allowsEntity = false)
          // on one connection, which only works if the client can tell where each response ends
          for (headers <- List(Nil, List(`Transfer-Encoding`(TransferEncodings.gzip)))) {
            send("GET / HTTP/1.1\nHost: example.com\n\n")
            expectRequest().method shouldBe GET
            responses.sendNext(HttpResponse(status, headers = headers, entity = entity))
            expectResponseWithWipedDate(
              s"""HTTP/1.1 $code Custom
                 |Server: pekko-http/test
                 |Date: XXXX
                 |Content-Type: application/octet-stream
                 |Content-Length: 0
                 |
                 |""")
          }
        }
      finally shutdownBlueprint()
    })

    "respect the custom method's length policy for a known-empty chunked 205" in {
      val sized = HttpMethod.custom("RESET", safe = false, idempotent = true,
        requestEntityAcceptance = RequestEntityAcceptance.Disallowed, contentLengthAllowed = true)
      val unsized = HttpMethod.custom("CLEAR", safe = false, idempotent = true,
        requestEntityAcceptance = RequestEntityAcceptance.Disallowed, contentLengthAllowed = false)
      assertAllStagesStopped(new TestSetup {
        override def settings = {
          val s = super.settings
          s.withParserSettings(s.parserSettings.withCustomMethods(sized, unsized))
        }

        val response =
          HttpResponse(StatusCodes.ResetContent, entity = Chunked(ContentTypes.NoContentType, Source.empty))
        send("RESET / HTTP/1.1\nHost: example.com\n\n")
        expectRequest().method shouldBe sized
        responses.sendNext(response)
        expectResponseWithWipedDate(
          "HTTP/1.1 205 Reset Content\nServer: pekko-http/test\nDate: XXXX\nContent-Length: 0\n\n")

        send("CLEAR / HTTP/1.1\nHost: example.com\n\n")
        expectRequest().method shouldBe unsized
        responses.sendNext(response)
        expectResponseWithWipedDate(
          "HTTP/1.1 205 Reset Content\nServer: pekko-http/test\nDate: XXXX\nConnection: close\n\n")
        expectNetworkClose()
        closeNetworkInput()
      })
    }

    "close after a strict 205 or a strict entity when the custom method allows no Content-Length" in {
      val unsized = HttpMethod.custom("CLEAR", safe = false, idempotent = true,
        requestEntityAcceptance = RequestEntityAcceptance.Disallowed, contentLengthAllowed = false)
      val cases = List(
        HttpResponse(StatusCodes.ResetContent) ->
        "HTTP/1.1 205 Reset Content\nServer: pekko-http/test\nDate: XXXX\nConnection: close\n\n",
        HttpResponse(entity = "done") ->
        ("HTTP/1.1 200 OK\nServer: pekko-http/test\nDate: XXXX\nConnection: close\n" +
        "Content-Type: text/plain; charset=UTF-8\n\ndone"))
      for ((response, rendered) <- cases)
        assertAllStagesStopped(new TestSetup {
          override def settings = {
            val s = super.settings
            s.withParserSettings(s.parserSettings.withCustomMethods(unsized))
          }

          send("CLEAR / HTTP/1.1\nHost: example.com\n\n")
          expectRequest().method shouldBe unsized
          responses.sendNext(response)
          expectResponseWithWipedDate(rendered)
          expectNetworkClose()
          closeNetworkInput()
        })
    }

    "not emit entities when responding to HEAD requests if transparent-head-requests is enabled (with Strict)" in
    assertAllStagesStopped(
      new TestSetup {
        override def settings = super.settings.withTransparentHeadRequests(true)
        send("""HEAD / HTTP/1.1
             |Host: example.com
             |
             |""")
        inside(expectRequest()) {
          case HttpRequest(GET, _, _, _, _) =>
            responses.sendNext(HttpResponse(entity = HttpEntity.Strict(ContentTypes.`text/plain(UTF-8)`,
              ByteString("abcd"))))
            expectResponseWithWipedDate(
              """|HTTP/1.1 200 OK
               |Server: pekko-http/test
               |Date: XXXX
               |Content-Type: text/plain; charset=UTF-8
               |Content-Length: 4
               |
               |""")
        }

        netIn.sendComplete()
        netOut.expectComplete()
      })

    "not emit entities when responding to HEAD requests if transparent-head-requests is enabled (with Default)" in
    assertAllStagesStopped(
      new TestSetup {
        override def settings = super.settings.withTransparentHeadRequests(true)
        send("""HEAD / HTTP/1.1
             |Host: example.com
             |
             |""")
        val data = TestPublisher.manualProbe[ByteString]()
        inside(expectRequest()) {
          case HttpRequest(GET, _, _, _, _) =>
            responses.sendNext(HttpResponse(entity = HttpEntity.Default(ContentTypes.`text/plain(UTF-8)`, 4,
              Source.fromPublisher(data))))
            val dataSub = data.expectSubscription()
            dataSub.expectCancellation()
            expectResponseWithWipedDate(
              """|HTTP/1.1 200 OK
               |Server: pekko-http/test
               |Date: XXXX
               |Content-Type: text/plain; charset=UTF-8
               |Content-Length: 4
               |
               |""")
        }

        netIn.sendComplete()
        netOut.expectComplete()
      })

    "not emit entities when responding to HEAD requests if transparent-head-requests is enabled (with CloseDelimited)" in
    assertAllStagesStopped(
      new TestSetup {
        override def settings = super.settings.withTransparentHeadRequests(true)
        send("""HEAD / HTTP/1.1
             |Host: example.com
             |
             |""")
        val data = TestPublisher.manualProbe[ByteString]()
        inside(expectRequest()) {
          case HttpRequest(GET, _, _, _, _) =>
            responses.sendNext(HttpResponse(entity = HttpEntity.CloseDelimited(ContentTypes.`text/plain(UTF-8)`,
              Source.fromPublisher(data))))
            val dataSub = data.expectSubscription()
            dataSub.expectCancellation()
            expectResponseWithWipedDate(
              """|HTTP/1.1 200 OK
               |Server: pekko-http/test
               |Date: XXXX
               |Content-Type: text/plain; charset=UTF-8
               |
               |""")
        }
        // No close should happen here since this was a HEAD request
        netOut.expectNoBytes(50.millis.dilated)

        netIn.sendComplete()
        netOut.expectComplete()
      })

    "not emit entities when responding to HEAD requests if transparent-head-requests is enabled (with Chunked)" in
    assertAllStagesStopped(
      new TestSetup {
        override def settings = super.settings.withTransparentHeadRequests(true)
        send("""HEAD / HTTP/1.1
             |Host: example.com
             |
             |""")
        val data = TestPublisher.manualProbe[ChunkStreamPart]()
        inside(expectRequest()) {
          case HttpRequest(GET, _, _, _, _) =>
            responses.sendNext(HttpResponse(entity = HttpEntity.Chunked(ContentTypes.`text/plain(UTF-8)`,
              Source.fromPublisher(data))))
            val dataSub = data.expectSubscription()
            dataSub.expectCancellation()
            expectResponseWithWipedDate(
              """|HTTP/1.1 200 OK
               |Server: pekko-http/test
               |Date: XXXX
               |Transfer-Encoding: chunked
               |Content-Type: text/plain; charset=UTF-8
               |
               |""")
        }

        netIn.sendComplete()
        netOut.expectComplete()
      })

    "respect Connection headers of HEAD requests if transparent-head-requests is enabled" in assertAllStagesStopped(
      new TestSetup {
        override def settings = ServerSettings(system).withTransparentHeadRequests(true)
        send("""HEAD / HTTP/1.1
             |Host: example.com
             |Connection: close
             |
             |""")
        val data = TestPublisher.manualProbe[ByteString]()
        inside(expectRequest()) {
          case HttpRequest(GET, _, _, _, _) =>
            responses.sendNext(HttpResponse(entity = CloseDelimited(ContentTypes.`text/plain(UTF-8)`,
              Source.fromPublisher(data))))
            val dataSub = data.expectSubscription()
            dataSub.expectCancellation()
            netOut.expectBytes(1)
        }
        netOut.expectComplete()

        netIn.sendComplete()
      })

    "produce a `100 Continue` response when requested by a `Default` entity" in assertAllStagesStopped(new TestSetup {
      send("""POST / HTTP/1.1
             |Host: example.com
             |Expect: 100-continue
             |Content-Length: 16
             |
             |""")
      inside(expectRequest()) {
        case HttpRequest(POST, _, _, Default(ContentType(`application/octet-stream`, None), 16, data), _) =>
          val dataProbe = TestSubscriber.manualProbe[ByteString]()
          data.to(Sink.fromSubscriber(dataProbe)).run()
          val dataSub = dataProbe.expectSubscription()
          netOut.expectNoBytes(50.millis.dilated)
          dataSub.request(1) // triggers `100 Continue` response
          expectResponseWithWipedDate(
            """HTTP/1.1 100 Continue
              |Server: pekko-http/test
              |Date: XXXX
              |
              |""")
          dataProbe.expectNoMessage(50.millis)
          send("0123456789ABCDEF")
          dataProbe.expectNext(ByteString("0123456789ABCDEF"))
          dataSub.request(1)
          dataProbe.expectComplete()
          responses.sendNext(HttpResponse(entity = "Yeah"))
          expectResponseWithWipedDate(
            """HTTP/1.1 200 OK
              |Server: pekko-http/test
              |Date: XXXX
              |Content-Type: text/plain; charset=UTF-8
              |Content-Length: 4
              |
              |Yeah""")
      }

      netIn.sendComplete()
      netOut.expectComplete()
    })

    "produce a `100 Continue` response when requested by a `Default` entity and some data sent early" in
    assertAllStagesStopped(
      new TestSetup {
        send("""POST / HTTP/1.1
             |Host: example.com
             |Expect: 100-continue
             |Content-Length: 24
             |
             |0123456789ABCDEF""") // only 16 bytes get send at first
        inside(expectRequest()) {
          case HttpRequest(POST, _, _, Default(ContentType(`application/octet-stream`, None), 24, data), _) =>
            val dataProbe = TestSubscriber.manualProbe[ByteString]()
            data.to(Sink.fromSubscriber(dataProbe)).run()
            val dataSub = dataProbe.expectSubscription()
            netOut.expectNoBytes(50.millis.dilated)
            dataSub.request(1) // triggers `100 Continue` response
            expectResponseWithWipedDate(
              """HTTP/1.1 100 Continue
              |Server: pekko-http/test
              |Date: XXXX
              |
              |""")
            dataProbe.expectNext(ByteString("0123456789ABCDEF"))
            dataSub.request(1)
            dataProbe.expectNoMessage(50.millis)
            send("GHIJKLMN") // send missing 8 bytes
            dataProbe.expectNext(ByteString("GHIJKLMN"))
            dataSub.request(1)
            dataProbe.expectComplete()
            responses.sendNext(HttpResponse(entity = "Yeah"))
            expectResponseWithWipedDate(
              """HTTP/1.1 200 OK
              |Server: pekko-http/test
              |Date: XXXX
              |Content-Type: text/plain; charset=UTF-8
              |Content-Length: 4
              |
              |Yeah""")
        }

        netIn.sendComplete()
        netOut.expectComplete()
      })

    "not produce a `100 Continue` response for a `Strict` entity when all data sent early" in assertAllStagesStopped(
      new TestSetup {
        send("""POST / HTTP/1.1
             |Host: example.com
             |Expect: 100-continue
             |Content-Length: 16
             |
             |0123456789ABCDEF""")

        val HttpRequest(POST, _, _, Strict(ContentType(`application/octet-stream`, None), data), _) = expectRequest()
        data shouldEqual ByteString("0123456789ABCDEF")

        responses.sendNext(HttpResponse(entity = "Yeah"))

        expectResponseWithWipedDate(
          """HTTP/1.1 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 4
          |
          |Yeah""")

        netIn.sendComplete()
        netOut.expectComplete()
      })

    "not produce a `100 Continue` response if `Strict` entity is empty because `Content-Length` header is 0" in
    assertAllStagesStopped(
      new TestSetup {
        send("""POST / HTTP/1.1
             |Host: example.com
             |Expect: 100-continue
             |Content-Length: 0
             |
             |""")

        val HttpRequest(POST, _, _, Strict(ContentTypes.NoContentType, ByteString.empty), _) = expectRequest()
        responses.sendNext(HttpResponse(entity = "Yeah"))

        expectResponseWithWipedDate(
          """HTTP/1.1 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 4
          |
          |Yeah""")

        netIn.sendComplete()
        netOut.expectComplete()
      })

    "not produce a `100 Continue` response if `Strict` entity is empty because `Content-Length` header is missing" in
    assertAllStagesStopped(
      new TestSetup {
        send("""POST / HTTP/1.1
             |Host: example.com
             |Expect: 100-continue
             |
             |""")

        val HttpRequest(POST, _, _, Strict(ContentTypes.NoContentType, ByteString.empty), _) = expectRequest()
        responses.sendNext(HttpResponse(entity = "Yeah"))

        expectResponseWithWipedDate(
          """HTTP/1.1 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 4
          |
          |Yeah""")

        netIn.sendComplete()
        netOut.expectComplete()
      })

    "produce a `100 Continue` response when requested by a `Chunked` entity" in assertAllStagesStopped(new TestSetup {
      send("""POST / HTTP/1.1
             |Host: example.com
             |Expect: 100-continue
             |Transfer-Encoding: chunked
             |
             |""")
      inside(expectRequest()) {
        case HttpRequest(POST, _, _, Chunked(ContentType(`application/octet-stream`, None), data), _) =>
          val dataProbe = TestSubscriber.manualProbe[ChunkStreamPart]()
          data.to(Sink.fromSubscriber(dataProbe)).run()
          val dataSub = dataProbe.expectSubscription()
          netOut.expectNoBytes(50.millis.dilated)
          dataSub.request(2) // triggers `100 Continue` response
          expectResponseWithWipedDate(
            """HTTP/1.1 100 Continue
              |Server: pekko-http/test
              |Date: XXXX
              |
              |""")
          dataProbe.expectNoMessage(50.millis)
          send("""10
                 |0123456789ABCDEF
                 |0
                 |
                 |""")
          dataProbe.expectNext(Chunk(ByteString("0123456789ABCDEF")))
          dataProbe.expectNext(LastChunk)
          dataSub.request(1)
          dataProbe.expectComplete()
          responses.sendNext(HttpResponse(entity = "Yeah"))
          expectResponseWithWipedDate(
            """HTTP/1.1 200 OK
              |Server: pekko-http/test
              |Date: XXXX
              |Content-Type: text/plain; charset=UTF-8
              |Content-Length: 4
              |
              |Yeah""")
      }

      netIn.sendComplete()
      netOut.expectComplete()
    })

    "render a closing response instead of `100 Continue` if request entity is not requested" in assertAllStagesStopped(
      new TestSetup {
        send(
          """POST / HTTP/1.1
             |Host: example.com
             |Expect: 100-continue
             |Content-Length: 16
             |
             |""")
        inside(expectRequest()) {
          case HttpRequest(POST, _, _, Default(ContentType(`application/octet-stream`, None), 16, data), _) =>
            responses.sendNext(HttpResponse(entity = "Yeah"))
            expectResponseWithWipedDate(
              """HTTP/1.1 200 OK
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: close
              |Content-Type: text/plain; charset=UTF-8
              |Content-Length: 4
              |
              |Yeah""")
        }

        // Verify the server completes its output before the peer signals end of input.
        netOut.expectComplete()
        netIn.sendComplete()
        requests.expectError()
      })

    "produce a `100 Continue` response before a `101 Switching Protocols` response for a `Strict` entity" in
    assertAllStagesStopped(
      new TestSetup {
        send(
          """POST / HTTP/1.1
            |Host: example.com
            |Upgrade: test
            |Connection: upgrade
            |Expect: 100-continue
            |Content-Length: 16
            |
            |0123456789ABCDEF""")
        inside(expectRequest()) {
          case HttpRequest(POST, _, _, Strict(_, data), _) =>
            data shouldEqual ByteString("0123456789ABCDEF")
            netOut.expectNoBytes(50.millis.dilated)
            responses.sendNext(switchingProtocolsResponse)
            expectResponseWithWipedDate(
              """HTTP/1.1 100 Continue
                |Server: pekko-http/test
                |Date: XXXX
                |
                |""")
            expectResponseWithWipedDate(
              """HTTP/1.1 101 Switching Protocols
                |Upgrade: test
                |Server: pekko-http/test
                |Date: XXXX
                |Connection: upgrade
                |
                |""")
            send("ping")
            netOut.expectUtf8EncodedString("ping")
        }

        netIn.sendComplete()
        netOut.expectComplete()
      })

    "produce only one `100 Continue` response before a `101 Switching Protocols` response if the request entity was requested" in
    assertAllStagesStopped(
      new TestSetup {
        send(
          """POST / HTTP/1.1
            |Host: example.com
            |Upgrade: test
            |Connection: upgrade
            |Expect: 100-continue
            |Content-Length: 16
            |
            |""")
        inside(expectRequest()) {
          case HttpRequest(POST, _, _, Default(ContentType(`application/octet-stream`, None), 16, data), _) =>
            val dataProbe = TestSubscriber.manualProbe[ByteString]()
            data.to(Sink.fromSubscriber(dataProbe)).run()
            val dataSub = dataProbe.expectSubscription()
            dataSub.request(2) // triggers `100 Continue` response
            expectResponseWithWipedDate(
              """HTTP/1.1 100 Continue
                |Server: pekko-http/test
                |Date: XXXX
                |
                |""")
            send("0123456789ABCDEF")
            dataProbe.expectNext(ByteString("0123456789ABCDEF"))
            dataProbe.expectComplete()
            responses.sendNext(switchingProtocolsResponse)
            expectResponseWithWipedDate(
              """HTTP/1.1 101 Switching Protocols
                |Upgrade: test
                |Server: pekko-http/test
                |Date: XXXX
                |Connection: upgrade
                |
                |""")
            send("ping")
            netOut.expectUtf8EncodedString("ping")
        }

        netIn.sendComplete()
        netOut.expectComplete()
      })

    "not produce a `100 Continue` response when a custom upgrade acceptance does not switch the protocol" in
    assertAllStagesStopped(new CustomUpgradeTestSetup {
      offerProtocol()
      val earlierOffer = Http1ProtocolUpgrade.fromRequest(expectRequest()).get
      responses.sendNext(HttpResponse())
      expectResponseWithWipedDate(
        """HTTP/1.1 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Content-Length: 0
          |
          |""")

      send(
        """POST / HTTP/1.1
          |Host: example.com
          |Upgrade: example-probe
          |Connection: upgrade
          |Expect: 100-continue
          |Content-Length: 16
          |
          |0123456789ABCDEF""")
      // A request with an expectation is never offered for an upgrade, so the acceptance of the earlier offer is
      // answered with 503 instead of 101, and no 100 response must precede it.
      Http1ProtocolUpgrade.fromRequest(expectRequest()) shouldBe None
      responses.sendNext(earlierOffer.accept(_ => fail("the handler of an offer that is over must not be created")))
      expectResponseWithWipedDate(
        """HTTP/1.1 503 Service Unavailable
          |Server: pekko-http/test
          |Date: XXXX
          |Content-Length: 0
          |
          |""")
      shutdownBlueprint()
    })

    "not fail with 'Cannot pull port (ControllerStage.requestParsingIn) twice' for early response to `100 Continue` request (after 100-Continue has been sent)" in
    assertAllStagesStopped(
      new TestSetup {
        send("""POST / HTTP/1.1
             |Host: example.com
             |Expect: 100-continue
             |Content-Length: 16
             |
             |""")
        val req = expectRequest()
        netOut.expectNoBytes(50.millis)
        val dataProbe = ByteStringSinkProbe()
        req.entity.dataBytes.to(dataProbe.sink).run()
        dataProbe.ensureSubscription()
        dataProbe.request(1) // trigger 100-Continue response

        expectResponseWithWipedDate(
          """HTTP/1.1 100 Continue
          |Server: pekko-http/test
          |Date: XXXX
          |
          |""")

        val dataOutProbe = TestPublisher.probe[ByteString]()
        val outEntity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, 4, Source.fromPublisher(dataOutProbe))

        // send early response
        responses.sendNext(HttpResponse(entity = outEntity))
        expectResponseWithWipedDate(
          """HTTP/1.1 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Connection: close
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 4
          |
          |""")

        // interleave sending of response with actual reception of request entity
        send("abc")
        dataProbe.expectUtf8EncodedString("abc")
        dataOutProbe.sendNext(ByteString("Yeah"))
        netOut.expectUtf8EncodedString("Yeah")
        dataOutProbe.sendComplete()

        netIn.sendComplete()
        netOut.expectComplete()
      })

    "not fail with 'Cannot pull port (ControllerStage.requestParsingIn) twice' for early response to `100 Continue` request (before 100-Continue has been sent)" in
    assertAllStagesStopped(
      new TestSetup {
        send("""POST / HTTP/1.1
             |Host: example.com
             |Expect: 100-continue
             |Content-Length: 16
             |
             |""")
        val req = expectRequest()

        val dataOutProbe = TestPublisher.probe[ByteString]()
        val outEntity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, 4, Source.fromPublisher(dataOutProbe))

        // send early response without waiting for 100 Continue to be sent (classical use case of 100 Continue in the first place)
        responses.sendNext(HttpResponse(entity = outEntity))
        expectResponseWithWipedDate(
          """HTTP/1.1 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Connection: close
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 4
          |
          |""")

        // client chose to send data anyways (which is allowed by the spec)
        send("abc")
        val dataProbe = ByteStringSinkProbe()
        req.entity.dataBytes.to(dataProbe.sink).run()
        dataProbe.expectUtf8EncodedString("abc")

        // then finish response
        dataOutProbe.sendNext(ByteString("Yeah"))
        netOut.expectUtf8EncodedString("Yeah")
        dataOutProbe.sendComplete()

        netIn.sendComplete()
        netOut.expectComplete()
      })

    "render a 500 response on response stream errors from the application" in assertAllStagesStopped(new TestSetup {
      send("""GET / HTTP/1.1
             |Host: example.com
             |
             |""".stripMarginWithNewline("\r\n"))

      expectRequest().mapHeaders(_.filterNot(_.is("timeout-access"))) shouldEqual HttpRequest(
        uri = "http://example.com/", headers = List(Host("example.com")))

      responses.expectRequest()
      responses.sendError(new RuntimeException("CRASH BOOM BANG"))

      expectResponseWithWipedDate(
        """HTTP/1.1 500 Internal Server Error
          |Server: pekko-http/test
          |Date: XXXX
          |Connection: close
          |Content-Length: 0
          |
          |""")

      netIn.sendComplete()
      netOut.expectComplete()
    })

    "log error and reset connection when the response stream fails" in assertAllStagesStopped(new TestSetup {

      send("""POST /inject-meteor HTTP/1.1
             |Host: example.com
             |
             |""".stripMarginWithNewline("\r\n"))

      expectRequest()

      val dataOutProbe = TestPublisher.probe[ByteString]()
      val outEntity =
        HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(dataOutProbe))

      responses.sendNext(HttpResponse(entity = outEntity))
      expectResponseWithWipedDate(
        """HTTP/1.1 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Transfer-Encoding: chunked
          |Content-Type: application/octet-stream
          |
          |""")
      dataOutProbe.sendNext(ByteString("Hello"))
      netOut.expectUtf8EncodedString("5\r\nHello\r\n")

      EventFilter.error(
        "Response stream for [POST /inject-meteor] failed with 'Meteor wiped data center'. Aborting connection.",
        occurrences = 1).intercept {
        dataOutProbe.sendError(new RuntimeException("Meteor wiped data center"))
      }

      val error = netOut.expectError()
      netIn.sendError(error) // close loop
    })

    def bananaCharger: Source[Nothing, NotUsed] =
      Source.fromGraph(new GraphStage[SourceShape[Nothing]] {
        val out = Outlet[Nothing]("nonono")
        override def shape: SourceShape[Nothing] = SourceShape(out)
        override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
          throw new RuntimeException("Banana recharging not (yet) supported")
      })

    "log error and reset connection when the response stream materialization fails" in assertAllStagesStopped(
      new TestSetup {
        send("""POST /recharge-banana HTTP/1.1
             |Host: example.com
             |
             |""".stripMarginWithNewline("\r\n"))

        expectRequest()

        val outEntity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, bananaCharger)

        EventFilter.error(
          "Rendering of response failed because response entity stream materialization failed with 'Banana recharging not (yet) supported'. Sending out 500 response instead.",
          occurrences = 1).intercept {
          responses.sendNext(HttpResponse(entity = outEntity))
        }

        expectResponseWithWipedDate(
          """HTTP/1.1 500 Internal Server Error
          |Server: pekko-http/test
          |Date: XXXX
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 35
          |
          |There was an internal server error.""")

        netIn.sendComplete()
        netOut.expectComplete()
      })

    "close the connection when the materialization of the stream of a closing response fails" in assertAllStagesStopped(
      new TestSetup {
        requests.request(2)
        send("GET /1 HTTP/1.1\r\nHost: example.com\r\n\r\n" * 2)
        requests.expectNext()

        EventFilter.error(start = "Rendering of response failed", occurrences = 1).intercept {
          responses.sendNext(HttpResponse(entity = CloseDelimited(ContentTypes.`application/octet-stream`,
            bananaCharger)))
        }

        expectResponseWithWipedDate(
          """HTTP/1.1 500 Internal Server Error
          |Server: pekko-http/test
          |Date: XXXX
          |Connection: close
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 35
          |
          |There was an internal server error.""")
        netOut.expectComplete()
        requests.expectError() // and no further request before that
        netIn.sendComplete()
        responses.sendComplete()
      })

    "send the response to a pipelined request after the materialization of a response stream failed" in
    assertAllStagesStopped(new TestSetup {
      override def settings = super.settings.withPipeliningLimit(2)

      requests.request(2)
      send("GET /1 HTTP/1.1\r\nHost: example.com\r\n\r\n" * 2)
      requests.expectNextN(2)

      EventFilter.error(start = "Rendering of response failed", occurrences = 1).intercept {
        responses.sendNext(HttpResponse(entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`,
          bananaCharger)))
        responses.sendNext(HttpResponse(entity = "second"))
      }

      expectResponseWithWipedDate(
        """HTTP/1.1 500 Internal Server Error
          |Server: pekko-http/test
          |Date: XXXX
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 35
          |
          |There was an internal server error.""")
      expectResponseWithWipedDate(
        """HTTP/1.1 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 6
          |
          |second""")
      netIn.sendComplete()
      netOut.expectComplete()
    })

    "correctly consume and render large requests and responses" in assertAllStagesStopped(new TestSetup {
      send("""POST / HTTP/1.1
             |Host: example.com
             |Content-Length: 100000
             |
             |""")

      val HttpRequest(POST, _, _, entity, _) = expectRequest()
      responses.sendNext(HttpResponse(entity = entity))

      expectResponseWithWipedDate(
        """HTTP/1.1 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Connection: close
          |Content-Type: application/octet-stream
          |Content-Length: 100000
          |
          |""")

      val random = new Random()
      @tailrec def rec(bytesLeft: Int): Unit =
        if (bytesLeft > 0) {
          val count = math.min(random.nextInt(1000) + 1, bytesLeft)
          val data = random.alphanumeric.take(count).mkString
          send(data)
          netOut.expectUtf8EncodedString(data)
          rec(bytesLeft - count)
        }
      rec(100000)

      netIn.sendComplete()
      responses.sendComplete()
      requests.request(1)
      requests.expectComplete()
      netOut.expectComplete()
    })

    "not leak stages when network fails while streaming response" in assertAllStagesStopped(new TestSetup {
      send("""GET / HTTP/1.1
             |Host: example.com
             |
             |""")

      expectRequest()
      val dataOut = TestPublisher.probe[ByteString]()
      val entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(dataOut))
      responses.sendNext(HttpResponse(entity = entity))

      expectResponseWithWipedDate(
        """HTTP/1.1 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Transfer-Encoding: chunked
          |Content-Type: application/octet-stream
          |
          |""")

      dataOut.sendNext(ByteString("hello "))
      netOut.expectUtf8EncodedString("6\r\nhello \r\n")

      dataOut.sendNext(ByteString("world"))
      netOut.expectUtf8EncodedString("5\r\nworld\r\n")

      netIn.sendError(new RuntimeException("network error"))
    })

    "deliver a request with a non-RFC3986 request-target" in assertAllStagesStopped(new TestSetup {
      send("""GET //foo HTTP/1.1
             |Host: example.com
             |
             |""")

      expectRequest().mapHeaders(_.filterNot(_.is("timeout-access"))) shouldEqual HttpRequest(
        uri = "http://example.com//foo", headers = List(Host("example.com")))
      shutdownBlueprint()
    })

    "use default-host-header for HTTP/1.0 requests" in assertAllStagesStopped(new TestSetup {
      send("""GET /abc HTTP/1.0
             |
             |""")

      expectRequest().mapHeaders(_.filterNot(_.is("timeout-access"))) shouldEqual HttpRequest(
        uri = "http://example.com/abc", protocol = HttpProtocols.`HTTP/1.0`)

      override def settings: ServerSettings = super.settings.withDefaultHostHeader(Host("example.com"))

      shutdownBlueprint()
    })

    "reuse a direct HTTP/1.0 connection after a complete keep-alive response" in assertAllStagesStopped(
      new TestSetup {
        val protocol = HttpProtocols.`HTTP/1.0`

        for ((path, body) <- List("/first" -> "first response", "/second" -> "second response")) {
          send(s"""GET $path HTTP/1.0
                 |Host: example.com
                 |Connection: keep-alive
                 |
                 |""")

          val received = expectRequest()
          received.method shouldBe GET
          received.protocol shouldBe protocol
          received.uri.path.toString shouldBe path

          val entity = HttpEntity(body)
          responses.sendNext(HttpResponse(entity = entity, protocol = protocol))
          expectResponseWithWipedDate(
            s"""HTTP/1.0 200 OK
               |Server: pekko-http/test
               |Date: XXXX
               |Connection: Keep-Alive
               |Content-Type: text/plain; charset=UTF-8
               |Content-Length: ${entity.data.length}
               |
               |$body""")
        }

        shutdownBlueprint()
      })

    "fail an HTTP/1.0 request with 400 if no default-host-header is set" in assertAllStagesStopped(new TestSetup {
      send("""GET /abc HTTP/1.0
             |
             |""")

      requests.request(1)

      expectResponseWithWipedDate(
        """|HTTP/1.1 400 Bad Request
           |Server: pekko-http/test
           |Date: XXXX
           |Connection: close
           |Content-Type: text/plain; charset=UTF-8
           |Content-Length: 110
           |
           |Cannot establish effective URI of request to `/abc`, request has a relative URI and is missing a `Host` header""")

      netIn.sendComplete()
      netOut.expectComplete()
    })

    "support remote-address-attribute" in assertAllStagesStopped(new TestSetup {
      lazy val theAddress = InetAddress.getByName("127.5.2.1")

      override def settings: ServerSettings = super.settings.withRemoteAddressAttribute(true)

      override def modifyServer(server: ServerLayer): ServerLayer = {
        BidiFlow.fromGraph(server.withAttributes(
          HttpAttributes.remoteAddress(new InetSocketAddress(theAddress, 8080))))
      }

      send(
        """GET / HTTP/1.1
            |Host: example.com
            |X-Forwarded-For: 123.123.123.123
            |X-Real-Ip: 123.123.123.123
            |Remote-Address: 123.123.123.123
            |
            |""".stripMarginWithNewline("\r\n"))

      val request = expectRequest()
      request.attributes(AttributeKeys.remoteAddress) should equal(RemoteAddress(theAddress, Some(8080)))
      shutdownBlueprint()
    })

    "don't leak stages when connection is closed for request".which {
      "uses GET method with an unread empty chunked entity" in assertAllStagesStopped(new TestSetup {
        send("""GET / HTTP/1.1
               |Host: example.com
               |Connection: close
               |Transfer-Encoding: chunked
               |
               |0
               |
               |""")

        expectRequest()
        // entity was not read

        // send out an 200 OK response
        responses.sendNext(HttpResponse())

        netIn.sendComplete()
        netOut.cancel()

        requests.expectError()
      })

      "uses GET request with an unread truncated chunked entity" in assertAllStagesStopped(new TestSetup {
        send("""GET / HTTP/1.1
               |Host: example.com
               |Connection: close
               |Transfer-Encoding: chunked
               |
               |0
               |""")

        expectRequest()
        // entity was not read

        // send out an 200 OK response
        responses.sendNext(HttpResponse())

        netIn.sendComplete()
        netOut.cancel()

        requests.expectError()
      })

      "uses GET request with a truncated default entity" in assertAllStagesStopped(new TestSetup {
        send("""GET / HTTP/1.1
               |Host: example.com
               |Content-Length: 1
               |
               |""")

        expectRequest()
        // entity was not read

        // send out an 200 OK response
        responses.sendNext(HttpResponse())

        netIn.sendComplete()
        netOut.cancel()

        requests.expectError()
      })
    }

    for ((protocol, requestConnection) <- Seq(
        HttpProtocols.`HTTP/1.1` -> Connection("close"),
        HttpProtocols.`HTTP/1.0` -> Connection("close"),
        HttpProtocols.`HTTP/1.0` -> Connection("close", "keep-alive")))
      s"honor explicit request connection close with a keep-alive response on ${protocol.value} (${requestConnection.value})" in
      assertAllStagesStopped(new TestSetup {
        send(s"""GET / ${protocol.value}
                |Host: example.com
                |Connection: ${requestConnection.value}
                |
                |""")

        val received = expectRequest()
        received.protocol shouldBe protocol
        received.header[Connection] shouldBe Some(requestConnection)
        received.attributes shouldBe empty

        responses.sendNext(HttpResponse(headers = Connection("keep-alive") :: Nil, entity = "done",
          protocol = protocol))
        expectResponseWithWipedDate(
          s"""${protocol.value} 200 OK
             |Server: pekko-http/test
             |Date: XXXX
             |Connection: close
             |Content-Type: text/plain; charset=UTF-8
             |Content-Length: 4
             |
             |done""")
        expectNetworkClose()
        closeNetworkInput()
      })

    "preserve a keep-alive response for an HTTP/1.0 request without an explicit close" in
    assertAllStagesStopped(new TestSetup {
      send("""GET / HTTP/1.0
             |Host: example.com
             |
             |""")

      expectRequest().header[Connection] shouldBe None
      responses.sendNext(HttpResponse(headers = Connection("keep-alive") :: Nil, entity = "done",
        protocol = HttpProtocols.`HTTP/1.0`))
      expectResponseWithWipedDate(
        """HTTP/1.0 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Connection: Keep-Alive
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 4
          |
          |done""")
      shutdownBlueprint()
    })

    "reuse an HTTP/1.0 connection after a streamed request without an explicit close that got a keep-alive response" in
    assertAllStagesStopped(new TestSetup {
      val protocol = HttpProtocols.`HTTP/1.0`

      // the entity comes after the request header, so it is streamed
      send("""POST /first HTTP/1.0
             |Host: example.com
             |Content-Length: 3
             |
             |""")
      send("abc")

      val first = expectRequest()
      first.uri.path.toString shouldBe "/first"
      first.header[Connection] shouldBe None
      first.entity shouldBe a[HttpEntity.Default]
      first.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).awaitResult(3.seconds.dilated)
        .utf8String shouldEqual "abc"

      responses.sendNext(HttpResponse(headers = Connection("keep-alive") :: Nil, entity = "done", protocol = protocol))
      expectResponseWithWipedDate(
        """HTTP/1.0 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Connection: Keep-Alive
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 4
          |
          |done""")

      send("""GET /second HTTP/1.0
             |Host: example.com
             |Connection: keep-alive
             |
             |""")

      val second = expectRequest()
      second.method shouldBe GET
      second.uri.path.toString shouldBe "/second"

      responses.sendNext(HttpResponse(entity = "again", protocol = protocol))
      expectResponseWithWipedDate(
        """HTTP/1.0 200 OK
          |Server: pekko-http/test
          |Date: XXXX
          |Connection: Keep-Alive
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 5
          |
          |again""")

      shutdownBlueprint()
    })

    "add `Connection: close` to early responses" in assertAllStagesStopped(new TestSetup {
      send("""POST / HTTP/1.1
             |Host: example.com
             |Content-Length: 100000
             |
             |""")

      val HttpRequest(POST, _, _, entity, _) = expectRequest()
      responses.sendNext(HttpResponse(status = StatusCodes.InsufficientStorage))
      entity.dataBytes.runWith(Sink.ignore)

      expectResponseWithWipedDate(
        """HTTP/1.1 507 Insufficient Storage
          |Server: pekko-http/test
          |Date: XXXX
          |Connection: close
          |Content-Length: 0
          |
          |""")

      requests.expectError()
      netOut.expectComplete()
      netIn.sendComplete()
    })

    "add `Connection: close` to early responses if HttpResponse includes `Connection: keep-alive` header" in
    assertAllStagesStopped(
      new TestSetup {
        send("""POST / HTTP/1.1
             |Host: example.com
             |Content-Length: 100000
             |
             |""")

        val HttpRequest(POST, _, _, entity, _) = expectRequest()
        responses.sendNext(HttpResponse(status = StatusCodes.InsufficientStorage,
          headers = Connection("keep-alive") :: Nil))
        entity.dataBytes.runWith(Sink.ignore)

        expectResponseWithWipedDate(
          """HTTP/1.1 507 Insufficient Storage
          |Server: pekko-http/test
          |Date: XXXX
          |Connection: close
          |Content-Length: 0
          |
          |""")

        requests.expectError()
        netOut.expectComplete()
        netIn.sendComplete()
      })

    "support request length verification".which(afterWord("is defined via") {

      class LengthVerificationTest(maxContentLength: Int) extends TestSetup(maxContentLength) {
        val entityBase = "0123456789ABCD"
        def sendStrictRequestWithLength(bytes: Int) =
          send(s"""POST /foo HTTP/1.1
                 |Host: example.com
                 |Content-Length: $bytes
                 |
                 |${entityBase.take(bytes)}""")
        def sendDefaultRequestWithLength(bytes: Int) = {
          send(s"""POST /foo HTTP/1.1
                 |Host: example.com
                 |Content-Length: $bytes
                 |
                 |${entityBase.take(3)}""")
          send(entityBase.slice(3, 7))
          send(entityBase.slice(7, bytes))
        }
        def sendChunkedRequestWithLength(bytes: Int) =
          send(s"""POST /foo HTTP/1.1
                 |Host: example.com
                 |Transfer-Encoding: chunked
                 |
                 |3
                 |${entityBase.take(3)}
                 |4
                 |${entityBase.slice(3, 7)}
                 |${bytes - 7}
                 |${entityBase.slice(7, bytes)}
                 |0
                 |
                 |""")

        implicit class XRequest(request: HttpRequest) {
          def expectEntity[T <: HttpEntity: ClassTag](bytes: Int) =
            inside(request) {
              case HttpRequest(POST, _, _, entity: T, _) =>
                entity.toStrict(100.millis.dilated).awaitResult(
                  100.millis.dilated).data.utf8String shouldEqual entityBase.take(bytes)
            }

          def expectDefaultEntityWithSizeError(limit: Int, actualSize: Int) =
            inside(request) {
              case HttpRequest(POST, _, _, entity @ HttpEntity.Default(_, `actualSize`, _), _) =>
                val origError = the[Exception]
                  .thrownBy(entity.dataBytes.runFold(ByteString.empty)(_ ++ _).awaitResult(3.seconds.dilated))

                log.error(origError, "Original Error")
                val error = origError.getCause

                error shouldEqual EntityStreamSizeException(limit, Some(actualSize))
                error.getMessage should include("exceeded size limit")

                responses.sendError(error.asInstanceOf[Exception])

                expectResponseWithWipedDate(
                  s"""HTTP/1.1 413 Content Too Large
                      |Server: pekko-http/test
                      |Date: XXXX
                      |Connection: close
                      |Content-Type: text/plain; charset=UTF-8
                      |Content-Length: 75
                      |
                  |Request Content-Length of $actualSize bytes exceeds the configured limit of $limit bytes""")
            }

          def expectChunkedEntityWithSizeError(limit: Int) =
            inside(request) {
              case HttpRequest(POST, _, _, entity: HttpEntity.Chunked, _) =>
                val origError = the[Exception]
                  .thrownBy(entity.dataBytes.runFold(ByteString.empty)(_ ++ _).awaitResult(3.seconds.dilated))

                log.error(origError, "Original Error")
                val error = origError.getCause
                error shouldEqual EntityStreamSizeException(limit, None)
                error.getMessage should include("exceeded size limit")

                responses.sendError(error.asInstanceOf[Exception])

                expectResponseWithWipedDate(
                  s"""HTTP/1.1 413 Content Too Large
                    |Server: pekko-http/test
                    |Date: XXXX
                    |Connection: close
                    |Content-Type: text/plain; charset=UTF-8
                    |Content-Length: 81
                    |
                    |Aggregated data length of request entity exceeds the configured limit of $limit bytes""")
            }
        }
      }

      "the config setting (strict entity)" in new LengthVerificationTest(maxContentLength = 10) {
        sendStrictRequestWithLength(10)
        expectRequest().expectEntity[HttpEntity.Strict](10)

        simpleResponse()

        // entities that would be strict but have a Content-Length > the configured maximum are delivered
        // as single element Default entities!
        sendStrictRequestWithLength(11)
        expectRequest().expectDefaultEntityWithSizeError(limit = 10, actualSize = 11)
      }

      "the config setting (default entity)" in new LengthVerificationTest(maxContentLength = 10) {
        sendDefaultRequestWithLength(10)
        expectRequest().expectEntity[HttpEntity.Default](10)

        simpleResponse()

        sendDefaultRequestWithLength(11)
        expectRequest().expectDefaultEntityWithSizeError(limit = 10, actualSize = 11)
      }

      "the config setting (chunked entity)" in new LengthVerificationTest(maxContentLength = 10) {
        sendChunkedRequestWithLength(10)
        expectRequest().expectEntity[HttpEntity.Chunked](10)

        simpleResponse()

        sendChunkedRequestWithLength(11)
        expectRequest().expectChunkedEntityWithSizeError(limit = 10)
      }

      "a smaller programmatically-set limit (strict entity)" in new LengthVerificationTest(maxContentLength = 12) {
        sendStrictRequestWithLength(10)
        expectRequest().mapEntity(_.withSizeLimit(10)).expectEntity[HttpEntity.Strict](10)

        simpleResponse()
        // entities that would be strict but have a Content-Length > the configured maximum are delivered
        // as single element Default entities!
        sendStrictRequestWithLength(11)
        expectRequest().mapEntity(_.withSizeLimit(10)).expectDefaultEntityWithSizeError(limit = 10, actualSize = 11)
      }

      "a smaller programmatically-set limit (default entity)" in new LengthVerificationTest(maxContentLength = 12) {
        sendDefaultRequestWithLength(10)
        expectRequest().mapEntity(_.withSizeLimit(10)).expectEntity[HttpEntity.Default](10)

        simpleResponse()

        sendDefaultRequestWithLength(11)
        expectRequest().mapEntity(_.withSizeLimit(10)).expectDefaultEntityWithSizeError(limit = 10, actualSize = 11)
      }

      "a smaller programmatically-set limit (chunked entity)" in new LengthVerificationTest(maxContentLength = 12) {
        sendChunkedRequestWithLength(10)
        expectRequest().mapEntity(_.withSizeLimit(10)).expectEntity[HttpEntity.Chunked](10)

        simpleResponse()

        sendChunkedRequestWithLength(11)
        expectRequest().mapEntity(_.withSizeLimit(10)).expectChunkedEntityWithSizeError(limit = 10)
      }

      "a larger programmatically-set limit (strict entity)" in new LengthVerificationTest(maxContentLength = 8) {
        // entities that would be strict but have a Content-Length > the configured maximum are delivered
        // as single element Default entities!
        sendStrictRequestWithLength(10)
        expectRequest().mapEntity(_.withSizeLimit(10)).expectEntity[HttpEntity.Default](10)

        simpleResponse()

        sendStrictRequestWithLength(11)
        expectRequest().mapEntity(_.withSizeLimit(10)).expectDefaultEntityWithSizeError(limit = 10, actualSize = 11)
      }

      "a larger programmatically-set limit (default entity)" in new LengthVerificationTest(maxContentLength = 8) {
        sendDefaultRequestWithLength(10)
        expectRequest().mapEntity(_.withSizeLimit(10)).expectEntity[HttpEntity.Default](10)

        simpleResponse()

        sendDefaultRequestWithLength(11)
        expectRequest().mapEntity(_.withSizeLimit(10)).expectDefaultEntityWithSizeError(limit = 10, actualSize = 11)
      }

      "a larger programmatically-set limit (chunked entity)" in new LengthVerificationTest(maxContentLength = 8) {
        sendChunkedRequestWithLength(10)
        expectRequest().mapEntity(_.withSizeLimit(10)).expectEntity[HttpEntity.Chunked](10)

        simpleResponse()

        sendChunkedRequestWithLength(11)
        expectRequest().mapEntity(_.withSizeLimit(10)).expectChunkedEntityWithSizeError(limit = 10)
      }

      "the config setting applied before another attribute (default entity)" in new LengthVerificationTest(
        maxContentLength = 10) {
        def nameDataSource(name: String): RequestEntity => RequestEntity = {
          case x: HttpEntity.Default => x.copy(data = x.data.named(name))
          case _                     => ??? // prevent a compile-time warning
        }
        sendDefaultRequestWithLength(10)
        expectRequest().mapEntity(nameDataSource("foo")).expectEntity[HttpEntity.Default](10)

        simpleResponse()

        sendDefaultRequestWithLength(11)
        expectRequest().mapEntity(nameDataSource("foo")).expectDefaultEntityWithSizeError(limit = 10, actualSize = 11)
      }
    })

    "reject CONNECT requests gracefully" in assertAllStagesStopped(new TestSetup {
      send("""CONNECT www.example.com:80 HTTP/1.1
             |Host: www.example.com:80
             |
             |""")

      requests.request(1)

      expectResponseWithWipedDate(
        """|HTTP/1.1 400 Bad Request
           |Server: pekko-http/test
           |Date: XXXX
           |Connection: close
           |Content-Type: text/plain; charset=UTF-8
           |Content-Length: 34
           |
           |CONNECT requests are not supported""")

      netIn.sendComplete()
      netOut.expectComplete()
    })

    "reject requests with an invalid URI schema" in assertAllStagesStopped(new TestSetup {
      send("""GET htp://www.example.com:80 HTTP/1.1
             |Host: www.example.com:80
             |
             |""")

      requests.request(1)

      expectResponseWithWipedDate(
        """|HTTP/1.1 400 Bad Request
           |Server: pekko-http/test
           |Date: XXXX
           |Connection: close
           |Content-Type: text/plain; charset=UTF-8
           |Content-Length: 64
           |
           |`uri` must have scheme "http", "https", "ws", "wss" or no scheme""")

      netIn.sendComplete()
      netOut.expectComplete()
    })

    "accept an absolute-form request with a query immediately after an IPv4 host" in
    assertAllStagesStopped(new TestSetup {
      send("""GET http://192.0.2.1?x=y HTTP/1.1
             |Host: 192.0.2.1
             |
             |""")

      val uri = expectRequest().uri
      uri.authority.host shouldEqual Uri.IPv4Host("192.0.2.1")
      uri.rawQueryString shouldEqual Some("x=y")
      simpleResponse()
      shutdownBlueprint()
    })

    "reject HTTP/1.1 requests with Host header that doesn't match absolute request target authority" in
    assertAllStagesStopped(
      new TestSetup {
        send("""GET http://www.example.com HTTP/1.1
             |Host: www.example.net
             |
             |""")

        requests.request(1)

        expectResponseWithWipedDate(
          """|HTTP/1.1 400 Bad Request
           |Server: pekko-http/test
           |Date: XXXX
           |Connection: close
           |Content-Type: text/plain; charset=UTF-8
           |Content-Length: 97
           |
           |'Host' header value of request to `http://www.example.com` doesn't match request target authority""")

        netIn.sendComplete()
        netOut.expectComplete()
      })

    // https://www.rfc-editor.org/rfc/rfc9112.html#section-3
    "reject HTTP/1.1 requests with an empty request target" in assertAllStagesStopped(
      new TestSetup {
        send("GET  HTTP/1.1\r\nHost: www.example.com\r\n\r\n")

        requests.request(1)

        expectResponseWithWipedDate(
          """|HTTP/1.1 400 Bad Request
           |Server: pekko-http/test
           |Date: XXXX
           |Connection: close
           |Content-Type: text/plain; charset=UTF-8
           |Content-Length: 22
           |
           |Illegal request-target""")

        netIn.sendComplete()
        netOut.expectComplete()
      })

    // https://www.rfc-editor.org/rfc/rfc9112.html#section-3.2.4
    "reject HTTP/1.1 requests with an asterisk-form request target and a method other than OPTIONS" in
    assertAllStagesStopped(
      new TestSetup {
        send("""GET * HTTP/1.1
             |Host: www.example.com
             |
             |""")

        requests.request(1)

        expectResponseWithWipedDate(
          """|HTTP/1.1 400 Bad Request
           |Server: pekko-http/test
           |Date: XXXX
           |Connection: close
           |Content-Type: text/plain; charset=UTF-8
           |Content-Length: 22
           |
           |Illegal request-target""")

        netIn.sendComplete()
        netOut.expectComplete()
      })

    "allow overriding the URI parsing error response" in assertAllStagesStopped(new TestSetup {
      override def settings: ServerSettings =
        super.settings.withParsingErrorHandler("org.apache.pekko.http.impl.engine.server.TestParsingErrorHandler$")

      send("""GET http://www.example.com/unparsable HTTP/1.1
             |Host: www.example.net
             |
             |""")

      requests.request(1)

      expectResponseWithWipedDate(
        """|HTTP/1.1 418 I'm a teapot
           |Server: pekko-http/test
           |Date: XXXX
           |Connection: close
           |Content-Type: text/plain; charset=UTF-8
           |Content-Length: 7
           |
           |Tea hea""")

      netIn.sendComplete()
      netOut.expectComplete()
    })

    "pass the rejected request to the parsing error handler" in assertAllStagesStopped(new TestSetup {
      override def settings: ServerSettings =
        super.settings.withParsingErrorHandler(
          "org.apache.pekko.http.impl.engine.server.ContextReportingParsingErrorHandler$")

      send("""GET /%% HTTP/1.1
             |Host: www.example.com
             |
             |""")

      requests.request(1)

      expectResponseWithWipedDate(
        """|HTTP/1.1 400 Bad Request
           |Server: pekko-http/test
           |Date: XXXX
           |Connection: close
           |Content-Type: text/plain; charset=UTF-8
           |Content-Length: 9
           |
           |GET /%% -""")

      netIn.sendComplete()
      netOut.expectComplete()
    })

    "pass the original authority-form target to the parsing error handler" in
    assertAllStagesStopped(new TestSetup {
      override def settings: ServerSettings =
        super.settings.withParsingErrorHandler(
          "org.apache.pekko.http.impl.engine.server.ContextReportingParsingErrorHandler$")
          .withRawRequestUriHeader(false)

      send("""GET user@[::1]:80 HTTP/1.0
             |
             |""")

      requests.request(1)

      expectResponseWithWipedDate(
        """|HTTP/1.1 400 Bad Request
           |Server: pekko-http/test
           |Date: XXXX
           |Connection: close
           |Content-Type: text/plain; charset=UTF-8
           |Content-Length: 19
           |
           |GET user@[::1]:80 -""")

      netIn.sendComplete()
      netOut.expectComplete()
    })

    "pass the original CONNECT target to the parsing error handler" in
    assertAllStagesStopped(new TestSetup {
      override def settings: ServerSettings =
        super.settings.withParsingErrorHandler(
          "org.apache.pekko.http.impl.engine.server.ContextReportingParsingErrorHandler$")
          .withRawRequestUriHeader(false)

      send("""CONNECT [::1]:80 HTTP/1.1
             |Host: [::1]:80
             |
             |""")

      requests.request(1)

      expectResponseWithWipedDate(
        """|HTTP/1.1 400 Bad Request
           |Server: pekko-http/test
           |Date: XXXX
           |Connection: close
           |Content-Type: text/plain; charset=UTF-8
           |Content-Length: 25
           |
           |CONNECT [::1]:80 HTTP/1.1""")

      netIn.sendComplete()
      netOut.expectComplete()
    })

    "close the connection when the user flow ends both sides, also when the client keeps its side open" in
    assertAllStagesStopped(new TestSetup {
      // the network side is cancelled after this time
      override def settings: ServerSettings = super.settings.mapTimeouts(_.withLingerTimeout(100.millis))

      send("""GET / HTTP/1.1
             |Host: example.com
             |
             |""")
      expectRequest()
      simpleResponse()

      responses.sendComplete()
      netOut.expectComplete()
      requests.cancel()
      netIn.expectCancellation()
    })

    "close the connection after all responses when the user flow ends while the first one is still being sent" in
    assertAllStagesStopped(new TestSetup {
      // the network side is cancelled after the linger timeout
      override def settings: ServerSettings =
        super.settings
          .withPipeliningLimit(2)
          .withStreamCancellationDelay(20.millis)
          .mapTimeouts(_.withLingerTimeout(100.millis))

      requests.request(2)
      send(List("/first", "/second").map(path => s"GET $path HTTP/1.1\nHost: example.com\n\n").mkString)
      requests.expectNextN(2)
      val entity = TestPublisher.probe[ByteString]()
      responses.sendNext(
        HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, 2, Source.fromPublisher(entity))))
      responses.sendNext(HttpResponse(StatusCodes.Accepted))
      responses.sendComplete()
      requests.expectComplete()

      netOut.expectUtf8EncodedString("HTTP/1.1 200 OK\r\n")
      // the cancellation of the request side reaches the controller later than the end of the response side
      netIn.expectNoMessage(300.millis)
      netOut.request(10)
      entity.sendNext(ByteString("ok"))
      entity.sendComplete()
      netIn.expectCancellation()
    })

    "pass the rejected request to the parsing error handler when the Host header does not match" in
    assertAllStagesStopped(new TestSetup {
      override def settings: ServerSettings =
        super.settings.withParsingErrorHandler(
          "org.apache.pekko.http.impl.engine.server.ContextReportingParsingErrorHandler$")

      send("""GET http://www.example.com/unparsable HTTP/1.1
             |Host: www.example.net
             |
             |""")

      requests.request(1)

      expectResponseWithWipedDate(
        """|HTTP/1.1 400 Bad Request
           |Server: pekko-http/test
           |Date: XXXX
           |Connection: close
           |Content-Type: text/plain; charset=UTF-8
           |Content-Length: 46
           |
           |GET http://www.example.com/unparsable HTTP/1.1""")

      netIn.sendComplete()
      netOut.expectComplete()
    })
  }

  private def switchingProtocolsResponse: HttpResponse =
    HttpResponse(
      StatusCodes.SwitchingProtocols,
      headers = List(
        Upgrade(List(UpgradeProtocol("test"))),
        Connection("upgrade"),
        UpgradeToOtherProtocolResponseHeader(Flow[ByteString])))

  private val optionsOffer: ByteString = optionsOfferFor("/capabilities")

  private def optionsOfferFor(target: String): ByteString =
    ByteString(
      s"""OPTIONS $target HTTP/1.1
        |Host: example.com
        |Connection: Upgrade
        |Upgrade: EXAMPLE-PROBE
        |
        |""".stripMarginWithNewline("\r\n"))

  private def sendOptionsOffer(setup: TestSetup): Unit = setup.send(optionsOffer)

  private class CustomUpgradeTestSetup extends TestSetup {
    override def modifyServer(server: ServerLayer): ServerLayer = {
      val registration = Http1Upgrade.Registration.from(Seq(Http1UpgradeProtocol("example-probe"))).get
      server.addAttributes(Attributes(registration))
    }

    def offerProtocol(): Unit = sendOptionsOffer(this)
  }

  class TestSetup(maxContentLength: Int = -1) extends HttpServerTestSetupBase {
    implicit def system: ActorSystem = spec.system
    implicit def materializer: Materializer = spec.materializer

    override def settings = {
      val s = super.settings
      if (maxContentLength < 0) s
      else s.withParserSettings(s.parserSettings.withMaxContentLength(maxContentLength))
    }
  }
}
