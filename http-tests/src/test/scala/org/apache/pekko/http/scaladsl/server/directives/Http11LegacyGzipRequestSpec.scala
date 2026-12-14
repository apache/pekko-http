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

package org.apache.pekko.http.scaladsl.server.directives

import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.Using

import org.apache.pekko
import pekko.http.javadsl
import pekko.http.javadsl.server.{ Directives => JavaDirectives }
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.coding.Coders
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpProtocols, StatusCodes }
import pekko.http.scaladsl.model.headers.{ `Content-Encoding`, HttpEncoding, HttpEncodings, RawHeader }
import pekko.http.scaladsl.server.{ Route, RoutingSpec, UnsupportedRequestEncodingRejection }
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.scaladsl.{ Flow, Sink, Source }
import pekko.testkit.TestDuration
import pekko.util.ByteString

class Http11LegacyGzipRequestSpec extends RoutingSpec {
  private val binaryContentType = ContentTypes.`application/octet-stream`

  "The default HTTP/1.1 request decoder" should {
    "decode a single mixed-case legacy gzip content coding over TCP" in {
      checkLegacyGzipOverTcp(decodeRequest { echoEntity })
    }

    "decode the legacy gzip content coding over TCP with Scala decodeRequestWith()" in {
      checkLegacyGzipOverTcp(decodeRequestWith() { echoEntity })
    }

    "decode the legacy gzip content coding over TCP with an empty Java coder list" in {
      val route = JavaDirectives.decodeRequestWith(
        Collections.emptyList[javadsl.coding.Coder](),
        () => javaEchoEntity)

      checkLegacyGzipOverTcp(route.asScala)
    }
  }

  "An explicit request decoder" should {
    "decode a modeled legacy gzip coding with Scala Gzip" in {
      checkLegacyGzip(decodeRequestWith(Coders.Gzip) { echoEntity })
    }

    "decode a modeled legacy gzip coding with the explicit Scala default list" in {
      checkLegacyGzip(decodeRequestWith(Coders.Gzip, Coders.Deflate, Coders.NoCoding) { echoEntity })
    }

    "decode a modeled legacy gzip coding with Java Gzip" in {
      checkLegacyGzip(JavaDirectives.decodeRequestWith(javadsl.coding.Coder.Gzip, () => javaEchoEntity).asScala)
    }

    "decode a modeled legacy gzip coding with a Java coder list" in {
      val coders = Collections.singletonList(javadsl.coding.Coder.Gzip)
      checkLegacyGzip(JavaDirectives.decodeRequestWith(coders, () => javaEchoEntity).asScala)
    }

    "prefer an exact x-gzip decoder registered after Gzip" in {
      val calls = new AtomicInteger
      val custom = Coders.fromFlows(
        HttpEncoding.custom("x-gzip"),
        Flow[ByteString],
        size => {
          calls.incrementAndGet()
          Coders.Gzip.withMaxBytesPerChunk(size).decoderFlow
        })

      checkLegacyGzip(decodeRequestWith(Coders.Gzip, custom) { echoEntity })
      calls.get() shouldBe 1
    }
  }

  "Legacy gzip request decoding" should {
    def gzippedLegacyPayload: ByteString = {
      val out = new ByteArrayOutputStream
      Using.resource(new GZIPOutputStream(out))(_.write(ByteString("legacy gzip upload").toArray))
      ByteString(out.toByteArray)
    }

    "reject stacked content codings containing x-gzip" in {
      val xGzip = HttpEncoding.custom("X-GZip")
      val stackedHeaderSets = Seq(
        Seq(`Content-Encoding`(HttpEncodings.gzip, xGzip)),
        Seq(`Content-Encoding`(HttpEncodings.deflate, xGzip)),
        Seq(`Content-Encoding`(xGzip, HttpEncodings.deflate)),
        Seq(`Content-Encoding`(xGzip), `Content-Encoding`(HttpEncodings.deflate)),
        Seq(`Content-Encoding`(HttpEncodings.gzip), `Content-Encoding`(xGzip)))
      val expectedDefaultRejections = Seq(
        UnsupportedRequestEncodingRejection(HttpEncodings.gzip),
        UnsupportedRequestEncodingRejection(HttpEncodings.deflate),
        UnsupportedRequestEncodingRejection(HttpEncodings.identity))

      for (headers <- stackedHeaderSets) {
        val calls = new AtomicInteger
        val countingEcho: Route = { ctx =>
          calls.incrementAndGet()
          echoEntity(ctx)
        }
        val request = Post("/legacy", HttpEntity(binaryContentType, gzippedLegacyPayload))
          .withHeaders(headers)

        request ~> decodeRequestWith(Coders.Gzip) { countingEcho } ~> check {
          rejection shouldBe UnsupportedRequestEncodingRejection(HttpEncodings.gzip)
        }
        request ~> decodeRequest { countingEcho } ~> check {
          rejections shouldBe expectedDefaultRejections
        }
        calls.get() shouldBe 0
      }
    }

    "reject an unmodeled raw x-gzip Content-Encoding header with decodeRequestWith(Gzip)" in {
      val calls = new AtomicInteger
      val countingEcho: Route = { ctx =>
        calls.incrementAndGet()
        echoEntity(ctx)
      }
      val request = Post("/legacy", HttpEntity(binaryContentType, gzippedLegacyPayload))
        .addHeader(RawHeader("Content-Encoding", "X-GZip"))

      request ~> decodeRequestWith(Coders.Gzip) { countingEcho } ~> check {
        rejection shouldBe UnsupportedRequestEncodingRejection(HttpEncodings.gzip)
      }
      calls.get() shouldBe 0
    }

    "reject a single modeled x-gzip coding with a non-matching decoder" in {
      val calls = new AtomicInteger
      val countingEcho: Route = { ctx =>
        calls.incrementAndGet()
        echoEntity(ctx)
      }
      val request = Post("/legacy", HttpEntity(binaryContentType, gzippedLegacyPayload))
        .addHeader(`Content-Encoding`(HttpEncoding.custom("X-GZip")))

      request ~> decodeRequestWith(Coders.Deflate) { countingEcho } ~> check {
        rejection shouldBe UnsupportedRequestEncodingRejection(HttpEncodings.deflate)
      }
      calls.get() shouldBe 0
    }
  }

  private def javaEchoEntity: javadsl.server.Route =
    JavaDirectives.entity(
      javadsl.unmarshalling.Unmarshaller.entityToByteString,
      (decoded: ByteString) =>
        JavaDirectives.complete(javadsl.model.HttpEntities.create(binaryContentType, decoded)))

  private def checkLegacyGzip(route: Route): Unit = {
    val expected = ByteString("legacy gzip upload")
    val out = new ByteArrayOutputStream
    Using.resource(new GZIPOutputStream(out))(_.write(expected.toArray))
    val request = Post("/legacy", HttpEntity(binaryContentType, ByteString(out.toByteArray)))
      .addHeader(`Content-Encoding`(HttpEncoding.custom("X-GZip")))

    request ~> route ~> check {
      status shouldBe StatusCodes.OK
      responseAs[ByteString] shouldBe expected
    }
  }

  private def echoEntity: Route =
    entity(as[ByteString]) { decoded =>
      complete(HttpEntity(binaryContentType, decoded))
    }

  private def checkLegacyGzipOverTcp(route: Route): Unit = {
    val expected = ByteString("legacy gzip upload")
    val out = new ByteArrayOutputStream
    Using.resource(new GZIPOutputStream(out))(_.write(expected.toArray))

    val request = Post("/legacy", HttpEntity(binaryContentType, ByteString(out.toByteArray)))
      .addHeader(RawHeader("Content-Encoding", "X-GZip"))

    val timeout = 5.seconds.dilated
    val host = "127.0.0.1"
    val settings = ServerSettings(system).withEnableHttp2(false)
    val binding = Await.result(Http().newServerAt(host, 0).withSettings(settings).bind(route), timeout)
    try {
      val received = Source.single(request)
        .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
        .mapAsync(1)(response =>
          response.entity.toStrict(timeout).map(entity => (response.status, response.protocol, entity.data)))
        .runWith(Sink.head)

      Await.result(received, timeout) shouldBe ((StatusCodes.OK, HttpProtocols.`HTTP/1.1`, expected))
    } finally {
      val _ = Await.result(binding.terminate(1.second.dilated), timeout)
    }
  }
}
