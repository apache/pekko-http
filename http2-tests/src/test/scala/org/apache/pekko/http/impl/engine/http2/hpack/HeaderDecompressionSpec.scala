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
  }
}
