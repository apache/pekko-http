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

import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Predicate
import java.util.zip.Deflater
import java.util.zip.Inflater

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.http.javadsl.model.ws.{ Message => JavaMessage, TextMessage => JavaTextMessage }
import pekko.http.scaladsl.model.{ HttpHeader, HttpResponse, StatusCodes }
import pekko.http.scaladsl.model.headers.{
  Connection,
  `Sec-WebSocket-Extensions`,
  `Sec-WebSocket-Key` => HandshakeKey,
  `Sec-WebSocket-Protocol`,
  `Sec-WebSocket-Version` => HandshakeVersion,
  Upgrade,
  UpgradeProtocol,
  WebSocketExtension
}
import pekko.http.scaladsl.model.ws._
import pekko.http.scaladsl.model.AttributeKeys.webSocketUpgrade
import pekko.stream.Materializer
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source }
import pekko.stream.testkit.{ TestPublisher, Utils }
import pekko.stream.testkit.scaladsl.TestSink
import pekko.util.ByteString
import pekko.http.impl.engine.server.HttpServerTestSetupBase
import pekko.http.impl.settings.WebSocketCompressionSettingsImpl
import pekko.http.impl.settings.WebSocketSettingsImpl
import pekko.http.impl.util.PekkoSpecWithMaterializer

import scala.concurrent.{ Await, Future, Promise }
import scala.concurrent.duration._
import scala.util.Try

class WebSocketServerSpec extends PekkoSpecWithMaterializer("pekko.http.server.websocket.log-frames = on") { spec =>
  import WebSocketServerSpec._

  private val EmptyDeflateBlock = ByteString(0x00)

  // RFC 7692 section 7.2.3.2: "Hello" compressed, then "Hello" compressed again using the first message's context.
  private val CompressedHello = ByteString(0xF2, 0x48, 0xCD, 0xC9, 0xC9, 0x07, 0x00)
  private val CompressedHelloWithContext = ByteString(0xF2, 0x00, 0x11, 0x00, 0x00)

  "The server-side WebSocket integration should" should {
    "establish a websocket connection when the user requests it" should {
      "use the configured close wait when the peer delays its close response" in Utils.assertAllStagesStopped {
        new TestSetup {
          override def settings = {
            val defaults = super.settings
            defaults.withWebsocketSettings(defaults.websocketSettings.withCloseTimeout(100.millis))
          }
          val outgoing = TestPublisher.probe[Message]()
          try {
            sendWebSocketRequest("")
            val upgrade = expectRequest().attribute(webSocketUpgrade).get
            responses.sendNext(upgrade.handleMessages(
              Flow.fromSinkAndSourceMat(Sink.ignore, Source.fromPublisher(outgoing))(Keep.none)))
            expectResponseWithWipedDate(
              """HTTP/1.1 101 Switching Protocols
                |Upgrade: websocket
                |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
                |Server: pekko-http/test
                |Date: XXXX
                |Connection: upgrade
                |
                |""")
            // An idle healthy connection must not start its close wait at materialization.
            netOut.expectNoBytes(200.millis)
            outgoing.sendComplete()
            expectWSCloseFrame(Protocol.CloseCodes.Regular)
            // This comfortably allows the configured wait, but not the historical three seconds.
            netOut.within(1.second) {
              expectNetworkClose()
            }
          } finally {
            outgoing.sendComplete()
            closeNetworkInput()
            netOut.cancel()
          }
        }
      }
      "accept a mixed-case upgrade token in a Connection list" in Utils.assertAllStagesStopped {
        new TestSetup {
          try {
            sendWebSocketRequest("", connection = "keep-alive, UpGrAdE")
            val upgrade = expectRequest().attribute(webSocketUpgrade).get
            responses.sendNext(upgrade.handleMessages(Flow[Message]))

            expectResponseWithWipedDate(
              """HTTP/1.1 101 Switching Protocols
                |Upgrade: websocket
                |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
                |Server: pekko-http/test
                |Date: XXXX
                |Connection: upgrade
                |
                |""")

            val text = ByteString("hello")
            sendWSFrame(Protocol.Opcode.Text, text, fin = true, mask = true)
            expectWSFrame(Protocol.Opcode.Text, text, fin = true)

            sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
            expectWSCloseFrame(Protocol.CloseCodes.Regular)
          } finally {
            closeNetworkInput()
            responses.sendComplete()
            netOut.cancel()
          }
        }
      }
      "accept an upgrade token on a later Connection field line" in Utils.assertAllStagesStopped {
        new TestSetup {
          try {
            sendWebSocketRequest("Connection: Upgrade\r\n", connection = "keep-alive")
            val request = expectRequest()
            request.headers.collect { case connection: Connection => connection.tokens } shouldBe
            Seq(Seq("keep-alive", "Upgrade"))
            val upgrade = request.attribute(webSocketUpgrade).get
            responses.sendNext(upgrade.handleMessages(Flow[Message]))

            expectResponseWithWipedDate(
              """HTTP/1.1 101 Switching Protocols
                |Upgrade: websocket
                |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
                |Server: pekko-http/test
                |Date: XXXX
                |Connection: upgrade
                |
                |""")

            val text = ByteString("hello")
            sendWSFrame(Protocol.Opcode.Text, text, fin = true, mask = true)
            expectWSFrame(Protocol.Opcode.Text, text, fin = true)

            sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
            expectWSCloseFrame(Protocol.CloseCodes.Regular)
          } finally {
            closeNetworkInput()
            responses.sendComplete()
            netOut.cancel()
          }
        }
      }
      "when user handler instantly tries to send messages" in Utils.assertAllStagesStopped {
        new TestSetup {
          send(
            """GET /chat HTTP/1.1
              |Host: server.example.com
              |Upgrade: websocket
              |Connection: Upgrade
              |Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==
              |Origin: http://example.com
              |Sec-WebSocket-Version: 13
              |
              |""")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          upgrade.isDefined shouldBe true

          val source =
            Source(List(1, 2, 3, 4, 5)).map(num => TextMessage.Strict(s"Message $num"))
          val handler = Flow.fromSinkAndSourceMat(Sink.ignore, source)(Keep.none)
          val response = upgrade.get.handleMessages(handler)
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          expectWSFrame(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
          expectWSFrame(Protocol.Opcode.Text, ByteString("Message 2"), fin = true)
          expectWSFrame(Protocol.Opcode.Text, ByteString("Message 3"), fin = true)
          expectWSFrame(Protocol.Opcode.Text, ByteString("Message 4"), fin = true)
          expectWSFrame(Protocol.Opcode.Text, ByteString("Message 5"), fin = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          closeNetworkInput()
          expectNetworkClose()
        }
      }
      "send an ordered application Close and observe the peer status through the server message API" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          override def settings = {
            val defaults = super.settings
            // Only the peer's Close, not the fallback deadline, should finish the exchange.
            defaults.withWebsocketSettings(defaults.websocketSettings.withCloseTimeout(1.hour))
          }

          val applicationReady = Promise[Unit]()
          val peerClose = Promise[Option[WebSocketPeerClose]]()
          val factoryCalls = new AtomicInteger()

          try {
            // A Play-style adapter translates data and close commands but does not handle raw frames.
            type PlayOutput = Either[Message, (Int, String)]
            val app = Source.future(applicationReady.future)
              .mapConcat(_ => List[PlayOutput](Left(TextMessage("last")), Right((1001, "fin\u00e9"))))
              .concat(Source.maybe[PlayOutput]) // No normal application completion triggers the Close.
              .map {
                case Left(message)         => WebSocketCommand.message(message)
                case Right((code, reason)) => WebSocketCommand.close(code, reason)
              }

            sendWebSocketRequest("Sec-WebSocket-Protocol: chat\r\n")
            val upgrade = expectRequest().attribute(webSocketUpgrade).get
            val response = WebSocketUpgrade.handleCommands(
              upgrade,
              observed => {
                val _ = factoryCalls.incrementAndGet()
                val _ = peerClose.completeWith(observed)
                Flow.fromSinkAndSource[Message, WebSocketCommand](Sink.ignore, app)
              },
              subprotocol = Some("chat"),
              compressionEnabled = false)
            factoryCalls.get() shouldBe 0
            responses.sendNext(response)

            expectResponseWithWipedDate(
              """HTTP/1.1 101 Switching Protocols
                |Sec-WebSocket-Protocol: chat
                |Upgrade: websocket
                |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
                |Server: pekko-http/test
                |Date: XXXX
                |Connection: upgrade
                |
                |""")

            val _ = applicationReady.success(())
            expectBytes(ByteString(0x81, 0x04, 0x6C, 0x61, 0x73, 0x74)) // Text "last".
            expectBytes(ByteString(0x88, 0x07, 0x03, 0xE9, 0x66, 0x69, 0x6E, 0xC3, 0xA9)) // Close 1001, UTF-8.
            factoryCalls.get() shouldBe 1

            // The peer's Ping arrives after the local Close, but before its own Close.
            send(ByteString(0x89, 0x82, 0x10, 0x20, 0x30, 0x40, 0x78, 0x49)) // Masked Ping with "hi".
            expectBytes(ByteString(0x8A, 0x02, 0x68, 0x69)) // Pong with "hi".
            peerClose.future.isCompleted shouldBe false

            // Peer answers with a different status and a UTF-8 reason, without closing the transport yet.
            send(ByteString(0x88, 0x85, 0x10, 0x20, 0x30, 0x40, 0x13, 0xC8, 0x54, 0x83, 0xB9))
            val observed =
              Await.result(peerClose.future, remainingOrDefault).getOrElse(fail("Expected the peer's Close"))
            observed.code shouldBe Some(1000)
            observed.reason shouldBe "d\u00e9"
            netOut.request(1)
            expectNetworkClose()
          } finally {
            val _ = applicationReady.trySuccess(())
            closeNetworkInput()
            responses.sendComplete()
            netOut.cancel()
          }
        }
      }
      "acknowledge a peer-first Close while the server command source stays open" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          override def settings = {
            val defaults = super.settings
            defaults.withWebsocketSettings(defaults.websocketSettings.withCloseTimeout(1.hour))
          }

          val commands = TestPublisher.probe[WebSocketCommand]()
          val peerClose = Promise[Option[WebSocketPeerClose]]()
          try {
            sendWebSocketRequest("")
            val upgrade = expectRequest().attribute(webSocketUpgrade).get
            responses.sendNext(WebSocketUpgrade.handleCommands(
              upgrade,
              observed => {
                val _ = peerClose.completeWith(observed)
                Flow.fromSinkAndSource[Message, WebSocketCommand](Sink.ignore, Source.fromPublisher(commands))
              },
              subprotocol = None,
              compressionEnabled = false))
            expectResponseWithWipedDate(
              """HTTP/1.1 101 Switching Protocols
                |Upgrade: websocket
                |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
                |Server: pekko-http/test
                |Date: XXXX
                |Connection: upgrade
                |
                |""")
            commands.expectRequest() should be > 0L
            peerClose.future.isCompleted shouldBe false

            // The peer initiates Close (1000, "ok") without completing the connection input.
            send(ByteString(0x88, 0x84, 0x10, 0x20, 0x30, 0x40, 0x13, 0xC8, 0x5F, 0x2B))
            expectBytes(ByteString(0x88, 0x04, 0x03, 0xE8, 0x6F, 0x6B))
            Await.result(peerClose.future, remainingOrDefault).map(close => (close.code, close.reason)) shouldBe
            Some((Some(1000), "ok"))
            val _ = commands.expectCancellation()
            netOut.request(1)
            expectNetworkClose()
          } finally {
            closeNetworkInput()
            responses.sendComplete()
            netOut.cancel()
          }
        }
      }
      "accept Java session callback supertypes on the native server session" in Utils.assertAllStagesStopped {
        new TestSetup {
          import pekko.http.impl.util.JavaMapping.Implicits._

          val observed = Promise[java.util.Optional[pekko.http.javadsl.model.ws.WebSocketPeerClose]]()
          val compressionChecks = new AtomicInteger()
          try {
            sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")
            val upgrade = expectRequest().attribute(webSocketUpgrade).get
            val response = WebSocketSessionJavaApi.serverSessionResponse(
              upgrade,
              java.util.Collections.singletonList[JavaMessage](JavaTextMessage.create("last")),
              1001,
              "bye",
              stage => {
                val _ = observed.completeWith(scala.jdk.javaapi.FutureConverters.asScala(stage))
              },
              compressionChecks)
            responses.sendNext(response.asScala)
            expectResponseWithWipedDate(
              """HTTP/1.1 101 Switching Protocols
                |Upgrade: websocket
                |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
                |Sec-WebSocket-Extensions: permessage-deflate
                |Server: pekko-http/test
                |Date: XXXX
                |Connection: upgrade
                |
                |""")
            expectBytes(ByteString(0x81, 0x04, 0x6C, 0x61, 0x73, 0x74))
            compressionChecks.get() shouldBe 1
            expectBytes(ByteString(0x88, 0x05, 0x03, 0xE9, 0x62, 0x79, 0x65))
            send(ByteString(0x88, 0x85, 0x10, 0x20, 0x30, 0x40, 0x13, 0xC8, 0x54, 0x83, 0xB9))
            val close = Await.result(observed.future, remainingOrDefault).get()
            close.getCode.getAsInt shouldBe 1000
            close.getReason shouldBe "d\u00e9"
            netOut.request(1)
            expectNetworkClose()
          } finally {
            closeNetworkInput()
            responses.sendComplete()
            netOut.cancel()
          }
        }
      }
      "fail peerClose exceptionally when the handleCommands factory throws during materialization" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          val peerClose = Promise[Option[WebSocketPeerClose]]()
          val boom = new RuntimeException("handler factory failed")
          try {
            sendWebSocketRequest("")
            val upgrade = expectRequest().attribute(webSocketUpgrade).get
            responses.sendNext(WebSocketUpgrade.handleCommands(
              upgrade,
              observed => {
                val _ = peerClose.completeWith(observed)
                throw boom
              },
              subprotocol = None,
              compressionEnabled = false))
            expectResponseWithWipedDate(
              """HTTP/1.1 101 Switching Protocols
                |Upgrade: websocket
                |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
                |Server: pekko-http/test
                |Date: XXXX
                |Connection: upgrade
                |
                |""")
            Await.result(peerClose.future.failed, remainingOrDefault) shouldBe theSameInstanceAs(boom)
          } finally {
            closeNetworkInput()
            responses.sendComplete()
            netOut.cancel()
          }
        }
      }

      val openingHeaderCases = List(
        "with mixed-case and reordered opening header names" ->
        """GET /chat HTTP/1.1
          |sEc-WeBsOcKeT-vErSiOn: 13
          |cOnNeCtIoN: Upgrade
          |sEc-WeBsOcKeT-kEy: dGhlIHNhbXBsZSBub25jZQ==
          |hOsT: server.example.com
          |oRiGiN: http://example.com
          |uPgRaDe: websocket
          |
          |""",
        "with a mixed-case websocket protocol name in Upgrade" ->
        """GET /chat HTTP/1.1
          |Host: server.example.com
          |Upgrade: wEbSoCkEt
          |Connection: Upgrade
          |Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==
          |Origin: http://example.com
          |Sec-WebSocket-Version: 13
          |
          |""")
      for ((description, openingRequest) <- openingHeaderCases) {
        description in Utils.assertAllStagesStopped {
          new TestSetup {
            try {
              send(openingRequest)
              val upgrade = expectRequest().attribute(webSocketUpgrade).get
              responses.sendNext(upgrade.handleMessages(Flow[Message]))
              expectResponseWithWipedDate(
                """HTTP/1.1 101 Switching Protocols
                  |Upgrade: websocket
                  |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
                  |Server: pekko-http/test
                  |Date: XXXX
                  |Connection: upgrade
                  |
                  |""")

              val message = ByteString("hello")
              sendWSFrame(Protocol.Opcode.Text, message, fin = true, mask = true)
              expectWSFrame(Protocol.Opcode.Text, message, fin = true)
              sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
              expectWSCloseFrame(Protocol.CloseCodes.Regular)
            } finally {
              closeNetworkInput()
              responses.sendComplete()
              netOut.cancel()
            }
          }
        }
      }
      "for echoing user handler" in Utils.assertAllStagesStopped {
        new TestSetup {

          send(
            """GET /echo HTTP/1.1
              |Host: server.example.com
              |Upgrade: websocket
              |Connection: Upgrade
              |Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==
              |Origin: http://example.com
              |Sec-WebSocket-Version: 13
              |
              |""")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          upgrade.isDefined shouldBe true

          val response = upgrade.get.handleMessages(Flow[Message]) // simple echoing
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          sendWSFrame(Protocol.Opcode.Text, ByteString("Message 1"), fin = true, mask = true)
          expectWSFrame(Protocol.Opcode.Text, ByteString("Message 1"), fin = true)
          sendWSFrame(Protocol.Opcode.Text, ByteString("Message 2"), fin = true, mask = true)
          expectWSFrame(Protocol.Opcode.Text, ByteString("Message 2"), fin = true)
          sendWSFrame(Protocol.Opcode.Text, ByteString("Message 3"), fin = true, mask = true)
          expectWSFrame(Protocol.Opcode.Text, ByteString("Message 3"), fin = true)
          sendWSFrame(Protocol.Opcode.Text, ByteString("Message 4"), fin = true, mask = true)
          expectWSFrame(Protocol.Opcode.Text, ByteString("Message 4"), fin = true)
          sendWSFrame(Protocol.Opcode.Text, ByteString("Message 5"), fin = true, mask = true)
          expectWSFrame(Protocol.Opcode.Text, ByteString("Message 5"), fin = true)

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }
      // RFC 9110, section 7.8: 100 (Continue) has to precede 101 (Switching Protocols) for `Expect: 100-continue`.
      "with a 100 Continue response before the 101 response for a request with Expect: 100-continue" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          try {
            sendWebSocketRequest("Expect: 100-continue\r\n")
            val upgrade = expectRequest().attribute(webSocketUpgrade).get
            // nothing is sent while the application has not answered: it may still decline the upgrade
            netOut.expectNoBytes(100.millis)
            responses.sendNext(upgrade.handleMessages(Flow[Message]))

            expectResponseWithWipedDate(
              """HTTP/1.1 100 Continue
                |Server: pekko-http/test
                |Date: XXXX
                |
                |""")
            expectResponseWithWipedDate(
              """HTTP/1.1 101 Switching Protocols
                |Upgrade: websocket
                |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
                |Server: pekko-http/test
                |Date: XXXX
                |Connection: upgrade
                |
                |""")

            val text = ByteString("hello")
            sendWSFrame(Protocol.Opcode.Text, text, fin = true, mask = true)
            expectWSFrame(Protocol.Opcode.Text, text, fin = true)

            sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
            expectWSCloseFrame(Protocol.CloseCodes.Regular)
          } finally {
            closeNetworkInput()
            responses.sendComplete()
            netOut.cancel()
          }
        }
      }
      "without a 100 Continue response when the upgrade of a request with Expect: 100-continue is declined" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Expect: 100-continue\r\n")
          expectRequest().attribute(webSocketUpgrade).isDefined shouldBe true
          responses.sendNext(HttpResponse(StatusCodes.Forbidden))

          expectResponseWithWipedDate(
            """HTTP/1.1 403 Forbidden
              |Server: pekko-http/test
              |Date: XXXX
              |Content-Length: 0
              |
              |""")

          closeNetworkInput()
          expectNetworkClose()
        }
      }
      "for an absolute request target" in Utils.assertAllStagesStopped {
        new TestSetup {
          try {
            send(
              """GET http://server.example.com/echo?topic=scala HTTP/1.1
                |Host: server.example.com
                |Upgrade: websocket
                |Connection: Upgrade
                |Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==
                |Sec-WebSocket-Version: 13
                |
                |""")

            val request = expectRequest()
            request.uri.path.toString shouldBe "/echo"
            request.uri.query().get("topic") shouldBe Some("scala")
            responses.sendNext(request.attribute(webSocketUpgrade).get.handleMessages(Flow[Message]))

            expectResponseWithWipedDate(
              """HTTP/1.1 101 Switching Protocols
                |Upgrade: websocket
                |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
                |Server: pekko-http/test
                |Date: XXXX
                |Connection: upgrade
                |
                |""")

            val text = ByteString("hello")
            sendWSFrame(Protocol.Opcode.Text, text, fin = true, mask = true)
            expectWSFrame(Protocol.Opcode.Text, text, fin = true)
          } finally {
            closeNetworkInput()
            responses.sendComplete()
            netOut.cancel()
          }
        }
      }
    }
    // RFC 6455 section 4.2.1: the opening handshake is "an HTTP/1.1 or higher GET request" with a Host header field
    "not offer a WebSocket upgrade for an HTTP/1.0 request" should {
      "received by the server" in Utils.assertAllStagesStopped {
        new TestSetup {
          try {
            send(
              """GET /chat HTTP/1.0
                |Host: server.example.com
                |Upgrade: websocket
                |Connection: Upgrade
                |Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==
                |Sec-WebSocket-Version: 13
                |
                |""")

            val request = expectRequest()
            request.protocol shouldBe pekko.http.scaladsl.model.HttpProtocols.`HTTP/1.0`
            request.uri.path.toString shouldBe "/chat"
            request.attribute(webSocketUpgrade) shouldBe None
            request.headers.exists(_.isInstanceOf[WebSocketUpgrade]) shouldBe false
          } finally {
            closeNetworkInput()
            responses.sendComplete()
            netOut.cancel()
          }
        }
      }
      "when the caller reports a missing Host header" in {
        Handshake.Server.websocketUpgrade(
          List(
            Handshake.UpgradeHeader,
            Handshake.ConnectionUpgradeHeader,
            Handshake.SecWebSocketVersionHeader,
            pekko.http.scaladsl.model.headers.`Sec-WebSocket-Key`("dGhlIHNhbXBsZSBub25jZQ==")),
          hostHeaderPresent = false,
          pekko.http.scaladsl.settings.ServerSettings(system).websocketSettings,
          pekko.event.NoLogging).isDefined shouldBe false
      }
    }
    // The server closes the connection after the response to a request with the close option.
    "not offer a WebSocket upgrade for a request that asks to close the connection" should {
      for ((name, connection, extraHeader) <- Seq(
          ("in the same Connection header", "close, Upgrade", ""),
          ("in another Connection header", "Upgrade", "Connection: Close\r\n"))) name in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest(extraHeader, connection)

          val request = expectRequest()
          request.attribute(webSocketUpgrade) shouldBe None
          request.headers.exists(_.isInstanceOf[WebSocketUpgrade]) shouldBe false
          responses.sendNext(HttpResponse(entity = "no upgrade"))

          expectResponseWithWipedDate(
            """HTTP/1.1 200 OK
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: close
              |Content-Type: text/plain; charset=UTF-8
              |Content-Length: 10
              |
              |no upgrade""")
          responses.sendComplete()
          expectNetworkClose()
          closeNetworkInput()
        }
      }
    }
    "collect application subprotocol offers" should {
      for {
        useJavaApi <- Seq(false, true)
        split <- Seq(false, true)
      } {
        val dsl = if (useJavaApi) "Java" else "Scala"
        val fields = if (split) "split fields" else "one field"
        s"choose a protocol from $fields through the $dsl API" in Utils.assertAllStagesStopped {
          import scala.jdk.CollectionConverters._

          new TestSetup {
            val protocols = Seq("preferred", "alternate", "echo")
            val offered = if (split) Seq(protocols.init, protocols.takeRight(1)) else Seq(protocols)
            val headers = offered.map(`Sec-WebSocket-Protocol`(_))
            try {
              sendWebSocketRequest(headers.iterator.map(header => s"$header\r\n").mkString)
              val upgrade = expectRequest().attribute(webSocketUpgrade).get
              val requested =
                if (useJavaApi) upgrade.getRequestedProtocols().asScala.toList else upgrade.requestedProtocols
              requested shouldEqual protocols

              def choose(protocol: String) =
                if (useJavaApi) upgrade.handleMessagesWith(Flow[JavaMessage], protocol)
                else upgrade.handleMessages(Flow[Message], Some(protocol))

              intercept[IllegalArgumentException](choose("Echo"))
              responses.sendNext(choose("echo"))
              expectResponseWithWipedDate(
                """HTTP/1.1 101 Switching Protocols
                  |Sec-WebSocket-Protocol: echo
                  |Upgrade: websocket
                  |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
                  |Server: pekko-http/test
                  |Date: XXXX
                  |Connection: upgrade
                  |
                  |""")

              sendWSFrame(Protocol.Opcode.Text, ByteString("hello"), fin = true, mask = true)
              expectWSFrame(Protocol.Opcode.Text, ByteString("hello"), fin = true)
              sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
              expectWSCloseFrame(Protocol.CloseCodes.Regular)
            } finally {
              closeNetworkInput()
              responses.sendComplete()
              netOut.cancel()
            }
          }
        }
      }
    }
    "send Ping keep-alive heartbeat" should {
      "on idle websocket connection" in Utils.assertAllStagesStopped {
        new TestSetup {

          override def settings = {
            val defaults = super.settings.websocketSettings
            super.settings.withWebsocketSettings(defaults
              .withPeriodicKeepAliveMode("ping")
              .withPeriodicKeepAliveMaxIdle(100.millis))
          }

          send(
            """GET /echo HTTP/1.1
              |Host: server.example.com
              |Upgrade: websocket
              |Connection: Upgrade
              |Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==
              |Origin: http://example.com
              |Sec-WebSocket-Version: 13
              |
              |""")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)

          val handler = Flow.fromSinkAndSourceCoupled(Sink.ignore, Source.maybe[Message])

          // since the handler is not doing anything, we expect the server to start sending Ping frames transparently
          val response = upgrade.get.handleMessages(handler)
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          expectWSFrame(Protocol.Opcode.Ping, ByteString.empty, fin = true)

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }
    }
    "decline the upgrade for a malformed `Sec-WebSocket-Key`" in {
      import pekko.http.scaladsl.model.headers.`Sec-WebSocket-Key`
      def upgradeFor(key: String) =
        Handshake.Server.websocketUpgrade(
          List(
            Handshake.UpgradeHeader,
            Handshake.ConnectionUpgradeHeader,
            Handshake.SecWebSocketVersionHeader,
            `Sec-WebSocket-Key`(key)),
          hostHeaderPresent = true,
          pekko.http.scaladsl.settings.ServerSettings(system).websocketSettings,
          pekko.event.NoLogging)

      upgradeFor("dGhlIHNhbXBsZSBub25jZQ==").isDefined shouldBe true
      upgradeFor("not!base64!").isDefined shouldBe false
      upgradeFor("dGhl!HNhbXBsZSBub25jZQ==").isDefined shouldBe false
    }
    "prevent the selection of an unavailable subprotocol" in pending
    "support permessage-deflate compression" should {
      "accept canonical client window sizes and use the configured size for a valueless offer" in {
        val settings = WebSocketCompressionSettingsImpl.Disabled.copy(enabled = true, preferredClientWindowSize = 11)
        val parameter = "client_max_window_bits"
        val bareOffer = WebSocketExtension("permessage-deflate")
        PerMessageDeflate.negotiate(List(bareOffer), settings).map(_.responseExtension) shouldBe Some(bareOffer)
        for ((value, expected) <- (8 to 15).map(n => n.toString -> n.toString) :+ ("" -> "11")) {
          val offer = WebSocketExtension("permessage-deflate", Map(parameter -> value))
          PerMessageDeflate.negotiate(List(offer), settings).map(_.responseExtension.params) shouldBe
          Some(Map(parameter -> expected))
        }
      }

      "decline a non-canonical client window size and allow the next offer" in {
        val settings = WebSocketCompressionSettingsImpl.Disabled.copy(enabled = true)
        val parameter = "client_max_window_bits"
        val fallback = WebSocketExtension("permessage-deflate", Map(parameter -> "12"))
        for (value <- List("08", "09")) {
          val offer = WebSocketExtension("permessage-deflate", Map(parameter -> value))
          PerMessageDeflate.negotiate(List(offer), settings) shouldBe None
          PerMessageDeflate.negotiate(List(offer, fallback), settings).map(_.responseExtension) shouldBe Some(fallback)
        }
      }

      "negotiate permessage-deflate when requested by the client" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "negotiate permessage-deflate from repeated extension headers" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest(
            "Sec-WebSocket-Extensions: unknown-extension\r\n" +
            "Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      case class OfferCase(
          scenario: String,
          offers: String,
          selected: String,
          // permit no-context negotiation where the case is about parameters of a rejected offer not leaking, so it
          // cannot pass merely because those parameters are disabled by default
          allowNoContext: Boolean = false,
          selectedServerNoContext: Boolean = false,
          selectedClientNoContext: Boolean = false)

      for (offerCase <- List(
          OfferCase("unsupported server window", "permessage-deflate; server_max_window_bits=14, permessage-deflate",
            "permessage-deflate"),
          OfferCase("rejected client parameters",
            "permessage-deflate; client_max_window_bits=10; client_no_context_takeover; server_max_window_bits=14, permessage-deflate",
            "permessage-deflate", allowNoContext = true),
          OfferCase("rejected server parameters",
            "permessage-deflate; server_no_context_takeover; server_max_window_bits=14, permessage-deflate; client_max_window_bits=12",
            "permessage-deflate; client_max_window_bits=12", allowNoContext = true),
          OfferCase("selected no-context parameters",
            "permessage-deflate; server_max_window_bits=14, permessage-deflate; server_no_context_takeover; client_no_context_takeover",
            "permessage-deflate; server_no_context_takeover; client_no_context_takeover", allowNoContext = true,
            selectedServerNoContext = true, selectedClientNoContext = true),
          // Pekko selects the first supported offer; RFC 7692 recommends, but does not require, this preference.
          OfferCase("first supported offer",
            "permessage-deflate; client_max_window_bits=12, permessage-deflate; client_max_window_bits=10",
            "permessage-deflate; client_max_window_bits=12"))) {
        import offerCase._
        s"negotiate independent permessage-deflate offers: $scenario" in Utils.assertAllStagesStopped {
          new TestSetup {
            override def settings =
              if (allowNoContext)
                withCompression(_.copy(allowServerNoContext = true, preferredClientNoContext = true))
              else super.settings

            // The response header does not show the no-context flags that configure the compression stages, so check
            // that a rejected offer's flags do not leak into the selected one.
            val compressionSettings =
              settings.websocketSettings.asInstanceOf[WebSocketSettingsImpl].compression
            val offeredExtensions = HttpHeader.parse("Sec-WebSocket-Extensions", offers) match {
              case HttpHeader.ParsingResult.Ok(header: `Sec-WebSocket-Extensions`, Nil) => header.extensions
              case other                                                                => fail(s"Unexpected parsing result $other")
            }
            val negotiated = PerMessageDeflate.negotiate(offeredExtensions, compressionSettings).get
            negotiated.serverNoContextTakeover shouldEqual selectedServerNoContext
            negotiated.clientNoContextTakeover shouldEqual selectedClientNoContext

            sendWebSocketRequest(s"Sec-WebSocket-Extensions: $offers\r\n")

            val request = expectRequest()
            val upgrade = request.attribute(webSocketUpgrade)
            val response = upgrade.get.handleMessages(Flow[Message])
            responses.sendNext(response)

            expectResponseWithWipedDate(
              s"""HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: $selected
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

            sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
            expectWSCloseFrame(Protocol.CloseCodes.Regular)

            closeNetworkInput()
            expectNetworkClose()
          }
        }

      }

      case class InboundCase(
          description: String,
          payload: () => ByteString,
          text: String,
          alsoSplitTransport: Boolean = true)
      val inboundCases = List(
        InboundCase("single flush", () => deflatePerMessage(ByteString("compressed client message")),
          "compressed client message"),
        // RFC 7692 section 7.2.3.5: two data blocks with an empty block between them, in one message.
        InboundCase("multiple blocks in one frame",
          () => ByteString(0xF2, 0x48, 0x05, 0x00, 0x00, 0x00, 0xFF, 0xFF, 0xCA, 0xC9, 0xC9, 0x07, 0x00), "Hello"),
        // RFC 7692 section 7.2.3.3: a nonempty DEFLATE stored block, with RSV1 still set on the frame.
        InboundCase("nonempty stored block",
          () => ByteString(0x00, 0x05, 0x00, 0xFA, 0xFF, 0x48, 0x65, 0x6C, 0x6C, 0x6F, 0x00), "Hello"),
        // An independently encoded dynamic Huffman block (RFC 1951 section 3.2.7).
        InboundCase("dynamic Huffman block",
          () =>
            ByteString.fromArray(java.util.Base64.getDecoder.decode(
              "HMnRCcAwCAXAVd4EmSYLSLGNEJ8hSudv6OdxfSj0VRof1BYjrnBNGCtQJ7OkLNjQD6b4SuQwKoL/ryl1x/b2AQ==")),
          "The evening train comes into the station. The lamps shine on the platform.",
          alsoSplitTransport = false),
        // RFC 7692 section 7.2.3.4: a final DEFLATE block followed by the trailing empty-block header.
        InboundCase("final DEFLATE block",
          () => ByteString(0xF3, 0x48, 0xCD, 0xC9, 0xC9, 0x07, 0x00, 0x00), "Hello", alsoSplitTransport = false))
      for {
        inbound <- inboundCases
        twoNetworkChunks <- Seq(false, true)
        if !twoNetworkChunks || inbound.alsoSplitTransport
      } {
        // keep the original name for the original case
        val suffix =
          if (inbound.description == "single flush" && !twoNetworkChunks) ""
          else s" (${inbound.description}${if (twoNetworkChunks) ", two network chunks" else ""})"
        s"inflate inbound permessage-deflate messages before passing them to the application$suffix" in
        Utils.assertAllStagesStopped {
          new TestSetup {
            sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

            val request = expectRequest()
            val upgrade = request.attribute(webSocketUpgrade)
            val response = upgrade.get.handleMessages(Flow[Message])
            responses.sendNext(response)

            expectResponseWithWipedDate(
              """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

            // The two-chunk variant splits transport data, not WebSocket fragmentation.
            if (twoNetworkChunks)
              sendWSFrameInTwoNetworkChunks(Protocol.Opcode.Text, inbound.payload(), fin = true, mask = true,
                rsv1 = true)
            else sendWSFrame(Protocol.Opcode.Text, inbound.payload(), fin = true, mask = true, rsv1 = true)
            expectCompressedTextFrame(inbound.text)

            sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
            expectWSCloseFrame(Protocol.CloseCodes.Regular)

            closeNetworkInput()
            expectNetworkClose()
          }
        }
      }

      "inflate empty inbound permessage-deflate messages before passing them to the application" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          sendWSFrame(Protocol.Opcode.Text, EmptyDeflateBlock, fin = true, mask = true, rsv1 = true)
          expectCompressedTextFrame("")

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "pass uncompressed inbound messages through when permessage-deflate is negotiated" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          sendWSFrame(Protocol.Opcode.Text, ByteString("plain client message"), fin = true, mask = true)
          expectCompressedTextFrame("plain client message")

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      List(
        UncompressedInbound(
          "a single-frame text message",
          List(InboundFrame(Protocol.Opcode.Text, ByteString("plain client message"), fin = true)),
          echoOpcode = Some(Protocol.Opcode.Text)),
        UncompressedInbound(
          "a fragmented text message",
          List(
            InboundFrame(Protocol.Opcode.Text, ByteString("plain fragmented "), fin = false),
            InboundFrame(Protocol.Opcode.Continuation, ByteString("client message"), fin = true)),
          echoOpcode = Some(Protocol.Opcode.Text)),
        UncompressedInbound(
          "a binary message",
          List(InboundFrame(Protocol.Opcode.Binary, ByteString(0x00, 0xFF, 0x10, 0x80, 0x7F), fin = true)),
          echoOpcode = Some(Protocol.Opcode.Binary)),
        UncompressedInbound(
          "a ping",
          List(InboundFrame(Protocol.Opcode.Ping, ByteString("ping"), fin = true)),
          echoOpcode = None)).foreach { inbound =>
        s"keep the inflater context across ${inbound.description} sent uncompressed between compressed messages" in
        Utils.assertAllStagesStopped {
          new TestSetup {
            sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

            val request = expectRequest()
            val upgrade = request.attribute(webSocketUpgrade)
            // Echo strict messages so each echo is a single compressed frame; this test covers the inbound inflater.
            val response = upgrade.get.handleMessages(Flow[Message].mapAsync(1) {
              case text: TextMessage     => text.toStrict(3.seconds): Future[Message]
              case binary: BinaryMessage => binary.toStrict(3.seconds)
            })
            responses.sendNext(response)

            expectResponseWithWipedDate(
              """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

            sendWSFrame(Protocol.Opcode.Text, CompressedHello, fin = true, mask = true, rsv1 = true)
            val firstEcho = expectCompressedMessage(Protocol.Opcode.Text)

            inbound.frames.foreach { frame =>
              sendWSFrame(frame.opcode, frame.payload, fin = frame.fin, mask = true)
            }
            val middleEcho = inbound.echoOpcode match {
              case Some(opcode) =>
                val echo = expectCompressedMessage(opcode)
                withClue("echo of the uncompressed message should be compressed: ") {
                  echo should not be inbound.payload
                }
                Some(echo)
              case None =>
                expectWSFrame(Protocol.Opcode.Pong, inbound.payload, fin = true)
                None
            }

            sendWSFrame(Protocol.Opcode.Text, CompressedHelloWithContext, fin = true, mask = true, rsv1 = true)
            val lastEcho = expectCompressedMessage(Protocol.Opcode.Text)

            val echoes = (firstEcho +: middleEcho.toList) :+ lastEcho
            val expected = (ByteString("Hello") +: middleEcho.map(_ => inbound.payload).toList) :+ ByteString("Hello")
            inflatePerMessagesWithContext(echoes: _*) shouldEqual expected

            sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
            expectWSCloseFrame(Protocol.CloseCodes.Regular)

            closeNetworkInput()
            expectNetworkClose()
          }
        }
      }

      "handle fragmented compressed messages with interleaved control frames" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          val (firstPart, secondPart) =
            deflatePerMessageFrames(ByteString("fragmented compressed client message"), splitAt = 16)

          sendWSFrame(Protocol.Opcode.Text, firstPart, fin = false, mask = true, rsv1 = true)
          sendWSFrame(Protocol.Opcode.Ping, ByteString("ping"), fin = true, mask = true)
          val firstResponse = expectCompressedFrame(Protocol.Opcode.Text, fin = false, rsv1 = true)
          expectWSFrame(Protocol.Opcode.Pong, ByteString("ping"), fin = true)
          sendWSFrame(Protocol.Opcode.Continuation, secondPart, fin = true, mask = true)

          val secondResponse = expectCompressedFrame(Protocol.Opcode.Continuation, fin = false, rsv1 = false)
          val finalResponse = expectCompressedFrame(Protocol.Opcode.Continuation, fin = true, rsv1 = false)
          inflatePerMessageFrames(Seq(firstResponse, secondResponse, finalResponse)).utf8String shouldEqual
          "fragmented compressed client message"

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "not finish fragmented compressed messages at split frame data boundaries" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          val (firstFrame, secondFrame) =
            deflatePerMessageFrames(ByteString("split frame data compressed client message"), splitAt = 22)

          sendWSFrameInTwoNetworkChunks(Protocol.Opcode.Text, firstFrame, fin = false, mask = true, rsv1 = true)
          sendWSFrame(Protocol.Opcode.Continuation, secondFrame, fin = true, mask = true)

          val firstResponse = expectCompressedFrame(Protocol.Opcode.Text, fin = false, rsv1 = true)
          val secondResponse = expectCompressedFrame(Protocol.Opcode.Continuation, fin = false, rsv1 = false)
          val finalResponse = expectCompressedFrame(Protocol.Opcode.Continuation, fin = true, rsv1 = false)
          inflatePerMessageFrames(Seq(firstResponse, secondResponse, finalResponse)).utf8String shouldEqual
          "split frame data compressed client message"

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "finish fragmented compressed messages when the last fragment only completes the inflater" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          val payload =
            ByteString.fromArrayUnsafe(hexToBytes(
              "677170647a777a737574656b707a787a6f6a7561756578756f6b7868616371716c657a6d64697479766d726f6" +
              "269746c6376777464776f6f72767a726f64667278676764687775786f6762766d776d706b76697773777a7072" +
              "6a6a737279707a7078697a6c69616d7461656d646278626d786f66666e686e776a7a7461746d7a776668776b6" +
              "f6f736e73746575637a6d727a7175707a6e74627578687871767771697a71766c64626d78726d6d7675756877" +
              "62667963626b687a726d676e646263776e67797264706d6c6863626577616967706a78636a72697464756e627" +
              "977616f79736475676f76736f7178746a7a7479626c64636b6b6778637768746c62"))
          val frames = deflatePerMessageFrames(payload, compressionLevel = 9, fragmentCount = 4)
          frames.last.length shouldEqual 1
          frames.last.head shouldEqual 1

          sendWSFrame(Protocol.Opcode.Text, frames(0), fin = false, mask = true, rsv1 = true)
          sendWSFrame(Protocol.Opcode.Continuation, frames(1), fin = false, mask = true)
          sendWSFrame(Protocol.Opcode.Continuation, frames(2), fin = false, mask = true)
          sendWSFrame(Protocol.Opcode.Continuation, frames(3), fin = true, mask = true)

          val firstResponse = expectCompressedFrame(Protocol.Opcode.Text, fin = false, rsv1 = true)
          inflatePerMessageFrames(firstResponse +: expectCompressedContinuationFramesUntilFinal()) shouldEqual payload

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "deflate outbound messages sent by the application" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(
            Flow.fromSinkAndSource(Sink.ignore, Source.single(TextMessage.Strict("compressed server message"))))
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          expectCompressedTextFrame("compressed server message")
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "select compression separately for each outbound message" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val evaluated = new AtomicInteger()
          val firstMessage = "compressed first server message"
          val secondMessage = "plain"
          val thirdMessage = "compressed third server message"
          val response = upgrade.get.handleMessages(
            Flow.fromSinkAndSource(
              Sink.ignore,
              Source(List(
                TextMessage.Strict(firstMessage),
                TextMessage.Strict(secondMessage),
                TextMessage.Strict(thirdMessage)))),
            None,
            message => {
              evaluated.incrementAndGet()
              message.asInstanceOf[TextMessage.Strict].text.startsWith("compressed")
            })
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          val firstPayload = expectCompressedFrame(Protocol.Opcode.Text, fin = true, rsv1 = true)
          expectWSFrame(Protocol.Opcode.Text, ByteString(secondMessage), fin = true)
          val thirdPayload = expectCompressedFrame(Protocol.Opcode.Text, fin = true, rsv1 = true)
          inflatePerMessagesWithContext(firstPayload, thirdPayload).map(_.utf8String) shouldEqual
          Seq(firstMessage, thirdMessage)
          evaluated.get() shouldEqual 3
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "select compression separately through the Java API" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessagesWith(
            Flow.fromSinkAndSource(
              Sink.foreach[JavaMessage](_ => ()),
              Source(List[JavaMessage](
                JavaTextMessage.create("plain"),
                JavaTextMessage.create("compressed Java server message")))),
            new Predicate[JavaMessage] {
              override def test(message: JavaMessage): Boolean =
                message.asTextMessage.getStrictText.startsWith("compressed")
            })
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          expectWSFrame(Protocol.Opcode.Text, ByteString("plain"), fin = true)
          expectCompressedTextFrame("compressed Java server message")
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "not evaluate the outbound compression filter when permessage-deflate is not negotiated" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val evaluated = new AtomicInteger()
          val response = upgrade.get.handleMessages(
            Flow.fromSinkAndSource(Sink.ignore, Source.single(TextMessage.Strict("plain server message"))),
            None,
            _ => {
              evaluated.incrementAndGet()
              true
            })
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          expectWSFrame(Protocol.Opcode.Text, ByteString("plain server message"), fin = true)
          evaluated.get() shouldEqual 0
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "deflate empty outbound messages sent by the application" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(
            Flow.fromSinkAndSource(Sink.ignore, Source.single(TextMessage.Strict(""))))
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          val payload = expectCompressedFrame(Protocol.Opcode.Text, fin = true, rsv1 = true)
          payload shouldEqual EmptyDeflateBlock
          inflatePerMessage(payload) shouldEqual ByteString.empty
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "deflate streamed outbound messages without aggregating the full message" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(
            Flow.fromSinkAndSource(
              Sink.ignore,
              Source.single(TextMessage(Source(List("streamed ", "server ", "message"))))))
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          val firstResponse = expectCompressedFrame(Protocol.Opcode.Text, fin = false, rsv1 = true)
          val secondResponse = expectCompressedFrame(Protocol.Opcode.Continuation, fin = false, rsv1 = false)
          val thirdResponse = expectCompressedFrame(Protocol.Opcode.Continuation, fin = false, rsv1 = false)
          val finalResponse = expectCompressedFrame(Protocol.Opcode.Continuation, fin = true, rsv1 = false)
          inflatePerMessageFrames(Seq(firstResponse, secondResponse, thirdResponse,
            finalResponse)).utf8String shouldEqual
          "streamed server message"
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          closeNetworkInput()
          expectNetworkClose()
        }
      }

      for {
        noContext <- List(false, true)
        compressionLevel <- List(0, 6)
        splitFrames <- List(false, true)
      } {
        s"round-trip empty non-final and final fragments with no-context-takeover=$noContext, " +
        s"compression level $compressionLevel and split frame data=$splitFrames" in
        Utils.assertAllStagesStopped {
          val tracking = new TrackingCompression
          val settings = compressionSettings.copy(compressionLevel = compressionLevel)
          val payload = ByteString("Hello world, hello world, hello world!")
          val frames = List(
            FrameEvent.fullFrame(Protocol.Opcode.Text, None, ByteString.empty, fin = false),
            FrameEvent.fullFrame(Protocol.Opcode.Continuation, None, ByteString.empty, fin = false),
            FrameEvent.fullFrame(Protocol.Opcode.Continuation, None, payload, fin = false),
            FrameEvent.fullFrame(Protocol.Opcode.Continuation, None, ByteString.empty, fin = true),
            FrameEvent.fullFrame(Protocol.Opcode.Text, None, payload, fin = true))
          // streamed messages usually reach the compression stages as a FrameStart followed by FrameData
          def maybeSplit(frames: Seq[FrameStart]): Seq[FrameEvent] =
            if (splitFrames) frames.flatMap { frame =>
              if (frame.data.isEmpty) frame :: Nil
              else frame.copy(data = ByteString.empty) :: FrameData(frame.data, lastPart = true) :: Nil
            }
            else frames

          val encoded = Source(maybeSplit(frames))
            .via(PerMessageDeflate.createDeflaterFlow(noContext, settings, tracking))
            .runWith(Sink.seq)
            .futureValue
            .map(_.asInstanceOf[FrameStart])

          encoded(3).data shouldEqual EmptyDeflateBlock // RFC 7692, section 7.2.3.6
          encoded.map(_.header.rsv1) shouldEqual Seq(true, false, false, false, true)
          encoded.map(_.header.fin) shouldEqual frames.map(_.header.fin)
          encoded.map(_.header.opcode) shouldEqual frames.map(_.header.opcode)

          // check the encoded messages with an independent JDK inflater, not only with Pekko's own InflaterFlow
          val encodedMessages = Seq(encoded.take(4).map(_.data), Seq(encoded.last.data))
          val independentlyInflated =
            if (noContext) encodedMessages.map(inflatePerMessageFrames)
            else inflatePerMessageFramesWithContext(encodedMessages: _*)
          independentlyInflated shouldEqual Seq(payload, payload)

          val decoded = Source(maybeSplit(encoded).map(frame => frame: FrameEventOrError))
            .via(PerMessageDeflate.createInflaterFlow(noContext, settings, tracking))
            .runWith(Sink.seq)
            .futureValue
            .map(_.asInstanceOf[FrameStart])
          decoded.map(_.data) shouldEqual frames.map(_.data)
          tracking.awaitAllEnded()
        }
      }

      // RFC 7692 section 7.2.3.4: a sender can end the data of a message with a final DEFLATE block (BFINAL = 1)
      "inflate the data that follows a final DEFLATE block" in Utils.assertAllStagesStopped {
        val finalBlock = ByteString(0xF3, 0x48, 0xCD, 0xC9, 0xC9, 0x07, 0x00)
        val padding = ByteString(0x00)

        def messageFrame(data: ByteString) =
          FrameEvent.fullFrame(Protocol.Opcode.Text, None, data, fin = true, rsv1 = true)
        val frames = List[FrameEventOrError](
          messageFrame(finalBlock ++ padding),
          messageFrame(finalBlock ++ padding),
          messageFrame(finalBlock ++ finalBlock ++ CompressedHello),
          FrameEvent.fullFrame(Protocol.Opcode.Text, None, finalBlock, fin = false, rsv1 = true),
          FrameEvent.fullFrame(Protocol.Opcode.Continuation, None, finalBlock ++ padding, fin = true),
          // without the padding, and so with nothing left that needs the tail
          messageFrame(finalBlock),
          messageFrame(CompressedHello),
          messageFrame(CompressedHelloWithContext))

        val decoded = Source(frames)
          .via(inflaterFlow(new TrackingCompression))
          .runWith(Sink.seq)
          .futureValue
          .map(_.asInstanceOf[FrameStart].data.utf8String)
        decoded shouldEqual Seq("Hello", "Hello", "HelloHelloHello", "Hello", "Hello", "Hello", "Hello", "Hello")
      }

      // RFC 7692 section 7.2.2: with context takeover, a message can refer back to the data of the messages before it
      "inflate data that refers back to the data before a final DEFLATE block" in Utils.assertAllStagesStopped {
        val finalBlock = ByteString(0xF3, 0x48, 0xCD, 0xC9, 0xC9, 0x07, 0x00)
        val padding = ByteString(0x00)
        val windowSize = 32 * 1024

        // Repeats data that was sent almost a full window before, and wraps around the end of the window.
        val large = new Array[Byte](windowSize + 1000)
        new java.util.Random(0).nextBytes(large)
        val repeated = large.slice(2000, 3000)
        val deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true)
        val buffer = new Array[Byte](2 * windowSize)
        deflater.setInput(large)
        deflater.finish()
        val compressedLarge = ByteString.fromArray(buffer, 0, deflater.deflate(buffer))
        deflater.reset()
        deflater.setDictionary(large.takeRight(windowSize))
        deflater.setInput(repeated)
        val compressedRepeated =
          ByteString.fromArray(buffer, 0, deflater.deflate(buffer, 0, buffer.length, Deflater.SYNC_FLUSH)).dropRight(4)
        deflater.end()
        compressedRepeated.length should be < 50

        val frames = List(
          finalBlock ++ padding,
          CompressedHelloWithContext,
          finalBlock ++ CompressedHelloWithContext,
          compressedLarge ++ padding,
          compressedRepeated)
          .map(FrameEvent.fullFrame(Protocol.Opcode.Binary, None, _, fin = true, rsv1 = true))

        val decoded = Source[FrameEventOrError](frames)
          .via(inflaterFlow(new TrackingCompression))
          .runWith(Sink.seq)
          .futureValue
          .map(_.asInstanceOf[FrameStart].data)
        decoded shouldEqual Seq(ByteString("Hello"), ByteString("Hello"), ByteString("HelloHello"),
          ByteString(large), ByteString(repeated))
      }

      "inflate an empty final fragment after a fragment that already ended with a sync flush" in
      Utils.assertAllStagesStopped {
        // as sent by peers that do not add the empty block header to an empty final fragment
        val first = ByteString("Hello world, hello world, hello world!")
        val second = ByteString("Next message using the shared compression context")
        val deflater = new Deflater(6, true)
        val (flushedFragment, nextMessage) =
          try (deflateFrame(deflater, first, removeTail = false), deflateFrame(deflater, second, removeTail = true))
          finally deflater.end()
        val frames = List[FrameEventOrError](
          FrameEvent.fullFrame(Protocol.Opcode.Text, None, flushedFragment, fin = false, rsv1 = true),
          FrameEvent.fullFrame(Protocol.Opcode.Continuation, None, ByteString.empty, fin = true),
          FrameEvent.fullFrame(Protocol.Opcode.Text, None, nextMessage, fin = true, rsv1 = true))

        val decoded = Source(frames)
          .via(inflaterFlow(new TrackingCompression))
          .runWith(Sink.seq)
          .futureValue
          .map(_.asInstanceOf[FrameStart].data)
        decoded shouldEqual Seq(first, ByteString.empty, second)
      }

      "append the tail to an empty final fragment when the previous fragment did not end with a sync flush" in
      Utils.assertAllStagesStopped {
        // a compressed message may be split anywhere, so the final fragment can be empty once the tail is removed
        val first = ByteString("Hello world, hello world, hello world!")
        val second = ByteString("Next message using the shared compression context")
        val messages = deflatePerMessagesWithContext(first, second)
        val (firstMessage, nextMessage) = (messages.head, messages(1))
        val frames = List[FrameEventOrError](
          FrameEvent.fullFrame(Protocol.Opcode.Text, None, firstMessage, fin = false, rsv1 = true),
          FrameEvent.fullFrame(Protocol.Opcode.Continuation, None, ByteString.empty, fin = true),
          FrameEvent.fullFrame(Protocol.Opcode.Text, None, nextMessage, fin = true, rsv1 = true))

        val decoded = Source(frames)
          .via(inflaterFlow(new TrackingCompression))
          .runWith(Sink.seq)
          .futureValue
          .map(_.asInstanceOf[FrameStart].data)
        decoded shouldEqual Seq(first, ByteString.empty, second)
      }

      "release compression resources after normal completion" in Utils.assertAllStagesStopped {
        val tracking = new TrackingCompression

        Source.empty[FrameEventOrError].via(inflaterFlow(tracking)).runWith(Sink.ignore).futureValue
        Source.empty[FrameEvent].via(deflaterFlow(tracking)).runWith(Sink.ignore).futureValue

        tracking.awaitAllEnded()
      }

      "release compression resources after upstream failure" in Utils.assertAllStagesStopped {
        val tracking = new TrackingCompression
        val failure = new RuntimeException("test failure")

        Source.failed[FrameEventOrError](failure)
          .via(inflaterFlow(tracking))
          .runWith(Sink.ignore)
          .failed
          .futureValue shouldEqual failure
        Source.failed[FrameEvent](failure)
          .via(deflaterFlow(tracking))
          .runWith(Sink.ignore)
          .failed
          .futureValue shouldEqual failure

        tracking.awaitAllEnded()
      }

      "release compression resources after downstream cancellation" in Utils.assertAllStagesStopped {
        val tracking = new TrackingCompression
        val inflaterProbe =
          Source.maybe[FrameEventOrError].via(inflaterFlow(tracking)).runWith(TestSink[FrameEventOrError]())
        val deflaterProbe = Source.maybe[FrameEvent].via(deflaterFlow(tracking)).runWith(TestSink[FrameEvent]())

        inflaterProbe.cancel()
        deflaterProbe.cancel()

        tracking.awaitAllEnded()
      }

      "release compression resources after protocol errors" in Utils.assertAllStagesStopped {
        val tracking = new TrackingCompression
        val invalidInbound =
          FrameEvent.fullFrame(
            Protocol.Opcode.Text,
            None,
            ByteString(0xFF, 0xFF, 0xFF),
            fin = true,
            rsv1 = true)
        val invalidOutbound =
          FrameEvent.fullFrame(Protocol.Opcode.Text, None, ByteString("reserved"), fin = true, rsv1 = true)

        Source.single[FrameEventOrError](invalidInbound)
          .via(inflaterFlow(tracking))
          .runWith(Sink.ignore)
          .failed
          .futureValue shouldBe a[ProtocolException]
        Source.single[FrameEvent](invalidOutbound)
          .via(deflaterFlow(tracking))
          .runWith(Sink.ignore)
          .failed
          .futureValue shouldBe a[ProtocolException]

        tracking.awaitAllEnded()
      }

      "release compression resources with incomplete compression state" in Utils.assertAllStagesStopped {
        val tracking = new TrackingCompression
        val payload = ByteString("unfinished compressed message")
        val (firstCompressedFragment, _) = deflatePerMessageFrames(payload, splitAt = 12)
        val incompleteInboundMessage =
          FrameEvent.fullFrame(
            Protocol.Opcode.Text,
            None,
            firstCompressedFragment,
            fin = false,
            rsv1 = true)
        val incompleteInboundFrame =
          FrameStart(
            FrameHeader(
              Protocol.Opcode.Text,
              None,
              length = firstCompressedFragment.length + 1,
              fin = true,
              rsv1 = true),
            firstCompressedFragment)
        val incompleteOutboundMessage =
          FrameEvent.fullFrame(Protocol.Opcode.Text, None, payload, fin = false)
        val incompleteOutboundFrame =
          FrameStart(
            FrameHeader(Protocol.Opcode.Text, None, length = payload.length + 1, fin = true),
            payload)

        Source(List[FrameEventOrError](incompleteInboundMessage))
          .via(inflaterFlow(tracking))
          .runWith(Sink.ignore)
          .futureValue
        Source(List[FrameEventOrError](incompleteInboundFrame))
          .via(inflaterFlow(tracking))
          .runWith(Sink.ignore)
          .failed
          .futureValue shouldBe a[ProtocolException]
        Source(List[FrameEvent](incompleteOutboundMessage))
          .via(deflaterFlow(tracking))
          .runWith(Sink.ignore)
          .futureValue
        Source(List[FrameEvent](incompleteOutboundFrame))
          .via(deflaterFlow(tracking))
          .runWith(Sink.ignore)
          .futureValue

        tracking.awaitAllEnded()
      }

      "keep one uncompressed selection across a streamed outbound message" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val evaluated = new AtomicInteger()
          val response = upgrade.get.handleMessages(
            Flow.fromSinkAndSource(
              Sink.ignore,
              Source.single(TextMessage(Source(List("streamed ", "plain ", "message"))))),
            None,
            _ => {
              evaluated.incrementAndGet()
              false
            })
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          expectWSFrame(Protocol.Opcode.Text, ByteString("streamed "), fin = false)
          expectWSFrame(Protocol.Opcode.Continuation, ByteString("plain "), fin = false)
          expectWSFrame(Protocol.Opcode.Continuation, ByteString("message"), fin = false)
          expectWSFrame(Protocol.Opcode.Continuation, ByteString.empty, fin = true)
          evaluated.get() shouldEqual 1
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "fail a compressed message that inflates beyond max-allocation before its frame is complete" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          // 1 MiB of zeros, four times the default max-allocation of 256k, in about 1 kB of compressed data
          val compressed = deflatePerMessage(ByteString(new Array[Byte](1024 * 1024)))
          // The frame announces more data than is sent, so it is never complete: the limit has to be applied to
          // the data as it arrives, not once the whole frame has been received.
          val maskValue = 0x12345678
          send(
            WSTestUtils.frameHeader(Protocol.Opcode.Binary, compressed.length + 1024, fin = true,
              Some(maskValue), rsv1 = true) ++ WSTestUtils.maskedBytes(compressed, maskValue)._1)
          expectWSCloseFrame(Protocol.CloseCodes.ProtocolError)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "fail invalid compressed messages with a protocol error" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          sendWSFrame(Protocol.Opcode.Text, ByteString(0xFF, 0xFF, 0xFF), fin = true, mask = true, rsv1 = true)
          expectWSCloseFrame(Protocol.CloseCodes.ProtocolError)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      for (fin <- Seq(true, false))
        s"fail when the connection is closed in the middle of the first compressed frame of a message (fin=$fin)" in
        Utils.assertAllStagesStopped {
          new TestSetup {
            sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

            val request = expectRequest()
            val upgrade = request.attribute(webSocketUpgrade)
            val response = upgrade.get.handleMessages(Flow[Message])
            responses.sendNext(response)

            expectResponseWithWipedDate(
              """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

            val mask = 0x01020304
            send(WSTestUtils.frameHeader(Protocol.Opcode.Text, CompressedHello.length, fin = fin, mask = Some(mask),
              rsv1 = true) ++ WSTestUtils.maskedBytes(CompressedHello.take(3), mask)._1)
            closeNetworkInput()
            expectWSCloseFrame(Protocol.CloseCodes.ProtocolError)
            expectNetworkClose()
          }
        }

      "fail non-continuation frames during fragmented compressed messages with a protocol error" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          val (firstPart, _) = deflatePerMessageFrames(ByteString("fragmented compressed client message"), splitAt = 16)

          sendWSFrame(Protocol.Opcode.Text, firstPart, fin = false, mask = true, rsv1 = true)
          sendWSFrame(Protocol.Opcode.Text, ByteString("not a continuation"), fin = true, mask = true)
          expectCompressedFrame(Protocol.Opcode.Text, fin = false, rsv1 = true)
          expectWSCloseFrame(Protocol.CloseCodes.ProtocolError)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "not negotiate permessage-deflate when websocket compression is disabled" in Utils.assertAllStagesStopped {
        new TestSetup {
          override def settings =
            withCompression(_.copy(enabled = false))

          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "not negotiate permessage-deflate when compression is disabled for the accepted WebSocket" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(
            Flow.fromSinkAndSource(Sink.ignore, Source.single(TextMessage.Strict("plain server message"))),
            None,
            compressionEnabled = false)
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          expectWSFrame(Protocol.Opcode.Text, ByteString("plain server message"), fin = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "negotiate configured permessage-deflate parameters" in Utils.assertAllStagesStopped {
        new TestSetup {
          override def settings =
            withCompression(_.copy(
              preferredClientWindowSize = 11,
              allowServerNoContext = true,
              preferredClientNoContext = true))

          sendWebSocketRequest(
            "Sec-WebSocket-Extensions: permessage-deflate; client_max_window_bits; server_max_window_bits=15; " +
            "client_no_context_takeover; server_no_context_takeover\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate; client_max_window_bits=11; server_max_window_bits=15; client_no_context_takeover; server_no_context_takeover
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "negotiate explicit client_max_window_bits values" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate; client_max_window_bits=12\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate; client_max_window_bits=12
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "not negotiate invalid client_max_window_bits values" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate; client_max_window_bits=7\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "keep permessage-deflate when the client no-context hint is ignored" in {
        val settings = WebSocketCompressionSettingsImpl.Disabled.copy(enabled = true)
        val offer = WebSocketExtension("permessage-deflate", Map("client_no_context_takeover" -> ""))
        val negotiated =
          PerMessageDeflate.negotiate(List(offer), settings).getOrElse(fail("expected permessage-deflate negotiation"))

        negotiated.responseExtension shouldBe WebSocketExtension("permessage-deflate")
        negotiated.clientNoContextTakeover shouldBe false
      }

      "not negotiate client_no_context_takeover when it was not requested by the client" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          override def settings =
            withCompression(_.copy(preferredClientNoContext = true))

          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "not negotiate permessage-deflate when server_no_context_takeover is not allowed" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate; server_no_context_takeover\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "reset the server compressor when server_no_context_takeover is negotiated" in Utils.assertAllStagesStopped {
        new TestSetup {
          override def settings =
            withCompression(_.copy(allowServerNoContext = true))

          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate; server_no_context_takeover\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val message = "same server message same server message same server message"
          val response = upgrade.get.handleMessages(
            Flow.fromSinkAndSource(
              Sink.ignore,
              Source(List(TextMessage.Strict(message), TextMessage.Strict(message)))))
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate; server_no_context_takeover
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          val firstPayload = expectCompressedFrame(Protocol.Opcode.Text, fin = true, rsv1 = true)
          val secondPayload = expectCompressedFrame(Protocol.Opcode.Text, fin = true, rsv1 = true)
          firstPayload shouldEqual deflatePerMessage(ByteString(message))
          secondPayload shouldEqual firstPayload
          inflatePerMessage(firstPayload).utf8String shouldEqual message
          inflatePerMessage(secondPayload).utf8String shouldEqual message
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "keep client context when only server_no_context_takeover is negotiated" in Utils.assertAllStagesStopped {
        new TestSetup {
          override def settings =
            withCompression(_.copy(allowServerNoContext = true))

          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate; server_no_context_takeover\r\n")

          val request = expectRequest()
          responses.sendNext(request.attribute(webSocketUpgrade).get.handleMessages(Flow[Message]))

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate; server_no_context_takeover
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          // The second client message needs the first message's history. Each server reply must decode on its own.
          for (payload <- List(CompressedHello, CompressedHelloWithContext)) {
            sendWSFrame(Protocol.Opcode.Text, payload, fin = true, mask = true, rsv1 = true)
            inflatePerMessage(expectCompressedMessage(Protocol.Opcode.Text)).utf8String shouldEqual "Hello"
          }

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "reset the server decompressor when client_no_context_takeover is negotiated" in Utils.assertAllStagesStopped {
        new TestSetup {
          override def settings =
            withCompression(_.copy(preferredClientNoContext = true))

          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate; client_no_context_takeover\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate; client_no_context_takeover
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          val Seq(firstPayload, secondPayload) = deflatePerMessagesWithContext(
            ByteString("same client message same client message same client message"),
            ByteString("same client message same client message same client message"))

          sendWSFrame(Protocol.Opcode.Text, firstPayload, fin = true, mask = true, rsv1 = true)
          expectCompressedTextFrame("same client message same client message same client message")
          sendWSFrame(Protocol.Opcode.Text, secondPayload, fin = true, mask = true, rsv1 = true)
          expectWSCloseFrame(Protocol.CloseCodes.ProtocolError)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "not compress server control frames" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.asInstanceOf[UpgradeToWebSocketLowLevel].handleFrames(
            Flow.fromSinkAndSource(
              Sink.ignore,
              Source.single(FrameEvent.fullFrame(Protocol.Opcode.Ping, None, ByteString("server ping"), fin = true))))
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          expectWSFrame(Protocol.Opcode.Ping, ByteString("server ping"), fin = true)
          netOut.expectComplete()

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          closeNetworkInput()
        }
      }

      "fail low-level outbound data frames with reserved bits when compression is negotiated" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.asInstanceOf[UpgradeToWebSocketLowLevel].handleFrames(
            Flow.fromSinkAndSource(
              Sink.ignore,
              Source.single(FrameEvent.fullFrame(
                Protocol.Opcode.Text,
                None,
                ByteString("already compressed"),
                fin = true,
                rsv1 = true))))
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          netOut.expectError()

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          closeNetworkInput()
        }
      }

      "fail low-level outbound continuation frames with reserved bits when compression is negotiated" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.asInstanceOf[UpgradeToWebSocketLowLevel].handleFrames(
            Flow.fromSinkAndSource(
              Sink.ignore,
              Source(List(
                FrameEvent.fullFrame(Protocol.Opcode.Text, None, ByteString("fragmented "), fin = false),
                FrameEvent.fullFrame(
                  Protocol.Opcode.Continuation,
                  None,
                  ByteString("message"),
                  fin = true,
                  rsv1 = true)))))
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          expectCompressedFrame(Protocol.Opcode.Text, fin = false, rsv1 = true)
          netOut.expectError()

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          closeNetworkInput()
        }
      }

      "not negotiate unsupported server_max_window_bits values" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate; server_max_window_bits=14\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "fail compressed messages exceeding max-allocation" in Utils.assertAllStagesStopped {
        new TestSetup {
          override def settings =
            withCompression(_.copy(maxAllocation = 4))

          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message])
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          sendWSFrame(Protocol.Opcode.Text, deflatePerMessage(ByteString("too large")), fin = true, mask = true,
            rsv1 = true)
          expectWSCloseFrame(Protocol.CloseCodes.ProtocolError)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      "fail fragmented compressed messages exceeding max-allocation cumulatively" in Utils.assertAllStagesStopped {
        new TestSetup {
          override def settings =
            withCompression(_.copy(maxAllocation = 4))

          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.handleMessages(Flow[Message].mapConcat(_ => Nil: List[Message]))
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          val (firstFrame, secondFrame) = deflatePerMessageFrames(ByteString("too large"), splitAt = 4)

          sendWSFrame(Protocol.Opcode.Text, firstFrame, fin = false, mask = true, rsv1 = true)
          sendWSFrame(Protocol.Opcode.Continuation, secondFrame, fin = true, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.ProtocolError)

          closeNetworkInput()
          expectNetworkClose()
        }
      }

      for (noContextTakeover <- List(false, true); emptyFirst <- List(false, true)) {
        s"support low-level server compression with empty non-final fragments (emptyFirst=$emptyFirst, noContextTakeover=$noContextTakeover)" in
        Utils.assertAllStagesStopped {
          new TestSetup {
            override def settings =
              if (noContextTakeover) withCompression(_.copy(allowServerNoContext = true))
              else super.settings

            val extension =
              if (noContextTakeover) "permessage-deflate; server_no_context_takeover" else "permessage-deflate"
            sendWebSocketRequest(s"Sec-WebSocket-Extensions: $extension\r\n")

            val request = expectRequest()
            val upgrade = request.attribute(webSocketUpgrade)
            val firstFragment = if (emptyFirst) ByteString.empty else ByteString("first ")
            val lastFragment = ByteString("fragment")
            val fragmentedMessage = firstFragment ++ lastFragment
            // Repeat the fragmented message so that, with context takeover, it is compressed using
            // back-references into the previous message.
            val followingMessage = fragmentedMessage
            val response = upgrade.get.asInstanceOf[UpgradeToWebSocketLowLevel].handleFrames(
              Flow.fromSinkAndSource(
                Sink.ignore,
                Source(List(
                  FrameEvent.fullFrame(Protocol.Opcode.Text, None, firstFragment, fin = false),
                  FrameEvent.fullFrame(Protocol.Opcode.Continuation, None, ByteString.empty, fin = false),
                  FrameEvent.fullFrame(Protocol.Opcode.Ping, None, ByteString("ping"), fin = true),
                  FrameEvent.fullFrame(Protocol.Opcode.Continuation, None, lastFragment, fin = true),
                  FrameEvent.fullFrame(Protocol.Opcode.Text, None, followingMessage, fin = true)))),
              None,
              compressionEnabled = true,
              shouldCompress = _ => true)
            responses.sendNext(response)

            expectResponseWithWipedDate(
              s"""HTTP/1.1 101 Switching Protocols
                 |Upgrade: websocket
                 |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
                 |Sec-WebSocket-Extensions: $extension
                 |Server: pekko-http/test
                 |Date: XXXX
                 |Connection: upgrade
                 |
                 |""")

            // RFC 7692 does not require one wire frame per input fragment, so don't pin how the empty
            // fragment is framed; only require the Ping to be passed through and the message to decode.
            val (messageFrames, controlFrames) = expectCompressedFragmentedMessage(Protocol.Opcode.Text)
            controlFrames shouldEqual Seq(Protocol.Opcode.Ping.code -> ByteString("ping"))
            val messagePayload = messageFrames.reduce(_ ++ _)
            val followingPayload = expectCompressedFrame(Protocol.Opcode.Text, fin = true, rsv1 = true)
            if (noContextTakeover) {
              inflatePerMessage(messagePayload) shouldEqual fragmentedMessage
              inflatePerMessage(followingPayload) shouldEqual followingMessage
            } else {
              inflatePerMessagesWithContext(messagePayload, followingPayload) shouldEqual
              Seq(fragmentedMessage, followingMessage)
              withClue("the following message should depend on the compression context of the previous message: ") {
                Try(inflatePerMessage(followingPayload)).toOption should not contain followingMessage
              }
            }
            netOut.expectComplete()

            sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
            closeNetworkInput()
          }
        }
      }

      for (emptyFirst <- List(false, true)) {
        s"decompress inbound messages with empty non-final fragments and interleaved control frames (emptyFirst=$emptyFirst)" in
        Utils.assertAllStagesStopped {
          new TestSetup {
            sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

            val request = expectRequest()
            val upgrade = request.attribute(webSocketUpgrade)
            // Echo strict messages so the echo is a single compressed frame; this test covers the inbound inflater.
            val response = upgrade.get.handleMessages(Flow[Message].mapAsync(1) {
              case text: TextMessage     => text.toStrict(3.seconds): Future[Message]
              case binary: BinaryMessage => binary.toStrict(3.seconds)
            })
            responses.sendNext(response)

            expectResponseWithWipedDate(
              """HTTP/1.1 101 Switching Protocols
                |Upgrade: websocket
                |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
                |Sec-WebSocket-Extensions: permessage-deflate
                |Server: pekko-http/test
                |Date: XXXX
                |Connection: upgrade
                |
                |""")

            val message = "client message with empty non-final fragments"
            val (firstFragment, lastFragment) =
              if (emptyFirst) (ByteString.empty, deflatePerMessage(ByteString(message)))
              else deflatePerMessageFrames(ByteString(message), splitAt = 16)

            sendWSFrame(Protocol.Opcode.Text, firstFragment, fin = false, mask = true, rsv1 = true)
            sendWSFrame(Protocol.Opcode.Continuation, ByteString.empty, fin = false, mask = true)
            sendWSFrame(Protocol.Opcode.Ping, ByteString("ping"), fin = true, mask = true)
            expectWSFrame(Protocol.Opcode.Pong, ByteString("ping"), fin = true)
            sendWSFrame(Protocol.Opcode.Continuation, lastFragment, fin = true, mask = true)
            expectCompressedTextFrame(message)

            sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
            expectWSCloseFrame(Protocol.CloseCodes.Regular)

            closeNetworkInput()
            expectNetworkClose()
          }
        }
      }

      "select compression separately for low-level outbound messages" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val evaluated = new AtomicInteger()
          val firstMessage = ByteString("compressed first low-level message")
          val secondMessage = ByteString("plain")
          val thirdMessage = ByteString("compressed third low-level message")
          val response = upgrade.get.asInstanceOf[UpgradeToWebSocketLowLevel].handleFrames(
            Flow.fromSinkAndSource(
              Sink.ignore,
              Source(List(
                FrameEvent.fullFrame(Protocol.Opcode.Text, None, firstMessage, fin = true),
                FrameEvent.fullFrame(Protocol.Opcode.Text, None, secondMessage, fin = true),
                FrameEvent.fullFrame(Protocol.Opcode.Text, None, thirdMessage, fin = true)))),
            None,
            compressionEnabled = true,
            shouldCompress = start => {
              evaluated.incrementAndGet()
              start.data.utf8String.startsWith("compressed")
            })
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          val firstPayload = expectCompressedFrame(Protocol.Opcode.Text, fin = true, rsv1 = true)
          expectWSFrame(Protocol.Opcode.Text, secondMessage, fin = true)
          val thirdPayload = expectCompressedFrame(Protocol.Opcode.Text, fin = true, rsv1 = true)
          inflatePerMessagesWithContext(firstPayload, thirdPayload) shouldEqual Seq(firstMessage, thirdMessage)
          evaluated.get() shouldEqual 3
          netOut.expectComplete()

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          closeNetworkInput()
        }
      }

      "retain a low-level compression decision across continuation and control frames" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val evaluated = new AtomicInteger()
          val response = upgrade.get.asInstanceOf[UpgradeToWebSocketLowLevel].handleFrames(
            Flow.fromSinkAndSource(
              Sink.ignore,
              Source(List(
                FrameEvent.fullFrame(Protocol.Opcode.Text, None, ByteString("plain "), fin = false),
                FrameEvent.fullFrame(Protocol.Opcode.Ping, None, ByteString("ping"), fin = true),
                FrameEvent.fullFrame(Protocol.Opcode.Continuation, None, ByteString("message"), fin = true)))),
            None,
            compressionEnabled = true,
            shouldCompress = _ => {
              evaluated.incrementAndGet()
              false
            })
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          expectWSFrame(Protocol.Opcode.Text, ByteString("plain "), fin = false)
          expectWSFrame(Protocol.Opcode.Ping, ByteString("ping"), fin = true)
          expectWSFrame(Protocol.Opcode.Continuation, ByteString("message"), fin = true)
          evaluated.get() shouldEqual 1
          netOut.expectComplete()

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          closeNetworkInput()
        }
      }

      "pass every frame-data event through for an uncompressed low-level message" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val evaluated = new AtomicInteger()
          val message = ByteString("plain split frame data")
          val (firstPart, secondPart) = message.splitAt(8)
          val response = upgrade.get.asInstanceOf[UpgradeToWebSocketLowLevel].handleFrames(
            Flow.fromSinkAndSource(
              Sink.ignore,
              Source(List(
                FrameStart(FrameHeader(Protocol.Opcode.Text, None, message.length, fin = true), firstPart),
                FrameData(secondPart, lastPart = true)))),
            None,
            compressionEnabled = true,
            shouldCompress = _ => {
              evaluated.incrementAndGet()
              false
            })
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          expectWSFrame(Protocol.Opcode.Text, message, fin = true)
          evaluated.get() shouldEqual 1
          netOut.expectComplete()

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          closeNetworkInput()
        }
      }

      "apply compression to low-level frame handlers" in Utils.assertAllStagesStopped {
        new TestSetup {
          sendWebSocketRequest("Sec-WebSocket-Extensions: permessage-deflate\r\n")

          val request = expectRequest()
          val upgrade = request.attribute(webSocketUpgrade)
          val response = upgrade.get.asInstanceOf[UpgradeToWebSocketLowLevel].handleFrames(Flow[FrameEvent].map {
            case start @ FrameStart(header, data) =>
              start.copy(header = header.copy(mask = None), data = FrameEventParser.mask(data, header.mask))
            case other => other
          })
          responses.sendNext(response)

          expectResponseWithWipedDate(
            """HTTP/1.1 101 Switching Protocols
              |Upgrade: websocket
              |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
              |Sec-WebSocket-Extensions: permessage-deflate
              |Server: pekko-http/test
              |Date: XXXX
              |Connection: upgrade
              |
              |""")

          sendWSFrame(Protocol.Opcode.Text, deflatePerMessage(ByteString("compressed low-level message")), fin = true,
            mask = true, rsv1 = true)
          expectCompressedTextFrame("compressed low-level message")

          sendWSCloseFrame(Protocol.CloseCodes.Regular, mask = true)
          expectWSCloseFrame(Protocol.CloseCodes.Regular)

          closeNetworkInput()
          expectNetworkClose()
        }
      }
    }

    "reject invalid WebSocket handshakes" should {
      import Handshake.{ ConnectionUpgradeHeader, SecWebSocketVersionHeader, UpgradeHeader }
      val keyHeader = HandshakeKey("dGhlIHNhbXBsZSBub25jZQ==")

      def upgraded(headers: HttpHeader*): Boolean =
        Handshake.Server.websocketUpgrade(
          headers.toList,
          hostHeaderPresent = true,
          pekko.http.scaladsl.settings.ServerSettings(system).websocketSettings,
          pekko.event.NoLogging).isDefined

      "accept the required headers in any order (control)" in {
        upgraded(UpgradeHeader, ConnectionUpgradeHeader, SecWebSocketVersionHeader, keyHeader) shouldBe true
        upgraded(keyHeader, SecWebSocketVersionHeader, ConnectionUpgradeHeader, UpgradeHeader) shouldBe true
        // repeated required headers do not invalidate a complete handshake
        upgraded(UpgradeHeader, UpgradeHeader, ConnectionUpgradeHeader, ConnectionUpgradeHeader,
          SecWebSocketVersionHeader, SecWebSocketVersionHeader, keyHeader) shouldBe true
      }
      "missing `Upgrade: websocket` header" in {
        upgraded(ConnectionUpgradeHeader, SecWebSocketVersionHeader, keyHeader) shouldBe false
        upgraded(Upgrade(List(UpgradeProtocol("h2c"))), ConnectionUpgradeHeader, SecWebSocketVersionHeader,
          keyHeader) shouldBe false
      }
      "missing `Connection: upgrade` header" in {
        upgraded(UpgradeHeader, SecWebSocketVersionHeader, keyHeader) shouldBe false
        upgraded(UpgradeHeader, Connection(List("keep-alive")), SecWebSocketVersionHeader, keyHeader) shouldBe false
      }
      "missing `Sec-WebSocket-Key header" in {
        upgraded(UpgradeHeader, ConnectionUpgradeHeader, SecWebSocketVersionHeader) shouldBe false
      }
      "`Sec-WebSocket-Key` with wrong amount of base64 encoded data" in {
        // 14 and 17 bytes
        upgraded(UpgradeHeader, ConnectionUpgradeHeader, SecWebSocketVersionHeader,
          HandshakeKey("dGhlIHNhbXBsZSBub24=")) shouldBe false
        upgraded(UpgradeHeader, ConnectionUpgradeHeader, SecWebSocketVersionHeader,
          HandshakeKey("dGhlIHNhbXBsZSBub25jZTE=")) shouldBe false
      }
      "missing `Sec-WebSocket-Version` header" in {
        upgraded(UpgradeHeader, ConnectionUpgradeHeader, keyHeader) shouldBe false
      }
      "unsupported `Sec-WebSocket-Version`" in {
        upgraded(UpgradeHeader, ConnectionUpgradeHeader, HandshakeVersion(Seq(12)), keyHeader) shouldBe false
      }

      // A repeated required header must not stand in for a missing one (RFC 6455 section 4.2.1).
      "missing `Upgrade: websocket` header with another required header repeated" in {
        upgraded(SecWebSocketVersionHeader, SecWebSocketVersionHeader, ConnectionUpgradeHeader, keyHeader) shouldBe
        false
        upgraded(ConnectionUpgradeHeader, ConnectionUpgradeHeader, SecWebSocketVersionHeader, keyHeader) shouldBe false
      }
      "missing `Connection: upgrade` header with another required header repeated" in {
        upgraded(UpgradeHeader, UpgradeHeader, SecWebSocketVersionHeader, keyHeader) shouldBe false
        upgraded(UpgradeHeader, SecWebSocketVersionHeader, SecWebSocketVersionHeader, keyHeader) shouldBe false
      }
      "missing `Sec-WebSocket-Version` header with another required header repeated" in {
        upgraded(UpgradeHeader, UpgradeHeader, ConnectionUpgradeHeader, keyHeader) shouldBe false
        upgraded(UpgradeHeader, ConnectionUpgradeHeader, ConnectionUpgradeHeader, keyHeader) shouldBe false
      }
      "two required headers missing with the third one sent three times" in {
        upgraded(UpgradeHeader, UpgradeHeader, UpgradeHeader, keyHeader) shouldBe false
        upgraded(ConnectionUpgradeHeader, ConnectionUpgradeHeader, ConnectionUpgradeHeader, keyHeader) shouldBe false
        upgraded(SecWebSocketVersionHeader, SecWebSocketVersionHeader, SecWebSocketVersionHeader,
          keyHeader) shouldBe false
      }
      "a request received with two `Upgrade` field lines and no `Sec-WebSocket-Version`" in
      Utils.assertAllStagesStopped {
        new TestSetup {
          send(
            """GET /chat HTTP/1.1
              |Host: server.example.com
              |Upgrade: websocket
              |Upgrade: websocket
              |Connection: Upgrade
              |Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==
              |
              |""")
          try {
            val request = expectRequest()
            request.headers.count(_.is("upgrade")) shouldBe 2
            request.attribute(webSocketUpgrade) shouldBe None
          } finally {
            closeNetworkInput()
            responses.sendComplete()
            netOut.cancel()
          }
        }
      }
    }
  }

  class TestSetup extends HttpServerTestSetupBase with WSTestSetupBase {
    implicit def system: ActorSystem = spec.system
    implicit def materializer: Materializer = spec.materializer

    protected def withCompression(
        f: WebSocketCompressionSettingsImpl => WebSocketCompressionSettingsImpl) = {
      val defaults = super.settings
      val websocketSettings = defaults.websocketSettings.asInstanceOf[WebSocketSettingsImpl]
      defaults.withWebsocketSettings(websocketSettings.copy(compression = f(websocketSettings.compression)))
    }

    def expectBytes(length: Int): ByteString = netOut.expectBytes(length)
    def expectBytes(bytes: ByteString): Unit = netOut.expectBytes(bytes)

    def sendWebSocketRequest(extraHeader: String, connection: String = "Upgrade"): Unit =
      send(
        s"""GET /chat HTTP/1.1
           |Host: server.example.com
           |Upgrade: websocket
           |Connection: $connection
           |Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==
           |Origin: http://example.com
           |Sec-WebSocket-Version: 13
           |$extraHeader
           |""".stripMargin)

    def sendWSFrameInTwoNetworkChunks(
        opcode: Protocol.Opcode,
        data: ByteString,
        fin: Boolean,
        mask: Boolean = false,
        rsv1: Boolean = false): Unit = {
      val maskValue = if (mask) Some(0x12345678) else None
      val payload = maskValue match {
        case Some(value) => WSTestUtils.maskedBytes(data, value)._1
        case None        => data
      }
      val header = WSTestUtils.frameHeader(opcode, data.length, fin, maskValue, rsv1 = rsv1)
      val splitAt = math.max(1, payload.length / 2)
      send(header ++ payload.take(splitAt))
      send(payload.drop(splitAt))
    }

    def expectCompressedTextFrame(message: String): Unit = {
      val payload = expectCompressedFrame(Protocol.Opcode.Text, fin = true, rsv1 = true)
      payload should not be ByteString(message)
      inflatePerMessage(payload).utf8String shouldEqual message
    }

    def expectCompressedFrame(opcode: Protocol.Opcode, fin: Boolean, rsv1: Boolean): ByteString = {
      val (actualFin, payload) = expectServerFrame(opcode, rsv1)
      withClue(s"FIN bit of $opcode frame: ") { actualFin shouldEqual fin }
      payload
    }

    /** Reads one complete server message (first frame plus any continuations) and returns its payload. */
    def expectCompressedMessage(opcode: Protocol.Opcode): ByteString = {
      val (fin, payload) = expectServerFrame(opcode, rsv1 = true)
      if (fin) payload else (payload +: expectCompressedContinuationFramesUntilFinal()).reduce(_ ++ _)
    }

    def expectCompressedContinuationFramesUntilFinal(): Seq[ByteString] = {
      def read(acc: Vector[ByteString]): Vector[ByteString] = {
        val (fin, payload) = expectServerFrame(Protocol.Opcode.Continuation, rsv1 = false)
        val next = acc :+ payload
        if (fin) next else read(next)
      }

      read(Vector.empty)
    }

    /**
     * Reads one compressed data message, which may be split across any number of frames with control frames
     * interleaved, and returns the payloads of its data frames and the (opcode, payload) of each control frame.
     */
    def expectCompressedFragmentedMessage(opcode: Protocol.Opcode): (Seq[ByteString], Seq[(Int, ByteString)]) = {
      def read(
          data: Vector[ByteString], control: Vector[(Int, ByteString)]): (Seq[ByteString], Seq[(Int, ByteString)]) = {
        val frame = readServerFrame()
        if ((frame.opcode & 0x08) != 0) {
          withClue(s"RSV1 bit of control frame ${frame.opcode}: ") { frame.rsv1 shouldEqual false }
          read(data, control :+ (frame.opcode -> frame.payload))
        } else {
          val (expectedOpcode, expectedRsv1) =
            if (data.isEmpty) (opcode, true) else (Protocol.Opcode.Continuation, false)
          withClue("data frame opcode: ") { frame.opcode shouldEqual expectedOpcode.code }
          withClue(s"RSV1 bit of $expectedOpcode frame: ") { frame.rsv1 shouldEqual expectedRsv1 }
          val nextData = data :+ frame.payload
          if (frame.fin) (nextData, control) else read(nextData, control)
        }
      }

      read(Vector.empty, Vector.empty)
    }

    /** Reads one unmasked server frame with a short payload and returns its FIN bit and payload. */
    private def expectServerFrame(opcode: Protocol.Opcode, rsv1: Boolean): (Boolean, ByteString) = {
      val frame = readServerFrame()
      if (frame.opcode == Protocol.Opcode.Close.code && opcode != Protocol.Opcode.Close) {
        val closeData = frame.payload
        val closeCode =
          if (closeData.length >= 2) (((closeData(0) & 0xFF) << 8) | (closeData(1) & 0xFF)).toString else "none"
        fail(s"expected a $opcode frame but the server sent Close (code $closeCode), " +
          "for example because it failed to process the previous inbound frame")
      }
      withClue("frame opcode: ") { frame.opcode shouldEqual opcode.code }
      withClue(s"RSV1 bit of $opcode frame: ") { frame.rsv1 shouldEqual rsv1 }
      (frame.fin, frame.payload)
    }

    /** Reads one unmasked server frame with a short payload. */
    private def readServerFrame(): ServerFrame = {
      val header = expectBytes(2)
      withClue("MASK bit of server frame: ") { (header(1) & Protocol.MASK_MASK) shouldEqual 0 }
      ServerFrame(
        opcode = header(0) & Protocol.OP_MASK,
        fin = (header(0) & Protocol.FIN_MASK) != 0,
        rsv1 = (header(0) & Protocol.RSV1_MASK) != 0,
        payload = expectBytes(header(1) & 0x7F))
    }
  }

  private def deflatePerMessage(data: ByteString): ByteString = {
    val deflater = new Deflater(6, true)
    try {
      deflater.setInput(data.toArray)
      val output = new ByteArrayOutputStream()
      val buffer = new Array[Byte](256)
      var count = deflater.deflate(buffer, 0, buffer.length, Deflater.SYNC_FLUSH)
      while (count > 0) {
        output.write(buffer, 0, count)
        count = deflater.deflate(buffer, 0, buffer.length, Deflater.SYNC_FLUSH)
      }
      val compressed = ByteString.fromArray(output.toByteArray)
      compressed.dropRight(4)
    } finally {
      deflater.end()
    }
  }

  private def deflatePerMessageFrames(data: ByteString, splitAt: Int): (ByteString, ByteString) = {
    val deflater = new Deflater(6, true)
    try {
      val (first, second) = data.splitAt(splitAt)
      (deflateFrame(deflater, first, removeTail = false), deflateFrame(deflater, second, removeTail = true))
    } finally {
      deflater.end()
    }
  }

  private def deflatePerMessageFrames(
      data: ByteString,
      compressionLevel: Int,
      fragmentCount: Int): Seq[ByteString] = {
    val compressed = deflatePerMessage(data, compressionLevel)
    val fragmentLength = compressed.length / (fragmentCount - 1)
    (0 until fragmentCount).map { index =>
      val offset = index * fragmentLength
      val length = if (index == fragmentCount - 1) compressed.length - offset else fragmentLength
      compressed.slice(offset, offset + length)
    }
  }

  private def deflatePerMessagesWithContext(messages: ByteString*): Seq[ByteString] = {
    val deflater = new Deflater(6, true)
    try messages.map(message => deflateFrame(deflater, message, removeTail = true))
    finally {
      deflater.end()
    }
  }

  private def deflatePerMessage(data: ByteString, compressionLevel: Int): ByteString = {
    val deflater = new Deflater(compressionLevel, true)
    try deflateFrame(deflater, data, removeTail = true)
    finally {
      deflater.end()
    }
  }

  private def deflateFrame(deflater: Deflater, data: ByteString, removeTail: Boolean): ByteString = {
    deflater.setInput(data.toArray)
    val output = new ByteArrayOutputStream()
    val buffer = new Array[Byte](256)
    var count = deflater.deflate(buffer, 0, buffer.length, Deflater.SYNC_FLUSH)
    while (count > 0) {
      output.write(buffer, 0, count)
      count = deflater.deflate(buffer, 0, buffer.length, Deflater.SYNC_FLUSH)
    }
    val compressed = ByteString.fromArray(output.toByteArray)
    if (removeTail) compressed.dropRight(4) else compressed
  }

  private def hexToBytes(hex: String): Array[Byte] =
    hex.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray

  private def inflatePerMessageFrames(frames: Seq[ByteString]): ByteString = {
    val inflater = new Inflater(true)
    try {
      frames.zipWithIndex.foldLeft(ByteString.empty) {
        case (inflated, (frame, index)) =>
          val data =
            if (index == frames.length - 1) frame ++ ByteString(0x00, 0x00, 0xFF.toByte, 0xFF.toByte) else frame
          inflated ++ inflateFrame(inflater, data)
      }
    } finally {
      inflater.end()
    }
  }

  private def inflatePerMessageFramesWithContext(messages: Seq[ByteString]*): Seq[ByteString] = {
    val inflater = new Inflater(true)
    try messages.map { frames =>
        val inflatedInit = frames.init.map(inflateFrame(inflater, _)).foldLeft(ByteString.empty)(_ ++ _)
        inflatedInit ++ inflateFrame(inflater, frames.last ++ ByteString(0x00, 0x00, 0xFF.toByte, 0xFF.toByte))
      }
    finally {
      inflater.end()
    }
  }

  private def inflatePerMessagesWithContext(messages: ByteString*): Seq[ByteString] = {
    val inflater = new Inflater(true)
    try messages.map(message => inflateFrame(inflater, message ++ ByteString(0x00, 0x00, 0xFF.toByte, 0xFF.toByte)))
    finally {
      inflater.end()
    }
  }

  private def inflateFrame(inflater: Inflater, data: ByteString): ByteString = {
    inflater.setInput(data.toArray)
    val output = new ByteArrayOutputStream()
    val buffer = new Array[Byte](256)
    var count = inflater.inflate(buffer)
    while (count > 0) {
      output.write(buffer, 0, count)
      count = inflater.inflate(buffer)
    }
    ByteString.fromArray(output.toByteArray)
  }

  private def inflatePerMessage(data: ByteString): ByteString = {
    val inflater = new Inflater(true)
    try {
      inflater.setInput((data ++ ByteString(0x00, 0x00, 0xFF.toByte, 0xFF.toByte)).toArray)
      val output = new ByteArrayOutputStream()
      val buffer = new Array[Byte](256)
      var count = inflater.inflate(buffer)
      while (count > 0) {
        output.write(buffer, 0, count)
        count = inflater.inflate(buffer)
      }
      ByteString.fromArray(output.toByteArray)
    } finally {
      inflater.end()
    }
  }

  private val compressionSettings = WebSocketCompressionSettingsImpl.Disabled.copy(enabled = true)

  private def inflaterFlow(compressionFactory: PerMessageDeflate.CompressionFactory) =
    PerMessageDeflate.createInflaterFlow(
      noContextTakeover = false,
      compressionSettings,
      compressionFactory)

  private def deflaterFlow(compressionFactory: PerMessageDeflate.CompressionFactory) =
    PerMessageDeflate.createDeflaterFlow(
      noContextTakeover = false,
      compressionSettings,
      compressionFactory)

  private final class TrackingCompression extends PerMessageDeflate.CompressionFactory {
    private val inflaterCreated = new AtomicInteger
    private val deflaterCreated = new AtomicInteger
    private val inflaterEnded = new AtomicInteger
    private val deflaterEnded = new AtomicInteger
    private val inflaterEndLatch = new CountDownLatch(1)
    private val deflaterEndLatch = new CountDownLatch(1)

    override def newInflater(): Inflater = {
      inflaterCreated.incrementAndGet()
      new Inflater(true) {
        override def end(): Unit = {
          inflaterEnded.incrementAndGet()
          inflaterEndLatch.countDown()
          super.end()
        }
      }
    }

    override def newDeflater(level: Int): Deflater = {
      deflaterCreated.incrementAndGet()
      new Deflater(level, true) {
        override def end(): Unit = {
          deflaterEnded.incrementAndGet()
          deflaterEndLatch.countDown()
          super.end()
        }
      }
    }

    def awaitAllEnded(): Unit = {
      inflaterCreated.get() should be > 0
      deflaterCreated.get() should be > 0
      inflaterEndLatch.await(3.seconds.toMillis, TimeUnit.MILLISECONDS) shouldEqual true
      deflaterEndLatch.await(3.seconds.toMillis, TimeUnit.MILLISECONDS) shouldEqual true
      inflaterEnded.get() shouldEqual inflaterCreated.get()
      deflaterEnded.get() shouldEqual deflaterCreated.get()
    }
  }
}

object WebSocketServerSpec {
  final case class InboundFrame(opcode: Protocol.Opcode, payload: ByteString, fin: Boolean)

  /** One frame read from the server, with `opcode` as its raw code so unexpected opcodes can be reported. */
  final case class ServerFrame(opcode: Int, fin: Boolean, rsv1: Boolean, payload: ByteString)

  /**
   * An inbound message sent without RSV1 although permessage-deflate is negotiated.
   * `echoOpcode` is the opcode of the compressed echo, or `None` for control frames answered directly.
   */
  final case class UncompressedInbound(
      description: String,
      frames: List[InboundFrame],
      echoOpcode: Option[Protocol.Opcode]) {
    def payload: ByteString = frames.map(_.payload).reduce(_ ++ _)
  }
}
