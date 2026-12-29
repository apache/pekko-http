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
import pekko.http.impl.engine.ws.BitBuilder
import pekko.http.impl.util._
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
            xxxxxxxx=c   # length = 12 = 1 byte padding size + 5 bytes padding + 6 bytes data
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
         """ should parseTo(
          PaddedDataFrame(0x234223AB, endStream = false, ByteString("bcdefg"), paddingSize = 6),
          checkRendering = false)
      }

      "count the Pad Length field even when the length is zero" in {
        val body = ByteString("ok")
        val frame = FrameRenderer.renderFrame(
          Http2Protocol.FrameType.DATA,
          Http2Protocol.Flags.PADDED | Http2Protocol.Flags.END_STREAM,
          1,
          ByteString(0) ++ body)
        frame should parseTo(PaddedDataFrame(1, endStream = true, body, paddingSize = 1), checkRendering = false)
      }

      "accept padding that fills the rest of the frame" in {
        val frame = FrameRenderer.renderFrame(
          Http2Protocol.FrameType.DATA, Http2Protocol.Flags.PADDED, 1, ByteString(2, 0, 0))
        frame should parseTo(
          PaddedDataFrame(1, endStream = false, ByteString.empty, paddingSize = 3), checkRendering = false)
      }

      "reject padding that exceeds the frame payload" in {
        // RFC 9113, section 6.1: a Pad Length of the frame payload length or greater is a PROTOCOL_ERROR.
        for (payload <- Seq(ByteString(3, 0, 0), ByteString(255.toByte))) {
          val frame =
            FrameRenderer.renderFrame(Http2Protocol.FrameType.DATA, Http2Protocol.Flags.PADDED, 1, payload)
          val failure = parseFailure(frame)
          failure shouldBe a[Http2Compliance.Http2ProtocolException]
          failure.asInstanceOf[Http2Compliance.Http2ProtocolException].errorCode shouldBe ErrorCode.PROTOCOL_ERROR
        }
      }
    }
    "DATA and PRIORITY frames on stream 0" should {
      import Http2Protocol.{ Flags, FrameType }

      // RFC 9113, sections 6.1 and 6.3: both frames must be associated with a stream, a stream identifier of 0x0 is a
      // connection error of type PROTOCOL_ERROR. The PRIORITY payloads depend on stream 1, so that they are not
      // rejected as a stream that depends on itself.
      Seq(
        ("DATA", FrameType.DATA, Flags.NO_FLAGS, ByteString("hello")),
        ("DATA with END_STREAM", FrameType.DATA, Flags.END_STREAM, ByteString("hello")),
        ("empty DATA", FrameType.DATA, Flags.NO_FLAGS, ByteString.empty),
        ("DATA with padding", FrameType.DATA, Flags.PADDED, ByteString(2, 'a', 0, 0)),
        ("PRIORITY", FrameType.PRIORITY, Flags.NO_FLAGS, ByteString(0, 0, 0, 1, 16)),
        ("exclusive PRIORITY", FrameType.PRIORITY, Flags.NO_FLAGS, ByteString(0x80, 0, 0, 1, 16))).foreach {
        case (name, frameType, flags, payload) =>
          s"be rejected: $name" in {
            val failure = parseFailure(FrameRenderer.renderFrame(frameType, flags, 0, payload))
            failure shouldBe a[Http2Compliance.Http2ProtocolException]
            failure.asInstanceOf[Http2Compliance.Http2ProtocolException].errorCode shouldBe ErrorCode.PROTOCOL_ERROR
          }
      }

      "be reported as a frame size error first when the PRIORITY frame also has the wrong length" in {
        val failure =
          parseFailure(FrameRenderer.renderFrame(FrameType.PRIORITY, Flags.NO_FLAGS, 0, ByteString(0, 0, 0, 1)))
        failure.asInstanceOf[Http2Compliance.Http2ProtocolException].errorCode shouldBe ErrorCode.FRAME_SIZE_ERROR
      }
    }
    "HEADERS and PUSH_PROMISE frames with padding" should {
      import Http2Protocol.{ Flags, FrameType }

      // RFC 9113, sections 6.2 and 6.6: padding that exceeds the size remaining for the field block fragment is a
      // PROTOCOL_ERROR. The payloads start with the Pad Length, followed by the fixed fields of the frame.
      val priority = ByteString(0, 0, 0, 0, 16)
      val promisedStreamId = ByteString(0, 0, 0, 2)
      Seq(
        ("HEADERS, padding longer than the rest of the frame", FrameType.HEADERS, Flags.PADDED | Flags.END_HEADERS,
          ByteString(3, 'a', 0)),
        ("HEADERS, Pad Length only", FrameType.HEADERS, Flags.PADDED | Flags.END_HEADERS, ByteString(1)),
        ("HEADERS with PRIORITY, padding reaching into the priority field", FrameType.HEADERS,
          Flags.PADDED | Flags.PRIORITY | Flags.END_HEADERS, ByteString(3) ++ priority ++ ByteString('a', 0)),
        ("PUSH_PROMISE, padding reaching into the promised stream id", FrameType.PUSH_PROMISE,
          Flags.PADDED | Flags.END_HEADERS, ByteString(3) ++ promisedStreamId ++ ByteString('a', 0))).foreach {
        case (name, frameType, flags, payload) =>
          s"be rejected: $name" in {
            val failure = parseFailure(FrameRenderer.renderFrame(frameType, flags, 1, payload))
            failure shouldBe a[Http2Compliance.Http2ProtocolException]
            failure.asInstanceOf[Http2Compliance.Http2ProtocolException].errorCode shouldBe ErrorCode.PROTOCOL_ERROR
          }
      }

      "be accepted when the padding fills the rest of the frame" in {
        FrameRenderer.renderFrame(FrameType.HEADERS, Flags.PADDED | Flags.END_HEADERS, 1,
          ByteString(2, 0, 0)) should parseTo(
          HeadersFrame(1, endStream = false, endHeaders = true, ByteString.empty, None), checkRendering = false)
        FrameRenderer.renderFrame(FrameType.PUSH_PROMISE, Flags.PADDED | Flags.END_HEADERS, 1,
          ByteString(2) ++ promisedStreamId ++ ByteString(0, 0)) should parseTo(
          PushPromiseFrame(1, endHeaders = true, 2, ByteString.empty), checkRendering = false)
      }
    }
    "frames too short for their mandatory fields" should {
      import Http2Protocol.{ Flags, FrameType }

      val ping = FrameRenderer.render(PingFrame(ack = false, ByteString("abcdefgh")))
      Seq(
        ("DATA with PADDED but no Pad Length", FrameType.DATA, Flags.PADDED, ByteString.empty),
        ("HEADERS with PADDED but no Pad Length", FrameType.HEADERS, Flags.PADDED | Flags.END_HEADERS,
          ByteString.empty),
        ("HEADERS with PRIORITY but a truncated priority field", FrameType.HEADERS,
          Flags.PRIORITY | Flags.END_HEADERS, ByteString(0, 0, 0)),
        ("PUSH_PROMISE without a complete promised stream id", FrameType.PUSH_PROMISE, Flags.END_HEADERS,
          ByteString(0, 0)),
        ("GOAWAY without an error code", FrameType.GOAWAY, Flags.NO_FLAGS, ByteString(0, 0, 0, 1))).foreach {
        case (name, frameType, flags, payload) =>
          s"be rejected: $name" in {
            val streamId = if (frameType == FrameType.GOAWAY) 0 else 1
            // the valid frame that follows must not be taken for the missing bytes
            val failure = parseFailure(FrameRenderer.renderFrame(frameType, flags, streamId, payload) ++ ping)
            failure shouldBe a[Http2Compliance.Http2ProtocolException]
            failure.asInstanceOf[Http2Compliance.Http2ProtocolException].errorCode shouldBe
            ErrorCode.FRAME_SIZE_ERROR
          }
      }
    }
    "WINDOW_UPDATE frames" should {
      import Http2Protocol.{ Flags, FrameType }

      // RFC 9113, section 6.9: a length other than 4 octets is a connection error of type FRAME_SIZE_ERROR
      Seq(
        ("no payload", ByteString.empty),
        ("a truncated increment", ByteString(0, 0, 1)),
        ("one octet after the increment", ByteString(0, 0, 0, 1, 0)),
        ("a second increment", ByteString(0, 0, 0, 1, 0, 0, 0, 1))).foreach {
        case (name, payload) =>
          s"be rejected with $name" in {
            for (streamId <- Seq(0, 1)) {
              val failure = parseFailure(FrameRenderer.renderFrame(FrameType.WINDOW_UPDATE, Flags.NO_FLAGS, streamId,
                payload))
              failure shouldBe a[Http2Compliance.Http2ProtocolException]
              failure.asInstanceOf[Http2Compliance.Http2ProtocolException].errorCode shouldBe
              ErrorCode.FRAME_SIZE_ERROR
            }
          }
      }

      "be accepted with a payload of exactly 4 octets" in {
        FrameRenderer.renderFrame(FrameType.WINDOW_UPDATE, Flags.NO_FLAGS, 1, ByteString(0, 0, 0, 1)) should
        parseTo(WindowUpdateFrame(1, 1))
      }

      // RFC 9113, section 6.9: the payload is one reserved bit followed by an unsigned 31-bit increment
      "ignore the reserved bit before the increment" in {
        for (streamId <- Seq(0, 1)) {
          // The renderer never sets the reserved bit, so the frames do not render back to the same bytes.
          FrameRenderer.renderFrame(FrameType.WINDOW_UPDATE, Flags.NO_FLAGS, streamId,
            ByteString(0x80, 0, 0, 1)) should parseTo(WindowUpdateFrame(streamId, 1), checkRendering = false)
          FrameRenderer.renderFrame(FrameType.WINDOW_UPDATE, Flags.NO_FLAGS, streamId,
            ByteString(0xFF, 0xFF, 0xFF, 0xFF)) should
          parseTo(WindowUpdateFrame(streamId, Int.MaxValue), checkRendering = false)
        }
      }

      "reject an increment of 0 that has the reserved bit set" in {
        val payload = ByteString(0x80, 0, 0, 0)
        val connectionFailure =
          parseFailure(FrameRenderer.renderFrame(FrameType.WINDOW_UPDATE, Flags.NO_FLAGS, 0, payload))
        connectionFailure shouldBe a[Http2Compliance.Http2ProtocolException]
        connectionFailure.asInstanceOf[Http2Compliance.Http2ProtocolException].errorCode shouldBe
        ErrorCode.PROTOCOL_ERROR
        connectionFailure.getMessage shouldBe "WINDOW_UPDATE MUST be > 0, was: 0"

        val streamFailure =
          parseFailure(FrameRenderer.renderFrame(FrameType.WINDOW_UPDATE, Flags.NO_FLAGS, 1, payload))
        streamFailure shouldBe a[Http2Compliance.Http2ProtocolStreamException]
        streamFailure.asInstanceOf[Http2Compliance.Http2ProtocolStreamException].errorCode shouldBe
        ErrorCode.PROTOCOL_ERROR
        streamFailure.getMessage shouldBe "WINDOW_UPDATE MUST be > 0, was: 0"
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
            xxxxxxxx=9   # SETTINGS_NO_RFC7540_PRIORITIES https://www.iana.org/assignments/http2-parameters/http2-parameters.xhtml#settings
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=1
         """ should parseTo(SettingsFrame(Nil), checkRendering = false)
      }
      "with SETTINGS_ENABLE_CONNECT_PROTOCOL" in {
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
            xxxxxxxx=8
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0
         """ should parseTo(SettingsFrame(List(
          Http2Protocol.SettingIdentifier.SETTINGS_ENABLE_CONNECT_PROTOCOL -> 0)))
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
    "RST_STREAM and GOAWAY frames with an error code that has no name" should {
      // RFC 9113, section 7: unknown or unsupported error codes must not trigger any special behavior. The code is
      // 32 bits wide, the last two values have the high bit set.
      Seq(0xE, 0x1234, 0x7FFFFFFF, 0x80000000, 0xFFFFFFFF).foreach { code =>
        val codeBytes = ByteString((code >>> 24).toByte, (code >>> 16).toByte, (code >>> 8).toByte, code.toByte)

        f"be parsed with their error code kept: 0x$code%08x" in {
          val rst = FrameRenderer.renderFrame(Http2Protocol.FrameType.RST_STREAM, Http2Protocol.Flags.NO_FLAGS, 1,
            codeBytes)
          val goAway = FrameRenderer.renderFrame(Http2Protocol.FrameType.GOAWAY, Http2Protocol.Flags.NO_FLAGS, 0,
            ByteString(0, 0, 0, 1) ++ codeBytes)

          val events = parseToEvents(Seq(rst ++ goAway))
          events.collect {
            case RstStreamFrame(1, errorCode) => errorCode.id
            case GoAwayFrame(1, errorCode, _) => errorCode.id
          } shouldEqual Seq(code, code)
          // the code is written back unchanged
          renderToByteString(events) shouldEqual rst ++ goAway
        }
      }
    }
    "show an error code that has no name as an unsigned value" in {
      ErrorCode.byId(0xE).toString shouldEqual "Unknown(14)"
      ErrorCode.byId(0x80000000).toString shouldEqual "Unknown(2147483648)"
      ErrorCode.byId(0xFFFFFFFF).toString shouldEqual "Unknown(4294967295)"
    }
    "not find a frame type for an id outside of the known range" in {
      Http2Protocol.FrameType.byId(-1).isEmpty shouldBe true
      Http2Protocol.FrameType.byId(0xA).isEmpty shouldBe true
      Http2Protocol.FrameType.byId(0xFF).isEmpty shouldBe true
    }
    "frames of an unknown type" should {
      // an extension frame of type 0xf0 with a payload of 3 octets
      def unknownFrame(streamId: Int): ByteString =
        ByteString(0, 0, 3, 0xF0, 0, 0, 0, 0, streamId) ++ ByteString("abc")
      def headers(endHeaders: Boolean): HeadersFrame =
        HeadersFrame(1, endStream = true, endHeaders, ByteString("ab"), None)
      def continuation(endHeaders: Boolean): ContinuationFrame = ContinuationFrame(1, endHeaders, ByteString("cd"))
      val ping = PingFrame(ack = false, ByteString("abcdefgh"))
      def render(frame: FrameEvent): ByteString = FrameRenderer.render(frame)

      // RFC 9113, sections 4.1 and 5.5: frames of an unknown type are ignored and discarded
      "be ignored outside of a field block" in {
        parseToEvents(Seq(
          unknownFrame(0) ++ render(headers(endHeaders = true)) ++ unknownFrame(1) ++ render(ping))) shouldBe
        Seq(headers(endHeaders = true), ping)
      }
      "be ignored after a field block was completed by a CONTINUATION frame" in {
        parseToEvents(Seq(
          render(headers(endHeaders = false)) ++ render(continuation(endHeaders = true)) ++ unknownFrame(1) ++
          render(ping))) shouldBe Seq(headers(endHeaders = false), continuation(endHeaders = true), ping)
      }

      // RFC 9113, section 5.5: extension frames in the middle of a field block are a connection error of type
      // PROTOCOL_ERROR
      Seq(
        ("after a HEADERS frame without END_HEADERS", render(headers(endHeaders = false)), 1),
        ("on another stream than the field block", render(headers(endHeaders = false)), 3),
        ("on stream 0", render(headers(endHeaders = false)), 0),
        ("between CONTINUATION frames",
          render(headers(endHeaders = false)) ++ render(continuation(endHeaders = false)), 1),
        ("after a PUSH_PROMISE frame without END_HEADERS",
          render(PushPromiseFrame(1, endHeaders = false, 2, ByteString("ab"))), 1)).foreach {
        case (name, fieldBlockStart, streamId) =>
          s"be rejected in the middle of a field block: $name" in {
            val failure = parseFailure(
              fieldBlockStart ++ unknownFrame(streamId) ++ render(continuation(endHeaders = true)))
            failure shouldBe a[Http2Compliance.Http2ProtocolException]
            failure.asInstanceOf[Http2Compliance.Http2ProtocolException].errorCode shouldBe ErrorCode.PROTOCOL_ERROR
          }
      }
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
      "ignore the reserved bit before the last stream ID" in {
        val frame = ByteString(
          0, 0, 8, // length
          7, // type = GOAWAY
          0, // no flags
          0, 0, 0, 0, // stream ID = 0
          0x80, 0, 0, 0x21, // reserved bit set, last stream ID = 0x21
          0, 0, 0, 0) // error code = NO_ERROR
        // The renderer never sets the reserved bit, so the frame does not render back to the same bytes.
        frame should parseTo(GoAwayFrame(0x21, ErrorCode.NO_ERROR), checkRendering = false)
      }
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
  private def parseFailure(bytes: ByteString): Throwable =
    Source.single(bytes).via(new Http2FrameParsing(shouldReadPreface = false,
      Logging(system, classOf[Http2FramingSpec]))).runWith(Sink.seq)
      .failed.awaitResult(1.second.dilated)
  private def renderToByteString(events: Seq[FrameEvent]): ByteString =
    Source(events).map(FrameRenderer.render).runFold(ByteString.empty)(_ ++ _)
      .awaitResult(1.second.dilated)
}
