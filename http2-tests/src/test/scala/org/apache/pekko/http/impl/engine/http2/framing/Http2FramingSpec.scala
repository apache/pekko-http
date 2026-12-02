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

package org.apache.pekko.http.impl.engine.http2
package framing

import scala.concurrent.duration._

import FrameEvent._

import org.apache.pekko
import pekko.event.Logging
import pekko.http.impl.engine.http2.Http2Protocol.ErrorCode
import pekko.http.impl.engine.http2.hpack.HeaderCompression
import pekko.http.impl.engine.rendering.DateHeaderRendering
import pekko.http.impl.engine.ws.BitBuilder
import pekko.http.impl.util._
import pekko.http.scaladsl.model.{
  AttributeKey,
  AttributeKeys,
  DateTime,
  HttpResponse,
  SimpleRequestResponseAttribute,
  Trailer,
  Uri
}
import pekko.http.scaladsl.model.headers.{ Date, RawHeader }
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.testkit._
import pekko.util.ByteString

import org.scalatest.matchers.Matcher

class Http2FramingSpec extends PekkoSpecWithMaterializer {
  import BitBuilder._

  import pekko.http.impl.engine.http2._

  "The HTTP/2 parser/renderer round-trip should work for" should {
    "DATA frames" should {
      "without padding" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=5   # length
            00000000     # type = 0x0 = DATA
            00000001     # flags = END_STREAM
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=234223ab # stream ID
            xxxxxxxx=61  # data
            xxxxxxxx=62
            xxxxxxxx=63
            xxxxxxxx=64
            xxxxxxxx=65
         """ should parseTo(DataFrame(0x234223AB, endStream = true, ByteString("abcde")))
      }
      "with padding" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=c   # length = 11 = 1 byte padding size + 5 bytes padding + 6 bytes data
            00000000     # type = 0x0 = DATA
            00001000     # flags = PADDED
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=234223ab # stream ID
            xxxxxxxx=5
            xxxxxxxx=62  # data
            xxxxxxxx=63
            xxxxxxxx=64
            xxxxxxxx=65
            xxxxxxxx=66
            xxxxxxxx=67
            00000000     # padding
            00000000
            00000000
            00000000
            00000000
         """ should parseTo(DataFrame(0x234223AB, endStream = false, ByteString("bcdefg")), checkRendering = false)
      }
    }
    "HEADER frames" should {
      "without padding + priority settings" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=5   # length
            xxxxxxxx=1   # type = 0x1 = HEADERS
            00000100     # flags = END_HEADERS
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=3546 # stream ID
            xxxxxxxx=61  # data
            xxxxxxxx=62
            xxxxxxxx=63
            xxxxxxxx=64
            xxxxxxxx=65
         """ should parseTo(HeadersFrame(0x3546, endStream = false, endHeaders = true, ByteString("abcde"), None))
      }
      "with padding but without priority settings" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=a   # length = 10 = 1 byte padding size + 3 bytes padding + 6 bytes payload
            xxxxxxxx=1   # type = 0x1 = HEADERS
            00001000     # flags = PADDED
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=3546 # stream ID
            xxxxxxxx=3   # amount of padding
            xxxxxxxx=62  # data
            xxxxxxxx=63
            xxxxxxxx=64
            xxxxxxxx=65
            xxxxxxxx=66
            xxxxxxxx=67
            00000000     # padding
            00000000
            00000000
         """ should parseTo(HeadersFrame(0x3546, endStream = false, endHeaders = false, ByteString("bcdefg"), None),
          checkRendering = false)
      }
      "without padding but with priority settings" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=9   # length = 9 = 4 bytes stream dependency + 1 byte weight + 4 bytes payload
            xxxxxxxx=1   # type = 0x1 = HEADERS
            00100000     # flags = PRIORITY
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=3546 # stream ID
            0            # E flag unset
             xxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=abdef0 # stream dependency
            xxxxxxxx=bd  # weight
            xxxxxxxx=63  # data
            xxxxxxxx=64
            xxxxxxxx=65
            xxxxxxxx=66
         """ should parseTo(HeadersFrame(0x3546, endStream = false, endHeaders = false, ByteString("cdef"),
          Some(PriorityFrame(0x3546, false, 0xABDEF0, 0xBD))))
      }
      "PUSH_PROMISE frame" should {
        "without padding" in {
          b"""xxxxxxxx
              xxxxxxxx
              xxxxxxxx=9   # length
              xxxxxxxx=5   # type = 0x5 = PUSH_PROMISE
              00000100     # flags = END_HEADERS
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx=12345 # stream ID
              0xxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx=12 # promised stream ID
              xxxxxxxx=61 # payload
              xxxxxxxx=62
              xxxxxxxx=63
              xxxxxxxx=64
              xxxxxxxx=65
         """ should parseTo(PushPromiseFrame(0x12345, endHeaders = true, 0x12, ByteString("abcde")))
        }
        "with padding" in {
          b"""xxxxxxxx
              xxxxxxxx
              xxxxxxxx=c  # length
              xxxxxxxx=5  # type = 0x5 = PUSH_PROMISE
              00001100    # flags = END_HEADERS | PADDED
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx=54321 # stream ID
              xxxxxxxx=2
              0xxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx=4242 # promised stream ID
              xxxxxxxx=61 # payload
              xxxxxxxx=62
              xxxxxxxx=63
              xxxxxxxx=64
              xxxxxxxx=65
              00000000    # padding
              00000000
         """ should parseTo(PushPromiseFrame(0x54321, endHeaders = true, 0x4242, ByteString("abcde")),
            checkRendering = false)
        }
      }
      "with padding and priority settings" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=f   # length = 15 = 1 byte padding length + 4 bytes stream dependency + 1 byte weight + 4 bytes payload + 5 bytes padding
            xxxxxxxx=1   # type = 0x1 = HEADERS
            00101000     # flags = PRIORITY | PADDED
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=348 # stream ID
            xxxxxxxx=5   # amount of padding
            0            # E flag unset
             xxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=abd # stream dependency
            xxxxxxxx=ef  # weight
            xxxxxxxx=63  # data
            xxxxxxxx=64
            xxxxxxxx=65
            xxxxxxxx=66
            00000000     # padding
            00000000
            00000000
            00000000
            00000000
         """ should parseTo(HeadersFrame(0x348, endStream = false, endHeaders = false, ByteString("cdef"),
          Some(PriorityFrame(0x348, false, 0xABD, 0xEF))), checkRendering = false)
      }
    }
    "SETTINGS frame" should {
      "empty" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # length
            00000100     # type = 0x4 = SETTINGS
            00000000     # no flags
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # no stream ID
         """ should parseTo(SettingsFrame(Nil))
      }
      "with one setting" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=6   # length
            00000100     # type = 0x4 = SETTINGS
            00000000     # no flags
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # no stream ID
            xxxxxxxx
            xxxxxxxx=4
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=20000
         """ should parseTo(
          SettingsFrame(List(Http2Protocol.SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE -> 0x20000)))
      }
      "with two settings" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=c   # length
            00000100     # type = 0x4 = SETTINGS
            00000000     # no flags
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # no stream ID
            xxxxxxxx
            xxxxxxxx=5
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=424242
            xxxxxxxx
            xxxxxxxx=3
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=123
         """ should parseTo(SettingsFrame(List(
          Http2Protocol.SettingIdentifier.SETTINGS_MAX_FRAME_SIZE -> 0x424242,
          Http2Protocol.SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS -> 0x123)))
      }

      "with repeated values for the same setting" in {
        val id = Http2Protocol.SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS
        val frame = SettingsFrame(List(Setting(id, 64), Setting(id, 128)))
        // A SETTINGS frame on stream 0 with two MAX_CONCURRENT_STREAMS entries, in wire order.
        val bytes = hex"""00000c 04 00 00000000
                           0003 00000040
                           0003 00000080"""

        parseToEvents(Seq(bytes)) shouldBe Seq(frame)
        FrameRenderer.render(frame) shouldBe bytes
      }
      // 6.5.3: An endpoint that receives a SETTINGS frame with any unknown or unsupported identifier MUST ignore that setting
      "with an experimental, unknown setting" in {
        // As observed being sent by grpcc in the first SETTINGS frame:
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=6   # length
            00000100     # type = 0x4 = SETTINGS
            00000000     # no flags
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # no stream ID
            11111110
            00000011
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=1
         """ should parseTo(SettingsFrame(Nil), checkRendering = false)
      }
      // 6.5.3: An endpoint that receives a SETTINGS frame with any unknown or unsupported identifier MUST ignore that setting
      "with an unsupported setting" in {
        // As observed being sent by envoy 1.14.1 in the first SETTINGS frame:
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=6   # length
            00000100     # type = 0x4 = SETTINGS
            00000000     # no flags
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # no stream ID
            xxxxxxxx
            xxxxxxxx=8   # SETTINGS_ENABLE_CONNECT_PROTOCOL https://www.iana.org/assignments/http2-parameters/http2-parameters.xhtml#settings
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0
         """ should parseTo(SettingsFrame(Nil), checkRendering = false)
      }
      "ack" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # length
            00000100     # type = 0x4 = SETTINGS
            00000001     # ACK
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # no stream ID
         """ should parseTo(SettingsAckFrame(Nil))
      }
    }
    "PING frame" should {
      "without ack" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=8   # length
            00000110     # type = 0x6 = PING
            00000000     # no flags
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # no stream ID
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=1234567890abcdef
         """ should parseTo(PingFrame(ack = false, hex"1234567890abcdef"))
      }
      "with ack" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=8   # length
            00000110     # type = 0x6 = PING
            00000001     # ACK
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # no stream ID
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=fedcba09
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=87654321
         """ should parseTo(PingFrame(ack = true, hex"fedcba0987654321"))
      }
    }
    "RST_FRAME" in {
      b"""xxxxxxxx
          xxxxxxxx
          xxxxxxxx=4   # length
          00000011     # type = 0x3 = RST_STREAM
          00000000     # no flags
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=23  # stream ID = 23
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=2   # error code = 0x2 = INTERNAL_ERROR
         """ should parseTo(RstStreamFrame(0x23, ErrorCode.INTERNAL_ERROR))
    }
    "PRIORITY_FRAME" in {
      b"""xxxxxxxx
          xxxxxxxx
          xxxxxxxx=5   # length
          00000010     # type = 0x2 = PRIORITY
          00000000     # no flags
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=23  # stream ID = 23
          1            # E flag set
           xxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=100 # stream dependency
          xxxxxxxx=fa  # weight
         """ should parseTo(PriorityFrame(0x23, exclusiveFlag = true, streamDependency = 0x100, weight = 0xFA))
    }
    "PRIORITY_FRAME2" in {
      b"""xxxxxxxx
          xxxxxxxx
          xxxxxxxx=5   # length
          00000010     # type = 0x2 = PRIORITY
          00000000     # no flags
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=dead  # stream ID = dead
          0              # E flag not set
           xxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=beef # stream dependency
          xxxxxxxx=15   # weight
         """ should parseTo(PriorityFrame(0xDEAD, exclusiveFlag = false, streamDependency = 0xBEEF, weight = 0x15))
    }
    "WINDOW_UPDATE" in {
      b"""xxxxxxxx
          xxxxxxxx
          xxxxxxxx=4   # length
          00001000     # type = 0x8 = WINDOW_UPDATE          xxxxxxxx=42  # stream ID = 42
          00000000     # no flags
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=42  # stream ID = 42
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=12345 # windowSizeIncrement
         """ should parseTo(WindowUpdateFrame(0x42, 0x12345))
    }
    "GOAWAY frame" should {
      "without debug data" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=8   # length
            00000111     # type = 0x7 = GOAWAY
            00000000     # no flags
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # stream ID = 0
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=21  # last stream ID = 21
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=2   # error code = 0x2 = INTERNAL_ERROR
         """ should parseTo(GoAwayFrame(0x21, ErrorCode.INTERNAL_ERROR))
      }
      "with debug data" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=9  # length
            00000111     # type = 0x7 = GOAWAY
            00000000     # no flags
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # stream ID = 0
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=21  # last stream ID = 21
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=1   # error code = 0x1 = PROTOCOL_ERROR
            xxxxxxxx=1
         """ should parseTo(GoAwayFrame(0x21, ErrorCode.PROTOCOL_ERROR, hex"1"))
      }
    }
  }

  "The outbound HTTP/2 push codec" should {
    "encode the promise and child headers before the next response with shared HPACK state" in {
      val parentStreamId = 5
      val promisedStreamId = 2
      val witnessName = "x-response-witness"
      val date = Date(DateTime(2026, 1, 1, 0, 0, 0))
      val witness = RawHeader(witnessName, "ordinary")
      val key = AttributeKey[SimpleRequestResponseAttribute[String]]("push-rendering-association")
      val association = SimpleRequestResponseAttribute("parent only")
      val renderer = new ResponseRendering(ServerSettings(system), system.log, DateHeaderRendering.Unavailable)

      val primaryResponse = HttpResponse(headers = List(date, witness), entity = "home")
        .addAttribute(Http2.streamId, parentStreamId)
        .addAttribute(key, association)
      val primary = renderer(primaryResponse)
      val childResponse = HttpResponse(headers = List(date, witness))
        .addAttribute(AttributeKeys.trailer, Trailer(RawHeader("x-result", "saved")))
        .addAttribute(key, association)
      val pushed = renderer.preparePushStart(parentStreamId, promisedStreamId,
        Uri("https://example.org/home"), Uri("/asset.css"), childResponse)

      primary.data shouldBe Left(ByteString("home"))
      primary.correlationAttributes.get(key) shouldBe Some(association)
      pushed.response.data shouldBe Left(ByteString.empty)
      pushed.response.correlationAttributes shouldBe empty
      pushed.response.trailingHeaders.isDefined shouldBe true
      val trailer = pushed.response.trailingHeaders.get
      trailer.streamId shouldBe promisedStreamId
      trailer.endStream shouldBe true
      trailer.keyValuePairs shouldBe Seq("x-result" -> "saved")

      val decoder = new pekko.http.shaded.com.twitter.hpack.Decoder(8192, 4096)
      val marker = new Object
      def readHeaders(block: ByteString): (Vector[(String, String)], Boolean) = {
        val fields = Vector.newBuilder[(String, String)]
        var reused = false
        decoder.decode(block.asInputStream,
          (name: String, value: String, cached: AnyRef, _: Boolean) => {
            fields += name -> value
            // Only the custom dynamic field gets a marker. Leave shared static entries untouched.
            if (name == witnessName) {
              reused = cached eq marker
              marker
            } else cached
          })
        decoder.endHeaderBlock() shouldBe false
        fields.result() -> reused
      }

      val probe = Http2FrameProbe()
      Source(List[FrameEvent](pushed.start, primary.initialHeaders))
        .via(HeaderCompression)
        .map(FrameRenderer.render)
        .runWith(probe.sink)

      val promise = probe.expect[PushPromiseFrame]()
      promise.streamId shouldBe parentStreamId
      promise.promisedStreamId shouldBe promisedStreamId
      promise.endHeaders shouldBe true
      val (promiseHeaders, _) = readHeaders(promise.headerBlockFragment)
      promiseHeaders shouldBe Vector(
        ":method" -> "GET",
        ":scheme" -> "https",
        ":authority" -> "example.org",
        ":path" -> "/asset.css")

      // The empty child still has a trailing field section, so its opening headers must not end the stream.
      val (childHeaders, childReused) = readHeaders(probe.expectHeaderBlock(promisedStreamId, endStream = false))
      childHeaders should contain(":status" -> "200")
      childHeaders should contain("content-length" -> "0")
      childHeaders should contain(witnessName -> "ordinary")
      childReused shouldBe false

      val (primaryHeaders, primaryReused) = readHeaders(probe.expectHeaderBlock(parentStreamId, endStream = false))
      primaryHeaders should contain(":status" -> "200")
      primaryHeaders should contain("content-length" -> "4")
      primaryHeaders should contain(witnessName -> "ordinary")
      primaryReused shouldBe true
      probe.expectComplete()
    }
  }

  private def parseTo(events: FrameEvent*): Matcher[ByteString] =
    parseMultipleTo(events: _*).compose(Seq(_)) // TODO: try random chunkings

  private def parseTo(event: FrameEvent, checkRendering: Boolean): Matcher[ByteString] =
    parseMultipleTo(Seq(event), checkRendering).compose(Seq(_)) // TODO: try random chunkings

  private def parseMultipleTo(events: FrameEvent*): Matcher[Seq[ByteString]] =
    parseMultipleTo(events, checkRendering = true)

  private def parseMultipleTo(events: Seq[FrameEvent], checkRendering: Boolean): Matcher[Seq[ByteString]] =
    equal(events).matcher[Seq[FrameEvent]].compose {
      (chunks: Seq[ByteString]) =>
        val result = parseToEvents(chunks)
        result shouldEqual events

        if (checkRendering) {
          val rendered = renderToByteString(result)
          rendered shouldEqual chunks.reduce(_ ++ _)
        }
        result
    }

  private def parseToEvents(bytes: Seq[ByteString]): Seq[FrameEvent] =
    Source(bytes.toVector).via(new Http2FrameParsing(shouldReadPreface = false,
      Logging(system, classOf[Http2FramingSpec]))).runWith(Sink.seq)
      .awaitResult(1.second.dilated)
  private def renderToByteString(events: Seq[FrameEvent]): ByteString =
    Source(events).map(FrameRenderer.render).runFold(ByteString.empty)(_ ++ _)
      .awaitResult(1.second.dilated)
}
