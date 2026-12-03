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

package org.apache.pekko.http.impl.engine.http2

import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util.{ ExampleHttpContexts, PekkoSpecWithMaterializer }
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{
  headers,
  ContentTypes,
  HttpHeader,
  HttpProtocols,
  HttpRequest,
  HttpResponse,
  MediaTypes,
  StatusCodes
}
import pekko.http.scaladsl.model.HttpEntity.{ Chunk, Chunked, ChunkStreamPart, LastChunk }
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ServerSettings }
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.util.ByteString

import org.scalatest.concurrent.ScalaFutures

class Http2AcceptQueryResponseSpec extends PekkoSpecWithMaterializer("") with ScalaFutures {

  "HTTP/2 response metadata" should {
    "keep repeated initial Accept-Query fields separate from an ETag trailer" in assertAllStagesStopped {
      import system.dispatcher

      val advertised = List(
        headers.`Accept-Query`(MediaTypes.`text/xml`),
        headers.`Accept-Query`(MediaTypes.`application/json`),
        headers.Trailer(Seq("ETag")))
      val binding = Http().newServerAt("localhost", 0)
        .withSettings(ServerSettings(system).withEnableHttp2(true))
        .enableHttps(ExampleHttpContexts.exampleServerContext)
        .bindSync { _ =>
          val parts = List[ChunkStreamPart](Chunk("query ready"), LastChunk(trailer = Seq(headers.ETag("reports-v1"))))
          HttpResponse(headers = advertised, entity = Chunked(ContentTypes.`text/plain(UTF-8)`, Source(parts)))
        }
        .futureValue(timeout(5.seconds))

      try {
        val settings = ClientConnectionSettings(system)
          .withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress))
        val connection = Http().connectionTo("pekko.example.org").toPort(binding.localAddress.getPort)
          .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)

        def receive(clientSettings: ClientConnectionSettings): (HttpResponse, Seq[ChunkStreamPart]) =
          Source.single(HttpRequest(uri = "/reports"))
            .via(connection.withClientConnectionSettings(clientSettings).http2())
            .mapAsync(1) { response =>
              response.entity match {
                case chunked: Chunked => chunked.chunks.runWith(Sink.seq).map(parts => (response, parts))
                case other            => fail(s"Expected a streamed HTTP/2 response with trailers, got $other")
              }
            }
            .runWith(Sink.head)
            .futureValue(timeout(5.seconds))

        def checkResponse(response: HttpResponse, parts: Seq[ChunkStreamPart]): Seq[HttpHeader] = {
          response.protocol shouldBe HttpProtocols.`HTTP/2.0`
          response.status shouldBe StatusCodes.OK
          response.headers.exists(_.is("etag")) shouldBe false
          parts.iterator.map(_.data).foldLeft(ByteString.empty)(_ ++ _) shouldBe ByteString("query ready")
          parts.count(_.isLastChunk) shouldBe 1
          val trailers = parts.lastOption match {
            case Some(LastChunk(_, trailer)) => trailer
            case other                       => fail(s"Expected terminal response trailers, got $other")
          }
          trailers.map(h => h.lowercaseName -> h.value) shouldBe Seq("etag" -> "\"reports-v1\"")
          trailers
        }

        val (modeled, modeledParts) = receive(settings)
        checkResponse(modeled, modeledParts).head shouldBe a[headers.ETag]
        modeled.headers.filter(_.is("accept-query")).map(_.value) shouldBe Seq("text/xml, application/json")
        modeled.header[headers.`Accept-Query`].map(_.mediaRanges.map(_.value)) shouldBe
        Some(Seq("text/xml", "application/json"))

        val rawSettings = settings.withParserSettings(settings.parserSettings.withModeledHeaderParsing(false))
        val (raw, rawParts) = receive(rawSettings)
        val _ = checkResponse(raw, rawParts)
        raw.header[headers.`Accept-Query`] shouldBe None
        val rawValues = raw.headers.filter(_.is("accept-query")).map {
          case field: headers.RawHeader => field.value
          case other                    => fail(s"Expected a raw Accept-Query field, got $other")
        }
        rawValues shouldBe Seq("text/xml", "application/json")
      } finally {
        val _ = binding.terminate(1.second).futureValue(timeout(5.seconds))
      }
    }
  }
}
