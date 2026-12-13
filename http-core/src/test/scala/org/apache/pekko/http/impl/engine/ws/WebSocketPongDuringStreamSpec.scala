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

import java.io.{ BufferedInputStream, InputStream }
import java.net.Socket
import java.nio.charset.StandardCharsets.US_ASCII

import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.util.Using

import org.apache.pekko
import pekko.http.impl.util.{ AddFutureAwaitResult, PekkoSpecWithMaterializer }
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.AttributeKeys.webSocketUpgrade
import pekko.http.scaladsl.model.ws.{ Message, TextMessage }
import pekko.stream.scaladsl.{ Flow, Sink, Source }
import pekko.stream.testkit.Utils
import pekko.testkit._
import pekko.util.ByteString

class WebSocketPongDuringStreamSpec extends PekkoSpecWithMaterializer(
      "pekko.http.server.websocket.compression.enabled = off") {
  "A WebSocket server" must {
    "reply to empty and nonempty Pings during a paused text stream over TCP" in
    Utils.assertAllStagesStopped {
      val timeout = 5.seconds.dilated
      val prefix = "hello "
      val suffix = "world"
      val ping = ByteString(0x31, 0x00, 0x7F)
      val tail = Promise[String]()
      val streamedText = TextMessage(Source.single(prefix).concat(Source.future(tail.future)))
      val messages = Source.single[Message](streamedText).concat(Source.maybe[Message])
      val binding = Http().newServerAt("127.0.0.1", 0).bindSync { request =>
        request.attribute(webSocketUpgrade).get.handleMessages(Flow.fromSinkAndSourceCoupled(Sink.ignore, messages),
          None)
      }.awaitResult(timeout)

      try {
        Using.resource(new Socket) { peer =>
          peer.connect(binding.localAddress, timeout.toMillis.toInt)
          peer.setSoTimeout(timeout.toMillis.toInt)
          val input = new BufferedInputStream(peer.getInputStream)
          val output = peer.getOutputStream
          val opening =
            s"GET / HTTP/1.1\r\nHost: 127.0.0.1:${binding.localAddress.getPort}\r\n" +
            "Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n" +
            "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n"
          output.write(opening.getBytes(US_ASCII))
          expectOpeningResponse(input)

          expectTextPart(input, ByteString(prefix), starts = true, ends = false)
          output.write(WSTestUtils.frame(Protocol.Opcode.Ping, ping, fin = true, mask = true).toArray)
          val expectedPong = ByteString(0x8A, 0x03, 0x31, 0x00, 0x7F)
          ByteString(input.readNBytes(expectedPong.length)) shouldBe expectedPong

          // RFC 6455 sections 5.5.2–5.5.3: an empty Ping still needs a Pong with the same payload.
          val maskedEmptyPing = ByteString(0x89, 0x80) ++ WSTestUtils.intBE(scala.util.Random.nextInt())
          output.write(maskedEmptyPing.toArray)
          ByteString(input.readNBytes(2)) shouldBe ByteString(0x8A, 0x00)

          // The data continuation cannot reach the server renderer before the peer has observed the Pong.
          val _ = tail.success(suffix)
          expectTextPart(input, ByteString(suffix), starts = false, ends = true)
        }
      } finally {
        val _ = tail.trySuccess(suffix)
        val _ = binding.terminate(1.second.dilated).awaitResult(timeout)
      }
    }
  }

  private def expectOpeningResponse(input: InputStream): Unit = {
    val headers = new java.lang.StringBuilder
    var lastBytes = 0
    while (lastBytes != 0x0D0A0D0A && headers.length() < 4096) {
      val octet = input.read()
      octet should be >= 0
      val _ = headers.append(octet.toChar)
      lastBytes = (lastBytes << 8) | octet
    }
    lastBytes shouldBe 0x0D0A0D0A
    val lines = headers.toString.linesIterator
    lines.next() should startWith("HTTP/1.1 101 ")
    val acceptName = "Sec-WebSocket-Accept:"
    lines.filter(_.regionMatches(true, 0, acceptName, 0, acceptName.length))
      .map(_.substring(acceptName.length).trim).toList shouldBe List("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")
  }

  // Observe only the small, unmasked text pieces in this scenario, without fixing their frame boundaries.
  private def expectTextPart(input: InputStream, expected: ByteString, starts: Boolean, ends: Boolean): Unit = {
    val bytes = ByteString.newBuilder
    var remaining = expected.length
    var expectedOpcode = if (starts) 0x01 else 0x00
    var finished = false
    var fragmentsLeft = 16
    while (if (ends) !finished else remaining > 0) {
      fragmentsLeft should be > 0
      fragmentsLeft -= 1
      val header = ByteString(input.readNBytes(2))
      header.length shouldBe 2
      (header(0) & 0x7F) shouldBe expectedOpcode
      val size = header(1) & 0xFF
      size should be <= remaining
      val fragment = ByteString(input.readNBytes(size))
      fragment.length shouldBe size
      bytes ++= fragment
      remaining -= size
      finished = (header(0) & 0x80) != 0
      if (!ends) finished shouldBe false
      expectedOpcode = 0x00
    }
    bytes.result() shouldBe expected
  }
}
