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

package org.apache.pekko.http.impl.engine.parsing

import scala.concurrent.{ Await, Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.NotUsed
import pekko.stream.TLSProtocol._
import pekko.util.ByteString
import pekko.stream.scaladsl._
import pekko.stream.{ Attributes, FlowShape, Inlet, Outlet }
import pekko.http.impl.util._
import pekko.http.impl.engine.parsing.ParserOutput._
import pekko.http.scaladsl.util.FastFuture
import pekko.http.scaladsl.util.FastFuture._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.HttpEntity._
import pekko.http.scaladsl.model.HttpMethods._
import pekko.http.scaladsl.model.HttpProtocols._
import pekko.http.scaladsl.model.MediaType.WithOpenCharset
import pekko.http.scaladsl.model.MediaTypes._
import pekko.http.scaladsl.model.StatusCodes._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.settings.ParserSettings.ConflictingContentTypeHeaderProcessingMode
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ParserSettings }
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }
import pekko.testkit._

import org.scalatest.matchers.Matcher

abstract class ResponseParserSpec(mode: String, newLine: String) extends PekkoSpecWithMaterializer(
      """
     pekko.http.parsing.max-response-reason-length = 21
  """) {
  import system.dispatcher

  val ServerOnTheMove = StatusCodes.custom(331, "Server on the move")
  val TotallyUnrecognized = StatusCodes.custom(456, "Totally unrecognized")

  s"The response parsing logic should (mode: $mode)" should {
    "properly parse" should {

      "round up a Retry-After leap second in a 503 response without changing Date" in new Test {
        val input = """HTTP/1.1 503 Service Unavailable
          |Date: Sat, 31 Dec 2016 23:59:60 GMT
          |Retry-After: Sat, 31 Dec 2016 23:59:60 GMT
          |Content-Length: 0
          |
          |"""
        collectBlocking(rawParse(GET, prep(input))) match {
          case Seq(Right(response)) =>
            response.status shouldBe ServiceUnavailable
            response.header[Date] shouldBe Some(Date(DateTime(2016, 12, 31, 23, 59, 59)))
            response.header[`Retry-After`] shouldBe Some(`Retry-After`(DateTime(2017, 1, 1)))
          case other => fail(s"Expected one parsed response, got $other")
        }
      }

      "a response with a Host header that cannot be parsed" in new Test {
        // Host has no meaning in a response, so the check of the request parser does not apply
        val input = s"HTTP/1.1 200 OK${newLine}Host: api.exa mple.com${newLine}Content-Length: 0${newLine}${newLine}"
        collectBlocking(rawParse(GET, input)) match {
          case Seq(Right(response)) => response.headers shouldBe List(RawHeader("host", "api.exa mple.com"))
          case other                => fail(s"Expected one parsed response, got $other")
        }
      }

      "status reason: normalize standard status reasons containing non-line-ending controls" in new Test {
        val controls = (0 to 31).filterNot(Set(9, 10, 13)) :+ 127
        controls.foreach { code =>
          val input = s"HTTP/1.1 200 A${code.toChar}B${newLine}Content-Length: 0${newLine}${newLine}"
          val output = collectBlocking(rawParse(GET, input))
          output.size shouldBe 1
          output.head.toOption.get.status.reason shouldBe "OK"
        }
      }

      "status reason: drop non-line-ending controls from unknown status reasons" in new Test {
        val controls = (0 to 31).filterNot(Set(9, 10, 13)) :+ 127
        controls.foreach { code =>
          val reason = s"A${code.toChar}B"
          val input = s"HTTP/1.1 299 $reason${newLine}Content-Length: 0${newLine}${newLine}"
          val output = collectBlocking(rawParse(GET, input))
          output.size shouldBe 1
          val status = output.head.toOption.get.status
          status.intValue shouldBe 299
          status.reason shouldBe "AB"
        }
      }

      "status reason: preserve legal ASCII reason characters" in new Test {
        Seq("", "A B", "A\tB", "A~B").foreach { reason =>
          val input = s"HTTP/1.1 299 $reason${newLine}Content-Length: 0${newLine}${newLine}"
          val output = collectBlocking(rawParse(GET, input))
          output.size shouldBe 1
          output.head.toOption.get.status.reason shouldBe reason
        }
      }

      // https://www.rfc-editor.org/rfc/rfc9112.html#section-6.3
      "a 200 response to a HEAD request" in new Test {
        """HTTP/1.1 200 OK
          |
          |""" should parseTo(HEAD, HttpResponse())
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      // https://www.rfc-editor.org/rfc/rfc9112.html#section-6.3
      "a 2xx response to a CONNECT request, without the content its header fields declare" in new Test {
        """HTTP/1.1 200 OK
          |Content-Length: 4
          |
          |""" should parseTo(CONNECT, HttpResponse())
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      // https://www.rfc-editor.org/rfc/rfc9112.html#section-6.3
      "a non-2xx response to a CONNECT request with its Content-Length content" in new Test {
        val parser = new HttpResponseParser(parserSettings, HttpHeaderParser(parserSettings, system.log))
        parser.setContextForNextResponse(HttpResponseParser.ResponseContext(CONNECT, None))
        val start = parser.parseBytes(ByteString(
          prep("HTTP/1.1 403 Forbidden\nContent-Length: 4\n\n") + "body")).asInstanceOf[ResponseStart]
        start.statusCode shouldEqual Forbidden
        start.createEntity shouldEqual
        StrictEntityCreator(HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString("body")))
        parser.onPull() shouldEqual MessageEnd
        // the content is not left on the connection to be taken for the next response
        parser.onPull() shouldEqual NeedNextRequestMethod
        parser.setContextForNextResponse(HttpResponseParser.ResponseContext(GET, None))
        parser.onPull() shouldEqual NeedMoreData
        parser.parseBytes(ByteString(prep("HTTP/1.1 404 Not Found\nContent-Length: 0\n\n")))
          .asInstanceOf[ResponseStart].statusCode shouldEqual NotFound
      }

      "a non-2xx response to a CONNECT request with its chunked content" in new Test {
        val parser = new HttpResponseParser(parserSettings, HttpHeaderParser(parserSettings, system.log))
        parser.setContextForNextResponse(HttpResponseParser.ResponseContext(CONNECT, None))
        val start = parser.parseBytes(ByteString(
          prep("HTTP/1.1 403 Forbidden\nTransfer-Encoding: chunked\n\n") +
          "4\r\nbody\r\n0\r\n\r\n")).asInstanceOf[ResponseStart]
        start.statusCode shouldEqual Forbidden
        parser.onPull() shouldEqual EntityChunk(HttpEntity.Chunk(ByteString("body")))
        parser.onPull() shouldEqual EntityChunk(HttpEntity.LastChunk)
        parser.onPull() shouldEqual MessageEnd
        parser.onPull() shouldEqual NeedNextRequestMethod
        parser.setContextForNextResponse(HttpResponseParser.ResponseContext(GET, None))
        parser.onPull() shouldEqual NeedMoreData
        parser.parseBytes(ByteString(prep("HTTP/1.1 404 Not Found\nContent-Length: 0\n\n")))
          .asInstanceOf[ResponseStart].statusCode shouldEqual NotFound
      }

      // https://www.rfc-editor.org/rfc/rfc9112.html#section-6.3
      "a 204 response" in new Test {
        """HTTP/1.1 204 OK
          |
          |""" should parseTo(HttpResponse(NoContent))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a 205 response only after its empty transfer framing completes" in new Test {
        val parser = new HttpResponseParser(parserSettings, HttpHeaderParser(parserSettings, system.log))
        parser.setContextForNextResponse(HttpResponseParser.ResponseContext(GET, None))
        parser.parseBytes(ByteString(prep("HTTP/1.1 205 Reset Content\nTransfer-Encoding: chunked\n\n"))) shouldEqual
        NeedMoreData
        parser.parseBytes(ByteString("0")) shouldEqual NeedMoreData
        // the lines of the chunked coding end with CRLF whatever the line ends of the header section
        parser.parseBytes(ByteString("\r\n")) shouldEqual NeedMoreData
        val start = parser.parseBytes(ByteString("\r\n")).asInstanceOf[ResponseStart]
        start.statusCode shouldEqual ResetContent
        start.createEntity shouldEqual StrictEntityCreator(HttpEntity.Empty)
        parser.onPull() shouldEqual MessageEnd
      }

      "a final response after a buffer of many interim responses without overflowing the stack" in new Test {
        // every interim response used to add the stack frames of its own parse to those of the ones before it
        val parser = new HttpResponseParser(parserSettings, HttpHeaderParser(parserSettings, system.log))
        parser.setContextForNextResponse(HttpResponseParser.ResponseContext(GET, None))
        val interim = "HTTP/1.1 100 Continue\r\n\r\n" * 50000
        val start = parser.parseBytes(ByteString(interim + "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"))
          .asInstanceOf[ResponseStart]
        start.statusCode shouldEqual OK
        parser.onPull() shouldEqual MessageEnd
      }

      "an empty 205 response without framing headers immediately" in new Test {
        "HTTP/1.1 205 Reset Content\n\n" should parseTo(GET, HttpResponse(ResetContent))
      }

      "a chunked 205 response to HEAD without waiting for a chunk" in new Test {
        val parser = new HttpResponseParser(parserSettings, HttpHeaderParser(parserSettings, system.log))
        parser.setContextForNextResponse(HttpResponseParser.ResponseContext(HEAD, None))
        val start = parser.parseBytes(ByteString(prep("HTTP/1.1 205 Reset Content\nTransfer-Encoding: chunked\n\n")))
          .asInstanceOf[ResponseStart]
        start.statusCode shouldEqual ResetContent
        start.createEntity shouldEqual StrictEntityCreator(HttpEntity.Empty)
        parser.onPull() shouldEqual MessageEnd
      }

      "a response with repeated list-valued fields in their original order" in new Test {
        val input = prep("""HTTP/1.1 200 OK
          |Cache-Control: public
          |Server: example/1
          |Cache-Control: max-age=60
          |Content-Length: 0
          |
          |""")
        val responses = collectBlocking(rawParse(GET, input))
        responses.size shouldBe 1
        val cacheControl = responses.head.toOption.get.headers.collect { case header: `Cache-Control` => header }
        cacheControl shouldEqual Seq(`Cache-Control`(CacheDirectives.`public`),
          `Cache-Control`(CacheDirectives.`max-age`(60)))
      }

      "a response with selecting fields or a wildcard in Vary" in new Test {
        def varyValues(input: String): Seq[String] =
          collectBlocking(rawParse(GET, prep(input))) match {
            case Seq(Right(response)) => response.headers.filter(_.is("vary")).map(_.value)
            case responses            => fail(s"Expected one parsed response, got $responses")
          }

        varyValues(
          """HTTP/1.1 200 OK
            |Vary: Accept-Encoding, Accept-Language
            |Content-Length: 0
            |
            |""") shouldEqual Seq("Accept-Encoding, Accept-Language")
        varyValues(
          """HTTP/1.1 200 OK
            |Vary: *
            |Content-Length: 0
            |
            |""") shouldEqual Seq("*")
      }

      "preserve split WebSocket version response fields" in new Test {
        def versions(fieldValues: String*): Seq[Seq[Int]] = {
          val fields = fieldValues.map(value => s"Sec-WebSocket-Version: $value")
          val input = (Seq("HTTP/1.1 400 Bad Request") ++ fields ++ Seq("Content-Length: 0", "", "")).mkString(newLine)
          val responses = collectBlocking(rawParse(GET, input))
          responses.size shouldBe 1
          responses.head.toOption.get.headers.collect { case header: `Sec-WebSocket-Version` => header.versions }
        }

        val split = versions("13", "8, 7")
        split shouldBe Seq(Seq(13), Seq(8, 7))
        versions("13, 8, 7").flatten shouldBe split.flatten
      }

      "a response with a simple body" in new Test {
        collectBlocking(rawParse(
          GET,
          prep {
            """HTTP/1.1 200 Ok
              |Content-Length: 4
              |
              |ABCD"""
          })) shouldEqual Seq(Right(HttpResponse(entity = "ABCD".getBytes)))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "an HTTP/1.1 response with separate Set-Cookie fields in received order" in new Test {
        """HTTP/1.1 200 OK
          |Set-Cookie: layout=compact; Expires=Thu, 01 Jan 2037 12:00:00 GMT
          |Set-Cookie: timezone=utc
          |Content-Length: 0
          |
          |""" should parseTo(
          HttpResponse(headers = List(
            `Set-Cookie`(HttpCookie("layout", "compact", expires = Some(DateTime(2037, 1, 1, 12)))),
            `Set-Cookie`(HttpCookie("timezone", "utc")))))
      }

      "a response with a registered custom status code" in new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withCustomStatusCodes(ServerOnTheMove)

        """HTTP/1.1 331 Server on the move
          |Content-Length: 0
          |
          |""" should parseTo(HttpResponse(ServerOnTheMove))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with an unrecognized status code" in new Test {
        // RFC 9110 section 15: apply the default behavior of an unrecognized status code's class.
        // The parser preserves the original numeric status code.
        """HTTP/1.1 456 Totally unrecognized
          |Content-Length: 0
          |
          |""" should parseTo(HttpResponse(TotallyUnrecognized))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with a non-ASCII header name, when illegal header names are ignored" in new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withIllegalResponseHeaderNameProcessingMode(
            ParserSettings.IllegalResponseHeaderNameProcessingMode.Ignore)

        // a header name that is not 7-bit ASCII is an opaque byte range, decoded one character per
        // byte (ISO-8859-1) rather than sign extended into \uFFxx characters
        val name = new String("f\u00f6o".getBytes(java.nio.charset.StandardCharsets.UTF_8),
          java.nio.charset.StandardCharsets.ISO_8859_1)
        s"HTTP/1.1 200 OK${newLine}föo: bar${newLine}Content-Length: 0${newLine}${newLine}" should parseTo(
          HttpResponse(headers = List(RawHeader(name, "bar"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with an empty header name, when illegal header names are ignored" in new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withIllegalResponseHeaderNameProcessingMode(
            ParserSettings.IllegalResponseHeaderNameProcessingMode.Ignore)

        s"HTTP/1.1 200 OK${newLine}: bar${newLine}Content-Length: 0${newLine}${newLine}" should parseTo(
          HttpResponse(headers = List(RawHeader("", "bar"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response at the default reason phrase limit" in new DefaultReasonLimitTest {
        val reason = "r" * 512
        s"HTTP/1.1 299 $reason\nContent-Length: 0\n\n" should parseTo(
          HttpResponse(StatusCodes.custom(299, reason)))
      }

      "an unregistered 299 response with a fixed-length body" in new Test {
        val body = "result"
        val input = s"HTTP/1.1 299 Custom Success${newLine}Content-Length: ${body.length}${newLine}${newLine}$body"

        val responses = collectBlocking(rawParse(GET, input))
        responses.size shouldBe 1
        val response = responses.head.toOption.get
        response.status.intValue shouldBe 299
        response.status.isSuccess shouldBe true
        response.entity shouldBe HttpEntity(ByteString(body))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with a status code above 599" in new Test {
        // RFC 9110 section 15: process a response with an invalid status code as if it had a 5xx status code.
        // The parser preserves the original numeric status code.
        for (statusLine <- Seq("612 FOO", "612 ", "612", "600 ", "999 Request denied")) {
          val body = "result"
          val input = s"HTTP/1.1 $statusLine${newLine}Content-Length: ${body.length}${newLine}${newLine}$body"

          collectBlocking(rawParse(GET, input)) match {
            case Seq(Right(response)) =>
              response.status.intValue shouldBe statusLine.take(3).toInt
              response.status.reason shouldBe statusLine.drop(4)
              response.status.isSuccess shouldBe false
              response.status.isFailure shouldBe true
              response.status.isRedirection shouldBe false
              response.entity shouldBe HttpEntity(ByteString(body))
            case other => fail(s"Expected one parsed response for [$statusLine], got $other")
          }
        }
        closeAfterResponseCompletion shouldEqual Seq.fill(5)(false)
      }

      "a response with a missing reason phrase" in new Test {
        s"HTTP/1.1 404 ${newLine}Content-Length: 0${newLine}${newLine}" should parseTo(HttpResponse(NotFound))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with no reason phrase and no trailing space" in new Test {
        s"""HTTP/1.1 404${newLine}Content-Length: 0${newLine}${newLine}""".stripMargin should parseTo(HEAD,
          HttpResponse(NotFound))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      if (mode == "CRLF") {
        "keep the first HTTP/1.0 Connection field and honor a later keep-alive option" in new Test {
          """HTTP/1.0 200 OK
            |Content-Length: 0
            |Connection: example-a
            |Connection: keep-alive
            |
            |""" should parseTo(
            HttpResponse(headers = List(Connection("example-a")), protocol = `HTTP/1.0`))
          closeAfterResponseCompletion shouldEqual Seq(false)
        }
      }

      "a response with one header, a body, but no Content-Length header" in new Test {
        """HTTP/1.0 404 Not Found
          |Host: api.example.com
          |
          |Foobs""" should parseTo(HttpResponse(NotFound, List(Host("api.example.com")), "Foobs".getBytes, `HTTP/1.0`))
        closeAfterResponseCompletion shouldEqual Seq(true)
      }

      "a response with duplicate host headers" in new Test {
        """HTTP/1.0 404 Not Found
          |Host: api.example.com
          |Host: pekko.apache.org
          |
          |Foobs""" should parseTo(HttpResponse(NotFound, List(Host("api.example.com"), Host("pekko.apache.org")),
          "Foobs".getBytes, `HTTP/1.0`))
        closeAfterResponseCompletion shouldEqual Seq(true)
      }

      "a response with several identical Content-Type headers" in new Test {
        """HTTP/1.1 200 OK
          |Content-Type: text/plain; charset=UTF-8
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 0
          |
          |""" should parseTo(HttpResponse(entity = HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`)))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with several conflicting Content-Type headers with conflicting-content-type-header-processing-mode = first" in
      new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withConflictingContentTypeHeaderProcessingMode(
            ConflictingContentTypeHeaderProcessingMode.First)
        """HTTP/1.1 200 OK
          |Content-Type: text/plain; charset=UTF-8
          |Content-Type: application/json; charset=utf-8
          |Content-Length: 0
          |
          |""" should parseTo(HttpResponse(headers = List(`Content-Type`(ContentTypes.`application/json`)),
          entity = HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`)))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with several conflicting Content-Type headers with conflicting-content-type-header-processing-mode = last" in
      new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withConflictingContentTypeHeaderProcessingMode(
            ConflictingContentTypeHeaderProcessingMode.Last)
        """HTTP/1.1 200 OK
          |Content-Type: text/plain; charset=UTF-8
          |Content-Type: application/json; charset=utf-8
          |Content-Length: 0
          |
          |""" should parseTo(HttpResponse(headers = List(`Content-Type`(ContentTypes.`text/plain(UTF-8)`)),
          entity = HttpEntity.empty(ContentTypes.`application/json`)))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with several conflicting Content-Type headers with conflicting-content-type-header-processing-mode = no-content-type" in
      new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withConflictingContentTypeHeaderProcessingMode(
            ConflictingContentTypeHeaderProcessingMode.NoContentType)
        """HTTP/1.1 200 OK
          |Content-Type: text/plain; charset=UTF-8
          |Content-Type: application/json; charset=utf-8
          |Content-Type: text/xml; charset=UTF-8
          |Content-Length: 6
          |
          |foobar""" should parseTo(
          HttpResponse(
            headers = List(
              `Content-Type`(ContentTypes.`text/plain(UTF-8)`),
              `Content-Type`(ContentTypes.`application/json`),
              `Content-Type`(ContentTypes.`text/xml(UTF-8)`)),
            entity = HttpEntity.Strict(ContentTypes.NoContentType, ByteString("foobar"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with one header, no body, and no Content-Length header" in new Test {
        """HTTP/1.0 404 Not Found
          |Host: api.example.com
          |
          |""" should parseTo(HttpResponse(NotFound, List(Host("api.example.com")),
          HttpEntity.empty(ContentTypes.`application/octet-stream`), `HTTP/1.0`))
        closeAfterResponseCompletion shouldEqual Seq(true)
      }

      "a response with 3 headers, a body and remaining content" in new Test {
        Seq("""HTTP/1.1 500 Internal Server Error
          |User-Agent: curl/7.19.7 xyz
          |Connection:close
          |Content-Length: 17
          |Content-Type: text/plain; charset=UTF-8
          |
          |Sh""", "ake your BOODY!HTTP/1.") should generalMultiParseTo(
          Right(HttpResponse(InternalServerError, List(`User-Agent`("curl/7.19.7 xyz"), Connection("close")),
            "Shake your BOODY!")))
        closeAfterResponseCompletion shouldEqual Seq(true)
      }

      "a split response (parsed byte-by-byte)" in new Test {
        prep {
          """HTTP/1.1 200 Ok
            |Content-Length: 4
            |
            |ABCD"""
        }.toCharArray.map(_.toString).toSeq should rawMultiParseTo(HttpResponse(entity = "ABCD".getBytes))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }
    }

    "properly parse a chunked" should {
      val start =
        """HTTP/1.1 200 OK
          |Transfer-Encoding: chunked
          |Connection: lalelu
          |Content-Type: application/pdf
          |Server: spray-can
          |
          |"""
      val baseResponse = HttpResponse(headers = List(Connection("lalelu"), Server("spray-can")))

      "response start" in new Test {
        Seq(start, "rest") should generalMultiParseTo(
          Right(baseResponse.withEntity(Chunked(`application/pdf`, source()))),
          Left(EntityStreamError(ErrorInfo("Illegal character 'r' in chunk start"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "message chunk with and without extension" in new Test {
        Seq(
          prep(start) + crlf("""3
            |abc
            |10;some=stuff;bla
            |0123456789ABCDEF
            |"""),
          "10;foo=",
          crlf("""bar
            |0123456789ABCDEF
            |10
            |0123456789"""),
          crlf("""ABCDEF
            |0
            |
            |""")) should generalRawMultiParseTo(
          Right(baseResponse.withEntity(Chunked(`application/pdf`,
            source(
              Chunk(ByteString("abc")),
              Chunk(ByteString("0123456789ABCDEF"), "some=stuff;bla"),
              Chunk(ByteString("0123456789ABCDEF"), "foo=bar"),
              Chunk(ByteString("0123456789ABCDEF")), LastChunk)))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "retain a declared response trailer when the terminating empty line arrives separately" in new Test {
        val field = RawHeader("X-Trace", "complete")
        val declaration = headers.Trailer(Seq(field.name))
        val terminalChunk = LastChunk(trailer = List(field))
        val responseStart = prep(s"""HTTP/1.1 200 OK
          |Transfer-Encoding: chunked
          |Content-Type: application/pdf
          |Trailer: ${field.name}
          |
          |""")
        // The chunked coding, trailer fields included, uses CRLF; header fields use the suite's line ending.
        val beforeEmptyLine = responseStart + crlf(s"0\n${field.name}: ${field.value}\n")

        val parsed = collectBlocking(
          Source(List(beforeEmptyLine, "\r\n"))
            .map(input => SessionBytes(TLSPlacebo.dummySession, ByteString(input)))
            .via(newParserStage())
            .filterNot(_ == NeedNextRequestMethod))

        parsed match {
          case Seq(ResponseStart(status, protocol, _, headers, _, _), EntityChunk(chunk), MessageEnd) =>
            status shouldBe OK
            protocol shouldBe `HTTP/1.1`
            headers should contain(declaration)
            chunk shouldBe terminalChunk
          case other => fail(s"Expected a response start, one terminal chunk and a message end, got ${other}")
        }
      }

      "message end" in new Test {
        Seq(
          prep(start),
          crlf("""0
            |
            |""")) should generalRawMultiParseTo(
          Right(baseResponse.withEntity(Chunked(`application/pdf`, source(LastChunk)))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "preserve trailer field order in parser output" in new Test {
        val head = prep("""HTTP/1.1 200 OK
          |Transfer-Encoding: chunked
          |Content-Type: application/octet-stream
          |Trailer: X-Menu-Order, X-Menu-Note
          |
          |""")
        val input = head + crlf("""4
          |menu
          |0
          |X-Menu-Order: starter
          |X-Menu-Note: seasonal
          |X-Menu-Order: dessert
          |
          |""")
        // X-Menu-Order is an application list-valued field. Its repeated lines stay separate and ordered.
        val expectedTrailers = List(
          RawHeader("X-Menu-Order", "starter"),
          RawHeader("X-Menu-Note", "seasonal"),
          RawHeader("X-Menu-Order", "dessert"))
        val outputs = collectBlocking(
          Source.single(SessionBytes(TLSPlacebo.dummySession, ByteString(input))).via(newParserStage()))
          .filterNot(_ == NeedNextRequestMethod)
        outputs.head shouldBe a[ResponseStart]
        outputs.tail shouldEqual Seq(
          EntityChunk(Chunk(ByteString("menu"))),
          EntityChunk(LastChunk(trailer = expectedTrailers)),
          MessageEnd)
      }

      "message end with extension, trailer and remaining content" in new Test {
        Seq(
          prep(start),
          crlf("""000;nice=true
            |Foo: pip
            | apo
            |Bar: xyz
            |
            |HT""")) should generalRawMultiParseTo(
          Right(baseResponse.withEntity(Chunked(
            `application/pdf`,
            source(LastChunk("nice=true", List(RawHeader("Foo", "pip apo"), RawHeader("Bar", "xyz"))))))),
          Left(MessageStartError(400: StatusCode, ErrorInfo("Illegal HTTP message start"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "reject a chunk-size line ending in a bare LF" in new Test {
        Seq(prep(start), "3\nabc\r\n0\r\n\r\n") should generalRawMultiParseTo(
          Right(baseResponse.withEntity(Chunked(`application/pdf`, source()))),
          Left(EntityStreamError(ErrorInfo("Illegal character '\\n' in chunk start"))))
      }

      "reject chunk data followed by a bare LF" in new Test {
        Seq(prep(start), "3\r\nabc\n0\r\n\r\n") should generalRawMultiParseTo(
          Right(baseResponse.withEntity(Chunked(`application/pdf`, source()))),
          Left(EntityStreamError(ErrorInfo("Illegal chunk termination"))))
      }

      "reject a bare CR in a chunk extension" in new Test {
        Seq(prep(start), "3;a\rb\r\nabc\r\n0\r\n\r\n") should generalRawMultiParseTo(
          Right(baseResponse.withEntity(Chunked(`application/pdf`, source()))),
          Left(EntityStreamError(ErrorInfo("Illegal character '\\r' in chunk extension"))))
      }

      "reject a chunked body that ends in a bare LF" in new Test {
        Seq(prep(start), "0\r\n\n") should generalRawMultiParseTo(
          Right(baseResponse.withEntity(Chunked(`application/pdf`, source()))),
          Left(EntityStreamError(ErrorInfo("Illegal line end in chunk trailer, CRLF is required"))))
      }

      "reject a trailer field line ending in a bare LF" in new Test {
        Seq(prep(start), "0\r\nFoo: pip\n\r\n") should generalRawMultiParseTo(
          Right(baseResponse.withEntity(Chunked(`application/pdf`, source()))),
          Left(EntityStreamError(ErrorInfo("Illegal line end in chunk trailer, CRLF is required"))))
      }

      "reject a chunk extension that does not follow the chunk-ext grammar" in new Test {
        Seq(prep(start), "3;a=b/c\r\nabc\r\n0\r\n\r\n") should generalRawMultiParseTo(
          Right(baseResponse.withEntity(Chunked(`application/pdf`, source()))),
          Left(EntityStreamError(ErrorInfo("Illegal character '/' in chunk extension"))))
      }

      "a response configured to override a built-in media type" in new Test {
        // Override the application/json media type and give it an open instead of fixed charset.
        // This allows us to support various third-party agents which use an explicit charset.
        val openJson: WithOpenCharset =
          MediaType.customWithOpenCharset("application", "json")

        override protected def parserSettings: ParserSettings =
          super.parserSettings.withCustomMediaTypes(openJson).withMaxHeaderValueLength(64)

        """HTTP/1.1 200
          |Content-Length: 2
          |Content-Type: application/json; charset=utf-8
          |
          |{}""" should parseTo(HttpResponse(
          entity = HttpEntity.Strict(ContentType(openJson, HttpCharsets.`UTF-8`), ByteString("{}"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }
    }

    "accept CRLF line ends when `strict-line-parsing = on`" in new Test {
      override def parserSettings: ParserSettings = super.parserSettings.withStrictLineParsing(true)
      Seq("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n") should rawMultiParseTo(HttpResponse())
    }

    "accept CRLF line ends that are split across input chunks when `strict-line-parsing = on`" in new Test {
      override def parserSettings: ParserSettings = super.parserSettings.withStrictLineParsing(true)
      Seq("HTTP/1.1 200 OK\r", "\nContent-Length: 0\r", "\n\r", "\n") should rawMultiParseTo(HttpResponse())
      Seq("HTTP/1.1 200\r", "\nContent-Length: 0\r", "\n\r", "\n") should rawMultiParseTo(HttpResponse())
    }

    "accept bare LF line ends in the status line and header section when `strict-line-parsing = off`" in new Test {
      override def parserSettings: ParserSettings = super.parserSettings.withStrictLineParsing(false)
      Seq("HTTP/1.1 200 OK\nContent-Length: 0\n\n") should rawMultiParseTo(HttpResponse())
    }

    "reject a response with" should {
      "HTTP version 1.2" in new Test {
        Seq("HTTP/1.2 200 OK") should generalMultiParseTo(Left(MessageStartError(
          400: StatusCode,
          ErrorInfo("The server-side protocol or HTTP version is not supported",
            "start of response: [48 54 54 50 2F 31 2E 32 20 32 30 30 20 4F 4B     | HTTP/1.2 200 OK]"))))
      }

      "an illegal status code" in new Test {
        Seq("HTTP/1", ".1 2000 Something") should generalMultiParseTo(Left(MessageStartError(
          400: StatusCode, ErrorInfo("Illegal response status code"))))
      }

      // https://www.rfc-editor.org/rfc/rfc9112.html#section-5
      "a header with an empty name" in new Test {
        s"HTTP/1.1 200 OK${newLine}: bar${newLine}Content-Length: 0${newLine}${newLine}" should parseToError(
          MessageStartError(BadRequest, ErrorInfo("Illegal empty header name")))
      }

      "a status code below 100" in new Test {
        for (code <- Seq("000", "007", "099"))
          Seq(s"HTTP/1.1 $code Something${newLine}Content-Length: 0${newLine}${newLine}") should generalRawMultiParseTo(
            Left(MessageStartError(400: StatusCode, ErrorInfo("Illegal response status code: " + code.toInt))))
      }

      "a status code that is not three digits" in new Test {
        for (code <- Seq("200a", "20X", "6120", "61", "6 2", "-12"))
          Seq(s"HTTP/1.1 $code Something${newLine}Content-Length: 0${newLine}${newLine}") should generalRawMultiParseTo(
            Left(MessageStartError(400: StatusCode, ErrorInfo("Illegal response status code"))))
      }

      "a too-long response status reason" in new Test {
        Seq("HTTP/1.1 204 12345678", s"90123456789012${newLine}") should generalMultiParseTo(Left(
          MessageStartError(400: StatusCode,
            ErrorInfo("Response reason phrase exceeds the configured limit of 21 characters"))))
      }

      // The inputs of the `strict-line-parsing` cases are not passed through `prep`, so that they keep their exact
      // line ends in both line-ending variants.
      "a bare LF line end in the status line when `strict-line-parsing = on`" in new Test {
        override def parserSettings: ParserSettings = super.parserSettings.withStrictLineParsing(true)
        for (response <- Seq("HTTP/1.1 200 OK\nContent-Length: 0\r\n\r\n", "HTTP/1.1 200\nContent-Length: 0\r\n\r\n"))
          Seq(response) should generalRawMultiParseTo(Left(MessageStartError(BadRequest,
            ErrorInfo("Illegal line end in status line, CRLF is required"))))
      }

      "a bare LF line end in the header section when `strict-line-parsing = on`" in new Test {
        override def parserSettings: ParserSettings = super.parserSettings.withStrictLineParsing(true)
        for {
          response <- Seq(
            "HTTP/1.1 200 OK\r\nContent-Length: 0\n\r\n",
            "HTTP/1.1 200 OK\r\nX-Test: a\nContent-Length: 0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nX-Test: a\n b\r\nContent-Length: 0\r\n\r\n", // line break of a folded value
            "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\n")
        } Seq(response) should generalRawMultiParseTo(Left(MessageStartError(BadRequest,
          ErrorInfo("Illegal line end in header section, CRLF is required"))))
      }

      "a response one byte over the default reason phrase limit" in new DefaultReasonLimitTest {
        val reason = "r" * 513
        s"HTTP/1.1 299 $reason\nContent-Length: 0\n\n" should parseToError(
          MessageStartError(BadRequest,
            ErrorInfo("Response reason phrase exceeds the configured limit of 512 characters")))
      }

      "conflicting Content-Type headers" in new Test {
        """HTTP/1.1 200 OK
          |Content-Type: text/plain; charset=UTF-8
          |Content-Type: application/json; charset=utf-8
          |Content-Length: 0
          |
          |""" should parseToError(MessageStartError(400: StatusCode,
          ErrorInfo("HTTP message must not contain more than one Content-Type header")))
      }

      "multiple transfer encodings in one header" in new Test {
        """HTTP/1.1 200 OK
          |Transfer-Encoding: fancy, chunked
          |
          |""" should parseToError(MessageStartError(BadRequest,
          ErrorInfo("Multiple Transfer-Encoding entries not supported")))
      }

      "multiple transfer encoding headers" in new Test {
        """HTTP/1.1 200 OK
          |Transfer-Encoding: chunked
          |Transfer-Encoding: fancy
          |
          |""" should parseToError(MessageStartError(BadRequest,
          ErrorInfo("Multiple Transfer-Encoding entries not supported")))
      }

      "transfer encoding chunked and a content length" in new Test {
        """HTTP/1.1 200 OK
          |Transfer-Encoding: chunked
          |Content-Length: 7
          |
          |""" should parseToError(MessageStartError(BadRequest,
          ErrorInfo("A chunked response must not contain a Content-Length header")))
      }

      "an HTTP/1.0 response with a Transfer-Encoding header" in new Test {
        """HTTP/1.0 200 OK
          |Transfer-Encoding: chunked
          |
          |0
          |
          |""" should parseToError(MessageStartError(BadRequest,
          ErrorInfo("An HTTP/1.0 message must not contain a Transfer-Encoding header")))
      }

      // https://www.rfc-editor.org/rfc/rfc9110.html#section-15.2.2
      "status 101, whether or not bytes of the new protocol have arrived" in new Test {
        for (received <-
            Seq("", "\u0016\u0003\u0001", s"HTTP/1.1 200 OK${newLine}Content-Length: 0${newLine}${newLine}"))
          Seq(prep(
            """HTTP/1.1 101 Switching Protocols
              |Connection: Upgrade
              |Upgrade: example/1
              |
              |""") + received) should generalRawMultiParseTo(Left(MessageStartError(BadRequest,
            ErrorInfo(
              "Received a 101 Switching Protocols response, which is only supported with the client-side WebSocket API"))))
      }

      "a 205 response with a non-zero Content-Length" in new Test {
        """HTTP/1.1 205 Reset Content
          |Content-Length: 3
          |
          |abc""" should parseToError(MessageStartError(BadRequest,
          ErrorInfo("A 205 response must not contain content")))
      }

      "a chunked 205 response with a non-empty chunk" in new Test {
        Seq(prep("""HTTP/1.1 205 Reset Content
          |Transfer-Encoding: chunked
          |
          |""") + crlf("""3
          |abc
          |0
          |
          |""")) should generalRawMultiParseTo(Left(MessageStartError(BadRequest,
          ErrorInfo("A 205 response must not contain content"))))
      }
    }
  }

  private class DefaultReasonLimitTest extends Test {
    override protected val parserSettings: ParserSettings =
      ClientConnectionSettings("").parserSettings.withStrictLineParsing(newLine == "\r\n")
  }

  private class Test {
    def awaitAtMost: FiniteDuration = 3.seconds.dilated
    var closeAfterResponseCompletion = Seq.empty[Boolean]

    class StrictEqualHttpResponse(val resp: HttpResponse) {
      override def equals(other: scala.Any): Boolean = other match {
        case other: StrictEqualHttpResponse =>
          this.resp.withEntity(HttpEntity.Empty) == other.resp.withEntity(HttpEntity.Empty) &&
          Await.result(this.resp.entity.toStrict(awaitAtMost), awaitAtMost) ==
            Await.result(other.resp.entity.toStrict(awaitAtMost), awaitAtMost)
      }

      override def toString = resp.toString
    }

    def strictEqualify[T](x: Either[T, HttpResponse]): Either[T, StrictEqualHttpResponse] =
      x.map(new StrictEqualHttpResponse(_))

    def parseTo(expected: HttpResponse*): Matcher[String] = parseTo(GET, expected: _*)
    def parseTo(requestMethod: HttpMethod, expected: HttpResponse*): Matcher[String] =
      multiParseTo(requestMethod, expected: _*).compose(_ :: Nil)

    def multiParseTo(expected: HttpResponse*): Matcher[Seq[String]] = multiParseTo(GET, expected: _*)
    def multiParseTo(requestMethod: HttpMethod, expected: HttpResponse*): Matcher[Seq[String]] =
      rawMultiParseTo(requestMethod, expected: _*).compose(_.map(prep))

    def rawMultiParseTo(expected: HttpResponse*): Matcher[Seq[String]] = rawMultiParseTo(GET, expected: _*)
    def rawMultiParseTo(requestMethod: HttpMethod, expected: HttpResponse*): Matcher[Seq[String]] =
      generalRawMultiParseTo(requestMethod, expected.map(Right(_)): _*)

    def parseToError(error: ResponseOutput): Matcher[String] = generalMultiParseTo(Left(error)).compose(_ :: Nil)

    def generalMultiParseTo(expected: Either[ResponseOutput, HttpResponse]*): Matcher[Seq[String]] =
      generalRawMultiParseTo(expected: _*).compose(_.map(prep))

    def generalRawMultiParseTo(expected: Either[ResponseOutput, HttpResponse]*): Matcher[Seq[String]] =
      generalRawMultiParseTo(GET, expected: _*)
    def generalRawMultiParseTo(
        requestMethod: HttpMethod, expected: Either[ResponseOutput, HttpResponse]*): Matcher[Seq[String]] =
      equal(expected.map(strictEqualify))
        .matcher[Seq[Either[ResponseOutput, StrictEqualHttpResponse]]].compose { (input: Seq[String]) =>
          collectBlocking {
            rawParse(requestMethod, input: _*)
              .mapAsync(1) {
                case Right(response) => compactEntity(response.entity).fast.map(x => Right(response.withEntity(x)))
                case Left(error)     => FastFuture.successful(Left(error))
              }
          }.map(strictEqualify)
        }

    def rawParse(requestMethod: HttpMethod, input: String*): Source[Either[ResponseOutput, HttpResponse], NotUsed] =
      Source(input.toList)
        .map(bytes => SessionBytes(TLSPlacebo.dummySession, ByteString(bytes)))
        .via(newParserStage(requestMethod)).named("parser")
        .splitWhen(x => x.isInstanceOf[MessageStart] || x.isInstanceOf[EntityStreamError])
        .prefixAndTail(1)
        .collect {
          case (Seq(ResponseStart(statusCode, protocol, attributes, headers, createEntity, close)), entityParts) =>
            closeAfterResponseCompletion :+= close
            Right(new HttpResponse(statusCode, headers, attributes, createEntity(entityParts), protocol))
          case (Seq(x @ (MessageStartError(_, _, _) | EntityStreamError(_))), tail) =>
            tail.runWith(Sink.ignore)
            Left(x)
        }.concatSubstreams

    def collectBlocking[T](source: Source[T, Any]): Seq[T] =
      Await.result(source.limit(100000).runWith(Sink.seq), 2000.millis.dilated)

    // the LF variant of this spec ends the start-line and header lines with a bare LF, which is only accepted with
    // `strict-line-parsing = off`
    protected def parserSettings: ParserSettings =
      ParserSettings(system).withStrictLineParsing(newLine == "\r\n")

    def newParserStage(requestMethod: HttpMethod = GET) = {
      val parser = new HttpResponseParser(parserSettings, HttpHeaderParser(parserSettings, system.log))
      parser.setContextForNextResponse(HttpResponseParser.ResponseContext(requestMethod, None))

      // Note that this GraphStage mutates the HttpMessageParser instance, use with caution.
      new GraphStage[FlowShape[SessionBytes, ResponseOutput]] {
        val in: Inlet[SessionBytes] = Inlet("HttpResponseParser.in")
        val out: Outlet[ResponseOutput] = Outlet("HttpResponseParser.out")
        override val shape: FlowShape[SessionBytes, ResponseOutput] = FlowShape(in, out)

        override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
          new GraphStageLogic(shape) with InHandler with OutHandler {
            override def onPush(): Unit = handleParserOutput(parser.parseSessionBytes(grab(in)))
            override def onPull(): Unit = handleParserOutput(parser.onPull())

            override def onUpstreamFinish(): Unit =
              if (parser.onUpstreamFinish()) completeStage()
              else if (isAvailable(out)) handleParserOutput(parser.onPull())

            private def handleParserOutput(output: ResponseOutput): Unit = {
              output match {
                case StreamEnd    => completeStage()
                case NeedMoreData => pull(in)
                case x            => push(out, x)
              }
            }

            setHandlers(in, out, this)
          }
      }

    }

    private def compactEntity(entity: ResponseEntity): Future[ResponseEntity] =
      entity match {
        case x: HttpEntity.Chunked => compactEntityChunks(x.chunks).fast.map(compacted => x.copy(chunks = compacted))
        case _                     => entity.toStrict(awaitAtMost)
      }

    private def compactEntityChunks(data: Source[ChunkStreamPart, Any]): Future[Source[ChunkStreamPart, Any]] =
      data.limit(100000).runWith(Sink.seq)
        .fast.map(source(_: _*))
        .fast.recover { case _: NoSuchElementException => source() }

    def prep(response: String) = response.stripMarginWithNewline(newLine)

    /** The chunked coding requires CRLF line ends whatever the line ends of the status line and header fields */
    def crlf(chunks: String) = chunks.stripMarginWithNewline("\r\n")

    def source[T](elems: T*): Source[T, NotUsed] = Source(elems.toList)
  }
}

class ResponseParserCRLFSpec extends ResponseParserSpec("CRLF", "\r\n") {
  "The HTTP/1.1 response parser" should {
    "keep Early Hints and Continue on the same pending request" in {
      val settings = ParserSettings(system)
      val parser = new HttpResponseParser(settings, HttpHeaderParser(settings, system.log))
      val continue = Promise[Unit]()
      parser.setContextForNextResponse(HttpResponseParser.ResponseContext(POST, Some(continue)))

      // Parsing returns synchronously, so each check observes the gate after that response was consumed.
      def accept(message: String): ResponseOutput =
        parser.parseSessionBytes(SessionBytes(TLSPlacebo.dummySession, ByteString(message, "ASCII")))

      accept("HTTP/1.1 103 Early Hints\r\nLink: </preview.css>; rel=preload\r\n\r\n") shouldBe NeedMoreData
      continue.future.value shouldBe None

      accept("HTTP/1.1 100 Continue\r\n\r\n") shouldBe NeedMoreData
      continue.future.value shouldBe Some(scala.util.Success(()))

      val response = accept(
        "HTTP/1.1 200 OK\r\nContent-Length: 8\r\nLink: </final.css>; rel=preload\r\n\r\naccepted") match {
        case finalResponse: ResponseStart => finalResponse
        case other                        => fail(s"Expected a final response, got $other")
      }
      response.statusCode shouldBe OK
      response.protocol shouldBe `HTTP/1.1`
      response.headers.filter(_.is("link")).map(_.value) shouldBe List("</final.css>; rel=preload")
      val expectedEntity = HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString("accepted"))
      response.createEntity shouldBe StrictEntityCreator(expectedEntity)
      parser.onPull() shouldBe MessageEnd
    }

    // the reads up to one that holds `dataSize` bytes of entity data and at least `otherSize` other bytes
    def readsWithEntityData(dataSize: Int, otherSize: Int): Seq[(String, Seq[ByteString])] = {
      val data = "d" * dataSize
      val other = "o" * otherSize
      def chunk(data: String) = s"${data.length.toHexString}\r\n$data\r\n"
      Seq(
        "a chunk" -> Seq(
          "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n",
          chunk(data) + chunk(other)),
        "the start of a fixed-length body" -> Seq(
          s"HTTP/1.1 200 OK\r\nX-Other: $other\r\nContent-Length: ${dataSize + 1}\r\n\r\n$data"),
        "the end of a fixed-length body" -> Seq(
          s"HTTP/1.1 200 OK\r\nContent-Length: ${dataSize + 1}\r\n\r\nd",
          s"${data}HTTP/1.1 200 OK\r\nX-Other: $other\r\n\r\n"),
        "the start of a close-delimited body" -> Seq(
          s"HTTP/1.1 200 OK\r\nX-Other: $other\r\n\r\n$data")).map {
        case (kind, reads) => kind -> reads.map(ByteString(_))
      }
    }

    // the first entity data that is parsed from the last of the reads
    def entityData(reads: Seq[ByteString]): ByteString = {
      val settings = ParserSettings(system)
      val parser = new HttpResponseParser(settings, HttpHeaderParser(settings, system.log))
      parser.setContextForNextResponse(HttpResponseParser.ResponseContext(GET, None))
      def parse(read: ByteString): Seq[ResponseOutput] =
        Iterator.iterate(parser.parseBytes(read))(_ => parser.onPull()).takeWhile(_ != NeedMoreData).toVector
      reads.map(parse).last.collectFirst {
        case EntityPart(data)                       => data
        case EntityChunk(HttpEntity.Chunk(data, _)) => data
      }.get
    }

    for ((kind, reads) <- readsWithEntityData(dataSize = 1000, otherSize = 500))
      s"not copy the data of $kind that makes up at least half of a read" in {
        val data = entityData(reads)
        data shouldBe ByteString("d" * 1000)
        data.asByteBuffersUnsafe.map(_.array eq reads.last.toArrayUnsafe()) shouldBe Seq(true)
      }

    for ((kind, reads) <- readsWithEntityData(dataSize = 1000, otherSize = 1001))
      s"not let the data of $kind that makes up less than half of a read keep the read alive" in {
        val data = entityData(reads)
        data shouldBe ByteString("d" * 1000)
        data.asByteBuffersUnsafe.map(_.array.length) shouldBe Seq(1000)
      }
  }
}

class ResponseParserLFSpec extends ResponseParserSpec("LF", "\n")
