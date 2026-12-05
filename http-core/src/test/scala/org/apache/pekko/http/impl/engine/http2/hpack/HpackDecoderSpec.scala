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

import java.io.{ ByteArrayInputStream, ByteArrayOutputStream, IOException, InputStream }

import scala.collection.mutable.ListBuffer

import org.apache.pekko.http.shaded.com.twitter.hpack.{ Decoder, Encoder, HeaderListener }

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class HpackDecoderSpec extends AnyWordSpec with Matchers {

  val maxHeaderSize = 4096
  val maxHeaderTableSize = 4096

  private def encode(headers: (String, String)*): Array[Byte] = {
    val out = new ByteArrayOutputStream(128)
    val encoder = new Encoder(maxHeaderTableSize)
    headers.foreach { case (name, value) => encoder.encodeHeader(out, name, value, false) }
    out.toByteArray
  }

  private def decode(block: Array[Byte]): Seq[(String, String)] =
    decode(new Decoder(maxHeaderSize, maxHeaderTableSize), new ByteArrayInputStream(block))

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
    // Ties the rejection tests to the RFC 7541 section 4.2 ordering rule rather than to any decoding failure.
    val lateTableSizeUpdateMessage = "dynamic table size update after a header field"

    "accept dynamic table size updates before header fields" in {
      // Set the capacity to zero, restore it to 4096, then emit indexed :method: GET.
      val block = Array[Byte](0x20, 0x3F, 0xE1.toByte, 0x1F, 0x82.toByte)
      decode(block) shouldEqual Seq(":method" -> "GET")
    }

    "reject dynamic table size updates after any header representation" in {
      val representations = Seq(
        Array[Byte](0x82.toByte), // indexed :method: GET
        Array[Byte](0x40, 1, 'x'.toByte, 1, 'a'.toByte), // incremental indexing
        Array[Byte](0x00, 1, 'x'.toByte, 1, 'a'.toByte), // without indexing
        Array[Byte](0x10, 1, 'x'.toByte, 1, 'a'.toByte)) // never indexed
      val updates = Seq(Array[Byte](0x20), Array[Byte](0x3F, 0xE1.toByte, 0x1F))
      for (header <- representations; update <- updates) {
        val error = the[IOException] thrownBy decode(header ++ update)
        error.getMessage shouldEqual lateTableSizeUpdateMessage
      }
    }

    "accept leading table size updates again after ending a header block" in {
      val decoder = new Decoder(maxHeaderSize, maxHeaderTableSize)
      decode(decoder, new ByteArrayInputStream(Array[Byte](0x82.toByte))) shouldEqual Seq(":method" -> "GET")
      decode(decoder, new ByteArrayInputStream(Array[Byte](0x20, 0x82.toByte))) shouldEqual Seq(":method" -> "GET")
      decode(decoder, new ByteArrayInputStream(Array.emptyByteArray)) shouldBe empty
      decode(decoder, new ByteArrayInputStream(Array[Byte](0x20, 0x82.toByte))) shouldEqual Seq(":method" -> "GET")
    }

    "reject a late table size update even when the header list limit has been exceeded" in {
      val decoder = new Decoder(0, maxHeaderTableSize)
      val error =
        the[IOException] thrownBy decode(decoder, new ByteArrayInputStream(Array[Byte](0x82.toByte, 0x20)))
      error.getMessage shouldEqual lateTableSizeUpdateMessage
    }

    val displayPreference = "x-service-route-display-preference" -> "full"
    for ((source, fields) <- Seq(
        "static" -> Seq(displayPreference, "accept" -> "text/html"),
        "dynamic" -> Seq("x-route" -> "primary", displayPreference, "x-route" -> "secondary"))) {
      s"decode an ordinary block at its exact header budget with a $source indexed name" in {
        val budget = fields.map { case (name, value) => name.length + value.length }.sum
        val decoder = new Decoder(budget, maxHeaderTableSize)
        val decoded = ListBuffer.empty[(String, String)]
        decoder.decode(new ByteArrayInputStream(encode(fields: _*)),
          new HeaderListener {
            override def addHeader(name: String, value: String, parsed: AnyRef, sensitive: Boolean): AnyRef = {
              decoded += (name -> value)
              null
            }
          })
        decoder.endHeaderBlock() shouldBe false
        decoded.toList shouldEqual fields
      }
    }
  }
}
