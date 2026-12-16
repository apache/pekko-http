/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2015-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.engine.ws

import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration.{ Duration, DurationInt, FiniteDuration }
import scala.jdk.CollectionConverters._
import scala.jdk.FutureConverters._
import org.apache.pekko
import pekko.http.{ javadsl => jhttp }
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.Uri.apply
import pekko.http.scaladsl.model.AttributeKeys.{ sslSession, webSocketUpgrade }
import pekko.http.scaladsl.model.StatusCodes
import pekko.http.scaladsl.model.headers.`Sec-WebSocket-Extensions`
import pekko.http.scaladsl.model.ws._
import pekko.stream._
import pekko.stream.TLSProtocol.{ SendBytes, SessionBytes, SessionTruncated, SslTlsInbound, SslTlsOutbound }
import pekko.stream.scaladsl._
import pekko.stream.testkit._
import pekko.stream.scaladsl.GraphDSL.Implicits._
import org.scalatest.concurrent.Eventually

import java.io.BufferedInputStream
import java.net.{ InetSocketAddress, Socket }
import java.nio.charset.StandardCharsets.US_ASCII
import javax.net.ssl.SSLSession
import javax.security.auth.x500.X500Principal
import pekko.Done
import pekko.http.impl.util.{ ExampleHttpContexts, PekkoSpecWithMaterializer }
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ServerSettings }
import pekko.stream.stage.{ GraphStageLogic, GraphStageWithMaterializedValue, InHandler, OutHandler }
import pekko.util.ByteString
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit._

import scala.util.{ Failure, Success, Using }

class WebSocketIntegrationSpec extends PekkoSpecWithMaterializer(
      """
     pekko {
       stream.materializer.debug.fuzzing-mode=off
       http.server.websocket.log-frames = on
       http.client.websocket.log-frames = on
       http.client.websocket.compression.enabled = off
     }
  """) with Eventually {

  private def withManagedCompressionEchoServer[T](test: (String, FiniteDuration) => T): T = {
    val timeout = 3.seconds.dilated
    val host = "127.0.0.1"
    val settings = ServerSettings("pekko.http.server.websocket.compression.enabled = on")
    val bindingFuture = Http().newServerAt(host, 0).withSettings(settings).bindSync {
      _.attribute(webSocketUpgrade).get.handleMessages(Flow[Message], None)
    }
    val binding = Await.result(bindingFuture, timeout)
    try test(s"ws://$host:${binding.localAddress.getPort}/echo", timeout)
    finally {
      val _ = Await.result(binding.terminate(1.second.dilated), timeout)
    }
  }

  private def withRawWebSocketPeer[T](
      localAddress: InetSocketAddress,
      timeout: FiniteDuration)(test: (Socket, BufferedInputStream) => T): T =
    Using.resource(new Socket) { peer =>
      peer.connect(localAddress, timeout.toMillis.toInt)
      peer.setSoTimeout(timeout.toMillis.toInt)
      val input = new BufferedInputStream(peer.getInputStream)
      val opening =
        s"""GET /echo HTTP/1.1
           |Host: 127.0.0.1:${localAddress.getPort}
           |Upgrade: websocket
           |Connection: Upgrade
           |Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==
           |Sec-WebSocket-Version: 13
           |
           |""".stripMargin.replace("\n", "\r\n")
      peer.getOutputStream.write(opening.getBytes(US_ASCII))

      val headers = new StringBuilder
      val endOfHeaders = "\r\n\r\n"
      while (!headers.endsWith(endOfHeaders) && headers.length < 4096) {
        val next = input.read()
        withClue("reading the opening handshake: ") { next should be >= 0 }
        headers.append(next.toChar)
      }
      headers.endsWith(endOfHeaders) shouldBe true
      val lines = headers.result().linesIterator
      lines.next() should startWith("HTTP/1.1 101 ")
      lines.map(_.span(_ != ':')).collectFirst {
        case (name, value) if name.equalsIgnoreCase("Sec-WebSocket-Accept") => value.drop(1).trim
      } shouldBe Some("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")
      test(peer, input)
    }

  "A WebSocket server" must {

    "not reset the connection when no data are flowing" in Utils.assertAllStagesStopped {
      val source = TestPublisher.probe[Message]()
      val bindingFuture = Http().newServerAt("localhost", 0).bindSync {
        _.attribute(webSocketUpgrade).get.handleMessages(Flow.fromSinkAndSource(Sink.ignore,
          Source.fromPublisher(source)), None)
      }
      val binding = Await.result(bindingFuture, 3.seconds.dilated)
      val myPort = binding.localAddress.getPort

      val (response, sink) = Http().singleWebSocketRequest(
        WebSocketRequest("ws://127.0.0.1:" + myPort),
        Flow.fromSinkAndSourceMat(TestSink[Message](), Source.empty)(Keep.left))

      response.futureValue.response.status.isSuccess should ===(true)
      sink
        .request(10)
        .expectNoMessage(500.millis)

      source
        .sendNext(TextMessage("hello"))
        .sendComplete()
      sink
        .expectNext(TextMessage("hello"))
        .expectComplete()

      binding.unbind()
    }

    "not reset the connection when no data are flowing and the connection is closed from the client" in
    Utils.assertAllStagesStopped {
      val source = TestPublisher.probe[Message]()
      val bindingFuture = Http().newServerAt("localhost", 0).bindSync {
        _.attribute(webSocketUpgrade).get.handleMessages(Flow.fromSinkAndSource(Sink.ignore,
          Source.fromPublisher(source)), None)
      }
      val binding = Await.result(bindingFuture, 3.seconds.dilated)
      val myPort = binding.localAddress.getPort

      val completeOnlySwitch: Flow[ByteString, ByteString, Promise[Done]] = Flow.fromGraph(
        new GraphStageWithMaterializedValue[FlowShape[ByteString, ByteString], Promise[Done]] {
          override val shape: FlowShape[ByteString, ByteString] =
            FlowShape(Inlet("completeOnlySwitch.in"), Outlet("completeOnlySwitch.out"))

          override def createLogicAndMaterializedValue(
              inheritedAttributes: Attributes): (GraphStageLogic, Promise[Done]) = {
            val promise = Promise[Done]()

            val logic = new GraphStageLogic(shape) with InHandler with OutHandler {
              override def onPush(): Unit = push(shape.out, grab(shape.in))
              override def onPull(): Unit = pull(shape.in)

              override def preStart(): Unit = {
                promise.future.foreach(_ => getAsyncCallback[Done](_ => complete(shape.out)).invoke(Done))(
                  scala.concurrent.ExecutionContext.parasitic)
              }

              setHandlers(shape.in, shape.out, this)
            }

            (logic, promise)
          }
        })

      val ((response, breaker), sink) =
        Source.empty
          .viaMat {
            Http().webSocketClientLayer(WebSocketRequest("ws://localhost:" + myPort))
              .atop(TLSPlacebo())
              .joinMat(completeOnlySwitch.via(
                Tcp(system).outgoingConnection(new InetSocketAddress("localhost", myPort), halfClose = true)))(
                Keep.both)
          }(Keep.right)
          .toMat(TestSink[Message]())(Keep.both)
          .run()

      response.futureValue.response.status.isSuccess should ===(true)
      sink
        .request(10)
        .expectNoMessage(1500.millis)

      breaker.trySuccess(Done)

      source
        .sendNext(TextMessage("hello"))
        .sendComplete()
      sink
        .expectNext(TextMessage("hello"))
        .expectComplete()

      binding.unbind()
    }

    "upgrade on a verified TLS connection and echo a message" in Utils.assertAllStagesStopped {
      val hostname = "pekko.example.org"
      val greeting = "hello over TLS"
      // Exercise the HTTP/1.1 upgrade independently of the HTTP/2 ALPN fallback.
      val serverSettings = ServerSettings(system)
        .withEnableHttp2(false)
        .mapParserSettings(_.withIncludeSslSessionAttribute(true))
      val requestTls = Promise[Option[SSLSession]]()

      val binding = Http().newServerAt("127.0.0.1", 0)
        .withSettings(serverSettings)
        .enableHttps(ExampleHttpContexts.exampleServerContext)
        .bindSync { request =>
          requestTls.trySuccess(request.attribute(sslSession).map(_.session))
          request.attribute(webSocketUpgrade).get.handleMessages(Flow[Message], None)
        }
        .futureValue
      try {
        val clientSettings =
          ClientConnectionSettings(system).withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress))
        // Leave the client source open until the echo is observed.
        val outgoing = Source.single[Message](TextMessage(greeting)).concatMat(Source.maybe[Message])(Keep.right)
        val incoming = Flow[Message]
          .mapAsync(1)(_.asTextMessage.asScala.toStrict(3.seconds.dilated))
          .toMat(Sink.head[TextMessage.Strict])(Keep.right)
        val (upgrade, (echo, finish)) = Http().singleWebSocketRequest(
          WebSocketRequest(s"wss://$hostname:${binding.localAddress.getPort}/"),
          Flow.fromSinkAndSourceMat(incoming, outgoing)(Keep.both),
          connectionContext = ExampleHttpContexts.exampleClientContext,
          settings = clientSettings)

        try {
          val result = upgrade.futureValue
          result shouldBe a[ValidUpgrade]
          result.response.status should ===(StatusCodes.SwitchingProtocols)
          val session = requestTls.future.futureValue.getOrElse(fail("Missing TLS session on the upgrade request"))
          session.getProtocol should startWith("TLS")
          session.getLocalPrincipal should ===(new X500Principal("CN=pekko.example.org,O=Apache Foundation"))
          echo.futureValue.text should ===(greeting)
        } finally {
          finish.trySuccess(None)
        }
      } finally {
        binding.unbind().futureValue
      }
    }

    "echo 100 elements and then shut down without error" in Utils.assertAllStagesStopped {

      val bindingFuture = Http().newServerAt("localhost", 0).bindSync {
        _.attribute(webSocketUpgrade).get.handleMessages(Flow.apply, None)
      }
      val binding = Await.result(bindingFuture, 3.seconds.dilated)
      val myPort = binding.localAddress.getPort

      val N = 100

      EventFilter.warning(pattern = "HTTP header .* is not allowed in responses", occurrences = 0).intercept {
        val (response, count) = Http().singleWebSocketRequest(
          WebSocketRequest("ws://127.0.0.1:" + myPort),
          Flow.fromSinkAndSourceMat(
            Sink.fold(0)((n, _: Message) => n + 1),
            Source.repeat(TextMessage("hello")).take(N))(Keep.left))
        count.futureValue should ===(N)
      }

      binding.unbind()
    }

    for (binary <- Seq(false, true)) {
      val messageType = if (binary) "binary" else "text"
      s"send a masked empty final continuation for a streamed $messageType message over TCP" in
      Utils.assertAllStagesStopped {
        val timeout = 3.seconds.dilated
        val payloadOnWire = Promise[Done]()
        val finalContinuation = Promise[FrameHeader]()
        val inspectFrames = Flow[FrameEvent].map { frame =>
          if (frame.data.nonEmpty) {
            val _ = payloadOnWire.trySuccess(Done)
          }
          frame match {
            case FrameStart(header, _) if header.opcode == Protocol.Opcode.Continuation && header.fin =>
              val _ = finalContinuation.trySuccess(header)
            case _ =>
          }
          frame
        }

        def strict(message: Message): scala.concurrent.Future[Message] = message match {
          case bytes: BinaryMessage => bytes.toStrict(timeout)
          case text: TextMessage    => text.toStrict(timeout)
        }

        val settings = ServerSettings(system).withEnableHttp2(false)
        // Observe the production parser before unmasking, then use the ordinary server stack to echo the message.
        val handler = inspectFrames.via(WebSocket.stack(true, settings.websocketSettings, system.log)
          .join(Flow[Message].mapAsync(1)(strict)))
        val binding = Await.result(Http().newServerAt("127.0.0.1", 0).withSettings(settings).bindSync { request =>
            request.attribute(webSocketUpgrade).get.asInstanceOf[UpgradeToWebSocketLowLevel]
              .handleFrames(handler, None)
          }, timeout)

        try {
          val finishBody = Promise[Done]()
          def streamed[A](value: A): Source[A, pekko.NotUsed] =
            Source.single(value).concat(Source.future(finishBody.future).mapConcat(_ => List.empty[A]))

          val bytes = ByteString(0xEA)
          val message = if (binary) BinaryMessage(streamed(bytes)) else TextMessage(streamed("z"))
          val expected = if (binary) BinaryMessage.Strict(bytes) else TextMessage.Strict("z")
          val outgoing = Source.single[Message](message).concatMat(Source.maybe[Message])(Keep.right)
          val client = Flow.fromSinkAndSourceMat(TestSink[Message](), outgoing)(Keep.both)
          val request = WebSocketRequest(s"ws://127.0.0.1:${binding.localAddress.getPort}/echo")
          val (upgrade, (incoming, finish)) = Http().singleWebSocketRequest(request, client)

          try {
            val opened = Await.result(upgrade, timeout)
            opened shouldBe a[ValidUpgrade]
            opened.response.status shouldBe StatusCodes.SwitchingProtocols

            // The one-byte payload is on the wire before the source completes without another element.
            // Do not rely on the number or size of non-final frames or on TCP read boundaries.
            Await.result(payloadOnWire.future, timeout) shouldBe Done
            finishBody.success(Done)

            // RFC 6455 sections 5.1–5.3 require the client mask and key even for an empty continuation.
            val header = Await.result(finalContinuation.future, timeout)
            header.length shouldBe 0L
            header.mask shouldBe defined
            Await.result(strict(incoming.requestNext()), timeout) shouldBe expected

            finish.trySuccess(None) shouldBe true
            incoming.request(1).expectComplete()
          } finally {
            finishBody.trySuccess(Done)
            finish.trySuccess(None)
            incoming.cancel()
          }
        } finally {
          val _ = Await.result(binding.terminate(1.second.dilated), timeout)
        }
      }
    }

    "send a Close reply before ending its TCP output without waiting for the close timeout" in
    Utils.assertAllStagesStopped {
      checkNormalCloseReply(WSTestUtils.closeFrame(Protocol.CloseCodes.Regular, mask = true))
    }

    "reply to a client Close without a status before ending its TCP output" in Utils.assertAllStagesStopped {
      // RFC 6455 §§5.3 and 5.5.1: the client still sends a mask key for a zero-length Close payload.
      val close = WSTestUtils.frameHeader(Protocol.Opcode.Close, length = 0L, fin = true,
        mask = Some(scala.util.Random.nextInt()))
      checkNormalCloseReply(close)
    }

    def checkNormalCloseReply(clientClose: ByteString): Unit = {
      val timeout = 3.seconds.dilated
      // Make the close timeout much longer than the socket read budget, so it cannot cause the observed EOF.
      val defaults = ServerSettings(system)
      val settings = defaults.withTimeouts(defaults.timeouts.withIdleTimeout(Duration.Inf))
        .mapWebsocketSettings(_.withCloseTimeout(1.hour))
      val binding = Await.result(Http().newServerAt("127.0.0.1", 0).withSettings(settings).bindSync {
          _.attribute(webSocketUpgrade).get.handleMessages(Flow[Message])
        }, timeout)

      try {
        withRawWebSocketPeer(binding.localAddress, timeout) { (peer, input) =>
          val output = peer.getOutputStream
          output.write(WSTestUtils.frame(Protocol.Opcode.Text, ByteString("echo"), fin = true, mask = true).toArray)
          // Unmasked final Text frame.
          val echo = ByteString(0x81, 0x04) ++ ByteString("echo")
          ByteString(input.readNBytes(echo.length)) shouldBe echo

          output.write(clientClose.toArray)
          // The RFC permits a status-free reply. Pekko HTTP replies with 1000 even when the peer omits the status.
          val close = ByteString(0x88, 0x02, 0x03, 0xE8)
          ByteString(input.readNBytes(close.length)) shouldBe close

          // The client's write side is still open, so EOF must come from the server.
          input.read() shouldBe -1
        }
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }

    "deliver the final text and finish a peer-initiated Going Away close over TCP" in Utils.assertAllStagesStopped {
      val timeout = 5.seconds.dilated
      val settings = ServerSettings(system).mapWebsocketSettings(_.withCloseTimeout(1.hour))
      val received = Promise[Seq[String]]()
      val handler = Flow[Message]
        .mapAsync(1) {
          case message: TextMessage =>
            message.toStrict(timeout).map(_.text)(scala.concurrent.ExecutionContext.parasitic)
          case other => fail(s"Expected the peer's final text message, got $other")
        }
        .alsoToMat(Sink.seq[String])(Keep.right)
        .mapConcat[Message](_ => Nil)
        .mapMaterializedValue(received.completeWith)
      val binding = Await.result(Http().newServerAt("127.0.0.1", 0).withSettings(settings).bindSync {
          _.attribute(webSocketUpgrade).get.handleMessages(handler)
        }, timeout)

      try {
        withRawWebSocketPeer(binding.localAddress, timeout) { (peer, input) =>
          val text = "final dispatch"
          val data = WSTestUtils.frame(Protocol.Opcode.Text, ByteString(text), fin = true, mask = true)
          val close = WSTestUtils.closeFrame(Protocol.CloseCodes.GoingAway, mask = true, msg = "D\u00e9part")
          peer.getOutputStream.write((data ++ close).toArray)

          // RFC 6455 sections 5.5.1 and 7.4.1: a valid Going Away Close needs a reply.
          // Echoing the UTF-8 reason is Pekko HTTP behavior, not an RFC requirement.
          val reply = ByteString(0x88, 0x09, 0x03, 0xE9, 0x44, 0xC3, 0xA9, 0x70, 0x61, 0x72, 0x74)
          ByteString(input.readNBytes(reply.length)) shouldBe reply
          Await.result(received.future, timeout) shouldBe Seq(text)

          // The peer has not closed its write side; expect the server to end TCP after the reply.
          input.read() shouldBe -1
        }
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }

    "answer the latest of two pings during a fragmented message over TCP" in Utils.assertAllStagesStopped {
      val timeout = 3.seconds.dilated
      val received = Promise[SinkQueueWithCancel[Message]]()
      val incoming = Sink.queue[Message]().mapMaterializedValue(received.success)
      val handler = Flow.fromSinkAndSourceCoupled(incoming, Source.maybe[Message])
      val settings = ServerSettings(system).withEnableHttp2(false)
      val binding = Await.result(Http().newServerAt("127.0.0.1", 0).withSettings(settings).bindSync {
          _.attribute(webSocketUpgrade).get.handleMessages(handler)
        }, timeout)

      try {
        withRawWebSocketPeer(binding.localAddress, timeout) { (peer, input) =>
          val output = peer.getOutputStream
          val messages = Await.result(received.future, timeout)
          val earlierPong = ByteString(0x8A, 0x02, 0xFF, 0x00)
          val latestPong = ByteString(0x8A, 0x02, 0x80, 0xFE)
          def readShortControlFrame(): ByteString = ByteString(input.readNBytes(4))

          try {
            // Non-final Binary frame with payload "x" and masking key 37 fa 21 3d.
            output.write(ByteString(0x02, 0x81, 0x37, 0xFA, 0x21, 0x3D, 0x4F).toArray)
            val binary = Await.result(messages.pull(), timeout) match {
              case Some(message: BinaryMessage) => message.toStrict(timeout)
              case other                        => fail(s"Expected the start of a binary message, got $other")
            }

            // RFC 6455 sections 5.4 and 5.5.3: allow Ping during fragmentation and
            // require the latest Pong without requiring a separate reply to the earlier Ping.
            val pings = ByteString(
              0x89, 0x82, 0x98, 0x73, 0xA1, 0x2C, 0x67, 0x73, // opaque payload ff 00
              0x89, 0x82, 0x46, 0xC8, 0x20, 0x93, 0xC6, 0x36) // opaque payload 80 fe
            output.write(pings.toArray)
            val firstPong = readShortControlFrame()
            (if (firstPong == earlierPong) readShortControlFrame() else firstPong) shouldBe latestPong

            // Final Continuation with "y", followed by a separate final Text frame with "next".
            output.write(ByteString(
              0x80, 0x81, 0x87, 0xE3, 0x72, 0x47, 0xFE,
              0x81, 0x84, 0xF2, 0x44, 0xBD, 0x68, 0x9C, 0x21, 0xC5, 0x1C).toArray)
            Await.result(binary, timeout) shouldBe BinaryMessage.Strict(ByteString("xy"))
            val text = Await.result(messages.pull(), timeout) match {
              case Some(message: TextMessage) => Await.result(message.toStrict(timeout), timeout)
              case other                      => fail(s"Expected a separate text message, got $other")
            }
            text shouldBe TextMessage.Strict("next")

            output.write(WSTestUtils.closeFrame(Protocol.CloseCodes.Regular, mask = true).toArray)
            Await.result(messages.pull(), timeout) shouldBe None
            readShortControlFrame() shouldBe ByteString(0x88, 0x02, 0x03, 0xE8)
          } finally messages.cancel()
        }
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }

    "finish an in-flight streamed message before replying to the peer's normal Close over TCP" in
    Utils.assertAllStagesStopped {
      val timeout = 5.seconds.dilated
      val peerClosed = Promise[Done]()
      val tail = Promise[ByteString]()
      val first = ByteString("A")
      val last = ByteString("B")
      val outgoing = Source.single[Message](BinaryMessage(Source.single(first).concat(Source.future(tail.future))))
      val handler = Flow.fromSinkAndSource(Sink.ignore.mapMaterializedValue(peerClosed.completeWith(_)), outgoing)
      val settings = ServerSettings(system).mapWebsocketSettings(_.withCloseTimeout(1.hour))
      val binding = Await.result(Http().newServerAt("127.0.0.1", 0).withSettings(settings).bindSync {
          _.attribute(webSocketUpgrade).get.handleMessages(handler)
        }, timeout)

      try {
        withRawWebSocketPeer(binding.localAddress, timeout) { (peer, input) =>
          // The streamed message is on the wire, but its source cannot finish yet.
          ByteString(input.readNBytes(3)) shouldBe ByteString(0x02, 0x01, 0x41)
          peer.getOutputStream.write(WSTestUtils.closeFrame(Protocol.CloseCodes.Regular, mask = true).toArray)
          Await.result(peerClosed.future, timeout) shouldBe Done
          tail.success(last)

          // RFC 6455 §5.5.1 permits finishing the current message before the Close reply.
          // Pekko does so here. Do not depend on whether the last payload is in the FIN frame.
          val rest = ByteString.newBuilder
          val deadline = timeout.fromNow
          var finished = false
          while (!finished) {
            deadline.hasTimeLeft() shouldBe true
            val header = input.read()
            (header & 0x7F) shouldBe 0x00 // continuation, RSV bits clear
            finished = (header & 0x80) != 0
            val size = input.read()
            size should be >= 0
            size should be <= (last.length - rest.length) // short, unmasked server frame
            val bytes = input.readNBytes(size)
            bytes.length shouldBe size
            rest ++= bytes
          }
          rest.result() shouldBe last

          ByteString(input.readNBytes(4)) shouldBe ByteString(0x88, 0x02, 0x03, 0xE8)
          input.read() shouldBe -1 // the peer's write side is still open
        }
      } finally {
        val _ = tail.trySuccess(last)
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }

    "finish TCP when the client and server independently initiate a normal Close" in Utils.assertAllStagesStopped {
      val timeout = 5.seconds.dilated
      // The release of the peer's Close, not the fallback timer, must complete this handshake (RFC 6455 §5.5.1).
      val closeTimeout = 1.hour
      val clientReason = "client done"
      val serverReason = "server done"
      val clientPayload = ByteString(0x03, 0xE8) ++ ByteString(clientReason)
      val serverPayload = ByteString(0x03, 0xE8) ++ ByteString(serverReason)
      val expectedServerClose = ByteString(0x88, serverPayload.length) ++ serverPayload
      val serverApp = TestPublisher.probe[Message]()
      val serverReceivedClose = Promise[Done]()
      val serverSettings = ServerSettings(system).mapWebsocketSettings(_.withCloseTimeout(closeTimeout))
      val binding = Await.result(Http().newServerAt("127.0.0.1", 0).withSettings(serverSettings).bindSync { request =>
          val handler = Flow.fromSinkAndSource(Sink.ignore.mapMaterializedValue(serverReceivedClose.completeWith(_)),
            Source.fromPublisher(serverApp))
          val upgraded = request.attribute(webSocketUpgrade).get.handleMessages(handler)
          WebSocketUpgrade.withCompletionClose(upgraded, 1000, serverReason)
        }, timeout)

      try {
        val armHold = Promise[Done]()
        val clientCloseReady = Promise[ByteString]()
        val sendClientClose = Promise[Done]()
        val clientFrameSize = 2 + 4 + clientPayload.length
        val holdClientClose = Flow[ByteString].statefulMapConcat { () =>
          val pending = ByteString.newBuilder
          var captured = false
          bytes =>
            if (!armHold.isCompleted || captured) bytes :: Nil
            else {
              pending ++= bytes
              if (pending.length < clientFrameSize) Nil
              else {
                captured = true
                val frame = pending.result()
                clientCloseReady.success(frame)
                frame :: Nil
              }
            }
        }.mapAsync(1) { bytes =>
          if (armHold.isCompleted) sendClientClose.future.map(_ => bytes)(scala.concurrent.ExecutionContext.parasitic)
          else scala.concurrent.Future.successful(bytes)
        }

        val readTcp = tcpWithReadObserver(binding.localAddress, TestSink[ByteString]())
        val clientApp = TestPublisher.probe[Message]()
        val defaults = ClientConnectionSettings(system)
        val clientSettings = defaults.withWebsocketSettings(defaults.websocketSettings.withCloseTimeout(closeTimeout)
          .withClientCompletionClose(1000, clientReason))
        val clientLayer = Http().webSocketClientLayer(
          WebSocketRequest(s"ws://127.0.0.1:${binding.localAddress.getPort}/"), clientSettings)
        val ((upgrade, wire), clientIn) = Source.fromPublisher(clientApp)
          .viaMat(clientLayer.atop(TLSPlacebo()).joinMat(holdClientClose.viaMat(readTcp)(Keep.right))(Keep.both))(
            Keep.right)
          .toMat(TestSink[Message]())(Keep.both)
          .run()

        try wire.within(timeout) {
            wire.request(Long.MaxValue)
            clientIn.request(1)
            val headerEnd = ByteString("\r\n\r\n")
            var opening = ByteString.empty
            while (!opening.endsWith(headerEnd) && opening.size < 4096) opening ++= wire.expectNext()
            opening.endsWith(headerEnd) shouldBe true
            Await.result(upgrade, timeout).response.status shouldBe StatusCodes.SwitchingProtocols

            // The client has independently produced a masked Close; hold its bytes until the server's local Close.
            armHold.success(Done)
            clientApp.sendComplete()
            val clientClose = Await.result(clientCloseReady.future, timeout)
            clientClose.size shouldBe clientFrameSize
            clientClose.take(2) shouldBe ByteString(0x88, 0x80 | clientPayload.length)
            val mask = clientClose.slice(2, 6)
            val decoded = ByteString.fromArray(clientClose.drop(6).zipWithIndex.map { case (octet, index) =>
              (octet ^ mask(index & 3)).toByte
            }.toArray)
            decoded shouldBe clientPayload

            serverApp.sendComplete()
            var serverClose = ByteString.empty
            while (serverClose.size < expectedServerClose.size) serverClose ++= wire.expectNext()
            withClue(s"server Close reason ${serverClose.drop(4).utf8String}: ") {
              serverClose shouldBe expectedServerClose
            }
            // The client observes the WebSocket Close while the TCP read side is still open.
            clientIn.expectComplete()
            serverReceivedClose.isCompleted shouldBe false
            wire.expectNoMessage(100.millis.dilated)
            sendClientClose.success(Done)
            Await.result(serverReceivedClose.future, timeout) shouldBe Done
            wire.expectComplete()
          }
        finally {
          val _ = sendClientClose.trySuccess(Done)
          clientIn.cancel()
          wire.cancel()
        }
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }

    "observe the other command session's Close when both peers initiate closing" in {
      val timeout = 5.seconds.dilated
      val releaseClientClose = Promise[Done]()
      var ownedBinding = Option.empty[Http.ServerBinding]

      try Utils.assertAllStagesStopped {
          import scala.concurrent.ExecutionContext.parasitic
          val clientCommand = Promise[WebSocketCommand]()
          val serverCommand = Promise[WebSocketCommand]()
          val encodedClientClose = Promise[Byte]()
          val serverPeer = Promise[Option[WebSocketPeerClose]]()
          val serverInputDone = Promise[Done]()
          val settings = ServerSettings(system).withEnableHttp2(false).mapWebsocketSettings(_.withCloseTimeout(1.hour))
          // Keep both sources open: the Close commands, not ordinary source completion, must initiate closing.
          def commands(next: Promise[WebSocketCommand]) =
            Source.future(next.future).concat(Source.maybe[WebSocketCommand])

          val binding = Await.result(Http().newServerAt("127.0.0.1", 0).withSettings(settings).bindSync { request =>
              WebSocketUpgrade.handleCommands(request.attribute(webSocketUpgrade).get,
                observed => {
                  val _ = serverPeer.completeWith(observed)
                  val incoming = Sink.ignore.mapMaterializedValue(serverInputDone.completeWith)
                  Flow.fromSinkAndSource(incoming, commands(serverCommand))
                })
            }, timeout)
          ownedBinding = Some(binding)

          // Delay the client's first post-upgrade write without blocking reads or assuming TCP chunk boundaries.
          val holdClientClose = Flow[ByteString].mapAsync(1) { bytes =>
            if (bytes.isEmpty || !clientCommand.isCompleted) scala.concurrent.Future.successful(bytes)
            else {
              val _ = encodedClientClose.trySuccess(bytes.head)
              releaseClientClose.future.map(_ => bytes)(parasitic)
            }
          }
          val tcp = holdClientClose.viaMat(tcpWithReadObserver(binding.localAddress, Sink.ignore))(Keep.right)
          val defaults = ClientConnectionSettings(system)
          val client = Http().webSocketClientSessionLayer(
            WebSocketRequest(s"ws://127.0.0.1:${binding.localAddress.getPort}/"),
            defaults.withWebsocketSettings(defaults.websocketSettings.withCloseTimeout(1.hour)))
          val ((session, tcpEof), clientInputDone) = commands(clientCommand)
            .viaMat(client.atop(TLSPlacebo()).joinMat(tcp)(Keep.both))(Keep.right)
            .toMat(Sink.ignore)(Keep.both).run()

          Await.result(session.upgradeResponse, timeout) shouldBe a[ValidUpgrade]
          clientCommand.success(WebSocketCommand.close(1000, "client done"))
          Await.result(encodedClientClose.future, timeout) shouldBe 0x88.toByte // FIN + Close
          session.peerClose.isCompleted shouldBe false
          serverCommand.success(WebSocketCommand.close(1001, "server shutting down"))
          // Each peer reports the received Close, not its own (RFC 6455 sections 7.1.5 and 7.1.6).
          val fromServer = Await.result(session.peerClose, timeout)
          fromServer.map(p => (p.code, p.reason)) shouldBe Some((Some(1001), "server shutting down"))
          serverPeer.isCompleted shouldBe false
          tcpEof.isCompleted shouldBe false
          releaseClientClose.success(Done)
          val fromClient = Await.result(serverPeer.future, timeout)
          fromClient.map(p => (p.code, p.reason)) shouldBe Some((Some(1000), "client done"))
          Await.result(clientInputDone, timeout) shouldBe Done
          Await.result(serverInputDone.future, timeout) shouldBe Done
          Await.result(tcpEof, timeout) shouldBe Done
          val _ = Await.result(binding.unbind(), timeout)
        }
      finally {
        val _ = releaseClientClose.trySuccess(Done)
        ownedBinding.foreach { binding =>
          val _ = Await.ready(binding.terminate(1.second.dilated), timeout)
        }
      }
    }

    "deliver a streamed session message and observe the server's normal Close over TCP" in {
      val timeout = 5.seconds.dilated
      val releaseCommands = Promise[Done]()
      var ownedBinding = Option.empty[Http.ServerBinding]

      def openCommands: Source[WebSocketCommand, pekko.NotUsed] =
        Source.maybe[WebSocketCommand].mapMaterializedValue { completion =>
          releaseCommands.future.foreach { _ =>
            val _ = completion.trySuccess(None)
          }(scala.concurrent.ExecutionContext.parasitic)
          pekko.NotUsed
        }

      try Utils.assertAllStagesStopped {
          val closeTimeout = 1.hour
          val closeCode = Protocol.CloseCodes.Regular
          val reason = "report sent"
          val serverPeerClose = Promise[Option[WebSocketPeerClose]]()
          val serverInputFinished = Promise[Done]()
          val outgoing = Source(List(
            WebSocketCommand.message(TextMessage(Source(List("final ", "report")))),
            WebSocketCommand.close(closeCode, reason)))
            .concat(openCommands)
          val serverSettings = ServerSettings(system).withEnableHttp2(false)
            .mapWebsocketSettings(_.withCloseTimeout(closeTimeout))
          val binding = Await.result(Http().newServerAt("127.0.0.1", 0).withSettings(serverSettings).bindSync {
              request =>
                WebSocketUpgrade.handleCommands(
                  request.attribute(webSocketUpgrade).get,
                  observedClose => {
                    val _ = serverPeerClose.completeWith(observedClose)
                    val incoming = Sink.ignore.mapMaterializedValue { finished =>
                      val _ = serverInputFinished.completeWith(finished)
                      pekko.NotUsed
                    }
                    Flow.fromSinkAndSource[Message, WebSocketCommand](incoming, outgoing)
                  })
            }, timeout)
          ownedBinding = Some(binding)

          within(5.seconds) {
            val request = WebSocketRequest(s"ws://127.0.0.1:${binding.localAddress.getPort}/report")
            val defaults = ClientConnectionSettings(system)
            val clientSettings =
              defaults.withWebsocketSettings(defaults.websocketSettings.withCloseTimeout(closeTimeout))
            val (session, received) = openCommands
              .viaMat(Http().webSocketClientSessionFlow(request, settings = clientSettings))(Keep.right)
              .mapAsync(1) {
                case text: TextMessage =>
                  text.toStrict(timeout).map(_.text)(scala.concurrent.ExecutionContext.parasitic)
                case other => fail(s"Expected the server's final text message, got $other")
              }
              .toMat(Sink.seq[String])(Keep.both)
              .run()

            Await.result(session.upgradeResponse, remainingOrDefault) shouldBe a[ValidUpgrade]
            Await.result(received, remainingOrDefault) shouldBe Seq("final report")
            val expectedClose = Some((Some(closeCode), reason))
            val clientObservation = Await.result(session.peerClose, remainingOrDefault)
            clientObservation.map(close => (close.code, close.reason)) shouldBe expectedClose
            val serverObservation = Await.result(serverPeerClose.future, remainingOrDefault)
            serverObservation.map(close => (close.code, close.reason)) shouldBe expectedClose
            Await.result(serverInputFinished.future, remainingOrDefault) shouldBe Done
            // Stop accepting new connections without terminating the session under test.
            val _ = Await.result(binding.unbind(), remainingOrDefault)
          }
        }
      finally {
        // The completion signals and all-stages-stopped assertion above must precede this fallback cleanup.
        val _ = releaseCommands.trySuccess(Done)
        ownedBinding.foreach { binding =>
          val _ = Await.ready(binding.terminate(1.second.dilated), timeout)
        }
      }
    }

    "finish transport promptly after a peer-first error or application Close code under delayed cancellation" in {
      for ((closeCode, reason) <- Seq((Protocol.CloseCodes.PolicyViolated, "policy"), (4000, "app close"))) {
        val timeout = 5.seconds.dilated
        val releaseCommands = Promise[Done]()
        var ownedBinding = Option.empty[Http.ServerBinding]

        def openCommands: Source[WebSocketCommand, pekko.NotUsed] =
          Source.maybe[WebSocketCommand].mapMaterializedValue { completion =>
            releaseCommands.future.foreach { _ =>
              val _ = completion.trySuccess(None)
            }(scala.concurrent.ExecutionContext.parasitic)
            pekko.NotUsed
          }

        try Utils.assertAllStagesStopped {
            val closeTimeout = 1.hour
            val serverPeerClose = Promise[Option[WebSocketPeerClose]]()
            val serverInputFinished = Promise[Done]()
            val outgoing = Source.single(WebSocketCommand.close(closeCode, reason)).concat(openCommands)
            val serverSettings = ServerSettings(system).withEnableHttp2(false)
              .mapWebsocketSettings(_.withCloseTimeout(closeTimeout))
            val binding = Await.result(Http().newServerAt("127.0.0.1", 0).withSettings(serverSettings).bindSync {
                request =>
                  WebSocketUpgrade.handleCommands(
                    request.attribute(webSocketUpgrade).get,
                    observedClose => {
                      val _ = serverPeerClose.completeWith(observedClose)
                      val incoming = Sink.ignore.mapMaterializedValue { finished =>
                        val _ = serverInputFinished.completeWith(finished)
                        pekko.NotUsed
                      }
                      Flow.fromSinkAndSource[Message, WebSocketCommand](incoming, outgoing)
                    })
              }, timeout)
            ownedBinding = Some(binding)

            within(5.seconds) {
              val request = WebSocketRequest(s"ws://127.0.0.1:${binding.localAddress.getPort}/close-$closeCode")
              val defaults = ClientConnectionSettings(system)
              val clientSettings =
                defaults.withWebsocketSettings(defaults.websocketSettings.withCloseTimeout(closeTimeout))
              val (session, received) = openCommands
                .viaMat(Http().webSocketClientSessionFlow(request, settings = clientSettings))(Keep.right)
                .toMat(Sink.ignore)(Keep.both)
                .run()

              Await.result(session.upgradeResponse, remainingOrDefault) shouldBe a[ValidUpgrade]
              val failure = Await.result(received.failed, remainingOrDefault)
              failure shouldBe a[PeerClosedConnectionException]
              val peerFailure = failure.asInstanceOf[PeerClosedConnectionException]
              peerFailure.closeCode shouldBe closeCode
              peerFailure.closeReason shouldBe reason
              val expectedClose = Some((Some(closeCode), reason))
              Await.result(session.peerClose, remainingOrDefault).map(c => (c.code, c.reason)) shouldBe expectedClose
              Await.result(serverPeerClose.future, remainingOrDefault).map(c => (c.code, c.reason)) shouldBe
              expectedClose
              val serverFailure = Await.result(serverInputFinished.future.failed, remainingOrDefault)
              serverFailure shouldBe a[PeerClosedConnectionException]
              val _ = Await.result(binding.unbind(), remainingOrDefault)
            }
          }
        finally {
          val _ = releaseCommands.trySuccess(Done)
          ownedBinding.foreach { binding =>
            val _ = Await.ready(binding.terminate(1.second.dilated), timeout)
          }
        }
      }
    }

    "keep waiting for server TCP EOF on a coupled client session handler during delayed cancellation" in {
      import scala.concurrent.ExecutionContext.parasitic
      val timeout = 5.seconds.dilated
      val releaseServerFin = Promise[Done]()
      var ownedBinding = Option.empty[Http.ServerBinding]

      try Utils.assertAllStagesStopped {
          val closeTimeout = 1.hour
          val serverPeerClose = Promise[Option[WebSocketPeerClose]]()
          val serverFinArrived = Promise[Done]()
          val clientWriteClosed = Promise[Done]()
          val coupledOutboundDone = Promise[Done]()

          val serverSettings = ServerSettings(system).withEnableHttp2(false)
            .mapWebsocketSettings(_.withCloseTimeout(closeTimeout))
          val binding = Await.result(Http().newServerAt("127.0.0.1", 0).withSettings(serverSettings).bindSync {
              request =>
                WebSocketUpgrade.handleCommands(
                  request.attribute(webSocketUpgrade).get,
                  observedClose => {
                    val _ = serverPeerClose.completeWith(observedClose)
                    Flow.fromSinkAndSource[Message, WebSocketCommand](
                      Sink.ignore,
                      Source.single(WebSocketCommand.close(1000, "server done")).concat(Source.maybe[WebSocketCommand]))
                  })
            }, timeout)
          ownedBinding = Some(binding)

          val holdServerFin = new pekko.stream.stage.GraphStage[FlowShape[ByteString, ByteString]] {
            private val in = Inlet[ByteString]("HoldServerFin.in")
            private val out = Outlet[ByteString]("HoldServerFin.out")
            override val shape = FlowShape(in, out)

            override def createLogic(attributes: Attributes): GraphStageLogic =
              new GraphStageLogic(shape) with InHandler with OutHandler {
                private val finishCallback = getAsyncCallback[Unit] { _ =>
                  if (!isClosed(out)) complete(out)
                  completeStage()
                }

                override def onPush(): Unit = push(out, grab(in))
                override def onPull(): Unit = if (!isClosed(in)) pull(in)

                override def onUpstreamFinish(): Unit = {
                  val _ = serverFinArrived.trySuccess(Done)
                  setKeepGoing(true)
                  releaseServerFin.future.foreach(_ => finishCallback.invoke(()))(parasitic)
                }

                setHandlers(in, out, this)
              }
          }

          val defaults = ClientConnectionSettings(system)
          val clientSettings = defaults
            .withStreamCancellationDelay(500.millis)
            .withWebsocketSettings(defaults.websocketSettings.withCloseTimeout(closeTimeout))
          val request = WebSocketRequest(s"ws://127.0.0.1:${binding.localAddress.getPort}/coupled")
          // Verify Java DSL 1-arg and 2-arg webSocketClientSessionLayer overloads compile and construct layers.
          val javaRequest = jhttp.model.ws.WebSocketRequest.create(request.uri.toString)
          jhttp.Http.get(system).webSocketClientSessionLayer(javaRequest) should not be null
          jhttp.Http.get(system).webSocketClientSessionLayer(javaRequest, clientSettings) should not be null
          val layer = Http().webSocketClientSessionLayer(request, clientSettings)
          val coupledHandler = Flow[Message]
            .map(WebSocketCommand.message)
            .watchTermination { (_, done) =>
              val _ = coupledOutboundDone.completeWith(done)
              pekko.NotUsed
            }
          val observeClientWriteClose = Flow[ByteString].watchTermination { (_, done) =>
            val _ = clientWriteClosed.completeWith(done)
            pekko.NotUsed
          }
          val transport = observeClientWriteClose
            .via(Tcp(system).outgoingConnection(binding.localAddress, halfClose = true))
            .via(holdServerFin)
          val session = layer.atop(TLSPlacebo()).join(transport).joinMat(coupledHandler)(Keep.left).run()

          Await.result(session.upgradeResponse, timeout) shouldBe a[ValidUpgrade]
          Await.result(session.peerClose, timeout).map(c => (c.code, c.reason)) shouldBe
          Some((Some(1000), "server done"))
          Await.result(coupledOutboundDone.future, timeout) shouldBe Done
          Await.result(serverPeerClose.future, timeout).map(c => (c.code, c.reason)) shouldBe
          Some((Some(1000), "server done"))
          Await.result(serverFinArrived.future, timeout) shouldBe Done
          // Coupled completion of the command stream during the cancellation delay must not close client TCP write.
          clientWriteClosed.isCompleted shouldBe false
          val _ = releaseServerFin.trySuccess(Done)
          Await.result(clientWriteClosed.future, timeout) shouldBe Done
          val _ = Await.result(binding.unbind(), timeout)
        }
      finally {
        val _ = releaseServerFin.trySuccess(Done)
        ownedBinding.foreach { binding =>
          val _ = Await.ready(binding.terminate(1.second.dilated), timeout)
        }
      }
    }

    "finish TLS orderly after a normal Close on an HTTP/2-enabled listener" in Utils.assertAllStagesStopped {
      checkWssClose(pingBeforeClose = false)
    }

    "answer a nonempty WebSocket Ping over TLS without application data on the server" in Utils.assertAllStagesStopped {
      checkWssClose(pingBeforeClose = true)
    }

    def checkWssClose(pingBeforeClose: Boolean): Unit = {
      val timeout = 3.seconds.dilated
      val host = "pekko.example.org"
      val defaults = ServerSettings(system).withEnableHttp2(true)
      val settings = defaults.withTimeouts(defaults.timeouts.withIdleTimeout(Duration.Inf))
        .mapWebsocketSettings(_.withCloseTimeout(1.hour))
      val binding = Await.result(
        Http().newServerAt("127.0.0.1", 0).withSettings(settings)
          .enableHttps(ExampleHttpContexts.exampleServerContext)
          .bindSync(_.attribute(webSocketUpgrade).get.handleMessages(Flow[Message])),
        timeout)

      try {
        val port = binding.localAddress.getPort
        val engine = ExampleHttpContexts.exampleClientContext.engineCreator(Some((host, port)))
        val params = engine.getSSLParameters
        params.setApplicationProtocols(Array("http/1.1"))
        engine.setSSLParameters(params)
        val clientTls = TLS(() => engine, TLSClosing.eagerClose)
        val request = ByteString(
          s"GET /close HTTP/1.1\r\nHost: $host:$port\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
          "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n", US_ASCII)
        val sendClose = Promise[SslTlsOutbound]()
        val sendPing = Promise[SslTlsOutbound]()
        val openingSource = Source.single[SslTlsOutbound](SendBytes(request))
        val controls = if (pingBeforeClose) openingSource.concat(Source.future(sendPing.future)) else openingSource
        val peer = controls.concat(Source.future(sendClose.future))
          // Keep the client plaintext input open so only the server can initiate TLS closure.
          .concat(Source.maybe[SslTlsOutbound])
          .via(clientTls.join(Tcp(system).outgoingConnection(binding.localAddress)))
          .runWith(TestSink[SslTlsInbound]())

        try peer.within(timeout) {
            val _ = peer.request(Long.MaxValue)
            def nextTlsData(): Option[ByteString] = peer.expectNextOrComplete() match {
              case Right(SessionBytes(_, data)) => Some(data)
              case Right(SessionTruncated)      => fail("Peer TLS ended without a close notification")
              case Left(_)                      => None
            }

            val headerEnd = ByteString("\r\n\r\n")
            var opening = ByteString.empty
            while (!opening.endsWith(headerEnd)) {
              opening ++= nextTlsData().getOrElse(fail("TLS closed before the WebSocket upgrade"))
              opening.size should be <= 4096
            }
            opening.utf8String should startWith("HTTP/1.1 101 ")
            opening.utf8String.linesIterator.map(_.span(_ != ':')).collectFirst {
              case (name, value) if name.equalsIgnoreCase("Sec-WebSocket-Accept") => value.drop(1).trim
            } shouldBe Some("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")
            engine.getApplicationProtocol shouldBe "http/1.1"

            def expectControl(expected: ByteString, name: String): Unit = {
              var reply = ByteString.empty
              while (reply.size < expected.size)
                reply ++= nextTlsData().getOrElse(fail(s"TLS closed before the complete WebSocket $name"))
              withClue(s"WebSocket $name: ") { reply shouldBe expected }
            }

            // RFC 6455 sections 5.5.2–5.5.3: a Pong carries the same payload. Wait before sending anything else.
            if (pingBeforeClose) {
              val ping = ByteString(0x31, 0x00, 0x7F)
              sendPing.success(SendBytes(WSTestUtils.frame(Protocol.Opcode.Ping, ping, fin = true, mask = true)))
              expectControl(ByteString(0x8A, 0x03, 0x31, 0x00, 0x7F), "Pong")
            }
            sendClose.success(SendBytes(WSTestUtils.closeFrame(Protocol.CloseCodes.Regular, mask = true)))
            expectControl(ByteString(0x88, 0x02, 0x03, 0xE8), "Close reply")
            nextTlsData() shouldBe None
          }
        finally {
          val _ = peer.cancel()
        }
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }

    "negotiate the second offered subprotocol over a loopback WebSocket connection" in Utils.assertAllStagesStopped {
      val timeout = 3.seconds.dilated
      val host = "127.0.0.1"
      val offered = Promise[Seq[String]]()
      val bindingFuture = Http().newServerAt(host, 0).bindSync { request =>
        val upgrade = request.attribute(webSocketUpgrade).get
        val protocols = upgrade.requestedProtocols
        val _ = offered.trySuccess(protocols)
        upgrade.handleMessages(Flow[Message], protocols.find(_ == "echo"))
      }
      val binding = Await.result(bindingFuture, timeout)

      try {
        val outgoing =
          Source.single[Message](TextMessage("subprotocol echo")).concatMat(Source.maybe[Message])(Keep.right)
        val client = Flow.fromSinkAndSourceMat(TestSink[Message](), outgoing)(Keep.both)
        val request = WebSocketRequest(
          s"ws://$host:${binding.localAddress.getPort}/echo",
          extraHeaders = Nil,
          subprotocols = Seq("chat", "echo"))
        val (upgrade, (incoming, finish)) = Http().singleWebSocketRequest(request, client)

        try {
          Await.result(upgrade, timeout) match {
            case ValidUpgrade(response, chosenSubprotocol) =>
              response.status shouldBe StatusCodes.SwitchingProtocols
              response.headers.filter(_.is("sec-websocket-protocol")).map(_.value) shouldBe Seq("echo")
              chosenSubprotocol shouldBe Some("echo")
            case other => fail(s"Expected a WebSocket upgrade, got $other")
          }
          Await.result(offered.future, timeout) shouldBe Seq("chat", "echo")
          val echoed = incoming.requestNext().asTextMessage.asScala.toStrict(timeout)
          Await.result(echoed, timeout).text shouldBe "subprotocol echo"

          finish.trySuccess(None) shouldBe true
          incoming.request(1).expectComplete()
        } finally {
          val _ = finish.trySuccess(None)
        }
      } finally Await.result(binding.terminate(1.second.dilated), timeout)
    }

    "negotiate managed compression and echo successive text messages over a loopback connection" in
    Utils.assertAllStagesStopped {
      val clientSettings = ClientConnectionSettings("pekko.http.client.websocket.compression.max-allocation = 64")
      val managedClient = clientSettings.withWebsocketSettings(
        clientSettings.websocketSettings.withClientCompressionEnabled(true))
      withManagedCompressionEchoServer { (uri, timeout) =>
        val incoming = Flow[Message]
          .mapAsync(1) {
            case text: TextMessage => text.toStrict(timeout)
            case other             => fail(s"Expected a text echo, got $other")
          }
          .toMat(Sink.queue[TextMessage.Strict]())(Keep.right)
        val outgoing = Source.queue[Message](1)
        val client = Flow.fromSinkAndSourceCoupledMat(incoming, outgoing)(Keep.both)
        val (upgrade, (echoes, sends)) = Http().singleWebSocketRequest(
          WebSocketRequest(uri),
          client,
          settings = managedClient)

        try {
          val result = Await.result(upgrade, timeout)
          result shouldBe a[ValidUpgrade]
          val extensions = result.response.header[`Sec-WebSocket-Extensions`]
          extensions.map(_.extensions.map(_.name)) shouldBe Some(Seq("permessage-deflate"))

          // Observe each echo before sending the next message on the same connection.
          for (text <- List("first loopback echo", "second loopback echo")) {
            sends.offer(TextMessage(text)) shouldBe QueueOfferResult.Enqueued
            Await.result(echoes.pull(), timeout).map(_.text) shouldBe Some(text)
          }
        } finally {
          sends.complete()
          echoes.cancel()
        }
      }
    }

    "echo without compression over TCP when the server declines the client offer" in Utils.assertAllStagesStopped {
      val timeout = 3.seconds.dilated
      val host = "127.0.0.1"
      val offer = Promise[Seq[String]]()
      val settings = ServerSettings("pekko.http.server.websocket.compression.enabled = on")
      val binding = Await.result(Http().newServerAt(host, 0).withSettings(settings).bindSync { request =>
          val _ = offer.trySuccess(request.header[`Sec-WebSocket-Extensions`].toList.flatMap(_.extensions.map(_.name)))
          request.attribute(webSocketUpgrade).get.handleMessages(Flow[Message], None, compressionEnabled = false)
        }, timeout)

      try {
        val defaults = ClientConnectionSettings(system)
        val managedClient =
          defaults.withWebsocketSettings(defaults.websocketSettings.withClientCompressionEnabled(true))
        val text = "uncompressed loopback echo"
        val outgoing = Source.single[Message](TextMessage(text)).concatMat(Source.maybe[Message])(Keep.right)
        val client = Flow.fromSinkAndSourceMat(TestSink[Message](), outgoing)(Keep.both)
        val (upgrade, (incoming, finish)) = Http().singleWebSocketRequest(
          WebSocketRequest(s"ws://$host:${binding.localAddress.getPort}/echo"),
          client,
          settings = managedClient)

        try {
          val result = Await.result(upgrade, timeout)
          result shouldBe a[ValidUpgrade]
          result.response.status shouldBe StatusCodes.SwitchingProtocols
          Await.result(offer.future, timeout) shouldBe Seq("permessage-deflate")
          // RFC 6455 §4.2.2 and RFC 7692 §5: a declined extension is omitted from the successful upgrade.
          result.response.headers.filter(_.is("sec-websocket-extensions")) shouldBe empty
          val echoed = incoming.requestNext().asTextMessage.asScala.toStrict(timeout)
          Await.result(echoed, timeout).text shouldBe text

          finish.success(None)
          incoming.request(1).expectComplete()
        } finally {
          val _ = finish.trySuccess(None)
        }
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }

    "negotiate managed compression through the Java client settings" in Utils.assertAllStagesStopped {
      withManagedCompressionEchoServer { (uri, timeout) =>
        val greeting = "Java loopback echo"
        val settings = jhttp.settings.ClientConnectionSettings.create(system)
        val managedClient = settings.withWebsocketSettings(
          settings.getWebsocketSettings.withClientCompressionEnabled(true))
        val incoming = Flow[jhttp.model.ws.Message]
          .mapAsync(1)(_.asTextMessage.toStrict(timeout.toMillis, materializer).asScala)
          .toMat(Sink.head[TextMessage.Strict])(Keep.right)
        val outgoing = Source.single[jhttp.model.ws.Message](jhttp.model.ws.TextMessage.create(greeting))
          .concat(Source.maybe[jhttp.model.ws.Message])
        val client = Flow.fromSinkAndSourceCoupledMat(incoming, outgoing)(Keep.left).asJava[jhttp.model.ws.Message]
        val opened = jhttp.Http.get(system).singleWebSocketRequest(
          jhttp.model.ws.WebSocketRequest.create(uri),
          client,
          jhttp.ConnectionContext.noEncryption(),
          java.util.Optional.empty[InetSocketAddress](),
          managedClient,
          system.log,
          materializer)

        val result = Await.result(opened.first.asScala, timeout)
        result.isValid shouldBe true
        result.response.status().intValue() shouldBe 101
        result.response.protocol() shouldBe jhttp.model.HttpProtocols.HTTP_1_1
        val extensions = result.response.getHeaders().asScala.iterator
          .filter(_.is("sec-websocket-extensions")).map(_.value()).toVector
        extensions shouldBe Vector("permessage-deflate")
        Await.result(opened.second, timeout).getStrictText shouldBe greeting
      }
    }

    "send back 100 elements and then terminate without error even when not ordinarily closed" in
    Utils.assertAllStagesStopped {
      val N = 100

      val handler = Flow.fromGraph(GraphDSL.create() { implicit b =>
        val merge = b.add(Merge[Int](2))

        // convert to int so we can connect to merge
        val mapMsgToInt = b.add(Flow[Message].map(_ => -1))
        val mapIntToMsg = b.add(Flow[Int].map(x => TextMessage.Strict(s"Sending: $x")))

        // source we want to use to send message to the connected websocket sink
        val rangeSource = b.add(Source(1 to N))

        mapMsgToInt ~> merge // this part of the merge will never provide msgs
        rangeSource ~> merge ~> mapIntToMsg

        FlowShape(mapMsgToInt.in, mapIntToMsg.out)
      })

      val bindingFuture = Http().newServerAt("localhost", 0).bindSync {
        _.attribute(webSocketUpgrade).get.handleMessages(handler, None)
      }
      val binding = Await.result(bindingFuture, 3.seconds.dilated)
      val myPort = binding.localAddress.getPort

      @volatile var messages = 0
      val (switch, completion) =
        Source.maybe
          .viaMat {
            Http().webSocketClientLayer(WebSocketRequest("ws://localhost:" + myPort))
              .atop(TLSPlacebo())
              // the resource leak of #19398 existed only for severed websocket connections
              .atopMat(KillSwitches.singleBidi[ByteString, ByteString])(Keep.right)
              .join(Tcp(system).outgoingConnection(new InetSocketAddress("localhost", myPort), halfClose = true))
          }(Keep.right)
          .toMat(Sink.foreach(_ => messages += 1))(Keep.both)
          .run()
      eventually(messages should ===(N))
      // breaker should have been fulfilled long ago
      switch.shutdown()
      completion.futureValue

      binding.unbind()
    }

    "terminate the handler flow with an error when the connection is aborted" in Utils.assertAllStagesStopped {
      val handlerTermination = Promise[Done]()

      val handler = Flow[Message]
        .watchTermination(Keep.right)
        .mapMaterializedValue(handlerTermination.completeWith(_))
        .map(m => TextMessage.Strict(s"Echo [${m.asTextMessage.getStrictText}]"))

      val bindingFuture =
        Http().newServerAt("localhost", 0).bindSync(_.attribute(webSocketUpgrade).get.handleMessages(handler, None))
      val binding = Await.result(bindingFuture, 3.seconds.dilated)
      val myPort = binding.localAddress.getPort

      val clientMessageOut = TestPublisher.probe[Message]()
      val clientMessageIn = TestSubscriber.probe[Message]()

      val switch =
        Source.fromPublisher(clientMessageOut)
          .viaMat {
            Http().webSocketClientLayer(WebSocketRequest("ws://localhost:" + myPort))
              .atop(TLSPlacebo())
              .atopMat(KillSwitches.singleBidi[ByteString, ByteString])(Keep.right)
              .join(Tcp(system).outgoingConnection(new InetSocketAddress("localhost", myPort), halfClose = true))
          }(Keep.right)
          .toMat(Sink.fromSubscriber(clientMessageIn))(Keep.left)
          .run()

      // simulate message exchange to make sure handler has been installed
      clientMessageOut.sendNext(TextMessage("Test"))
      clientMessageIn.requestNext(TextMessage("Echo [Test]"))

      switch.abort(new IllegalStateException("Connection aborted"))

      // Should fail, not complete:
      handlerTermination.future.failed.futureValue

      binding.unbind()
    }

  }

  "A websocket client" should {
    "send a configured unsolicited Pong over TLS" in Utils.assertAllStagesStopped {
      val timeout = 5.seconds.dilated
      val hostname = "pekko.example.org"
      val payload = ByteString(0x50, 0x00, 0x7F, 0x80, 0xFF)
      val peer = TestSubscriber.probe[FrameEvent]()
      val sendClose = Promise[FrameEvent]()
      val serverSettings = ServerSettings(system).withEnableHttp2(false)
      val binding = Await.result(Http().newServerAt("127.0.0.1", 0).withSettings(serverSettings)
          .enableHttps(ExampleHttpContexts.exampleServerContext).bindSync { request =>
            val flow = Flow.fromSinkAndSource(Sink.fromSubscriber(peer), Source.future(sendClose.future))
            request.attribute(webSocketUpgrade).get.asInstanceOf[UpgradeToWebSocketLowLevel]
              .handleFrames(flow, subprotocol = None, compressionEnabled = false)
          }, timeout)

      try {
        val defaults = ClientConnectionSettings(system)
          .withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress))
        val settings = defaults.withWebsocketSettings(defaults.websocketSettings
          .withPeriodicKeepAliveMode("pong")
          .withPeriodicKeepAliveMaxIdle(100.millis.dilated)
          .withPeriodicKeepAliveData(() => payload))
        val app = Flow.fromSinkAndSourceMat(Sink.ignore, Source.maybe[Message])(Keep.both)
        val (upgrade, (incoming, finish)) = Http().singleWebSocketRequest(
          WebSocketRequest(s"wss://$hostname:${binding.localAddress.getPort}/"), app,
          connectionContext = ExampleHttpContexts.exampleClientContext, settings = settings)

        try {
          val response = Await.result(upgrade, timeout)
          response shouldBe a[ValidUpgrade]
          response.response.status shouldBe StatusCodes.SwitchingProtocols

          peer.within(timeout) {
            // RFC 6455 sections 5.3, 5.5 and 5.5.3 allow an unsolicited Pong;
            // a client control frame must still be masked and unfragmented.
            val start = peer.requestNext() match {
              case frame: FrameStart => frame
              case other             => fail(s"Expected a client WebSocket frame start, got $other")
            }
            start.header.opcode shouldBe Protocol.Opcode.Pong
            start.header.fin shouldBe true
            start.header.length shouldBe payload.length.toLong
            val mask = start.header.mask.getOrElse(fail("Expected a masked client Pong"))
            var data = start.data
            var complete = start.lastPart
            while (!complete) peer.requestNext() match {
              case FrameData(part, last) =>
                data ++= part
                complete = last
              case other => fail(s"Expected the rest of the client Pong, got $other")
            }
            val decoded = ByteString.fromArray(data.zipWithIndex.map { case (octet, index) =>
              (octet ^ (mask >>> (24 - (index % 4) * 8))).toByte
            }.toArray)
            decoded shouldBe payload
          }

          // Allow any already queued heartbeat while the peer starts normal close.
          val _ = peer.request(Long.MaxValue)
          sendClose.success(FrameEvent.closeFrame(Protocol.CloseCodes.Regular))
          Await.result(incoming, timeout) shouldBe Done
        } finally {
          val _ = finish.trySuccess(None)
          peer.cancel()
        }
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }

    "answer a nonempty WebSocket Ping over TLS without application data on the client" in Utils.assertAllStagesStopped {
      val timeout = 5.seconds.dilated
      val hostname = "pekko.example.org"
      val ping = ByteString(0x42, 0x00, 0x7F)
      val peer = TestSubscriber.probe[FrameEvent]()
      val sendPing = Promise[FrameEvent]()
      val sendClose = Promise[FrameEvent]()
      val serverSettings = ServerSettings(system).withEnableHttp2(false)
      val binding = Await.result(Http().newServerAt("127.0.0.1", 0).withSettings(serverSettings)
          .enableHttps(ExampleHttpContexts.exampleServerContext).bindSync { request =>
            val flow = Flow.fromSinkAndSource(Sink.fromSubscriber(peer),
              Source.future(sendPing.future).concat(Source.future(sendClose.future)))
            request.attribute(webSocketUpgrade).get.asInstanceOf[UpgradeToWebSocketLowLevel]
              .handleFrames(flow, subprotocol = None, compressionEnabled = false)
          }, timeout)

      try {
        val settings = ClientConnectionSettings(system)
          .withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress))
        val app = Flow.fromSinkAndSourceMat(Sink.ignore, Source.maybe[Message])(Keep.both)
        val (upgrade, (incoming, finish)) = Http().singleWebSocketRequest(
          WebSocketRequest(s"wss://$hostname:${binding.localAddress.getPort}/"), app,
          connectionContext = ExampleHttpContexts.exampleClientContext, settings = settings)

        try peer.within(timeout) {
            val response = Await.result(upgrade, timeout)
            response shouldBe a[ValidUpgrade]
            response.response.status shouldBe StatusCodes.SwitchingProtocols

            def expectMaskedControl(opcode: Protocol.Opcode, expected: ByteString): Unit = {
              val start = peer.requestNext() match {
                case frame: FrameStart => frame
                case other             => fail(s"Expected a WebSocket frame start, got $other")
              }
              start.header.opcode shouldBe opcode
              start.header.fin shouldBe true
              (start.header.rsv1 || start.header.rsv2 || start.header.rsv3) shouldBe false
              start.header.length shouldBe expected.length.toLong
              val mask = start.header.mask.getOrElse(fail(s"Expected a masked client $opcode"))
              var data = start.data
              while (data.size < expected.size) peer.requestNext() match {
                case FrameData(part, _) => data ++= part
                case other              => fail(s"Expected more client $opcode payload, got $other")
              }
              val decoded = ByteString.fromArray(data.zipWithIndex.map { case (octet, index) =>
                (octet ^ (mask >>> (24 - (index & 3) * 8))).toByte
              }.toArray)
              withClue(s"WebSocket $opcode: ") { decoded shouldBe expected }
            }

            // The low-level peer receives the mask and the raw payload. The production client must generate the Pong.
            sendPing.success(FrameEvent.fullFrame(Protocol.Opcode.Ping, None, ping, fin = true))
            expectMaskedControl(Protocol.Opcode.Pong, ping)
            finish.success(None)
            expectMaskedControl(Protocol.Opcode.Close, ByteString(0x03, 0xE8))
            sendClose.success(FrameEvent.closeFrame(Protocol.CloseCodes.Regular))
            Await.result(incoming, timeout) shouldBe Done
          }
        finally {
          val _ = finish.trySuccess(None)
          peer.cancel()
        }
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }

    "reply to a Ping over TLS while both directions have unfinished WebSocket messages" in
    Utils.assertAllStagesStopped {
      val timeout = 5.seconds.dilated
      val hostname = "pekko.example.org"
      val ping = ByteString("ping")
      val peer = TestSubscriber.probe[FrameEvent]()
      val sendInitial = Promise[List[FrameEvent]]()
      val sendContinuation = Promise[FrameEvent]()
      val sendClose = Promise[FrameEvent]()
      val clientTail = Promise[ByteString]()
      val serverSettings = ServerSettings(system).withEnableHttp2(false)
      val binding = Await.result(Http().newServerAt("127.0.0.1", 0).withSettings(serverSettings)
          .enableHttps(ExampleHttpContexts.exampleServerContext).bindSync { request =>
            val frames = Source.future(sendInitial.future).mapConcat(identity)
              .concat(Source.future(sendContinuation.future)).concat(Source.future(sendClose.future))
            val flow = Flow.fromSinkAndSource(Sink.fromSubscriber(peer), frames)
            request.attribute(webSocketUpgrade).get.asInstanceOf[UpgradeToWebSocketLowLevel]
              .handleFrames(flow, subprotocol = None, compressionEnabled = false)
          }, timeout)

      try {
        val settings = ClientConnectionSettings(system)
          .withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress))
        val binary = BinaryMessage(Source.single(ByteString("c")).concat(Source.future(clientTail.future)))
        val outgoing = Source.single[Message](binary).concatMat(Source.maybe[Message])(Keep.right)
        val received = Flow[Message].mapAsync(1)(_.asTextMessage.asScala.toStrict(timeout))
          .toMat(TestSink[TextMessage.Strict]())(Keep.right)
        val app = Flow.fromSinkAndSourceMat(received, outgoing)(Keep.both)
        val (upgrade, (incoming, finish)) = Http().singleWebSocketRequest(
          WebSocketRequest(s"wss://${hostname}:${binding.localAddress.getPort}/"), app,
          connectionContext = ExampleHttpContexts.exampleClientContext, settings = settings)

        try {
          Await.result(upgrade, timeout) shouldBe a[ValidUpgrade]
          peer.within(timeout) {
            def readMaskedFrame(opcode: Protocol.Opcode): (Boolean, ByteString) = {
              val start = peer.requestNext() match {
                case frame: FrameStart => frame
                case other             => fail(s"Expected a WebSocket frame start, got $other")
              }
              start.header.opcode shouldBe opcode
              val mask = start.header.mask.getOrElse(fail(s"Expected a masked client $opcode"))
              var data = start.data
              while (data.size < start.header.length) peer.requestNext() match {
                case FrameData(part, _) => data ++= part
                case other              => fail(s"Expected more client $opcode payload, got $other")
              }
              data.size.toLong shouldBe start.header.length
              val payload = ByteString.fromArray(data.zipWithIndex.map { case (octet, index) =>
                (octet ^ (mask >>> (24 - (index & 3) * 8))).toByte
              }.toArray)
              (start.header.fin, payload)
            }

            val (firstFin, first) = readMaskedFrame(Protocol.Opcode.Binary)
            firstFin shouldBe false
            first shouldBe ByteString("c")
            incoming.request(1)
            // RFC 6455 sections 5.4 and 5.6 allow this split UTF-8 scalar and the interleaved Ping.
            sendInitial.success(List(
              FrameEvent.fullFrame(Protocol.Opcode.Text, None, ByteString("peer-") ++ ByteString(0xE2), fin = false),
              FrameEvent.fullFrame(Protocol.Opcode.Ping, None, ping, fin = true)))

            // Neither side can end its data message until the peer has read the Pong.
            readMaskedFrame(Protocol.Opcode.Pong) shouldBe ((true, ByteString("ping")))
            sendContinuation.success(
              FrameEvent.fullFrame(Protocol.Opcode.Continuation, None, ByteString(0x82, 0xAC) ++ ByteString("-tail"),
                fin = true))
            clientTail.success(ByteString("lient-payload"))

            var clientData = first
            var clientFin = false
            while (!clientFin) {
              val (fin, data) = readMaskedFrame(Protocol.Opcode.Continuation)
              clientData ++= data
              clientFin = fin
            }
            clientData shouldBe ByteString("client-payload")
            incoming.expectNext(TextMessage.Strict("peer-€-tail"))

            finish.success(None)
            val _ = readMaskedFrame(Protocol.Opcode.Close)
            sendClose.success(FrameEvent.closeFrame(Protocol.CloseCodes.Regular))
            incoming.request(1).expectComplete()
          }
        } finally {
          val _ = clientTail.trySuccess(ByteString.empty)
          val _ = finish.trySuccess(None)
          try incoming.cancel()
          finally peer.cancel()
        }
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }

    "fail the materialized future if the request fails" in {
      val flow = Http().webSocketClientFlow(
        WebSocketRequest("ws://127.0.0.1:65535/no/server/here"),
        settings = ClientConnectionSettings(system).withConnectingTimeout(250.millis.dilated))

      val future = Source.maybe[Message].viaMat(flow)(Keep.right).to(Sink.ignore).run()
      import system.dispatcher
      whenReady(future.map(r => Success(r)).recover { case ex => Failure(ex) }) { resTry =>
        resTry.isFailure should ===(true)
        resTry.failed.get.getMessage should ===("Connection failed.")
      }
    }
  }

  // A non-cancelling read branch observes real TCP EOF independently of the WebSocket application's completion.
  private def tcpWithReadObserver[Mat](address: InetSocketAddress, sink: Sink[ByteString, Mat])
      : Flow[ByteString, ByteString, Mat] =
    Flow.fromGraph(GraphDSL.createGraph(sink) { implicit builder => observer =>
      val tcp = builder.add(Tcp(system).outgoingConnection(address, halfClose = true))
      val reads = builder.add(Broadcast[ByteString](2, eagerCancel = false))
      tcp.out      ~> reads.in
      reads.out(1) ~> observer
      FlowShape(tcp.in, reads.out(0))
    })
}
