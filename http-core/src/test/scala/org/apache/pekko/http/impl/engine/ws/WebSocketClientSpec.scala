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

package org.apache.pekko.http.impl.engine.ws

import java.io.BufferedInputStream
import java.net.{ InetSocketAddress, ServerSocket }
import java.nio.charset.StandardCharsets.US_ASCII
import java.security.MessageDigest
import java.util.concurrent.TimeoutException
import java.util.zip.{ Deflater, Inflater }
import java.util.{ Base64, Optional, Random }

import scala.concurrent.duration._
import scala.concurrent.{ Future, Promise }
import scala.util.Using

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.ActorSystem
import pekko.http.impl.engine.rendering.{ HttpRequestRendererFactory, RequestRenderingContext }
import pekko.http.impl.settings.WebSocketCompressionSettingsImpl
import pekko.http.impl.util._
import pekko.http.javadsl.model.ws.{ Message => JavaMessage, WebSocketRequest => JavaWebSocketRequest }
import pekko.http.javadsl.{ Http => JavaHttp }
import pekko.http.scaladsl.ClientTransport
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.headers.{
  Connection,
  Host,
  HttpOrigin,
  Origin,
  ProductVersion,
  RawHeader,
  WebSocketExtension,
  `Sec-WebSocket-Extensions`,
  `Sec-WebSocket-Key`,
  `Sec-WebSocket-Protocol`,
  `Sec-WebSocket-Version`,
  `User-Agent`
}
import pekko.http.scaladsl.model.ws._
import pekko.http.scaladsl.model.ws.{ InvalidUpgradeResponse, WebSocketUpgradeResponse }
import pekko.http.scaladsl.model.{ HttpHeader, Uri }
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.TLSProtocol._
import pekko.stream.scaladsl._
import pekko.stream.testkit.{ TestPublisher, TestSubscriber, Utils }
import pekko.stream.{ ClosedShape, Materializer, SystemMaterializer }
import pekko.testkit._
import pekko.util.ByteString

import com.typesafe.config.ConfigFactory

class WebSocketClientSpec extends PekkoSpecWithMaterializer("pekko.http.client.websocket.log-frames = on") {
  "The client-side WebSocket implementation should" should {
    "reject a relative WebSocket dialing URI before materialization" in {
      val failure = intercept[IllegalArgumentException] {
        Http(system).webSocketClientFlow(WebSocketRequest(Uri("/chat")))
      }
      failure.getMessage should include("WebSocket request URI must be absolute")
    }

    "establish a websocket connection when the user requests it" in new EstablishedConnectionSetup with ClientEchoes

    val target = Uri("ws://example.org/ws")
    val callerKey = `Sec-WebSocket-Key`(new Array[Byte](16))
    val extraSingletons: Seq[(String, Seq[HttpHeader])] = Seq(
      "modeled Scala" -> Seq(callerKey, `Sec-WebSocket-Version`(Seq(13))),
      "mixed-case raw Java" ->
      pekko.http.javadsl.model.ws.WebSocketRequest.create(target.toString)
        .addHeader(
          pekko.http.javadsl.model.headers.RawHeader.create("sEc-WeBsOcKeT-kEy", callerKey.value))
        .addHeader(pekko.http.javadsl.model.headers.RawHeader.create("SeC-WeBsOcKeT-vErSiOn", "13"))
        .asScala.extraHeaders)
    extraSingletons.foreach { case (label, conflictingHeaders) =>
      s"build one generated handshake key and version with $label extra headers" in {
        val callerHeaders: Seq[HttpHeader] = Seq(
          Connection(List("x-metadata")),
          RawHeader("X-Metadata", "trace"),
          Origin(HttpOrigin("https://app.example.com")),
          `Sec-WebSocket-Extensions`(Seq(WebSocketExtension("x-custom"))),
          `Sec-WebSocket-Protocol`(Seq("additional")))
        val (request, key) =
          Handshake.Client.buildRequest(target, conflictingHeaders ++ callerHeaders, Seq("echo"), new Random(0))

        request.headers.filter(_.is("sec-websocket-key")) shouldEqual Seq(key)
        key.value should not be callerKey.value
        request.headers.filter(_.is("sec-websocket-version")) shouldEqual Seq(Handshake.SecWebSocketVersionHeader)
        request.headers.filter(_.is("sec-websocket-protocol")) shouldEqual Seq(
          `Sec-WebSocket-Protocol`(Seq("echo")), callerHeaders.last)
        request.headers.filter(_.is("connection")) shouldEqual Seq(
          Handshake.ConnectionUpgradeHeader, callerHeaders.head)
        request.headers.takeRight(callerHeaders.size) shouldEqual callerHeaders
      }
    }

    "read a fresh 16-byte nonce for each opening handshake request" in {
      val nonces = Vector(Array.fill[Byte](16)(1), Array.fill[Byte](16)(-1))
      val encoder = java.util.Base64.getEncoder
      var nonceReads = 0
      val random = new Random(0) {
        override def nextBytes(bytes: Array[Byte]): Unit = {
          bytes.length shouldBe 16
          val nonce = nonces(nonceReads)
          System.arraycopy(nonce, 0, bytes, 0, nonce.length)
          nonceReads += 1
        }
      }

      nonces.zipWithIndex.foreach { case (nonce, index) =>
        val (request, _) = Handshake.Client.buildRequest(target, Nil, Nil, random)
        nonceReads shouldBe (index + 1)
        request.header[`Sec-WebSocket-Key`].map(_.value) shouldBe Some(encoder.encodeToString(nonce))
      }
    }

    "send the caller's Origin header when establishing a WebSocket connection" in new TestSetup with ClientEchoes {
      override def clientLayer: Http.WebSocketClientLayer =
        Http(system).webSocketClientLayer(
          WebSocketRequest(targetUri, extraHeaders = List(Origin(HttpOrigin("https://app.example.com")))),
          settings = settings)

      val endOfHeaders = "\r\n\r\n"
      val request = new StringBuilder
      while (request.length < 4096 && !request.endsWith(endOfHeaders))
        request.append(netOut.expectByte().toChar)
      request.result() should endWith(endOfHeaders)
      request.result().split("\r\n").toList
        .filter(_.regionMatches(true, 0, "Origin:", 0, "Origin:".length))
        .map(_.drop("Origin:".length).trim) shouldEqual List("https://app.example.com")
      sendWireData(UpgradeResponseBytes)

      sendWSFrame(Protocol.Opcode.Text, ByteString("echo"), fin = true)
      expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("echo"), fin = true)

      sendWSCloseFrame(Protocol.CloseCodes.Regular)
      expectMaskedCloseFrame(Protocol.CloseCodes.Regular)
      closeNetworkInput()
      expectNetworkClose()
    }

    Seq(
      ("ws", 80, "example.org"),
      ("ws", 443, "example.org:443"),
      ("wss", 443, "example.org"),
      ("wss", 80, "example.org:80")).foreach { case (scheme, port, host) =>
      s"render the generated Host for $scheme://example.org:$port/ws" in {
        // Parsing a URI string would remove the default port before the client sees it.
        val target = Uri(
          scheme = scheme,
          authority = Uri.Authority(Uri.Host("example.org"), port),
          path = Uri.Path("/ws"))
        target.authority.port shouldBe port

        Utils.assertAllStagesStopped {
          new TestSetup with ClientProbes {
            override def targetUri: Uri = target
            try {
              val expected = UpgradeRequestBytes.utf8String.replace("Host: example.org", s"Host: $host")
              expectWireData(ByteString(expected))
              sendWireData(UpgradeResponseBytes)
              response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]
            } finally {
              messagesOut.sendComplete()
              messagesIn.cancel()
              netOut.cancel()
              netIn.sendComplete()
            }
          }
        }
      }
    }

    "send the caller's Connection option when establishing a WebSocket connection" in {
      Utils.assertAllStagesStopped {
        val callerOption = "example-local-option"
        new TestSetup with ClientProbes {
          override def clientLayer: Http.WebSocketClientLayer =
            Http(testSystem).webSocketClientLayer(
              WebSocketRequest(targetUri, extraHeaders = List(Connection(callerOption))),
              settings = settings)

          try {
            val endOfHeaders = "\r\n\r\n"
            val request = new StringBuilder
            while (request.length < 4096 && !request.endsWith(endOfHeaders))
              request.append(netOut.expectByte().toChar)
            request.result() should endWith(endOfHeaders)

            val field = "Connection:"
            val options = request.result().split("\r\n").toList
              .filter(_.regionMatches(true, 0, field, 0, field.length))
              .flatMap(_.drop(field.length).split(','))
              .map(_.trim.toRootLowerCase)
            (options should contain).allOf("upgrade", callerOption)

            messagesIn.request(1)
            sendWireData(UpgradeResponseBytes)
            response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]
          } finally {
            messagesOut.sendComplete()
            messagesIn.cancel()
            netOut.cancel()
            netIn.sendComplete()
          }
        }
      }
    }

    Seq(
      "ws://example.org/path%20with%20spaces?q=two%20words" -> "/path%20with%20spaces?q=two%20words",
      "ws://example.org/.well-known/example" -> "/.well-known/example",
      "ws://example.org" -> "/",
      "ws://example.org?q=two%20words" -> "/?q=two%20words").foreach { case (uri, target) =>
      s"render the handshake resource name for $uri" in {
        Utils.assertAllStagesStopped {
          new TestSetup with ClientProbes {
            override def targetUri: Uri = Uri(uri)
            try {
              val expected = UpgradeRequestBytes.utf8String.replace("GET /ws HTTP/1.1", s"GET $target HTTP/1.1")
              expectWireData(ByteString(expected))
              sendWireData(UpgradeResponseBytes)
              response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]
            } finally {
              messagesOut.sendComplete()
              messagesIn.cancel()
              netOut.cancel()
              netIn.sendComplete()
            }
          }
        }
      }
    }

    Seq(
      "ws://example.org/ws?" -> "/ws",
      "ws://example.org?" -> "/",
      "ws://example.org/ws?q=" -> "/ws?q=",
      "ws://example.org?q=two%20words" -> "/?q=two%20words").foreach { case (uriString, expectedTarget) =>
      s"render the generated WebSocket request target for $uriString" in {
        val uri = Uri(uriString)
        val (request, _) = Handshake.Client.buildRequest(uri, Nil, Nil, new Random(0))
        val context = RequestRenderingContext(request, Host(uri.authority.normalizedFor(uri.scheme)))
        val rendered = HttpRequestRendererFactory.renderStrict(context, ClientConnectionSettings(system), system.log)
        rendered.utf8String.linesIterator.next() shouldBe s"GET $expectedTarget HTTP/1.1"
      }
    }

    "complete the upgrade result when the peer closes before responding" in {
      Utils.assertAllStagesStopped {
        new TestSetup with ClientProbes {
          try {
            expectWireData(UpgradeRequestBytes)
            messagesIn.request(1)
            closeNetworkInput()
            // The independent application sink proves that clean network EOF has propagated.
            // Keep the application publisher open until after observing the upgrade result.
            messagesIn.expectComplete()
            val failure = response.failed.awaitResult(1.second.dilated)
            failure shouldBe a[WebSocketUpgradeConnectionException]
            failure.getMessage shouldBe "Connection closed before WebSocket upgrade completed."
            failure.getCause shouldBe null
          } finally {
            messagesOut.sendComplete()
            messagesIn.cancel()
            netOut.cancel()
          }
        }
      }
    }

    "retain the transport failure as the cause when the connection fails before the upgrade" in {
      Utils.assertAllStagesStopped {
        new TestSetup with ClientProbes {
          try {
            expectWireData(UpgradeRequestBytes)
            messagesIn.request(1)
            val cause = new RuntimeException("transport failure")
            netIn.sendError(cause)
            val failure = response.failed.awaitResult(1.second.dilated)
            failure shouldBe a[WebSocketUpgradeConnectionException]
            failure.getMessage shouldBe "Connection failed."
            (failure.getCause should be).theSameInstanceAs(cause)
          } finally {
            messagesOut.sendComplete()
            messagesIn.cancel()
            netOut.cancel()
          }
        }
      }
    }

    "retain a successful upgrade result after the peer closes" in {
      Utils.assertAllStagesStopped {
        new TestSetup with ClientProbes {
          try {
            expectWireData(UpgradeRequestBytes)
            messagesIn.request(1)
            sendWireData(UpgradeResponseBytes)
            val upgrade = response.awaitResult(1.second.dilated)
            upgrade shouldBe a[ValidUpgrade]
            closeNetworkInput()
            messagesIn.expectComplete()
            response.awaitResult(1.second.dilated) shouldEqual upgrade
          } finally {
            messagesOut.sendComplete()
            messagesIn.cancel()
            netOut.cancel()
          }
        }
      }
    }

    "expose separate Set-Cookie fields after a successful upgrade" in {
      import pekko.http.scaladsl.model.headers.{ `Set-Cookie`, HttpCookie }

      Utils.assertAllStagesStopped {
        new TestSetup with ClientProbes {
          try {
            expectWireData(UpgradeRequestBytes)
            messagesIn.request(1)
            val fields = ByteString("Set-Cookie: theme=dark; Path=/\r\nSet-Cookie: layout=wide; Path=/\r\n\r\n")
            // Add the two field lines before the successful response fixture's terminating blank line.
            sendWireData(UpgradeResponseBytes.dropRight("\r\n".length) ++ fields)

            val upgrade = response.awaitResult(1.second.dilated)
            upgrade shouldBe a[ValidUpgrade]
            upgrade.response.headers.filter(_.is("set-cookie")) should contain theSameElementsAs List(
              `Set-Cookie`(HttpCookie("theme", "dark", path = Some("/"))),
              `Set-Cookie`(HttpCookie("layout", "wide", path = Some("/"))))
          } finally {
            messagesOut.sendComplete()
            messagesIn.cancel()
            netOut.cancel()
            closeNetworkInput()
          }
        }
      }
    }

    "time out the opening handshake only after dispatching its request" in {
      Utils.assertAllStagesStopped {
        new TestSetup with ClientProbes {
          def openingTimeout = 500.millis.dilated
          override def settings = {
            val defaults = super.settings
            defaults.withWebsocketSettings(defaults.websocketSettings.withOpeningTimeout(openingTimeout))
          }
          try {
            messagesIn.request(1)
            netOut.ensureSubscription()
            // Without network demand no request has been dispatched, so the timer is not running yet.
            intercept[TimeoutException](response.awaitResult(openingTimeout * 2))
            response.isCompleted shouldBe false

            expectWireData(UpgradeRequestBytes)
            val failure = response.failed.awaitResult(3.seconds.dilated)
            failure shouldBe a[TimeoutException]
            failure.getMessage should include("opening handshake")
            messagesIn.expectError() shouldBe failure
            netOut.expectError() shouldBe failure
            netIn.expectCancellation()
          } finally {
            messagesOut.sendComplete()
            messagesIn.cancel()
            netOut.cancel()
          }
        }
      }
    }

    Seq(
      "complete the opening handshake result when cancelled before dispatch" -> false,
      "complete the opening handshake result when cancelled after dispatch without an opening timeout" -> true)
      .foreach { case (description, afterDispatch) =>
        description in {
          Utils.assertAllStagesStopped {
            val defaults = ClientConnectionSettings(system)
            val settings =
              if (afterDispatch) defaults
              else defaults.withWebsocketSettings(defaults.websocketSettings.withOpeningTimeout(1.minute))
            val handshake =
              WebSocketClientBlueprint.handshake(WebSocketRequest("ws://example.org/ws"), settings, system.log)
            val incoming = TestPublisher.probe[ByteString]()
            val application = TestSubscriber.probe[ByteString]()
            val network = TestSubscriber.probe[ByteString]()
            val result = RunnableGraph.fromGraph(GraphDSL.createGraph(handshake) { implicit b => stage =>
              import GraphDSL.Implicits._
              Source.fromPublisher(incoming) ~> stage.in1
              stage.out1                     ~> Sink.fromSubscriber(application)
              Source.maybe[ByteString]       ~> stage.in2
              stage.out2                     ~> Sink.fromSubscriber(network)
              ClosedShape
            }).run()

            network.ensureSubscription()
            try {
              if (afterDispatch) {
                settings.websocketSettings.openingTimeout shouldBe Duration.Inf
                network.requestNext().utf8String should startWith("GET /ws HTTP/1.1\r\n")
              }
              // Do not respond or close the input: the handshake is ended by downstream cancellation alone.
              result.isCompleted shouldBe false
              application.cancel()
              incoming.expectCancellation()
              result.failed.awaitResult(3.seconds.dilated).getMessage should include("cancelled before completion")
            } finally network.cancel()
          }
        }
      }

    "complete the opening handshake result when its materializer shuts down without an opening timeout" in {
      val settings = ClientConnectionSettings(system)
      settings.websocketSettings.openingTimeout shouldBe Duration.Inf
      val materializer = Materializer(system)
      try {
        val handshake =
          WebSocketClientBlueprint.handshake(WebSocketRequest("ws://example.org/ws"), settings, system.log)
        val requestDispatched = Promise[ByteString]()
        val networkOut = Sink.foreach[ByteString](bytes => requestDispatched.success(bytes))

        // Keep the graph fused so shutdown stops the stage directly, without a peer signal.
        val result = RunnableGraph.fromGraph(GraphDSL.createGraph(handshake) { implicit b => stage =>
          import GraphDSL.Implicits._
          Source.maybe[ByteString] ~> stage.in1
          stage.out1               ~> Sink.ignore
          Source.maybe[ByteString] ~> stage.in2
          stage.out2               ~> networkOut
          ClosedShape
        }).run()(materializer)

        requestDispatched.future.awaitResult(3.seconds.dilated).utf8String should startWith("GET /ws HTTP/1.1\r\n")
        result.isCompleted shouldBe false
        materializer.shutdown()
        val failure = result.failed.awaitResult(3.seconds.dilated)
        failure.getMessage shouldBe "WebSocket opening handshake stopped before completion."
      } finally materializer.shutdown()
    }

    "retain the HTTP rejection with a configured opening handshake timeout" in {
      Utils.assertAllStagesStopped {
        new TestSetup with ClientProbes {
          override def settings = {
            val defaults = super.settings
            defaults.withWebsocketSettings(defaults.websocketSettings.withOpeningTimeout(2.seconds.dilated))
          }
          try {
            expectWireData(UpgradeRequestBytes)
            messagesIn.request(1)
            sendWireData(ByteString("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n"))
            val rejection = response.awaitResult(1.second.dilated).asInstanceOf[InvalidUpgradeResponse]
            rejection.response.status shouldBe pekko.http.scaladsl.model.StatusCodes.Forbidden
            expectNetworkAbort()
          } finally {
            messagesOut.sendComplete()
            messagesIn.cancel()
            netOut.cancel()
            netIn.sendComplete()
          }
        }
      }
    }

    "stop the opening handshake timeout once a successful response arrives" in {
      Utils.assertAllStagesStopped {
        new TestSetup with ClientProbes {
          def openingTimeout = 1.second.dilated
          override def settings = {
            val defaults = super.settings
            defaults.withWebsocketSettings(defaults.websocketSettings.withOpeningTimeout(openingTimeout))
          }
          try {
            expectWireData(UpgradeRequestBytes)
            messagesIn.request(1)
            sendWireData(UpgradeResponseBytes)
            response.awaitResult(3.seconds.dilated) shouldBe a[ValidUpgrade]
            netOut.expectNoBytes(openingTimeout + 250.millis.dilated)
            sendWSFrame(Protocol.Opcode.Text, ByteString("still connected"), fin = true)
            messagesIn.expectNext(TextMessage("still connected"))
          } finally {
            messagesOut.sendComplete()
            messagesIn.cancel()
            netOut.cancel()
            netIn.sendComplete()
          }
        }
      }
    }

    Seq[(String, CompletionCloseConnection => (() => Boolean))](
      "a composed Scala client flow" -> (_.startScalaFlow()),
      "a Scala single request" -> (_.startScalaRequest(optIn = true)),
      "the low-level Scala client layer" -> (_.startScalaLayer()),
      "a Java client flow" -> (_.startJavaFlow()),
      "a Java single request" -> (_.startJavaRequest())).foreach { case (api, startClient) =>
      s"send the configured client completion Close after the last message using $api" in {
        withCompletionCloseConnection { client =>
          client.open(startClient(client))
          client.messagesOut.sendNext(TextMessage("last"))
          client.completeMessagesOut()
          client.expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("last"), fin = true)
          // The separate seeded masking RNG uses its second key after sending the text frame.
          client.expectBytes(ByteString(0x88, 0x89, 0xD4, 0xD9, 0x51, 0x38))
          // Masked payload for status 1001 followed by the UTF-8 close reason.
          client.expectBytes(ByteString(0xD7, 0x30, 0x35, 0xFB, 0x7D, 0xA9, 0x30, 0x4A, 0xA0))
          client.sendWSCloseFrame(Protocol.CloseCodes.Regular)
          client.messagesIn.expectComplete()
          client.finishTransport()
        }
      }
    }

    "send a masked client completion Close with a 123-byte UTF-8 reason" in {
      withCompletionCloseReason("\u00e9" * 61 + "x") { client =>
        client.open(client.startScalaFlow())
        client.completeMessagesOut()

        // FIN and Close, a masked 125-byte payload, and the fixture's first mask key.
        client.expectBytes(ByteString(0x88, 0xFD, 0xBB, 0x20, 0xB4, 0x60))
        // Literal wire oracle: status 1001, 61 two-byte characters, and one ASCII byte.
        val maskedTwoAccents = ByteString(0x77, 0xC9, 0x78, 0x89)
        val payload = List.fill(30)(maskedTwoAccents).foldLeft(ByteString(0xB8, 0xC9))(_ ++ _) ++
          ByteString(0x77, 0xC9, 0xC3)
        client.expectBytes(payload)

        client.sendWSCloseFrame(Protocol.CloseCodes.Regular)
        client.messagesIn.expectComplete()
        client.finishTransport()
      }
    }

    "send an ordered session Close after the last streamed message and observe the peer Close" in {
      withCompletionCloseConnection { client =>
        val session = client.startSessionFlow()
        client.open(() => session.upgradeResponse.awaitResult(remainingOrDefault).isInstanceOf[ValidUpgrade])
        client.commandsOut.sendNext(WebSocketCommand.message(TextMessage(Source.single("last"))))
        client.commandsOut.sendNext(WebSocketCommand.close(1001, "bye"))

        // The streamed text finishes before the independently specified, masked Close.
        client.expectBytes(ByteString(0x01, 0x84, 0xBB, 0x20, 0xB4, 0x60, 0xD7, 0x41, 0xC7, 0x14))
        client.expectBytes(ByteString(0x80, 0x80, 0xD4, 0xD9, 0x51, 0x38))
        client.expectBytes(ByteString(0x88, 0x85, 0x3D, 0x93, 0xCB, 0x7A, 0x3E, 0x7A, 0xA9, 0x03, 0x58))
        client.commandsOut.expectCancellation()

        // The peer's Ping arrives after the local Close, but before its own Close.
        client.send(ByteString(0x89, 0x02, 0x68, 0x69)) // Ping with "hi".
        client.expectBytes(ByteString(0x8A, 0x82, 0x9B, 0x39, 0x70, 0xBE, 0xF3, 0x50)) // Masked Pong with "hi".
        session.peerClose.isCompleted shouldBe false

        // The peer's 1000 and reason are different from the local 1001 and reason.
        client.send(ByteString(0x88, 0x05, 0x03, 0xE8, 0x64, 0xC3, 0xA9))
        session.peerClose.awaitResult(remainingOrDefault).map(c => (c.code, c.reason)) shouldBe
        Some((Some(1000), "d\u00e9"))
        client.messagesIn.expectComplete()
        client.finishTransport()
      }
    }

    "acknowledge a peer-first session Close without waiting for the application output" in {
      withCompletionCloseConnection { client =>
        val session = client.startSessionFlow()
        client.open(() => session.upgradeResponse.awaitResult(remainingOrDefault).isInstanceOf[ValidUpgrade])

        // Application output stays open. Its configured completion code/reason must not override the reply.
        client.send(ByteString(0x88, 0x05, 0x03, 0xE8, 0x64, 0xC3, 0xA9))
        session.peerClose.awaitResult(remainingOrDefault).map(c => (c.code, c.reason)) shouldBe
        Some((Some(1000), "d\u00e9"))
        client.expectBytes(ByteString(0x88, 0x85, 0xBB, 0x20, 0xB4, 0x60, 0xB8, 0xC8, 0xD0, 0xA3, 0x12))
        client.messagesIn.expectComplete()
        client.commandsOut.expectCancellation()
        client.finishTransport()
      }
    }

    "distinguish an empty peer Close from transport completion without a Close" in {
      withCompletionCloseConnection { client =>
        val session = client.startSessionFlow()
        client.open(() => session.upgradeResponse.awaitResult(remainingOrDefault).isInstanceOf[ValidUpgrade])
        client.send(ByteString(0x88, 0x00))
        session.peerClose.awaitResult(remainingOrDefault).map(c => (c.code, c.reason)) shouldBe
        Some((None, ""))
        client.expectBytes(ByteString(0x88, 0x80, 0xBB, 0x20, 0xB4, 0x60))
        client.messagesIn.expectComplete()
        client.commandsOut.expectCancellation()
        client.finishTransport()
      }

      withCompletionCloseConnection { client =>
        val session = client.startSessionFlow()
        client.open(() => session.upgradeResponse.awaitResult(remainingOrDefault).isInstanceOf[ValidUpgrade])
        client.completeNetworkIn()
        session.peerClose.awaitResult(remainingOrDefault) shouldBe None
      }
    }

    "settle peerClose to None on a malformed peer Close frame" in {
      for (malformed <- Seq(ByteString(0x88, 0x01, 0x03), ByteString(0x88, 0x02, 0x03, 0xED))) {
        withCompletionCloseConnection { client =>
          val session = client.startSessionFlow()
          client.open(() => session.upgradeResponse.awaitResult(remainingOrDefault).isInstanceOf[ValidUpgrade])
          client.send(malformed)
          val (opcode, length, fin, mask) = client.expectFrameHeaderOnNetwork()
          opcode shouldBe Protocol.Opcode.Close
          fin shouldBe true
          val data = FrameEventParser.mask(client.expectNetworkData(length.toInt), mask)
          FrameEventParser.parseCloseCode(data).map(_._1) shouldBe Some(Protocol.CloseCodes.ProtocolError)
          val err = client.messagesIn.expectError()
          err shouldBe a[PeerClosedConnectionException]
          err.asInstanceOf[PeerClosedConnectionException].closeCode shouldBe Protocol.CloseCodes.ProtocolError
          client.commandsOut.expectCancellation()
          client.finishTransport()
          session.peerClose.awaitResult(remainingOrDefault) shouldBe None
        }
      }
    }

    "send a session Close without a status code when explicitly requested" in {
      withCompletionCloseConnection { client =>
        val session = client.startSessionFlow()
        client.open(() => session.upgradeResponse.awaitResult(remainingOrDefault).isInstanceOf[ValidUpgrade])
        client.commandsOut.sendNext(WebSocketCommand.close())
        client.expectBytes(ByteString(0x88, 0x80, 0xBB, 0x20, 0xB4, 0x60))
        client.send(ByteString(0x88, 0x00))
        session.peerClose.awaitResult(remainingOrDefault).map(c => (c.code, c.reason)) shouldBe
        Some((None, ""))
        client.messagesIn.expectComplete()
        client.finishTransport()
      }
    }

    "send and observe an explicit Close through the Java session flow" in {
      withCompletionCloseConnection { client =>
        val session = client.startJavaSessionFlow()
        client.open(() =>
          scala.jdk.javaapi.FutureConverters.asScala(session.getUpgradeResponse())
            .awaitResult(remainingOrDefault).isValid)
        client.commandsOut.sendNext(WebSocketCommand.close(1001, "bye"))
        client.expectBytes(ByteString(0x88, 0x85, 0xBB, 0x20, 0xB4, 0x60, 0xB8, 0xC9, 0xD6, 0x19, 0xDE))
        client.send(ByteString(0x88, 0x05, 0x03, 0xE8, 0x64, 0xC3, 0xA9))
        val peer = scala.jdk.javaapi.FutureConverters.asScala(session.getPeerClose())
          .awaitResult(remainingOrDefault).get()
        peer.getCode.getAsInt shouldBe 1000
        peer.getReason shouldBe "d\u00e9"
        client.messagesIn.expectComplete()
        client.finishTransport()
      }
    }

    "observe the peer Close after a coupled command handler cancels its message input" in {
      withCompletionCloseConnection { client =>
        val session = client.startCoupledSessionFlow()
        client.expectBytes(UpgradeRequestBytes)
        client.send(UpgradeResponseBytes)
        session.upgradeResponse.awaitResult(remainingOrDefault) shouldBe a[ValidUpgrade]

        // The WebSocket application emits its explicit Close in response to a normal Text message.
        client.send(ByteString(0x81, 0x01, 0x78))
        client.expectBytes(ByteString(0x88, 0x85, 0xBB, 0x20, 0xB4, 0x60, 0xB8, 0xC9, 0xD6, 0x19, 0xDE))

        // The peer's data and acknowledgement can already share a transport read when the app flow stops.
        client.send(ByteString(0x81, 0x04, 0x6C, 0x61, 0x73, 0x74, 0x88, 0x05, 0x03, 0xE8, 0x64, 0xC3, 0xA9))
        session.peerClose.awaitResult(remainingOrDefault).map(c => (c.code, c.reason)) shouldBe
        Some((Some(1000), "d\u00e9"))
        client.finishTransport()
      }
    }

    "keep negotiated compression with the client session command flow" in {
      withCompletionCloseConnection { client =>
        val session = client.startSessionFlow(managedCompression = true)
        client.openWithManagedCompression(() =>
          session.upgradeResponse.awaitResult(remainingOrDefault).isInstanceOf[ValidUpgrade])

        // A complete, normally compressed "abcd" text message after the negotiated upgrade.
        client.send(ByteString(0xC1, 0x06, 0x4A, 0x4C, 0x4A, 0x4E, 0x01, 0x00))
        client.messagesIn.expectNext(TextMessage("abcd"))

        client.commandsOut.sendNext(WebSocketCommand.close(1001, "bye"))
        client.expectMaskedFrameOnNetwork(Protocol.Opcode.Close, ByteString(0x03, 0xE9, 0x62, 0x79, 0x65), fin = true)
        client.sendWSCloseFrame(Protocol.CloseCodes.Regular)
        session.peerClose.awaitResult(remainingOrDefault) shouldBe Some(new WebSocketPeerClose(Some(1000), ""))
        client.messagesIn.expectComplete()
        client.finishTransport()
      }
    }

    "retain the default client completion Close without opting in" in {
      withCompletionCloseConnection { client =>
        client.open(client.startScalaRequest(optIn = false))
        client.completeMessagesOut()
        client.expectMaskedCloseFrame(Protocol.CloseCodes.Regular)
        client.sendWSCloseFrame(Protocol.CloseCodes.Regular)
        client.messagesIn.expectComplete()
        client.finishTransport()
      }
    }

    for (useJava <- List(false, true)) {
      val api = if (useJava) "Java" else "Scala"
      s"deliver the final message before an empty peer Close over TCP through the $api client" in
      Utils.assertAllStagesStopped {
        val timeout = 3.seconds.dilated
        val host = "127.0.0.1"
        Using.resource(new ServerSocket) { listener =>
          listener.bind(new InetSocketAddress(host, 0))
          listener.setSoTimeout(timeout.toMillis.toInt)
          val target = s"ws://$host:${listener.getLocalPort}/ws"
          val incoming = TestSubscriber.probe[Message]()
          val finish = Promise[Option[Message]]()
          val sink = Sink.fromSubscriber(incoming)
          val source = Source.future(finish.future).mapConcat(_.toList)
          val isValidUpgrade =
            if (useJava) {
              val handler =
                Flow.fromSinkAndSource(sink.contramap[JavaMessage](_.asScala), source.map[JavaMessage](m => m))
              val upgrade = JavaHttp.get(system).webSocketClientFlow(JavaWebSocketRequest.create(target))
                .asScala.joinMat(handler)(Keep.left).run()
              () => scala.jdk.javaapi.FutureConverters.asScala(upgrade).awaitResult(timeout).isValid
            } else {
              val (upgrade, _) = Http(system).singleWebSocketRequest(
                WebSocketRequest(target), Flow.fromSinkAndSource(sink, source))
              () => upgrade.awaitResult(timeout).isInstanceOf[ValidUpgrade]
            }

          try Using.resource(listener.accept()) { peer =>
              peer.setSoTimeout(timeout.toMillis.toInt)
              val input = new BufferedInputStream(peer.getInputStream)
              val output = peer.getOutputStream
              output.write(tcpUpgradeResponse(input).toArray)
              isValidUpgrade() shouldBe true

              // RFC 6455 §5.5.1: an unmasked Text("x") followed by a Close with no status; TCP may split the bytes.
              output.write(ByteString(0x81, 0x01, 0x78, 0x88, 0x00).toArray)
              val text = incoming.requestNext().asTextMessage.asScala.toStrict(timeout).awaitResult(timeout)
              text.text shouldBe "x"
              incoming.request(1).expectComplete()
              finish.success(None)

              val header = input.readNBytes(2)
              header.length shouldBe 2
              (header(0) & 0xFF) shouldBe 0x88
              (header(1) & 0x80) shouldBe 0x80
              val length = header(1) & 0x7F
              length should be <= 125
              val mask = input.readNBytes(4)
              mask.length shouldBe 4
              val payload = input.readNBytes(length)
              payload.length shouldBe length
              // RFC 6455 §7.4.1: the local no-status value (1005) is never transmitted.
              if (length != 0) {
                length should be >= 2
                val status = (((payload(0) ^ mask(0)) & 0xFF) << 8) | ((payload(1) ^ mask(1)) & 0xFF)
                status shouldBe 1000
              }

              // Keep the socket open until after application completion and the client's masked Close.
              peer.shutdownOutput()
              input.read() shouldBe -1
            }
          finally {
            val _ = finish.trySuccess(None)
          }
        }
      }
    }

    "retain the peer's Close reply when the client has opted into a custom completion Close" in {
      withCompletionCloseConnection { client =>
        client.open(client.startScalaRequest(optIn = true))
        val peerPayload = WSTestUtils.closeFrameData(Protocol.CloseCodes.Regular, ByteString("peer finished"))
        client.sendWSFrame(Protocol.Opcode.Close, peerPayload, fin = true)
        client.messagesIn.expectComplete()
        client.completeMessagesOut()
        client.expectMaskedFrameOnNetwork(Protocol.Opcode.Close, peerPayload, fin = true)
        client.finishTransport()
      }
    }

    Seq(1005, 1006, 1015).foreach { code =>
      s"reject reserved client status $code in completion Close settings" in {
        intercept[IllegalArgumentException] {
          ClientConnectionSettings(system).websocketSettings.withClientCompletionClose(code, "")
        }
      }
    }

    "reject a reason longer than 123 UTF-8 bytes in client completion Close settings" in {
      // Each accented character is two bytes in UTF-8; 62 characters take 124 bytes.
      val reason = "\u00e9" * 62
      intercept[IllegalArgumentException] {
        ClientConnectionSettings(system).websocketSettings.withClientCompletionClose(1000, reason)
      }
    }

    "accept client status 1010 in completion Close settings" in {
      val configured = ClientConnectionSettings(system).websocketSettings
        .withClientCompletionClose(Protocol.CloseCodes.ClientRejectsExtension, "required extension not negotiated")
      configured.clientCompletionCloseCode shouldBe Some(Protocol.CloseCodes.ClientRejectsExtension)
    }

    "expose and clear the configured client completion Close on WebSocket settings" in {
      val defaults = ClientConnectionSettings(system).websocketSettings
      defaults.clientCompletionCloseCode shouldBe None
      defaults.clientCompletionCloseReason shouldBe None

      val configured = defaults.withClientCompletionClose(1001, "")
        .withClientCompressionEnabled(true)
      configured.clientCompletionCloseCode shouldBe Some(1001)
      configured.clientCompletionCloseReason shouldBe Some("")
      configured.clientCompressionEnabled shouldBe true
      configured.withoutClientCompletionClose().clientCompletionCloseCode shouldBe None
      configured.withoutClientCompletionClose().clientCompletionCloseReason shouldBe None

      val javaSettings: pekko.http.javadsl.settings.WebSocketSettings = defaults
      val javaConfigured = javaSettings.withClientCompletionClose(1001, "leaving")
      javaConfigured.getClientCompletionCloseCode.getAsInt shouldBe 1001
      javaConfigured.getClientCompletionCloseReason.get shouldBe "leaving"
      javaConfigured.withoutClientCompletionClose().getClientCompletionCloseCode.isPresent shouldBe false
      javaConfigured.withoutClientCompletionClose().getClientCompletionCloseReason.isPresent shouldBe false
    }

    "use the configured close wait when the peer delays its close response" in {
      val closeWaitConfig = ConfigFactory.parseString(s"""
        pekko.scheduler.implementation = "${classOf[ExplicitlyTriggeredScheduler].getName}"
        pekko.stream.materializer.dispatcher = "${CallingThreadDispatcher.Id}"
        """).withFallback(system.settings.config)
      val closeWaitSystem = ActorSystem("websocket-client-close-wait", closeWaitConfig)
      val scheduler = closeWaitSystem.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler]
      try {
        Utils.assertAllStagesStopped {
          val closeTimeout = 100.millis
          new TestSetup with ClientProbes {
            override protected def testSystem: ActorSystem = closeWaitSystem

            override def settings = {
              val defaults = super.settings
              defaults.withWebsocketSettings(defaults.websocketSettings.withCloseTimeout(closeTimeout))
            }
            try {
              expectWireData(UpgradeRequestBytes)
              messagesIn.request(1)
              sendWireData(UpgradeResponseBytes)
              response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]

              // An idle healthy connection must not start its close wait at materialization.
              scheduler.timePasses(closeTimeout)
              netOut.expectNoBytes(Duration.Zero)

              messagesOut.sendComplete()
              // The outgoing Close is emitted after the timeout is registered.
              expectMaskedCloseFrame(Protocol.CloseCodes.Regular)

              // The calling-thread dispatcher delivers this timer effect to the probe
              // before timePasses returns. In a control run, shortening the configured
              // close wait by 1 ms made the zero-duration check below observe completion.
              scheduler.timePasses(closeTimeout - 1.millis)
              netOut.expectNoBytes(Duration.Zero)

              scheduler.timePasses(1.millis)
              expectNetworkClose()
            } finally {
              messagesOut.sendComplete()
              messagesIn.cancel()
              netIn.sendComplete()
              netOut.cancel()
            }
          }
        }(SystemMaterializer(closeWaitSystem).materializer)
      } finally TestKit.shutdownActorSystem(closeWaitSystem, verifySystemShutdown = true)
    }

    "share the close wait between the peer close frame and transport closure" in {
      Utils.assertAllStagesStopped {
        new TestSetup with ClientProbes {
          override def settings = {
            val defaults = super.settings
            defaults.withWebsocketSettings(defaults.websocketSettings.withCloseTimeout(4.seconds.dilated))
          }
          try {
            expectWireData(UpgradeRequestBytes)
            messagesIn.request(1)
            sendWireData(UpgradeResponseBytes)
            response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]
            messagesOut.sendComplete()
            expectMaskedFrameOnNetwork(Protocol.Opcode.Close, ByteString(3, 232), fin = true)

            // Spend half the budget waiting for the server's normal close reply.
            netOut.expectNoBytes(2.seconds.dilated)
            sendWSCloseFrame(Protocol.CloseCodes.Regular)
            netOut.within(3.seconds) {
              messagesIn.expectComplete()
              // Keep network input open: the close reply must neither close the transport immediately
              // nor restart a full four-second wait. Allow a second of scheduling margin either way.
              netOut.expectNoBytes(200.millis.dilated)
              expectNetworkClose()
            }
            netIn.expectCancellation()
          } finally {
            messagesOut.sendComplete()
            messagesIn.cancel()
            netIn.sendComplete()
            netOut.cancel()
          }
        }
      }
    }

    "acknowledge a normal server close with its UTF-8 reason" in {
      Utils.assertAllStagesStopped {
        new TestSetup with ClientProbes {
          override def settings = {
            val defaults = super.settings
            // The test should finish from the server's transport closure, not the fallback deadline.
            defaults.withWebsocketSettings(defaults.websocketSettings.withCloseTimeout(1.hour))
          }

          try {
            expectWireData(UpgradeRequestBytes)
            messagesIn.request(1)
            sendWireData(UpgradeResponseBytes)
            response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]

            val code = Protocol.CloseCodes.Regular
            val reason = "Ferm\u00e9"
            sendWireData(WSTestUtils.closeFrame(code, mask = false, msg = reason))
            messagesIn.expectComplete()
            messagesOut.sendComplete()

            // RFC 6455 requires a Close reply; preserving the reason is existing Pekko HTTP behavior.
            val reply = WSTestUtils.closeFrameData(code, ByteString(reason, "UTF-8"))
            expectMaskedFrameOnNetwork(Protocol.Opcode.Close, reply, fin = true)
            expectNoWireData()

            closeNetworkInput()
            expectNetworkClose()
          } finally {
            messagesOut.sendComplete()
            messagesIn.cancel()
            netIn.sendComplete()
            netOut.cancel()
          }
        }
      }
    }

    "exchange text with a configured graceful-close wait" in new EstablishedConnectionSetup with ClientEchoes {
      override def settings: ClientConnectionSettings = {
        val defaults = super.settings
        defaults.withWebsocketSettings(defaults.websocketSettings.withCloseTimeout(750.millis))
      }
      sendWSFrame(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
      expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
    }

    "establish connection with case insensitive header values" in new TestSetup with ClientEchoes {
      expectWireData(UpgradeRequestBytes)
      sendWireData("""HTTP/1.1 101 Switching Protocols
                     |Upgrade: wEbSOckET
                     |Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
                     |Server: pekko-http/test
                     |Sec-WebSocket-Version: 13
                     |Connection: upgrade
                     |
                     |""")

      sendWSFrame(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
      expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
    }

    "establish connection with mixed-case response field names" in {
      Utils.assertAllStagesStopped {
        new TestSetup with ClientProbes {
          try {
            expectWireData(UpgradeRequestBytes)
            sendWireData("""HTTP/1.1 101 Switching Protocols
                           |uPgRaDe: websocket
                           |sEc-WeBsOcKeT-aCcEpT: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
                           |Server: pekko-http/test
                           |Sec-WebSocket-Version: 13
                           |cOnNeCtIoN: upgrade
                           |
                           |""")
            response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]

            messagesIn.request(1)
            sendWSFrame(Protocol.Opcode.Text, ByteString("hello"), fin = true)
            messagesIn.expectNext(TextMessage("hello"))
          } finally {
            messagesOut.sendComplete()
            messagesIn.cancel()
            netOut.cancel()
            netIn.sendComplete()
          }
        }
      }
    }

    "establish connection when modeled header parsing is disabled" in new TestSetup with ClientEchoes {
      override def settings = withoutModeledHeaderParsing(super.settings)

      expectWireData(UpgradeRequestBytes)
      sendWireData(UpgradeResponseBytes)
      response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]

      sendWSFrame(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
      expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
    }

    Seq(
      "keep-alive, UpGrAdE",
      "upgrade, keep-alive",
      "keep-alive, custom, upgrade",
      "keep-alive, upgrade, custom").foreach { connection =>
      s"establish connection with Connection tokens [$connection]" in new TestSetup with ClientEchoes {
        expectWireData(UpgradeRequestBytes)
        sendWireData(s"""HTTP/1.1 101 Switching Protocols
                       |Upgrade: websocket
                       |Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
                       |Connection: $connection
                       |
                       |""")

        sendWSFrame(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
        expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
      }
    }

    "deliver a message after an upgrade with split Connection response fields" in {
      Utils.assertAllStagesStopped {
        new TestSetup with ClientProbes {
          try {
            expectWireData(UpgradeRequestBytes)
            messagesIn.request(1)
            sendWireData("""HTTP/1.1 101 Switching Protocols
                           |Upgrade: websocket
                           |Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
                           |Connection: keep-alive
                           |Server: pekko-http/test
                           |Connection: upgrade
                           |
                           |""")
            val upgrade = response.futureValue
            upgrade shouldBe a[ValidUpgrade]
            val responseHeaders = upgrade.response.headers
            val connectionTokens = responseHeaders.collect { case header: Connection => header.tokens }
            connectionTokens shouldBe List(Seq("keep-alive", "upgrade"))
            val expectedRelativeOrder = List("sec-websocket-accept", "connection", "server")
            val headerNames = responseHeaders.map(_.lowercaseName)
            headerNames.filter(expectedRelativeOrder.contains) shouldBe expectedRelativeOrder
            sendWSFrame(Protocol.Opcode.Text, ByteString("hello"), fin = true)
            messagesIn.expectNext(TextMessage("hello"))
          } finally {
            messagesOut.sendComplete()
            messagesIn.cancel()
            netOut.cancel()
            closeNetworkInput()
          }
        }
      }
    }

    "establish connection with header values sent in parts" in new TestSetup with ClientEchoes {
      expectWireData(UpgradeRequestBytes)
      sendWireData("""HTTP/1.1 101 """)
      sendWireData("""Switching Protocols
                     |Upgrade: websocket
                     |Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
                     |Server: pekko-http/test
                     |Sec-WebSocket-Version: 13
                     |Connection: upgrade
                     |
                     |""")

      sendWSFrame(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
      expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
    }

    "read both offered extensions from combined and split response fields" in {
      val names = Vector("x-test-one", "x-test-two")
      def extensionHeader(value: String): `Sec-WebSocket-Extensions` =
        HttpHeader.parse("Sec-WebSocket-Extensions", value) match {
          case HttpHeader.ParsingResult.Ok(header: `Sec-WebSocket-Extensions`, Nil) => header
          case other                                                                => fail(s"Expected a modeled WebSocket extensions header, got $other")
        }

      val combined = extensionHeader(names.mkString(", "))
      val (request, key) = Handshake.Client.buildRequest(target, Seq(combined), Nil, new Random(0))
      val offeredNames = Handshake.Client.extensionNames(request.headers)
      val expectedNames = names.toSet
      offeredNames shouldBe expectedNames

      val accept = pekko.http.scaladsl.model.headers.`Sec-WebSocket-Accept`.forKey(key)
      val baseHeaders = Seq(Handshake.UpgradeHeader, Handshake.ConnectionUpgradeHeader, accept)
      val layouts = Seq("combined" -> Seq(combined), "split" -> names.map(extensionHeader))
      for ((layout, extensionHeaders) <- layouts) {
        withClue(s"$layout response extension fields: ") {
          val response = pekko.http.scaladsl.model.HttpResponse(
            status = pekko.http.scaladsl.model.StatusCodes.SwitchingProtocols,
            headers = baseHeaders ++ extensionHeaders)
          Handshake.Client.extensionNames(response.headers) shouldBe expectedNames
          val checkedNames = Set.newBuilder[String]
          // Observe actual validation lookups without changing the offer set's answers.
          val observedOffers = new scala.collection.immutable.AbstractSet[String] {
            override def contains(name: String): Boolean = {
              checkedNames += name
              offeredNames.contains(name)
            }
            override def iterator: Iterator[String] = offeredNames.iterator
            override def incl(name: String): Set[String] = offeredNames.incl(name)
            override def excl(name: String): Set[String] = offeredNames.excl(name)
          }
          Handshake.Client.validateResponse(response, Nil, key, observedOffers) shouldBe
          Right(Handshake.Client.NegotiatedWebSocketSettings(None))
          checkedNames.result() shouldBe expectedNames
        }
      }
    }

    for ((extensionValue, label) <- Seq("" -> "empty", " \t " -> "whitespace-only")) {
      s"establish a connection when the extension response value is $label" in new TestSetup with ClientEchoes {
        expectWireData(UpgradeRequestBytes)
        sendWireData(s"""HTTP/1.1 101 Switching Protocols
                       |Upgrade: websocket
                       |Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
                       |Sec-WebSocket-Extensions: $extensionValue
                       |Connection: upgrade
                       |
                       |""")

        sendWSFrame(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
        expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
      }
    }

    for ((offeredHeader, label) <- Seq(
        RawHeader("Sec-WebSocket-Extensions", "x-custom; level=1") -> "raw",
        `Sec-WebSocket-Extensions`(List(WebSocketExtension("x-custom", Map("level" -> "1")))) -> "typed")) {
      s"establish a connection when the server selects an extension offered through $label extraHeaders" in
      new TestSetup
        with ClientEchoes {
        override def clientLayer: Http.WebSocketClientLayer =
          Http(system).webSocketClientLayer(
            WebSocketRequest(targetUri,
              extraHeaders = List(offeredHeader)),
            settings = settings)

        expectWireData(ByteString(UpgradeRequestBytes.utf8String.replace(
          "Host: example.org", "Sec-WebSocket-Extensions: x-custom; level=1\r\nHost: example.org")))
        sendWireData("""HTTP/1.1 101 Switching Protocols
                     |Upgrade: websocket
                     |Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
                     |Sec-WebSocket-Extensions: X-Custom; level=1
                     |Connection: upgrade
                     |
                     |""")

        sendWSFrame(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
        expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
      }
    }

    "negotiate managed client compression when enabled" should {
      abstract class CompressionSetup extends TestSetup with ClientProbes {
        override def settings: ClientConnectionSettings =
          ClientConnectionSettings("pekko.http.client.websocket.compression.enabled = on")
            .withUserAgentHeader(Some(`User-Agent`(List(ProductVersion("pekko-http", "test")))))
            .withWebsocketRandomFactory(() => random)

        def expectOffer(extension: String): Unit =
          expectWireData(ByteString(UpgradeRequestBytes.utf8String.replace(
            "Host: example.org", s"Sec-WebSocket-Extensions: $extension\r\nHost: example.org")))

        def withSelectedExtension(extension: String): ByteString =
          ByteString(UpgradeResponseBytes.utf8String.replace(
            "Connection: upgrade", s"Sec-WebSocket-Extensions: $extension\r\nConnection: upgrade"))

        def compressedText(hex: String): ByteString = {
          val payload = ByteString.fromArray(hex.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray)
          ByteString(0xC1.toByte, payload.length.toByte) ++ payload
        }

        def readMaskedPayload(lengthByte: Byte): ByteString = {
          (lengthByte & 0x80) shouldBe 0x80
          val length = (lengthByte & 0x7F) match {
            case 126 => expectBytes(2).asByteBuffer.getShort() & 0xFFFF
            case 127 => Math.toIntExact(expectBytes(8).asByteBuffer.getLong())
            case n   => n
          }
          val key = expectBytes(4)
          val payload = expectBytes(length)
          ByteString.fromArray(payload.zipWithIndex.map { case (b, i) => (b ^ key(i % 4)).toByte }.toArray)
        }

        def expectCompressedClientText(text: String, inflater: Inflater): Unit = {
          val header = expectBytes(2)
          header(0) shouldBe 0xC1.toByte // FIN, RSV1, text
          inflater.setInput((readMaskedPayload(header(1)) ++ ByteString(0, 0, -1, -1)).toArray)
          val decoded = new Array[Byte](1024)
          val count = inflater.inflate(decoded)
          ByteString.fromArray(decoded, 0, count).utf8String shouldBe text
        }

        def cleanup(): Unit = {
          messagesOut.sendComplete()
          messagesIn.cancel()
          netOut.cancel()
          netIn.sendComplete()
        }
      }

      "process a compressed frame coalesced with the 101 and compress before applying the client mask" in {
        val firstText = "hello from the server! " * 8
        val secondText = "second server message! " * 7
        Utils.assertAllStagesStopped {
          new CompressionSetup {
            override def settings: ClientConnectionSettings = {
              // Permit each existing message individually, including a message exactly at the configured limit.
              val defaults = ClientConnectionSettings(system)
                .withUserAgentHeader(Some(`User-Agent`(List(ProductVersion("pekko-http", "test")))))
                .withWebsocketRandomFactory(() => random)
              defaults.withWebsocketSettings(
                defaults.websocketSettings.withClientCompressionSettings(firstText.length.toLong, 3)
                  .withClientCompressionEnabled(true).withOpeningTimeout(10.seconds.dilated))
            }

            try {
              expectOffer("permessage-deflate")
              messagesIn.request(2)
              // Independently generated with Python zlib compressobj(wbits=-12), Z_SYNC_FLUSH,
              // dropping the final four octets. A new compressor supplies each server message.
              val extension =
                "permessage-deflate; server_max_window_bits=12; server_no_context_takeover; client_no_context_takeover"
              sendWireData(withSelectedExtension(extension) ++
                compressedText("ca48cdc9c957482bcacf5528c94855284e2d2a4b2d5254c818ecc20000"))
              response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]
              messagesIn.expectNext(TextMessage(firstText))
              sendWireData(compressedText("2a4e4dcecf4b51284e2d2a4b2d52c84d2d2e4e4c4f5504f2078b3000"))
              messagesIn.expectNext(TextMessage(secondText))

              val text = "a repeated client message with a reusable dictionary " * 8
              for (_ <- 1 to 2) {
                messagesOut.sendNext(TextMessage(text))
                // A fresh independent inflater for each emitted message also checks client_no_context_takeover.
                val inflater = new Inflater(true)
                try expectCompressedClientText(text, inflater)
                finally inflater.end()
              }
            } finally cleanup()
          }
        }
      }

      "close when a compressed server message exceeds the configured client allocation limit" in {
        Utils.assertAllStagesStopped {
          new CompressionSetup {
            override def settings: ClientConnectionSettings = {
              val defaults = super.settings
              defaults.withWebsocketSettings(
                defaults.websocketSettings.withClientCompressionSettings(4L, 3).withOpeningTimeout(10.seconds.dilated))
            }

            try {
              expectOffer("permessage-deflate")
              messagesIn.request(2)
              sendWireData(withSelectedExtension("permessage-deflate; server_no_context_takeover"))
              response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]

              // Independent raw DEFLATE encodings of "abcd" and "vwxyz", with no shared context.
              sendWireData(compressedText("4a4c4a4e0100"))
              messagesIn.expectNext(TextMessage("abcd"))
              sendWireData(compressedText("2a2bafa8ac0200"))
              expectMaskedCloseFrame(Protocol.CloseCodes.ProtocolError)
              closeNetworkInput()
              expectNetworkClose()
            } finally cleanup()
          }
        }
      }

      "compress a streamed binary message before the next text message" in {
        Utils.assertAllStagesStopped {
          new CompressionSetup {
            val tail = Promise[ByteString]()
            val inflater = new Inflater(true)
            try {
              expectOffer("permessage-deflate")
              messagesIn.request(1)
              sendWireData(withSelectedExtension("permessage-deflate"))
              response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]

              def readMessage(first: ByteString): ByteString = {
                val compressed = ByteString.newBuilder
                compressed ++= readMaskedPayload(first(1))
                var finished = (first(0) & 0x80) != 0
                while (!finished) {
                  val header = expectBytes(2)
                  (header(0) & 0x7F) shouldBe 0 // Continuation, no RSV bits
                  compressed ++= readMaskedPayload(header(1))
                  finished = (header(0) & 0x80) != 0
                }

                // RFC 7692 §7.2.2: restore the tail once for the complete message.
                inflater.setInput((compressed.result() ++ ByteString(0, 0, -1, -1)).toArray)
                val decoded = new Array[Byte](16)
                val count = inflater.inflate(decoded)
                inflater.needsInput() shouldBe true
                ByteString.fromArray(decoded, 0, count)
              }

              // Wait for the first frame header before making the rest of the message available.
              val chunks = Source.single(ByteString(0, 0xFF)).concat(Source.future(tail.future))
              messagesOut.sendNext(BinaryMessage(chunks))
              val binary = expectBytes(2)
              binary(0) shouldBe 0x42.toByte // Binary, RSV1, not FIN
              tail.success(ByteString(0x80, 0x7F, 1))
              readMessage(binary) shouldBe ByteString(0, 0xFF, 0x80, 0x7F, 1)

              messagesOut.sendNext(TextMessage("next"))
              val text = expectBytes(2)
              (text(0) & 0x7F) shouldBe 0x41 // Text, RSV1
              readMessage(text) shouldBe ByteString("next")
            } finally {
              tail.trySuccess(ByteString.empty)
              inflater.end()
              cleanup()
            }
          }
        }
      }

      "decode a fragmented compressed server message across a Ping and reply with a masked Pong" in {
        Utils.assertAllStagesStopped {
          new CompressionSetup {
            val text = "a fragmented compressed message from the server"
            val next = "the next server message"
            val ping = ByteString("ping")

            def compressedPayload(): ByteString = {
              val deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true)
              try {
                deflater.setInput(ByteString(text).toArray)
                val output = new Array[Byte](128)
                val size = deflater.deflate(output, 0, output.length, Deflater.SYNC_FLUSH)
                size should be > 5
                size should be < output.length
                ByteString.fromArray(output, 0, size - 4)
              } finally deflater.end()
            }

            try {
              expectOffer("permessage-deflate")
              messagesIn.request(2)
              sendWireData(withSelectedExtension("permessage-deflate"))
              response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]

              val compressed = compressedPayload()
              val (first, last) = compressed.splitAt(compressed.size / 2)
              sendWSFrame(Protocol.Opcode.Text, first, fin = false, rsv1 = true)
              val delivered = messagesIn.expectNext() match {
                case message: TextMessage.Streamed => message.toStrict(3.seconds.dilated)
                case other                         => fail(s"Expected streaming text, got $other")
              }

              sendWSFrame(Protocol.Opcode.Ping, ping, fin = true)
              // Check the client replies before FIN, with no RSV bits and with a mask.
              expectBytes(2) shouldBe ByteString(
                (Protocol.FIN_MASK | Protocol.Opcode.Pong.code).toByte, (Protocol.MASK_MASK | ping.size).toByte)
              val key = expectBytes(4)
              val maskedPing = ByteString.fromArray(
                ping.iterator.zipWithIndex.map { case (byte, index) => (byte ^ key(index % 4)).toByte }.toArray)
              expectBytes(maskedPing)
              delivered.isCompleted shouldBe false

              sendWSFrame(Protocol.Opcode.Continuation, last, fin = true)
              delivered.awaitResult(3.seconds.dilated) shouldBe TextMessage(text)
              sendWSFrame(Protocol.Opcode.Text, ByteString(next), fin = true)
              messagesIn.expectNext(TextMessage(next))
            } finally cleanup()
          }
        }
      }

      "preserve the inflater context across a plain server message after a bare offer" in {
        Utils.assertAllStagesStopped {
          new CompressionSetup {
            try {
              expectOffer("permessage-deflate")
              messagesIn.request(3)
              val text = "a short legal message with duplicate bytes " * 8
              val plainText = "an ordinary uncompressed message"
              sendWireData(withSelectedExtension("permessage-deflate"))
              response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]
              // Generated with a single Python zlib compressobj(wbits=-15) and successive Z_SYNC_FLUSHes.
              // The second compressed message refers to the first compressed message's dictionary.
              sendWireData(compressedText(
                "4a5428cec82f2a51c8494d4fcc51c84d2d2e4e4c4f5528cf2cc95048292dc8c94c4e2c495548aa2c492d56481c554abc520000"))
              messagesIn.expectNext(TextMessage(text))
              sendWSFrame(Protocol.Opcode.Text, ByteString(plainText), fin = true, rsv1 = false)
              messagesIn.expectNext(TextMessage(plainText))
              sendWireData(compressedText("1a554a1ba50000"))
              messagesIn.expectNext(TextMessage(text))
            } finally cleanup()
          }
        }
      }

      "reset only the client compressor when client_no_context_takeover is negotiated" in {
        Utils.assertAllStagesStopped {
          new CompressionSetup {
            val text = "a small ordinary message that can reuse its dictionary " * 8

            def deflateText(deflater: Deflater): ByteString = {
              deflater.setInput(ByteString(text).toArray)
              val output = new Array[Byte](1024)
              val size = deflater.deflate(output, 0, output.length, Deflater.SYNC_FLUSH)
              size should be > 4
              size should be < output.length
              ByteString.fromArray(output, 0, size - 4)
            }

            try {
              expectOffer("permessage-deflate")
              messagesIn.request(2)
              sendWireData(withSelectedExtension("permessage-deflate; client_no_context_takeover"))
              response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]

              val deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true)
              val (first, second) =
                try (deflateText(deflater), deflateText(deflater))
                finally deflater.end()
              // The server's second message uses history; don't pin any particular zlib byte sequence.
              second.size should be < first.size
              for (payload <- Seq(first, second)) {
                sendWSFrame(Protocol.Opcode.Text, payload, fin = true, rsv1 = true)
                messagesIn.expectNext(TextMessage(text))
              }

              // The same text from the client must decompress without any previous-message history.
              for (_ <- 1 to 2) {
                messagesOut.sendNext(TextMessage(text))
                val inflater = new Inflater(true)
                try expectCompressedClientText(text, inflater)
                finally inflater.end()
              }
            } finally cleanup()
          }
        }
      }

      "continue uncompressed when the peer declines its offer" in {
        Utils.assertAllStagesStopped {
          new CompressionSetup {
            try {
              expectOffer("permessage-deflate")
              sendWireData(UpgradeResponseBytes)
              response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]
              messagesOut.sendNext(TextMessage("plain client message"))
              expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("plain client message"), fin = true)

              messagesIn.request(1)
              sendWSFrame(Protocol.Opcode.Text, ByteString("plain client message"), fin = true)
              messagesIn.expectNext(TextMessage("plain client message"))
            } finally cleanup()
          }
        }
      }

      "reject an unoffered client compression window and stop the deferred codec stages" in {
        Utils.assertAllStagesStopped {
          new CompressionSetup {
            try {
              expectOffer("permessage-deflate")
              messagesIn.request(1)
              sendWireData(withSelectedExtension("permessage-deflate; client_max_window_bits=10"))

              expectInvalidUpgradeResponseCause(
                "WebSocket server at ws://example.org/ws returned response with unsupported permessage-deflate parameters.")
              expectNetworkAbort()
              netIn.expectCancellation()
            } finally cleanup()
          }
        }
      }

      "reject invalid permessage-deflate parameter syntax received in an upgrade response" in {
        Utils.assertAllStagesStopped {
          new CompressionSetup {
            try {
              expectOffer("permessage-deflate")
              messagesIn.request(1)
              sendWireData(withSelectedExtension("permessage-deflate; server_no_context_takeover=true"))

              expectInvalidUpgradeResponseCause(
                "WebSocket server at ws://example.org/ws returned response with invalid WebSocket extension syntax.")
              expectNetworkAbort()
              netIn.expectCancellation()
            } finally cleanup()
          }
        }
      }

      "reject a parsed extension flagged for invalid parameter syntax before selecting a codec" in {
        val extensions = Seq(PerMessageDeflate.ClientOffer)
        val settings = WebSocketCompressionSettingsImpl.Disabled.withClientEnabled(true)
        val valid = `Sec-WebSocket-Extensions`(extensions)
        PerMessageDeflate.negotiateClient(Seq(valid), settings).map(_.isDefined) shouldBe Right(true)

        // The normalized values alone are acceptable. Validation must also honor the parser's finding.
        val flagged = `Sec-WebSocket-Extensions`.fromParser(extensions, invalidPerMessageDeflateParameterSyntax = true)
        PerMessageDeflate.negotiateClient(Seq(flagged), settings) shouldBe
        Left("response with invalid WebSocket extension syntax.")
      }

      "release deferred codecs when the peer closes before responding" in {
        Utils.assertAllStagesStopped {
          new CompressionSetup {
            try {
              expectOffer("permessage-deflate")
              messagesIn.request(1)
              closeNetworkInput()
              messagesIn.expectComplete()
              response.failed.awaitResult(1.second.dilated).getMessage shouldBe
              "Connection closed before WebSocket upgrade completed."
            } finally {
              messagesOut.sendComplete()
              messagesIn.cancel()
              netOut.cancel()
            }
          }
        }
      }

      "leave an existing caller offer alone without installing the managed codec" in {
        Utils.assertAllStagesStopped {
          new CompressionSetup {
            override def clientLayer: Http.WebSocketClientLayer =
              Http(system).webSocketClientLayer(
                WebSocketRequest(targetUri,
                  extraHeaders = List(
                    RawHeader("Sec-WebSocket-Extensions", "permessage-deflate; client_no_context_takeover"))),
                settings = settings)

            try {
              expectOffer("permessage-deflate; client_no_context_takeover")
              sendWireData(withSelectedExtension("permessage-deflate"))
              response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]
              messagesOut.sendNext(TextMessage("plain client message"))
              expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("plain client message"), fin = true)
            } finally cleanup()
          }
        }
      }
    }

    "reject invalid handshakes" should {
      for (extension <- List("permessage-deflate", "unknown-extension")) {
        s"an unrequested extension: $extension" in new TestSetup with ClientEchoes {
          expectWireData(UpgradeRequestBytes)
          sendWireData(s"""HTTP/1.1 101 Switching Protocols
                       |Upgrade: websocket
                       |Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
                       |Sec-WebSocket-Extensions: $extension
                       |Connection: upgrade
                       |
                       |""")

          expectInvalidUpgradeResponseCause(
            "WebSocket server at ws://example.org/ws returned response with an unsupported WebSocket extension.")
          expectNetworkAbort()
        }

      }

      "an extension other than the one offered through extraHeaders" in new TestSetup with ClientEchoes {
        override def clientLayer: Http.WebSocketClientLayer =
          Http(system).webSocketClientLayer(
            WebSocketRequest(targetUri,
              extraHeaders = List(RawHeader("Sec-WebSocket-Extensions", "x-custom; level=1"))),
            settings = settings)

        expectWireData(ByteString(UpgradeRequestBytes.utf8String.replace(
          "Host: example.org", "Sec-WebSocket-Extensions: x-custom; level=1\r\nHost: example.org")))
        sendWireData("""HTTP/1.1 101 Switching Protocols
                       |Upgrade: websocket
                       |Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
                       |Sec-WebSocket-Extensions: permessage-deflate
                       |Connection: upgrade
                       |
                       |""")

        expectInvalidUpgradeResponseCause(
          "WebSocket server at ws://example.org/ws returned response with an unsupported WebSocket extension.")
        expectNetworkAbort()
      }

      Seq("keep-alive", "keep-alive, xupgrade", "upgraded").foreach { connection =>
        s"Connection tokens without upgrade [$connection]" in new TestSetup with ClientEchoes {
          expectWireData(UpgradeRequestBytes)
          sendWireData(s"""HTTP/1.1 101 Switching Protocols
                         |Upgrade: websocket
                         |Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
                         |Connection: $connection
                         |
                         |""")

          expectNetworkAbort()
          expectInvalidUpgradeResponseCause(
            s"WebSocket server at ws://example.org/ws returned response that was missing required `Connection: upgrade` header. Found `Connection: $connection` with the wrong value.")
        }
      }
      "other status code" in new TestSetup with ClientEchoes {
        expectWireData(UpgradeRequestBytes)

        sendWireData(
          """HTTP/1.1 404 Not Found
            |Server: pekko-http/test
            |Content-Length: 0
            |
            |""")

        expectNetworkAbort()
        expectInvalidUpgradeResponseCause(
          "WebSocket server at ws://example.org/ws returned unexpected status code: 404 Not Found")
      }
      "missing Sec-WebSocket-Accept hash" in new TestSetup with ClientEchoes {
        expectWireData(UpgradeRequestBytes)

        sendWireData(
          """HTTP/1.1 101 Switching Protocols
            |Upgrade: websocket
            |Sec-WebSocket-Version: 13
            |Server: pekko-http/test
            |Connection: upgrade
            |
            |""")

        expectNetworkAbort()
        expectInvalidUpgradeResponseCause(
          "WebSocket server at ws://example.org/ws returned response that was missing required `Sec-WebSocket-Accept` header.")
      }
      "wrong Sec-WebSocket-Accept hash" in new TestSetup with ClientEchoes {
        expectWireData(UpgradeRequestBytes)

        sendWireData(
          """HTTP/1.1 101 Switching Protocols
            |Upgrade: websocket
            |Sec-WebSocket-Accept: s3pPLMBiTxhZRbK+xOo=
            |Sec-WebSocket-Version: 13
            |Server: pekko-http/test
            |Connection: upgrade
            |
            |""")

        expectNetworkAbort()
        expectInvalidUpgradeResponseCause(
          "WebSocket server at ws://example.org/ws returned response with invalid `Sec-WebSocket-Accept` header.")
      }
      "wrong Sec-WebSocket-Accept hash when modeled header parsing is disabled" in new TestSetup with ClientEchoes {
        override def settings = withoutModeledHeaderParsing(super.settings)

        expectWireData(UpgradeRequestBytes)

        sendWireData(
          """HTTP/1.1 101 Switching Protocols
            |Upgrade: websocket
            |Sec-WebSocket-Accept: s3pPLMBiTxhZRbK+xOo=
            |Sec-WebSocket-Version: 13
            |Server: pekko-http/test
            |Connection: upgrade
            |
            |""")

        expectNetworkAbort()
        expectInvalidUpgradeResponseCause(
          "WebSocket server at ws://example.org/ws returned response with invalid `Sec-WebSocket-Accept` header.")
      }
      "missing `Upgrade` header" in new TestSetup with ClientEchoes {
        expectWireData(UpgradeRequestBytes)

        sendWireData(
          """HTTP/1.1 101 Switching Protocols
            |Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
            |Sec-WebSocket-Version: 13
            |Server: pekko-http/test
            |Connection: upgrade
            |
            |""")

        expectNetworkAbort()
        expectInvalidUpgradeResponseCause(
          "WebSocket server at ws://example.org/ws returned response that was missing required `Upgrade` header.")
      }
      "missing `Connection: upgrade` header" in new TestSetup with ClientEchoes {
        expectWireData(UpgradeRequestBytes)

        sendWireData(
          """HTTP/1.1 101 Switching Protocols
            |Upgrade: websocket
            |Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
            |Sec-WebSocket-Version: 13
            |Server: pekko-http/test
            |
            |""")

        expectNetworkAbort()
        expectInvalidUpgradeResponseCause(
          "WebSocket server at ws://example.org/ws returned response that was missing required `Connection` header.")
      }
    }

    "don't send out frames before handshake was finished successfully" in new TestSetup {
      def clientImplementation: Flow[Message, Message, NotUsed] =
        Flow.fromSinkAndSourceMat(Sink.ignore, Source.single(TextMessage("fast message")))(Keep.none)

      expectWireData(UpgradeRequestBytes)
      expectNoWireData()

      sendWireData(UpgradeResponseBytes)
      expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("fast message"), fin = true)

      expectMaskedCloseFrame(Protocol.CloseCodes.Regular)
      sendWSCloseFrame(Protocol.CloseCodes.Regular)

      closeNetworkInput()
      expectNetworkClose()
    }
    val firstBinaryPayload = ByteString(1, 0, 2, 3)
    Seq[(String, Protocol.Opcode, ByteString, Message)](
      ("text", Protocol.Opcode.Text, ByteString("fast"), TextMessage("fast")),
      ("binary", Protocol.Opcode.Binary, firstBinaryPayload, BinaryMessage(firstBinaryPayload))).foreach {
      case (kind, opcode, payload, expected) =>
        s"receive first frame in same chunk as HTTP upgrade response ($kind)" in {
          Utils.assertAllStagesStopped {
            new TestSetup with ClientProbes {
              try {
                expectWireData(UpgradeRequestBytes)

                val firstFrame = WSTestUtils.frame(opcode, payload, fin = true, mask = false)
                sendWireData(UpgradeResponseBytes ++ firstFrame)

                messagesIn.requestNext(expected)
                response.awaitResult(1.second.dilated) shouldBe a[ValidUpgrade]
              } finally {
                messagesOut.sendComplete()
                messagesIn.cancel()
                netOut.cancel()
                closeNetworkInput()
              }
            }
          }
        }
    }

    val earlyHints = "HTTP/1.1 103 Early Hints\r\nLink: </style.css>; rel=preload\r\n\r\n"
    val processing = "HTTP/1.1 102 Processing\r\nX-Opening-Result: processing\r\n\r\n"
    Seq(
      "without interim responses" -> "",
      "after Early Hints" -> earlyHints,
      "after Processing and Early Hints" -> (processing + earlyHints)).foreach {
      case (scenario, interim) =>
        s"receive an ordinary WebSocket message over TCP $scenario" in Utils.assertAllStagesStopped {
          val timeout = 3.seconds.dilated
          val host = "127.0.0.1"
          Using.resource(new ServerSocket) { listener =>
            listener.bind(new InetSocketAddress(host, 0))
            listener.setSoTimeout(timeout.toMillis.toInt)
            val incoming = TestSubscriber.probe[Message]()
            val handler = Flow.fromSinkAndSourceMat(Sink.fromSubscriber(incoming), Source.maybe[Message])(Keep.right)
            val (upgrade, finish) = Http(system).singleWebSocketRequest(
              WebSocketRequest(s"ws://$host:${listener.getLocalPort}/ws"), handler)
            try Using.resource(listener.accept()) { peer =>
                peer.setSoTimeout(timeout.toMillis.toInt)
                val input = new BufferedInputStream(peer.getInputStream)
                val output = peer.getOutputStream
                val switchingProtocols = tcpUpgradeResponse(input, "X-Opening-Result: complete\r\n")
                val message = WSTestUtils.frame(Protocol.Opcode.Text, ByteString("hello"), fin = true, mask = false)
                if (interim.nonEmpty) output.write(interim.getBytes(US_ASCII))
                output.write((switchingProtocols ++ message).toArray)

                val response = upgrade.awaitResult(timeout)
                response shouldBe a[ValidUpgrade]
                response.response.status.intValue shouldBe 101
                response.response.headers.filter(_.is("x-opening-result")).map(_.value) shouldBe List("complete")
                response.response.headers.exists(_.is("link")) shouldBe false
                incoming.requestNext().asTextMessage.asScala.toStrict(timeout).awaitResult(timeout).text shouldBe
                "hello"

                output.write(WSTestUtils.closeFrame(Protocol.CloseCodes.Regular, mask = false).toArray)
                incoming.request(1).expectComplete()
                val _ = finish.trySuccess(None)
                val closeHeader = input.readNBytes(2)
                closeHeader.length shouldBe 2
                (closeHeader(0) & 0xFF) shouldBe 0x88
                (closeHeader(1) & 0x80) shouldBe 0x80
                val closePayloadLength = closeHeader(1) & 0x7F
                closePayloadLength should be <= 125
                input.readNBytes(4 + closePayloadLength).length shouldBe 4 + closePayloadLength
                peer.shutdownOutput()
                input.read() shouldBe -1
              }
            finally {
              val _ = finish.trySuccess(None)
            }
          }
        }
    }

    "manual scenario client sends first" in new EstablishedConnectionSetup with ClientProbes {
      messagesOut.sendNext(TextMessage("Message 1"))

      expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)

      sendWSFrame(Protocol.Opcode.Binary, ByteString("Response"), fin = true, mask = false)

      messagesIn.requestNext(BinaryMessage(ByteString("Response")))
    }
    "client echoes scenario" in new EstablishedConnectionSetup with ClientEchoes {
      sendWSFrame(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
      expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
      sendWSFrame(Protocol.Opcode.Text, ByteString("Message 2"), fin = true)
      expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("Message 2"), fin = true)
      sendWSFrame(Protocol.Opcode.Text, ByteString("Message 3"), fin = true)
      expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("Message 3"), fin = true)
      sendWSFrame(Protocol.Opcode.Text, ByteString("Message 4"), fin = true)
      expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("Message 4"), fin = true)
      sendWSFrame(Protocol.Opcode.Text, ByteString("Message 5"), fin = true)
      expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("Message 5"), fin = true)

      sendWSCloseFrame(Protocol.CloseCodes.Regular)
      expectMaskedCloseFrame(Protocol.CloseCodes.Regular)

      closeNetworkInput()
      expectNetworkClose()
    }
    "support subprotocols" should {
      "negotiating from additional request header offers" should {
        val targetUri = Uri("ws://example.org/ws")
        val headerName = "Sec-WebSocket-Protocol"
        val mixedHeaderName = "sEc-WeBsOcKeT-pRoToCoL"
        val expectedOffers = List("metrics, stats", "chat.v1,  Chat.v2")

        val scalaRequest = WebSocketRequest(targetUri,
          extraHeaders = List(
            `Sec-WebSocket-Protocol`(Seq("metrics", "stats")),
            RawHeader(mixedHeaderName, expectedOffers.last)))

        val javaRequest = pekko.http.javadsl.model.ws.WebSocketRequest.create(targetUri.toString)
          .addHeader(pekko.http.javadsl.model.headers.RawHeader.create(headerName, expectedOffers.head))
          .addHeader(pekko.http.javadsl.model.headers.RawHeader.create(mixedHeaderName, expectedOffers.last))

        for (selection <- List(Some("Chat.v2"), None)) {
          val choice = selection.fold("no selection")(_ => "an offered selection")

          s"allow $choice through the Scala client" in {
            withSubprotocolResponse(Http(system).webSocketClientLayer(scalaRequest, settingsForSubprotocols),
              expectedOffers, selection) { result =>
              val upgrade = result.awaitResult(1.second.dilated)
              upgrade shouldBe a[ValidUpgrade]
              upgrade.asInstanceOf[ValidUpgrade].chosenSubprotocol shouldEqual selection
            }
          }

          s"allow $choice through the Java client" in {
            val client = pekko.http.javadsl.Http.get(system).webSocketClientLayer(javaRequest, settingsForSubprotocols)
            withSubprotocolResponse(client.asScala, expectedOffers, selection) { result =>
              val upgrade = scala.jdk.javaapi.FutureConverters.asScala(result).awaitResult(1.second.dilated)
              upgrade.isValid shouldBe true
              upgrade.chosenSubprotocol shouldEqual java.util.Optional.ofNullable(selection.orNull)
            }
          }
        }

        "keep explicitly requested choices and additional wire offers in the Scala client" in {
          val request = scalaRequest.copy(subprotocol = Some("required"))
          withSubprotocolResponse(Http(system).webSocketClientLayer(request, settingsForSubprotocols),
            "required" :: expectedOffers, Some("required")) { result =>
            val upgrade = result.awaitResult(1.second.dilated)
            upgrade shouldBe a[ValidUpgrade]
            upgrade.asInstanceOf[ValidUpgrade].chosenSubprotocol shouldEqual Some("required")
          }
        }

        "keep an explicit requirement when the server selects only an additional offer" in {
          val request = scalaRequest.copy(subprotocol = Some("required"))
          withSubprotocolResponse(Http(system).webSocketClientLayer(request, settingsForSubprotocols),
            "required" :: expectedOffers, Some("Chat.v2")) { result =>
            val upgrade = result.awaitResult(1.second.dilated)
            upgrade shouldBe a[InvalidUpgradeResponse]
            val rejection = upgrade.asInstanceOf[InvalidUpgradeResponse]
            rejection.response.status.intValue shouldBe 101
            rejection.cause should include("client supported: required, server supported: Some(Chat.v2)")
          }
        }

        "keep an explicit Java requirement when the server makes no selection" in {
          val client = pekko.http.javadsl.Http.get(system)
            .webSocketClientLayer(javaRequest.requestSubprotocol("required"), settingsForSubprotocols)
          withSubprotocolResponse(client.asScala, "required" :: expectedOffers, None) { result =>
            val upgrade = scala.jdk.javaapi.FutureConverters.asScala(result).awaitResult(1.second.dilated)
            upgrade.isValid shouldBe false
            upgrade.invalidationReason should include("client supported: required, server supported: None")
          }
        }
      }

      "accept if server supports subprotocol" in new TestSetup with ClientEchoes {
        override protected def requestedSubProtocol: Option[String] = Some("v2")

        expectWireData(
          """GET /ws HTTP/1.1
          |Upgrade: websocket
          |Connection: upgrade
          |Sec-WebSocket-Key: YLQguzhR2dR6y5M9vnA5mw==
          |Sec-WebSocket-Version: 13
          |Sec-WebSocket-Protocol: v2
          |Host: example.org
          |User-Agent: pekko-http/test
          |
          |""")
        sendWireData(
          """HTTP/1.1 101 Switching Protocols
            |Upgrade: websocket
            |Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
            |Sec-WebSocket-Version: 13
            |Server: pekko-http/test
            |Connection: upgrade
            |Sec-WebSocket-Protocol: v2
            |
            |""")

        sendWSFrame(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
        expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
      }
      "multiple subprotocols" should {
        "accept if server supports subprotocol" in new TestSetup with ClientEchoes {
          override protected def requestedSubProtocol: Option[String] = Some("v2, v3")

          expectWireData(
            """GET /ws HTTP/1.1
              |Upgrade: websocket
              |Connection: upgrade
              |Sec-WebSocket-Key: YLQguzhR2dR6y5M9vnA5mw==
              |Sec-WebSocket-Version: 13
              |Sec-WebSocket-Protocol: v2, v3
              |Host: example.org
              |User-Agent: pekko-http/test
              |
              |""")
          sendWireData(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
              |Sec-WebSocket-Version: 13
              |Server: pekko-http/test
              |Connection: upgrade
              |Sec-WebSocket-Protocol: v3
              |
              |""")

          sendWSFrame(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
          expectMaskedFrameOnNetwork(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
        }
      }
      "send error on user flow if server doesn't support subprotocol" should {
        "if no protocol was selected" in new TestSetup with ClientProbes {
          override protected def requestedSubProtocol: Option[String] = Some("v2")

          expectWireData(
            """GET /ws HTTP/1.1
              |Upgrade: websocket
              |Connection: upgrade
              |Sec-WebSocket-Key: YLQguzhR2dR6y5M9vnA5mw==
              |Sec-WebSocket-Version: 13
              |Sec-WebSocket-Protocol: v2
              |Host: example.org
              |User-Agent: pekko-http/test
              |
              |""")
          sendWireData(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
              |Sec-WebSocket-Version: 13
              |Server: pekko-http/test
              |Connection: upgrade
              |
              |""")

          expectNetworkAbort()
          expectInvalidUpgradeResponseCause(
            "WebSocket server at ws://example.org/ws returned response that indicated that the given subprotocol was not supported. (client supported: v2, server supported: None)")
        }
        "if different protocol was selected" in new TestSetup with ClientProbes {
          override protected def requestedSubProtocol: Option[String] = Some("v2")

          expectWireData(
            """GET /ws HTTP/1.1
              |Upgrade: websocket
              |Connection: upgrade
              |Sec-WebSocket-Key: YLQguzhR2dR6y5M9vnA5mw==
              |Sec-WebSocket-Version: 13
              |Sec-WebSocket-Protocol: v2
              |Host: example.org
              |User-Agent: pekko-http/test
              |
              |""")
          sendWireData(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
              |Sec-WebSocket-Protocol: v3
              |Sec-WebSocket-Version: 13
              |Server: pekko-http/test
              |Connection: upgrade
              |
              |""")

          expectNetworkAbort()
          expectInvalidUpgradeResponseCause(
            "WebSocket server at ws://example.org/ws returned response that indicated that the given subprotocol was not supported. (client supported: v2, server supported: Some(v3))")
        }
        // RFC 6455 section 4.2.2: the server selects a single subprotocol, in at most one response field
        // (section 11.3.4); section 4.1: a response that does not conform fails the connection.
        Seq(
          "if two offered protocols were selected in one field" ->
          (Seq("v2, v3"),
            "response that selected more than one subprotocol: v2, v3."),
          "if an offered and an unknown protocol were selected in one field" ->
          (Seq("v2, v4"),
            "response that selected more than one subprotocol: v2, v4."),
          "if the offered protocols were selected in two fields" ->
          (Seq("v2", "v3"),
            "response with more than one `Sec-WebSocket-Protocol` header."),
          "if the same protocol was selected in two fields" ->
          (Seq("v2", "v2"),
            "response with more than one `Sec-WebSocket-Protocol` header."),
          "if an offered protocol was selected next to a field without a valid selection" ->
          (Seq("v2", "v 3"),
            "response with more than one `Sec-WebSocket-Protocol` header.")).foreach {
          case (label, (selections, problem)) =>
            label in new TestSetup with ClientProbes {
              override protected def requestedSubProtocol: Option[String] = Some("v2, v3")

              expectWireData(
                """GET /ws HTTP/1.1
                  |Upgrade: websocket
                  |Connection: upgrade
                  |Sec-WebSocket-Key: YLQguzhR2dR6y5M9vnA5mw==
                  |Sec-WebSocket-Version: 13
                  |Sec-WebSocket-Protocol: v2, v3
                  |Host: example.org
                  |User-Agent: pekko-http/test
                  |
                  |""")
              sendWireData(ByteString(
                "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=\r\n" +
                selections.map(selection => s"Sec-WebSocket-Protocol: $selection\r\n").mkString +
                "Server: pekko-http/test\r\n" +
                "Connection: upgrade\r\n" +
                "\r\n"))

              expectNetworkAbort()
              expectInvalidUpgradeResponseCause(s"WebSocket server at ws://example.org/ws returned $problem")
            }
        }
      }
    }
  }

  private def withoutModeledHeaderParsing(settings: ClientConnectionSettings): ClientConnectionSettings =
    settings.withParserSettings(settings.parserSettings.withModeledHeaderParsing(false))

  private def settingsForSubprotocols =
    ClientConnectionSettings(system).withWebsocketRandomFactory(() => new Random(0))

  private def withSubprotocolResponse[M, Mat](
      layer: BidiFlow[M, SslTlsOutbound, SslTlsInbound, M, Mat],
      expectedOffers: List[String],
      selection: Option[String])(check: Mat => Unit): Unit = Utils.assertAllStagesStopped {
    val netIn = TestPublisher.probe[ByteString]()
    val netOut = ByteStringSinkProbe()
    val transport = Flow.fromSinkAndSource(
      Flow[SslTlsOutbound].collect { case SendBytes(bytes) => bytes }.to(netOut.sink),
      Source.fromPublisher(netIn).map[SslTlsInbound](SessionBytes(null, _)))
    val (stopSending, response) = Source.maybe[M].viaMat(layer.join(transport))(Keep.both).to(Sink.ignore).run()

    try {
      val endOfHeaders = "\r\n\r\n"
      val request = new StringBuilder
      while (request.length < 4096 && !request.endsWith(endOfHeaders))
        request.append(netOut.expectByte().toChar)
      request.result() should endWith(endOfHeaders)

      val field = "Sec-WebSocket-Protocol:"
      request.result().split("\r\n").toList
        .filter(_.regionMatches(true, 0, field, 0, field.length))
        .map(_.drop(field.length).trim) shouldEqual expectedOffers

      val responseBytes = selection.fold(UpgradeResponseBytes) { protocol =>
        UpgradeResponseBytes.dropRight(2) ++ ByteString(s"Sec-WebSocket-Protocol: $protocol\r\n\r\n")
      }
      netIn.sendNext(responseBytes)
      check(response)
    } finally {
      stopSending.trySuccess(None)
      netIn.sendComplete()
      netOut.cancel()
    }
  }

  def UpgradeRequestBytes = ByteString {
    """GET /ws HTTP/1.1
      |Upgrade: websocket
      |Connection: upgrade
      |Sec-WebSocket-Key: YLQguzhR2dR6y5M9vnA5mw==
      |Sec-WebSocket-Version: 13
      |Host: example.org
      |User-Agent: pekko-http/test
      |
      |""".stripMarginWithNewline("\r\n")
  }

  def UpgradeResponseBytes = ByteString {
    """HTTP/1.1 101 Switching Protocols
      |Upgrade: websocket
      |Sec-WebSocket-Accept: ujmZX4KXZqjwy6vi1aQFH5p4Ygk=
      |Server: pekko-http/test
      |Sec-WebSocket-Version: 13
      |Connection: upgrade
      |
      |""".stripMarginWithNewline("\r\n")
  }

  private def tcpUpgradeResponse(input: BufferedInputStream, finalHeaders: String = ""): ByteString = {
    val headers = new StringBuilder
    val endOfHeaders = "\r\n\r\n"
    while (!headers.endsWith(endOfHeaders) && headers.length < 4096) {
      val next = input.read()
      withClue("reading the client opening handshake: ") { next should be >= 0 }
      headers.append(next.toChar)
    }
    headers.endsWith(endOfHeaders) shouldBe true
    val keyHeader = "Sec-WebSocket-Key:"
    val key = headers.result().linesIterator
      .find(_.regionMatches(true, 0, keyHeader, 0, keyHeader.length))
      .map(_.drop(keyHeader.length).trim)
      .getOrElse(fail("The client opening handshake did not contain a WebSocket key"))
    // Construct the fixture's RFC 6455 handshake independently of the production client's validator.
    val accept = Base64.getEncoder.encodeToString(MessageDigest.getInstance("SHA-1")
      .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(US_ASCII)))
    ByteString("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
      s"Sec-WebSocket-Accept: $accept\r\n$finalHeaders\r\n", US_ASCII)
  }

  private def withCompletionCloseConnection(run: CompletionCloseConnection => Unit): Unit =
    withCompletionCloseReason("d\u00e9part")(run)

  private def withCompletionCloseReason(closeReason: String)(run: CompletionCloseConnection => Unit): Unit =
    Utils.assertAllStagesStopped {
      val client = new CompletionCloseConnection(closeReason)
      try run(client)
      finally client.cleanUp()
    }

  private class CompletionCloseConnection(closeReason: String) extends WSTestSetupBase {
    private val closeCode = Protocol.CloseCodes.GoingAway
    private val target = "ws://example.org/ws"
    private val netOut = ByteStringSinkProbe()
    private val netIn = TestPublisher.probe[ByteString]()
    val messagesIn = TestSubscriber.probe[Message]()
    val messagesOut = TestPublisher.probe[Message]()
    lazy val commandsOut = TestPublisher.probe[WebSocketCommand]()
    private var usesCommands = false
    private var usesCoupledHandler = false

    // Both the scenario and its cleanup may finish these publishers.
    private var messagesOutCompleted = false
    private var networkInCompleted = false

    private val settings = ClientConnectionSettings(system)
      .withUserAgentHeader(Some(`User-Agent`(List(ProductVersion("pekko-http", "test")))))
      .withWebsocketRandomFactory(() => new Random(0))
      .withTransport(new ClientTransport {
        override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
            implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] =
          Flow.fromSinkAndSourceMat(netOut.sink, Source.fromPublisher(netIn))(Keep.none)
            .mapMaterializedValue { _ =>
              Future.successful(Http.OutgoingConnection(
                InetSocketAddress.createUnresolved("localhost", 12345),
                InetSocketAddress.createUnresolved(host, port)))
            }
      })

    private def configuredSettings =
      // Existing WebSocket settings builders must retain the selected completion Close.
      settings.withWebsocketSettings(settings.websocketSettings.withClientCompletionClose(closeCode, closeReason)
        .withCloseTimeout(settings.websocketSettings.closeTimeout))

    private def scalaHandler =
      Flow.fromSinkAndSourceMat(Sink.fromSubscriber(messagesIn), Source.fromPublisher(messagesOut))(Keep.none)

    private def javaHandler =
      Flow.fromSinkAndSourceMat[JavaMessage, JavaMessage, NotUsed, NotUsed, NotUsed](
        Sink.fromSubscriber(messagesIn).contramap[JavaMessage](_.asScala),
        Source.fromPublisher(messagesOut).map[JavaMessage](message => message))(Keep.none).asJava[JavaMessage]

    def startScalaFlow(): () => Boolean = {
      val connection = Http(system).webSocketClientFlow(WebSocketRequest(target), settings = configuredSettings)
      // A framework can compose and name the native connection without setting attributes on its application handler.
      val wrapped = Flow[Message].map(message => message)
        .viaMat(connection)(Keep.right)
        .withAttributes(pekko.stream.Attributes.name("wrapper"))
      val (upgrade, _) = wrapped.joinMat(scalaHandler)(Keep.both).run()
      () => upgrade.awaitResult(1.second.dilated).isInstanceOf[ValidUpgrade]
    }

    def startSessionFlow(managedCompression: Boolean = false): WebSocketClientSession = {
      usesCommands = true
      val handler = Flow.fromSinkAndSourceMat(
        Sink.fromSubscriber(messagesIn),
        Source.fromPublisher(commandsOut))(Keep.none)
      val base = configuredSettings
      val sessionSettings =
        if (managedCompression) base.withWebsocketSettings(base.websocketSettings.withClientCompressionEnabled(true))
        else base
      Http(system).webSocketClientSessionFlow(WebSocketRequest(target), settings = sessionSettings)
        .joinMat(handler)(Keep.left)
        .run()
    }

    def startCoupledSessionFlow(): WebSocketClientSession = {
      usesCoupledHandler = true
      val handler = Flow[Message].map(_ => WebSocketCommand.close(1001, "bye"))
      Http(system).webSocketClientSessionFlow(WebSocketRequest(target), settings = configuredSettings)
        .joinMat(handler)(Keep.left)
        .run()
    }

    def startJavaSessionFlow(): pekko.http.javadsl.model.ws.WebSocketClientSession = {
      usesCommands = true
      val connection = WebSocketSessionJavaApi.clientSessionFlow(
        JavaHttp.get(system),
        JavaWebSocketRequest.create(target),
        pekko.http.javadsl.ConnectionContext.noEncryption(),
        configuredSettings,
        system.log)
      connection.asScala.joinMat(
        Flow.fromSinkAndSource(
          Sink.fromSubscriber(messagesIn).contramap[JavaMessage](_.asScala),
          Source.fromPublisher(commandsOut).map[pekko.http.javadsl.model.ws.WebSocketCommand](command => command)))(
        Keep.left)
        .run()
    }

    def startScalaRequest(optIn: Boolean): () => Boolean = {
      val http = Http(system)
      val request = WebSocketRequest(target)
      val (upgrade, _) =
        http.singleWebSocketRequest(request, scalaHandler, settings = if (optIn) configuredSettings else settings)
      () => upgrade.awaitResult(1.second.dilated).isInstanceOf[ValidUpgrade]
    }

    def startScalaLayer(): () => Boolean = {
      val layer = Http(system).webSocketClientLayer(WebSocketRequest(target), settings = configuredSettings)
      val callerReceivedCloseAttribute = Promise[Boolean]()
      val caller = Flow.fromMaterializer[Message, Message, NotUsed] { (_, attributes) =>
        val _ = callerReceivedCloseAttribute.trySuccess(attributes.get[ClientCompletionClose].isDefined)
        Flow[Message]
      }
      val upgrade = RunnableGraph.fromGraph(GraphDSL.createGraph(layer) { implicit b => client =>
        import GraphDSL.Implicits._
        Source.fromPublisher(netIn) ~> Flow[ByteString].map(SessionBytes(null, _))             ~> client.in2
        client.out1                 ~> Flow[SslTlsOutbound].collect { case SendBytes(x) => x } ~> netOut.sink
        client.out2                 ~> caller                                                  ~> scalaHandler ~> client.in1
        ClosedShape
      }).run()
      () => {
        val validUpgrade = upgrade.awaitResult(1.second.dilated).isInstanceOf[ValidUpgrade]
        callerReceivedCloseAttribute.future.awaitResult(1.second.dilated) shouldBe false
        validUpgrade
      }
    }

    def startJavaFlow(): () => Boolean = {
      val session = JavaHttp.get(system).webSocketClientFlow(
        JavaWebSocketRequest.create(target),
        pekko.http.javadsl.ConnectionContext.noEncryption(),
        Optional.empty[InetSocketAddress](),
        configuredSettings,
        system.log)
      val (upgrade, _) = session.asScala.joinMat(javaHandler.asScala)(Keep.both).run()
      () => scala.jdk.javaapi.FutureConverters.asScala(upgrade).awaitResult(1.second.dilated).isValid
    }

    def startJavaRequest(): () => Boolean = {
      val result = WebSocketClientCompletionCloseJavaApi.request(
        JavaHttp.get(system), JavaWebSocketRequest.create(target), javaHandler, settings, closeCode, closeReason,
        system.log, materializer)
      () => scala.jdk.javaapi.FutureConverters.asScala(result.first).awaitResult(1.second.dilated).isValid
    }

    def open(upgraded: () => Boolean): Unit = {
      expectBytes(UpgradeRequestBytes)
      messagesIn.request(1)
      send(UpgradeResponseBytes)
      upgraded() shouldBe true
    }

    def openWithManagedCompression(upgraded: () => Boolean): Unit = {
      expectBytes(ByteString(UpgradeRequestBytes.utf8String.replace(
        "Host: example.org", "Sec-WebSocket-Extensions: permessage-deflate\r\nHost: example.org")))
      messagesIn.request(1)
      send(ByteString(UpgradeResponseBytes.utf8String.replace(
        "Connection: upgrade", "Sec-WebSocket-Extensions: permessage-deflate\r\nConnection: upgrade")))
      upgraded() shouldBe true
    }

    def expectBytes(length: Int): ByteString = netOut.expectBytes(length)
    def expectBytes(bytes: ByteString): Unit = netOut.expectBytes(bytes)
    def send(bytes: ByteString): Unit = netIn.sendNext(bytes)

    def completeMessagesOut(): Unit =
      if (!messagesOutCompleted) {
        messagesOutCompleted = true
        if (usesCommands) {
          val _ = commandsOut.sendComplete()
        } else {
          val _ = messagesOut.sendComplete()
        }
      }

    def completeNetworkIn(): Unit =
      if (!networkInCompleted) {
        networkInCompleted = true
        val _ = netIn.sendComplete()
      }

    def finishTransport(): Unit = {
      completeNetworkIn()
      netOut.request(1)
      netOut.expectComplete()
    }

    def cleanUp(): Unit =
      try {
        if (!usesCoupledHandler) completeMessagesOut()
      } finally {
        try {
          if (!usesCoupledHandler) messagesIn.cancel()
        } finally {
          try completeNetworkIn()
          finally netOut.cancel()
        }
      }
  }

  abstract class EstablishedConnectionSetup extends TestSetup {
    expectWireData(UpgradeRequestBytes)
    sendWireData(UpgradeResponseBytes)
  }

  abstract class TestSetup extends WSTestSetupBase {
    protected def testSystem: ActorSystem = system
    protected def noMsgTimeout: FiniteDuration = 100.millis.dilated
    protected def clientImplementation: Flow[Message, Message, NotUsed]
    protected def requestedSubProtocol: Option[String] = None

    val random = new Random(0)
    def settings = ClientConnectionSettings(testSystem)
      .withUserAgentHeader(Some(`User-Agent`(List(ProductVersion("pekko-http", "test")))))
      .withWebsocketRandomFactory(() => random)

    def targetUri: Uri = "ws://example.org/ws"

    def clientLayer: Http.WebSocketClientLayer =
      Http(testSystem).webSocketClientLayer(
        WebSocketRequest(targetUri, subprotocol = requestedSubProtocol),
        settings = settings)

    val (netOut, netIn, response) = {
      val netOut = ByteStringSinkProbe()(testSystem)
      val netIn = TestPublisher.probe[ByteString]()(testSystem)

      val graph =
        RunnableGraph.fromGraph(GraphDSL.createGraph(clientLayer) { implicit b => client =>
          import GraphDSL.Implicits._
          Source.fromPublisher(netIn) ~> Flow[ByteString].map(SessionBytes(null, _))             ~> client.in2
          client.out1                 ~> Flow[SslTlsOutbound].collect { case SendBytes(x) => x } ~> netOut.sink
          client.out2                 ~> clientImplementation                                    ~> client.in1
          ClosedShape
        })

      val response = graph.run()(SystemMaterializer(testSystem).materializer)

      (netOut, netIn, response)
    }
    def expectBytes(length: Int): ByteString = netOut.expectBytes(length)
    def expectBytes(bytes: ByteString): Unit = netOut.expectBytes(bytes)

    def wipeDate(string: String) =
      string.fastSplit('\n').map {
        case s if s.startsWith("Date:") => "Date: XXXX\r"
        case s                          => s
      }.mkString("\n")

    def sendWireData(data: String): Unit = sendWireData(ByteString(data.stripMarginWithNewline("\r\n"), "ASCII"))
    def sendWireData(data: ByteString): Unit = netIn.sendNext(data)

    def send(bytes: ByteString): Unit = sendWireData(bytes)

    def expectWireData(s: String) =
      netOut.expectUtf8EncodedString(s.stripMarginWithNewline("\r\n"))
    def expectWireData(bs: ByteString) = netOut.expectBytes(bs)
    def expectNoWireData() = netOut.expectNoBytes(noMsgTimeout)

    def expectNetworkClose(): Unit = {
      netOut.request(1)
      netOut.expectComplete()
    }
    def expectNetworkAbort(): Unit = netOut.expectError()
    def closeNetworkInput(): Unit = netIn.sendComplete()

    def expectResponse(response: WebSocketUpgradeResponse): Unit =
      expectInvalidUpgradeResponse() shouldEqual response
    def expectInvalidUpgradeResponseCause(expected: String): Unit =
      expectInvalidUpgradeResponse().cause shouldEqual expected

    import pekko.http.impl.util._
    def expectInvalidUpgradeResponse(): InvalidUpgradeResponse =
      response.awaitResult(1.second.dilated).asInstanceOf[InvalidUpgradeResponse]
  }

  trait ClientEchoes extends TestSetup {
    override def clientImplementation: Flow[Message, Message, NotUsed] = echoServer
    def echoServer: Flow[Message, Message, NotUsed] = Flow[Message]
  }
  trait ClientProbes extends TestSetup {
    lazy val messagesOut = TestPublisher.probe[Message]()(testSystem)
    lazy val messagesIn = TestSubscriber.probe[Message]()(testSystem)

    override def clientImplementation: Flow[Message, Message, NotUsed] =
      Flow.fromSinkAndSourceMat(Sink.fromSubscriber(messagesIn), Source.fromPublisher(messagesOut))(Keep.none)
  }
}
