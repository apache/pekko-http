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

import java.io.{ ByteArrayInputStream, IOException, InputStream, SequenceInputStream }
import scala.jdk.CollectionConverters._

import scala.collection.mutable.ListBuffer

import org.apache.pekko.http.impl.util.ByteStringOutputStream
import org.apache.pekko.http.shaded.com.twitter.hpack.{ Decoder, Encoder, HeaderListener }

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class HpackDecoderSpec extends AnyWordSpec with Matchers {

  val maxHeaderSize = 4096
  val maxHeaderTableSize = 4096

  /**
   * A stream that has all of its data available but hands it out in small pieces, which
   * `InputStream.read(byte[])` is explicitly allowed to do.
   */
  private class TricklingInputStream(bytes: Array[Byte], bytesPerRead: Int) extends InputStream {
    private val underlying = new ByteArrayInputStream(bytes)
    override def read(): Int = underlying.read()
    override def read(b: Array[Byte], off: Int, len: Int): Int =
      underlying.read(b, off, math.min(len, bytesPerRead))
    override def available(): Int = underlying.available()
    override def markSupported(): Boolean = underlying.markSupported()
    override def mark(readLimit: Int): Unit = underlying.mark(readLimit)
    override def reset(): Unit = underlying.reset()
    override def skip(n: Long): Long = underlying.skip(n)
  }

  /**
   * The stream a multi-fragment `ByteString` hands out: no mark/reset, and `available()` only ever
   * reports what is left in the current chunk rather than the whole block.
   */
  private def chunkedStream(bytes: Array[Byte], chunkSize: Int): InputStream =
    new SequenceInputStream(
      bytes.grouped(chunkSize).map(chunk => new ByteArrayInputStream(chunk): InputStream).asJavaEnumeration)

  private def encode(headers: (String, String)*): Array[Byte] = {
    val out = new ByteStringOutputStream(128)
    val encoder = new Encoder(maxHeaderTableSize)
    headers.foreach { case (name, value) => encoder.encodeHeader(out, name, value, false) }
    out.takeByteString().toArray
  }

  private def decode(in: InputStream): Seq[(String, String)] =
    decode(new Decoder(maxHeaderSize, maxHeaderTableSize), in)

  private def decode(decoder: Decoder, in: InputStream): Seq[(String, String)] = {
    val decoded = ListBuffer.empty[(String, String)]
    decoder.decode(in,
      new HeaderListener {
        override def addHeader(name: String, value: String, parsed: AnyRef, sensitive: Boolean): AnyRef = {
          decoded += (name -> value)
          null
        }
      })
    decoder.endHeaderBlock()
    decoded.toList
  }

  "The HPACK decoder" should {
    val headers = Seq("x-custom-header" -> "some-fairly-long-header-value", "another-header" -> "value")
    // Ties the rejection tests to the RFC 7541 section 4.2 ordering rule rather than to any decoding failure.
    val lateTableSizeUpdateMessage = "dynamic table size update after a header field"

    "accept dynamic table size updates before header fields" in {
      // Set the capacity to zero, restore it to 4096, then emit indexed :method: GET.
      val block = Array[Byte](0x20, 0x3F, 0xE1.toByte, 0x1F, 0x82.toByte)
      decode(chunkedStream(block, chunkSize = 1)) shouldEqual Seq(":method" -> "GET")
    }

    "reject dynamic table size updates after any header representation" in {
      val representations = Seq(
        Array[Byte](0x82.toByte), // indexed :method: GET
        Array[Byte](0x40, 1, 'x'.toByte, 1, 'a'.toByte), // incremental indexing
        Array[Byte](0x00, 1, 'x'.toByte, 1, 'a'.toByte), // without indexing
        Array[Byte](0x10, 1, 'x'.toByte, 1, 'a'.toByte)) // never indexed
      val updates = Seq(Array[Byte](0x20), Array[Byte](0x3F, 0xE1.toByte, 0x1F))
      for (header <- representations; update <- updates) {
        val error = the[IOException] thrownBy decode(chunkedStream(header ++ update, chunkSize = 1))
        error.getMessage shouldEqual lateTableSizeUpdateMessage
      }
    }

    "accept leading table size updates again after ending a header block" in {
      val decoder = new Decoder(maxHeaderSize, maxHeaderTableSize)
      decode(decoder, new ByteArrayInputStream(Array[Byte](0x82.toByte))) shouldEqual Seq(":method" -> "GET")
      decode(decoder, chunkedStream(Array[Byte](0x20, 0x82.toByte), chunkSize = 1)) shouldEqual Seq(":method" -> "GET")
      decode(decoder, new ByteArrayInputStream(Array.emptyByteArray)) shouldBe empty
      decode(decoder, new ByteArrayInputStream(Array[Byte](0x20, 0x82.toByte))) shouldEqual Seq(":method" -> "GET")
    }

    "reject a late table size update even when the header list limit has been exceeded" in {
      val decoder = new Decoder(0, maxHeaderTableSize)
      val error =
        the[IOException] thrownBy decode(decoder, new ByteArrayInputStream(Array[Byte](0x82.toByte, 0x20)))
      error.getMessage shouldEqual lateTableSizeUpdateMessage
    }

    "decode a header block from a stream that returns everything at once" in {
      decode(new ByteArrayInputStream(encode(headers: _*))) shouldEqual headers
    }

    "preserve identical header fields in the original order" in {
      val vary = "vary" -> "accept-language"
      val fields = Seq(vary, "content-language" -> "en", vary)

      decode(new ByteArrayInputStream(encode(fields: _*))) shouldEqual fields
    }

    "keep duplicate dynamic entries independently addressable across header blocks" in {
      val decoder = new Decoder(maxHeaderSize, maxHeaderTableSize)
      // RFC 7541 sections 2.3.2 and 6.2.1: insert even an exact duplicate. Use static name 59 (vary).
      val accept = Array[Byte](0x7B, 6) ++ "accept".getBytes("US-ASCII")
      val origin = Array[Byte](0x7B, 6) ++ "origin".getBytes("US-ASCII")
      val first = new ByteArrayInputStream(accept ++ origin)
      decode(decoder, first) shouldEqual Seq("vary" -> "accept", "vary" -> "origin")
      decode(decoder, new ByteArrayInputStream(origin)) shouldEqual Seq("vary" -> "origin")

      // The two copies occupy indices 62 and 63, moving the original field to 64.
      val indexed = new ByteArrayInputStream(Array[Byte](0xBE.toByte, 0xBF.toByte, 0xC0.toByte))
      decode(decoder, indexed) shouldEqual Seq("vary" -> "origin", "vary" -> "origin", "vary" -> "accept")
    }

    "decode a header block from a stream that returns one byte per read" in {
      // string literals are read with a single call, so a short read must not be taken for truncation
      decode(new TricklingInputStream(encode(headers: _*), bytesPerRead = 1)) shouldEqual headers
    }

    "decode a header block from a stream that returns a few bytes per read" in {
      decode(new TricklingInputStream(encode(headers: _*), bytesPerRead = 7)) shouldEqual headers
    }

    "decode a header block from a stream that supports neither mark/reset nor a whole-block available()" in {
      val stream = chunkedStream(encode(headers: _*), chunkSize = 4)
      stream.markSupported() shouldEqual false
      decode(stream) shouldEqual headers
    }

    "decode a header block split so that a string literal straddles a chunk boundary" in {
      decode(chunkedStream(encode(headers: _*), chunkSize = 3)) shouldEqual headers
    }

    "decode a header block split into single-byte chunks" in {
      decode(chunkedStream(encode(headers: _*), chunkSize = 1)) shouldEqual headers
    }

    "report a block that ends in the middle of a string literal as a decompression failure" in {
      val full = encode(headers: _*)
      a[IOException] should be thrownBy decode(new ByteArrayInputStream(full.dropRight(5)))
    }

    "report a block that ends in the middle of a length prefix as a decompression failure" in {
      // a literal header field with incremental indexing, new name, whose name length never arrives
      a[IOException] should be thrownBy decode(new ByteArrayInputStream(Array[Byte](0x40)))
    }

    "decode string literals longer than its initial scratch space, Huffman coded and raw" in {
      // the decoder reads literals into reusable arrays that start at 128 bytes; a value of letters is
      // Huffman coded, a value of mostly '|' (a 15-bit code) is sent raw because that is shorter
      val long = Seq("x-huffman" -> ("abcdefghij" * 50), "x-raw" -> ("|" * 500))
      decode(new ByteArrayInputStream(encode(long: _*))) shouldEqual long
    }

    "decode consecutive header blocks of varying literal lengths with the same decoder" in {
      // a literal shorter than the previous one must not pick up the tail the previous one left in the
      // reused scratch arrays
      val decoder = new Decoder(maxHeaderSize, maxHeaderTableSize)
      val blocks = Seq(
        Seq("x-a" -> ("abcdefghij" * 40)),
        Seq("x-b" -> "short", "x-c" -> ("|" * 300)),
        Seq("x-d" -> "s", "x-e" -> "|"),
        Seq("x-f" -> ""))
      blocks.foreach { block =>
        // a fresh encoder per block, so no block refers to what an earlier one put in the dynamic table
        decode(decoder, new ByteArrayInputStream(encode(block: _*))) shouldEqual block
      }
    }

    val displayPreference = "x-service-route-display-preference" -> "full"
    for ((source, fields) <- Seq(
        "static" -> Seq(displayPreference, "accept" -> "text/html"),
        "dynamic" -> Seq("x-route" -> "primary", displayPreference, "x-route" -> "secondary"))) {
      s"count field names once against the header budget with a $source indexed name" in {
        val budget = fields.map { case (name, value) => name.length + value.length }.sum
        val block = encode(fields: _*)

        def decodeWithBudget(limit: Int): (Seq[(String, String)], Boolean) = {
          val decoder = new Decoder(limit, maxHeaderTableSize)
          val decoded = ListBuffer.empty[(String, String)]
          decoder.decode(new ByteArrayInputStream(block),
            new HeaderListener {
              override def addHeader(name: String, value: String, parsed: AnyRef, sensitive: Boolean): AnyRef = {
                decoded += (name -> value)
                null
              }
            })
          (decoded.toList, decoder.endHeaderBlock())
        }

        // Both sides use the same small, valid block. A missing name charge would also fit below the limit.
        decodeWithBudget(budget) shouldEqual ((fields, false))
        decodeWithBudget(budget - 1) shouldEqual ((fields.dropRight(1), true))
      }
    }

    "hand a literal with an empty name to the listener instead of failing the block" in {
      // RFC 7541 does not restrict the length of a name. Whether an empty name is acceptable is for the user of
      // the decoder to decide: for HTTP/2 it makes one message malformed, not the header block undecodable.
      for ((representation, description) <- Seq(
          0x00 -> "without indexing",
          0x10 -> "never indexed",
          0x40 -> "with incremental indexing")) withClue(description) {
        val raw = Array[Byte](representation.toByte, 0x00, 0x01, 'v'.toByte)
        decode(chunkedStream(raw, chunkSize = 1)) shouldEqual Seq("" -> "v")
        // a Huffman coded name of length 0, followed by an empty value and a second field
        val huffman = Array[Byte](representation.toByte, 0x80.toByte, 0x00, 0x82.toByte)
        decode(new ByteArrayInputStream(huffman)) shouldEqual Seq("" -> "", ":method" -> "GET")
      }
    }

    "keep a literal with an empty name in the dynamic table like any other field" in {
      val decoder = new Decoder(maxHeaderSize, maxHeaderTableSize)
      // incremental indexing of ("", "v") and then of ("x", "a")
      val first = Array[Byte](0x40, 0x00, 0x01, 'v'.toByte, 0x40, 0x01, 'x'.toByte, 0x01, 'a'.toByte)
      decode(decoder, new ByteArrayInputStream(first)) shouldEqual Seq("" -> "v", "x" -> "a")
      // ("x", "a") is at index 62 and ("", "v") at 63; 0x7F 0x00 names the latter for a new value
      val second = Array[Byte](0xBE.toByte, 0xBF.toByte, 0x7F, 0x00, 0x01, 'w'.toByte)
      decode(decoder, new ByteArrayInputStream(second)) shouldEqual Seq("x" -> "a", "" -> "v", "" -> "w")
    }

    "decode a raw string literal carrying opaque octets above 0x7F to the chars of the same value" in {
      // literal header field without indexing (0x00), new name: raw name "x-opaque", raw 128-octet value
      val name = "x-opaque".getBytes("US-ASCII")
      val value = Array.tabulate(128)(i => (0x80 + i).toByte)
      // 0x7f 0x01: 7-bit prefix integer 128 = 127 + 1, Huffman flag clear
      val block = Array[Byte](0x00, name.length.toByte) ++ name ++ Array[Byte](0x7F, 0x01) ++ value
      decode(new ByteArrayInputStream(block)) shouldEqual Seq("x-opaque" -> new String(value, "ISO-8859-1"))
    }
  }
}
