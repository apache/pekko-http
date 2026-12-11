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
  HttpEntity,
  HttpHeader,
  HttpProtocols,
  HttpRequest,
  HttpResponse,
  MediaRange,
  MediaType,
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

    "keep unmodeled Accept-Query lines in their original positions without a typed advertisement" in
    assertAllStagesStopped {
      import system.dispatcher

      // An Integer is a Structured Fields value, but Accept-Query parameters must be Strings or Tokens.
      val single = List(
        headers.RawHeader("X-Report-Phase", "ready"),
        headers.RawHeader("Accept-Query", "application/json;v=1"))
      val repeated = headers.`Accept-Query`(MediaTypes.`text/xml`) :: single
      val binding = Http().newServerAt("localhost", 0)
        .withSettings(ServerSettings(system).withEnableHttp2(true))
        .enableHttps(ExampleHttpContexts.exampleServerContext)
        .bindSync { request =>
          val advertised = if (request.uri.path.toString == "/single") single else repeated
          HttpResponse(headers = advertised, entity = "query ready")
        }
        .futureValue(timeout(5.seconds))

      try {
        val settings = ClientConnectionSettings(system)
          .withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress))
        val connection = Http().connectionTo("pekko.example.org").toPort(binding.localAddress.getPort)
          .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)
          .withClientConnectionSettings(settings)

        val cases = List(
          "/single" -> List("x-report-phase" -> "ready", "accept-query" -> "application/json;v=1"),
          "/repeated" -> List(
            "accept-query" -> "text/xml", "x-report-phase" -> "ready", "accept-query" -> "application/json;v=1"))
        for {
          protocol <- List(HttpProtocols.`HTTP/1.1`, HttpProtocols.`HTTP/2.0`)
          (path, expected) <- cases
        } withClue(s"$protocol $path: ") {
          val client = if (protocol == HttpProtocols.`HTTP/2.0`) connection.http2() else connection.https()
          val (response, data) = Source.single(HttpRequest(uri = path))
            .via(client)
            .mapAsync(1) { response =>
              response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map(data => response -> data)
            }
            .runWith(Sink.head)
            .futureValue(timeout(5.seconds))

          response.protocol shouldBe protocol
          response.status shouldBe StatusCodes.OK
          data shouldBe ByteString("query ready")
          response.header[headers.`Accept-Query`] shouldBe None
          val observed = response.headers.collect {
            case field if field.is("accept-query") || field.is("x-report-phase") =>
              field shouldBe a[headers.RawHeader]
              field.lowercaseName -> field.value
          }
          observed shouldBe expected
        }
      } finally {
        val _ = binding.terminate(1.second).futureValue(timeout(5.seconds))
      }
    }

    "retain locally registered parameters for a bare Accept-Query field" in assertAllStagesStopped {
      import system.dispatcher

      val registered = MediaType.applicationBinary("vnd.pekko.reports+json", MediaType.Compressible)
        .withParams(Map("format+profile" -> "stable"))
      val advertised = headers.RawHeader("Accept-Query", "application/vnd.pekko.reports+json")
      val binding = Http().newServerAt("localhost", 0)
        .withSettings(ServerSettings(system).withEnableHttp2(true))
        .enableHttps(ExampleHttpContexts.exampleServerContext)
        .bindSync(_ => HttpResponse(headers = List(advertised), entity = HttpEntity("query ready")))
        .futureValue(timeout(5.seconds))

      try {
        val settings = ClientConnectionSettings(system)
          .withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress))
        val parserSettings = settings.parserSettings.withCustomMediaTypes(registered)
        val connection = Http().connectionTo("pekko.example.org").toPort(binding.localAddress.getPort)
          .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)
          .withClientConnectionSettings(settings.withParserSettings(parserSettings))

        for (protocol <- List(HttpProtocols.`HTTP/1.1`, HttpProtocols.`HTTP/2.0`)) withClue(s"$protocol: ") {
          val client = if (protocol == HttpProtocols.`HTTP/2.0`) connection.http2() else connection.https()
          val (response, data) = Source.single(HttpRequest(uri = "/reports"))
            .via(client)
            .mapAsync(1) { response =>
              response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map(data => response -> data)
            }
            .runWith(Sink.head)
            .futureValue(timeout(5.seconds))

          response.protocol shouldBe protocol
          response.status shouldBe StatusCodes.OK
          data shouldBe ByteString("query ready")
          response.headers.count(_.is("accept-query")) shouldBe 1
          val modeled = response.header[headers.`Accept-Query`].getOrElse(fail("Expected modeled Accept-Query"))
          modeled.mediaRanges match {
            case Seq(MediaRange.One(mediaType, _)) =>
              (mediaType eq registered) shouldBe true
              mediaType.params shouldBe Map("format+profile" -> "stable")
            case other => fail(s"Expected one concrete media range, got $other")
          }
        }
      } finally {
        val _ = binding.terminate(1.second).futureValue(timeout(5.seconds))
      }
    }
  }
}
