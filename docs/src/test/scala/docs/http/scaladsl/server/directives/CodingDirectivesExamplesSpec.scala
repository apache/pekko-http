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

package docs.http.scaladsl.server.directives

import org.apache.pekko
import pekko.http.scaladsl.coding.{ Coder, Coders, Gzip }
import pekko.http.scaladsl.model.{ HttpEntity, HttpResponse }
import pekko.http.scaladsl.model.headers.{
  `Accept-Encoding`,
  `Available-Dictionary`,
  `Content-Encoding`,
  HttpEncoding,
  HttpEncodings
}
import pekko.http.scaladsl.model.headers.HttpEncodings._
import pekko.http.scaladsl.model.MediaTypes._
import pekko.http.scaladsl.server._
import pekko.util.ByteString
import docs.CompileOnlySpec
import org.scalatest.matchers.Matcher

import scala.concurrent.Await
import scala.concurrent.duration.DurationInt

class CodingDirectivesExamplesSpec extends RoutingSpec with CompileOnlySpec {
  "responseEncodingAccepted" in {
    // #responseEncodingAccepted
    val route = responseEncodingAccepted(gzip) { complete("content") }

    Get("/") ~> route ~> check {
      responseAs[String] shouldEqual "content"
    }
    Get("/") ~> `Accept-Encoding`(deflate) ~> route ~> check {
      rejection shouldEqual UnacceptedResponseEncodingRejection(gzip)
    }
    // #responseEncodingAccepted
  }
  "encodeResponse" in {
    // #encodeResponse
    val route = encodeResponse { complete("content") }

    // tests:
    Get("/") ~> route ~> check {
      response should haveContentEncoding(identity)
    }
    Get("/") ~> `Accept-Encoding`(gzip, deflate) ~> route ~> check {
      response should haveContentEncoding(gzip)
    }
    Get("/") ~> `Accept-Encoding`(deflate) ~> route ~> check {
      response should haveContentEncoding(deflate)
    }
    Get("/") ~> `Accept-Encoding`(identity) ~> route ~> check {
      response should haveContentEncoding(identity)
    }
    // #encodeResponse
  }
  "encodeResponseWith" in {
    // #encodeResponseWith
    val route = encodeResponseWith(Coders.Gzip) { complete("content") }

    // tests:
    Get("/") ~> route ~> check {
      response should haveContentEncoding(gzip)
    }
    Get("/") ~> `Accept-Encoding`(gzip, deflate) ~> route ~> check {
      response should haveContentEncoding(gzip)
    }
    Get("/") ~> `Accept-Encoding`(deflate) ~> route ~> check {
      rejection shouldEqual UnacceptedResponseEncodingRejection(gzip)
    }
    Get("/") ~> `Accept-Encoding`(identity) ~> route ~> check {
      rejection shouldEqual UnacceptedResponseEncodingRejection(gzip)
    }

    // with custom compression level:
    val routeWithLevel9 = encodeResponseWith(Coders.Gzip(compressionLevel = 9)) { complete("content") }
    Get("/") ~> routeWithLevel9 ~> check {
      response should haveContentEncoding(gzip)
    }
    // #encodeResponseWith
  }

  "encodeResponseWithMinimumSize" in {
    // #encodeResponseWithMinimumSize
    import org.apache.pekko.http.scaladsl.coding.{ Coders, Encoder }

    val minimumBytes = 1024L
    val minimumSizeGzip = Coders.Gzip(messageFilter = message =>
      Encoder.DefaultFilter(message) && message.entity.contentLengthOption.exists(_ >= minimumBytes))

    val report = List.fill(100)("Example report line\n").mkString
    val route = encodeResponseWith(minimumSizeGzip) {
      path("report") { complete(report) } ~ path("summary") { complete("OK") }
    }

    Get("/report") ~> `Accept-Encoding`(gzip) ~> route ~> check {
      response should haveContentEncoding(gzip)
    }
    Get("/summary") ~> `Accept-Encoding`(gzip) ~> route ~> check {
      header[`Content-Encoding`] shouldBe None
      responseAs[String] shouldEqual "OK"
    }
    // #encodeResponseWithMinimumSize

    val streamed = HttpEntity.Chunked.fromData(pekko.http.scaladsl.model.ContentTypes.`text/plain(UTF-8)`,
      pekko.stream.scaladsl.Source.single(ByteString(report)))
    Get("/") ~> `Accept-Encoding`(gzip) ~> encodeResponseWith(minimumSizeGzip) { complete(streamed) } ~> check {
      header[`Content-Encoding`] shouldBe None
      responseAs[String] shouldEqual report
    }
  }

  "encodeResponseWithDictionary" in {
    // #encodeResponseWithDictionary
    val coder = Coders.Dcz(ByteString("a dictionary that the client got earlier"))
    val coders = Map(coder.dictionaryHash -> coder)

    val route = encodeResponseWithDictionary(coders.get(_)) { complete("content") }

    // tests:
    Get("/") ~> `Accept-Encoding`(dcz, gzip) ~> `Available-Dictionary`(coder.dictionaryHash) ~> route ~> check {
      response should haveContentEncoding(dcz)
    }
    // the client has no dictionary
    Get("/") ~> `Accept-Encoding`(gzip) ~> route ~> check {
      response should haveContentEncoding(gzip)
    }
    // #encodeResponseWithDictionary
  }

  val helloGzipped = compress("Hello", Coders.Gzip)
  val helloDeflated = compress("Hello", Coders.Deflate)
  "decodeRequest" in {
    // #decodeRequest
    val route =
      decodeRequest {
        entity(as[String]) { (content: String) =>
          complete(s"Request content: '$content'")
        }
      }

    // tests:
    Post("/", helloGzipped) ~> `Content-Encoding`(gzip) ~> route ~> check {
      responseAs[String] shouldEqual "Request content: 'Hello'"
    }
    Post("/", helloDeflated) ~> `Content-Encoding`(deflate) ~> route ~> check {
      responseAs[String] shouldEqual "Request content: 'Hello'"
    }
    Post("/", "hello uncompressed") ~> `Content-Encoding`(identity) ~> route ~> check {
      responseAs[String] shouldEqual "Request content: 'hello uncompressed'"
    }
    // #decodeRequest
  }
  "decodeRequestWith-0" in {
    // #decodeRequestWith
    val route =
      decodeRequestWith(Coders.Gzip) {
        entity(as[String]) { (content: String) =>
          complete(s"Request content: '$content'")
        }
      }

    // tests:
    Post("/", helloGzipped) ~> `Content-Encoding`(gzip) ~> route ~> check {
      responseAs[String] shouldEqual "Request content: 'Hello'"
    }
    Post("/", helloDeflated) ~> `Content-Encoding`(deflate) ~> route ~> check {
      rejection shouldEqual UnsupportedRequestEncodingRejection(gzip)
    }
    Post("/", "hello") ~> `Content-Encoding`(identity) ~> route ~> check {
      rejection shouldEqual UnsupportedRequestEncodingRejection(gzip)
    }
    // #decodeRequestWith
  }
  "decodeRequestWith-1" in {
    // #decodeRequestWith
    val route =
      decodeRequestWith(Coders.Gzip, Coders.NoCoding) {
        entity(as[String]) { (content: String) =>
          complete(s"Request content: '$content'")
        }
      }

    // tests:
    Post("/", helloGzipped) ~> `Content-Encoding`(gzip) ~> route ~> check {
      responseAs[String] shouldEqual "Request content: 'Hello'"
    }
    Post("/", helloDeflated) ~> `Content-Encoding`(deflate) ~> route ~> check {
      rejections shouldEqual List(UnsupportedRequestEncodingRejection(gzip),
        UnsupportedRequestEncodingRejection(identity))
    }
    Post("/", "hello uncompressed") ~> `Content-Encoding`(identity) ~> route ~> check {
      responseAs[String] shouldEqual "Request content: 'hello uncompressed'"
    }
    // #decodeRequestWith
  }

  "withPrecompressedMediaTypeSupport" in {
    // #withPrecompressedMediaTypeSupport
    val svgz = compress("<svg/>", Coders.Gzip)
    val route =
      withPrecompressedMediaTypeSupport {
        complete(HttpResponse(entity = HttpEntity(`image/svgz`, svgz)))
      }

    // tests:
    Get("/") ~> route ~> check {
      header[`Content-Encoding`] shouldEqual Some(`Content-Encoding`(gzip))
      mediaType shouldEqual `image/svg+xml`
    }
    // #withPrecompressedMediaTypeSupport
  }

  def haveContentEncoding(encoding: HttpEncoding): Matcher[HttpResponse] =
    be(encoding).compose {
      (_: HttpResponse).header[`Content-Encoding`].map(_.encodings.head).getOrElse(HttpEncodings.identity)
    }

  def compress(input: String, encoder: Coder): ByteString =
    Await.result(encoder.encodeAsync(ByteString(input)), 10.seconds)
}
