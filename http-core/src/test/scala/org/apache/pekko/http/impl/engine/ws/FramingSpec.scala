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

import scala.concurrent.duration._
import org.scalatest.matchers.Matcher
import org.apache.pekko
import pekko.util.ByteString
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.http.impl.util._
import pekko.testkit._
import Protocol.Opcode

class FramingSpec extends PekkoSpecWithMaterializer {
  import BitBuilder._

  "The WebSocket parser/renderer round-trip should work for" should {
    "the frame header" should {
      "interpret flags correctly" should {
        "FIN" in {
          b"""1000     # flags
                  0000 # opcode
              0        # mask?
               0000000 # length
          """ should parseTo(FrameHeader(Opcode.Continuation, None, 0, fin = true))
        }
        "RSV1" in {
          b"""0100     # flags
                  0000 # opcode
              0        # mask?
               0000000 # length
          """ should parseTo(FrameHeader(Opcode.Continuation, None, 0, fin = false, rsv1 = true))
        }
        "RSV2" in {
          b"""0010     # flags
                  0000 # opcode
              0        # mask?
               0000000 # length
          """ should parseTo(FrameHeader(Opcode.Continuation, None, 0, fin = false, rsv2 = true))
        }
        "RSV3" in {
          b"""0001     # flags
                  0000 # opcode
              0        # mask?
               0000000 # length
          """ should parseTo(FrameHeader(Opcode.Continuation, None, 0, fin = false, rsv3 = true))
        }
      }
      "interpret opcode correctly" should {
        "Continuation" in {
          b"""0000       # flags
                  xxxx=0 # opcode
              0          # mask?
               0000000   # length
          """ should parseTo(FrameHeader(Opcode.Continuation, None, 0, fin = false))
        }
        "Text" in {
          b"""0000       # flags
                  xxxx=1 # opcode
              0          # mask?
               0000000   # length
          """ should parseTo(FrameHeader(Opcode.Text, None, 0, fin = false))
        }
        "Binary" in {
          b"""0000       # flags
                  xxxx=2 # opcode
              0          # mask?
               0000000   # length
          """ should parseTo(FrameHeader(Opcode.Binary, None, 0, fin = false))
        }

        "Close" in {
          b"""0000       # flags
                  xxxx=8 # opcode
              0          # mask?
               0000000   # length
          """ should parseTo(FrameHeader(Opcode.Close, None, 0, fin = false))
        }
        "Ping" in {
          b"""0000       # flags
                  xxxx=9 # opcode
              0          # mask?
               0000000   # length
          """ should parseTo(FrameHeader(Opcode.Ping, None, 0, fin = false))
        }
        "Pong" in {
          b"""0000       # flags
                  xxxx=a # opcode
              0          # mask?
               0000000   # length
          """ should parseTo(FrameHeader(Opcode.Pong, None, 0, fin = false))
        }

        "Other" in {
          b"""0000       # flags
                  xxxx=6 # opcode
              0          # mask?
               0000000   # length
          """ should parseTo(FrameHeader(Opcode.Other(6), None, 0, fin = false))
        }
      }
      "read mask correctly" in {
        b"""0000     # flags
                0000 # opcode
            1        # mask?
             0000000 # length
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=a1b2c3d4
          """ should parseTo(FrameHeader(Opcode.Continuation, Some(0xA1B2C3D4), 0, fin = false))
      }
      "read length" should {
        "< 126" in {
          b"""0000       # flags
                  xxxx=0 # opcode
              0          # mask?
               xxxxxxx=5 # length
          """ should parseTo(FrameHeader(Opcode.Continuation, None, 5, fin = false))
        }
        "126" in {
          b"""0000          # flags
                  xxxx=0    # opcode
              0             # mask?
               xxxxxxx=7e   # length
              xxxxxxxx
              xxxxxxxx=007e # length16
          """ should parseTo(FrameHeader(Opcode.Continuation, None, 126, fin = false))
        }
        "127" in {
          b"""0000          # flags
                  xxxx=0    # opcode
              0             # mask?
               xxxxxxx=7e   # length
              xxxxxxxx
              xxxxxxxx=007f # length16
          """ should parseTo(FrameHeader(Opcode.Continuation, None, 127, fin = false))
        }
        "127 < length < 65536" in {
          b"""0000          # flags
                  xxxx=0    # opcode
              0             # mask?
               xxxxxxx=7e   # length
              xxxxxxxx
              xxxxxxxx=d28e # length16
          """ should parseTo(FrameHeader(Opcode.Continuation, None, 0xD28E, fin = false))
        }
        "65535" in {
          b"""0000          # flags
                  xxxx=0    # opcode
              0             # mask?
               xxxxxxx=7e   # length
              xxxxxxxx
              xxxxxxxx=ffff # length16
          """ should parseTo(FrameHeader(Opcode.Continuation, None, 0xFFFF, fin = false))
        }
        "65536" in {
          b"""0000          # flags
                  xxxx=0    # opcode
              0             # mask?
               xxxxxxx=7f   # length
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx=0000000000010000 # length64
          """ should parseTo(FrameHeader(Opcode.Continuation, None, 0x10000, fin = false))
        }
        "> 65536" in {
          b"""0000          # flags
                  xxxx=0    # opcode
              0             # mask?
               xxxxxxx=7f   # length
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx=0000000123456789 # length64
          """ should parseTo(FrameHeader(Opcode.Continuation, None, 0x123456789L, fin = false))
        }
        "Long.MaxValue" in {
          b"""0000          # flags
                  xxxx=0    # opcode
              0             # mask?
               xxxxxxx=7f   # length
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx=7fffffffffffffff # length64
          """ should parseTo(FrameHeader(Opcode.Continuation, None, Long.MaxValue, fin = false))
        }
      }
      // RFC 6455 section 5.2: "the minimal number of bytes MUST be used to encode the length"
      "reject a length that is not minimally encoded" should {
        def notMinimal(length: Long): String = s"Payload length $length was not encoded in the minimal number of bytes"

        Seq(0, 5, 125).foreach { length =>
          s"$length in the 16-bit form" in {
            // Binary frame, unmasked, 7-bit length 126, then the 16-bit length
            (ByteString(0x02, 0x7E) ++ WSTestUtils.shortBE(length)) should failToParseWith(notMinimal(length))
          }
        }
        Seq(0L, 100L, 126L, 65535L).foreach { length =>
          s"$length in the 64-bit form" in {
            // Binary frame, unmasked, 7-bit length 127, then the 64-bit length
            val length64 = ByteString.newBuilder.putLong(length)(java.nio.ByteOrder.BIG_ENDIAN).result()
            (ByteString(0x02, 0x7F) ++ length64) should failToParseWith(notMinimal(length))
          }
        }
      }
    }

    "a partial frame" in {
      val header =
        b"""0000       # flags
                xxxx=1 # opcode
            0          # mask?
             xxxxxxx=5 # length
          """
      val data = ByteString("abc")

      (header ++ data) should parseTo(
        FrameStart(
          FrameHeader(Opcode.Text, None, 5, fin = false),
          data))
    }
    "a partial frame of total size > Int.MaxValue" in {
      val header =
        b"""0000          # flags
                  xxxx=0    # opcode
              0             # mask?
               xxxxxxx=7f   # length
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx=00000000ffffffff # length64
          """
      val data = ByteString("abc", "ASCII")

      Seq(header, data) should parseMultipleTo(
        FrameStart(FrameHeader(Opcode.Continuation, None, 0xFFFFFFFFL, fin = false), ByteString.empty),
        FrameData(data, lastPart = false))
    }
    "a full frame" in {
      val header =
        b"""0000       # flags
                xxxx=0 # opcode
            0          # mask?
             xxxxxxx=5 # length
        """
      val data = ByteString("abcde")

      (header ++ data) should parseTo(
        FrameStart(FrameHeader(Opcode.Continuation, None, 5, fin = false), data))
    }
    "a full frame in chunks" in {
      val header =
        b"""0000       # flags
                xxxx=1 # opcode
            0          # mask?
             xxxxxxx=5 # length
          """
      val data1 = ByteString("abc")
      val data2 = ByteString("de")

      val expectedHeader = FrameHeader(Opcode.Text, None, 5, fin = false)
      Seq(header, data1, data2) should parseMultipleTo(
        FrameStart(expectedHeader, ByteString.empty),
        FrameData(data1, lastPart = false),
        FrameData(data2, lastPart = true))
    }
    "several frames" in {
      val header1 =
        b"""0000       # flags
                xxxx=0 # opcode
            0          # mask?
             xxxxxxx=5 # length
        """

      val header2 =
        b"""0000       # flags
                xxxx=0 # opcode
            0          # mask?
             xxxxxxx=7 # length
        """

      val data1 = ByteString("abcde")
      val data2 = ByteString("abc")

      (header1 ++ data1 ++ header2 ++ data2) should parseTo(
        FrameStart(FrameHeader(Opcode.Continuation, None, 5, fin = false), data1),
        FrameStart(FrameHeader(Opcode.Continuation, None, 7, fin = false), data2))
    }
  }

  "The WebSocket parser" should {
    def frame(size: Int, mask: Option[Int]): FrameStart =
      FrameStart(FrameHeader(Opcode.Binary, mask, size, fin = true), ByteString("d" * size))

    // renders the frames into one read, and returns the read and the data of the first frame that is parsed from it
    def parseOneRead(frames: FrameStart*)(cut: ByteString => ByteString): (ByteString, ByteString) = {
      val read = cut(renderToByteString(frames)).compact
      (read, Source.single(read).via(FrameEventParser).runWith(Sink.head).awaitResult(1.second.dilated).data)
    }

    for (mask <- Seq(None, Some(0xFEDCBA09))) {
      val kind = if (mask.isDefined) "masked" else "unmasked"

      s"not copy the data of the first $kind frame of a read if it makes up at least half of the read" in {
        val (read, data) = parseOneRead(frame(1000, mask), frame(500, mask))(identity)
        data shouldBe ByteString("d" * 1000)
        data.asByteBuffersUnsafe.map(_.array eq read.toArrayUnsafe()) shouldBe Seq(true)

        val (cutRead, cutData) = parseOneRead(frame(1000, mask))(_.dropRight(10))
        cutData shouldBe ByteString("d" * 990)
        cutData.asByteBuffersUnsafe.map(_.array eq cutRead.toArrayUnsafe()) shouldBe Seq(true)
      }

      s"not let the data of the first $kind frame of a read keep the read alive if it makes up less than half" in {
        val (_, data) = parseOneRead(frame(1000, mask), frame(1001, mask))(identity)
        data shouldBe ByteString("d" * 1000)
        data.asByteBuffersUnsafe.map(_.array.length) shouldBe Seq(1000)
      }
    }
  }

  private def parseTo(events: FrameEvent*): Matcher[ByteString] =
    parseMultipleTo(events: _*).compose(Seq(_))

  private def parseMultipleTo(events: FrameEvent*): Matcher[Seq[ByteString]] =
    equal(events).matcher[Seq[FrameEvent]].compose {
      (chunks: Seq[ByteString]) =>
        val result = parseToEvents(chunks)
        result shouldEqual events
        val rendered = renderToByteString(result)
        rendered shouldEqual chunks.reduce(_ ++ _)
        result
    }

  private def failToParseWith(message: String): Matcher[ByteString] =
    equal(ProtocolException(message): Throwable).matcher[Throwable].compose { (bytes: ByteString) =>
      Source.single(bytes).via(FrameEventParser).runFold(Vector.empty[FrameEvent])(_ :+ _)
        .failed.awaitResult(1.second.dilated)
    }

  private def parseToEvents(bytes: Seq[ByteString]): Seq[FrameEvent] =
    Source(bytes.toVector).via(FrameEventParser).runFold(Vector.empty[FrameEvent])(_ :+ _)
      .awaitResult(1.second.dilated)
  private def renderToByteString(events: Seq[FrameEvent]): ByteString =
    Source(events).via(newRenderer()).runFold(ByteString.empty)(_ ++ _)
      .awaitResult(1.second.dilated)

  protected def newRenderer(): FrameEventRenderer = new FrameEventRenderer

  private implicit def headerToEvent(header: FrameHeader): FrameEvent =
    FrameStart(header, ByteString.empty)
}
