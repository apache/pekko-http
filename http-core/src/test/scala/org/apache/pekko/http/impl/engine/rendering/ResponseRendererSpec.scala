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

package org.apache.pekko.http.impl.engine.rendering

import com.typesafe.config.{ Config, ConfigFactory }

import scala.concurrent.duration._
import scala.concurrent.Await
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.Matcher
import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.event.{ Logging, NoLogging }
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.HttpEntity._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.model.ws.Message
import pekko.http.scaladsl.settings.ServerSettings
import pekko.http.impl.util._
import pekko.util.ByteString
import pekko.stream.scaladsl._
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.scaladsl.TestSink
import pekko.http.impl.engine.parsing.HttpMessageParser
import pekko.http.impl.engine.rendering.ResponseRenderingContext.CloseRequested
import pekko.http.impl.engine.server.UpgradeToOtherProtocolResponseHeader
import pekko.http.impl.engine.ws.Handshake
import pekko.http.impl.util.Rendering.CrLf
import pekko.testkit._
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import scala.util.control.NoStackTrace
import scala.util.{ Success, Try }

class ResponseRendererSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {
  val testConf: Config = ConfigFactory.parseString("""
    pekko.event-handlers = ["pekko.testkit.TestEventListener"]
    pekko.loglevel = WARNING""")
  implicit val system: ActorSystem = ActorSystem(getClass.getSimpleName, testConf)

  val ServerOnTheMove = StatusCodes.custom(330, "Server on the move")

  "The response preparation logic should properly render" - {
    "a response with no body," - {
      "status reason: reject invalid characters through public factories" in {
        val invalid = (0 to 31).filterNot(_ == 9) ++ Seq(127, 256, 0x1009, 0xD800)
        val factories: Seq[String => StatusCode] = Seq(
          reason => StatusCodes.custom(199, reason),
          reason => StatusCodes.custom(299, reason),
          reason => StatusCodes.custom(399, reason),
          reason => StatusCodes.custom(499, reason),
          reason => StatusCodes.custom(599, reason),
          reason => StatusCodes.custom(700, reason, "", true, true))
        factories.foreach { factory =>
          intercept[IllegalArgumentException](factory(null))
        }
        intercept[IllegalArgumentException] {
          pekko.http.javadsl.model.StatusCodes.custom(299, null, "")
        }
        intercept[IllegalArgumentException] {
          pekko.http.javadsl.model.StatusCodes.custom(299, null, "", true, true)
        }
        invalid.foreach { code =>
          val reason = s"A${code.toChar}B"
          factories.foreach { factory =>
            val error = intercept[IllegalArgumentException](factory(reason))
            (error.getMessage should not).include(reason)
          }
          intercept[IllegalArgumentException] {
            pekko.http.javadsl.model.StatusCodes.custom(299, reason, "")
          }
          intercept[IllegalArgumentException] {
            pekko.http.javadsl.model.StatusCodes.custom(299, reason, "", true, true)
          }
        }
      }

      "status code: reject values that are not three digits through public factories" in {
        val invalid = Seq(Int.MinValue, -100, -1, 0, 1, 99, 1000, 2000, Int.MaxValue)
        invalid.foreach { code =>
          val error = intercept[IllegalArgumentException](StatusCodes.custom(code, "Foo", "", true, true))
          error.getMessage should include(code.toString)
          intercept[IllegalArgumentException] {
            pekko.http.javadsl.model.StatusCodes.custom(code, "Foo", "", true, true)
          }
          intercept[IllegalArgumentException](StatusCodes.custom(code, "Foo"))
          intercept[IllegalArgumentException](pekko.http.javadsl.model.StatusCodes.custom(code, "Foo", ""))
        }
        Seq(100, 199, 600, 700, 999).foreach { code =>
          val status = StatusCodes.custom(code, "Foo", "", true, true)
          status.intValue shouldBe code
          status.value shouldBe s"$code Foo"
        }
      }

      "status reason: preserve all legal reason bytes in the model rendering" in {
        val legal = Seq(9) ++ (32 to 126) ++ (128 to 255)
        legal.foreach { code =>
          val reason = s"A${code.toChar}B"
          val status = StatusCodes.custom(299, reason)
          status.reason shouldBe reason
          val rendering = new ByteArrayRendering(32)
          status.render(rendering)
          rendering.get.toSeq shouldBe Seq[Byte](50, 57, 57, 32, 65, code.toByte, 66)
        }
      }

      "status reason: custom model and renderer preserve legal ASCII reasons" in new TestSetup() {
        Seq("", "A B", "A\tB", "A~B").foreach { reason =>
          HttpResponse(StatusCodes.custom(299, reason)) should renderTo {
            s"""HTTP/1.1 299 $reason
               |Server: pekko-http/1.0.0
               |Date: Thu, 25 Aug 2011 09:10:29 GMT
               |Content-Length: 0
               |
               |"""
          }
        }
      }

      "preserve an application-selected WebSocket subprotocol on upgrade" in new TestSetup() {
        val response = webSocketResponse.addHeader(`Sec-WebSocket-Protocol`(Seq("chat")))
        renderUpgrade(response) shouldEqual
        """HTTP/1.1 101 Switching Protocols
          |Sec-WebSocket-Protocol: chat
          |Upgrade: websocket
          |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
          |Server: pekko-http/1.0.0
          |Date: Thu, 25 Aug 2011 09:10:29 GMT
          |Connection: upgrade
          |
          |""".stripMarginWithNewline("\r\n")
      }

      "preserve an ordinary application response header on WebSocket upgrade" in new TestSetup() {
        val name = "X-Application-Label"
        val value = "route-owned"
        val rendered = renderUpgrade(webSocketResponse.addHeader(RawHeader(name, value)))
        rendered should startWith("HTTP/1.1 101 Switching Protocols\r\n")

        val applicationValues = rendered.linesIterator
          .drop(1)
          .filter(_.takeWhile(_ != ':').equalsIgnoreCase(name))
          .map(_.drop(name.length + 1).trim)
          .toList
        applicationValues shouldEqual List(value)
      }

      "render the generated WebSocket acceptance after response decoration" in new TestSetup() {
        val response = webSocketResponse
          .removeHeader("Sec-WebSocket-Accept")
          .addHeader(`Sec-WebSocket-Protocol`(Seq("chat")))
        renderUpgrade(response) shouldEqual
        """HTTP/1.1 101 Switching Protocols
          |Sec-WebSocket-Protocol: chat
          |Upgrade: websocket
          |Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=
          |Server: pekko-http/1.0.0
          |Date: Thu, 25 Aug 2011 09:10:29 GMT
          |Connection: upgrade
          |
          |""".stripMarginWithNewline("\r\n")
      }

      "render the generated WebSocket acceptance once when the application adds it again" in new TestSetup() {
        val generatedResponse = webSocketResponse
        val accept = generatedResponse.header[`Sec-WebSocket-Accept`].get
        val decorated = generatedResponse.withHeaders(generatedResponse.headers :+ accept)
        decorated.headers.count(_ == accept) shouldEqual 2
        renderUpgrade(decorated) shouldEqual renderUpgrade(generatedResponse)
      }

      "switch a non-WebSocket upgrade without adding WebSocket acceptance" in new TestSetup() {
        val response = HttpResponse(StatusCodes.SwitchingProtocols,
          headers = List(
            Connection("upgrade"),
            Upgrade(Seq(UpgradeProtocol("h2c"))),
            UpgradeToOtherProtocolResponseHeader(Flow[ByteString])))
        val rendered = renderUpgrade(response)
        rendered should include("Upgrade: h2c\r\n")
        rendered should include("Connection: upgrade\r\n")
        (rendered should not).include("Sec-WebSocket-Accept")
      }

      "status 200 and no headers" in new TestSetup() {
        HttpResponse(200) should renderTo {
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Length: 0
            |
            |"""
        }
      }

      "render multiple Set-Cookie fields on separate lines in response order" in new TestSetup() {
        val first = `Set-Cookie`(HttpCookie("theme", "light", expires = Some(DateTime(2030, 1, 1, 12))))
        val second = `Set-Cookie`(HttpCookie("language", "en"))
        HttpResponse(200, List(first, second)) should renderTo {
          """HTTP/1.1 200 OK
            |Set-Cookie: theme=light; Expires=Tue, 01 Jan 2030 12:00:00 GMT
            |Set-Cookie: language=en
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Length: 0
            |
            |"""
        }
      }

      "a typed Accept-Encoding header in a successful response" in new TestSetup() {
        val acceptEncoding = pekko.http.javadsl.model.headers.AcceptEncoding.create(HttpEncodings.gzip)
        HttpResponse(200, List(acceptEncoding)) should renderTo {
          """HTTP/1.1 200 OK
            |Accept-Encoding: gzip
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Length: 0
            |
            |"""
        }
      }

      "a custom Date header" in new TestSetup() {
        HttpResponse(200, List(Date(DateTime(2011, 8, 26, 10, 11, 59)))) should renderTo {
          """HTTP/1.1 200 OK
            |Date: Fri, 26 Aug 2011 10:11:59 GMT
            |Server: pekko-http/1.0.0
            |Content-Length: 0
            |
            |"""
        }
      }

      "render an explicit typed Accept on a successful response" in new TestSetup(None) {
        val json = MediaRange(MediaTypes.`application/json`)
        val wildcard = MediaRange.custom("text", Map("level" -> "1"), qValue = 0.5f)
        val preferred = pekko.http.javadsl.model.headers.Accept.create(json, wildcard)
        HttpResponse(StatusCodes.OK, headers = List(preferred)) should renderTo {
          """HTTP/1.1 200 OK
            |Accept: application/json, text/*; level=1;q=0.5
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Length: 0
            |
            |"""
        }
      }

      "status 204 and a few headers (does not add content-length)" in new TestSetup() {
        HttpResponse(204, List(RawHeader("X-Fancy", "of course"), Age(0))) should renderTo {
          """HTTP/1.1 204 No Content
            |X-Fancy: of course
            |Age: 0
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |"""
        }
      }

      "omit modeled transfer coding from a 204 response" in new TestSetup() {
        val transferCoding = `Transfer-Encoding`(TransferEncodings.gzip)
        HttpResponse(StatusCodes.NoContent, List(transferCoding, Age(0))) should renderTo {
          """HTTP/1.1 204 No Content
            |Age: 0
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |"""
        }
      }

      "keep a 204 response to HEAD with a known-empty chunked entity free of framing headers" in new TestSetup() {
        val entity = HttpEntity.Chunked(ContentTypes.NoContentType, Source.empty)
        entity.isKnownEmpty shouldBe true

        ResponseRenderingContext(response = HttpResponse(StatusCodes.NoContent, entity = entity),
          requestMethod = HttpMethods.HEAD) should
        renderTo("""HTTP/1.1 204 No Content
                   |Server: pekko-http/1.0.0
                   |Date: Thu, 25 Aug 2011 09:10:29 GMT
                   |
                   |""", close = false)
      }

      "omit modeled transfer coding from a 1xx response" in new TestSetup() {
        val transferCoding = `Transfer-Encoding`(TransferEncodings.gzip)
        HttpResponse(StatusCodes.EarlyHints, List(transferCoding, Age(0))) should renderTo {
          """HTTP/1.1 103 Early Hints
            |Age: 0
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |"""
        }
      }

      "keep a 1xx response to HEAD with a known-empty chunked entity free of framing headers" in new TestSetup() {
        val entity = HttpEntity.Chunked(ContentTypes.NoContentType, Source.empty)
        entity.isKnownEmpty shouldBe true

        ResponseRenderingContext(response = HttpResponse(StatusCodes.EarlyHints, entity = entity),
          requestMethod = HttpMethods.HEAD) should
        renderTo("""HTTP/1.1 103 Early Hints
                   |Server: pekko-http/1.0.0
                   |Date: Thu, 25 Aug 2011 09:10:29 GMT
                   |
                   |""", close = false)
      }

      "status 205 and a few headers (adds content-length)" in new TestSetup() {
        HttpResponse(205, List(RawHeader("X-Fancy", "of course"), Age(0))) should renderTo {
          """HTTP/1.1 205 Reset Content
            |X-Fancy: of course
            |Age: 0
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Length: 0
            |
            |"""
        }
      }

      "status 304 and a few headers (does not add content-length)" in new TestSetup() {
        val cacheControl = `Cache-Control`(CacheDirectives.`max-age`(120))
        val expires = Expires(DateTime(2011, 8, 25, 9, 12, 29))
        val vary = RawHeader("Vary", "Accept-Encoding")
        val location = `Content-Location`(Uri("variants/document"))
        val headers =
          List(RawHeader("X-Fancy", "of course"), Age(0), ETag("document"), vary, location, cacheControl, expires)
        HttpResponse(304, headers) should renderTo {
          """HTTP/1.1 304 Not Modified
            |X-Fancy: of course
            |Age: 0
            |ETag: "document"
            |Vary: Accept-Encoding
            |Content-Location: variants/document
            |Cache-Control: max-age=120
            |Expires: Thu, 25 Aug 2011 09:12:29 GMT
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |"""
        }
      }
      "a custom status code and no headers" in new TestSetup() {
        HttpResponse(ServerOnTheMove) should renderTo {
          """HTTP/1.1 330 Server on the move
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Length: 0
            |
            |"""
        }
      }
      "a custom status code and no headers and different dates" in new TestSetup() {
        val initial = DateTime(2011, 8, 25, 9, 10, 0).clicks
        var extraMillis = 0L
        (0 until 10000 by 500).foreach { millis =>
          extraMillis = millis
          HttpResponse(200) should renderTo {
            s"""HTTP/1.1 200 OK
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:0${extraMillis / 1000 % 60} GMT
              |Content-Length: 0
              |
              |"""
          }
        }

        override def currentTimeMillis() = initial + extraMillis
      }

      "omit Content-Length from a 204 response to a custom method" in new TestSetup() {
        val method = HttpMethod.custom("BOLT")

        ResponseRenderingContext(HttpResponse(StatusCodes.OK), requestMethod = method) should renderTo(
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Length: 0
            |
            |""", close = false)

        ResponseRenderingContext(HttpResponse(StatusCodes.NoContent), requestMethod = method) should renderTo(
          """HTTP/1.1 204 No Content
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |""", close = false)
      }

      "close after a 205 response to a custom method that allows no Content-Length for it" in new TestSetup() {
        // the deprecated overload allows Content-Length only for a status code that allows an entity
        val legacy = HttpMethod.custom("BOLT", safe = false, idempotent = false, RequestEntityAcceptance.Expected)
        val unsized = HttpMethod.custom("BOLT", safe = false, idempotent = false, RequestEntityAcceptance.Expected,
          contentLengthAllowed = false)

        for (method <- List(legacy, unsized)) {
          ResponseRenderingContext(HttpResponse(StatusCodes.ResetContent), requestMethod = method) should renderTo(
            """HTTP/1.1 205 Reset Content
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Connection: close
              |
              |""", close = true)

          // these end with their header section
          for (status <- List(StatusCodes.NoContent, StatusCodes.NotModified))
            ResponseRenderingContext(HttpResponse(status), requestMethod = method) should renderTo(
              s"""HTTP/1.1 ${status.value}
                 |Server: pekko-http/1.0.0
                 |Date: Thu, 25 Aug 2011 09:10:29 GMT
                 |
                 |""", close = false)
        }

        ResponseRenderingContext(HttpResponse(StatusCodes.OK), requestMethod = legacy) should renderTo(
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Length: 0
            |
            |""", close = false)
      }

      "omit Content-Length from 1xx and 304 responses to a custom method" in new TestSetup() {
        val method = HttpMethod.custom("BOLT")

        ResponseRenderingContext(HttpResponse(StatusCodes.EarlyHints), requestMethod = method) should renderTo(
          """HTTP/1.1 103 Early Hints
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |""", close = false)

        ResponseRenderingContext(HttpResponse(StatusCodes.NotModified), requestMethod = method) should renderTo(
          """HTTP/1.1 304 Not Modified
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |""", close = false)

        // a status code that has content keeps its length
        ResponseRenderingContext(HttpResponse(StatusCodes.NotFound), requestMethod = method) should renderTo(
          """HTTP/1.1 404 Not Found
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Length: 0
            |
            |""", close = false)
      }

      "omit Content-Length from 1xx and 304 responses to CONNECT" in new TestSetup() {
        ResponseRenderingContext(HttpResponse(StatusCodes.EarlyHints), requestMethod = HttpMethods.CONNECT) should
        renderTo(
          """HTTP/1.1 103 Early Hints
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |""", close = false)

        ResponseRenderingContext(HttpResponse(StatusCodes.NotModified), requestMethod = HttpMethods.CONNECT) should
        renderTo(
          """HTTP/1.1 304 Not Modified
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |""", close = false)

        // a failed CONNECT is an ordinary response and keeps its length
        ResponseRenderingContext(HttpResponse(StatusCodes.Forbidden), requestMethod = HttpMethods.CONNECT) should
        renderTo(
          """HTTP/1.1 403 Forbidden
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Length: 0
            |
            |""", close = false)
      }

      "keep a declared Content-Length on a 304 response to HEAD" in new TestSetup() {
        // only a custom status code can give a 304 an entity that declares the length of the representation
        val notModified = StatusCodes.custom(304, "Not Modified", "", isSuccess = false, allowsEntity = true)

        ResponseRenderingContext(
          HttpResponse(notModified, entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, "abc")),
          requestMethod = HttpMethods.HEAD) should renderTo(
          """HTTP/1.1 304 Not Modified
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Type: text/plain; charset=UTF-8
            |Content-Length: 3
            |
            |""", close = false)
      }

      "no Content-Length on CONNECT method" in new TestSetup() {
        ResponseRenderingContext(
          requestMethod = HttpMethods.CONNECT,
          response = HttpResponse(headers = List(Age(30), Connection("Keep-Alive")))) should renderTo(
          """HTTP/1.1 200 OK
              |Age: 30
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |
              |""", close = false)
      }

      "to a transparent HEAD request (Strict response entity)" in new TestSetup() {
        ResponseRenderingContext(
          requestMethod = HttpMethods.HEAD,
          response = HttpResponse(
            headers = List(Age(30), Connection("Keep-Alive")),
            entity = "Small f*ck up overhere!")) should renderTo(
          """HTTP/1.1 200 OK
              |Age: 30
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Content-Type: text/plain; charset=UTF-8
              |Content-Length: 23
              |
              |""", close = false)
      }

      "to a transparent HEAD request (empty Strict response entity)" in new TestSetup() {
        ResponseRenderingContext(
          requestMethod = HttpMethods.HEAD,
          response = HttpResponse(
            headers = List(Age(30), Connection("Keep-Alive")),
            entity = HttpEntity.Empty)) should renderTo(
          """HTTP/1.1 200 OK
              |Age: 30
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |
              |""", close = false)
      }

      "to a transparent HEAD request (CloseDelimited response entity)" in new TestSetup() {
        ResponseRenderingContext(
          requestMethod = HttpMethods.HEAD,
          response = HttpResponse(
            headers = List(Age(30), Connection("Keep-Alive")),
            entity = HttpEntity.CloseDelimited(
              ContentTypes.`text/plain(UTF-8)`,
              Source.single(ByteString("Foo"))))) should renderTo(
          """HTTP/1.1 200 OK
              |Age: 30
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Content-Type: text/plain; charset=UTF-8
              |
              |""", close = false)
      }

      "to a transparent HEAD request (Chunked response entity)" in new TestSetup() {
        ResponseRenderingContext(
          requestMethod = HttpMethods.HEAD,
          response = HttpResponse(
            headers = List(Age(30), Connection("Keep-Alive")),
            entity = HttpEntity.Chunked(
              ContentTypes.`text/plain(UTF-8)`,
              Source.single(HttpEntity.Chunk(ByteString("Foo")))))) should renderTo(
          """HTTP/1.1 200 OK
              |Age: 30
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Transfer-Encoding: chunked
              |Content-Type: text/plain; charset=UTF-8
              |
              |""", close = false)
      }

      "to a HEAD request setting a custom Content-Type and Content-Length (default response entity)" in
      new TestSetup() {
        ResponseRenderingContext(
          requestMethod = HttpMethods.HEAD,
          response = HttpResponse(
            headers = List(Age(30)),
            entity = HttpEntity.Default(ContentTypes.`text/plain(UTF-8)`, 100, Source.empty))) should renderTo(
          """HTTP/1.1 200 OK
              |Age: 30
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Content-Type: text/plain; charset=UTF-8
              |Content-Length: 100
              |
              |""", close = false)
      }
    }

    "a response with a Strict body," - {
      "status 201 with Location and Content-Location for the created representation" in new TestSetup(None) {
        val resource = Uri("/reports/42")
        val response = HttpResponse(
          StatusCodes.Created,
          headers = List(Location(resource), `Content-Location`(resource)),
          entity = "Report ready")
        ResponseRenderingContext(response, requestMethod = HttpMethods.POST) should renderTo(
          """HTTP/1.1 201 Created
            |Location: /reports/42
            |Content-Location: /reports/42
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Type: text/plain; charset=UTF-8
            |Content-Length: 12
            |
            |Report ready""", close = false)
      }

      "status 400 and a few headers" in new TestSetup() {
        HttpResponse(400, List(Age(30), Connection("Keep-Alive")), "Small f*ck up overhere!") should renderTo {
          """HTTP/1.1 400 Bad Request
            |Age: 30
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Type: text/plain; charset=UTF-8
            |Content-Length: 23
            |
            |Small f*ck up overhere!"""
        }
      }

      "status 400, a few headers and a body with an explicitly suppressed Content Type header" in new TestSetup() {
        HttpResponse(400, List(Age(30), Connection("Keep-Alive")),
          HttpEntity(ContentTypes.NoContentType, ByteString("Small f*ck up overhere!"))) should renderTo {
          """HTTP/1.1 400 Bad Request
              |Age: 30
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Content-Length: 23
              |
              |Small f*ck up overhere!"""
        }
      }

      "leave out a Content-Type with characters that are illegal in a header (parsed parameter)" in new TestSetup() {
        val Right(contentType) = ContentType.parse("text/x-foo; a=\"b\u010d\u010aSet-Cookie: injected=1\"")
        HttpResponse(entity = HttpEntity(contentType, ByteString("hi"))) should renderTo {
          """HTTP/1.1 200 OK
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Content-Length: 2
              |
              |hi"""
        }
      }

      "leave out a Content-Type with characters that are illegal in a header (custom media type)" in new TestSetup() {
        val mediaType =
          MediaType.customBinary("application", "x-foo", MediaType.NotCompressible,
            params = Map("a" -> "b\r\nSet-Cookie: injected=1"))
        HttpResponse(entity = HttpEntity(ContentType(mediaType), ByteString("hi"))) should renderTo {
          """HTTP/1.1 200 OK
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Content-Length: 2
              |
              |hi"""
        }
      }

      "keep a Content-Type with an ordinary quoted parameter" in new TestSetup() {
        val Right(contentType) = ContentType.parse("text/x-foo; a=\"b c\"")
        HttpResponse(entity = HttpEntity(contentType, ByteString("hi"))) should renderTo {
          """HTTP/1.1 200 OK
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Content-Type: text/x-foo; a="b c"
              |Content-Length: 2
              |
              |hi"""
        }
      }

      "status 200 and a custom Transfer-Encoding header (chunked instead of Content-Length)" in new TestSetup() {
        HttpResponse(
          headers = List(`Transfer-Encoding`(TransferEncodings.Extension("fancy"))),
          entity = "All good") should renderTo {
          """HTTP/1.1 200 OK
              |Transfer-Encoding: fancy, chunked
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Content-Type: text/plain; charset=UTF-8
              |
              |8
              |All good
              |0
              |
              |"""
        }
      }

      "status 200 to a custom method that allows no Content-Length (delimited by closing)" in new TestSetup() {
        val unsized = HttpMethod.custom("BOLT", safe = false, idempotent = false, RequestEntityAcceptance.Expected,
          contentLengthAllowed = false)

        ResponseRenderingContext(HttpResponse(entity = "hello"), requestMethod = unsized) should renderTo(
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Connection: close
            |Content-Type: text/plain; charset=UTF-8
            |
            |hello""", close = true)

        // an application cannot keep the connection open either
        ResponseRenderingContext(HttpResponse(headers = List(Connection("Keep-Alive")), entity = "hello"),
          requestMethod = unsized) should renderTo(
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Connection: close
            |Content-Type: text/plain; charset=UTF-8
            |
            |hello""", close = true)
      }

      "status 200, a custom Transfer-Encoding header and no content" in new TestSetup() {
        HttpResponse(headers = List(`Transfer-Encoding`(TransferEncodings.Extension("fancy")))) should renderTo {
          """HTTP/1.1 200 OK
              |Transfer-Encoding: fancy, chunked
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |
              |0
              |
              |"""
        }
      }

      "a custom Transfer-Encoding header to a HEAD request (no Content-Length next to it)" in new TestSetup() {
        ResponseRenderingContext(
          requestMethod = HttpMethods.HEAD,
          response = HttpResponse(
            headers = List(`Transfer-Encoding`(TransferEncodings.Extension("fancy"))),
            entity = "All good")) should renderTo(
          """HTTP/1.1 200 OK
              |Transfer-Encoding: fancy, chunked
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Content-Type: text/plain; charset=UTF-8
              |
              |""", close = false)
      }

      "a custom Transfer-Encoding header on a 304, which ends with its header section" in new TestSetup() {
        val transferCoding = `Transfer-Encoding`(TransferEncodings.gzip)
        HttpResponse(StatusCodes.NotModified, List(transferCoding)) should renderTo {
          """HTTP/1.1 304 Not Modified
              |Transfer-Encoding: gzip
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |
              |"""
        }

        // a custom method can allow Content-Length for every status code
        ResponseRenderingContext(HttpResponse(StatusCodes.NotModified, List(transferCoding)),
          requestMethod = HttpMethod.custom("BOLT")) should renderTo(
          """HTTP/1.1 304 Not Modified
              |Transfer-Encoding: gzip
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |
              |""", close = false)
      }

      "a custom Transfer-Encoding header to a custom method that allows no Content-Length" in new TestSetup() {
        val unsized = HttpMethod.custom("BOLT", safe = false, idempotent = false, RequestEntityAcceptance.Expected,
          contentLengthAllowed = false)
        val fancy = `Transfer-Encoding`(TransferEncodings.Extension("fancy"))

        // the chunks delimit the body (RFC 9112 section 6.3), so the connection does not have to be closed
        ResponseRenderingContext(HttpResponse(headers = List(fancy), entity = "hello"),
          requestMethod = unsized) should renderTo(
          """HTTP/1.1 200 OK
            |Transfer-Encoding: fancy, chunked
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Type: text/plain; charset=UTF-8
            |
            |5
            |hello
            |0
            |
            |""", close = false)

        ResponseRenderingContext(HttpResponse(StatusCodes.ResetContent, List(fancy)),
          requestMethod = unsized) should renderTo(
          """HTTP/1.1 205 Reset Content
            |Transfer-Encoding: fancy, chunked
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |0
            |
            |""", close = false)

        // an HTTP/1.0 client knows no chunks: the body still ends with the connection
        ResponseRenderingContext(HttpResponse(headers = List(fancy), entity = "hello"),
          requestMethod = unsized, requestProtocol = HttpProtocols.`HTTP/1.0`) should renderTo(
          """HTTP/1.1 200 OK
            |Transfer-Encoding: fancy
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Connection: close
            |Content-Type: text/plain; charset=UTF-8
            |
            |hello""", close = true)

        // these end with their header section: no chunk and no close
        ResponseRenderingContext(HttpResponse(headers = List(fancy), entity = "hello"),
          requestMethod = HttpMethods.HEAD) should renderTo(
          """HTTP/1.1 200 OK
            |Transfer-Encoding: fancy, chunked
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Type: text/plain; charset=UTF-8
            |
            |""", close = false)

        ResponseRenderingContext(HttpResponse(headers = List(fancy)),
          requestMethod = HttpMethods.CONNECT) should renderTo(
          """HTTP/1.1 200 OK
            |Transfer-Encoding: fancy
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |""", close = false)

        ResponseRenderingContext(HttpResponse(StatusCodes.NotModified, List(fancy)),
          requestMethod = unsized) should renderTo(
          """HTTP/1.1 304 Not Modified
            |Transfer-Encoding: fancy
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |""", close = false)

        // a 1xx or 204 response has no transfer coding at all
        for (status <- List(StatusCodes.EarlyHints, StatusCodes.NoContent))
          ResponseRenderingContext(HttpResponse(status, List(fancy)), requestMethod = unsized) should renderTo(
            s"""HTTP/1.1 ${status.value}
               |Server: pekko-http/1.0.0
               |Date: Thu, 25 Aug 2011 09:10:29 GMT
               |
               |""", close = false)
      }
    }
    "a response with a Default (streamed with explicit content-length body," - {
      "status 400 and a few headers" in new TestSetup() {
        HttpResponse(400, List(Age(30), Connection("Keep-Alive")),
          entity =
            Default(ContentTypes.`text/plain(UTF-8)`, 23,
              source(ByteString("Small f*ck up overhere!")))) should renderTo {
          """HTTP/1.1 400 Bad Request
              |Age: 30
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Content-Type: text/plain; charset=UTF-8
              |Content-Length: 23
              |
              |Small f*ck up overhere!"""
        }
      }
      "status 200 and a custom Transfer-Encoding header (chunked instead of Content-Length)" in new TestSetup() {
        HttpResponse(
          headers = List(`Transfer-Encoding`(TransferEncodings.gzip)),
          entity = Default(ContentTypes.`text/plain(UTF-8)`, 23,
            source(ByteString("Small f*ck up"),
              ByteString(" overhere!")))) should renderTo {
          """HTTP/1.1 200 OK
              |Transfer-Encoding: gzip, chunked
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Content-Type: text/plain; charset=UTF-8
              |
              |d
              |Small f*ck up
              |a
              | overhere!
              |0
              |
              |"""
        }
      }

      "one chunk and incorrect (too large) Content-Length" in new TestSetup() {
        (the[RuntimeException] thrownBy {
          HttpResponse(200,
            entity = Default(ContentTypes.`application/json`, 10,
              source(ByteString("body123")))) should renderTo("")
        } should have).message(
          "HTTP message had declared Content-Length 10 but entity data stream amounts to 3 bytes less")
      }

      "one chunk and incorrect (too small) Content-Length" in new TestSetup() {
        (the[RuntimeException] thrownBy {
          HttpResponse(200,
            entity = Default(ContentTypes.`application/json`, 5,
              source(ByteString("body123")))) should renderTo("")
        } should have).message(
          "HTTP message had declared Content-Length 5 but entity data stream amounts to more bytes")
      }

      "status 200 to a custom method that allows no Content-Length (delimited by closing)" in new TestSetup() {
        val unsized = HttpMethod.custom("BOLT", safe = false, idempotent = false, RequestEntityAcceptance.Expected,
          contentLengthAllowed = false)

        ResponseRenderingContext(
          HttpResponse(entity = Default(ContentTypes.`text/plain(UTF-8)`, 5, source(ByteString("hello")))),
          requestMethod = unsized) should renderTo(
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Connection: close
            |Content-Type: text/plain; charset=UTF-8
            |
            |hello""", close = true)
      }

    }
    "a streamed response with bytes after an ordinary empty element" - {
      val bytes = source(ByteString("abc"), ByteString.empty, ByteString("defg"))

      "render all bytes and keep the connection open when the length is known" in new TestSetup() {
        ResponseRenderingContext(
          HttpResponse(200,
            entity = Default(ContentTypes.`text/plain(UTF-8)`, 7, bytes))) should renderTo(
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Type: text/plain; charset=UTF-8
            |Content-Length: 7
            |
            |abcdefg""", close = false)
      }

      "render all bytes and request connection close when the entity is close-delimited" in new TestSetup() {
        ResponseRenderingContext(
          HttpResponse(200,
            entity = CloseDelimited(ContentTypes.`text/plain(UTF-8)`, bytes))) should renderTo(
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Connection: close
            |Content-Type: text/plain; charset=UTF-8
            |
            |abcdefg""", close = true)
      }
    }
    "a response with a CloseDelimited body" - {
      "without data" in new TestSetup() {
        ResponseRenderingContext(
          HttpResponse(200,
            entity = CloseDelimited(
              ContentTypes.`application/json`,
              source(ByteString.empty)))) should renderTo(
          """HTTP/1.1 200 OK
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Connection: close
              |Content-Type: application/json
              |
              |""", close = true)
      }
      "consisting of two parts" in new TestSetup() {
        ResponseRenderingContext(
          HttpResponse(200,
            entity = CloseDelimited(
              ContentTypes.`application/json`,
              source(ByteString("abc"), ByteString("defg"))))) should renderTo(
          """HTTP/1.1 200 OK
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Connection: close
              |Content-Type: application/json
              |
              |abcdefg""", close = true)
      }
    }

    "a chunked response" - {
      "with empty entity" in new TestSetup() {
        HttpResponse(200, List(Age(30)),
          Chunked(ContentTypes.NoContentType, Source.empty)) should renderTo {
          """HTTP/1.1 200 OK
              |Age: 30
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |
              |"""
        }
      }

      "with empty entity but non-default Content-Type" in new TestSetup() {
        HttpResponse(200, List(Age(30)),
          Chunked(ContentTypes.`application/json`, Source.empty)) should renderTo {
          """HTTP/1.1 200 OK
              |Age: 30
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Content-Type: application/json
              |
              |"""
        }
      }

      "with one chunk and no explicit LastChunk" in new TestSetup() {
        HttpResponse(entity = Chunked(
          ContentTypes.`text/plain(UTF-8)`,
          source("Yahoooo"))) should renderTo {
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Transfer-Encoding: chunked
            |Content-Type: text/plain; charset=UTF-8
            |
            |7
            |Yahoooo
            |0
            |
            |"""
        }
      }

      "with a fragmented ByteString in one data chunk" in new TestSetup() {
        val payload = ByteString("first-part") ++ ByteString("+second-part")
        HttpResponse(entity = Chunked(ContentTypes.`application/octet-stream`, source(Chunk(payload)))) should
        renderTo {
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Transfer-Encoding: chunked
            |Content-Type: application/octet-stream
            |
            |16
            |first-part+second-part
            |0
            |
            |"""
        }
      }

      "with one chunk and an explicit LastChunk" in new TestSetup() {
        HttpResponse(entity = Chunked(
          ContentTypes.`text/plain(UTF-8)`,
          source(
            Chunk(ByteString("body123"), """key=value;another="tl;dr""""),
            LastChunk("foo=bar", List(Age(30), RawHeader("Cache-Control", "public")))))) should renderTo {
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Transfer-Encoding: chunked
            |Content-Type: text/plain; charset=UTF-8
            |
            |7;key=value;another="tl;dr"
            |body123
            |0;foo=bar
            |Age: 30
            |Cache-Control: public
            |
            |"""
        }
      }

      "dropping a chunk trailer header whose value would inject CRLF into the response" in new TestSetup() {
        // the trailer carries an attacker-controlled RawHeader value containing CRLF; it must be discarded rather
        // than split the response, exactly as a header in the main header block is
        HttpResponse(entity = Chunked(
          ContentTypes.`text/plain(UTF-8)`,
          source(
            Chunk(ByteString("body123")),
            LastChunk("", List(RawHeader("X-Trace", "ok\r\nSet-Cookie: injected=1"), Age(30)))))) should renderTo {
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Transfer-Encoding: chunked
            |Content-Type: text/plain; charset=UTF-8
            |
            |7
            |body123
            |0
            |Age: 30
            |
            |"""
        }
      }

      "dropping chunk trailer fields that are not allowed in a trailer section" in new TestSetup() {
        // RFC 9110 section 6.5.1: a sender must not generate trailer fields for message framing, routing or the
        // content format
        HttpResponse(entity = Chunked(
          ContentTypes.`text/plain(UTF-8)`,
          source(
            Chunk(ByteString("body123")),
            LastChunk("",
              List(
                RawHeader("X-Trace", "ok"),
                RawHeader("Content-Length", "7"),
                `Content-Length`(7),
                RawHeader("transfer-encoding", "chunked"),
                `Transfer-Encoding`(TransferEncodings.chunked),
                RawHeader("Host", "example.com"),
                Connection("close"),
                RawHeader("Keep-Alive", "timeout=5"),
                RawHeader("Proxy-Connection", "keep-alive"),
                RawHeader("TE", "trailers"),
                RawHeader("Upgrade", "websocket"),
                headers.Trailer(Seq("X-Trace")),
                RawHeader("Content-Type", "text/html"),
                `Content-Encoding`(HttpEncodings.gzip),
                RawHeader("Content-Range", "bytes 0-6/7"),
                Age(30)))))) should renderTo {
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Transfer-Encoding: chunked
            |Content-Type: text/plain; charset=UTF-8
            |
            |7
            |body123
            |0
            |X-Trace: ok
            |Age: 30
            |
            |"""
        }
      }

      "dropping a chunk extension whose value would inject CRLF into the chunk framing" in new TestSetup() {
        // the chunk extension is rendered raw into the chunk-size line; a CRLF in it must not corrupt the framing
        HttpResponse(entity = Chunked(
          ContentTypes.`text/plain(UTF-8)`,
          source(
            Chunk(ByteString("body123"), "ok\r\nSet-Cookie: injected=1"),
            LastChunk))) should renderTo {
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Transfer-Encoding: chunked
            |Content-Type: text/plain; charset=UTF-8
            |
            |7
            |body123
            |0
            |
            |"""
        }
      }

      "dropping a chunk extension whose value contains NUL" in new TestSetup() {
        // NUL is as illegal in the chunk-size line as CR/LF, consistent with how trailers and headers are rendered
        HttpResponse(entity = Chunked(
          ContentTypes.`text/plain(UTF-8)`,
          source(
            Chunk(ByteString("body123"), "ok\u0000bad"),
            LastChunk))) should renderTo {
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Transfer-Encoding: chunked
            |Content-Type: text/plain; charset=UTF-8
            |
            |7
            |body123
            |0
            |
            |"""
        }
      }

      "dropping a chunk extension with a control character, DEL, or a character whose low byte is illegal" in
      new TestSetup() {
        Seq("ok\u0001bad", "ok\u007fbad", "ok\u010d\u010aSet-Cookie: injected=1").foreach { extension =>
          HttpResponse(entity = Chunked(
            ContentTypes.`text/plain(UTF-8)`,
            source(
              Chunk(ByteString("body123"), extension),
              LastChunk))) should renderTo {
            """HTTP/1.1 200 OK
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Transfer-Encoding: chunked
              |Content-Type: text/plain; charset=UTF-8
              |
              |7
              |body123
              |0
              |
              |"""
          }
        }
      }

      "dropping a chunk extension that does not match the chunk-ext grammar" in new TestSetup() {
        Seq(
          "a b=c", // whitespace inside a name
          "a=b c", // whitespace inside a token value
          "=b", // no name
          "a=", // no value after the `=`
          "a;", // no name after the `;`
          "a=\"b", // unclosed quoted string
          "a=\"b\\", // unfinished quoted pair
          "a=\"b\"c", // text after a quoted string
          "a,b", // a delimiter in a name
          "a=b,c", // a delimiter in a token value
          "na\u00efve", // a non-ASCII character outside of a quoted string
          "a=\"x\u010dy\"" // a character that renders as CR, inside of a quoted string
        ).foreach { extension =>
          withClue(s"extension [$extension]: ") {
            HttpResponse(entity = Chunked(
              ContentTypes.`text/plain(UTF-8)`,
              source(
                Chunk(ByteString("body123"), extension),
                LastChunk(extension)))) should renderTo {
              """HTTP/1.1 200 OK
                |Server: pekko-http/1.0.0
                |Date: Thu, 25 Aug 2011 09:10:29 GMT
                |Transfer-Encoding: chunked
                |Content-Type: text/plain; charset=UTF-8
                |
                |7
                |body123
                |0
                |
                |"""
            }
          }
        }
      }

      "logging one escaped warning per message for the chunk extensions that are left out" in new TestSetup() {
        val warnings = TestProbe()
        system.eventStream.subscribe(warnings.ref, classOf[Logging.Warning])
        def render(chunks: ChunkStreamPart*) =
          Await.result(
            Source(chunks.toList).via(RenderSupport.ChunkTransformer.flow).runFold(ByteString.empty)(_ ++ _),
            awaitAtMost).utf8String

        render(Chunk(ByteString("a"), "x=1"), Chunk(ByteString("b"), "ok\r\nfake: line"), Chunk(ByteString("c"), "a b"),
          LastChunk) shouldEqual "1;x=1\r\na\r\n1\r\nb\r\n1\r\nc\r\n0\r\n\r\n"
        warnings.expectMsgType[Logging.Warning].message.toString should startWith(
          "Chunk extension 'ok\\r\\nfake: line' is not sent")
        warnings.expectNoMessage(100.millis)

        // the next message gets a warning of its own
        render(Chunk(ByteString("a"), "a b"), LastChunk("c d")) shouldEqual "1\r\na\r\n0\r\n\r\n"
        warnings.expectMsgType[Logging.Warning].message.toString should startWith("Chunk extension 'a b' is not sent")
        warnings.expectNoMessage(100.millis)
        system.eventStream.unsubscribe(warnings.ref)
      }

      "keeping chunk extensions that match the chunk-ext grammar" in new TestSetup() {
        Seq(
          "a",
          "a=b",
          "a=b;c;d=\"e f\"",
          " a = b ; c = \"d\" ", // optional whitespace around the separators
          "a=\"x\\\"y\\\\\"" // quoted pairs
        ).foreach { extension =>
          withClue(s"extension [$extension]: ") {
            HttpResponse(entity = Chunked(
              ContentTypes.`text/plain(UTF-8)`,
              source(
                Chunk(ByteString("body123"), extension),
                LastChunk))) should renderTo {
              s"""HTTP/1.1 200 OK
                 |Server: pekko-http/1.0.0
                 |Date: Thu, 25 Aug 2011 09:10:29 GMT
                 |Transfer-Encoding: chunked
                 |Content-Type: text/plain; charset=UTF-8
                 |
                 |7;$extension
                 |body123
                 |0
                 |
                 |"""
            }
          }
        }
        // obs-text is allowed in a quoted string (this spec decodes the output as UTF-8, so it is checked directly)
        HttpMessageParser.isLegalChunkExtension("a=\"caf\u00e9\"") shouldBe true
      }

      "with one chunk and and extra LastChunks at the end (which should be ignored)" in new TestSetup() {
        HttpResponse(entity = Chunked(
          ContentTypes.`text/plain(UTF-8)`,
          source(
            Chunk(ByteString("body123"), """key=value;another="tl;dr""""),
            LastChunk("foo=bar", List(Age(30), RawHeader("Cache-Control", "public"))), LastChunk))) should renderTo {
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Transfer-Encoding: chunked
            |Content-Type: text/plain; charset=UTF-8
            |
            |7;key=value;another="tl;dr"
            |body123
            |0;foo=bar
            |Age: 30
            |Cache-Control: public
            |
            |"""
        }
      }

      "with a custom Transfer-Encoding header" in new TestSetup() {
        HttpResponse(
          headers = List(`Transfer-Encoding`(TransferEncodings.Extension("fancy"))),
          entity = Chunked(ContentTypes.`text/plain(UTF-8)`, source("Yahoooo"))) should renderTo {
          """HTTP/1.1 200 OK
              |Transfer-Encoding: fancy, chunked
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Content-Type: text/plain; charset=UTF-8
              |
              |7
              |Yahoooo
              |0
              |
              |"""
        }
      }

      "with a known-empty entity and a custom Transfer-Encoding header (the last chunk alone)" in new TestSetup() {
        val fancy = `Transfer-Encoding`(TransferEncodings.Extension("fancy"))
        val entity = Chunked(ContentTypes.NoContentType, Source.empty)
        entity.isKnownEmpty shouldBe true

        // a transfer coding needs chunked as the final one, or the response ends with the connection
        ResponseRenderingContext(HttpResponse(headers = List(fancy), entity = entity)) should renderTo(
          """HTTP/1.1 200 OK
            |Transfer-Encoding: fancy, chunked
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |0
            |
            |""", close = false)

        ResponseRenderingContext(HttpResponse(headers = List(fancy), entity = entity),
          requestMethod = HttpMethods.HEAD) should renderTo(
          """HTTP/1.1 200 OK
            |Transfer-Encoding: fancy, chunked
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |""", close = false)

        ResponseRenderingContext(HttpResponse(StatusCodes.NotModified, List(fancy), entity)) should renderTo(
          """HTTP/1.1 304 Not Modified
            |Transfer-Encoding: fancy
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |""", close = false)

        // without the header nothing changes
        ResponseRenderingContext(HttpResponse(entity = entity)) should renderTo(
          """HTTP/1.1 200 OK
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |""", close = false)
      }

      "with several Transfer-Encoding headers (one field, with chunked once as the final coding)" in new TestSetup() {
        val fancy = `Transfer-Encoding`(TransferEncodings.Extension("fancy"))
        val gzipChunked = `Transfer-Encoding`(TransferEncodings.gzip, TransferEncodings.chunked)
        val onlyChunked = `Transfer-Encoding`(TransferEncodings.chunked)
        val other = RawHeader("X-Fancy", "of course")

        for {
          (headers, expected) <- List(
            List(fancy, other, gzipChunked) -> "fancy, gzip, chunked",
            List(gzipChunked, other, fancy) -> "gzip, fancy, chunked",
            List(onlyChunked, fancy, onlyChunked, other) -> "fancy, chunked")
          entity <- List[ResponseEntity](Chunked(ContentTypes.`text/plain(UTF-8)`, source("Yahoooo")), "Yahoooo")
        } HttpResponse(headers = headers, entity = entity) should renderTo(
          s"""HTTP/1.1 200 OK
             |X-Fancy: of course
             |Transfer-Encoding: $expected
             |Server: pekko-http/1.0.0
             |Date: Thu, 25 Aug 2011 09:10:29 GMT
             |Content-Type: text/plain; charset=UTF-8
             |
             |7
             |Yahoooo
             |0
             |
             |""")

        // no chunks after a 304, so no chunked
        HttpResponse(StatusCodes.NotModified, List(fancy, gzipChunked)) should renderTo(
          """HTTP/1.1 304 Not Modified
            |Transfer-Encoding: fancy, gzip
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |
            |""")

        // an HTTP/1.0 client knows no chunks either
        ResponseRenderingContext(
          HttpResponse(headers = List(fancy, gzipChunked),
            entity = Chunked(ContentTypes.`text/plain(UTF-8)`, source("Yahoooo"))),
          requestProtocol = HttpProtocols.`HTTP/1.0`) should renderTo(
          """HTTP/1.1 200 OK
            |Transfer-Encoding: fancy, gzip
            |Server: pekko-http/1.0.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Connection: close
            |Content-Type: text/plain; charset=UTF-8
            |
            |Yahoooo""", close = true)
      }

      "with a transfer coding that is illegal in a header (framed as without the coding)" in new TestSetup() {
        val fancy = `Transfer-Encoding`(TransferEncodings.Extension("fancy"))
        val illegal = `Transfer-Encoding`(TransferEncodings.Extension("b\r\nad"))

        for (transferEncodings <- List(List(illegal), List(illegal, fancy), List(fancy, illegal))) {
          HttpResponse(headers = transferEncodings,
            entity = Chunked(ContentTypes.`text/plain(UTF-8)`, source("Yahoooo"))) should renderTo(
            """HTTP/1.1 200 OK
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Transfer-Encoding: chunked
              |Content-Type: text/plain; charset=UTF-8
              |
              |7
              |Yahoooo
              |0
              |
              |""")
          HttpResponse(headers = transferEncodings, entity = "Yahoooo") should renderTo(
            """HTTP/1.1 200 OK
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Content-Type: text/plain; charset=UTF-8
              |Content-Length: 7
              |
              |Yahoooo""")
        }
      }
    }

    "chunked responses to a HTTP/1.0 request" - {
      "with two chunks" in new TestSetup() {
        ResponseRenderingContext(
          requestProtocol = HttpProtocols.`HTTP/1.0`,
          response = HttpResponse(entity = Chunked(
            ContentTypes.`application/json`,
            source(Chunk("abc"), Chunk("defg"))))) should renderTo(
          """HTTP/1.1 200 OK
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Connection: close
              |Content-Type: application/json
              |
              |abcdefg""", close = true)
      }

      "with one chunk and an explicit LastChunk" in new TestSetup() {
        ResponseRenderingContext(
          requestProtocol = HttpProtocols.`HTTP/1.0`,
          response = HttpResponse(entity = Chunked(
            ContentTypes.`text/plain(UTF-8)`,
            source(
              Chunk(ByteString("body123"), """key=value;another="tl;dr""""),
              LastChunk("foo=bar", List(Age(30), RawHeader("Cache-Control", "public"))))))) should renderTo(
          """HTTP/1.1 200 OK
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Connection: close
              |Content-Type: text/plain; charset=UTF-8
              |
              |body123""", close = true)
      }
    }

    "properly handle the Server header" - {
      "if no default is set and no explicit Server header given" in new TestSetup(None) {
        HttpResponse(200) should renderTo {
          """HTTP/1.1 200 OK
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Length: 0
            |
            |"""
        }
      }
      "if a default is set but an explicit Server header given" in new TestSetup() {
        HttpResponse(200, List(Server("server/1.0"))) should renderTo {
          """HTTP/1.1 200 OK
            |Server: server/1.0
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Length: 0
            |
            |"""
        }
      }
    }

    "render a CustomHeader header" - {
      "if renderInResponses = true" in new TestSetup(None) {
        case class MyHeader(number: Int) extends CustomHeader {
          def renderInRequests = false
          def renderInResponses = true
          def name: String = "X-My-Header"
          def value: String = s"No$number"
        }
        HttpResponse(200, List(MyHeader(5))) should renderTo {
          """HTTP/1.1 200 OK
            |X-My-Header: No5
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Length: 0
            |
            |"""
        }
      }
      "not if renderInResponses = false" in new TestSetup(None) {
        case class MyInternalHeader(number: Int) extends CustomHeader {
          def renderInRequests = false
          def renderInResponses = false
          def name: String = "X-My-Internal-Header"
          def value: String = s"No$number"
        }
        HttpResponse(200, List(MyInternalHeader(5))) should renderTo {
          """HTTP/1.1 200 OK
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Length: 0
            |
            |"""
        }
      }
    }
    "render headers safely" - {
      val defaultResponse =
        """HTTP/1.1 200 OK
          |Server: pekko-http/1.0.0
          |Date: Thu, 25 Aug 2011 09:10:29 GMT
          |Content-Length: 0
          |
          |"""

      "when Server header contains CRLF" in new TestSetup() {
        HttpResponse(200, headers.Server(ProductVersion("abc\ndef")) :: Nil) should renderTo(
          // no Server header rendered at all but still better than rendering a broken one
          """HTTP/1.1 200 OK
            |Date: Thu, 25 Aug 2011 09:10:29 GMT
            |Content-Length: 0
            |
            |""")
      }
      "when RawHeader header name contains CRLF" in new TestSetup() {
        HttpResponse(200, headers.RawHeader("Abc-\nDef", "test") :: Nil) should renderTo(defaultResponse)
      }
      "when RawHeader header value contains CRLF" in new TestSetup() {
        HttpResponse(200, headers.RawHeader("Test", "abc\ndef") :: Nil) should renderTo(defaultResponse)
      }

      // unlikely case: companion defines a broken name
      case class MyBrokenHeader(value: String) extends ModeledCustomHeader[MyBrokenHeader] {
        override def companion = MyBrokenHeader
        def renderInRequests = false
        def renderInResponses = true
      }
      object MyBrokenHeader extends ModeledCustomHeaderCompanion[MyBrokenHeader] {
        override def name: String = "X-My-Broken\nHeader"
        override def parse(value: String): Try[MyBrokenHeader] = Success(new MyBrokenHeader(value))
      }

      "when CustomModeledHeader header name contains CRLF" in new TestSetup() {
        HttpResponse(200, MyBrokenHeader("test") :: Nil) should renderTo(defaultResponse)
      }

      case class MyHeader(value: String) extends ModeledCustomHeader[MyHeader] {
        override def companion = MyHeader
        def renderInRequests = false
        def renderInResponses = true
      }
      object MyHeader extends ModeledCustomHeaderCompanion[MyHeader] {
        override def name: String = "X-My-Header"
        override def parse(value: String): Try[MyHeader] = Success(new MyHeader(value))
      }
      "when CustomModeledHeader header value contains CRLF" in new TestSetup() {
        HttpResponse(200, MyHeader("abc\ndef") :: Nil) should renderTo(defaultResponse)
      }

      case class MyCustomHeader(name: String, value: String) extends CustomHeader {
        def renderInRequests = false
        def renderInResponses = true
      }

      "when CustomHeader header name contains CRLF" in new TestSetup() {
        HttpResponse(200, MyCustomHeader("X-Broken\n-Header", "test") :: Nil) should renderTo(defaultResponse)
      }

      "when CustomHeader header value contains CRLF" in new TestSetup() {
        HttpResponse(200, MyCustomHeader("X-Broken-Header", "abc\ndef") :: Nil) should renderTo(defaultResponse)
      }
    }

    "an ordinary closing 426 response with its Upgrade connection option" in new TestSetup() {
      val advertised = Upgrade(Seq(UpgradeProtocol("example", Some("2")), UpgradeProtocol("example", Some("1"))))
      ResponseRenderingContext(
        response = HttpResponse(StatusCodes.UpgradeRequired,
          headers = List(advertised, Connection("UpGrAdE")),
          entity = HttpEntity("Upgrade needed")),
        closeRequested = CloseRequested.RequestExplicitlyAskedForClosing) should renderTo(
        """HTTP/1.1 426 Upgrade Required
          |Upgrade: example/2, example/1
          |Server: pekko-http/1.0.0
          |Date: Thu, 25 Aug 2011 09:10:29 GMT
          |Connection: close, upgrade
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 14
          |
          |Upgrade needed""", close = true)
    }

    Seq[(String, HttpHeader)](
      "typed" -> Upgrade(Seq(UpgradeProtocol("example", Some("2")))),
      "raw" -> RawHeader("Upgrade", "example/2")).foreach {
      case (kind, advertised) =>
        s"an ordinary closing 200 response with its $kind Upgrade connection option" in new TestSetup() {
          ResponseRenderingContext(
            response = HttpResponse(StatusCodes.OK,
              headers = List(advertised, Connection("upgrade")),
              entity = HttpEntity("Available")),
            closeRequested = CloseRequested.RequestExplicitlyAskedForClosing) should renderTo(
            """HTTP/1.1 200 OK
              |Upgrade: example/2
              |Server: pekko-http/1.0.0
              |Date: Thu, 25 Aug 2011 09:10:29 GMT
              |Connection: close, upgrade
              |Content-Type: text/plain; charset=UTF-8
              |Content-Length: 9
              |
              |Available""", close = true)
        }
    }

    "The 'Connection' header should be rendered correctly" in new TestSetup() {
      import org.scalatest.prop.TableDrivenPropertyChecks._
      import HttpProtocols._

      def NONE: Option[Connection] = None
      def CLOSE: Option[Connection] = Some(Connection("close"))
      def KEEPA: Option[Connection] = Some(Connection("Keep-Alive"))
      // format: OFF
      //#connection-header-table
      val table = Table(
       //--- requested by the client ----// //----- set by server app -----// //--- actually done ---//
       //            Request    Request               Response    Response    Rendered     Connection
       // Request    Method     Connection  Response  Connection  Entity      Connection   Closed after
       // Protocol   is HEAD    Header      Protocol  Header      CloseDelim  Header       Response
        ("Req Prot", "HEAD Req", "Req CH", "Res Prot", "Res CH", "Res CD",    "Ren Conn",  "Close"),
        (`HTTP/1.1`, false,      NONE,     `HTTP/1.1`,  NONE,    false,       NONE,        false),
        (`HTTP/1.1`, false,      NONE,     `HTTP/1.1`,  NONE,    true,        CLOSE,       true),
        (`HTTP/1.1`, false,      NONE,     `HTTP/1.1`,  CLOSE,   false,       CLOSE,       true),
        (`HTTP/1.1`, false,      NONE,     `HTTP/1.1`,  CLOSE,   true,        CLOSE,       true),
        (`HTTP/1.1`, false,      NONE,     `HTTP/1.1`,  KEEPA,   false,       NONE,        false),
        (`HTTP/1.1`, false,      NONE,     `HTTP/1.1`,  KEEPA,   true,        CLOSE,       true),
        (`HTTP/1.1`, false,      NONE,     `HTTP/1.0`,  NONE,    false,       CLOSE,       true),
        (`HTTP/1.1`, false,      NONE,     `HTTP/1.0`,  NONE,    true,        CLOSE,       true),
        (`HTTP/1.1`, false,      NONE,     `HTTP/1.0`,  CLOSE,   false,       CLOSE,       true),
        (`HTTP/1.1`, false,      NONE,     `HTTP/1.0`,  CLOSE,   true,        CLOSE,       true),
        (`HTTP/1.1`, false,      NONE,     `HTTP/1.0`,  KEEPA,   false,       KEEPA,       false),
        (`HTTP/1.1`, false,      NONE,     `HTTP/1.0`,  KEEPA,   true,        CLOSE,       true),
        (`HTTP/1.1`, false,      CLOSE,    `HTTP/1.1`,  NONE,    false,       CLOSE,       true),
        (`HTTP/1.1`, false,      CLOSE,    `HTTP/1.1`,  NONE,    true,        CLOSE,       true),
        (`HTTP/1.1`, false,      CLOSE,    `HTTP/1.1`,  CLOSE,   false,       CLOSE,       true),
        (`HTTP/1.1`, false,      CLOSE,    `HTTP/1.1`,  CLOSE,   true,        CLOSE,       true),
        (`HTTP/1.1`, false,      CLOSE,    `HTTP/1.1`,  KEEPA,   false,       CLOSE,       true),
        (`HTTP/1.1`, false,      CLOSE,    `HTTP/1.1`,  KEEPA,   true,        CLOSE,       true),
        (`HTTP/1.1`, false,      CLOSE,    `HTTP/1.0`,  NONE,    false,       CLOSE,       true),
        (`HTTP/1.1`, false,      CLOSE,    `HTTP/1.0`,  NONE,    true,        CLOSE,       true),
        (`HTTP/1.1`, false,      CLOSE,    `HTTP/1.0`,  CLOSE,   false,       CLOSE,       true),
        (`HTTP/1.1`, false,      CLOSE,    `HTTP/1.0`,  CLOSE,   true,        CLOSE,       true),
        (`HTTP/1.1`, false,      CLOSE,    `HTTP/1.0`,  KEEPA,   false,       CLOSE,       true),
        (`HTTP/1.1`, false,      CLOSE,    `HTTP/1.0`,  KEEPA,   true,        CLOSE,       true),
        (`HTTP/1.1`, true,       NONE,     `HTTP/1.1`,  NONE,    false,       NONE,        false),
        (`HTTP/1.1`, true,       NONE,     `HTTP/1.1`,  NONE,    true,        NONE,        false),
        (`HTTP/1.1`, true,       NONE,     `HTTP/1.1`,  CLOSE,   false,       CLOSE,       true),
        (`HTTP/1.1`, true,       NONE,     `HTTP/1.1`,  CLOSE,   true,        CLOSE,       true),
        (`HTTP/1.1`, true,       NONE,     `HTTP/1.1`,  KEEPA,   false,       NONE,        false),
        (`HTTP/1.1`, true,       NONE,     `HTTP/1.1`,  KEEPA,   true,        NONE,        false),
        (`HTTP/1.1`, true,       NONE,     `HTTP/1.0`,  NONE,    false,       CLOSE,       true),
        (`HTTP/1.1`, true,       NONE,     `HTTP/1.0`,  NONE,    true,        CLOSE,       true),
        (`HTTP/1.1`, true,       NONE,     `HTTP/1.0`,  CLOSE,   false,       CLOSE,       true),
        (`HTTP/1.1`, true,       NONE,     `HTTP/1.0`,  CLOSE,   true,        CLOSE,       true),
        (`HTTP/1.1`, true,       NONE,     `HTTP/1.0`,  KEEPA,   false,       KEEPA,       false),
        (`HTTP/1.1`, true,       NONE,     `HTTP/1.0`,  KEEPA,   true,        KEEPA,       false),
        (`HTTP/1.1`, true,       CLOSE,    `HTTP/1.1`,  NONE,    false,       CLOSE,       true),
        (`HTTP/1.1`, true,       CLOSE,    `HTTP/1.1`,  NONE,    true,        CLOSE,       true),
        (`HTTP/1.1`, true,       CLOSE,    `HTTP/1.1`,  CLOSE,   false,       CLOSE,       true),
        (`HTTP/1.1`, true,       CLOSE,    `HTTP/1.1`,  CLOSE,   true,        CLOSE,       true),
        (`HTTP/1.1`, true,       CLOSE,    `HTTP/1.1`,  KEEPA,   false,       CLOSE,       true),
        (`HTTP/1.1`, true,       CLOSE,    `HTTP/1.1`,  KEEPA,   true,        CLOSE,       true),
        (`HTTP/1.1`, true,       CLOSE,    `HTTP/1.0`,  NONE,    false,       CLOSE,       true),
        (`HTTP/1.1`, true,       CLOSE,    `HTTP/1.0`,  NONE,    true,        CLOSE,       true),
        (`HTTP/1.1`, true,       CLOSE,    `HTTP/1.0`,  CLOSE,   false,       CLOSE,       true),
        (`HTTP/1.1`, true,       CLOSE,    `HTTP/1.0`,  CLOSE,   true,        CLOSE,       true),
        (`HTTP/1.1`, true,       CLOSE,    `HTTP/1.0`,  KEEPA,   false,       CLOSE,       true),
        (`HTTP/1.1`, true,       CLOSE,    `HTTP/1.0`,  KEEPA,   true,        CLOSE,       true),
        (`HTTP/1.0`, false,      NONE,     `HTTP/1.1`,  NONE,    false,       CLOSE,       true),
        (`HTTP/1.0`, false,      NONE,     `HTTP/1.1`,  NONE,    true,        CLOSE,       true),
        (`HTTP/1.0`, false,      NONE,     `HTTP/1.1`,  CLOSE,   false,       CLOSE,       true),
        (`HTTP/1.0`, false,      NONE,     `HTTP/1.1`,  CLOSE,   true,        CLOSE,       true),
        (`HTTP/1.0`, false,      NONE,     `HTTP/1.1`,  KEEPA,   false,       KEEPA,       false),
        (`HTTP/1.0`, false,      NONE,     `HTTP/1.1`,  KEEPA,   true,        CLOSE,       true),
        (`HTTP/1.0`, false,      NONE,     `HTTP/1.0`,  NONE,    false,       NONE,        true),
        (`HTTP/1.0`, false,      NONE,     `HTTP/1.0`,  NONE,    true,        NONE,        true),
        (`HTTP/1.0`, false,      NONE,     `HTTP/1.0`,  CLOSE,   false,       NONE,        true),
        (`HTTP/1.0`, false,      NONE,     `HTTP/1.0`,  CLOSE,   true,        NONE,        true),
        (`HTTP/1.0`, false,      NONE,     `HTTP/1.0`,  KEEPA,   false,       KEEPA,       false),
        (`HTTP/1.0`, false,      NONE,     `HTTP/1.0`,  KEEPA,   true,        NONE,        true),
        (`HTTP/1.0`, false,      CLOSE,    `HTTP/1.0`,  NONE,    false,       CLOSE,       true),
        (`HTTP/1.0`, false,      CLOSE,    `HTTP/1.0`,  KEEPA,   false,       CLOSE,       true),
        (`HTTP/1.0`, false,      KEEPA,    `HTTP/1.1`,  NONE,    false,       KEEPA,       false),
        (`HTTP/1.0`, false,      KEEPA,    `HTTP/1.1`,  NONE,    true,        CLOSE,       true),
        (`HTTP/1.0`, false,      KEEPA,    `HTTP/1.1`,  CLOSE,   false,       CLOSE,       true),
        (`HTTP/1.0`, false,      KEEPA,    `HTTP/1.1`,  CLOSE,   true,        CLOSE,       true),
        (`HTTP/1.0`, false,      KEEPA,    `HTTP/1.1`,  KEEPA,   false,       KEEPA,       false),
        (`HTTP/1.0`, false,      KEEPA,    `HTTP/1.1`,  KEEPA,   true,        CLOSE,       true),
        (`HTTP/1.0`, false,      KEEPA,    `HTTP/1.0`,  NONE,    false,       KEEPA,       false),
        (`HTTP/1.0`, false,      KEEPA,    `HTTP/1.0`,  NONE,    true,        CLOSE,       true),
        (`HTTP/1.0`, false,      KEEPA,    `HTTP/1.0`,  CLOSE,   false,       CLOSE,       true),
        (`HTTP/1.0`, false,      KEEPA,    `HTTP/1.0`,  CLOSE,   true,        CLOSE,       true),
        (`HTTP/1.0`, false,      KEEPA,    `HTTP/1.0`,  KEEPA,   false,       KEEPA,       false),
        (`HTTP/1.0`, false,      KEEPA,    `HTTP/1.0`,  KEEPA,   true,        CLOSE,       true),
        (`HTTP/1.0`, true,       NONE,     `HTTP/1.1`,  NONE,    false,       CLOSE,       true),
        (`HTTP/1.0`, true,       NONE,     `HTTP/1.1`,  NONE,    true,        CLOSE,       true),
        (`HTTP/1.0`, true,       NONE,     `HTTP/1.1`,  CLOSE,   false,       CLOSE,       true),
        (`HTTP/1.0`, true,       NONE,     `HTTP/1.1`,  CLOSE,   true,        CLOSE,       true),
        (`HTTP/1.0`, true,       NONE,     `HTTP/1.1`,  KEEPA,   false,       KEEPA,       false),
        (`HTTP/1.0`, true,       NONE,     `HTTP/1.1`,  KEEPA,   true,        KEEPA,       false),
        (`HTTP/1.0`, true,       NONE,     `HTTP/1.0`,  NONE,    false,       NONE,        true),
        (`HTTP/1.0`, true,       NONE,     `HTTP/1.0`,  NONE,    true,        NONE,        true),
        (`HTTP/1.0`, true,       NONE,     `HTTP/1.0`,  CLOSE,   false,       NONE,        true),
        (`HTTP/1.0`, true,       NONE,     `HTTP/1.0`,  CLOSE,   true,        NONE,        true),
        (`HTTP/1.0`, true,       NONE,     `HTTP/1.0`,  KEEPA,   false,       KEEPA,       false),
        (`HTTP/1.0`, true,       NONE,     `HTTP/1.0`,  KEEPA,   true,        KEEPA,       false),
        (`HTTP/1.0`, true,       KEEPA,    `HTTP/1.1`,  NONE,    false,       KEEPA,       false),
        (`HTTP/1.0`, true,       KEEPA,    `HTTP/1.1`,  NONE,    true,        KEEPA,       false),
        (`HTTP/1.0`, true,       KEEPA,    `HTTP/1.1`,  CLOSE,   false,       CLOSE,       true),
        (`HTTP/1.0`, true,       KEEPA,    `HTTP/1.1`,  CLOSE,   true,        CLOSE,       true),
        (`HTTP/1.0`, true,       KEEPA,    `HTTP/1.1`,  KEEPA,   false,       KEEPA,       false),
        (`HTTP/1.0`, true,       KEEPA,    `HTTP/1.1`,  KEEPA,   true,        KEEPA,       false),
        (`HTTP/1.0`, true,       KEEPA,    `HTTP/1.0`,  NONE,    false,       KEEPA,       false),
        (`HTTP/1.0`, true,       KEEPA,    `HTTP/1.0`,  NONE,    true,        KEEPA,       false),
        (`HTTP/1.0`, true,       KEEPA,    `HTTP/1.0`,  CLOSE,   false,       CLOSE,       true),
        (`HTTP/1.0`, true,       KEEPA,    `HTTP/1.0`,  CLOSE,   true,        CLOSE,       true),
        (`HTTP/1.0`, true,       KEEPA,    `HTTP/1.0`,  KEEPA,   false,       KEEPA,       false),
        (`HTTP/1.0`, true,       KEEPA,    `HTTP/1.0`,  KEEPA,   true,        KEEPA,       false))
      //#connection-header-table
      // format: ON

      def closing(protocol: HttpProtocol, requestConnection: Option[Connection]): CloseRequested =
        if (requestConnection.exists(_.hasClose)) CloseRequested.RequestExplicitlyAskedForClosing
        else if (HttpMessage.connectionCloseExpected(protocol, requestConnection)) CloseRequested.RequestAskedForClosing
        else CloseRequested.Unspecified

      forAll(table)((reqProto, headReq, reqCH, resProto, resCH, resCD, renCH, close) =>
        ResponseRenderingContext(
          response = HttpResponse(200, headers = resCH.toList,
            entity = if (resCD) HttpEntity.CloseDelimited(
              ContentTypes.`text/plain(UTF-8)`,
              Source.single(ByteString("ENTITY")))
            else HttpEntity("ENTITY"), protocol = resProto),
          requestMethod = if (headReq) HttpMethods.HEAD else HttpMethods.GET,
          requestProtocol = reqProto,
          closeRequested = closing(reqProto, reqCH)) should renderTo(
          s"""${resProto.value} 200 OK
                 |Server: pekko-http/1.0.0
                 |Date: Thu, 25 Aug 2011 09:10:29 GMT
                 |${renCH.fold("")(_.toString + "\n")}Content-Type: text/plain; charset=UTF-8
                 |${if (resCD) "" else "Content-Length: 6\n"}
                 |${if (headReq) "" else "ENTITY"}""", close))
    }
  }

  "The response renderer should cancel a streamed entity with the failure that cancels its output" in new TestSetup() {
    val cause = new RuntimeException("Connection reset by peer") with NoStackTrace
    val data = TestPublisher.probe[ByteString]()
    val entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(data))
    val out = Source.single(ResponseRenderingContext(HttpResponse(entity = entity)))
      .concat(Source.maybe) // further responses can follow on this connection
      .via(rendererFactory.renderer)
      .runWith(TestSink[ResponseRenderingOutput]())
    out.requestNext()
    out.request(1)
    data.sendNext(ByteString("abc"))
    out.expectNext()

    out.cancel(cause)
    (data.expectCancellationWithCause[RuntimeException]() should be).theSameInstanceAs(cause)
  }

  override def afterAll() = TestKit.shutdownActorSystem(system)

  class TestSetup(val serverHeader: Option[Server] = Some(Server("pekko-http/1.0.0"))) {
    val rendererFactory = new HttpResponseRendererFactory(serverHeader, responseHeaderSizeHint = 64, NoLogging,
      new DateHeaderRendering {
        override def renderHeaderPair(): (String, String) = ???
        override def renderHeaderBytes(): Array[Byte] =
          (Date(DateTime(currentTimeMillis())).render(new ByteArrayRendering(24)) ~~ CrLf).get // fake rendering
        override def renderHeaderValue(): String = ???
      })

    def awaitAtMost: FiniteDuration = 3.seconds.dilated

    def webSocketResponse: HttpResponse = {
      val requestHeaders = List(
        Upgrade(Seq(UpgradeProtocol("websocket"))),
        Connection("upgrade"),
        `Sec-WebSocket-Key`("dGhlIHNhbXBsZSBub25jZQ=="),
        Handshake.SecWebSocketVersionHeader,
        `Sec-WebSocket-Protocol`(Seq("chat")))
      val upgrade = Handshake.Server.websocketUpgrade(requestHeaders, hostHeaderPresent = true,
        ServerSettings(system).websocketSettings, NoLogging)
      upgrade.isDefined shouldBe true
      upgrade.get.handleMessages(Flow[Message])
    }

    def renderUpgrade(response: HttpResponse): String = {
      val output = Source.single(ResponseRenderingContext(response))
        .via(rendererFactory.renderer)
        .runWith(Sink.head)
      Await.result(output, awaitAtMost) match {
        case ResponseRenderingOutput.SwitchToOtherProtocol(bytes, _) => bytes.utf8String
        case _                                                       => fail("Expected a protocol switch response")
      }
    }

    def renderTo(expected: String): Matcher[HttpResponse] =
      renderToImpl(expected, checkClose = None).compose(ResponseRenderingContext(_))

    def renderTo(expected: String, close: Boolean): Matcher[ResponseRenderingContext] =
      renderToImpl(expected, checkClose = Some(close))

    def renderToImpl(expected: String, checkClose: Option[Boolean]): Matcher[ResponseRenderingContext] =
      equal(expected.stripMarginWithNewline("\r\n") -> checkClose).matcher[(String, Option[Boolean])].compose { ctx =>
        val resultFuture =
          // depends on renderer being completed fused and synchronous and finished in less steps than the configured event horizon
          CollectorStage.resultAfterSourceElements(
            Source.single(ctx),
            rendererFactory.renderer.named("renderer")
              .map {
                case ResponseRenderingOutput.HttpData(bytes)          => bytes
                case _: ResponseRenderingOutput.SwitchToOtherProtocol =>
                  throw new IllegalStateException("Didn't expect protocol switch response")
              })

        Await.result(resultFuture, awaitAtMost) match {
          case (result, completed) => result.reduceLeft(_ ++ _).utf8String -> checkClose.map(_ => completed)
        }
      }

    def currentTimeMillis(): Long = DateTime(2011, 8, 25, 9, 10, 29).clicks /* provide a stable date for testing */
  }

  def source[T](elems: T*) = Source(elems.toList)
}
