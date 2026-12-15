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

import org.apache.pekko
import pekko.NotUsed
import pekko.http.scaladsl.settings.ParserSettings
import pekko.http.scaladsl.util.FastFuture
import pekko.stream.TLSProtocol._

import scala.concurrent.{ Await, Future }
import scala.concurrent.duration._
import org.scalatest.matchers.Matcher
import pekko.util.ByteString
import pekko.stream.scaladsl._
import pekko.stream.{ Attributes, FlowShape, Inlet, Outlet }
import pekko.http.scaladsl.util.FastFuture._
import pekko.http.impl.util._
import pekko.http.scaladsl.model._
import headers._
import MediaTypes._
import HttpMethods._
import HttpProtocols._
import StatusCodes._
import HttpEntity._
import ParserOutput._
import pekko.http.scaladsl.model.MediaType.WithOpenCharset
import pekko.http.scaladsl.settings.ParserSettings.ConflictingContentTypeHeaderProcessingMode
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }
import pekko.testkit._

abstract class ResponseParserSpec(mode: String, newLine: String) extends PekkoSpecWithMaterializer(
      """
     pekko.http.parsing.max-response-reason-length = 21
  """) {
  import system.dispatcher

  val ServerOnTheMove = StatusCodes.custom(331, "Server on the move")
  val TotallyUnrecognized = StatusCodes.custom(456, "Totally unrecognized")

  s"The response parsing logic should (mode: $mode)" should {
    "properly parse" should {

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

      "status reason: keep obs-text in an unknown status reason, one char per octet" in new Test {
        // RFC 9112 section 4: reason-phrase = 1*( HTAB / SP / VCHAR / obs-text ). An octet above 0x7F used to be
        // sign-extended to a char above 0xFF, which the status model rejects, so the whole response failed
        def parseReason(reasonBytes: ByteString): StatusCode = {
          val parser = newParserStage(GET)
          val output = collectBlocking(Source.single(SessionBytes(TLSPlacebo.dummySession,
            ByteString("HTTP/1.1 299 ") ++ reasonBytes ++ ByteString(
              s"${newLine}Content-Length: 0${newLine}${newLine}")))
            .via(parser).collect { case ResponseStart(status, _, _, _, _, _) => status })
          output.size shouldBe 1
          output.head
        }
        // ISO-8859-1 'Café'
        parseReason(ByteString("Caf") ++ ByteString(0xE9.toByte)).reason shouldBe "Caf\u00e9"
        // UTF-8 'Café' is not decoded: a client should ignore the reason, so its octets are only carried over
        parseReason(ByteString("Caf") ++ ByteString(0xC3.toByte, 0xA9.toByte)).reason shouldBe "Caf\u00c3\u00a9"
      }

      // http://tools.ietf.org/html/rfc7230#section-3.3.3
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

      // http://tools.ietf.org/html/rfc7230#section-3.3.3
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

      "a 205 response to HEAD without waiting for framing" in new Test {
        "HTTP/1.1 205 Reset Content\n\n" should parseTo(HEAD, HttpResponse(ResetContent))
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
        // A client must understand the class of any status code, as indicated by the first digit, and
        // treat an unrecognized status code as being equivalent to the x00 status code of that class
        // https://tools.ietf.org/html/rfc7231#section-6
        """HTTP/1.1 456 Totally unrecognized
          |Content-Length: 0
          |
          |""" should parseTo(HttpResponse(TotallyUnrecognized))
        closeAfterResponseCompletion shouldEqual Seq(false)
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

      "a response with several conflicting Content-Type headers with conflicting-content-type-header-processing-mode = first" in new Test {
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

      "a response with several conflicting Content-Type headers with conflicting-content-type-header-processing-mode = last" in new Test {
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

      "a response with several conflicting Content-Type headers with conflicting-content-type-header-processing-mode = no-content-type" in new Test {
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

      "message end" in new Test {
        Seq(
          prep(start),
          crlf("""0
            |
            |""")) should generalRawMultiParseTo(
          Right(baseResponse.withEntity(Chunked(`application/pdf`, source(LastChunk)))))
        closeAfterResponseCompletion shouldEqual Seq(false)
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

      "a too-long response status reason" in new Test {
        Seq("HTTP/1.1 204 12345678", s"90123456789012${newLine}") should generalMultiParseTo(Left(
          MessageStartError(400: StatusCode,
            ErrorInfo("Response reason phrase exceeds the configured limit of 21 characters"))))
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
    }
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
      x.right.map(new StrictEqualHttpResponse(_))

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
          case (Seq(x @ (MessageStartError(_, _) | EntityStreamError(_))), tail) =>
            tail.runWith(Sink.ignore)
            Left(x)
        }.concatSubstreams

    def collectBlocking[T](source: Source[T, Any]): Seq[T] =
      Await.result(source.limit(100000).runWith(Sink.seq), 2000.millis.dilated)

    protected def parserSettings: ParserSettings = ParserSettings(system)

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

class ResponseParserCRLFSpec extends ResponseParserSpec("CRLF", "\r\n")

class ResponseParserLFSpec extends ResponseParserSpec("LF", "\n")
