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

package org.apache.pekko.http.scaladsl.server.directives

import java.io.BufferedInputStream
import java.net.Socket
import java.nio.charset.StandardCharsets.US_ASCII
import java.security.SecureRandom
import java.util.Base64
import java.util.function.Predicate

import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.Using

import org.apache.pekko
import pekko.http.impl.engine.server.InternalCustomHeader
import pekko.http.impl.engine.ws.Protocol.Opcode
import pekko.http.impl.engine.ws.WSTestUtils
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.AttributeKeys.webSocketUpgrade
import pekko.http.scaladsl.model.{ HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.model.headers.{
  HttpOrigin,
  HttpOriginRange,
  Origin,
  `Sec-WebSocket-Protocol`,
  Upgrade,
  UpgradeProtocol
}
import pekko.http.scaladsl.model.ws._
import pekko.http.scaladsl.server.{
  ExpectedWebSocketRequestRejection,
  Route,
  RoutingSpec,
  UnsupportedWebSocketSubprotocolRejection
}
import pekko.http.scaladsl.testkit.WSProbe
import pekko.stream.{ FlowShape, Graph, OverflowStrategy }
import pekko.stream.scaladsl.{ Flow, Sink, Source }
import pekko.testkit._
import pekko.util.ByteString

class WebSocketDirectivesSpec extends RoutingSpec {
  "the handleWebSocketMessages directive" should {
    import pekko.http.scaladsl.model.headers.`Sec-WebSocket-Version`

    "handle websocket requests" in {
      val wsClient = WSProbe()

      WS("http://localhost/", wsClient.flow) ~> websocketRoute ~>
      check {
        isWebSocketUpgrade shouldEqual true
        wsClient.sendMessage("Peter")
        wsClient.expectMessage("Hello Peter!")

        wsClient.sendMessage(BinaryMessage(ByteString("abcdef")))
        // wsClient.expectNoMessage() // will be checked implicitly by next expectation

        wsClient.sendMessage("John")
        wsClient.expectMessage("Hello John!")

        wsClient.sendCompletion()
        wsClient.expectCompletion()
      }
    }
    "allow a configured same-origin WebSocket upgrade" in {
      val origin = HttpOrigin("https://example.com")
      val wsClient = WSProbe()
      val route = checkSameOrigin(HttpOriginRange(origin)) {
        handleWebSocketMessages(echo)
      }

      WS("https://example.com/echo", wsClient.flow).addHeader(Origin(origin)) ~> route ~> check {
        status shouldEqual StatusCodes.SwitchingProtocols
        isWebSocketUpgrade shouldEqual true
        wsClient.sendMessage("hello")
        wsClient.expectMessage("hello")
        wsClient.sendCompletion()
        wsClient.expectCompletion()
      }
    }

    "pass the outbound compression selector to the WebSocket upgrade" in {
      var selectedSubprotocol = Option.empty[Option[String]]
      var compressionDecision = Option.empty[Boolean]
      val request = recordingWebSocketRequest() { (subprotocol, shouldCompress) =>
        selectedSubprotocol = Some(subprotocol)
        compressionDecision = Some(shouldCompress(TextMessage("compress")))
      }

      request ~> handleWebSocketMessages(Flow[Message],
        {
          case TextMessage.Strict("compress") => true
          case _                              => false
        }) ~> check {
        isWebSocketUpgrade shouldEqual true
      }

      selectedSubprotocol shouldEqual Some(None)
      compressionDecision shouldEqual Some(true)
    }
    "pass the Java outbound compression predicate and selected subprotocol to the WebSocket upgrade" in {
      var selectedSubprotocol = Option.empty[Option[String]]
      var compressionDecision = Option.empty[Boolean]
      val request = recordingWebSocketRequest("echo") { (subprotocol, shouldCompress) =>
        selectedSubprotocol = Some(subprotocol)
        compressionDecision = Some(shouldCompress(TextMessage("compress")))
      }
      val shouldCompress = new Predicate[pekko.http.javadsl.model.ws.Message] {
        override def test(message: pekko.http.javadsl.model.ws.Message): Boolean = message.isText
      }
      val javaRoute = pekko.http.javadsl.server.Directives.handleWebSocketMessagesForProtocol(
        Flow[pekko.http.javadsl.model.ws.Message].asJava,
        "echo",
        shouldCompress)

      request ~> javaRoute.asScala ~> check {
        isWebSocketUpgrade shouldEqual true
        header[`Sec-WebSocket-Protocol`].get.protocols shouldEqual Seq("echo")
      }

      selectedSubprotocol shouldEqual Some(Some("echo"))
      compressionDecision shouldEqual Some(true)
    }
    "prefer the first matching route over the client's subprotocol order" in {
      val wsClient = WSProbe()

      WS("http://localhost/", wsClient.flow, List("other", "greeter", "echo")) ~> websocketMultipleProtocolRoute ~>
      check {
        expectWebSocketUpgradeWithProtocol { protocol =>
          protocol shouldEqual "echo"

          wsClient.sendMessage("Peter")
          wsClient.expectMessage("Peter")

          wsClient.sendMessage(BinaryMessage(ByteString("abcdef")))
          wsClient.expectMessage(ByteString("abcdef"))

          wsClient.sendMessage("John")
          wsClient.expectMessage("John")

          wsClient.sendCompletion()
          wsClient.expectCompletion()
        }
      }
    }
    for (withCompressionSelector <- Seq(false, true)) {
      def protocolRoute(handler: Flow[Message, Message, Any], protocol: String): Route =
        if (withCompressionSelector)
          handleWebSocketMessagesForProtocol(handler, protocol, _ => true)
        else
          handleWebSocketMessagesForProtocol(handler, protocol)

      s"reject a case-distinct subprotocol (compression selector: $withCompressionSelector)" in {
        WS("http://localhost/", Flow[Message], List("Chat")) ~> protocolRoute(echo, "chat") ~> check {
          rejection shouldEqual UnsupportedWebSocketSubprotocolRejection("chat")
        }
      }

      s"fall back to an exact subprotocol match (compression selector: $withCompressionSelector)" in {
        val wsClient = WSProbe()
        val route = protocolRoute(greeter, "chat") ~ protocolRoute(echo, "Chat")

        WS("http://localhost/", wsClient.flow, List("Chat")) ~> route ~> check {
          expectWebSocketUpgradeWithProtocol { protocol =>
            protocol shouldEqual "Chat"
            wsClient.sendMessage("Peter")
            wsClient.expectMessage("Peter")
            wsClient.sendCompletion()
            wsClient.expectCompletion()
          }
        }
      }
    }
    "select the case-exact WebSocket subprotocol from a later offer field over TCP" in {
      val route = handleWebSocketMessagesForProtocol(greeter, "chat") ~
        handleWebSocketMessagesForProtocol(echo, "Chat")
      checkTcpSubprotocol(route, "Sec-WebSocket-Protocol: diagnostics\r\nsEc-WebSocket-Protocol: Chat\r\n", "Chat")
    }

    "prefer the first matching route when both subprotocols are offered over TCP" in {
      // Both protocols match; the application chooses the order of its routes.
      checkTcpSubprotocol(websocketMultipleProtocolRoute, "Sec-WebSocket-Protocol: greeter, echo\r\n", "echo")
    }

    def checkTcpSubprotocol(route: Route, offers: String, selectedProtocol: String): Unit = {
      val host = "127.0.0.1"
      val timeout = 5.seconds.dilated
      val binding = Await.result(Http().newServerAt(host, 0).bind(Route.toFunction(route)), timeout)
      try {
        Using.resource(new Socket) { socket =>
          socket.connect(binding.localAddress, timeout.toMillis.toInt)
          socket.setSoTimeout(timeout.toMillis.toInt)
          val in = new BufferedInputStream(socket.getInputStream)
          val out = socket.getOutputStream
          val random = new SecureRandom
          val nonce = new Array[Byte](16)
          random.nextBytes(nonce)
          val key = Base64.getEncoder.encodeToString(nonce)
          val authority = s"$host:" + binding.localAddress.getPort

          // RFC 6455 section 11.3.4 allows multiple request fields but at most one response field.
          val request = s"GET / HTTP/1.1\r\nHost: $authority\r\n" +
            s"Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $key\r\n" +
            s"Sec-WebSocket-Version: 13\r\n$offers\r\n"
          out.write(request.getBytes(US_ASCII))

          val response = new StringBuilder
          val endOfHeaders = "\r\n\r\n"
          while (response.length < 4096 && !response.endsWith(endOfHeaders)) {
            val byte = in.read()
            withClue("reading the opening response: ") { byte should be >= 0 }
            response.append(byte.toChar)
          }
          response.endsWith(endOfHeaders) shouldBe true
          val lines = response.result().linesIterator
          lines.next() should startWith("HTTP/1.1 101 ")
          val protocols = lines.flatMap { line =>
            val (name, value) = line.span(_ != ':')
            Option.when(name.equalsIgnoreCase("Sec-WebSocket-Protocol"))(value.drop(1).trim)
          }.toList
          protocols shouldBe List(selectedProtocol)

          def sendMasked(opcode: Opcode, payload: ByteString): Unit = {
            val mask = random.nextInt()
            val header = WSTestUtils.frameHeader(opcode, payload.length.toLong, fin = true, mask = Some(mask))
            out.write((header ++ WSTestUtils.maskedBytes(payload, mask)._1).toArray)
          }

          sendMasked(Opcode.Text, ByteString("Peter"))
          // The greeter route would prefix the message instead of echoing it unchanged.
          val reply = ByteString(0x81, 0x05) ++ ByteString("Peter")
          ByteString(in.readNBytes(reply.length)) shouldBe reply

          sendMasked(Opcode.Close, ByteString(0x03, 0xE8))
          ByteString(in.readNBytes(4)) shouldBe ByteString(0x88, 0x02, 0x03, 0xE8)
        }
      } finally Await.result(binding.terminate(1.second.dilated), timeout)
    }

    "reject websocket requests if no subprotocol matches" in {
      WS("http://localhost/", Flow[Message], List("other")) ~> websocketMultipleProtocolRoute ~> check {
        rejections.collect {
          case UnsupportedWebSocketSubprotocolRejection(p) => p
        }.toSet shouldEqual Set("greeter", "echo")
      }

      WS("http://localhost/", Flow[Message], List("other")) ~> Route.seal(websocketMultipleProtocolRoute) ~> check {
        status shouldEqual StatusCodes.BadRequest
        responseAs[String] shouldEqual
        "None of the websocket subprotocols offered in the request are supported. Supported are 'echo','greeter'."
        header[`Sec-WebSocket-Protocol`].get.protocols.toSet shouldEqual Set("greeter", "echo")
      }
    }
    "fall back to a WebSocket route without a subprotocol when none match" in {
      val wsClient = WSProbe()
      val route = websocketMultipleProtocolRoute ~ websocketRoute

      WS("http://localhost/", wsClient.flow, List("other")) ~> route ~> check {
        isWebSocketUpgrade shouldEqual true
        header[`Sec-WebSocket-Protocol`] shouldBe empty

        wsClient.sendMessage("Peter")
        wsClient.expectMessage("Hello Peter!")
        wsClient.sendCompletion()
        wsClient.expectCompletion()
      }
    }
    "reject non-websocket requests" in {
      Get("http://localhost/") ~> websocketRoute ~> check {
        rejection shouldEqual ExpectedWebSocketRequestRejection
      }

      Get("http://localhost/") ~> Route.seal(websocketRoute) ~> check {
        status shouldEqual StatusCodes.BadRequest
        responseAs[String] shouldEqual "Expected WebSocket Upgrade request"
        header[`Sec-WebSocket-Version`] shouldEqual None
      }
    }
    "advertise the supported version when an ordinary WebSocket offer uses an unsupported version" in {
      unsupportedVersionRequest ~> Route.seal(websocketRoute) ~> check {
        status shouldEqual StatusCodes.BadRequest
        responseAs[String] shouldEqual "Expected WebSocket Upgrade request"
        header[`Sec-WebSocket-Version`].map(_.versions) shouldEqual Some(Seq(13))
      }
    }
    "advertise the supported version when websocket is in a later Upgrade field" in {
      val request = unsupportedVersionRequest
      val firstUpgrade = Upgrade(UpgradeProtocol("IRC") :: Nil)
      request.withHeaders(firstUpgrade +: request.headers) ~> Route.seal(websocketRoute) ~> check {
        status shouldEqual StatusCodes.BadRequest
        header[`Sec-WebSocket-Version`].map(_.versions) shouldEqual Some(Seq(13))
      }
    }
    "let a sibling HTTP route handle an unsupported WebSocket version offer" in {
      val route = websocketRoute ~ complete("ordinary HTTP response")
      unsupportedVersionRequest ~> Route.seal(route) ~> check {
        status shouldEqual StatusCodes.OK
        responseAs[String] shouldEqual "ordinary HTTP response"
        header[`Sec-WebSocket-Version`] shouldEqual None
      }
    }
    "let a custom rejection handler respond to an unsupported WebSocket version offer" in {
      import pekko.http.scaladsl.server.RejectionHandler

      val handler = RejectionHandler.newBuilder().handle {
        case ExpectedWebSocketRequestRejection => complete((StatusCodes.BadRequest, "custom WebSocket response"))
      }.result()
      unsupportedVersionRequest ~> handleRejections(handler)(websocketRoute) ~> check {
        status shouldEqual StatusCodes.BadRequest
        responseAs[String] shouldEqual "custom WebSocket response"
        header[`Sec-WebSocket-Version`] shouldEqual None
      }
    }
  }

  private def unsupportedVersionRequest: HttpRequest = {
    import pekko.http.impl.engine.ws.Handshake
    import pekko.http.scaladsl.model.headers.{ `Sec-WebSocket-Key`, `Sec-WebSocket-Version`, Host }

    Get("http://localhost/").withHeaders(List(
      Host("localhost"),
      Handshake.UpgradeHeader,
      Handshake.ConnectionUpgradeHeader,
      `Sec-WebSocket-Key`(new Array[Byte](16)),
      `Sec-WebSocket-Version`(Seq(8))))
  }

  def websocketRoute = handleWebSocketMessages(greeter)
  def websocketMultipleProtocolRoute =
    handleWebSocketMessagesForProtocol(echo, "echo") ~
    handleWebSocketMessagesForProtocol(greeter, "greeter")

  def greeter: Flow[Message, Message, Any] =
    Flow[Message].mapConcat {
      case tm: TextMessage   => TextMessage(Source.single("Hello ") ++ tm.textStream ++ Source.single("!")) :: Nil
      case bm: BinaryMessage => // ignore binary messages
        bm.dataStream.runWith(Sink.ignore)
        Nil
    }

  def echo: Flow[Message, Message, Any] =
    Flow[Message]
      .buffer(1, OverflowStrategy.backpressure) // needed because a noop flow hasn't any buffer that would start processing

  private def recordingWebSocketRequest(offeredProtocols: String*)(
      onHandle: (Option[String], Message => Boolean) => Unit): HttpRequest = {
    val upgrade =
      new InternalCustomHeader("UpgradeToWebSocketTestHeader") with WebSocketUpgrade {
        override def requestedProtocols: Seq[String] = offeredProtocols.toList

        override def handleMessages(
            handlerFlow: Graph[FlowShape[Message, Message], Any],
            subprotocol: Option[String]): HttpResponse =
          throw new AssertionError("The selective-compression overload was not called")

        override def handleMessages(
            handlerFlow: Graph[FlowShape[Message, Message], Any],
            subprotocol: Option[String],
            shouldCompress: Message => Boolean): HttpResponse = {
          onHandle(subprotocol, shouldCompress)
          HttpResponse(
            StatusCodes.SwitchingProtocols,
            headers =
              Upgrade(UpgradeProtocol("websocket") :: Nil) ::
              subprotocol.map(protocol => `Sec-WebSocket-Protocol`(protocol :: Nil)).toList)
        }
      }

    HttpRequest()
      .addAttribute(webSocketUpgrade, upgrade)
      .addHeader(upgrade)
  }
}
