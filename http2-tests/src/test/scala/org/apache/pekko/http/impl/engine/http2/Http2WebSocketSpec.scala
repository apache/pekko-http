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

import scala.concurrent.Future
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.engine.http2.Http2Protocol.{ ErrorCode, Flags, FrameType }
import pekko.http.impl.engine.server.ServerTerminator
import pekko.http.impl.engine.ws.{ Protocol, WSTestUtils }
import pekko.http.impl.engine.ws.Protocol.Opcode
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.http2.PeerClosedStreamException
import pekko.http.scaladsl.model.ws._
import pekko.http.scaladsl.server.Directives._
import pekko.http.scaladsl.server.Route
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.{ ActorAttributes, Attributes, StreamSubscriptionTimeoutTerminationMode }
import pekko.stream.scaladsl.{ BidiFlow, Flow, Sink, Source }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.testkit._
import pekko.util.ByteString

/** Server-side WebSockets over HTTP/2, RFC 8441 */
class Http2WebSocketSpec extends Http2SpecWithMaterializer("""
    pekko.http.server.http2 {
      accept-websockets = on
      log-frames = on
      # the same as the initial windows, so that short messages don't lead to WINDOW_UPDATE frames
      incoming-connection-level-buffer-size = 65535
      incoming-stream-level-buffer-size = 65535
    }
  """) {
  override def failOnSevereMessages: Boolean = true

  "The HTTP/2 server" when {
    "WebSockets are not accepted" should {
      val disabled = ServerSettings("pekko.http.server.http2.accept-websockets = off").withServerHeader(None)

      "send the same SETTINGS as before" in new TestSetupWithoutHandshake with RequestResponseProbes {
        override def settings: ServerSettings = disabled

        network.sendBytes(Http2Protocol.ClientConnectionPreface)
        // SETTINGS_MAX_CONCURRENT_STREAMS = 256 and SETTINGS_MAX_HEADER_LIST_SIZE = 64k
        network.expectFrame(FrameType.SETTINGS, Flags.NO_FLAGS, 0, ByteString(0, 3, 0, 0, 1, 0, 0, 6, 0, 1, 0, 0))
      }

      "close the connection because of the ':protocol' pseudo-header".inAssertAllStagesStopped(new WebSocketSetup {
        override def settings: ServerSettings = disabled

        user.requestIn.request(1)
        sendWebSocketRequest(1)
        network.expectGOAWAY()._2 shouldBe ErrorCode.PROTOCOL_ERROR
      })
    }

    "WebSockets are accepted" should {
      "announce the extended CONNECT method in the initial SETTINGS" in
      new TestSetupWithoutHandshake
        with RequestResponseProbes {
        network.sendBytes(Http2Protocol.ClientConnectionPreface)
        // the settings from above and SETTINGS_ENABLE_CONNECT_PROTOCOL = 1
        network.expectFrame(FrameType.SETTINGS, Flags.NO_FLAGS, 0,
          ByteString(0, 3, 0, 0, 1, 0, 0, 6, 0, 1, 0, 0, 0, 8, 0, 0, 0, 1))
      }

      "refuse an extended CONNECT request for another protocol on its stream".inAssertAllStagesStopped(
        new WebSocketSetup {
          user.requestIn.request(1)
          sendWebSocketRequest(1, _.updated(1, ":protocol" -> "connect-udp"))
          network.expectDecodedResponseHEADERSPairs(1, endStream = false).head shouldBe (":status" -> "501")
          network.expectDATA(1, endStream = true,
            ByteString("The protocol of the CONNECT request is not supported"))
          network.expectRST_STREAM(1, ErrorCode.NO_ERROR)

          checkOrdinaryRequest(3)
        })

      "refuse a ':protocol' pseudo-header with another method on its stream".inAssertAllStagesStopped(
        new WebSocketSetup {
          user.requestIn.request(1)
          sendWebSocketRequest(1, _.updated(0, ":method" -> "GET"))
          network.expectDecodedResponseHEADERSPairs(1, endStream = false).head shouldBe (":status" -> "400")
          network.expectDATAFrame(1)._1 shouldBe true
          network.expectRST_STREAM(1, ErrorCode.PROTOCOL_ERROR)

          checkOrdinaryRequest(3)
        })

      "answer an accepted WebSocket with a 200 and without the headers of the HTTP/1.1 handshake"
        .inAssertAllStagesStopped(new WebSocketSetup {
          sendWebSocketRequest(1)
          user.emitResponse(1, expectUpgrade().handleMessages(messageHandler))
          network.expectDecodedResponseHEADERSPairs(1, endStream = false) shouldBe Seq(":status" -> "200")
        })

      "answer an accepted WebSocket with the negotiated subprotocol and extension".inAssertAllStagesStopped(
        new WebSocketSetup {
          sendWebSocketRequest(1,
            _ ++ Seq(
              "sec-websocket-protocol" -> "chat, superchat",
              "sec-websocket-extensions" -> "permessage-deflate; client_max_window_bits"))
          val upgrade = expectUpgrade()
          upgrade.requestedProtocols shouldBe Seq("chat", "superchat")
          an[IllegalArgumentException] should be thrownBy upgrade.handleMessages(messageHandler, Some("other"))

          user.emitResponse(1, upgrade.handleMessages(messageHandler, Some("superchat")))
          network.expectDecodedResponseHEADERSPairs(1, endStream = false) shouldBe Seq(
            ":status" -> "200",
            "sec-websocket-protocol" -> "superchat",
            "sec-websocket-extensions" -> "permessage-deflate; client_max_window_bits=15")

          // The payload of the frame is compressed, which RSV1 of its first byte shows.
          messagesOut.sendNext(TextMessage("compressed compressed compressed"))
          (network.expectDATAFrame(1)._2.head & Protocol.RSV1_MASK) should not be 0
        })

      "answer a rejected WebSocket like any other request".inAssertAllStagesStopped(new WebSocketSetup {
        // Nothing reads the data of the WebSocket, which must not keep the stream open.
        override def modifyServer(
            server: BidiFlow[HttpResponse, ByteString, ByteString, HttpRequest, ServerTerminator]) =
          withSubscriptionTimeout(server)

        sendWebSocketRequest(1)
        expectUpgrade()
        user.emitResponse(1, HttpResponse(StatusCodes.Forbidden, entity = "no"))
        network.expectDecodedResponseHEADERSPairs(1, endStream = false) shouldBe Seq(
          ":status" -> "403", "content-type" -> "text/plain; charset=UTF-8", "content-length" -> "2")
        network.expectDATA(1, endStream = true, ByteString("no"))
        network.expectRST_STREAM(1, ErrorCode.NO_ERROR)

        checkOrdinaryRequest(3)
      })

      "answer a hand-made 101 response with a 500 as for any other request".inAssertAllStagesStopped(
        new WebSocketSetup {
          sendWebSocketRequest(1)
          expectUpgrade()
          EventFilter.error(start = "HTTP/2 request handler completed", occurrences = 1).intercept {
            user.emitResponse(1, HttpResponse(StatusCodes.SwitchingProtocols))
            network.expectDecodedResponseHEADERSPairs(1).head shouldBe (":status" -> "500")
          }
        })
    }

    "a WebSocket is open" should {
      "pass on messages in both directions".inAssertAllStagesStopped(new WebSocketSetup {
        openWebSocket(1)

        messagesOut.sendNext(TextMessage("from the server"))
        expectFrame(1, Opcode.Text, ByteString("from the server"))
        sendFrame(1, Opcode.Text, ByteString("from the client"))
        messagesIn.requestNext(TextMessage("from the client"))
        messagesOut.sendNext(BinaryMessage(ByteString(1, 2, 3)))
        expectFrame(1, Opcode.Binary, ByteString(1, 2, 3))
      })

      "not depend on how the frames are split into DATA frames".inAssertAllStagesStopped(new WebSocketSetup {
        openWebSocket(1)

        // one frame in many DATA frames
        clientFrame(Opcode.Binary, ByteString("split")).grouped(1).foreach(network.sendDATA(1, endStream = false, _))
        // a fragmented message and the next message in one DATA frame
        network.sendDATA(1, endStream = false,
          clientFrame(Opcode.Binary, ByteString("frag"), fin = false) ++
          clientFrame(Opcode.Continuation, ByteString("mented")) ++
          clientFrame(Opcode.Binary, ByteString("next")))

        expectBinaryMessage() shouldBe ByteString("split")
        expectBinaryMessage() shouldBe ByteString("fragmented")
        expectBinaryMessage() shouldBe ByteString("next")
      })

      "receive a message that is larger than the flow-control windows and than max-content-length"
        .inAssertAllStagesStopped(new WebSocketSetup {
          override def settings: ServerSettings =
            super.settings.mapParserSettings(_.withMaxContentLength(100))

          openWebSocket(1)

          val part = bytes(10000, 0x23)
          sendFrame(1, Opcode.Binary, part, fin = false)
          val received = expectBinaryMessageAsync()
          for (n <- 2 to 20) {
            while (network.remainingWindowForIncomingData(1) < part.size + 100) network.expectWindowUpdate()
            sendFrame(1, Opcode.Continuation, part, fin = n == 20)
          }
          received.futureValue shouldBe bytes(200000, 0x23)
        })

      "respect the flow-control window of the client".inAssertAllStagesStopped(new WebSocketSetup {
        openWebSocket(1)

        val payload = bytes(60000, 0x42)
        val frame = WSTestUtils.frame(Opcode.Binary, payload, fin = true, mask = false)
        messagesOut.sendNext(BinaryMessage(payload))
        network.expectDATA(1, endStream = false, frame.size) shouldBe frame
        messagesOut.sendNext(BinaryMessage(payload))
        val firstPart = network.expectDATA(1, endStream = false, Http2Protocol.InitialWindowSize - frame.size)
        network.expectNoBytes(100.millis)

        network.sendWINDOW_UPDATE(0, 100000)
        network.sendWINDOW_UPDATE(1, 100000)
        firstPart ++ network.expectDATA(1, endStream = false, frame.size - firstPart.size) shouldBe frame
      })

      "backpressure the client if the application doesn't read".inAssertAllStagesStopped(new WebSocketSetup {
        openWebSocket(1)

        while (network.remainingWindowForIncomingData(1) > 10100) {
          sendFrame(1, Opcode.Binary, bytes(10000, 0x42))
          network.pollForWindowUpdates(10.millis)
        }
        network.expectNoBytes(100.millis)

        messagesIn.request(100)
        network.expectWindowUpdate()
      })

      "close after the application has completed".inAssertAllStagesStopped(new WebSocketSetup {
        openWebSocket(1)

        messagesOut.sendNext(TextMessage("bye"))
        expectFrame(1, Opcode.Text, ByteString("bye"))
        messagesOut.sendComplete()
        expectCloseFrame(1, Protocol.CloseCodes.Regular)
        network.expectNoBytes(100.millis) // waits for the answer of the client

        sendCloseFrame(1, Protocol.CloseCodes.Regular)
        network.expectDATA(1, endStream = true, ByteString.empty)
        // The server doesn't wait for END_STREAM of the client, as it closes the TCP connection first with HTTP/1.1.
        network.expectRST_STREAM(1, ErrorCode.NO_ERROR)
        messagesIn.request(1).expectComplete()

        checkOrdinaryRequest(3)
      })

      "close with the status and reason that the response sets for the completion of the application"
        .inAssertAllStagesStopped(new WebSocketSetup {
          sendWebSocketRequest(1)
          user.emitResponse(1,
            WebSocketUpgrade.withCompletionClose(expectUpgrade().handleMessages(messageHandler),
              Protocol.CloseCodes.ServiceRestart, "restarting"))
          network.expectDecodedResponseHEADERSPairs(1, endStream = false) shouldBe Seq(":status" -> "200")

          messagesOut.sendComplete()
          network.expectDATA(1, endStream = false,
            WSTestUtils.closeFrame(Protocol.CloseCodes.ServiceRestart, mask = false, "restarting"))
        })

      "close after the client has sent a close frame".inAssertAllStagesStopped(new WebSocketSetup {
        openWebSocket(1)

        sendCloseFrame(1, Protocol.CloseCodes.GoingAway)
        messagesIn.request(1).expectComplete()
        messagesOut.sendNext(TextMessage("last")) // the application can still send until it completes
        expectFrame(1, Opcode.Text, ByteString("last"))
        messagesOut.sendComplete()
        expectCloseFrame(1, Protocol.CloseCodes.GoingAway, endStream = true)
        network.expectRST_STREAM(1, ErrorCode.NO_ERROR)

        checkOrdinaryRequest(3)
      })

      "treat END_STREAM like the end of a TCP connection".inAssertAllStagesStopped(new WebSocketSetup {
        openWebSocket(1)

        network.sendDATA(1, endStream = true, clientFrame(Opcode.Text, ByteString("last")))
        messagesIn.requestNext(TextMessage("last"))
        messagesIn.request(1).expectComplete()
        messagesOut.sendComplete()
        expectCloseFrame(1, Protocol.CloseCodes.Regular, endStream = true)

        checkOrdinaryRequest(3)
      })

      "treat END_STREAM on the request like a TCP connection without any data".inAssertAllStagesStopped(
        new WebSocketSetup {
          sendWebSocketRequest(1, endStream = true)
          user.emitResponse(1, expectUpgrade().handleMessages(messageHandler))
          network.expectDecodedResponseHEADERSPairs(1, endStream = false) shouldBe Seq(":status" -> "200")
          messagesIn.request(1).expectComplete()
          messagesOut.sendComplete()
          expectCloseFrame(1, Protocol.CloseCodes.Regular, endStream = true)

          checkOrdinaryRequest(3)
        })

      "treat RST_STREAM like the abort of a TCP connection".inAssertAllStagesStopped(new WebSocketSetup {
        openWebSocket(1)

        network.sendRST_STREAM(1, ErrorCode.CANCEL)
        messagesIn.request(1).expectError() shouldBe a[PeerClosedStreamException]
        messagesOut.expectCancellation()

        checkOrdinaryRequest(3)
      })

      "close with an error code if the application fails".inAssertAllStagesStopped(new WebSocketSetup {
        openWebSocket(1)

        EventFilter.error(start = "Websocket handler failed with oops", occurrences = 1).intercept {
          messagesOut.sendError(new RuntimeException("oops"))
          network.expectDATA(1, endStream = false,
            WSTestUtils.closeFrame(Protocol.CloseCodes.UnexpectedCondition, mask = false, "internal error"))
        }
        sendCloseFrame(1, Protocol.CloseCodes.UnexpectedCondition)
        network.expectDATA(1, endStream = true, ByteString.empty)
        network.expectRST_STREAM(1, ErrorCode.NO_ERROR)
        messagesIn.request(1).expectError()

        checkOrdinaryRequest(3)
      })

      "close with an error code if the client breaks the WebSocket protocol".inAssertAllStagesStopped(
        new WebSocketSetup {
          openWebSocket(1)

          // frames of the client must be masked
          network.sendDATA(1, endStream = false,
            WSTestUtils.frame(Opcode.Text, ByteString("unmasked"), fin = true, mask = false))
          expectCloseFrame(1, Protocol.CloseCodes.ProtocolError, endStream = true)
          network.expectRST_STREAM(1, ErrorCode.NO_ERROR)
          messagesIn.request(1).expectError()

          checkOrdinaryRequest(3)
        })

      "answer pings and send keep-alive pings".inAssertAllStagesStopped(new WebSocketSetup {
        override def settings: ServerSettings =
          super.settings.mapWebsocketSettings(_.withPeriodicKeepAliveMaxIdle(500.millis.dilated))

        openWebSocket(1)
        messagesIn.request(1)

        sendFrame(1, Opcode.Ping, ByteString("ping"))
        expectFrame(1, Opcode.Pong, ByteString("ping"))
        expectFrame(1, Opcode.Ping, ByteString.empty)
        sendFrame(1, Opcode.Pong, ByteString.empty)
        expectFrame(1, Opcode.Ping, ByteString.empty)
      })

      "share the connection with other WebSockets and requests".inAssertAllStagesStopped(new WebSocketSetup {
        openWebSocket(1)
        openWebSocket(3, Flow[Message])

        sendFrame(1, Opcode.Text, ByteString("one"))
        messagesIn.requestNext(TextMessage("one"))
        sendFrame(3, Opcode.Text, ByteString("two"))
        expectFrame(3, Opcode.Text, ByteString("two"))
        checkOrdinaryRequest(5)

        sendCloseFrame(3, Protocol.CloseCodes.Regular)
        expectCloseFrame(3, Protocol.CloseCodes.Regular, endStream = true)
        network.expectRST_STREAM(3, ErrorCode.NO_ERROR)

        messagesOut.sendNext(TextMessage("still open"))
        expectFrame(1, Opcode.Text, ByteString("still open"))
      })

      "not be affected by the subscription timeout of request entities".inAssertAllStagesStopped(
        new WebSocketSetup {
          override def modifyServer(
              server: BidiFlow[HttpResponse, ByteString, ByteString, HttpRequest, ServerTerminator]) =
            withSubscriptionTimeout(server)

          openWebSocket(1)
          network.expectNoBytes(500.millis.dilated)
          sendFrame(1, Opcode.Text, ByteString("late"))
          messagesIn.requestNext(TextMessage("late"))
        })

      "be dispatched before its data arrives even if request entities are collected".inAssertAllStagesStopped(
        new WebSocketSetup {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(1))

          openWebSocket(1)
          sendFrame(1, Opcode.Text, ByteString("hello"))
          messagesIn.requestNext(TextMessage("hello"))
        })

      "not occupy the request handler".inAssertAllStagesStopped(new RouteSetup(
        handleWebSocketMessages(Flow[Message]) ~ complete(HttpResponse())) {
        override def parallelism: Int = 1

        sendWebSocketRequest(1)
        network.expectDecodedResponseHEADERSPairs(1, endStream = false).head shouldBe (":status" -> "200")
        network.sendRequest(3, HttpRequest(uri = "https://www.example.com/"))
        network.expectDecodedResponseHEADERSPairs(3).head shouldBe (":status" -> "200")
      })

      "delay the termination of the connection until it has been closed".inAssertAllStagesStopped(
        new WebSocketSetup {
          openWebSocket(1)

          val terminated = serverTerminator.terminate(1.minute)
          network.expectGOAWAY(1)._2 shouldBe ErrorCode.NO_ERROR
          sendFrame(1, Opcode.Text, ByteString("still open"))
          messagesIn.requestNext(TextMessage("still open"))
          terminated.isCompleted shouldBe false

          messagesOut.sendComplete()
          expectCloseFrame(1, Protocol.CloseCodes.Regular)
          sendCloseFrame(1, Protocol.CloseCodes.Regular)
          network.expectDATA(1, endStream = true, ByteString.empty)
          network.expectRST_STREAM(1, ErrorCode.NO_ERROR)
          network.expectComplete()
          terminated.futureValue
        })

      "be aborted at the deadline of the termination of the connection".inAssertAllStagesStopped(
        new WebSocketSetup {
          openWebSocket(1)

          val terminated = serverTerminator.terminate(100.millis)
          network.expectGOAWAY(1)._2 shouldBe ErrorCode.NO_ERROR
          network.expectComplete()
          terminated.futureValue
          messagesIn.request(1).expectComplete()
          messagesOut.expectCancellation()
        })
    }
  }

  "The routing DSL" should {
    val route =
      encodeResponse {
        path("chat") {
          (get | method(HttpMethods.CONNECT)) {
            handleWebSocketMessagesForProtocol(Flow[Message], "echo")
          }
        }
      }

    "handle a WebSocket of either HTTP version with the same route".inAssertAllStagesStopped(
      new RouteSetup(route) {
        sendWebSocketRequest(1, _ ++ Seq("sec-websocket-protocol" -> "chat, echo", "accept-encoding" -> "gzip"))
        network.expectDecodedResponseHEADERSPairs(1, endStream = false) shouldBe Seq(
          ":status" -> "200", "sec-websocket-protocol" -> "echo")
        sendFrame(1, Opcode.Text, ByteString("hello"))
        expectFrame(1, Opcode.Text, ByteString("hello"))
      })

    "reject a WebSocket like over HTTP/1.1".inAssertAllStagesStopped(new RouteSetup(route) {
      def expectRejection(
          streamId: Int, status: Int, modify: Seq[(String, String)] => Seq[(String, String)]): Seq[(String, String)] = {
        sendWebSocketRequest(streamId, modify)
        val headers = network.expectDecodedResponseHEADERSPairs(streamId, endStream = false)
        headers.head shouldBe (":status" -> status.toString)
        network.expectDATA(streamId, endStream = true, headers.toMap.apply("content-length").toInt)
        network.sendDATA(streamId, endStream = true, ByteString.empty)
        headers
      }

      expectRejection(1, 404, _.updated(3, ":path" -> "/other"))
      // no usable version
      expectRejection(3, 400, _.init).map(_._1) should not contain "sec-websocket-version"
      expectRejection(5, 400, _.init :+ ("sec-websocket-version" -> "8")) should contain(
        "sec-websocket-version" -> "13")
      // no usable subprotocol
      expectRejection(7, 400, _ :+ ("sec-websocket-protocol" -> "chat")) should contain(
        "sec-websocket-protocol" -> "echo")
    })
  }

  private val webSocketRequest: Seq[(String, String)] = Seq(
    ":method" -> "CONNECT",
    ":protocol" -> "websocket",
    ":scheme" -> "https",
    ":path" -> "/chat",
    ":authority" -> "www.example.com",
    "sec-websocket-version" -> "13")

  private def withSubscriptionTimeout[Mat](
      server: BidiFlow[HttpResponse, ByteString, ByteString, HttpRequest, Mat])
      : BidiFlow[HttpResponse, ByteString, ByteString, HttpRequest, Mat] =
    server.addAttributes(Attributes(ActorAttributes.StreamSubscriptionTimeout(
      200.millis.dilated, StreamSubscriptionTimeoutTerminationMode.cancel)))

  private def clientFrame(opcode: Opcode, data: ByteString, fin: Boolean = true): ByteString =
    WSTestUtils.frame(opcode, data, fin, mask = true)

  /** The client speaks HTTP/2 and WebSocket frames. */
  private trait WebSocketClient extends TestSetupWithoutHandshake {
    def sendWebSocketRequest(
        streamId: Int,
        modify: Seq[(String, String)] => Seq[(String, String)] = identity,
        endStream: Boolean = false): Unit =
      network.sendHEADERS(streamId, endStream, endHeaders = true, network.encodeHeaderPairs(modify(webSocketRequest)))

    def sendFrame(streamId: Int, opcode: Opcode, data: ByteString, fin: Boolean = true): Unit =
      network.sendDATA(streamId, endStream = false, clientFrame(opcode, data, fin))
    def sendCloseFrame(streamId: Int, closeCode: Int): Unit =
      network.sendDATA(streamId, endStream = false, WSTestUtils.closeFrame(closeCode, mask = true))

    def expectFrame(streamId: Int, opcode: Opcode, data: ByteString): Unit =
      network.expectDATA(streamId, endStream = false, WSTestUtils.frame(opcode, data, fin = true, mask = false))
    def expectCloseFrame(streamId: Int, closeCode: Int, endStream: Boolean = false): Unit =
      network.expectDATA(streamId, endStream, WSTestUtils.closeFrame(closeCode, mask = false))
  }

  private abstract class RouteSetup(route: Route) extends TestSetup with HandlerFunctionSupport with WebSocketClient {
    override def handler: HttpRequest => Future[HttpResponse] = Route.toFunction(route)
  }

  /** The server side of the WebSocket is in the hand of the test. */
  private abstract class WebSocketSetup extends TestSetup with RequestResponseProbes with WebSocketClient {
    lazy val messagesIn: TestSubscriber.Probe[Message] = TestSubscriber.probe[Message]()
    lazy val messagesOut: TestPublisher.Probe[Message] = TestPublisher.probe[Message]()
    def messageHandler: Flow[Message, Message, Any] =
      Flow.fromSinkAndSource(Sink.fromSubscriber(messagesIn), Source.fromPublisher(messagesOut))

    def expectUpgrade(): WebSocketUpgrade =
      user.expectRequest().attribute(AttributeKeys.webSocketUpgrade).get

    def openWebSocket(streamId: Int, handler: Flow[Message, Message, Any] = messageHandler): Unit = {
      sendWebSocketRequest(streamId)
      user.emitResponse(streamId, expectUpgrade().handleMessages(handler))
      network.expectDecodedResponseHEADERSPairs(streamId, endStream = false) shouldBe Seq(":status" -> "200")
    }

    /** The message can be streamed or not, depending on how its frames arrive. */
    def expectBinaryMessageAsync(): Future[ByteString] = messagesIn.requestNext() match {
      case message: BinaryMessage => message.dataStream.runFold(ByteString.empty)(_ ++ _)
      case message                => fail(s"Unexpected message $message")
    }
    def expectBinaryMessage(): ByteString = expectBinaryMessageAsync().futureValue

    /** The connection and the request handler are still usable. */
    def checkOrdinaryRequest(streamId: Int): Unit = {
      network.sendRequest(streamId, HttpRequest(uri = "https://www.example.com/"))
      user.expectRequest().uri shouldBe Uri("https://www.example.com/")
      user.emitResponse(streamId, HttpResponse())
      network.expectDecodedResponseHEADERSPairs(streamId).head shouldBe (":status" -> "200")
    }
  }
}
