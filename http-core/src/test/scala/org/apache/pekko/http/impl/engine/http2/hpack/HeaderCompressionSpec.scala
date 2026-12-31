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

package org.apache.pekko.http.impl.engine.http2.hpack

import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.Await
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.engine.http2.{ FrameEvent, Http2SubStream, RequestParsing }
import pekko.http.impl.engine.http2.FrameEvent._
import pekko.http.impl.engine.http2.Http2Protocol.SettingIdentifier
import pekko.http.impl.engine.parsing.HttpHeaderParser
import pekko.http.impl.settings.ParserSettingsImpl
import pekko.http.scaladsl.model.{ DateTime, HttpEntity, HttpHeader }
import pekko.http.scaladsl.model.headers.{ RawHeader, `Last-Modified` }
import pekko.http.scaladsl.settings.Http2CommonSettings.HpackPolicyOptions
import pekko.http.scaladsl.settings.{ Http2ClientSettings, Http2CommonSettings, ParserSettings, ServerSettings }
import pekko.http.shaded.com.twitter.hpack.Decoder
import pekko.stream.Attributes
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit._
import pekko.util.{ ByteString, OptionVal }

class HeaderCompressionSpec extends PekkoSpec {
  private def setting(size: Int): SettingsAckFrame =
    SettingsAckFrame(Seq(Setting(SettingIdentifier.SETTINGS_HEADER_TABLE_SIZE, size)))

  private def headers(streamId: Int = 1, values: Seq[(String, AnyRef)] = Seq(":method" -> "GET")) =
    ParsedHeadersFrame(streamId, endStream = false, values, None, None)

  private def compress(events: FrameEvent*): Seq[FrameEvent] =
    Await.result(Source(events.toList).via(HeaderCompression).runWith(Sink.seq), 3.seconds.dilated)

  private def hex(frame: FrameEvent): String =
    frame.asInstanceOf[HeadersFrame].headerBlockFragment.map(b => f"$b%02x").mkString

  "Header compression" should {
    "emit every CONTINUATION fragment of an oversized header block when upstream completes" in {
      // 40000 octets that are not Huffman-compressible below the 16384 octet frame size: three fragments
      val value = "\u00ff" * 40000
      // Source.single completes right after the element, while the CONTINUATION fragments are still pending
      val frames = compress(headers(1, Seq("x-large" -> value)))

      frames.map {
        case HeadersFrame(1, false, endHeaders, fragment, None) => ("HEADERS", endHeaders, fragment.size)
        case ContinuationFrame(1, endHeaders, fragment)         => ("CONTINUATION", endHeaders, fragment.size)
        case other                                              => fail(s"Unexpected frame $other")
      }.map(f => f._1 -> f._2) shouldBe Seq("HEADERS" -> false, "CONTINUATION" -> false, "CONTINUATION" -> true)

      // the reassembled block decodes to the original field (compare the length, not 40000 characters of clue)
      val settings = ParserSettings(system).withMaxHeaderValueLength(65536)
      val decompression = new HeaderDecompression(HttpHeaderParser(settings, system.log), settings, 65536)
      val decoded = Await.result(Source(frames.toList).via(decompression).runWith(Sink.seq), 3.seconds.dilated)
      decoded.flatMap(_.asInstanceOf[ParsedHeadersFrame].keyValuePairs).map { case (name, header) =>
        val decodedValue = header.asInstanceOf[HttpHeader].value
        (name, decodedValue.length, decodedValue == value)
      } shouldBe Seq(("x-large", 40000, true))
    }

    "complete only after the last CONTINUATION fragment was pulled" in {
      val probe = Source.single(headers(1, Seq("x-large" -> "\u00ff" * 40000))).via(HeaderCompression)
        .runWith(TestSink[FrameEvent]())
      probe.request(1)
      probe.expectNext() shouldBe a[HeadersFrame]
      // upstream is complete now, but the header block is not
      probe.request(1)
      probe.expectNext().asInstanceOf[ContinuationFrame].endHeaders shouldBe false
      probe.request(1)
      probe.expectNext().asInstanceOf[ContinuationFrame].endHeaders shouldBe true
      probe.expectComplete()
    }

    "reuse absolute parsed dates but reparse an indexed clock-dependent date" in {
      val relative = headers(1, Seq("last-modified" -> "Sunday, 06-Nov-94 08:49:37 GMT"))
      val absolute = headers(3, Seq("last-modified" -> "Sun, 06 Nov 1994 08:49:37 GMT"))
      val blocks = compress(relative, absolute, relative.copy(streamId = 5), absolute.copy(streamId = 7))
      // Ensure the repeated values are actually indexed, not second literals.
      blocks.drop(2).foreach { block =>
        block.asInstanceOf[HeadersFrame].headerBlockFragment.size shouldBe 1
      }

      val settings = ParserSettings(system)
      val decompression = new HeaderDecompression(HttpHeaderParser(settings, system.log), settings, 8192)
      val decoded = Await.result(Source(blocks.toList).via(decompression).runWith(Sink.seq), 3.seconds.dilated)
        .map(_.asInstanceOf[ParsedHeadersFrame].keyValuePairs.head._2)
      decoded shouldEqual Seq.fill(4)(`Last-Modified`(DateTime(1994, 11, 6, 8, 49, 37)))
      (decoded(0) eq decoded(2)) shouldBe false
      (decoded(1) eq decoded(3)) shouldBe true
    }

    "look up a well-formed unregistered method again after indexed reuse" in {
      val first = headers(1,
        Seq(
          ":method" -> "SYNC", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/catalog"))
        .copy(endStream = true)
      val blocks = compress(first, first.copy(streamId = 3))

      // The first field is :method: a literal with indexing, then a dynamic index in the same HPACK context.
      val fragments = blocks.map(_.asInstanceOf[HeadersFrame].headerBlockFragment)
      (fragments.head.head & 0xC0) shouldBe 0x40
      (fragments(1).head & 0x80) shouldBe 0x80

      val lookupCount = new AtomicInteger()
      // Observe the real decoder's lookup without changing which methods are registered.
      val settings = ParserSettings(system).asInstanceOf[ParserSettingsImpl].copy(customMethods = {
        case "SYNC" =>
          val _ = lookupCount.incrementAndGet()
          None
        case _ => None
      })
      val decompression = new HeaderDecompression(
        HttpHeaderParser(settings, system.log), settings, 8192, acceptUnregisteredRequestMethods = true)
      val decoded = Await.result(Source(blocks.toList).via(decompression).runWith(Sink.seq), 3.seconds.dilated)
        .map(_.asInstanceOf[ParsedHeadersFrame])
      val methods = decoded.map { frame =>
        frame.streamId -> frame.keyValuePairs.collectFirst { case (":method", method) => method }
      }
      methods shouldBe Seq(
        1 -> Some(Http2HeaderParsing.UnregisteredMethod),
        3 -> Some(Http2HeaderParsing.UnregisteredMethod))
      lookupCount.get() shouldBe 2

      val serverSettings = ServerSettings(system).withParserSettings(settings)
      val parseRequest = RequestParsing.parseRequest(HttpHeaderParser(settings, system.log), serverSettings,
        Attributes.none)
      val parsed = decoded.map { frame =>
        parseRequest(Http2SubStream(frame, OptionVal.None, Left(ByteString.empty), Map.empty))
      }
      parsed shouldBe Seq(
        RequestParsing.MethodNotImplemented(1, HttpEntity.Empty),
        RequestParsing.MethodNotImplemented(3, HttpEntity.Empty))
    }

    "replace the configured name list with a value-dependent programmatic policy" in {
      val settings = Http2ClientSettings(
        """pekko.http.client.http2.hpack-no-index-headers = ["x-list-only"]""")
      val fields = List(headers(1, Seq("x-label" -> "special")), headers(3, Seq("x-list-only" -> "normal")))
      def representations(settings: Http2ClientSettings): Seq[Int] =
        Await.result(Source(fields).via(HeaderCompression.withPolicy(settings.hpackPolicyOptions)).runWith(Sink.seq),
          3.seconds.dilated).map(_.asInstanceOf[HeadersFrame].headerBlockFragment.head & 0xC0)

      representations(settings) shouldBe Seq(0x40, 0)
      val explicit = settings.withHpackIndexingPolicy((name, value) => name == "x-label" && value == "special")
      representations(explicit.withMaxConcurrentStreams(9)) shouldBe Seq(0, 0x40)
    }

    "match configured names case-insensitively without rewriting the source name" in {
      val names = Set("x-synthetic-trace")
      Http2CommonSettings.matchesHeaderName(names, "x-synthetic-trace") shouldBe true
      Http2CommonSettings.matchesHeaderName(names, "X-Synthetic-Trace") shouldBe true
      Http2CommonSettings.matchesHeaderName(names, "X-Other-Trace") shouldBe false
    }

    "use the opt-in policy only for configured names and keep decoder synchronization" in {
      val selected = "x-synthetic-trace"
      val normal = "x-label"
      val values = Seq(
        headers(1, Seq(selected -> "first")),
        headers(3, Seq(normal -> "stable")),
        headers(5, Seq(selected -> "second")),
        headers(7, Seq(normal -> "stable")))
      val blocks = Await.result(
        Source(values.toList).via(
          HeaderCompression.withPolicy(Some(HpackPolicyOptions(names = Set(selected))))).runWith(Sink.seq),
        3.seconds.dilated)
      blocks.map { frame =>
        frame.asInstanceOf[HeadersFrame].headerBlockFragment.head & 0xC0
      } shouldBe Seq(0x00, 0x40, 0x00, 0x80)

      val settings = ParserSettings(system)
      val decompression = new HeaderDecompression(HttpHeaderParser(settings, system.log), settings, 8192)
      val decoded = Await.result(Source(blocks.toList).via(decompression).runWith(Sink.seq), 3.seconds.dilated)
      decoded.flatMap(_.asInstanceOf[ParsedHeadersFrame].keyValuePairs).map { case (name, value) =>
        name -> value.asInstanceOf[HttpHeader].value
      } shouldBe Seq(selected -> "first", normal -> "stable", selected -> "second", normal -> "stable")

      val defaultBlocks = compress(values: _*)
      (defaultBlocks.head.asInstanceOf[HeadersFrame].headerBlockFragment.head & 0xC0) shouldBe 0x40
    }

    "send configured names as never-indexed literals, whatever the tables and the insertion policy say" in {
      val policyCalls = new AtomicInteger()
      val settings = Http2ClientSettings(
        """pekko.http.client.http2.hpack-never-indexed-headers = [":Path", "X-Synthetic-Key"]""")
        .withHpackIndexingPolicy { (name, _) =>
          policyCalls.incrementAndGet()
          name == "x-skipped"
        }
      // ":path: /" is an entry of the static table. Every field is sent twice.
      val fields = Seq(":path" -> "/", "x-synthetic-key" -> "k1", "x-skipped" -> "s1", "x-label" -> "stable")
        .flatMap(field => Seq(field, field))
      val events = fields.zipWithIndex.map { case (field, index) => headers(1 + 2 * index, Seq(field)) }

      def fragments(frames: Seq[FrameEvent]): Seq[ByteString] =
        frames.map(_.asInstanceOf[HeadersFrame].headerBlockFragment)
      def firstOctets(blocks: Seq[ByteString]): Seq[Int] = blocks.map(_.head & 0xFF)

      val blocks = fragments(Await.result(
        Source(events.toList).via(HeaderCompression.withPolicy(settings.hpackPolicyOptions,
          neverIndexedHeaders = settings.hpackNeverIndexedHeaders)).runWith(Sink.seq),
        3.seconds.dilated))
      // 0001xxxx is the never-indexed literal of RFC 7541 section 6.2.3. The name can be an index: 4 is ":path".
      firstOctets(blocks) shouldBe Seq(0x14, 0x14, 0x10, 0x10, 0x00, 0x00, 0x40, 0xBE)
      policyCalls.get() shouldBe 3 // twice for x-skipped and once for x-label

      val decoder = new Decoder(8192, 4096)
      val decoded = Seq.newBuilder[((String, String), Boolean)]
      blocks.foreach { block =>
        decoder.decode(block.asInputStream,
          (name: String, value: String, parsed: AnyRef, neverIndexed: Boolean) => {
            decoded += (name -> value) -> neverIndexed
            parsed
          })
      }
      decoded.result() shouldBe fields.map(field => field -> settings.hpackNeverIndexedHeaders(field._1))

      firstOctets(fragments(compress(events: _*))) shouldBe Seq(0x84, 0x84, 0x40, 0xBE, 0x40, 0xBE, 0x40, 0xBE)
    }

    "emit only the smallest and final table sizes while preserving every settings acknowledgement" in {
      val updates = Seq(setting(2048), setting(1024), setting(2048))
      val result = compress((updates :+ headers()): _*)
      result.take(3) shouldEqual updates
      // RFC 7541 section 4.2: the intervening minimum preserves eviction state.
      hex(result.last) shouldEqual "3fe1073fe10f82"
    }

    "coalesce multiple size settings within one acknowledgement" in {
      val ack = SettingsAckFrame(Seq(2048, 1024, 2048).map(size =>
        Setting(SettingIdentifier.SETTINGS_HEADER_TABLE_SIZE, size)))
      val result = compress(ack, headers())
      result.head shouldEqual ack
      hex(result.last) shouldEqual "3fe1073fe10f82"
    }

    "flush pending sizes in an empty non-terminal header block" in {
      val result = compress(setting(1024), headers(1, Nil), headers(3))
      val blocks = result.collect { case frame: HeadersFrame => hex(frame) }
      blocks shouldEqual Seq("3fe107", "82")
    }

    "omit redundant updates and forget the previous block's minimum" in {
      val result = compress(setting(4096), setting(4096), headers(),
        setting(2048), setting(1024), headers(3), setting(3072), headers(5))
      val blocks = result.collect { case frame: HeadersFrame => hex(frame) }
      blocks shouldEqual Seq("82", "3fe10782", "3fe11782")
    }

    "not use a larger table than the default, however large the limit of the peer is" in {
      // SETTINGS values are unsigned: -1 is 2^32 - 1
      for (size <- Seq(4097, 8192, 65536, Int.MaxValue, Int.MinValue, -1)) {
        val result =
          compress(headers(), setting(size), headers(3), setting(1024), headers(5), setting(size), headers(7))
        val blocks = result.collect { case frame: HeadersFrame => hex(frame) }
        withClue(s"$size: ") { blocks shouldEqual Seq("82", "82", "3fe10782", "3fe11f82") }
      }
    }

    "evict entries at the default table size if the limit of the peer is larger" in {
      // Each entry takes 1000 octets for the value, 2 for the name and 32 of overhead: three of them fit into 4096.
      def field(n: Int) = Seq(s"x$n" -> "v" * 1000)
      val fill = (1 to 4).map(n => headers(2 * n - 1, field(n)))
      val result = compress((setting(65536) +: fill) :+ headers(9, field(2)) :+ headers(11, field(1)): _*)
      val sizes = result.collect { case frame: HeadersFrame => frame.headerBlockFragment.size }
      // the second entry is still in the table, the first one has been evicted
      sizes(4) shouldEqual 1
      sizes(5) shouldEqual sizes.head
    }

    "evict at the smallest size before regrowing the table" in {
      val values = Seq("k" -> "x")
      val result = compress(headers(1, values), setting(0), setting(1024), setting(4096),
        headers(3, values), headers(5, values))
      val blocks = result.collect { case frame: HeadersFrame => hex(frame) }
      // Regrowth must not resurrect the old entry: the next block is a literal, then it can be indexed again.
      blocks shouldEqual Seq("40016b0178", "203fe11f40016b0178", "be")
    }

    "decode successive header blocks after a temporary table shrink and regrowth" in {
      def responseHeaders(streamId: Int, value: String) =
        headers(streamId, Seq(":status" -> "200", "x-example" -> value))

      val blocks = compress(responseHeaders(1, "first"), setting(0), setting(4096),
        responseHeaders(3, "second"), responseHeaders(5, "second")).collect { case frame: HeadersFrame => frame }
      hex(blocks(1)) should startWith("203fe11f")
      hex(blocks(2)) shouldEqual "88be"
      val parserSettings = ParserSettings(system)
      val decompression = new HeaderDecompression(HttpHeaderParser(parserSettings, system.log),
        parserSettings, maxHeaderListSize = 65536)
      val decoded = Await.result(Source(blocks.toList).via(decompression).runWith(Sink.seq), 3.seconds.dilated)

      def expected(streamId: Int, value: String) =
        headers(streamId, Seq(":status" -> "200", "x-example" -> RawHeader("x-example", value)))
      decoded shouldEqual Seq(expected(1, "first"), expected(3, "second"), expected(5, "second"))
    }

    "retain pending updates when empty trailing headers are encoded as DATA" in {
      val end = ParsedHeadersFrame(1, endStream = true, Nil, None, None)
      val result = compress(setting(1024), end, setting(2048), headers(3))
      result(1) shouldEqual DataFrame(1, endStream = true, ByteString.empty)
      hex(result.last) shouldEqual "3fe1073fe10f82"
    }

    "start the first header block with the table size of the initial settings of the peer" in {
      def compressWith(initial: Seq[Setting], events: FrameEvent*): Seq[String] =
        Await.result(
          Source(events.toList).via(HeaderCompression.withPolicy(None, initial)).runWith(Sink.seq),
          3.seconds.dilated).collect { case frame: HeadersFrame => hex(frame) }
      def tableSize(size: Int) = Setting(SettingIdentifier.SETTINGS_HEADER_TABLE_SIZE, size)
      val values = Seq("k" -> "x")

      // once, and nothing is added to a table without room: the field stays a literal without indexing
      compressWith(Seq(tableSize(0)), headers(1, values), headers(3, values)) shouldEqual
      Seq("2000016b0178", "00016b0178")
      compressWith(Seq(tableSize(1024)), headers(1, values), headers(3, values)) shouldEqual
      Seq("3fe10740016b0178", "be")
      // other settings and the default size need no update
      compressWith(Seq(Setting(SettingIdentifier.SETTINGS_ENABLE_PUSH, 0)), headers()) shouldEqual Seq("82")
      compressWith(Seq(tableSize(4096)), headers()) shouldEqual Seq("82")
      // a larger limit does not make the table larger
      compressWith(Seq(tableSize(65536)), headers()) shouldEqual Seq("82")
      // a later acknowledged SETTINGS frame still applies
      compressWith(Seq(tableSize(0)), headers(), setting(1024), headers(3)) shouldEqual Seq("2082", "3fe10782")
    }
  }
}
