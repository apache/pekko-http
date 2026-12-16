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

import java.io.{ BufferedInputStream, DataInputStream }
import java.net.{ InetSocketAddress, ServerSocket, Socket }
import java.nio.charset.StandardCharsets.US_ASCII
import java.security.{ MessageDigest, SecureRandom }
import java.util.{ Base64, Locale }
import java.util.zip.{ DataFormatException, Deflater, Inflater }

import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.Using

import org.apache.pekko
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.AttributeKeys.webSocketUpgrade
import pekko.http.scaladsl.model.StatusCodes
import pekko.http.scaladsl.model.headers.`Sec-WebSocket-Extensions`
import pekko.http.scaladsl.model.ws.{ Message, TextMessage, ValidUpgrade, WebSocketRequest }
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ServerSettings }
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source }
import pekko.stream.testkit.Utils
import pekko.testkit._
import pekko.util.ByteString

class WebSocketNoContextTakeoverTcpSpec extends PekkoSpecWithMaterializer {
  private val timeout = 5.seconds.dilated
  private val host = "127.0.0.1"
  private val deflate = "permessage-deflate"
  private val negotiatedExtension = "permessage-deflate; client_no_context_takeover; server_no_context_takeover"
  private val trailer = ByteString(0x00, 0x00, 0xFF, 0xFF)
  private val maxMessageBytes = 1024
  private val random = new SecureRandom
  private val sharedText = (1 to 16).map(i => s"entry=$i; color=green; ").mkString
  private val messages = Vector(sharedText + "first", sharedText + "second")
  // Start with the "Hello" from RFC 7692 section 7.2.3.2. The next payload was generated with a raw zlib
  // compressor continuing from that message, so "Hello again" requires the first message's LZ77 history.
  private val firstHistoryPayload = ByteString(0xF2, 0x48, 0xCD, 0xC9, 0xC9, 0x07, 0x00)
  private val nextHistoryPayload = ByteString(0xF2, 0x00, 0x11, 0x0A, 0x89, 0xE9, 0x89, 0x99, 0x79, 0x00, 0x00)

  "WebSocket compression over TCP" must {
    "send independently decodable messages from the production server with both no-context parameters" in
    Utils.assertAllStagesStopped {
      withEchoServer(negotiatedExtension, preferNoClientContext = true) { peer =>
        for ((text, index) <- messages.zipWithIndex) {
          peer.sendCompressedText(text)
          withClue(s"server message ${index + 1}: ") {
            expectIndependentText(peer.readCompressedText(), text)
          }
        }
      }
    }

    "retain the client compression history across independently compressed server replies" in
    Utils.assertAllStagesStopped {
      withEchoServer("permessage-deflate; server_no_context_takeover", preferNoClientContext = false)(
        expectIndependentRepliesToHistoryDependentMessages)
    }

    "retain compression history across a complete compressed empty message" in Utils.assertAllStagesStopped {
      withEchoServer(deflate, preferNoClientContext = false) { peer =>
        // A complete empty message ends a message but adds no bytes to the sliding window (RFC 7692 §7.2.2).
        val emptyPayload = ByteString(0x00) // Empty DEFLATE block header, not an empty continuation frame.
        val sequence = Vector(firstHistoryPayload -> "Hello", emptyPayload -> "", nextHistoryPayload -> "Hello again")
        val inflater = new Inflater(true)
        try {
          for (((payload, text), index) <- sequence.zipWithIndex) {
            peer.sendCompressedTextPayload(payload)
            withClue(s"compressed server reply ${index + 1}: ") {
              expectInflatedText(inflater, peer.readCompressedText(), text)
            }
          }
        } finally inflater.end()
      }
    }

    "send independently decodable messages from the production client with both no-context parameters" in
    Utils.assertAllStagesStopped {
      Using.resource(new ServerSocket) { listener =>
        listener.bind(new InetSocketAddress(host, 0))
        listener.setSoTimeout(timeout.toMillis.toInt)
        val defaults = ClientConnectionSettings(system)
        val settings = defaults.withWebsocketSettings(defaults.websocketSettings.withClientCompressionEnabled(true))
        val outbound = Source(messages.map(text => TextMessage(text): Message)).concat(Source.maybe[Message])
        val app = Flow.fromSinkAndSourceCoupledMat(Sink.queue[Message](), outbound)(Keep.left)
        val (upgrade, incoming) = Http().singleWebSocketRequest(
          WebSocketRequest(s"ws://$host:${listener.getLocalPort}/"),
          app,
          settings = settings)

        try Using.resource(listener.accept()) { socket =>
            val peer = new Peer(socket, client = false)
            acceptClientUpgrade(peer, negotiatedExtension)
            val response = Await.result(upgrade, timeout)
            response shouldBe a[ValidUpgrade]
            response.response.status shouldBe StatusCodes.SwitchingProtocols
            val selected = response.response.header[`Sec-WebSocket-Extensions`].get.value()
            extensionTokens(selected) shouldBe extensionTokens(negotiatedExtension)

            for ((text, index) <- messages.zipWithIndex) {
              withClue(s"client message ${index + 1}: ") {
                expectIndependentText(peer.readCompressedText(), text)
              }
              peer.sendCompressedText(text)
              Await.result(incoming.pull(), timeout) match {
                case Some(message: TextMessage) => Await.result(message.toStrict(timeout), timeout).text shouldBe text
                case other                      => fail(s"Expected a text message, got $other")
              }
            }
            peer.closeHandshake()
            Await.result(incoming.pull(), timeout) shouldBe None
          }
        finally incoming.cancel()
      }
    }

    "retain the server compression history across independently compressed client replies" in
    Utils.assertAllStagesStopped {
      Using.resource(new ServerSocket) { listener =>
        listener.bind(new InetSocketAddress(host, 0))
        listener.setSoTimeout(timeout.toMillis.toInt)
        val defaults = ClientConnectionSettings(system)
        val settings = defaults.withWebsocketSettings(defaults.websocketSettings.withClientCompressionEnabled(true))
        val (upgrade, _) = Http().singleWebSocketRequest(
          WebSocketRequest(s"ws://$host:${listener.getLocalPort}/"),
          Flow[Message],
          settings = settings)

        Using.resource(listener.accept()) { socket =>
          val peer = new Peer(socket, client = false)
          val selected = "permessage-deflate; client_no_context_takeover"
          acceptClientUpgrade(peer, selected)
          val response = Await.result(upgrade, timeout)
          response shouldBe a[ValidUpgrade]
          val confirmed = response.response.header[`Sec-WebSocket-Extensions`].get.value()
          extensionTokens(confirmed) shouldBe extensionTokens(selected)

          expectIndependentRepliesToHistoryDependentMessages(peer)
          peer.closeHandshake()
        }
      }
    }
  }

  private def withEchoServer(extension: String, preferNoClientContext: Boolean)(verify: Peer => Unit): Unit = {
    val settings = ServerSettings(s"""
      pekko.http.server.websocket.compression {
        enabled = on
        permessage-deflate.allow-server-no-context = on
        permessage-deflate.preferred-client-no-context = $preferNoClientContext
      }
    """)
    val binding = Await.result(Http().newServerAt(host, 0).withSettings(settings).bindSync { request =>
        request.attribute(webSocketUpgrade).get.handleMessages(Flow[Message])
      }, timeout)

    try Using.resource(new Socket) { socket =>
        socket.connect(binding.localAddress, timeout.toMillis.toInt)
        val peer = new Peer(socket, client = true)
        val nonce = new Array[Byte](16)
        random.nextBytes(nonce)
        val key = Base64.getEncoder.encodeToString(nonce)
        peer.write(ByteString(
          s"GET / HTTP/1.1\r\nHost: $host:${binding.localAddress.getPort}\r\n" +
          s"Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n" +
          s"Sec-WebSocket-Key: $key\r\nSec-WebSocket-Extensions: $extension\r\n\r\n",
          US_ASCII))

        val headers = peer.readOpening()
        headers.head should startWith("HTTP/1.1 101 ")
        header(headers, "sec-websocket-accept") shouldBe accept(key)
        extensionTokens(header(headers, "sec-websocket-extensions")) shouldBe extensionTokens(extension)

        verify(peer)
        peer.closeHandshake()
      }
    finally Await.result(binding.terminate(1.second.dilated), timeout)
  }

  private def expectIndependentRepliesToHistoryDependentMessages(peer: Peer): Unit = {
    peer.sendCompressedTextPayload(firstHistoryPayload)
    withClue("first reply: ") {
      expectIndependentText(peer.readCompressedText(), "Hello")
    }
    // Finish the first echo before reusing the sender's history on the same connection.
    peer.sendCompressedTextPayload(nextHistoryPayload)
    withClue("second reply: ") {
      expectIndependentText(peer.readCompressedText(), "Hello again")
    }
  }

  private def acceptClientUpgrade(peer: Peer, selected: String): Unit = {
    val request = peer.readOpening()
    request.head shouldBe "GET / HTTP/1.1"
    header(request, "sec-websocket-extensions").takeWhile(_ != ';').trim shouldBe deflate
    val key = header(request, "sec-websocket-key")
    // RFC 7692 sections 7.1.1.1–7.1.1.2 allow these parameters in a response to this offer.
    peer.write(ByteString(
      s"HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
      s"Sec-WebSocket-Accept: ${accept(key)}\r\nSec-WebSocket-Extensions: $selected\r\n\r\n",
      US_ASCII))
  }

  private def header(opening: Vector[String], name: String): String = {
    val values = opening.tail.collect {
      case header if header.takeWhile(_ != ':').toLowerCase(Locale.ROOT) == name =>
        header.drop(name.length + 1).trim
    }
    values.size shouldBe 1
    values.head
  }

  private def accept(key: String): String =
    Base64.getEncoder.encodeToString(MessageDigest.getInstance("SHA-1")
      .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(US_ASCII)))

  private def extensionTokens(value: String): Vector[String] =
    value.split(';').iterator.map(_.trim).toVector.sorted

  // RFC 7692 sections 7.2.1–7.2.2. With its relevant no_context_takeover parameter negotiated,
  // each sender must produce messages that can be decoded without relying on prior messages.
  private def expectIndependentText(compressed: ByteString, expected: String): Unit = {
    val inflater = new Inflater(true)
    try expectInflatedText(inflater, compressed, expected)
    finally inflater.end()
  }

  private def expectInflatedText(inflater: Inflater, compressed: ByteString, expected: String): Unit = {
    val decoded = new Array[Byte](maxMessageBytes)
    inflater.setInput((compressed ++ trailer).toArray)
    val size =
      try inflater.inflate(decoded)
      catch { case ex: DataFormatException => fail("Could not decode WebSocket DEFLATE message", ex) }
    inflater.needsInput() shouldBe true
    ByteString.fromArray(decoded, 0, size) shouldBe ByteString(expected)
  }

  private def compressWithFreshDictionary(text: String): ByteString = {
    val deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true)
    val buffer = new Array[Byte](maxMessageBytes)
    try {
      deflater.setInput(ByteString(text).toArray)
      val size = deflater.deflate(buffer, 0, buffer.length, Deflater.SYNC_FLUSH)
      size should be < buffer.length
      val bytes = ByteString.fromArray(buffer, 0, size)
      bytes.takeRight(trailer.length) shouldBe trailer
      bytes.dropRight(trailer.length)
    } finally deflater.end()
  }

  // Reads a peer observation only; neither transport nor either production endpoint uses this reader.
  private final class Peer(socket: Socket, client: Boolean) {
    socket.setSoTimeout(timeout.toMillis.toInt)
    private val input = new DataInputStream(new BufferedInputStream(socket.getInputStream))
    private val output = socket.getOutputStream

    def write(bytes: ByteString): Unit = output.write(bytes.toArray)

    def readOpening(): Vector[String] = {
      val bytes = ByteString.newBuilder
      var last = 0
      while (last != 0x0D0A0D0A && bytes.length < 4096) {
        val octet = input.readUnsignedByte()
        bytes += octet.toByte
        last = (last << 8) | octet
      }
      last shouldBe 0x0D0A0D0A
      bytes.result().decodeString(US_ASCII).linesIterator.filter(_.nonEmpty).toVector
    }

    def sendCompressedText(text: String): Unit =
      sendCompressedTextPayload(compressWithFreshDictionary(text))

    def sendCompressedTextPayload(compressed: ByteString): Unit = {
      val mask = if (client) Some(random.nextInt()) else None
      val data = mask.fold(compressed)(key => applyMask(compressed, key))
      write(WSTestUtils.frameHeader(Protocol.Opcode.Text, data.length, fin = true, mask = mask, rsv1 = true) ++ data)
    }

    def readCompressedText(): ByteString = {
      val compressed = ByteString.newBuilder
      var first = true
      var fin = false
      var frames = 0
      while (!fin && frames < 16) {
        val (flags, bytes) = readFrame()
        (flags & 0x7F) shouldBe (if (first) 0x41 else 0x00)
        compressed ++= bytes
        compressed.length should be <= maxMessageBytes
        fin = (flags & 0x80) != 0
        first = false
        frames += 1
      }
      fin shouldBe true
      compressed.result()
    }

    def closeHandshake(): Unit = {
      write(WSTestUtils.closeFrame(Protocol.CloseCodes.Regular, mask = client))
      readFrame()._1 shouldBe 0x88
    }

    private def readFrame(): (Int, ByteString) = {
      val flags = input.readUnsignedByte()
      val lengthAndMask = input.readUnsignedByte()
      val masked = (lengthAndMask & 0x80) != 0
      masked shouldBe !client
      val length = (lengthAndMask & 0x7F) match {
        case 126 => input.readUnsignedShort().toLong
        case 127 => input.readLong()
        case n   => n.toLong
      }
      length should be >= 0L
      length should be <= maxMessageBytes.toLong
      val key = if (masked) Some(input.readInt()) else None
      val data = ByteString(input.readNBytes(length.toInt))
      data.length shouldBe length.toInt
      (flags, key.fold(data)(value => applyMask(data, value)))
    }

    private def applyMask(data: ByteString, key: Int): ByteString =
      ByteString.fromArray(data.toArray.zipWithIndex.map { case (b, i) =>
        (b ^ (key >>> (24 - (i & 3) * 8))).toByte
      })
  }
}
