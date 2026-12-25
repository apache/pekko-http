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

import org.apache.pekko
import pekko.http.impl.engine.http2.{ FrameEvent, HPackSpecExamples }
import pekko.http.impl.engine.http2.FrameEvent.{ HeadersFrame, ParsedHeadersFrame }
import pekko.http.impl.engine.parsing.HttpHeaderParser
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.model.{ headers, Uri }
import pekko.http.scaladsl.model.headers.CacheDirectives
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.scaladsl.{ StreamTestKit, TestSink }
import pekko.util.ByteString

class HeaderDecompressionSpec extends PekkoSpecWithMaterializer("") {
  override def failOnSevereMessages: Boolean = true

  "HeaderDecompression" should {
    "keep HPACK decoder state local to each materialization" in StreamTestKit.assertAllStagesStopped {
      val settings = ServerSettings(system)
      val parserSettings = settings.parserSettings
      val decoder = new HeaderDecompression(HttpHeaderParser(parserSettings, system.log), parserSettings,
        settings.http2Settings.maxHeaderListSize)

      def block(streamId: Int, fragment: ByteString): FrameEvent =
        HeadersFrame(streamId, endStream = true, endHeaders = true, fragment, None)

      def fields(event: FrameEvent): Seq[(String, AnyRef)] = event match {
        case ParsedHeadersFrame(_, _, values, _, None) => values
        case other                                     => fail(s"Expected decoded headers, got $other")
      }

      val authority = ":authority" -> Uri("http://www.example.com/").authority
      val input = TestPublisher.probe[FrameEvent]()
      val requests = Source.fromPublisher(input).via(decoder).runWith(TestSink[FrameEvent]())
      try {
        requests.request(1)
        input.sendNext(block(1, HPackSpecExamples.C41FirstRequestWithHuffman))
        fields(requests.expectNext()) should contain(authority)

        // Keep the request materialization open while the same decoder graph handles a separate response.
        val responses = Source.single(block(1, HPackSpecExamples.C61FirstResponseWithHuffman))
          .via(decoder)
          .runWith(TestSink[FrameEvent]())
        try {
          responses.request(1)
          val firstResponse = HPackSpecExamples.FirstResponse
          val status = ":status" -> firstResponse.status.intValue.toString
          val responseHeaders = firstResponse.headers.map(header => header.lowercaseName -> header)
          fields(responses.expectNext()) shouldBe (status +: responseHeaders)
          responses.expectComplete()
        } finally responses.cancel()

        requests.request(1)
        input.sendNext(block(3, HPackSpecExamples.C42SecondRequestWithHuffman))
        val secondRequest = fields(requests.expectNext())
        secondRequest should contain(authority)
        secondRequest should contain("cache-control" -> headers.`Cache-Control`(CacheDirectives.`no-cache`))

        input.sendComplete()
        requests.expectComplete()
      } finally requests.cancel()
    }

    "report an empty field name as a malformed field and keep decoding" in StreamTestKit.assertAllStagesStopped {
      val settings = ServerSettings(system)
      val parserSettings = settings.parserSettings
      val decoder = new HeaderDecompression(HttpHeaderParser(parserSettings, system.log), parserSettings,
        settings.http2Settings.maxHeaderListSize)

      def block(streamId: Int, fragment: ByteString): FrameEvent =
        HeadersFrame(streamId, endStream = true, endHeaders = true, fragment, None)
      def bytes(values: Int*): ByteString = ByteString(values.map(_.toByte): _*)
      def expectEmptyName(event: FrameEvent, streamId: Int): Unit = event match {
        case ParsedHeadersFrame(`streamId`, true, fields, None, Some(error)) =>
          fields shouldBe empty
          error.summary shouldBe "header field name must not be empty"
        case other => fail(s"Expected a header block with a malformed field, got $other")
      }

      val input = TestPublisher.probe[FrameEvent]()
      val output = Source.fromPublisher(input).via(decoder).runWith(TestSink[FrameEvent]())
      try {
        output.request(10)
        // :method: GET, then ("", "v") as a literal without indexing
        input.sendNext(block(1, bytes(0x82, 0x00, 0x00, 0x01, 'v')))
        expectEmptyName(output.expectNext(), 1)
        // the same with a Huffman coded name of length 0 and an empty value
        input.sendNext(block(3, bytes(0x82, 0x00, 0x80, 0x00)))
        expectEmptyName(output.expectNext(), 3)
        // ("", "v") with incremental indexing, followed by ("x-a", "b") with incremental indexing
        input.sendNext(block(5, bytes(0x40, 0x00, 0x01, 'v', 0x40, 0x03, 'x', '-', 'a', 0x01, 'b')))
        expectEmptyName(output.expectNext(), 5)

        // both fields of the last block are in the dynamic table: ("x-a", "b") at index 62, ("", "v") at 63
        input.sendNext(block(7, bytes(0x82, 0xBE)))
        output.expectNext() match {
          case ParsedHeadersFrame(7, true, fields, None, None) =>
            fields.map(_._1) shouldBe Seq(":method", "x-a")
            fields.last._2 shouldBe headers.RawHeader("x-a", "b")
          case other => fail(s"Expected decoded headers, got $other")
        }
        input.sendNext(block(9, bytes(0x82, 0xBF)))
        expectEmptyName(output.expectNext(), 9)

        input.sendComplete()
        output.expectComplete()
      } finally output.cancel()
    }
  }
}
