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

package org.apache.pekko.http.scaladsl.server
package directives

import java.net.InetAddress

import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration._
import scala.util.Try

import org.apache.pekko
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.server.util.VarArgsFunction1
import pekko.stream.scaladsl.Source
import pekko.testkit._
import pekko.util.ByteString

class MiscDirectivesSpec extends RoutingSpec {

  import pekko.http.ccompat.ImplicitUtils._

  "the extractClientIP directive" should {
    "extract from a X-Forwarded-For header" in {
      Get() ~> addHeaders(`X-Forwarded-For`(remoteAddress("2.3.4.5")), RawHeader("x-real-ip", "1.2.3.4")) ~> {
        extractClientIP { echoComplete }
      } ~> check { responseAs[String] shouldEqual "2.3.4.5" }
    }
    "extract from a received X-Forwarded-For header whose placeholder is written `Unknown`" in {
      def received(value: String): HttpHeader = HttpHeader.parse("X-Forwarded-For", value) match {
        case HttpHeader.ParsingResult.Ok(header, _) => header
        case other                                  => fail(s"Unexpected $other")
      }
      // the address in front of the placeholder is used, not the next source
      Get() ~> addHeaders(received("2.3.4.5, Unknown"), `X-Real-Ip`(remoteAddress("1.2.3.4"))) ~> {
        extractClientIP { echoComplete }
      } ~> check { responseAs[String] shouldEqual "2.3.4.5" }
      // a leading placeholder is the first hop in either spelling
      Seq("unknown, 2.3.4.5", "Unknown, 2.3.4.5").foreach { value =>
        Get() ~> addHeaders(received(value), `X-Real-Ip`(remoteAddress("1.2.3.4"))) ~> {
          extractClientIP { echoComplete }
        } ~> check { responseAs[String] shouldEqual "unknown" }
      }
    }
    "extract from a X-Real-IP header" in {
      Get() ~> addHeader(`X-Real-Ip`(remoteAddress("1.2.3.4"))) ~> {
        extractClientIP { echoComplete }
      } ~> check { responseAs[String] shouldEqual "1.2.3.4" }
    }
    "extract unknown when no headers" in {
      Get() ~> {
        extractClientIP { echoComplete }
      } ~> check { responseAs[String] shouldEqual "unknown" }
    }
    "extract from the remote address attribute" in {
      Get().withAttributes(Map(AttributeKeys.remoteAddress -> remoteAddress("5.6.7.8"))) ~> {
        extractClientIP { echoComplete }
      } ~> check { responseAs[String] shouldEqual "5.6.7.8" }
    }
  }

  "the extractDirectClientIP directive" should {
    "extract from the remote address attribute" in {
      Get().withAttributes(Map(AttributeKeys.remoteAddress -> remoteAddress("5.6.7.8"))) ~> {
        extractDirectClientIP { echoComplete }
      } ~> check { responseAs[String] shouldEqual "5.6.7.8" }
    }
    "ignore the X-Forwarded-For and X-Real-IP headers a client may have sent" in {
      Get().withAttributes(Map(AttributeKeys.remoteAddress -> remoteAddress("5.6.7.8")))         ~>
      addHeaders(`X-Forwarded-For`(remoteAddress("2.3.4.5")), RawHeader("x-real-ip", "1.2.3.4")) ~> {
        extractDirectClientIP { echoComplete }
      } ~> check { responseAs[String] shouldEqual "5.6.7.8" }
    }
    "extract unknown when the attribute is not set" in {
      Get() ~> addHeader(`X-Forwarded-For`(remoteAddress("2.3.4.5"))) ~> {
        extractDirectClientIP { echoComplete }
      } ~> check { responseAs[String] shouldEqual "unknown" }
    }
  }

  "the selectPreferredLanguage directive" should {
    "select the same language from split and comma-combined Accept-Language fields over HTTP/1.1" in {
      val route = extractRequest { request =>
        selectPreferredLanguage(Language("fr"), Language("de")) { language =>
          // Observe the parsed field count to distinguish the split and combined requests.
          complete(s"${request.headers[`Accept-Language`].size}:$language")
        }
      }
      val split = List(RawHeader("Accept-Language", "fr;q=0.3"), RawHeader("Accept-Language", "de;q=0.9"))
      val combined = List(RawHeader("Accept-Language", "fr;q=0.3, de;q=0.9"))

      for ((requestHeaders, expected) <- List(split -> "2:de", combined -> "1:de")) {
        Get().withHeaders(requestHeaders) ~!> route ~> check {
          response.protocol shouldBe HttpProtocols.`HTTP/1.1`
          status shouldBe StatusCodes.OK
          responseAs[String] shouldBe expected
        }
      }
    }

    "Accept-Language: de, en".test { selectFrom =>
      selectFrom("de", "en") shouldEqual "de"
      selectFrom("en", "de") shouldEqual "en"
    }
    "Accept-Language: en, de;q=.5".test { selectFrom =>
      selectFrom("de", "en") shouldEqual "en"
      selectFrom("en", "de") shouldEqual "en"
    }
    "Accept-Language: en;q=.5, de".test { selectFrom =>
      selectFrom("de", "en") shouldEqual "de"
      selectFrom("en", "de") shouldEqual "de"
    }
    "Accept-Language: en-US, en;q=.7, *;q=.1, de;q=.5".test { selectFrom =>
      selectFrom("en", "en-US") shouldEqual "en-US"
      selectFrom("de", "en") shouldEqual "en"
      selectFrom("de", "hu") shouldEqual "de"
      selectFrom("de-DE", "hu") shouldEqual "de-DE"
      selectFrom("hu", "es") shouldEqual "hu"
      selectFrom("es", "hu") shouldEqual "es"
    }
    "Accept-Language: dE-dE;q=0.9, fr;q=0.7, de;q=0.5".test { selectFrom =>
      // Basic Filtering matches a subtag prefix; it does not skip the script subtag.
      selectFrom("fr", "de-DE-1996") shouldEqual "de-DE-1996"
      selectFrom("de-Latn-DE", "fr") shouldEqual "fr"
    }
    "Accept-Language: en, *;q=.5, de;q=0".test { selectFrom =>
      selectFrom("es", "de") shouldEqual "es"
      selectFrom("de", "es") shouldEqual "es"
      selectFrom("es", "en") shouldEqual "en"
    }
    "Accept-Language: en, *;q=0".test { selectFrom =>
      selectFrom("es", "de") shouldEqual "es"
      selectFrom("de", "es") shouldEqual "de"
      selectFrom("es", "en") shouldEqual "en"
    }
  }

  "the withSizeLimit directive" should {
    "not apply if entity is not consumed" in {
      val route = withSizeLimit(500) { completeOk }

      Post("/abc", entityOfSize(500)) ~> route ~> check {
        status shouldEqual StatusCodes.OK
      }

      Post("/abc", entityOfSize(501)) ~> route ~> check {
        status shouldEqual StatusCodes.OK
      }
    }

    "apply if entity is consumed" in {
      val route = withSizeLimit(500) {
        entity(as[String]) { _ =>
          completeOk
        }
      }

      Post("/abc", entityOfSize(500)) ~> route ~> check {
        status shouldEqual StatusCodes.OK
      }

      Post("/abc", entityOfSize(501)) ~> Route.seal(route) ~> check {
        status shouldEqual StatusCodes.ContentTooLarge
        entityAs[String] should include("exceeded size limit")
      }
    }

    "accept and consume each request entity shape at the exact byte limit" in {
      val contentType = ContentTypes.`text/plain(UTF-8)`
      val parts = List(ByteString("th"), ByteString("\u00e9"))
      val body = parts.reduce(_ ++ _)
      val route = withSizeLimit(body.length.toLong) {
        entity(as[String]) { text =>
          complete(text)
        }
      }
      val entities: List[(String, RequestEntity)] = List(
        "strict" -> HttpEntity.Strict(contentType, body),
        "known-length streamed" -> HttpEntity.Default(contentType, body.length.toLong, Source(parts)),
        "chunked" -> HttpEntity.Chunked.fromData(contentType, Source(parts)))

      for ((shape, requestEntity) <- entities) withClue(s"$shape: ") {
        Post("/abc", requestEntity) ~> route ~> check {
          status shouldEqual StatusCodes.OK
          responseAs[String] shouldEqual body.utf8String
        }
      }
    }

    "apply if form data is fully consumed into a map" in {
      val route =
        withSizeLimit(64) {
          formFieldMap { _ =>
            completeOk
          }
        }

      Post("/abc", formDataOfSize(32)) ~> route ~> check {
        status shouldEqual StatusCodes.OK
      }

      Post("/abc", formDataOfSize(128)) ~> Route.seal(route) ~> check {
        status shouldEqual StatusCodes.ContentTooLarge
        responseAs[String] shouldEqual
        "The request content was malformed:\n" +
        "EntityStreamSizeException: incoming entity size (134) " +
        "exceeded size limit (64 bytes)! " +
        "This may have been a parser limit (set via `pekko.http.[server|client].parsing.max-content-length`), " +
        "a decoder limit (set via `pekko.http.routing.decode-max-size`), " +
        "or a custom limit set with `withSizeLimit`."
      }
    }

    "properly handle nested directives by applying innermost `withSizeLimit` directive" in {
      val route =
        withSizeLimit(500) {
          withSizeLimit(800) {
            entity(as[String]) { _ =>
              completeOk
            }
          }
        }

      Post("/abc", entityOfSize(800)) ~> route ~> check {
        status shouldEqual StatusCodes.OK
      }

      Post("/abc", entityOfSize(801)) ~> Route.seal(route) ~> check {
        status shouldEqual StatusCodes.ContentTooLarge
        entityAs[String] should include("exceeded size limit")
      }

      val route2 =
        withSizeLimit(500) {
          withSizeLimit(400) {
            entity(as[String]) { _ =>
              completeOk
            }
          }
        }

      Post("/abc", entityOfSize(400)) ~> route2 ~> check {
        status shouldEqual StatusCodes.OK
      }

      Post("/abc", entityOfSize(401)) ~> Route.seal(route2) ~> check {
        status shouldEqual StatusCodes.ContentTooLarge
        entityAs[String] should include("exceeded size limit")
      }
    }
  }

  "the withoutSizeLimit directive" should {
    "let an innermost limit re-enable verification for streamed entities" in {
      val route = Route.seal {
        withSizeLimit(3) {
          withoutSizeLimit {
            withSizeLimit(4) {
              entity(as[String]) { text => complete(text) }
            }
          }
        }
      }

      val contentType = ContentTypes.`text/plain(UTF-8)`
      for (knownLength <- List(true, false)) withClue(s"known length: $knownLength: ") {
        def streamedEntity(text: String): RequestEntity = {
          val bytes = ByteString(text)
          val parts = Source(List(bytes.take(2), bytes.drop(2)))
          if (knownLength) HttpEntity.Default(contentType, bytes.length.toLong, parts)
          else HttpEntity.Chunked.fromData(contentType, parts)
        }

        Post("/", streamedEntity("abcd")) ~> route ~> check {
          status shouldEqual StatusCodes.OK
          responseAs[String] shouldEqual "abcd"
        }
        Post("/", streamedEntity("abcde")) ~> route ~> check {
          status shouldEqual StatusCodes.ContentTooLarge
          responseAs[String] should include("exceeded size limit (4 bytes)")
        }
      }
    }

    "skip request entity size verification" in {
      val route =
        withSizeLimit(500) {
          withoutSizeLimit {
            entity(as[String]) { _ =>
              completeOk
            }
          }
        }

      Post("/abc", entityOfSize(501)) ~> route ~> check {
        status shouldEqual StatusCodes.OK
      }
    }
  }

  implicit class AddStringToIn(acceptLanguageHeaderString: String) {
    def test(body: VarArgsFunction1[String, String] => Unit): Unit =
      s"properly handle `$acceptLanguageHeaderString`" in {
        val Array(name, value) = acceptLanguageHeaderString.split(':')
        val acceptLanguageHeader = HttpHeader.parse(name.trim, value) match {
          case HttpHeader.ParsingResult.Ok(h: `Accept-Language`, Nil) => h
          case result                                                 => fail(result.toString)
        }
        body { availableLangs =>
          val selected = Promise[String]()
          val first = Language(availableLangs.head)
          val more = availableLangs.tail.map(Language(_))
          Get() ~> addHeader(acceptLanguageHeader) ~> {
            selectPreferredLanguage(first, more: _*) { lang =>
              complete(lang.toString)
            }
          } ~> check(selected.complete(Try(responseAs[String])))
          Await.result(selected.future, 1.second.dilated)
        }
      }
  }

  def remoteAddress(ip: String) = RemoteAddress(InetAddress.getByName(ip))

  private def entityOfSize(size: Int) = HttpEntity(ContentTypes.`text/plain(UTF-8)`, "0" * size)

  private def formDataOfSize(size: Int) = FormData(Map("field" -> ("0" * size)))
}
