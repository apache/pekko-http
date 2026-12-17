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

package org.apache.pekko.http.impl.engine.ws

import scala.concurrent.{ Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.{ ConfigurationException, Done }
import pekko.actor.ActorSystem
import pekko.http.impl.settings.WebSocketSettingsImpl
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.{ ClientTransport, Http }
import pekko.http.scaladsl.model.AttributeKeys.webSocketUpgrade
import pekko.http.scaladsl.model.StatusCodes
import pekko.http.scaladsl.model.ws.{ BinaryMessage, Message, PeerClosedConnectionException, WebSocketRequest }
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ServerSettings }
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source }
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.stream.{ Attributes, FlowShape, Inlet, Outlet }
import pekko.util.ByteString

import com.typesafe.config.ConfigFactory
import org.scalatest.Inside

class WebSocketFramePayloadLimitSpec extends PekkoSpecWithMaterializer() with Inside {
  private val receiverLimit = 125L // Smallest supported limit; all control frames still fit.
  private val overLimitMessage = BinaryMessage(ByteString("a" * (receiverLimit.toInt + 1)))

  "The incoming WebSocket frame payload limit" must {
    "keep distinct settings for clients and servers without changing the unlimited defaults" in {
      val defaultConfig = system.settings.config
      val client = ClientConnectionSettings(defaultConfig).websocketSettings
      val server = ServerSettings(defaultConfig).websocketSettings
      client.maxInboundFramePayloadLength shouldBe Long.MaxValue
      server.maxInboundFramePayloadLength shouldBe Long.MaxValue

      val configured = ConfigFactory.parseString("""
        pekko.http.client.websocket.max-inbound-frame-payload-length = 256
        pekko.http.server.websocket.max-inbound-frame-payload-length = 512
      """).withFallback(defaultConfig)
      ClientConnectionSettings(configured).websocketSettings.maxInboundFramePayloadLength shouldBe 256L
      ServerSettings(configured).websocketSettings.maxInboundFramePayloadLength shouldBe 512L

      val oldClientConfig = defaultConfig.getConfig("pekko.http.client.websocket")
        .withoutPath("max-inbound-frame-payload-length")
      WebSocketSettingsImpl.client(oldClientConfig).maxInboundFramePayloadLength shouldBe Long.MaxValue
    }

    "enforce the 125-byte minimum for the setter and both configuration paths" in {
      val key = "max-inbound-frame-payload-length"
      val client = ClientConnectionSettings(system).websocketSettings
      client.withMaxInboundFramePayloadLength(125L).maxInboundFramePayloadLength shouldBe 125L
      intercept[IllegalArgumentException](client.withMaxInboundFramePayloadLength(124L)).getMessage should include(key)

      val clientKey = s"pekko.http.client.websocket.$key"
      val serverKey = s"pekko.http.server.websocket.$key"
      ClientConnectionSettings(s"$clientKey = 125").websocketSettings.maxInboundFramePayloadLength shouldBe 125L
      ServerSettings(s"$serverKey = 125").websocketSettings.maxInboundFramePayloadLength shouldBe 125L
      intercept[ConfigurationException](ClientConnectionSettings(s"$clientKey = 124")).getMessage should include(key)
      intercept[ConfigurationException](ServerSettings(s"$serverKey = 124")).getMessage should include(key)
    }

    "retain the limit and client completion Close when copying settings" in {
      val server = ServerSettings(system).websocketSettings.withMaxInboundFramePayloadLength(512L)
      server.withLogFrames(true).maxInboundFramePayloadLength shouldBe 512L

      val client = ClientConnectionSettings(system).websocketSettings
      val limitFirst = client.withMaxInboundFramePayloadLength(512L).withClientCompletionClose(1001, "leaving")
      val closeFirst = client.withClientCompletionClose(1001, "leaving").withMaxInboundFramePayloadLength(512L)
      val settings = closeFirst.asInstanceOf[WebSocketSettingsImpl]
      val legacyCopy = settings.copy(
        settings.randomFactory,
        settings.periodicKeepAliveMode,
        settings.periodicKeepAliveMaxIdle,
        settings.periodicKeepAliveData,
        true,
        settings.compression,
        settings.receiveIdleTimeout,
        settings.sendIdleTimeout,
        settings.closeTimeout,
        settings.openingTimeout)
      for (updated <- List(limitFirst, closeFirst, legacyCopy)) {
        updated.maxInboundFramePayloadLength shouldBe 512L
        updated.clientCompletionCloseCode shouldBe Some(1001)
        updated.clientCompletionCloseReason shouldBe Some("leaving")
      }
    }

    "stream an ordinary frame at the limit without waiting for its full payload" in {
      val payload = ByteString("a" * 256)
      val frame = FrameEvent.fullFrame(Protocol.Opcode.Binary, None, payload, fin = true)
      val bytes = Source.single(frame).via(new FrameEventRenderer).runWith(Sink.head).futureValue
      val split = bytes.length - 20
      val (source, sink) = TestSource[ByteString]()
        .via(FrameEventParserStage.withPayloadLimit(payload.length.toLong))
        .toMat(TestSink[FrameEvent]())(Keep.both)
        .run()

      sink.request(2)
      source.sendNext(bytes.take(split))
      sink.expectNext(FrameStart(frame.header, payload.dropRight(20)))
      source.sendNext(bytes.drop(split))
      sink.expectNext(FrameData(payload.takeRight(20), lastPart = true))
      source.sendComplete()
      sink.expectComplete()
    }

    "deliver application messages with both receiver limits enabled" in {
      val server = ServerSettings(system)
        .mapWebsocketSettings(_.withMaxInboundFramePayloadLength(512))
      val clientDefaults = ClientConnectionSettings(system)
      val client = clientDefaults.withWebsocketSettings(
        clientDefaults.websocketSettings.withMaxInboundFramePayloadLength(256))
      val http = Http()
      val binding = http.newServerAt("127.0.0.1", 0).withSettings(server).bindSync {
        _.attribute(webSocketUpgrade).get.handleMessages(Flow[Message], None)
      }.futureValue
      try {
        val payload = ByteString("a" * 256)
        val exchange = http.webSocketClientFlow(
          WebSocketRequest(s"ws://127.0.0.1:${binding.localAddress.getPort}"), settings = client)
        val (upgrade, echo) = Source.single[Message](BinaryMessage(payload))
          .concat(Source.maybe[Message])
          .viaMat(exchange)(Keep.right)
          .toMat(Sink.head[Message])(Keep.both)
          .run()
        upgrade.futureValue.response.status shouldBe StatusCodes.SwitchingProtocols
        echo.futureValue.asBinaryMessage.asScala.toStrict(3.seconds).futureValue.data shouldBe payload
      } finally binding.unbind().futureValue
    }

    "send close status 1009 to the client when the server's frame limit is exceeded" in {
      val http = Http()
      val server = ServerSettings(system)
        .mapWebsocketSettings(_.withMaxInboundFramePayloadLength(receiverLimit))
      val binding = http.newServerAt("127.0.0.1", 0).withSettings(server).bindSync {
        _.attribute(webSocketUpgrade).get.handleMessages(Flow[Message], None)
      }.futureValue
      try {
        val peerReadEof = Promise[Done]()
        val defaults = ClientConnectionSettings(system).withIdleTimeout(Duration.Inf)
        // A local close timer must not end the read before the peer's EOF.
        val settings = defaults.withWebsocketSettings(defaults.websocketSettings.withCloseTimeout(1.hour))
          .withTransport(observeTcpReadEof(peerReadEof))
        val client = http.webSocketClientFlow(
          WebSocketRequest(s"ws://127.0.0.1:${binding.localAddress.getPort}"), settings = settings)
        val ((send, upgrade), received) = TestSource[Message]()
          .viaMat(client)(Keep.both)
          .toMat(Sink.ignore)(Keep.both)
          .run()
        upgrade.futureValue.response.status shouldBe StatusCodes.SwitchingProtocols
        send.sendNext(overLimitMessage)
        inside(received.failed.futureValue) {
          case close: PeerClosedConnectionException => close.closeCode shouldBe 1009
        }
        // Do not complete the application source or terminate the binding before the TCP read ends.
        peerReadEof.future.futureValue shouldBe Done
      } finally binding.terminate(1.second).futureValue
    }

    "send close status 1009 to the server when the client's frame limit is exceeded" in {
      val http = Http()
      val serverObservedClose = Promise[Done]()
      val serverOutgoingClosed = Promise[Done]()
      val outgoing = Source.single[Message](overLimitMessage)
        .concat(Source.maybe[Message])
        .watchTermination { (_, done) =>
          val _ = serverOutgoingClosed.completeWith(done)
          pekko.NotUsed
        }
      val app = Flow.fromSinkAndSourceMat(Sink.ignore, outgoing)(Keep.left).mapMaterializedValue { done =>
        val _ = serverObservedClose.completeWith(done)
      }
      val binding = http.newServerAt("127.0.0.1", 0).bindSync {
        _.attribute(webSocketUpgrade).get.handleMessages(app, None)
      }.futureValue
      try {
        val defaults = ClientConnectionSettings(system)
        val settings = defaults.withWebsocketSettings(
          defaults.websocketSettings.withMaxInboundFramePayloadLength(receiverLimit))
        val client = http.webSocketClientFlow(
          WebSocketRequest(s"ws://127.0.0.1:${binding.localAddress.getPort}"), settings = settings)
        val ((send, upgrade), received) = TestSource[Message]()
          .viaMat(client)(Keep.both)
          .toMat(Sink.ignore)(Keep.both)
          .run()
        upgrade.futureValue.response.status shouldBe StatusCodes.SwitchingProtocols
        inside(serverObservedClose.future.failed.futureValue) {
          case close: PeerClosedConnectionException => close.closeCode shouldBe 1009
        }
        received.failed.futureValue shouldBe a[FramePayloadLimitExceeded]
        serverOutgoingClosed.future.futureValue shouldBe Done
        send.expectCancellation()
      } finally binding.terminate(1.second).futureValue
    }

    "send close status 1002 rather than 1009 for an oversized control frame" in {
      for ((limit, payloadSize) <- Seq(receiverLimit -> 126, 256L -> 300)) {
        val settings = ServerSettings(system).websocketSettings.withMaxInboundFramePayloadLength(limit)
        val pingBytes = renderFrames(
          FrameEvent.fullFrame(Protocol.Opcode.Ping, Some(0), ByteString("p" * payloadSize), fin = true))
        val stack = WebSocket.framing(limit)
          .atop(WebSocket.stack(serverSide = true, settings, system.log))
          .join(Flow[Message])
        val frames = Source.single(pingBytes)
          .concat(Source.maybe[ByteString])
          .via(stack)
          .via(FrameEventParser)
          .runWith(Sink.seq)
          .futureValue
        frames.size shouldBe 1
        frames.head match {
          case FrameStart(header, data) =>
            header.opcode shouldBe Protocol.Opcode.Close
            FrameEventParser.parseCloseCode(data) shouldBe Some((Protocol.CloseCodes.ProtocolError, ""))
          case other => fail(s"Expected Close FrameStart, got $other")
        }
      }
    }

    "deliver a fragmented message exceeding the per-frame limit when each frame is within the limit" in {
      val part1 = ByteString("a" * receiverLimit.toInt)
      val part2 = ByteString("b" * receiverLimit.toInt)
      val wireBytes = renderFrames(
        FrameEvent.fullFrame(Protocol.Opcode.Binary, Some(0), part1, fin = false),
        FrameEvent.fullFrame(Protocol.Opcode.Continuation, Some(0), part2, fin = true))
      val receivedMessage = Promise[ByteString]()
      val handler = Flow.fromSinkAndSource(
        Sink.head[Message].mapMaterializedValue { msgFuture =>
          val _ = receivedMessage.completeWith(
            msgFuture.flatMap(_.asBinaryMessage.asScala.toStrict(3.seconds)(materializer))(system.dispatcher)
              .map(_.data)(system.dispatcher))
          pekko.NotUsed
        },
        Source.maybe[Message])
      val settings = ServerSettings(system).websocketSettings.withMaxInboundFramePayloadLength(receiverLimit)
      val stack = WebSocket.framing(receiverLimit)
        .atop(WebSocket.stack(serverSide = true, settings, system.log))
        .join(handler)
      val (netIn, netOut) = TestSource[ByteString]()
        .via(stack)
        .toMat(TestSink[ByteString]())(Keep.both)
        .run()
      try {
        netOut.request(1)
        netIn.sendNext(wireBytes)
        receivedMessage.future.futureValue shouldBe (part1 ++ part2)
      } finally {
        netIn.sendComplete()
        netOut.cancel()
      }
    }

    "preserve a peer close reply when an oversized frame arrives on the wire after peer close" in {
      val peerCloseBytes = renderFrames(
        FrameEvent.closeFrame(Protocol.CloseCodes.GoingAway, "peer leaving", mask = Some(0)))
      val oversizedFrameBytes = renderFrames(
        FrameEvent.fullFrame(Protocol.Opcode.Binary, Some(0), ByteString("a" * (receiverLimit.toInt + 1)), fin = true))
      val peerCloseObserved = Promise[Done]()
      val handler = Flow.fromSinkAndSource(
        Sink.ignore.mapMaterializedValue { done =>
          val _ = peerCloseObserved.completeWith(done)
          pekko.NotUsed
        },
        Source.maybe[Message])
      val settings = ServerSettings(system).websocketSettings.withMaxInboundFramePayloadLength(receiverLimit)
      val stack = WebSocket.framing(receiverLimit)
        .atop(WebSocket.stack(serverSide = true, settings, system.log))
        .join(handler)
      val (netIn, framesFuture) = TestSource[ByteString]()
        .via(stack)
        .via(FrameEventParser)
        .toMat(Sink.seq)(Keep.both)
        .run()
      netIn.sendNext(peerCloseBytes)
      peerCloseObserved.future.futureValue shouldBe Done
      netIn.sendNext(oversizedFrameBytes)
      val frames = framesFuture.futureValue
      frames.size shouldBe 1
      frames.head match {
        case FrameStart(header, data) =>
          header.opcode shouldBe Protocol.Opcode.Close
          FrameEventParser.parseCloseCode(data) shouldBe Some((Protocol.CloseCodes.GoingAway, "peer leaving"))
        case other => fail(s"Expected Close FrameStart, got $other")
      }
    }
  }

  private def renderFrames(frames: FrameStart*): ByteString =
    Source(frames.toVector).via(new FrameEventRenderer).runFold(ByteString.empty)(_ ++ _).futureValue

  private def observeTcpReadEof(result: Promise[Done]): ClientTransport = new ClientTransport {
    override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
        implicit actorSystem: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] =
      ClientTransport.TCP.connectTo(host, port, settings)(actorSystem)
        .via(new GraphStage[FlowShape[ByteString, ByteString]] {
          private val in = Inlet[ByteString]("ObserveTcpReadEof.in")
          private val out = Outlet[ByteString]("ObserveTcpReadEof.out")
          override val shape = FlowShape(in, out)

          override def createLogic(attributes: Attributes): GraphStageLogic =
            new GraphStageLogic(shape) with InHandler with OutHandler {
              override def onPush(): Unit = push(out, grab(in))
              override def onPull(): Unit = pull(in)

              override def onUpstreamFinish(): Unit = {
                val _ = result.trySuccess(Done)
                completeStage()
              }

              override def onUpstreamFailure(cause: Throwable): Unit = {
                val _ = result.tryFailure(cause)
                failStage(cause)
              }

              override def onDownstreamFinish(cause: Throwable): Unit = {
                val _ = result.tryFailure(new IllegalStateException("TCP read was cancelled before peer EOF", cause))
                super.onDownstreamFinish(cause)
              }

              setHandlers(in, out, this)
            }
        })
  }
}
