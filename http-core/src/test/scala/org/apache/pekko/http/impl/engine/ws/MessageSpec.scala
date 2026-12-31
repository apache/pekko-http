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

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko
import pekko.NotUsed
import pekko.http.scaladsl.model.ws._
import Protocol.Opcode
import pekko.http.impl.settings.WebSocketSettingsImpl
import pekko.http.impl.util.{ AddFutureAwaitResult, LogByteStringTools, PekkoSpecWithMaterializer }
import pekko.http.scaladsl.settings.WebSocketSettings
import pekko.stream.OverflowStrategy
import pekko.stream.scaladsl._
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit._
import pekko.util.ByteString
import org.scalatest.concurrent.Eventually

import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration._
import scala.util.Random

class MessageSpec extends PekkoSpecWithMaterializer(
      """
     pekko.http.server.websocket.log-frames = on
     pekko.http.client.websocket.log-frames = on
  """) with Eventually {

  import WSTestUtils._

  val InvalidUtf8TwoByteSequence: ByteString = ByteString(
    (128 + 64).toByte, // start two byte sequence
    0 // but don't finish it
  )

  "The WebSocket implementation should" should {
    "collect messages from frames" should {
      for {
        server <- Seq(false, true)
        opcode <- Seq(Opcode.Text, Opcode.Binary)
        (size, lengthMarker, extendedBytes) <- Seq((125, 125, 0), (126, 126, 2), (65535, 126, 2), (65536, 127, 8))
      } {
        val role = if (server) "server" else "client"
        s"decode a complete $opcode frame at the payload length boundary of $size bytes ($role)" in new TestSetup {
          protected def serverSide: Boolean = server

          try {
            val payload = ByteString.fromArray(Array.tabulate[Byte](size) { i =>
              if (opcode == Opcode.Text) ('a' + i % 26).toByte
              else (i * 73 + 211).toByte
            })
            val mask = Option.when(server)(0x39A5C271)
            val maskBytes = mask.fold(ByteString.empty)(intBE)
            // Use the byte-wise RFC masking rule as the peer's oracle, not the receiver's masking routine.
            val wirePayload =
              if (server) ByteString.fromArray(Array.tabulate[Byte](size)(i =>
                (payload(i) ^ maskBytes(i % 4)).toByte))
              else payload
            val frame = FrameEvent.fullFrame(opcode, mask, wirePayload, fin = true)
            val wire = Await.result(Source.single(frame).via(new FrameEventRenderer).runWith(Sink.head), 3.seconds)

            wire.size shouldBe (2 + extendedBytes + maskBytes.size + payload.size)
            wire(0) shouldBe (Protocol.FIN_MASK | opcode.code).toByte
            (wire(1) & Protocol.LENGTH_MASK) shouldBe lengthMarker
            ((wire(1) & Protocol.MASK_MASK) != 0) shouldBe server
            if (extendedBytes > 0) {
              val wireLength = wire.slice(2, 2 + extendedBytes).foldLeft(0L)((n, b) => (n << 8) | (b & 0xFF))
              wireLength shouldBe size.toLong
            }
            wire.slice(2 + extendedBytes, 2 + extendedBytes + maskBytes.size) shouldBe maskBytes

            pushInput(wire)
            val expected =
              if (opcode == Opcode.Text) TextMessage.Strict(payload.utf8String)
              else BinaryMessage.Strict(payload)
            expectMessage(expected)
          } finally {
            messageIn.cancel()
            netOut.cancel()
          }
        }
      }

      for {
        server <- Seq(false, true)
        opcode <- Seq(Opcode.Text, Opcode.Binary)
      } {
        val role = if (server) "server" else "client"
        s"deliver one empty fragmented $opcode message across a Ping ($role)" in new TestSetup {
          protected def serverSide: Boolean = server
          override def websocketSettings: WebSocketSettings =
            super.websocketSettings.withRandomFactoryFactory(() =>
              new java.util.Random {
                override def nextInt(): Int = 0x01020304
              })

          // Start consuming the body when the application sees the message, without expecting a particular
          // strict/streamed representation or waiting for the final continuation.
          override protected def incomingMessages: Flow[Message, Message, NotUsed] =
            Flow[Message].mapAsync[Message](1) {
              case message: TextMessage   => message.toStrict(5.seconds.dilated)
              case message: BinaryMessage => message.toStrict(5.seconds.dilated)
            }

          try {
            val marker = "next"
            val (nextOpcode, expectedEmpty, expectedNext) =
              if (opcode == Opcode.Text) (Opcode.Binary, TextMessage(""), BinaryMessage(ByteString(marker)))
              else (Opcode.Text, BinaryMessage(ByteString.empty), TextMessage(marker))

            def peerHeader(op: Opcode, length: Int, fin: Boolean, key: Int): ByteString =
              frameHeader(op, length, fin, mask = if (server) Some(key) else None)

            // Use independent, fixed peer payload bytes: "ok" under key 0x10203040 and
            // "next" under key 0x50607080. Receive-side masking is handled by the production stack.
            val pingPayload = if (server) ByteString(0x7F, 0x4B) else ByteString("ok")
            val nextPayload = if (server) ByteString(0x3E, 0x05, 0x08, 0xF4) else ByteString(marker)

            messageIn.request(3)
            pushInput(peerHeader(opcode, 0, fin = false, key = 0x01020304) ++
              peerHeader(Opcode.Ping, pingPayload.size, fin = true, key = 0x10203040) ++ pingPayload)

            // The Pong carries "ok" (0x6F, 0x6B), XORed with the fixed client key when masked.
            val expectedPong =
              if (server) ByteString(0x8A, 0x02, 0x6F, 0x6B)
              else ByteString(0x8A, 0x82, 0x01, 0x02, 0x03, 0x04, 0x6E, 0x69)
            netOut.expectBytes(expectedPong)

            pushInput(peerHeader(Opcode.Continuation, 0, fin = true, key = 0x30405060) ++
              peerHeader(nextOpcode, nextPayload.size, fin = true, key = 0x50607080) ++ nextPayload)
            messageIn.expectNext(expectedEmpty)
            messageIn.expectNext(expectedNext)

            // Leave demand for a third message: normal Close (1000) must complete the application stream instead.
            val closePayload = if (server) ByteString(0x63, 0x98) else ByteString(0x03, 0xE8)
            pushInput(peerHeader(Opcode.Close, closePayload.size, fin = true, key = 0x60708090) ++ closePayload)
            messageIn.expectComplete()
            messageOut.sendComplete()
            expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)
            if (!server) netIn.sendComplete()
            netOut.expectComplete()
          } finally {
            try messageIn.cancel()
            finally netOut.cancel()
          }
        }
      }

      "for binary messages" should {
        "for an empty message" in new ClientTestSetup {
          val input = frameHeader(Opcode.Binary, 0, fin = true)

          pushInput(input)
          expectMessage(BinaryMessage.Strict(ByteString.empty))
        }
        for (server <- Seq(false, true)) {
          val side = if (server) "server side, masked" else "client side, unmasked"
          s"deliver a complete empty binary message before the next binary message ($side)" in new TestSetup {
            protected def serverSide: Boolean = server

            val next = ByteString("next")
            val input =
              if (server) {
                val emptyFrame = ByteString(0x82, 0x80, 0x10, 0x20, 0x30, 0x40)
                // The second payload is "next" XORed with 0x50607080.
                val nextFrame = ByteString(0x82, 0x84, 0x50, 0x60, 0x70, 0x80, 0x3E, 0x05, 0x08, 0xF4)
                emptyFrame ++ nextFrame
              } else
                frame(Opcode.Binary, ByteString.empty, fin = true, mask = false) ++
                frame(Opcode.Binary, next, fin = true, mask = false)

            try {
              // Both complete frames arrive in a single read.
              pushInput(input)

              expectBinaryMessage(BinaryMessage.Strict(ByteString.empty))
              expectBinaryMessage(BinaryMessage.Strict(next))
            } finally {
              try messageIn.cancel()
              finally netOut.cancel()
            }
          }
        }
        for {
          server <- Seq(false, true)
          payload <- Seq(ByteString.empty, ByteString("payload"))
        } {
          val side = if (server) "server side, masked" else "client side"
          val description = if (payload.isEmpty) "an empty" else "a nonempty"
          s"deliver $description fragmented binary message with an empty final continuation ($side)" in new TestSetup {
            protected def serverSide: Boolean = server

            def frame(opcode: Opcode, payload: ByteString, fin: Boolean): FrameStart = {
              val mask = if (server) Some(Random.nextInt()) else None
              FrameEvent.fullFrame(opcode, mask, FrameEventParser.mask(payload, mask), fin)
            }

            try {
              val next = ByteString("next")
              val bytes = Source(List(
                frame(Opcode.Binary, payload, fin = false),
                frame(Opcode.Continuation, ByteString.empty, fin = true),
                frame(Opcode.Binary, next, fin = true)))
                .via(new FrameEventRenderer)
                .runFold(ByteString.empty)(_ ++ _)
              pushInput(Await.result(bytes, 3.seconds))

              Await.result(expectBinaryMessage().toStrict(3.seconds), 3.seconds) shouldBe
              BinaryMessage.Strict(payload)
              expectBinaryMessage(BinaryMessage.Strict(next))
            } finally {
              try messageIn.cancel()
              finally netOut.cancel()
            }
          }
        }
        "for one complete, strict, single frame message" in new ClientTestSetup {
          val data = ByteString("abcdef", "ASCII")
          val input = frameHeader(Opcode.Binary, 6, fin = true) ++ data

          pushInput(input)
          expectMessage(BinaryMessage.Strict(data))
        }
        "for a partial frame" in new ClientTestSetup {
          val data1 = ByteString("abc", "ASCII")
          val header = frameHeader(Opcode.Binary, 6, fin = true)

          pushInput(header ++ data1)
          val dataSource = expectBinaryMessage().dataStream
          val sub = TestSubscriber.manualProbe[ByteString]()
          dataSource.runWith(Sink.fromSubscriber(sub))
          val s = sub.expectSubscription()
          s.request(2)
          sub.expectNext(data1)
        }
        "for a frame split up into parts" in new ClientTestSetup {
          val data1 = ByteString("abc", "ASCII")
          val header = frameHeader(Opcode.Binary, 6, fin = true)

          pushInput(header)
          val dataSource = expectBinaryMessage().dataStream
          val sub = TestSubscriber.manualProbe[ByteString]()
          dataSource.runWith(Sink.fromSubscriber(sub))
          val s = sub.expectSubscription()
          s.request(2)
          pushInput(data1)
          sub.expectNext(data1)

          val data2 = ByteString("def", "ASCII")
          pushInput(data2)
          sub.expectNext(data2)
          s.request(1)
          sub.expectComplete()
        }

        "for a message split into several frames" in new ClientTestSetup {
          val data1 = ByteString("abc", "ASCII")
          val header1 = frameHeader(Opcode.Binary, 3, fin = false)

          pushInput(header1 ++ data1)
          val dataSource = expectBinaryMessage().dataStream
          val sub = TestSubscriber.manualProbe[ByteString]()
          dataSource.runWith(Sink.fromSubscriber(sub))
          val s = sub.expectSubscription()
          s.request(2)
          sub.expectNext(data1)

          val header2 = frameHeader(Opcode.Continuation, 4, fin = true)
          val data2 = ByteString("defg", "ASCII")
          pushInput(header2 ++ data2)
          sub.expectNext(data2)
          s.request(1)
          sub.expectComplete()
        }
        "keep a fragmented client binary message separate from interleaved ping and pong frames" in
        new ClientTestSetup {
          val first = ByteString("first")
          val last = ByteString("last")
          val ping = ByteString("ping")
          val unsolicitedPong = ByteString("heartbeat")

          try {
            pushInput(frame(Opcode.Binary, first, fin = false, mask = false))
            val body = expectBinaryMessage().dataStream.runWith(TestSink[ByteString]())
            body.request(3).expectNext(first)

            pushInput(
              frame(Opcode.Ping, ping, fin = true, mask = false) ++
              frame(Opcode.Pong, unsolicitedPong, fin = true, mask = false) ++
              frame(Opcode.Continuation, last, fin = true, mask = false))

            val mask = expectFrameHeaderOnNetwork(Opcode.Pong, ping.size, fin = true)
              .getOrElse(fail("Expected the client Pong to be masked"))
            netOut.expectBytes(maskedBytes(ping, mask)._1)
            body.expectNext(last)
            body.expectComplete()

            // A normal close bounds both streams without polling for unexpected messages or frames.
            pushInput(closeFrame(Protocol.CloseCodes.Regular, mask = false))
            expectComplete(messageIn)
            messageOut.sendComplete()
            expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)
            netIn.sendComplete()
            netOut.expectComplete()
          } finally {
            messageIn.cancel()
            netOut.cancel()
          }
        }
        "for several messages" in new ClientTestSetup {
          val data1 = ByteString("abc", "ASCII")
          val header1 = frameHeader(Opcode.Binary, 3, fin = false)

          pushInput(header1 ++ data1)
          val dataSource = expectBinaryMessage().dataStream
          val sub = TestSubscriber.manualProbe[ByteString]()
          dataSource.runWith(Sink.fromSubscriber(sub))
          val s = sub.expectSubscription()
          s.request(2)
          sub.expectNext(data1)

          val header2 = frameHeader(Opcode.Continuation, 4, fin = true)
          val header3 = frameHeader(Opcode.Binary, 2, fin = true)
          val data2 = ByteString("defg", "ASCII")
          val data3 = ByteString("h")
          pushInput(header2 ++ data2 ++ header3 ++ data3)
          sub.expectNext(data2)
          s.request(1)
          sub.expectComplete()

          val dataSource2 = expectBinaryMessage().dataStream
          val sub2 = TestSubscriber.manualProbe[ByteString]()
          dataSource2.runWith(Sink.fromSubscriber(sub2))
          val s2 = sub2.expectSubscription()
          s2.request(2)
          sub2.expectNext(data3)

          val data4 = ByteString("i")
          pushInput(data4)
          sub2.expectNext(data4)
          s2.request(1)
          sub2.expectComplete()
        }
        "unmask masked input on the server side" in new ServerTestSetup {
          val mask = Random.nextInt()
          val (data, _) = maskedASCII("abcdef", mask)
          val data1 = data.take(3)
          val data2 = data.drop(3)
          val header = frameHeader(Opcode.Binary, 6, fin = true, mask = Some(mask))

          pushInput(header ++ data1)
          val dataSource = expectBinaryMessage().dataStream
          val sub = TestSubscriber.manualProbe[ByteString]()
          dataSource.runWith(Sink.fromSubscriber(sub))
          val s = sub.expectSubscription()
          s.request(2)
          sub.expectNext(ByteString("abc", "ASCII"))

          pushInput(data2)
          sub.expectNext(ByteString("def", "ASCII"))
          s.request(1)
          sub.expectComplete()
        }
        "unmask masked input on the server side for empty frame" in new ServerTestSetup {
          val mask = Random.nextInt()
          val header = frameHeader(Opcode.Binary, 0, fin = true, mask = Some(mask))

          pushInput(header)
          expectBinaryMessage(BinaryMessage.Strict(ByteString.empty))
        }
      }
      "for text messages" should {
        "empty message" in new ClientTestSetup {
          val input = frameHeader(Opcode.Text, 0, fin = true)

          pushInput(input)
          expectMessage(TextMessage.Strict(""))
        }
        for {
          server <- Seq(false, true)
          middle <- Seq("", "hello")
        } {
          val side = if (server) "server side, masked" else "client side"
          val label = if (middle.isEmpty) "empty" else "nonempty"
          s"decode fragmented text with empty first and final fragments ($side, $label middle)" in new TestSetup {
            protected def serverSide: Boolean = server

            def frame(opcode: Opcode, text: String, fin: Boolean): ByteString = {
              val payload = ByteString(text, UTF_8)
              if (server) {
                val mask = Random.nextInt()
                frameHeader(opcode, payload.size, fin, mask = Some(mask)) ++ maskedBytes(payload, mask)._1
              } else frameHeader(opcode, payload.size, fin) ++ payload
            }

            pushInput(
              frame(Opcode.Text, "", fin = false) ++
              frame(Opcode.Continuation, middle, fin = false) ++
              frame(Opcode.Continuation, "", fin = true))

            Await.result(expectTextMessage().toStrict(3.seconds), 3.seconds) shouldBe TextMessage.Strict(middle)

            pushInput(frame(Opcode.Text, "next", fin = true))
            expectTextMessage(TextMessage.Strict("next"))
          }
        }
        "decode complete, strict frame from utf8" in new ClientTestSetup {
          val msg = "äbcdef€\uffff"
          val data = ByteString(msg, UTF_8)
          val input = frameHeader(Opcode.Text, data.size, fin = true) ++ data

          pushInput(input)
          expectMessage(TextMessage.Strict(msg))
        }
        "decode utf8 as far as possible for partial frame" in new ClientTestSetup {
          val msg = "bäcdef€"
          val data = ByteString(msg, UTF_8)
          val data0 = data.slice(0, 2)
          val data1 = data.slice(2, 5)
          val input = frameHeader(Opcode.Text, data.size, fin = true) ++ data0

          pushInput(input)
          val parts = expectTextMessage().textStream
          val sub = TestSubscriber.manualProbe[String]()
          parts.runWith(Sink.fromSubscriber(sub))
          val s = sub.expectSubscription()
          s.request(4)
          sub.expectNext("b")

          pushInput(data1)
          sub.expectNext("äcd")
        }
        "decode utf8 with code point split across frames" in new ClientTestSetup {
          val msg = "äbcdef€"
          val data = ByteString(msg, UTF_8)
          val data0 = data.slice(0, 1)
          val data1 = data.slice(1, data.size)
          val header0 = frameHeader(Opcode.Text, data0.size, fin = false)

          pushInput(header0 ++ data0)
          val parts = expectTextMessage().textStream
          val sub = TestSubscriber.manualProbe[String]()
          parts.runWith(Sink.fromSubscriber(sub))
          val s = sub.expectSubscription()
          s.request(4)
          sub.expectNoMessage(100.millis)

          val header1 = frameHeader(Opcode.Continuation, data1.size, fin = true)
          pushInput(header1 ++ data1)
          sub.expectNext("äbcdef€")
        }
        for (server <- Seq(false, true)) {
          val side = if (server) "server side, masked" else "client side, unmasked"
          s"preserve a UTF-8 code point across two continuation frames ($side)" in new TestSetup {
            protected def serverSide: Boolean = server

            val codePoint = ByteString("🚀", UTF_8)
            val input =
              frame(Opcode.Text, ByteString("launch "), fin = false, mask = server) ++
              frame(Opcode.Continuation, codePoint.take(2), fin = false, mask = server) ++
              frame(Opcode.Continuation, codePoint.drop(2), fin = true, mask = server)
            try {
              pushInput(input)
              Await.result(expectTextMessage().toStrict(3.seconds), 3.seconds) shouldBe TextMessage.Strict("launch 🚀")
            } finally {
              try messageIn.cancel()
              finally netOut.cancel()
            }
          }
        }

        for {
          server <- Seq(false, true)
          control <- Seq(Opcode.Ping, Opcode.Pong)
          oneChunk <- Seq(false, true)
        } {
          val controlName = if (control == Opcode.Ping) "ping" else "pong"
          val side = if (server) "server side, masked" else "client side"
          val delivery = if (oneChunk) "control and continuation in one chunk" else "separate chunks"
          s"preserve a split utf8 code point across an interleaved $controlName ($side, $delivery)" in new TestSetup {
            protected def serverSide: Boolean = server
            override def websocketSettings: WebSocketSettings =
              super.websocketSettings.withRandomFactoryFactory(() =>
                new java.util.Random {
                  override def nextInt(): Int = 0x01020304
                })

            // inbound frames are masked on the server side, each with its own mask key
            def frame(opcode: Opcode, data: ByteString, fin: Boolean): ByteString =
              if (server) {
                val mask = Random.nextInt()
                frameHeader(opcode, data.size, fin, mask = Some(mask)) ++ maskedBytes(data, mask)._1
              } else frameHeader(opcode, data.size, fin) ++ data

            val data = ByteString("€", UTF_8)
            val data0 = data.take(1)
            val data1 = data.drop(1)
            pushInput(frame(Opcode.Text, data0, fin = false))

            val sub = TestSubscriber.manualProbe[String]()
            expectTextMessage().textStream.runWith(Sink.fromSubscriber(sub))
            sub.expectSubscription().request(4)
            sub.expectNoMessage(100.millis) // the code point is still incomplete

            // The control payload is opaque 0xFF. With the peer's fixed mask it is 0xEF on the wire.
            val controlStart = if (control == Opcode.Ping) 0x89 else 0x8A
            val controlFrame =
              if (server) ByteString(controlStart, 0x81, 0x10, 0x20, 0x30, 0x40, 0xEF)
              else ByteString(controlStart, 0x01, 0xFF)
            // Compare bytes without decoding them as text or calling the production masker.
            // The client's fixed key makes its outgoing Pong payload 0xFE on the wire.
            val expectedPong =
              if (server) ByteString(0x8A, 0x01, 0xFF)
              else ByteString(0x8A, 0x81, 0x01, 0x02, 0x03, 0x04, 0xFE)

            val continuation = frame(Opcode.Continuation, data1, fin = true)
            if (oneChunk) pushInput(controlFrame ++ continuation)
            else {
              pushInput(controlFrame)
              if (control == Opcode.Ping) netOut.expectBytes(expectedPong) // before sending the continuation
              sub.expectNoMessage(100.millis)
              pushInput(continuation)
            }

            sub.expectNext("€")
            sub.expectComplete()
            if (control == Opcode.Ping && oneChunk) netOut.expectBytes(expectedPong)
            expectNoNetworkData()
            // the control frame must not surface as a user-facing message
            messageIn.request(1)
            messageIn.expectNoMessage(100.millis)
          }
        }
        "decode a masked UTF-8 text frame across network chunks on the server side" in new ServerTestSetup {
          val mask = 0x12345678
          val (data, _) = maskedUTF8("bäcdef€", mask)
          val header = frameHeader(Opcode.Text, data.size, fin = true, mask = Some(mask))

          try {
            // The first chunk ends inside the two-byte character, but starts with a complete ASCII character.
            pushInput(header ++ data.take(2))
            val text = expectTextMessage().textStream.runWith(TestSink[String]())
            text.request(3).expectNext("b")

            pushInput(data.drop(2))
            text.expectNext("äcdef€")
            text.expectComplete()
          } finally {
            messageIn.cancel()
            netOut.cancel()
          }
        }
        "unmask masked input on the server side for empty frame" in new ServerTestSetup {
          val mask = Random.nextInt()
          val header = frameHeader(Opcode.Text, 0, fin = true, mask = Some(mask))

          pushInput(header)
          expectTextMessage(TextMessage.Strict(""))
        }
      }
      "apply backpressure to the network if a message isn't read by the user" in new ServerTestSetup {
        val mask = Random.nextInt()
        val header = frameHeader(Opcode.Text, 65535, fin = false, mask = Some(mask))
        val singleByte = ByteString("a")

        pushInput(header)

        // push single-byte ByteStrings without reading anything until it fails
        // this should be after the internal input buffers have filled up
        eventually(timeout(1.second.dilated), interval(10.millis)) {
          // netIn.within is needed to avoid the default dilated timeout in `pushInput`.
          // This will make the eventually loop run fast enough to actually
          // fill buffers and fail within the timeout.
          an[AssertionError] should be thrownBy netIn.within(10.millis)(pushInput(singleByte))
        }
      }
    }
    "render frames from messages" should {
      "render empty streamed messages with their original message type" in new ServerTestSetup {
        pushMessage(BinaryMessage(Source.empty[ByteString]))
        expectFrameOnNetwork(Opcode.Binary, ByteString.empty, fin = true)
        pushMessage(TextMessage(Source.empty[String]))
        expectFrameOnNetwork(Opcode.Text, ByteString.empty, fin = true)
        pushMessage(TextMessage(Source.single("")))
        expectFrameOnNetwork(Opcode.Text, ByteString.empty, fin = true)
        pushMessage(TextMessage("next"))
        expectFrameOnNetwork(Opcode.Text, ByteString("next"), fin = true)
      }
      "mask an empty streamed message on the client side" in new ClientTestSetup {
        pushMessage(BinaryMessage(Source.empty[ByteString]))
        expectMaskedFrameOnNetwork(Opcode.Binary, ByteString.empty, fin = true)
      }
      "draw a separate mask for each outbound client frame" in new ClientTestSetup {
        private lazy val maskDraws = new AtomicInteger(0)

        override protected def websocketSettings: WebSocketSettings =
          super.websocketSettings.withRandomFactoryFactory(() =>
            new java.util.Random(0L) {
              override def nextInt(): Int =
                if (maskDraws.getAndIncrement() == 0) 0x10203040 else 0x50607080
            })

        val message = BinaryMessage(ByteString("test"))
        try {
          // Each literal frame includes the masked bit, the selected key and the masked payload.
          pushMessage(message)
          netOut.expectBytes(ByteString(0x82, 0x84, 0x10, 0x20, 0x30, 0x40, 0x64, 0x45, 0x43, 0x34))
          maskDraws.get() shouldBe 1

          pushMessage(message)
          netOut.expectBytes(ByteString(0x82, 0x84, 0x50, 0x60, 0x70, 0x80, 0x24, 0x05, 0x03, 0xF4))
          maskDraws.get() shouldBe 2
        } finally {
          try messageIn.cancel()
          finally netOut.cancel()
        }
      }
      "retain a single zero-byte binary chunk" in new ServerTestSetup {
        pushMessage(BinaryMessage(Source.single(ByteString.empty)))
        expectFrameOnNetwork(Opcode.Binary, ByteString.empty, fin = false)
        expectFrameOnNetwork(Opcode.Continuation, ByteString.empty, fin = true)
      }
      "finish a streamed message before rendering the next strict message" in {
        val chunks = Source(List(ByteString("first"), ByteString("last")))
        val frames = Source(List[Message](BinaryMessage(chunks), TextMessage("next")))
          .via(MessageToFrameRenderer.create(serverSide = true))
          .runWith(TestSink[FrameStart]())

        def expectMessage(opcode: Opcode, expected: ByteString): Unit = {
          val payload = ByteString.newBuilder
          var frame = frames.request(1).expectNext()
          frame.header.opcode shouldBe opcode
          payload ++= frame.data
          while (!frame.header.fin) {
            frame = frames.request(1).expectNext()
            frame.header.opcode shouldBe Opcode.Continuation
            payload ++= frame.data
          }
          payload.result() shouldBe expected
        }

        try {
          expectMessage(Opcode.Binary, ByteString("firstlast"))
          expectMessage(Opcode.Text, ByteString("next"))
          frames.request(1).expectComplete()
        } finally frames.cancel()
      }
      "not send a final frame when a streamed message fails" in {
        val error = new IllegalStateException("application message failed")
        Source.single(BinaryMessage(Source.failed[ByteString](error)))
          .via(MessageToFrameRenderer.create(serverSide = true))
          .runWith(TestSink[FrameStart]())
          .request(1)
          .expectError() shouldBe error
      }
      "not send a final continuation when a streamed message fails after its first frame" in {
        val tail = Promise[ByteString]()
        val error = new IllegalStateException("application message failed")
        val payload = ByteString("first")
        val chunks = Source.single(payload).concat(Source.future(tail.future))
        val out = Source.single(BinaryMessage(chunks))
          .via(MessageToFrameRenderer.create(serverSide = true))
          .runWith(TestSink[FrameStart]())
        try {
          out.request(2).expectNext(FrameEvent.fullFrame(Opcode.Binary, None, payload, fin = false))
          tail.failure(error)
          out.expectError() shouldBe error
        } finally tail.tryFailure(error)
      }
      "for binary messages" should {
        "for a short strict message" in new ServerTestSetup {
          val data = ByteString("abcdef", "ASCII")
          val msg = BinaryMessage.Strict(data)
          pushMessage(msg)

          expectFrameOnNetwork(Opcode.Binary, data, fin = true)
        }
        "for a strict message larger than configured maximum frame size" in pending
        "for a streamed message" in new ServerTestSetup {
          val data = ByteString("abcdefg", "ASCII")
          val pub = TestPublisher.manualProbe[ByteString]()
          val msg = BinaryMessage(Source.fromPublisher(pub))
          pushMessage(msg)
          val sub = pub.expectSubscription()

          val data1 = data.take(3)
          val data2 = data.drop(3)

          sub.sendNext(data1)
          expectFrameOnNetwork(Opcode.Binary, data1, fin = false)

          sub.sendNext(data2)
          expectFrameOnNetwork(Opcode.Continuation, data2, fin = false)

          sub.sendComplete()
          expectFrameOnNetwork(Opcode.Continuation, ByteString.empty, fin = true)
        }
        "for a streamed message with a chunk being larger than configured maximum frame size" in pending
        "and mask input on the client side" in new ClientTestSetup {
          val data = ByteString("abcdefg", "ASCII")
          val pub = TestPublisher.manualProbe[ByteString]()
          val msg = BinaryMessage(Source.fromPublisher(pub))
          pushMessage(msg)
          val sub = pub.expectSubscription()

          val data1 = data.take(3)
          val data2 = data.drop(3)

          sub.sendNext(data1)
          expectMaskedFrameOnNetwork(Opcode.Binary, data1, fin = false)

          sub.sendNext(data2)
          expectMaskedFrameOnNetwork(Opcode.Continuation, data2, fin = false)

          sub.sendComplete()
          expectFrameOnNetwork(Opcode.Continuation, ByteString.empty, fin = true)
        }
        "send a masked Pong while an outbound binary message is waiting for its next fragment" in
        new ClientTestSetup {
          override def websocketSettings: WebSocketSettings =
            super.websocketSettings.withRandomFactoryFactory(() =>
              new java.util.Random {
                override def nextInt(): Int = 0xD4D95138
              })

          val first = ByteString("first")
          val next = ByteString("second")
          val ping = ByteString("ping")
          val tail = Promise[ByteString]()

          def expectClientFrame(opcode: Opcode, data: ByteString, fin: Boolean): Unit = {
            val mask = expectFrameHeaderOnNetwork(opcode, data.size, fin)
              .getOrElse(fail(s"Expected the client $opcode frame to be masked"))
            netOut.expectBytes(maskedBytes(data, mask)._1)
          }

          try {
            pushMessage(BinaryMessage(Source.single(first).concat(Source.future(tail.future))))
            expectClientFrame(Opcode.Binary, first, fin = false)

            pushInput(frame(Opcode.Ping, ping, fin = true, mask = false))
            // The fixed test key masks the ASCII "ping" to a4 b0 3f 5f, regardless of earlier frames.
            expectFrameHeaderOnNetwork(Opcode.Pong, ping.size, fin = true) shouldBe Some(0xD4D95138)
            netOut.expectBytes(ByteString(0xA4, 0xB0, 0x3F, 0x5F))

            tail.success(next)
            expectClientFrame(Opcode.Continuation, next, fin = false)
            expectClientFrame(Opcode.Continuation, ByteString.empty, fin = true)

            pushInput(closeFrame(Protocol.CloseCodes.Regular, mask = false))
            expectComplete(messageIn)
            messageOut.sendComplete()
            expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)
            netIn.sendComplete()
            netOut.expectComplete()
          } finally {
            tail.trySuccess(next)
            messageIn.cancel()
            netOut.cancel()
          }
        }
        "and mask input on the client side for empty frame" in new ClientTestSetup {
          pushMessage(BinaryMessage(ByteString.empty))
          expectMaskedFrameOnNetwork(Opcode.Binary, ByteString.empty, fin = true)
        }
      }
      "for text messages" should {
        "for a short strict message" in new ServerTestSetup {
          val text = "äbcdef"
          val msg = TextMessage.Strict(text)
          pushMessage(msg)

          expectFrameOnNetwork(Opcode.Text, ByteString(text, UTF_8), fin = true)
        }
        "size a strict Text frame by its 126 UTF-8 bytes, not its character count" in {
          val server = new ServerTestSetup
          val client = new ClientTestSetup
          try {
            val text = "\u20ac" * 42
            val payload = List.fill(42)(ByteString(0xE2, 0x82, 0xAC)).reduce(_ ++ _)
            val expectedWire = ByteString(0x81, 0x7E, 0x00, 0x7E) ++ payload

            server.pushMessage(TextMessage(text))
            val wire = server.expectNetworkData(expectedWire.size)
            wire shouldBe expectedWire

            client.pushInput(wire)
            client.expectMessage(TextMessage.Strict(text))
          } finally {
            server.messageIn.cancel()
            server.netOut.cancel()
            client.messageIn.cancel()
            client.netOut.cancel()
          }
        }
        "for a strict message larger than configured maximum frame size" in pending
        "for a streamed message" in new ServerTestSetup {
          val text = "äbcd€fg"
          val pub = TestPublisher.manualProbe[String]()
          val msg = TextMessage(Source.fromPublisher(pub))
          pushMessage(msg)
          val sub = pub.expectSubscription()

          val text1 = text.take(3)
          val text1Bytes = ByteString(text1, UTF_8)
          val text2 = text.drop(3)
          val text2Bytes = ByteString(text2, UTF_8)

          sub.sendNext(text1)
          expectFrameOnNetwork(Opcode.Text, text1Bytes, fin = false)

          sub.sendNext(text2)
          expectFrameOnNetwork(Opcode.Continuation, text2Bytes, fin = false)

          sub.sendComplete()
          expectFrameOnNetwork(Opcode.Continuation, ByteString.empty, fin = true)
        }
        "for a streamed message don't convert half surrogate pairs naively" in new ServerTestSetup {
          val gclef = "𝄞"
          gclef.length shouldEqual 2

          // split up the code point
          val half1 = gclef.take(1)
          val half2 = gclef.drop(1)

          val pub = TestPublisher.manualProbe[String]()
          val msg = TextMessage(Source.fromPublisher(pub))

          pushMessage(msg)
          val sub = pub.expectSubscription()

          sub.sendNext(half1)

          expectNoNetworkData()
          sub.sendNext(half2)
          expectFrameOnNetwork(Opcode.Text, ByteString(gclef, UTF_8), fin = false)
        }
        "render a split supplementary character in a continuation after a text prefix" in new ServerTestSetup {
          val gclef = "𝄞" // U+1D11E
          val chunks = TestPublisher.probe[String]()
          try {
            pushMessage(TextMessage(Source.fromPublisher(chunks)))
            chunks.sendNext("A" + gclef.take(1))
            // The prefix is already on the wire while the encoder is waiting for the low surrogate.
            netOut.expectBytes(ByteString(0x01, 0x01, 0x41))

            chunks.sendNext(gclef.drop(1))
            // An unmasked, non-final continuation carrying the four UTF-8 bytes of U+1D11E.
            netOut.expectBytes(ByteString(0x00, 0x04, 0xF0, 0x9D, 0x84, 0x9E))

            chunks.sendComplete()
            netOut.expectBytes(ByteString(0x80, 0x00)) // final continuation
            pushMessage(TextMessage("B"))
            netOut.expectBytes(ByteString(0x81, 0x01, 0x42)) // a separate final text frame
          } finally {
            try messageIn.cancel()
            finally netOut.cancel()
          }
        }
        "for a streamed message with a chunk being larger than configured maximum frame size" in pending
        "and mask input on the client side" in new ClientTestSetup {
          val text = "abcdefg"
          val pub = TestPublisher.manualProbe[String]()
          val msg = TextMessage(Source.fromPublisher(pub))
          pushMessage(msg)
          val sub = pub.expectSubscription()

          val text1 = text.take(3)
          val text1Bytes = ByteString(text1, UTF_8)
          val text2 = text.drop(3)
          val text2Bytes = ByteString(text2, UTF_8)

          sub.sendNext(text1)
          expectMaskedFrameOnNetwork(Opcode.Text, text1Bytes, fin = false)

          sub.sendNext(text2)
          expectMaskedFrameOnNetwork(Opcode.Continuation, text2Bytes, fin = false)

          sub.sendComplete()
          expectFrameOnNetwork(Opcode.Continuation, ByteString.empty, fin = true)
        }
        "and mask input on the client side for empty frame" in new ClientTestSetup {
          pushMessage(TextMessage(""))
          expectMaskedFrameOnNetwork(Opcode.Text, ByteString.empty, fin = true)
        }
      }
    }
    "supply automatic low-level websocket behavior" should {
      "respond to ping frames unmasking them on the server side" in new ServerTestSetup {
        val mask = Random.nextInt()
        val input = frameHeader(Opcode.Ping, 6, fin = true, mask = Some(mask)) ++ maskedASCII("abcdef", mask)._1

        pushInput(input)
        expectFrameOnNetwork(Opcode.Pong, ByteString("abcdef"), fin = true)
      }
      "respond to ping frames masking them on the client side" in new ClientTestSetup {
        val input = frameHeader(Opcode.Ping, 6, fin = true) ++ ByteString("abcdef")

        pushInput(input)
        expectMaskedFrameOnNetwork(Opcode.Pong, ByteString("abcdef"), fin = true)
      }
      for (server <- Seq(false, true)) {
        val role = if (server) "server" else "client"
        s"respond to an empty ping with an empty pong ($role)" in new TestSetup {
          protected def serverSide: Boolean = server

          try {
            val ping =
              if (server) ByteString(0x89, 0x80, 0x01, 0x23, 0x45, 0x67)
              else ByteString(0x89, 0x00)
            pushInput(ping)

            // An empty client Pong still carries a four-byte masking key.
            if (server) expectNetworkData(2) shouldBe ByteString(0x8A, 0x00)
            else expectNetworkData(6).take(2) shouldBe ByteString(0x8A, 0x80)
          } finally {
            messageIn.cancel()
            netOut.cancel()
          }
        }
      }
      "respond to a ping with a 125-byte payload on the server side" in new ServerTestSetup {
        val data = ByteString("a" * 125)

        pushInput(frame(Opcode.Ping, data, fin = true, mask = true))

        // Final, unmasked Pong with 125 encoded directly in the 7-bit length field.
        expectNetworkData(2) shouldBe ByteString(0x8A, 0x7D)
        expectNetworkData(data.length) shouldBe data
      }
      "respond to a ping with a 125-byte payload on the client side" in new ClientTestSetup {
        override def websocketSettings: WebSocketSettings =
          super.websocketSettings.withRandomFactoryFactory(() =>
            new java.util.Random {
              override def nextInt(): Int = 0x01020304
            })

        try {
          val payload = ByteString("ping" * 31 + "!")
          pushInput(ByteString(0x89, 0x7D) ++ payload)

          // The fixed key masks "ping" to "qkmc" and the final '!' to a space.
          val pong = ByteString(0x8A, 0xFD, 0x01, 0x02, 0x03, 0x04) ++ ByteString("qkmc" * 31 + " ")
          expectNetworkData(pong.length) shouldBe pong
        } finally {
          messageIn.cancel()
          netOut.cancel()
        }
      }
      "respond to ping frames interleaved with data frames (without mixing frame data)" in new ServerTestSetup {
        // receive multi-frame message
        // receive and handle interleaved ping frame
        // concurrently send out messages from handler
        val mask1 = Random.nextInt()
        val input1 = frameHeader(Opcode.Binary, 3, fin = false, mask = Some(mask1)) ++ maskedASCII("123", mask1)._1
        pushInput(input1)

        val dataSource = expectBinaryMessage().dataStream
        val sub = TestSubscriber.manualProbe[ByteString]()
        dataSource.runWith(Sink.fromSubscriber(sub))
        val s = sub.expectSubscription()
        s.request(2)
        sub.expectNext(ByteString("123", "ASCII"))

        val outPub = TestPublisher.manualProbe[ByteString]()
        val msg = BinaryMessage(Source.fromPublisher(outPub))
        pushMessage(msg)

        val outSub = outPub.expectSubscription()
        val outData1 = ByteString("abc", "ASCII")
        outSub.sendNext(outData1)
        expectFrameOnNetwork(Opcode.Binary, outData1, fin = false)

        val pingMask = Random.nextInt()
        val pingData = maskedASCII("pling", pingMask)._1
        val pingData0 = pingData.take(3)
        val pingData1 = pingData.drop(3)
        pushInput(frameHeader(Opcode.Ping, 5, fin = true, mask = Some(pingMask)) ++ pingData0)
        expectNoNetworkData()
        pushInput(pingData1)
        expectFrameOnNetwork(Opcode.Pong, ByteString("pling", "ASCII"), fin = true)

        val outData2 = ByteString("def", "ASCII")
        outSub.sendNext(outData2)
        expectFrameOnNetwork(Opcode.Continuation, outData2, fin = false)

        outSub.sendComplete()
        expectFrameOnNetwork(Opcode.Continuation, ByteString.empty, fin = true)

        val mask2 = Random.nextInt()
        val input2 = frameHeader(Opcode.Continuation, 3, fin = true, mask = Some(mask2)) ++ maskedASCII("456", mask2)._1
        pushInput(input2)
        sub.expectNext(ByteString("456", "ASCII"))
        s.request(1)
        sub.expectComplete()
      }
      "don't respond to unsolicited pong frames" in new ClientTestSetup {
        val data = frameHeader(Opcode.Pong, 6, fin = true) ++ ByteString("abcdef")
        pushInput(data)
        expectNoNetworkData()
      }

      List("ping", "pong").foreach { keepAliveMode =>
        def expectedOpcode = if (keepAliveMode == "ping") Opcode.Ping else Opcode.Pong

        s"automatically send keep-alive [$keepAliveMode] frames, with empty data, when configured on the server side" in
        new ServerTestSetup {
          override def websocketSettings: WebSocketSettings = // configures server to do keep-alive
            super.websocketSettings
              .withPeriodicKeepAliveMode(keepAliveMode)
              .withPeriodicKeepAliveMaxIdle(100.millis)

          expectFrameOnNetwork(expectedOpcode, ByteString.empty, fin = true)
          expectFrameOnNetwork(expectedOpcode, ByteString.empty, fin = true)
          expectFrameOnNetwork(expectedOpcode, ByteString.empty, fin = true)
        }
        s"automatically send keep-alive [$keepAliveMode] frames, with data payload, when configured on the server side" in
        new ServerTestSetup {
          val counter = new AtomicInteger()
          override def websocketSettings: WebSocketSettings = // configures server to do keep-alive
            super.websocketSettings
              .withPeriodicKeepAliveMode(keepAliveMode)
              .withPeriodicKeepAliveMaxIdle(100.millis)
              .withPeriodicKeepAliveData(() => ByteString(s"ping-${counter.incrementAndGet()}"))

          expectFrameOnNetwork(expectedOpcode, ByteString("ping-1"), fin = true)
          expectFrameOnNetwork(expectedOpcode, ByteString("ping-2"), fin = true)
          expectFrameOnNetwork(expectedOpcode, ByteString("ping-3"), fin = true)
        }

        s"automatically send keep-alive [$keepAliveMode] frames, with empty data, when configured on the client side" in
        new ClientTestSetup {
          override def websocketSettings: WebSocketSettings = // configures client to do keep-alive
            super.websocketSettings
              .withPeriodicKeepAliveMode(keepAliveMode)
              .withPeriodicKeepAliveMaxIdle(100.millis)

          expectFrameOnNetwork(expectedOpcode, ByteString.empty, fin = true)
          expectFrameOnNetwork(expectedOpcode, ByteString.empty, fin = true)
          expectFrameOnNetwork(expectedOpcode, ByteString.empty, fin = true)
        }
        s"automatically send keep-alive [$keepAliveMode] frames, with data payload, when configured on the client side" in
        new ClientTestSetup {
          val counter = new AtomicInteger()
          override def websocketSettings: WebSocketSettings = // configures client to do keep-alive
            super.websocketSettings
              .withPeriodicKeepAliveMode(keepAliveMode)
              .withPeriodicKeepAliveMaxIdle(100.millis)
              .withPeriodicKeepAliveData(() => ByteString(s"ping-${counter.incrementAndGet()}"))

          expectMaskedFrameOnNetwork(expectedOpcode, ByteString("ping-1"), fin = true)
          expectMaskedFrameOnNetwork(expectedOpcode, ByteString("ping-2"), fin = true)
          expectMaskedFrameOnNetwork(expectedOpcode, ByteString("ping-3"), fin = true)
        }

        s"send keep-alive [$keepAliveMode] frames with the largest allowed control frame payload" in
        new ServerTestSetup {
          val data = ByteString(Array.fill[Byte](125)('x'))
          override def websocketSettings: WebSocketSettings =
            super.websocketSettings
              .withPeriodicKeepAliveMode(keepAliveMode)
              .withPeriodicKeepAliveMaxIdle(100.millis)
              .withPeriodicKeepAliveData(() => data)

          expectFrameOnNetwork(expectedOpcode, data, fin = true)
        }

        s"fail instead of sending a keep-alive [$keepAliveMode] frame above the control frame payload limit" in
        new ServerTestSetup {
          override def websocketSettings: WebSocketSettings =
            super.websocketSettings
              .withPeriodicKeepAliveMode(keepAliveMode)
              .withPeriodicKeepAliveMaxIdle(100.millis)
              .withPeriodicKeepAliveData(() => ByteString(Array.fill[Byte](126)('x')))

          val error = messageIn.expectSubscriptionAndError()
          error shouldBe an[IllegalArgumentException]
          error.getMessage should include("at most 125 bytes")
          error.getMessage should include("returned 126 bytes")
          // no frame is written: the connection is torn down with the same failure
          netOut.ensureSubscription()
          netOut.expectError() shouldBe an[IllegalArgumentException]
        }
      }
    }
    "provide close behavior" should {
      "preserve a normal Close reason split inside a UTF-8 character by transport reads" in {
        val reason = "À bientôt"
        val reasonSize = ByteString(reason, "UTF-8").size
        ByteString(reason.take(1), "UTF-8").size shouldBe 2

        val result = Source.single(FrameEvent.closeFrame(1000, reason))
          .via(new FrameEventRenderer)
          .mapConcat { wire =>
            // The server sent one complete Close frame. Split its bytes, not the WebSocket frame.
            val splitAt = wire.size - reasonSize + 1
            List(wire.take(splitAt), wire.drop(splitAt))
          }
          .via(FrameEventParser)
          .via(FrameHandler.create(server = false))
          .runWith(Sink.seq)

        result.awaitResult(3.seconds.dilated) shouldBe Seq(FrameHandler.PeerClosed(Some(1000), reason))
      }
      "after receiving regular close frame when idle (user closes immediately)" in new ServerTestSetup {
        pushInput(closeFrame(Protocol.CloseCodes.Regular, mask = true))
        expectComplete(messageIn)

        netIn.expectNoMessage(100.millis) // especially the cancellation not yet
        expectNoNetworkData()
        messageOut.sendComplete()

        expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)
        netOut.expectComplete()
        netIn.expectCancellation()
      }
      "after receiving close frame without close code" in new ServerTestSetup {
        pushInput(frameHeader(Opcode.Close, 0, fin = true, mask = Some(Random.nextInt())))
        expectComplete(messageIn)

        messageOut.sendComplete()
        // especially mustn't be Protocol.CloseCodes.NoCodePresent
        expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)
        netOut.expectComplete()
        netIn.expectCancellation()
      }
      "after receiving regular close frame when idle (but some data was exchanged before)" in new ServerTestSetup {
        val msg = "äbcdef€\uffff"
        val input = frame(Opcode.Text, ByteString(msg, UTF_8), fin = true, mask = true)

        // send at least one regular frame to trigger #19340 afterwards
        pushInput(input)
        expectMessage(TextMessage.Strict(msg))

        pushInput(closeFrame(Protocol.CloseCodes.Regular, mask = true))
        expectComplete(messageIn)

        netIn.expectNoMessage(100.millis) // especially the cancellation not yet
        expectNoNetworkData()
        messageOut.sendComplete()

        expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)
        netOut.expectComplete()
        netIn.expectCancellation()
      }
      "after receiving regular close frame when idle (user still sends some data)" in new ServerTestSetup {
        pushInput(closeFrame(Protocol.CloseCodes.Regular, mask = true))
        expectComplete(messageIn)

        // sending another message is allowed before closing (inherently racy)
        val pub = TestPublisher.manualProbe[ByteString]()
        val msg = BinaryMessage(Source.fromPublisher(pub))
        pushMessage(msg)

        val data = ByteString("abc", "ASCII")
        val dataSub = pub.expectSubscription()
        dataSub.sendNext(data)
        expectFrameOnNetwork(Opcode.Binary, data, fin = false)

        dataSub.sendComplete()
        expectFrameOnNetwork(Opcode.Continuation, ByteString.empty, fin = true)

        messageOut.sendComplete()
        expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)
        netOut.expectComplete()
      }
      "after receiving regular close frame when fragmented message is still open" in new ServerTestSetup {
        pushInput(frameHeader(Protocol.Opcode.Binary, 0, fin = false, mask = Some(Random.nextInt())))
        val dataSource = expectBinaryMessage().dataStream
        val inSubscriber = TestSubscriber.manualProbe[ByteString]()
        dataSource.runWith(Sink.fromSubscriber(inSubscriber))
        val inSub = inSubscriber.expectSubscription()

        val outData = ByteString("def", "ASCII")
        val mask = Random.nextInt()
        pushInput(frameHeader(Protocol.Opcode.Continuation, 3, fin = false, mask = Some(mask)) ++ maskedBytes(outData,
          mask)._1)
        inSub.request(5)
        inSubscriber.expectNext(outData)

        pushInput(closeFrame(Protocol.CloseCodes.Regular, mask = true))

        // This is arguable: we could also just fail the subStream but complete the main message stream regularly.
        // However, truncating an ongoing message by closing without sending a `Continuation(fin = true)` first
        // could be seen as something being amiss.
        expectError(messageIn)
        inSubscriber.expectError()
        // truncation of open message

        // sending another message is allowed before closing (inherently racy)

        val pub = TestPublisher.manualProbe[ByteString]()
        val msg = BinaryMessage(Source.fromPublisher(pub))
        pushMessage(msg)

        val data = ByteString("abc", "ASCII")
        val dataSub = pub.expectSubscription()
        dataSub.sendNext(data)
        expectFrameOnNetwork(Opcode.Binary, data, fin = false)

        dataSub.sendComplete()
        expectFrameOnNetwork(Opcode.Continuation, ByteString.empty, fin = true)

        messageOut.sendComplete()
        expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)
        netOut.expectComplete()

      }
      "after receiving error close frame with close code and without reason" in new ServerTestSetup {
        pushInput(closeFrame(Protocol.CloseCodes.UnexpectedCondition, mask = true))
        val error = expectError(messageIn).asInstanceOf[PeerClosedConnectionException]
        error.closeCode shouldEqual Protocol.CloseCodes.UnexpectedCondition
        error.closeReason shouldEqual ""

        expectCloseCodeOnNetwork(Protocol.CloseCodes.UnexpectedCondition)
        messageOut.sendError(error)
        netOut.expectComplete()
        netIn.expectCancellation()
      }
      "after receiving error close frame with close code and with reason" in new ServerTestSetup {
        pushInput(closeFrame(Protocol.CloseCodes.UnexpectedCondition, mask = true,
          msg = "This alien landing came quite unexpected. Communication has been garbled."))
        val error = expectError(messageIn).asInstanceOf[PeerClosedConnectionException]
        error.closeCode shouldEqual Protocol.CloseCodes.UnexpectedCondition
        error.closeReason shouldEqual "This alien landing came quite unexpected. Communication has been garbled."

        expectCloseCodeOnNetwork(Protocol.CloseCodes.UnexpectedCondition)
        messageOut.sendError(error)
        netOut.expectComplete()
        netIn.expectCancellation()
      }
      // the inclusive bounds of the ranges CloseCodes.isValid accepts (1000 and 1001 are not error codes), and the
      // codes registered after RFC 6455
      List(
        Protocol.CloseCodes.Unacceptable,
        Protocol.CloseCodes.InconsistentData,
        Protocol.CloseCodes.ServiceRestart,
        Protocol.CloseCodes.TryAgainLater,
        Protocol.CloseCodes.BadGateway,
        3000,
        4999).foreach { code =>
        s"after receiving error close frame with valid close code $code (client)" in new ClientTestSetup {
          val reason = "peer service unavailable"
          pushInput(closeFrame(code, mask = false, msg = reason))
          val error = expectError(messageIn).asInstanceOf[PeerClosedConnectionException]
          error.closeCode shouldEqual code
          error.closeReason shouldEqual reason

          expectCloseCodeOnNetwork(code)
          messageOut.sendError(error)
          netIn.sendComplete()
          netOut.expectComplete()
        }
        s"after receiving error close frame with valid close code $code (server)" in new ServerTestSetup {
          val reason = "peer service unavailable"
          pushInput(closeFrame(code, mask = true, msg = reason))
          val error = expectError(messageIn).asInstanceOf[PeerClosedConnectionException]
          error.closeCode shouldEqual code
          error.closeReason shouldEqual reason

          expectCloseCodeOnNetwork(code)
          messageOut.sendError(error)
          netOut.expectComplete()
          netIn.expectCancellation()
        }
      }
      "after peer closes connection without sending a close frame" in new ServerTestSetup {
        netIn.expectRequest()
        netIn.sendComplete()

        expectComplete(messageIn)
        messageOut.sendComplete()

        expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)
        netOut.expectComplete()
      }
      "after peer closes connection in the middle of a fragmented message" in new ServerTestSetup {
        pushInput(frame(Opcode.Text, ByteString("Hel"), fin = false, mask = true))
        val text = TestSubscriber.probe[String]()
        expectTextMessage().textStream.runWith(Sink.fromSubscriber(text))
        text.requestNext("Hel")

        netIn.sendComplete()
        text.request(1).expectError() shouldBe a[ProtocolException]
        expectError(messageIn) shouldBe a[ProtocolException]

        expectProtocolErrorOnNetwork()
        netOut.expectComplete()
      }
      "after peer closes connection in the middle of a frame" in new ServerTestSetup {
        val mask = Random.nextInt()
        pushInput(frameHeader(Opcode.Binary, 5, fin = true, mask = Some(mask)) ++
          maskedBytes(ByteString("he"), mask)._1)
        val data = TestSubscriber.probe[ByteString]()
        expectBinaryMessage().dataStream.runWith(Sink.fromSubscriber(data))
        data.requestNext(ByteString("he"))

        netIn.sendComplete()
        data.request(1).expectError() shouldBe a[ProtocolException]
        expectError(messageIn) shouldBe a[ProtocolException]

        expectProtocolErrorOnNetwork()
        netOut.expectComplete()
      }
      "after peer closes connection in the middle of a control frame within a fragmented message" in
      new ServerTestSetup {
        pushInput(frame(Opcode.Text, ByteString("Hel"), fin = false, mask = true))
        val text = TestSubscriber.probe[String]()
        expectTextMessage().textStream.runWith(Sink.fromSubscriber(text))
        text.requestNext("Hel")

        val mask = Random.nextInt()
        pushInput(frameHeader(Opcode.Ping, 5, fin = true, mask = Some(mask)) ++ maskedBytes(ByteString("pi"), mask)._1)
        netIn.sendComplete()
        text.request(1).expectError() shouldBe a[ProtocolException]

        expectProtocolErrorOnNetwork()
        netOut.expectComplete()
      }
      for (opcode <- Seq(Opcode.Ping, Opcode.Pong, Opcode.Close))
        s"after peer closes connection in the middle of a $opcode frame between messages" in new ServerTestSetup {
          val mask = Random.nextInt()
          pushInput(frameHeader(opcode, 5, fin = true, mask = Some(mask)) ++ maskedBytes(ByteString("pi"), mask)._1)
          netIn.sendComplete()
          expectError(messageIn) shouldBe a[ProtocolException]

          expectProtocolErrorOnNetwork()
          netOut.expectComplete()
        }
      "without a second close frame if server closes connection in the middle of a frame after both close frames (client)" in
      new ClientTestSetup {
        messageOut.sendComplete()
        expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)
        pushInput(closeFrame(Protocol.CloseCodes.Regular, mask = false))
        expectComplete(messageIn)

        pushInput(frameHeader(Opcode.Text, 5, fin = true).take(1))
        netIn.sendComplete()
        netOut.expectComplete()
      }
      "after server closes connection in the middle of a fragmented message (client)" in new ClientTestSetup {
        pushInput(frame(Opcode.Text, ByteString("Hel"), fin = false, mask = false))
        val text = TestSubscriber.probe[String]()
        expectTextMessage().textStream.runWith(Sink.fromSubscriber(text))
        text.requestNext("Hel")

        netIn.sendComplete()
        text.request(1).expectError() shouldBe a[ProtocolException]
        expectError(messageIn) shouldBe a[ProtocolException]

        expectProtocolErrorOnNetwork()
        netOut.expectComplete()
      }
      "after peer closes connection right after the last part of a message that was not read yet" in
      new ServerTestSetup {
        pushInput(frame(Opcode.Text, ByteString("Hel"), fin = false, mask = true))
        val text = TestSubscriber.probe[String]()
        expectTextMessage().textStream.runWith(Sink.fromSubscriber(text))
        text.requestNext("Hel")

        pushInput(frame(Opcode.Continuation, ByteString("lo"), fin = true, mask = true))
        netIn.sendComplete()
        text.expectNoMessage(100.millis)

        text.requestNext("lo")
        text.request(1).expectComplete()
        expectComplete(messageIn)
        messageOut.sendComplete()

        expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)
        netOut.expectComplete()
      }
      "without a second close frame if peer closes connection in the middle of a message after user handler closed" in
      new ServerTestSetup {
        pushInput(frame(Opcode.Text, ByteString("Hel"), fin = false, mask = true))
        val text = TestSubscriber.probe[String]()
        expectTextMessage().textStream.runWith(Sink.fromSubscriber(text))
        text.requestNext("Hel")

        messageOut.sendComplete()
        expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)

        netIn.sendComplete()
        text.request(1).expectError() shouldBe a[ProtocolException]
        netOut.expectComplete()
      }
      "when user handler closes (simple)" in new ServerTestSetup {
        messageOut.sendComplete()
        expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)

        expectNoNetworkData() // wait for peer to close regularly
        pushInput(closeFrame(Protocol.CloseCodes.Regular, mask = true))

        expectComplete(messageIn)
        netOut.expectComplete()
        netIn.expectCancellation()
      }
      for (server <- Seq(false, true)) {
        val role = if (server) "server" else "client"
        s"reply to an in-flight Ping after normal application completion ($role)" in new TestSetup {
          protected def serverSide: Boolean = server
          override protected def closeTimeout: FiniteDuration = 10.seconds.dilated

          try {
            messageOut.sendComplete()
            val close = expectNetworkData(if (server) 4 else 8)
            if (server) close shouldBe ByteString(0x88, 0x02, 0x03, 0xE8)
            else {
              close.take(2) shouldBe ByteString(0x88, 0x82)
              ((close(6) ^ close(2)) & 0xFF) shouldBe 0x03
              ((close(7) ^ close(3)) & 0xFF) shouldBe 0xE8
            }

            // The probe has captured our Close without delivering it to the peer, whose Ping was already in flight.
            val ping =
              if (server) ByteString(0x89, 0x81, 0x01, 0x23, 0x45, 0x67, 0x79)
              else ByteString(0x89, 0x01, 0x78)
            pushInput(ping)
            val pong = expectNetworkData(if (server) 3 else 7)
            if (server) pong shouldBe ByteString(0x8A, 0x01, 0x78)
            else {
              pong.take(2) shouldBe ByteString(0x8A, 0x81)
              ((pong(6) ^ pong(2)) & 0xFF) shouldBe 0x78
            }

            pushInput(closeFrame(1000, mask = server))
            expectComplete(messageIn)
            if (!server) netIn.sendComplete()
            netOut.expectComplete()
            if (server) netIn.expectCancellation()
          } finally {
            messageIn.cancel()
            netOut.cancel()
          }
        }
      }
      "when user handler closes main stream and substream only afterwards" in new ServerTestSetup {
        // send half a message
        val pub = TestPublisher.manualProbe[ByteString]()
        val msg = BinaryMessage(Source.fromPublisher(pub))
        pushMessage(msg)

        val data = ByteString("abc", "ASCII")
        val dataSub = pub.expectSubscription()
        dataSub.sendNext(data)
        expectFrameOnNetwork(Opcode.Binary, data, fin = false)

        messageOut.sendComplete()
        expectNoNetworkData() // need to wait for substream to close

        dataSub.sendComplete()
        expectFrameOnNetwork(Opcode.Continuation, ByteString.empty, fin = true)
        expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)
        expectNoNetworkData() // wait for peer to close regularly

        pushInput(closeFrame(Protocol.CloseCodes.Regular, mask = true))

        expectComplete(messageIn)
        netOut.expectComplete()
        netIn.expectCancellation()
      }
      "if user handler fails" in new ServerTestSetup {
        EventFilter[RuntimeException](message = "Oops, user handler failed!", occurrences = 1)
          .intercept {
            messageOut.sendError(new RuntimeException("Oops, user handler failed!"))
            expectCloseCodeOnNetwork(Protocol.CloseCodes.UnexpectedCondition)

            expectNoNetworkData() // wait for peer to close regularly
            pushInput(closeFrame(Protocol.CloseCodes.Regular, mask = true))

            expectComplete(messageIn)
            netOut.expectComplete()
            netIn.expectCancellation()
          }
      }
      "if peer closes with invalid close frame" should {
        List(1004, 1005, 1006, 1015, 1016, 2999, 5000, 5700).foreach { code =>
          s"reject reserved or out-of-range close code $code" in new ServerTestSetup {
            pushInput(closeFrame(code, mask = true))

            val error = expectError(messageIn).asInstanceOf[PeerClosedConnectionException]
            error.closeCode shouldEqual Protocol.CloseCodes.ProtocolError
            error.closeReason shouldEqual s"Peer sent illegal close frame (invalid close code '$code')."

            expectCloseCodeOnNetwork(Protocol.CloseCodes.ProtocolError)
            netOut.expectComplete()
            netIn.expectCancellation()
          }
        }
        "close data of size 1" in new ServerTestSetup {
          pushInput(frameHeader(Opcode.Close, 1, mask = Some(Random.nextInt()), fin = true) ++ ByteString("x"))

          val error = expectError(messageIn).asInstanceOf[PeerClosedConnectionException]
          error.closeCode shouldEqual Protocol.CloseCodes.ProtocolError
          error.closeReason shouldEqual "Peer sent illegal close frame (close code must be length 2 but was 1)."

          expectCloseCodeOnNetwork(Protocol.CloseCodes.ProtocolError)
          netOut.expectComplete()
          netIn.expectCancellation()
        }
        "close message is invalid UTF8" in new ServerTestSetup {
          pushInput(closeFrame(Protocol.CloseCodes.UnexpectedCondition, mask = true,
            msgBytes = InvalidUtf8TwoByteSequence))

          val error = expectError(messageIn).asInstanceOf[PeerClosedConnectionException]
          error.closeCode shouldEqual Protocol.CloseCodes.ProtocolError
          error.closeReason shouldEqual "Peer sent illegal close frame (close reason message is invalid UTF8)."

          expectCloseCodeOnNetwork(Protocol.CloseCodes.ProtocolError)
          netOut.expectComplete()
          netIn.expectCancellation()
        }
      }
      for (pendingMessage <- Seq(false, true))
        s"handle control frames after the user handler cancelled its input${
            if (pendingMessage) " with a message waiting for demand" else ""
          }" in new ClientTestSetup {
          def pushText(text: String): Unit = pushInput(frame(Opcode.Text, ByteString(text), fin = true, mask = false))
          def expectPong(payload: ByteString): Unit = {
            pushInput(frame(Opcode.Ping, payload, fin = true, mask = false))
            expectMaskedFrameOnNetwork(Opcode.Pong, payload, fin = true)
          }

          if (pendingMessage) (1 to 5).foreach(i => pushText(s"unread $i")) else expectPong(ByteString("before"))
          messageIn.cancel()
          pushText("ignored 1")
          pushText("ignored 2")
          expectPong(ByteString("after"))

          pushInput(closeFrame(Protocol.CloseCodes.Regular, mask = false))
          messageOut.sendComplete()
          expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)
          netIn.sendComplete()
          netOut.expectComplete()
        }
      "timeout if user handler closes and peer doesn't send a close frame" in new ServerTestSetup {
        override protected def closeTimeout: FiniteDuration = 100.millis.dilated

        EventFilter.debug(pattern = "Peer did not acknowledge CLOSE frame after .*, closing underlying connection now.",
          occurrences = 1).intercept {
          messageOut.sendComplete()
          expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)

          netOut.expectComplete()
          netIn.expectCancellation()
        }
      }
      "timeout after we close after error and peer doesn't send a close frame" in new ServerTestSetup {
        override protected def closeTimeout: FiniteDuration = 100.millis.dilated

        pushInput(frameHeader(Opcode.Binary, 0, fin = true, rsv1 = true))
        expectProtocolErrorOnNetwork()
        messageOut.sendComplete()

        netOut.expectComplete()
        netIn.expectCancellation()
      }
      "ignore frames peer sends after close frame" in new ServerTestSetup {
        pushInput(closeFrame(Protocol.CloseCodes.Regular, mask = true))

        expectComplete(messageIn)

        pushInput(frameHeader(Opcode.Binary, 0, fin = true))
        messageOut.sendComplete()
        expectCloseCodeOnNetwork(Protocol.CloseCodes.Regular)

        netOut.expectComplete()
        netIn.expectCancellation()
      }
    }
    "reject unexpected frames" should {
      "reserved bits set" should {
        "rsv1" in new ServerTestSetup {
          pushInput(frameHeader(Opcode.Binary, 0, fin = true, rsv1 = true))
          expectProtocolErrorOnNetwork()
        }
        "rsv2" in new ServerTestSetup {
          pushInput(frameHeader(Opcode.Binary, 0, fin = true, rsv2 = true))
          expectProtocolErrorOnNetwork()
        }
        "rsv3" in new ServerTestSetup {
          pushInput(frameHeader(Opcode.Binary, 0, fin = true, rsv3 = true))
          expectProtocolErrorOnNetwork()
        }
      }
      "highest bit of 64-bit length is set" in new ServerTestSetup {

        import BitBuilder._

        val header =
          b"""0000          # flags
                  xxxx=1    # opcode
              1             # mask?
               xxxxxxx=7f   # length
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx=ffffffff
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx=ffffffff # length64
              00000000
              00000000
              00000000
              00000000 # empty mask
          """

        pushInput(header)
        expectProtocolErrorOnNetwork()
      }
      "16-bit length for a payload shorter than 126 bytes" in new ServerTestSetup {
        // 0x82: FIN + Binary, 0xFE: masked + 16-bit length form, 0x0005: length, zero mask
        pushInput(ByteString(0x82, 0xFE, 0x00, 0x05, 0, 0, 0, 0) ++ ByteString("abcde", "ASCII"))
        expectProtocolErrorOnNetwork()
      }
      "64-bit length for a payload shorter than 65536 bytes" in new ServerTestSetup {
        // 0x82: FIN + Binary, 0xFF: masked + 64-bit length form, 100 as 64-bit length, zero mask
        pushInput(ByteString(0x82, 0xFF, 0, 0, 0, 0, 0, 0, 0, 100, 0, 0, 0, 0) ++ ByteString(new Array[Byte](100)))
        expectProtocolErrorOnNetwork()
      }
      "16-bit length for a payload shorter than 126 bytes on the client side" in new ClientTestSetup {
        // 0x81: FIN + Text, 0x7E: unmasked + 16-bit length form, 0x0005: length
        pushInput(ByteString(0x81, 0x7E, 0x00, 0x05) ++ ByteString("abcde", "ASCII"))
        expectProtocolErrorOnNetwork()
      }
      "control frame bigger than 125 bytes" in new ServerTestSetup {
        pushInput(frameHeader(Opcode.Ping, 126, fin = true, mask = Some(0)))
        expectProtocolErrorOnNetwork()
      }
      "fragmented control frame" in new ServerTestSetup {
        pushInput(frameHeader(Opcode.Ping, 0, fin = false, mask = Some(0)))
        expectProtocolErrorOnNetwork()
      }
      "unexpected continuation frame" in new ServerTestSetup {
        pushInput(frameHeader(Opcode.Continuation, 0, fin = false, mask = Some(0)))
        expectProtocolErrorOnNetwork()
      }
      "unexpected data frame when waiting for continuation" in new ServerTestSetup {
        pushInput(frameHeader(Opcode.Binary, 0, fin = false) ++
          frameHeader(Opcode.Binary, 0, fin = false))
        expectProtocolErrorOnNetwork()
      }
      "invalid utf8 encoding for single frame message" in new ClientTestSetup {
        val data = InvalidUtf8TwoByteSequence

        pushInput(frameHeader(Opcode.Text, 2, fin = true) ++ data)
        expectCloseCodeOnNetwork(Protocol.CloseCodes.InconsistentData)
      }
      "invalid utf8 encoding for streamed frame" in new ClientTestSetup {
        val data = InvalidUtf8TwoByteSequence

        pushInput(frameHeader(Opcode.Text, 0, fin = false) ++
          frameHeader(Opcode.Continuation, 2, fin = true) ++
          data)
        expectCloseCodeOnNetwork(Protocol.CloseCodes.InconsistentData)
      }
      "truncated utf8 encoding for single frame message" in new ClientTestSetup {
        val data = ByteString("€", UTF_8).take(1) // half a euro
        pushInput(frameHeader(Opcode.Text, 1, fin = true) ++ data)
        expectCloseCodeOnNetwork(Protocol.CloseCodes.InconsistentData)
      }
      "truncated utf8 encoding for streamed frame" in new ClientTestSetup {
        val data = ByteString("€", UTF_8).take(1) // half a euro
        pushInput(frameHeader(Opcode.Text, 0, fin = false) ++
          frameHeader(Opcode.Continuation, 1, fin = true) ++
          data)
        expectCloseCodeOnNetwork(Protocol.CloseCodes.InconsistentData)
      }
      "half a surrogate pair in utf8 encoding for a strict frame" in new ClientTestSetup {
        val data = ByteString(0xED, 0xA0, 0x80) // not strictly supported by utf-8
        pushInput(frameHeader(Opcode.Text, 3, fin = true) ++ data)
        expectCloseCodeOnNetwork(Protocol.CloseCodes.InconsistentData)
      }
      "half a surrogate pair in utf8 encoding for a streamed frame" in new ClientTestSetup {
        val data = ByteString(0xED, 0xA0, 0x80) // not strictly supported by utf-8
        pushInput(frameHeader(Opcode.Text, 0, fin = false))
        pushInput(frameHeader(Opcode.Continuation, 3, fin = true) ++ data)

        // Kids, always drain your entities
        messageIn.requestNext() match {
          case b: TextMessage =>
            b.textStream.runWith(Sink.ignore)
          case _ =>
        }

        expectError(messageIn)

        expectCloseCodeOnNetwork(Protocol.CloseCodes.InconsistentData)
      }
      "unmasked input on the server side" in new ServerTestSetup {
        val data = ByteString("abcdef", "ASCII")
        val input = frameHeader(Opcode.Binary, 6, fin = true) ++ data

        pushInput(input)
        expectProtocolErrorOnNetwork()
      }
      "unmasked input on the server side for empty frame" in new ServerTestSetup {
        val input = frameHeader(Opcode.Binary, 0, fin = true)

        pushInput(input)
        expectProtocolErrorOnNetwork()
      }
      "masked input on the client side" in new ClientTestSetup {
        val mask = Random.nextInt()
        val input = frameHeader(Opcode.Binary, 6, fin = true, mask = Some(mask)) ++ maskedASCII("abcdef", mask)._1

        pushInput(input)
        expectProtocolErrorOnNetwork()
      }
      "masked input on the client side for empty frame" in new ClientTestSetup {
        val mask = Random.nextInt()
        val input = frameHeader(Opcode.Binary, 0, fin = true, mask = Some(mask))

        pushInput(input)
        expectProtocolErrorOnNetwork()
      }
    }
    "convert any message to strict message" should {
      val msg = "JKS*s';@"
      val pre = "pre"
      val post = "post"
      "convert streamed text with multiple elements to strict text" in {
        Await.result(
          TextMessage
            .Streamed(Source(pre :: msg :: post :: Nil))
            .toStrict(1.second), 1.second) should be(TextMessage.Strict(pre + msg + post))
      }
      "convert streamed binary with multiple elements to strict binary" in {
        Await.result(
          BinaryMessage
            .Streamed(Source(ByteString(pre.getBytes(UTF_8)) :: ByteString(msg.getBytes(UTF_8)) :: ByteString(
              post.getBytes(UTF_8)) :: Nil))
            .toStrict(1.second), 1.second) should be(
          BinaryMessage.Strict(ByteString((pre + msg + post).getBytes(UTF_8))))
      }
      "convert streamed text to strict text" in {
        Await.result(
          TextMessage
            .Streamed(Source.single(msg))
            .toStrict(1.second), 1.second) should be(TextMessage.Strict(msg))
      }
      "convert streamed binary to strict binary" in {
        Await.result(
          BinaryMessage
            .Streamed(Source.single(ByteString(msg.getBytes(UTF_8))))
            .toStrict(1.second), 1.second) should be(BinaryMessage.Strict(ByteString(msg.getBytes(UTF_8))))
      }
      "convert streamed text to strict text if stream is empty" in {
        Await.result(
          TextMessage
            .Streamed(Source.empty)
            .toStrict(1.second), 1.second) should be(TextMessage.Strict(""))
      }
      "convert streamed binary to strict binary if stream is empty" in {
        Await.result(
          BinaryMessage
            .Streamed(Source.empty)
            .toStrict(1.second), 1.second) should be(BinaryMessage.Strict(ByteString()))
      }
      // The infinite streams are slow, because an unthrottled source fills the heap until the timeout.
      "convert streamed text to strict text if stream is infinite" in {
        val strict = TextMessage
          .Streamed(Source.tick(Duration.Zero, 10.millis, msg))
          .toStrict(100.millis.dilated)

        Await.result(strict.failed, 5.seconds.dilated) shouldBe a[TimeoutException]
      }
      "convert streamed binary to strict binary if stream is infinite" in {
        val strict = BinaryMessage
          .Streamed(Source.tick(Duration.Zero, 10.millis, ByteString(msg.getBytes(UTF_8))))
          .toStrict(100.millis.dilated)

        Await.result(strict.failed, 5.seconds.dilated) shouldBe a[TimeoutException]
      }
    }
    "support per-message-compression extension" in pending
  }

  class ServerTestSetup extends TestSetup {
    protected def serverSide: Boolean = true
  }
  class ClientTestSetup extends TestSetup {
    protected def serverSide: Boolean = false
  }
  abstract class TestSetup {
    protected def serverSide: Boolean
    protected def closeTimeout: FiniteDuration = 1.second.dilated
    protected def websocketSettings: WebSocketSettings =
      if (serverSide) WebSocketSettingsImpl.serverFromRoot(system.settings.config)
      else WebSocketSettingsImpl.clientFromRoot(system.settings.config)

    val netIn = TestPublisher.probe[ByteString]()
    val netOut = ByteStringSinkProbe()
    val messageIn = TestSubscriber.probe[Message]()
    val messageOut = TestPublisher.probe[Message]()
    protected def incomingMessages: Flow[Message, Message, NotUsed] = Flow[Message]
    val messageHandler: Flow[Message, Message, NotUsed] =
      Flow.fromSinkAndSource(
        incomingMessages.buffer(1, OverflowStrategy.backpressure).to(Sink.fromSubscriber(messageIn)), // alternatively need to request(1) before expectComplete
        Source.fromPublisher(messageOut))

    def pushInput(data: ByteString): Unit = netIn.sendNext(data)

    def pushMessage(msg: Message): Unit = messageOut.sendNext(msg)

    Source.fromPublisher(netIn)
      .via(LogByteStringTools.logByteString("netIn", 1000))
      .via(FrameEventParser)
      .via(printEvent("stackIn"))
      .via(WebSocket
        .stack(serverSide, websocketSettings = websocketSettings, closeTimeout = closeTimeout, log = system.log)
        .join(messageHandler))
      .via(printEvent("stackOut"))
      .via(new FrameEventRenderer)
      .via(LogByteStringTools.logByteString("netOut", 1000))
      .buffer(1, OverflowStrategy.backpressure) // alternatively need to request(1) before expectComplete
      .to(netOut.sink)
      .run()

    def expectMessage(message: Message): Unit = messageIn.requestNext(message)

    def expectBinaryMessage(message: BinaryMessage): Unit = expectBinaryMessage() shouldEqual message

    def expectBinaryMessage(): BinaryMessage = expectMessage().asInstanceOf[BinaryMessage]

    def expectTextMessage(message: TextMessage): Unit = expectTextMessage() shouldEqual message

    def expectTextMessage(): TextMessage = expectMessage().asInstanceOf[TextMessage]

    def expectMessage(): Message = messageIn.requestNext()

    def expectNetworkData(data: ByteString): Unit = {
      val got = expectNetworkData(data.size)
      got.utf8String shouldEqual data.utf8String
    }

    def expectFrameOnNetwork(opcode: Opcode, data: ByteString, fin: Boolean): Unit = {
      expectFrameHeaderOnNetwork(opcode, data.size, fin)
      expectNetworkData(data)
    }

    def expectMaskedFrameOnNetwork(opcode: Opcode, data: ByteString, fin: Boolean): Unit = {
      val Some(mask) = expectFrameHeaderOnNetwork(opcode, data.size, fin)
      val masked = maskedBytes(data, mask)._1
      expectNetworkData(masked)
    }

    final def expectNetworkData(bytes: Int): ByteString = netOut.expectBytes(bytes)

    /** Returns the mask if any is available */
    def expectFrameHeaderOnNetwork(opcode: Opcode, length: Long, fin: Boolean): Option[Int] = {
      val (op, l, f, m) = expectFrameHeaderOnNetwork()
      op shouldEqual opcode
      l shouldEqual length
      f shouldEqual fin
      m
    }

    def expectFrameHeaderOnNetwork(): (Opcode, Long, Boolean, Option[Int]) = {
      val header = expectNetworkData(2)

      val fin = (header(0) & Protocol.FIN_MASK) != 0
      val op = header(0) & Protocol.OP_MASK

      val hasMask = (header(1) & Protocol.MASK_MASK) != 0
      val length7 = header(1) & Protocol.LENGTH_MASK
      val length: Long = length7 match {
        case 126 =>
          val length16Bytes = expectNetworkData(2)
          (length16Bytes(0) & 0xFF) << 8 | (length16Bytes(1) & 0xFF) << 0
        case 127 =>
          val length64Bytes = expectNetworkData(8)
          (length64Bytes(0) & 0xFF).toLong << 56 |
          (length64Bytes(1) & 0xFF).toLong << 48 |
          (length64Bytes(2) & 0xFF).toLong << 40 |
          (length64Bytes(3) & 0xFF).toLong << 32 |
          (length64Bytes(4) & 0xFF).toLong << 24 |
          (length64Bytes(5) & 0xFF).toLong << 16 |
          (length64Bytes(6) & 0xFF).toLong << 8 |
          (length64Bytes(7) & 0xFF).toLong << 0
        case x => x
      }
      val mask =
        if (hasMask) {
          val maskBytes = expectNetworkData(4)
          val mask =
            (maskBytes(0) & 0xFF) << 24 |
            (maskBytes(1) & 0xFF) << 16 |
            (maskBytes(2) & 0xFF) << 8 |
            (maskBytes(3) & 0xFF) << 0
          Some(mask)
        } else None

      (Opcode.forCode(op.toByte), length, fin, mask)
    }

    def expectProtocolErrorOnNetwork(): Unit = expectCloseCodeOnNetwork(Protocol.CloseCodes.ProtocolError)

    def expectCloseCodeOnNetwork(expectedCode: Int): Unit = {
      val (opcode, length, true, mask) = expectFrameHeaderOnNetwork()
      opcode shouldEqual Opcode.Close
      length should be >= 2.toLong

      val rawData = expectNetworkData(length.toInt)
      val data = mask match {
        case Some(m) => FrameEventParser.mask(rawData, m)._1
        case None    => rawData
      }

      val code = ((data(0) & 0xFF) << 8) | ((data(1) & 0xFF) << 0)
      code shouldEqual expectedCode
    }

    def expectNoNetworkData(): Unit = netOut.expectNoBytes(100.millis.dilated)

    def expectComplete[T](probe: TestSubscriber.Probe[T]): Unit = {
      probe.ensureSubscription()
      probe.request(1)
      probe.expectComplete()
    }

    def expectError[T](probe: TestSubscriber.Probe[T]): Throwable = {
      probe.ensureSubscription()
      probe.request(1)
      probe.expectError()
    }

  }

  def printEvent[T](marker: String): Flow[T, T, NotUsed] = Flow[T].log(marker)
}
