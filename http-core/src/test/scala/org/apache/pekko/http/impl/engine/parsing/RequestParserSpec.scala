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

import scala.concurrent.Future
import scala.concurrent.duration._
import com.typesafe.config.{ Config, ConfigFactory }
import pekko.util.ByteString
import pekko.actor.ActorSystem
import pekko.stream.scaladsl._
import pekko.stream.TLSProtocol._
import org.scalatest.matchers.Matcher
import org.scalatest.BeforeAndAfterAll
import pekko.http.scaladsl.settings.{ ParserSettings, WebSocketSettings }
import pekko.http.IllegalRequestContext
import pekko.http.impl.engine.parsing.ParserOutput._
import pekko.http.impl.settings.WebSocketSettingsImpl
import pekko.http.impl.util._
import pekko.http.scaladsl.model.ContentTypes.{ `text/plain(UTF-8)`, NoContentType }
import pekko.http.scaladsl.model.HttpEntity._
import pekko.http.scaladsl.model.HttpMethods._
import pekko.http.scaladsl.model.HttpProtocols._
import pekko.http.scaladsl.model.MediaType.{ WithFixedCharset, WithOpenCharset }
import pekko.http.scaladsl.model.MediaTypes._
import pekko.http.scaladsl.model.RequestEntityAcceptance.Expected
import pekko.http.scaladsl.model.StatusCodes._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.settings.ParserSettings.ConflictingContentTypeHeaderProcessingMode
import pekko.http.scaladsl.util.FastFuture
import pekko.http.scaladsl.util.FastFuture._
import pekko.testkit._
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

abstract class RequestParserSpec(mode: String, newLine: String) extends AnyFreeSpec with Matchers
    with BeforeAndAfterAll {
  val testConf: Config = ConfigFactory.parseString("""
    pekko.event-handlers = ["org.apache.pekko.testkit.TestEventListener"]
    pekko.loglevel = WARNING
    pekko.http.parsing.max-header-value-length = 32
    pekko.http.parsing.max-uri-length = 40
    pekko.http.parsing.max-content-length = infinite""")
  implicit val system: ActorSystem = ActorSystem(getClass.getSimpleName, testConf)
  import system.dispatcher

  val BOLT = HttpMethod.custom("BOLT", safe = false, idempotent = true, requestEntityAcceptance = Expected,
    contentLengthAllowed = true)

  s"The request parsing logic should (mode: $mode)" - {
    "properly parse a request" - {
      "with no headers and no body" in new Test {
        """GET / HTTP/1.0
          |
          |""" should parseTo(HttpRequest(protocol = `HTTP/1.0`))
        closeAfterResponseCompletion shouldEqual Seq(true)
      }

      "with no headers and no body but remaining content" in new Test {
        Seq("""GET / HTTP/1.0
          |
          |POST /foo HTTP/1.0
          |
          |TRA""") /* beginning of TRACE request */ should generalMultiParseTo(
          Right(HttpRequest(GET, "/", protocol = `HTTP/1.0`)),
          Right(HttpRequest(POST, "/foo", protocol = `HTTP/1.0`)),
          Left(MessageStartError(StatusCodes.BadRequest, ErrorInfo("Illegal HTTP message start"))))
        closeAfterResponseCompletion shouldEqual Seq(true, true)
      }

      "with one header" in new Test {
        """GET / HTTP/1.1
          |Host: example.com
          |
          |""" should parseTo(HttpRequest(headers = List(Host("example.com"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      // RFC 9112 section 2.2: ignore at least one empty line received prior to the request line.
      // The inputs of these cases are not passed through `prep`, so that they keep their exact line ends in both
      // line-ending variants.
      "with an empty line before the request line" in new Test {
        Seq("\r\nGET / HTTP/1.1\r\nHost: example.com\r\n\r\n") should rawMultiParseTo(
          HttpRequest(headers = List(Host("example.com"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with an empty line after the body of the request before it" in new Test {
        val input = "POST /first HTTP/1.1\r\nHost: x\r\nContent-Length: 3\r\n\r\nabc" +
          "\r\nGET /second HTTP/1.1\r\nHost: x\r\n\r\n" +
          "\r\nGET /third HTTP/1.1\r\nHost: x\r\n\r\n"
        val expected = Seq(
          HttpRequest(POST, "/first", List(Host("x")), HttpEntity(ByteString("abc"))),
          HttpRequest(GET, "/second", List(Host("x"))),
          HttpRequest(GET, "/third", List(Host("x"))))
        Seq(input) should rawMultiParseTo(expected: _*)

        // the requests and errors, without the entity parts, which depend on where the input is split
        def startsAndErrors(input: Seq[String]): Seq[Any] = parseAll(input).collect {
          case start: RequestStart => start.uri.path.toString
          case error: ErrorOutput  => error
        }
        val paths = Seq("/first", "/second", "/third")
        for (ix <- 1 until input.length)
          withClue(s"split at $ix: ")(startsAndErrors(Seq(input.take(ix), input.drop(ix))) shouldEqual paths)
        withClue("split everywhere: ")(startsAndErrors(input.map(_.toString)) shouldEqual paths)
      }

      "with a bare LF as the empty line before the request line when `strict-line-parsing = off`" in new Test {
        override protected def parserSettings: ParserSettings = super.parserSettings.withStrictLineParsing(false)
        Seq("\nGET / HTTP/1.1\r\nHost: example.com\r\n\r\n") should rawMultiParseTo(
          HttpRequest(headers = List(Host("example.com"))))
      }

      "and end without an error when the connection is closed after an empty line" in new Test {
        for (input <- Seq(Seq("\r\n"), Seq("GET / HTTP/1.1\r\nHost: x\r\n\r\n\r\n"),
            Seq("GET / HTTP/1.1\r\nHost: x\r\n\r\n", "\r", "\n")))
          parseAll(input).collect { case error: ErrorOutput => error } shouldBe empty
      }

      "distinguish an explicitly empty Accept field from an absent one" in new Test {
        Seq(
          """GET /catalog/empty HTTP/1.1
            |Host: example.com
            |Accept:
            |
            |""",
          """GET /catalog/absent HTTP/1.1
            |Host: example.com
            |
            |""") should multiParseTo(
          HttpRequest(GET, "/catalog/empty", headers = List(Host("example.com"), Accept(Seq.empty))),
          HttpRequest(GET, "/catalog/absent", headers = List(Host("example.com"))))
      }

      "distinguish an empty query from an absent query in origin-form" in new Test {
        val input = Seq("/search?", "/search").map { target =>
          prep(s"""GET $target HTTP/1.1
                  |Host: example.com
                  |
                  |""")
        }
        val targets = multiParse(newParser)(input).map(_.map { parsed =>
          val uri = parsed.req.uri
          (uri.path.toString, uri.rawQueryString)
        })
        targets shouldBe Seq(Right(("/search", Some(""))), Right(("/search", None)))
      }

      "with absolute uri in request-target" in new Test {
        """GET http://127.0.0.1:8080/hello HTTP/1.1
          |Host: 127.0.0.1:8080
          |
          |""" should parseTo(HttpRequest(uri = "http://127.0.0.1:8080/hello", headers = List(Host("127.0.0.1", 8080))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with an empty port in the Host header and in an absolute request-target" in new Test {
        """GET / HTTP/1.1
          |Host: example.com:
          |
          |""" should parseTo(HttpRequest(headers = List(Host("example.com"))))
        closeAfterResponseCompletion shouldEqual Seq(false)

        """GET http://example.com:/hello HTTP/1.1
          |Host: example.com:
          |
          |""" should parseTo(HttpRequest(uri = "http://example.com/hello", headers = List(Host("example.com"))))
        closeAfterResponseCompletion shouldEqual Seq(false, false)
      }

      // RFC 6455 section 4.2.1: the opening handshake is "an HTTP/1.1 or higher GET request" with a Host header field
      "and offer a WebSocket upgrade for an HTTP/1.1 handshake but not for an HTTP/1.0 one" in new Test {
        def upgradeOffered(requestLineAndHost: String): Boolean = {
          val handshake = "Upgrade: websocket\nConnection: Upgrade\n" +
            "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\nSec-WebSocket-Version: 13\n\n"
          parseAll(Seq(prep(requestLineAndHost + handshake))).headOption match {
            case Some(start: RequestStart) =>
              val offered = start.attributes.contains(AttributeKeys.webSocketUpgrade)
              // the upgrade is also passed on as the first header
              start.headers.headOption.exists(_.isInstanceOf[ws.WebSocketUpgrade]) shouldBe offered
              offered
            case other => fail(s"Expected one request but got $other")
          }
        }

        upgradeOffered("GET /chat HTTP/1.1\nHost: server.example.com\n") shouldBe true
        upgradeOffered("GET /chat HTTP/1.0\nHost: server.example.com\n") shouldBe false
        upgradeOffered("GET /chat HTTP/1.0\n") shouldBe false
      }

      if (mode == "CRLF") {
        "keep the first HTTP/1.0 Connection field and honor a later keep-alive option" in new Test {
          """GET / HTTP/1.0
            |Connection: example-a
            |Connection: keep-alive
            |
            |""" should parseTo(
            HttpRequest(headers = List(Connection("example-a")), protocol = `HTTP/1.0`))
          closeAfterResponseCompletion shouldEqual Seq(false)
        }
      }

      "with 3 headers and a body" in new Test {
        """POST /resource/yes HTTP/1.0
          |User-Agent: curl/7.19.7 xyz
          |Connection:keep-alive
          |Content-Type: text/plain; charset=UTF-8
          |Content-length:    17
          |
          |Shake your BOODY!""" should parseTo {
          HttpRequest(POST, "/resource/yes", List(`User-Agent`("curl/7.19.7 xyz"), Connection("keep-alive")),
            "Shake your BOODY!", `HTTP/1.0`)
        }
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      for ((protocol, active) <- Seq(`HTTP/1.0` -> false, `HTTP/1.1` -> true)) {
        s"apply the 100-continue expectation policy to a ${protocol.value} POST" in new Test {
          val expectation = Expect.`100-continue`
          s"""POST /expect ${protocol.value}
             |Host: example.com
             |$expectation
             |Content-Type: application/octet-stream
             |Content-Length: 4
             |
             |body""" should parseTo(
            HttpRequest(POST, "/expect", List(Host("example.com"), expectation),
              HttpEntity(ContentTypes.`application/octet-stream`, ByteString("body")), protocol))
          continueExpectations shouldBe Seq(active)
        }
      }

      "with a QUERY method and a body" in new Test {
        """QUERY /search HTTP/1.1
          |Host: example.com
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 9
          |
          |find cats""" should parseTo {
          HttpRequest(QUERY, "/search", List(Host("example.com")),
            HttpEntity(`text/plain(UTF-8)`, "find cats"))
        }
      }

      "with 3 headers, a body and remaining content" in new Test {
        """POST /resource/yes HTTP/1.0
          |User-Agent: curl/7.19.7 xyz
          |Connection:keep-alive
          |Content-length:    17
          |
          |Shake your BOODY!GET / HTTP/1.0
          |
          |""" should parseTo(
          HttpRequest(POST, "/resource/yes", List(`User-Agent`("curl/7.19.7 xyz"), Connection("keep-alive")),
            "Shake your BOODY!".getBytes, `HTTP/1.0`),
          HttpRequest(protocol = `HTTP/1.0`))
        closeAfterResponseCompletion shouldEqual Seq(false, true)
      }

      // the header value cache must not change how a folded line is read: a value that was cached from an earlier,
      // unfolded line (or is predefined) still continues on the next line if that line starts with whitespace
      "with a multi-line header whose first line is a cached value" in new Test {
        Seq(
          """GET /a HTTP/1.1
            |Host: x
            |User-Agent: curl/7.19.7
            |
            |""",
          """GET /b HTTP/1.1
            |Host: x
            |User-Agent: curl/7.19.7
            | abc
            |
            |""") should multiParseTo(
          HttpRequest(GET, "/a", List(Host("x"), `User-Agent`("curl/7.19.7"))),
          HttpRequest(GET, "/b", List(Host("x"), `User-Agent`("curl/7.19.7 abc"))))
      }

      "with a multi-line header whose first line is a predefined value" in new Test {
        """GET / HTTP/1.1
          |Host: x
          |Accept: */*
          | , text/html
          |
          |""" should parseTo(
          HttpRequest(GET, "/", List(Host("x"), Accept(MediaRanges.`*/*`, MediaTypes.`text/html`))))
      }

      "with multi-line headers" in new Test {
        """DELETE /abc HTTP/1.0
          |User-Agent: curl/7.19.7
          | abc
          |    xyz
          |Accept: */*
          |Connection: close,
          | fancy
          |
          |""" should parseTo {
          HttpRequest(DELETE, "/abc",
            List(`User-Agent`("curl/7.19.7 abc xyz"), Accept(MediaRanges.`*/*`),
              Connection("close", "fancy")), protocol = `HTTP/1.0`)
        }
        closeAfterResponseCompletion shouldEqual Seq(true)
      }

      "byte-by-byte" in new Test {
        prep {
          """PUT /resource/yes HTTP/1.1
            |Content-length:    4
            |Host: x
            |
            |ABCDPATCH"""
        }.toCharArray.map(_.toString).toSeq should generalRawMultiParseTo(
          Right(HttpRequest(PUT, "/resource/yes", List(Host("x")), "ABCD".getBytes)),
          Left(MessageStartError(400, ErrorInfo("Illegal HTTP message start"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with a custom HTTP method" in new Test {
        override protected def parserSettings: ParserSettings =
          super.parserSettings.withCustomMethods(BOLT)

        """BOLT / HTTP/1.0
          |
          |""" should parseTo(HttpRequest(BOLT, "/", protocol = `HTTP/1.0`))
        closeAfterResponseCompletion shouldEqual Seq(true)
      }

      // QUERY has a first-byte fast path: other methods starting with 'Q', including ones that share a prefix
      // with QUERY, must still fall back to the custom method lookup
      for (name <- Seq("QUOTE", "QUERYX")) {
        val method = HttpMethod.custom(name, safe = false, idempotent = false, requestEntityAcceptance = Expected,
          contentLengthAllowed = true)
        s"with a custom HTTP method starting with 'Q': $name" in new Test {
          override protected def parserSettings: ParserSettings =
            super.parserSettings.withCustomMethods(method)

          s"""$name / HTTP/1.1
            |Host: example.com
            |
            |""" should parseTo(HttpRequest(method, "/", List(Host("example.com"))))
        }
      }

      "with several identical `Content-Type` headers" in new Test {
        """GET /data HTTP/1.1
          |Host: x
          |Content-Type: application/pdf
          |Content-Type: application/pdf
          |Content-Length: 0
          |
          |""" should parseTo(HttpRequest(GET, "/data", List(Host("x")), HttpEntity.empty(`application/pdf`)))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with several conflicting `Content-Type` headers with conflicting-content-type-header-processing-mode = first" in
      new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withConflictingContentTypeHeaderProcessingMode(
            ConflictingContentTypeHeaderProcessingMode.First)
        """GET /data HTTP/1.1
          |Host: x
          |Content-Type: application/pdf
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 0
          |
          |""" should parseTo(HttpRequest(GET, "/data", List(Host("x"), `Content-Type`(`text/plain(UTF-8)`)),
          HttpEntity.empty(`application/pdf`)))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with several conflicting `Content-Type` headers with conflicting-content-type-header-processing-mode = last" in
      new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withConflictingContentTypeHeaderProcessingMode(
            ConflictingContentTypeHeaderProcessingMode.Last)
        """GET /data HTTP/1.1
          |Host: x
          |Content-Type: application/pdf
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 0
          |
          |""" should parseTo(HttpRequest(GET, "/data", List(Host("x"), `Content-Type`(`application/pdf`)),
          HttpEntity.empty(`text/plain(UTF-8)`)))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with several conflicting `Content-Type` headers with conflicting-content-type-header-processing-mode = no-content-type" in
      new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withConflictingContentTypeHeaderProcessingMode(
            ConflictingContentTypeHeaderProcessingMode.NoContentType)
        """GET /data HTTP/1.1
          |Host: x
          |Content-Type: application/pdf
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 0
          |
          |""" should parseTo(HttpRequest(GET, "/data",
          List(Host("x"), `Content-Type`(`application/pdf`), `Content-Type`(`text/plain(UTF-8)`)),
          HttpEntity.empty(NoContentType)))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with a request target starting with a double-slash" in new Test {
        """GET //foo HTTP/1.0
          |
          |""" should parseTo(HttpRequest(GET, Uri("http://x//foo").toHttpRequestTargetOriginForm,
          protocol = `HTTP/1.0`))
        closeAfterResponseCompletion shouldEqual Seq(true)
      }

      "with additional fields in Strict-Transport-Security header" in new Test {
        """GET /hsts HTTP/1.1
          |Host: x
          |Strict-Transport-Security: max-age=1; preload; dummy
          |
          |""" should parseTo(HttpRequest(
          GET,
          "/hsts",
          headers = List(Host("x"), `Strict-Transport-Security`(1, None)),
          protocol = `HTTP/1.1`))

        """GET /hsts HTTP/1.1
          |Host: x
          |Strict-Transport-Security: max-age=1; dummy; preload
          |
          |""" should parseTo(HttpRequest(
          GET,
          "/hsts",
          headers = List(Host("x"), `Strict-Transport-Security`(1, None)),
          protocol = `HTTP/1.1`))
      }
    }

    "properly parse a request that arrives in small pieces" - {
      "when it is split at any position" in new Test {
        val input = prep("""GET /abc?d=e%20f HTTP/1.1
          |Host: x
          |Foo: a: b
          |\tc
          | d
          |Empty:
          |User-Agent: pip\u00e4\u00f6
          |Foo: a: b
          |
          |GET /next HTTP/1.1
          |Host: x
          |
          |""".replace("\\t", "\t"))
        val outputs = parseAll(Seq(input))
        outputs.collect { case start: RequestStart => start.uri.path.toString } shouldEqual Seq("/abc", "/next")
        outputs.collect { case start: RequestStart => start.headers }.head should contain(RawHeader("Foo", "a: b c d"))

        for (ix <- 1 until input.length)
          withClue(s"split at $ix: ")(
            withoutEntityCreators(parseAll(Seq(input.take(ix), input.drop(ix)))) shouldEqual
            withoutEntityCreators(outputs))
        withClue("split everywhere: ")(
          withoutEntityCreators(parseAll(input.map(_.toString))) shouldEqual withoutEntityCreators(outputs))
      }

      // The time to parse these used to grow with the square of their length, because every read started again at the
      // beginning of the line. They are long enough for that to exceed the time allowed here, while looking at every
      // byte a fixed number of times takes a fraction of it.
      "with a long request target" in new Test {
        override val awaitAtMost = 10000.millis.dilated
        override def parserSettings: ParserSettings = super.parserSettings.withMaxUriLength(400000)

        val target = "/" + "a" * 200000
        val outputs = parseInSingleBytes("G", prep(s"ET $target HTTP/1.1\nHost: x\n\n"))
        outputs.collect { case start: RequestStart => start.uri.path.toString } shouldEqual Seq(target)
        outputs.collect { case error: ErrorOutput => error } shouldBe empty
      }

      for ((name, filler) <- Seq("a long header value" -> "a", "a header value of many folded lines" -> "a\r\n "))
        s"with $name" in new Test {
          override val awaitAtMost = 10000.millis.dilated
          override def parserSettings: ParserSettings = super.parserSettings.withMaxHeaderValueLength(400000)

          val value = filler * (200000 / filler.length) + "a"
          val outputs = parseInSingleBytes(prep("GET / HTTP/1.1\nHost: x\n"), prep(s"Foo: $value\n\n"))
          outputs.collect { case start: RequestStart => start.headers } shouldEqual Seq(
            List(Host("x"), RawHeader("Foo", value.replace("\r\n ", " "))))
          outputs.collect { case error: ErrorOutput => error } shouldBe empty
        }

      "and stop at the limits" in new Test {
        // the limit is reported as soon as it is exceeded, the line does not have to end for that
        for ((head, rest, error) <- Seq(
            ("GET /", "a" * 40, "URI length exceeds the configured limit of 40 characters"),
            ("GET / HTTP/1.1\r\nFoo: ", "a" * 34, "HTTP header value exceeds the configured limit of 32 characters"),
            ("GET / HTTP/1.1\r\n", "a" * 65, "HTTP header name exceeds the configured limit of 64 characters")))
          withClue(s"$error: ") {
            val errors = parseInSingleBytes(head, rest).collect { case error: MessageStartError => error.info }
            errors.map(_.summary) shouldEqual Seq(error)
          }
      }

      "and reject an illegal character in a header value" in new Test {
        val errors = parseInSingleBytes(prep("GET / HTTP/1.1\nHost: x\n"), prep("Foo: a\u0000b\n\n"))
          .collect { case error: MessageStartError => error.info }
        errors.map(_.summary) shouldEqual Seq("Illegal character '\\u0000' in header value")
      }
    }

    "properly parse a chunked request" - {
      val start =
        """PATCH /data HTTP/1.1
          |Transfer-Encoding: chunked
          |Connection: lalelu
          |Content-Type: application/pdf
          |Host: ping
          |
          |"""
      val baseRequest = HttpRequest(PATCH, "/data", List(Connection("lalelu"), Host("ping")))

      "request start" in new Test {
        Seq(start, "rest") should generalMultiParseTo(
          Right(baseRequest.withEntity(HttpEntity.Chunked(`application/pdf`, source()))),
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
            |A
            |0123456789"""),
          crlf("""
            |0
            |
            |""")) should generalRawMultiParseTo(
          Right(baseRequest.withEntity(Chunked(`application/pdf`,
            source(
              Chunk(ByteString("abc")),
              Chunk(ByteString("0123456789ABCDEF"), "some=stuff;bla"),
              Chunk(ByteString("0123456789ABCDEF"), "foo=bar"),
              Chunk(ByteString("0123456789"), ""),
              LastChunk)))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "message chunk with a size as long as the limit" in new Test {
        Seq(prep(start) + ("0" * 135) + "3" + (" " * 136) + "\r\nabc\r\n0\r\n\r\n") should generalRawMultiParseTo(
          Right(baseRequest.withEntity(Chunked(`application/pdf`, source(Chunk(ByteString("abc")), LastChunk)))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "message chunk when max-chunk-ext-length is Int.MaxValue" in new Test {
        override def parserSettings: ParserSettings = super.parserSettings.withMaxChunkExtLength(Int.MaxValue)
        Seq(prep(start) + "3\r\nabc\r\n0\r\n\r\n") should generalRawMultiParseTo(
          Right(baseRequest.withEntity(Chunked(`application/pdf`, source(Chunk(ByteString("abc")), LastChunk)))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "message chunk with every form of chunk extension" in new Test {
        // a name only, a token value, a quoted value holding `;`, `=` and an escaped quote, and whitespace around `;`
        // and `=`; the extensions are handed on as they were received
        val extensions = Seq(
          "a",
          "a=b",
          "a;b=c;d",
          """a="b; c=d \"e\" f"""",
          """a="b\\c"""",
          """a="";b""",
          " a\t=\tb ; c = \"d\" ")
        for (extension <- extensions)
          withClue(s"extension '$extension': ") {
            Seq(prep(start) + s"3;$extension\r\nabc\r\n0\r\n\r\n") should generalRawMultiParseTo(
              Right(baseRequest.withEntity(Chunked(`application/pdf`,
                source(Chunk(ByteString("abc"), extension), LastChunk)))))
          }
      }

      "message end" in new Test {
        Seq(
          prep(start),
          crlf("""0
            |
            |""")) should generalRawMultiParseTo(
          Right(baseRequest.withEntity(Chunked(`application/pdf`, source(LastChunk)))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with incorrect but harmless whitespace after chunk size" in new Test {
        Seq(
          prep(start),
          crlf(s"""|0${"  " /* explicit trailing spaces */}
              |
              |""")) should generalRawMultiParseTo(
          Right(baseRequest.withEntity(Chunked(`application/pdf`, source(LastChunk)))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "message end with extension and trailer" in new Test {
        Seq(
          prep(start),
          crlf("""000;nice=true
            |Foo: pip
            | apo
            |Bar: xyz
            |
            |""")) should generalRawMultiParseTo(
          Right(baseRequest.withEntity(Chunked(
            `application/pdf`,
            source(LastChunk("nice=true", List(RawHeader("Foo", "pip apo"), RawHeader("Bar", "xyz"))))))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "message end with trailer CRLF split across chunks" in new Test {
        Seq(prep(start), "0\r\nFoo: pip\r", "\n\r", "\n") should generalRawMultiParseTo(
          Right(baseRequest.withEntity(Chunked(
            `application/pdf`,
            source(LastChunk("", List(RawHeader("Foo", "pip"))))))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a chunked body that is split at any position" in new Test {
        val body = "3\r\nabc\r\n" +
          "004 \t;a ; b=c;d = \"e;\\\"f\\\\\" \r\n\r\n\r\n\r\n" +
          "0;last\r\nFoo: pip\r\n apo\r\nBar: xyz\r\n\r\n"
        val expected = Seq(
          Right(baseRequest.withEntity(Chunked(`application/pdf`,
            source(
              Chunk(ByteString("abc")),
              Chunk(ByteString("\r\n\r\n"), "a ; b=c;d = \"e;\\\"f\\\\\" "),
              LastChunk("last", List(RawHeader("Foo", "pip apo"), RawHeader("Bar", "xyz"))))))),
          Right(HttpRequest(uri = "/next", headers = List(Host("x")))))
        val input = body + "GET /next HTTP/1.1\r\nHost: x\r\n\r\n"

        for (ix <- 0 to body.length)
          withClue(s"split at $ix: ") {
            Seq(prep(start) + input.take(ix), input.drop(ix)) should generalRawMultiParseTo(expected: _*)
          }
        withClue("split everywhere: ") {
          (prep(start) +: input.map(_.toString)) should generalRawMultiParseTo(expected: _*)
        }
      }

      // The time to parse the two bodies below used to grow with (at least) the square of their length, because every
      // read started again at the chunk size. They are long enough for that to exceed the time allowed here by far,
      // while going on from where the last read ended takes a fraction of it.
      "a long chunk line and chunk data that arrive in single bytes" in new Test {
        override val awaitAtMost = 10000.millis.dilated
        override def parserSettings: ParserSettings = super.parserSettings.withMaxChunkExtLength(10000)

        val extension = "a=" + "b" * 9998
        val data = "z" * 10000
        val input = "0" * 10000 + s"2710;$extension\r\n$data\r\n0\r\n\r\n"
        val outputs = parseInSingleBytes(prep(start), input)
        outputs.collect { case EntityChunk(chunk) => chunk } shouldEqual Seq(
          Chunk(ByteString(data), extension), LastChunk)
        outputs.collect { case error: ErrorOutput => error } shouldBe empty
      }

      "a long trailer line that arrives in single bytes" in new Test {
        override val awaitAtMost = 10000.millis.dilated
        override def parserSettings: ParserSettings = super.parserSettings.withMaxHeaderValueLength(200000)

        val outputs = parseInSingleBytes(prep(start), "0\r\nFoo: " + "a" * 100000 + "\r\n\r\n")
        outputs.collect { case EntityChunk(chunk: LastChunk) => chunk.trailer } shouldEqual Seq(
          List(RawHeader("Foo", "a" * 100000)))
        outputs.collect { case error: ErrorOutput => error } shouldBe empty
      }

      "a long trailer section that arrives in single bytes" in new Test {
        override val awaitAtMost = 10000.millis.dilated
        override def parserSettings: ParserSettings = super.parserSettings.withMaxHeaderCount(5000)

        val outputs = parseInSingleBytes(prep(start), "0\r\n" + "Foo: a\r\n" * 5000 + "\r\n")
        outputs.collect { case EntityChunk(chunk: LastChunk) => chunk.trailer.size } shouldEqual Seq(5000)
        outputs.collect { case error: ErrorOutput => error } shouldBe empty
      }

      "stop parsing a request that has more chunks than the configured limit" in new Test {
        override protected def parserSettings: ParserSettings = super.parserSettings.withMaxChunkCount(2)

        val input = prep(start) +
          crlf("""1
            |a
            |1
            |b
            |1
            |c
            |0
            |
            |""")
        // collect the raw parser output: nothing must be emitted after the error, in particular no further chunk
        val outputs =
          Source.single(SessionBytes(TLSPlacebo.dummySession, ByteString(input)))
            .via(newParser).runWith(Sink.seq).awaitResult(awaitAtMost)

        outputs.collect { case EntityChunk(chunk) => chunk.data.utf8String } shouldEqual Seq("a", "b")
        outputs.last shouldEqual EntityStreamError(
          ErrorInfo("HTTP chunk count exceeds the configured limit of 2 chunks"))
      }

      "don't overflow the stack for a buffer of many pipelined requests" in new Test {
        override val awaitAtMost = 10000.millis.dilated

        // every request used to add the stack frames of its own parse to those of the requests before it
        val numRequests = 50000
        val input = ByteString("GET / HTTP/1.1\r\nHost: x\r\n\r\n" * numRequests)

        val outputs = Source.single(SessionBytes(TLSPlacebo.dummySession, input))
          .via(newParser).runWith(Sink.seq).awaitResult(awaitAtMost)
        outputs.count(_.isInstanceOf[RequestStart]) shouldEqual numRequests
        outputs.collect { case error: ErrorOutput => error } shouldBe empty
      }

      "don't overflow the stack for a buffer of many pipelined requests with a body" in new Test {
        override val awaitAtMost = 10000.millis.dilated

        val numRequests = 50000
        val input = ByteString("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 1\r\n\r\nz" * numRequests)

        val outputs = Source.single(SessionBytes(TLSPlacebo.dummySession, input))
          .via(newParser).runWith(Sink.seq).awaitResult(awaitAtMost)
        outputs.count(_.isInstanceOf[RequestStart]) shouldEqual numRequests
        outputs.collect { case error: ErrorOutput => error } shouldBe empty
      }

      "don't overflow the stack for large buffers of chunks" in new Test {
        override val awaitAtMost = 10000.millis.dilated

        val numChunks = 12000 // failed starting from 4000 with sbt started with `-Xss2m`
        val oneChunk = "1\r\nz\r\n"
        val manyChunks = (oneChunk * numChunks) + "0\r\n"

        val result = multiParse(newParser)(Seq(prep(start) + manyChunks))
        val HttpEntity.Chunked(_, chunks) = result.head.toOption.get.req.entity
        val strictChunks = chunks.limit(100000).runWith(Sink.seq).awaitResult(awaitAtMost)
        strictChunks.size shouldEqual numChunks
      }
    }

    "properly parse a chunked transfer encoding request" in new Test {
      Seq(prep("""PATCH /data HTTP/1.1
        |Transfer-Encoding: chunked
        |Content-Type: application/pdf
        |Host: ping
        |
        |""") + crlf("""0
        |
        |""")) should rawMultiParseTo(HttpRequest(PATCH, "/data", List(Host("ping")),
        HttpEntity.Chunked(`application/pdf`, source(LastChunk))))
      closeAfterResponseCompletion shouldEqual Seq(false)
    }

    "support `rawRequestUriHeader` setting" in new Test {
      override protected def newParser: HttpRequestParser =
        new HttpRequestParser(parserSettings, websocketSettings, rawRequestUriHeader = true,
          headerParser = HttpHeaderParser(parserSettings, system.log))

      """GET /f%6f%6fbar?q=b%61z HTTP/1.1
        |Host: ping
        |Content-Type: application/pdf
        |
        |""" should parseTo(
        HttpRequest(
          GET,
          "/foobar?q=b%61z",
          List(
            `Raw-Request-URI`("/f%6f%6fbar?q=b%61z"),
            Host("ping")),
          HttpEntity.empty(`application/pdf`)))
    }

    "support custom media type parsing" in new Test {
      val `application/custom`: WithFixedCharset =
        MediaType.customWithFixedCharset("application", "custom", HttpCharsets.`UTF-8`)

      val `APPLICATION/CuStOm+JsOn`: WithFixedCharset =
        MediaType.customWithFixedCharset("APPLICATION", "CuStOm+JsOn", HttpCharsets.`UTF-8`)

      override protected def parserSettings: ParserSettings =
        super.parserSettings.withCustomMediaTypes(`application/custom`, `APPLICATION/CuStOm+JsOn`)

      """POST / HTTP/1.1
        |Host: ping
        |Content-Type: application/custom
        |Content-Length: 0
        |
        |""" should parseTo(
        HttpRequest(
          POST,
          "/",
          List(Host("ping")),
          HttpEntity.empty(`application/custom`)))

      """POST / HTTP/1.1
        |Host: ping
        |Content-Type: application/custom+json
        |Content-Length: 0
        |
        |""" should parseTo(
        HttpRequest(
          POST,
          "/",
          List(Host("ping")),
          HttpEntity.empty(`APPLICATION/CuStOm+JsOn`)))

      """POST / HTTP/1.1
        |Host: ping
        |Content-Type: APPLICATION/CUSTOM+JSON
        |Content-Length: 0
        |
        |""" should parseTo(
        HttpRequest(
          POST,
          "/",
          List(Host("ping")),
          HttpEntity.empty(`APPLICATION/CuStOm+JsOn`)))

      """POST / HTTP/1.1
        |Host: ping
        |Content-Type: application/json
        |Content-Length: 3
        |
        |123""" should parseTo(
        HttpRequest(
          POST,
          "/",
          List(Host("ping")),
          HttpEntity(ContentTypes.`application/json`, "123")))

      """POST / HTTP/1.1
        |Host: ping
        |Content-Type: text/plain; charset=UTF-8
        |Content-Length: 8
        |
        |abcdefgh""" should parseTo(
        HttpRequest(
          POST,
          "/",
          List(Host("ping")),
          HttpEntity(ContentTypes.`text/plain(UTF-8)`, "abcdefgh")))
    }

    "support custom media types that override existing media types" in new Test {
      // Override the application/json media type and give it an open instead of fixed charset.
      // This allows us to support various third-party agents which use an explicit charset.
      val openJson: WithOpenCharset =
        MediaType.customWithOpenCharset("application", "json")

      override protected def parserSettings: ParserSettings =
        super.parserSettings.withCustomMediaTypes(openJson).withMaxHeaderValueLength(64)

      """POST /abc HTTP/1.1
        |Host: ping
        |Content-Type: application/json
        |Content-Length: 0
        |
        |""" should parseTo(
        HttpRequest(
          POST,
          "/abc",
          List(Host("ping")),
          HttpEntity.empty(ContentType.WithMissingCharset(openJson))))

      """POST /def HTTP/1.1
        |Host: ping
        |Content-Type: application/json; charset=utf-8
        |Content-Length: 3
        |
        |123""" should parseTo(
        HttpRequest(
          POST,
          "/def",
          List(Host("ping")),
          HttpEntity(ContentType(openJson, HttpCharsets.`UTF-8`), "123")))

      """POST /ghi HTTP/1.1
        |Host: ping
        |Content-Type: application/json; charset=us-ascii
        |Content-Length: 8
        |
        |abcdefgh""" should parseTo(
        HttpRequest(
          POST,
          "/ghi",
          List(Host("ping")),
          HttpEntity(ContentType(openJson, HttpCharsets.`US-ASCII`), "abcdefgh")))
    }

    "accept CRLF line ends, including a folded header value, when `strict-line-parsing = on`" in new Test {
      override protected def parserSettings: ParserSettings = super.parserSettings.withStrictLineParsing(true)
      Seq("GET / HTTP/1.1\r\nHost: x\r\nX-Test: a\r\n b\r\n\r\n") should rawMultiParseTo(
        HttpRequest(uri = "/", headers = List(Host("x"), RawHeader("X-Test", "a b"))))
      closeAfterResponseCompletion shouldEqual Seq(false)
    }

    "accept CRLF line ends that are split across input chunks when `strict-line-parsing = on`" in new Test {
      override protected def parserSettings: ParserSettings = super.parserSettings.withStrictLineParsing(true)
      Seq("GET / HTTP/1.1\r", "\nHost: x\r", "\nX-Test: a\r", "\n b\r", "\n\r", "\n") should rawMultiParseTo(
        HttpRequest(uri = "/", headers = List(Host("x"), RawHeader("X-Test", "a b"))))
      closeAfterResponseCompletion shouldEqual Seq(false)
    }

    "accept bare LF line ends in the request line and header section when `strict-line-parsing = off`" in new Test {
      override protected def parserSettings: ParserSettings = super.parserSettings.withStrictLineParsing(false)
      Seq("GET / HTTP/1.1\nHost: x\nX-Test: a\n\n") should rawMultiParseTo(
        HttpRequest(uri = "/", headers = List(Host("x"), RawHeader("X-Test", "a"))))
      closeAfterResponseCompletion shouldEqual Seq(false)
    }

    "reject a message chunk with" - {
      val start =
        """PATCH /data HTTP/1.1
          |Transfer-Encoding: chunked
          |Connection: lalelu
          |Host: ping
          |
          |"""
      val baseRequest = HttpRequest(PATCH, "/data", List(Connection("lalelu"), Host("ping")),
        HttpEntity.Chunked(`application/octet-stream`, source()))

      "an illegal char after chunk size" in new Test {
        Seq(
          start,
          """15_;
            |""") should generalMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal character '_' in chunk start"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "whitespace between chunk size digits" in new Test {
        // `5 0` must not be read as 0x50 = 80 bytes; a hex digit after whitespace is rejected so that this parser and
        // a fronting proxy cannot disagree on the chunk size (request smuggling)
        Seq(
          start,
          """5 0
            |""") should generalMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal character '0' in chunk start"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a tab between chunk size digits" in new Test {
        // `5<TAB>a` must not be read as 0x5a = 90 bytes; a tab is whitespace just like a space, so the hex digit after
        // it is rejected
        Seq(
          start,
          "5\ta\n") should generalMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal character 'a' in chunk start"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "leading whitespace before the chunk size" in new Test {
        Seq(
          start,
          """ 5
            |""") should generalMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal character ' ' in chunk start"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "an illegal char in chunk size" in new Test {
        Seq(start, "bla") should generalMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal character 'l' in chunk start"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "too-long chunk extension" in new Test {
        Seq(start, "3;" + ("x" * 257)) should generalMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("HTTP chunk extension length exceeds configured limit of 256 characters"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "more leading zeros in the chunk size than the limit" in new Test {
        Seq(prep(start), ("0" * 272) + "3\r\nabc\r\n") should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("HTTP chunk size length exceeds the limit of 272 characters"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "more whitespace after the chunk size than the limit" in new Test {
        Seq(prep(start), "3" + (" " * 272) + "\r\nabc\r\n") should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("HTTP chunk size length exceeds the limit of 272 characters"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a chunk size that passes the limit before its line ends" in new Test {
        // the limit must stop the parse as soon as it is reached, instead of buffering more input to find the line end
        for (filler <- Seq("0", " "))
          withClue(s"filler '$filler': ") {
            Seq(prep(start), "0" + filler * 136, filler * 136) should generalRawMultiParseTo(
              Right(baseRequest),
              Left(EntityStreamError(ErrorInfo("HTTP chunk size length exceeds the limit of 272 characters"))))
          }
      }

      "too-large chunk size (> Int.MaxValue)" in new Test {
        Seq(
          start,
          """1a2b3c4d5e
            |""") should generalMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("HTTP chunk size exceeds Integer.MAX_VALUE (2147483647) bytes"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "too-large chunk size" in new Test {
        Seq(
          start,
          """1400000
            |""") should generalMultiParseTo(
          Right(baseRequest),
          Left(
            EntityStreamError(ErrorInfo("HTTP chunk of 20971520 bytes exceeds the configured limit of 1048576 bytes"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a chunk size that passes Int.MaxValue once the line end after the data is added" in new Test {
        // only reachable when max-chunk-size is raised this far: the end index of the chunk data must not overflow
        override def parserSettings: ParserSettings = super.parserSettings.withMaxChunkSize(Int.MaxValue)

        Seq("7fffffff\r\n", "7ffffffe;a=b\r\n").foreach { chunkLine =>
          Seq(prep(start), chunkLine + "abc") should generalRawMultiParseTo(
            Right(baseRequest),
            Left(EntityStreamError(ErrorInfo(
              s"HTTP chunk of ${java.lang.Integer.parseInt(chunkLine.takeWhile(_.isLetterOrDigit), 16)} bytes " +
              "is too large to be buffered"))))
        }
        closeAfterResponseCompletion shouldEqual Seq(false, false)
      }

      "a chunk size that only passes Int.MaxValue with the bytes before the chunk" in new Test {
        override def parserSettings: ParserSettings = super.parserSettings.withMaxChunkSize(Int.MaxValue)

        // In one buffer with the request head or the chunk line the end index of the chunk would be past Int.MaxValue,
        // but neither is kept while the parser waits for the chunk data: the chunk is not rejected for its size.
        for (chunkLine <- Seq("7ffffff0\r\n", "7ffffffd;a=b\r\n"))
          Seq(prep(start) + chunkLine + "abc") should generalRawMultiParseTo(
            Right(baseRequest),
            Left(EntityStreamError(ErrorInfo(
              "Entity stream truncation. The HTTP parser was receiving an entity when the underlying connection was " +
              "closed unexpectedly."))))
        closeAfterResponseCompletion shouldEqual Seq(false, false)
      }

      "too many chunks" in new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withMaxChunkCount(5)

        val chunks = (1 to 10).map(i => "1\r\na\r\n").mkString + "0\r\n\r\n"
        val result = multiParse(newParser)(Seq(prep(start) + chunks))
        val errors = result.collect { case Left(EntityStreamError(info)) => info.summary }
        errors should contain("HTTP chunk count exceeds the configured limit of 5 chunks")
      }

      "an illegal chunk termination" in new Test {
        Seq(
          prep(start),
          crlf("""3
            |abcde""")) should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal chunk termination"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      // RFC 9112, section 7.1: the lines of the chunked coding end with CRLF. Accepting a bare LF (or taking a bare CR
      // as extension content) would let this parser and a fronting proxy disagree on the chunk framing.
      "a chunk-size line ending in a bare LF" in new Test {
        Seq(prep(start), "3\nabc\r\n0\r\n\r\n") should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal character '\\n' in chunk start"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a last-chunk line ending in a bare LF" in new Test {
        Seq(prep(start), "0\n\r\n") should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal character '\\n' in chunk start"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "chunk data followed by a bare LF" in new Test {
        Seq(prep(start), "3\r\nabc\n0\r\n\r\n") should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal chunk termination"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a chunk extension ending in a bare LF" in new Test {
        Seq(prep(start), "3;a=b\nabc\r\n0\r\n\r\n") should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal character '\\n' in chunk extension"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a bare CR in a chunk extension" in new Test {
        Seq(prep(start), "3;a\rb\r\nabc\r\n0\r\n\r\n") should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal character '\\r' in chunk extension"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a control character in a chunk extension" in new Test {
        Seq(prep(start), "3;a=\u0000\r\nabc\r\n0\r\n\r\n") should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal character '\\u0000' in chunk extension"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      // The trailer section and the empty line that ends the chunked body belong to the chunked coding as well. A peer
      // that only knows CRLF reads on past a bare LF there, and so takes what follows it - here a second request - to
      // be part of the first message.
      "a chunked body that ends in a bare LF" in new Test {
        Seq(prep(start), "0\r\n\nGET /smuggled HTTP/1.1\r\nHost: x\r\n\r\n") should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal line end in chunk trailer, CRLF is required"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a trailer field line ending in a bare LF" in new Test {
        Seq(prep(start), "0\r\nFoo: pip\n\r\n") should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal line end in chunk trailer, CRLF is required"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a trailer field line that is folded with a bare LF" in new Test {
        Seq(prep(start), "0\r\nFoo: pip\n apo\r\n\r\n") should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal line end in chunk trailer, CRLF is required"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a bare LF after a trailer field line that ends in CRLF" in new Test {
        Seq(prep(start), "0\r\nFoo: pip\r\n\n") should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal line end in chunk trailer, CRLF is required"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      // RFC 9112, section 7.1.1: an extension is `;name`, `;name=token` or `;name="quoted string"`
      "a chunk extension that does not follow the chunk-ext grammar" in new Test {
        val illegal = Seq(
          ("", "\\r"), // no name after the `;`
          ("=b", "="), // no name before the `=`
          ("a;", "\\r"), // no name after the second `;`
          ("a=", "\\r"), // no value after the `=`
          ("a=;b", ";"), // no value after the `=`
          ("a b", "b"), // a second token without a `;`
          ("a=b c", "c"), // a second token without a `;`
          ("a=b/c", "/"), // a value that is not a token has to be quoted
          ("a=b=c", "="), // a value that is not a token has to be quoted
          ("a/b", "/"), // a name has to be a token
          ("a=\"b\"c", "c"), // text after the closing quote
          ("a=\"b", "\\r"), // no closing quote
          ("a=\"b\\", "\\r"), // a backslash that escapes nothing
          ("a=\"b\u007fc\"", "\\u007f"), // DEL is not qdtext
          ("a=\"b\\\u007fc\"", "\\u007f"), // DEL cannot be escaped in quoted-pair
          ("a=\"b\\\rc\"", "\\r")) // CR cannot be escaped in quoted-pair
        for ((extension, char) <- illegal)
          withClue(s"extension '$extension': ") {
            Seq(prep(start), s"3;$extension\r\nabc\r\n0\r\n\r\n") should generalRawMultiParseTo(
              Right(baseRequest),
              Left(EntityStreamError(ErrorInfo(s"Illegal character '$char' in chunk extension"))))
            (prep(start) +: s"3;$extension\r\nabc\r\n0\r\n\r\n".map(_.toString)) should generalRawMultiParseTo(
              Right(baseRequest),
              Left(EntityStreamError(ErrorInfo(s"Illegal character '$char' in chunk extension"))))
          }
      }

      "a line end inside a quoted chunk extension value" in new Test {
        // a parser that skips to the next CRLF would take `"` as the whole extension and `abc` as the chunk data, one
        // that reads the quoted string would go on to the closing quote
        Seq(prep(start), "3;a=\"\r\nabc\r\n0\r\n\r\nGET /x HTTP/1.1\r\nA: \"\r\n\r\n") should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal character '\\r' in chunk extension"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a quoted chunk extension value that is longer than the limit" in new Test {
        // the limit must stop the parse as soon as it is reached, instead of buffering more input to find the quote
        Seq(prep(start), "3;a=\"" + ("x" * 128), "x" * 128) should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("HTTP chunk extension length exceeds configured limit of 256 characters"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a header with an empty name in the trailer" in new Test {
        Seq(
          prep(start),
          crlf("""0
            |""") + prep(": pip")) should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal empty header name"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "an illegal header in the trailer" in new Test {
        Seq(
          prep(start),
          crlf("""0
            |""") + prep("F@oo: pip")) should generalRawMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal character '@' in header name"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }
    }

    "reject a request with" - {
      "an illegal HTTP method" in new Test {
        "get " should parseToError(NotImplemented, ErrorInfo("Unsupported HTTP method", "get"))
        "GETX " should parseToError(NotImplemented, ErrorInfo("Unsupported HTTP method", "GETX"))
      }

      "a port above 65535 in an absolute-form request-target or in an authority-form one with an IP host" in new Test {
        "GET http://example.com:99999/ HTTP/1.1\r\nHost: example.com\r\n\r\n" should
        parseToError(BadRequest, ErrorInfo("Invalid port 99999"))
        "GET http://example.com:65536/ HTTP/1.1\r\nHost: example.com\r\n\r\n" should
        parseToError(BadRequest, ErrorInfo("Invalid port 65536"))
        "CONNECT [::1]:99999 HTTP/1.1\r\nHost: [::1]:99999\r\n\r\n" should
        parseToError(BadRequest, ErrorInfo("Invalid port 99999"))
        "CONNECT 127.0.0.1:99999 HTTP/1.1\r\nHost: 127.0.0.1:99999\r\n\r\n" should
        parseToError(BadRequest, ErrorInfo("Invalid port 99999"))
      }

      "a too long HTTP method" in new Test {
        "ABCDEFGHIJKLMNOPQ " should
        parseToError(
          BadRequest,
          ErrorInfo(
            "Unsupported HTTP method",
            "HTTP method too long (started with 'ABCDEFGHIJKLMNOP'). Increase `pekko.http.server.parsing.max-method-length` to support HTTP methods with more characters."))
      }

      "two Content-Length headers" in new Test {
        """GET / HTTP/1.1
          |Content-Length: 3
          |Content-Length: 4
          |
          |foo""" should parseToError(
          BadRequest,
          ErrorInfo("HTTP message must not contain more than one Content-Length header"))
      }

      "two Host headers" in new Test {
        """GET / HTTP/1.1
          |Host: api.example.com
          |Host: pekko.apache.org
          |
          |foo""" should parseToError(
          BadRequest,
          ErrorInfo("HTTP message must not contain more than one Host header"))
      }

      "a valid Host header followed by one that cannot be parsed" in new Test {
        """GET / HTTP/1.1
          |Host: api.example.com
          |Host: api.exa mple.com
          |
          |""" should parseToError(BadRequest, ErrorInfo("Illegal `Host` header value"))
      }

      "a Host header that cannot be parsed followed by a valid one" in new Test {
        """GET / HTTP/1.1
          |Host: api.example.com:80000
          |Host: api.example.com
          |
          |""" should parseToError(BadRequest, ErrorInfo("Illegal `Host` header value"))
      }

      "a single Host header that cannot be parsed" in new Test {
        """GET / HTTP/1.1
          |Host: api.exa mple.com
          |
          |""" should parseToError(BadRequest, ErrorInfo("Illegal `Host` header value"))
      }

      "a Host header that cannot be parsed in an HTTP/1.0 request" in new Test {
        """GET / HTTP/1.0
          |Host: api.exa mple.com
          |
          |""" should parseToError(BadRequest, ErrorInfo("Illegal `Host` header value"))
      }

      "a too-long URI" in new Test {
        "GET /2345678901234567890123456789012345678901 HTTP/1.1" should parseToError(
          UriTooLong,
          ErrorInfo("URI length exceeds the configured limit of 40 characters"))
      }

      "HTTP version 1.2" in new Test {
        """GET / HTTP/1.2
          |""" should parseToError(
          HttpVersionNotSupported,
          ErrorInfo("The server does not support the HTTP protocol version used in the request."))
      }

      "a NUL byte in the request target" in new Test {
        val result = multiParse(newParser)(Seq("GET /\u0000HTTP/1.1 HTTP/1.1\r\n"))
        result.length shouldEqual 1
        result.head match {
          case Left(MessageStartError(BadRequest, info, context)) =>
            info.summary should startWith("Illegal request-target")
            // the error details are logged under the default `error-logging-verbosity = full`, and the context's
            // toString is documented as safe to log: neither may carry the client's NUL byte through raw
            info.detail shouldEqual "/\\u0000HTTP/1.1\n ^"
            context.rawRequestTarget shouldEqual Some("/\u0000HTTP/1.1")
            context.toString shouldEqual "IllegalRequestContext(GET,/\\u0000HTTP/1.1,-)"
          case other => fail(s"Expected BadRequest MessageStartError but got $other")
        }
      }

      // A parser that strips control bytes around the version token before matching it can be made to agree with
      // a request line that another hop rejects (https://github.com/netty/netty/issues/16970). The inputs below are
      // not passed through `prep`, so that the CR cases keep their exact bytes in both line-ending variants.
      "a control character before or after the HTTP version" in new Test {
        for {
          control <- Seq("\u0000", "\u000b", "\u000c", "\r")
          requestLine <- Seq(s"GET / ${control}HTTP/1.1", s"GET / HTTP/1.1$control")
        } rejectRawRequestLine(s"$requestLine\r\nHost: x\r\n\r\n", HttpVersionNotSupported,
          "The server does not support the HTTP protocol version")
      }

      "a CR or LF between the request target and the HTTP version" in new Test {
        // either ends the request line before the version, so it must not be skipped as if it were the SP separator
        for (separator <- Seq("\r", "\n"))
          rejectRawRequestLine(s"GET /${separator}HTTP/1.1\r\nHost: x\r\n\r\n", HttpVersionNotSupported,
            "The server does not support the HTTP protocol version")
      }

      "a NUL byte before or in the HTTP method" in new Test {
        for (requestLine <- Seq("\u0000GET / HTTP/1.1", "G\u0000ET / HTTP/1.1"))
          rejectRawRequestLine(s"$requestLine\r\nHost: x\r\n\r\n", NotImplemented, "Unsupported HTTP method")
      }

      "a VT or FF byte in the request target" in new Test {
        for (control <- Seq("\u000b", "\u000c"))
          rejectRawRequestLine(s"GET /$control HTTP/1.1\r\nHost: x\r\n\r\n", BadRequest, "Illegal request-target")
      }

      // https://www.rfc-editor.org/rfc/rfc9112.html#section-3
      "an empty request target" in new Test {
        for {
          method <- Seq("GET", "POST", "OPTIONS", "CONNECT")
          separator <- Seq(" ", "\t")
        } rejectRawRequestLine(s"$method ${separator}HTTP/1.1\r\nHost: x\r\n\r\n", BadRequest,
          "Illegal request-target")
        illegalRequestContextOf("GET  HTTP/1.1\r\nHost: x\r\n\r\n") should be((Some(GET), Some(""), None))
      }

      "an empty request target that arrives in small pieces" in new Test {
        val errors = parseInSingleBytes("G", "ET  HTTP/1.1\r\nHost: x\r\n\r\n")
          .collect { case error: MessageStartError => (error.status, error.info.summary) }
        errors shouldEqual Seq((BadRequest, "Illegal request-target"))
      }

      // https://www.rfc-editor.org/rfc/rfc9112.html#section-3.2.4
      "an asterisk-form request target and a method other than OPTIONS" in new Test {
        for (method <- Seq("GET", "HEAD", "POST", "PUT", "DELETE", "TRACE", "CONNECT", "QUERY"))
          rejectRawRequestLine(s"$method * HTTP/1.1\r\nHost: x\r\n\r\n", BadRequest, "Illegal request-target")
        illegalRequestContextOf("GET * HTTP/1.1\r\nHost: x\r\n\r\n") should be((Some(GET), Some("*"), None))
      }

      "an asterisk-form request target and a custom method" in new Test {
        override protected def parserSettings: ParserSettings =
          super.parserSettings.withCustomMethods(HttpMethod.custom("PURGE"))
        rejectRawRequestLine("PURGE * HTTP/1.1\r\nHost: x\r\n\r\n", BadRequest, "Illegal request-target")
      }

      // https://www.rfc-editor.org/rfc/rfc9112.html#section-3.2.3
      "an authority-form request target and a method other than CONNECT" in new Test {
        for {
          method <- Seq("GET", "HEAD", "POST", "OPTIONS", "QUERY")
          target <- Seq("example.com", "example.com:80", "127.0.0.1:80", "[::1]:80", "user@example.com:80")
        } rejectRawRequestLine(s"$method $target HTTP/1.1\r\nHost: x\r\n\r\n", BadRequest, "Illegal request-target")
        illegalRequestContextOf("GET [::1]:80 HTTP/1.1\r\nHost: x\r\n\r\n") should be(
          (Some(GET), Some("[::1]:80"), None))
      }

      "an authority-form request target and a custom method" in new Test {
        override protected def parserSettings: ParserSettings =
          super.parserSettings.withCustomMethods(HttpMethod.custom("PURGE"))
        rejectRawRequestLine("PURGE [::1]:80 HTTP/1.1\r\nHost: x\r\n\r\n", BadRequest, "Illegal request-target")
      }

      "more than one empty line before the request line" in new Test {
        rejectRawRequestLine("\r\n\r\nGET / HTTP/1.1\r\nHost: x\r\n\r\n", NotImplemented, "Unsupported HTTP method")
      }

      "a bare LF as the empty line before the request line when `strict-line-parsing = on`" in new Test {
        override protected def parserSettings: ParserSettings = super.parserSettings.withStrictLineParsing(true)
        rejectRawRequestLine("\nGET / HTTP/1.1\r\nHost: x\r\n\r\n", NotImplemented, "Unsupported HTTP method")
      }

      "a bare CR before the request line" in new Test {
        rejectRawRequestLine("\rGET / HTTP/1.1\r\nHost: x\r\n\r\n", NotImplemented, "Unsupported HTTP method")
      }

      // The inputs of the `strict-line-parsing` cases are not passed through `prep`, so that they keep their exact
      // line ends in both line-ending variants.
      "a bare LF line end in the request line or header section when `strict-line-parsing = on`" in new Test {
        override protected def parserSettings: ParserSettings = super.parserSettings.withStrictLineParsing(true)
        rejectRawRequestLine("GET / HTTP/1.1\nHost: x\r\n\r\n", BadRequest,
          "Illegal line end in request line, CRLF is required")
        for {
          request <- Seq(
            "GET / HTTP/1.1\r\nHost: x\nX-Test: a\r\n\r\n", // modelled header
            "GET / HTTP/1.1\r\nHost: x\r\nX-Test: a\nX-Other: b\r\n\r\n", // raw header
            "GET / HTTP/1.1\r\nHost: x\r\nContent-Length: 0\n\r\n", // header with a specialized value parser
            "GET / HTTP/1.1\r\nHost: x\r\nX-Test: a\n b\r\n\r\n", // line break of a folded value
            "GET / HTTP/1.1\r\nHost: x\r\n\n") // empty line ending the header section
        } rejectRawRequestLine(request, BadRequest, "Illegal line end in header section, CRLF is required")
      }

      "with an illegal char in a header name" in new Test {
        """GET / HTTP/1.1
          |User@Agent: curl/7.19.7""" should parseToError(BadRequest, ErrorInfo("Illegal character '@' in header name"))
      }

      // https://www.rfc-editor.org/rfc/rfc9112.html#section-5
      "with an empty header name" in new Test {
        for (line <- Seq(": curl/7.19.7", ":", ":curl/7.19.7"))
          s"""GET / HTTP/1.1
             |Host: x
             |$line
             |
             |""" should parseToError(BadRequest, ErrorInfo("Illegal empty header name"))
      }

      "with DEL in a header value" in new Test {
        s"""GET / HTTP/1.1
           |X-Test: a\u007fb
           |Host: x
           |
           |""" should parseToError(BadRequest, ErrorInfo("Illegal character '\\u007f' in header value"))
      }

      "with a too-long header name" in new Test {
        """|GET / HTTP/1.1
          |UserxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxAgent: curl/7.19.7""" should parseToError(
          RequestHeaderFieldsTooLarge, ErrorInfo("HTTP header name exceeds the configured limit of 64 characters"))
      }

      "with a too-long header-value" in new Test {
        """|GET / HTTP/1.1
          |Fancy: 123456789012345678901234567890123""" should parseToError(
          RequestHeaderFieldsTooLarge,
          ErrorInfo("HTTP header value exceeds the configured limit of 32 characters"))
      }

      "with more headers than the configured limit" in new Test {
        override def parserSettings: ParserSettings = super.parserSettings.withMaxHeaderCount(2)
        """GET / HTTP/1.1
          |A: 1
          |B: 2
          |C: 3""" should parseToError(
          BadRequest,
          ErrorInfo("HTTP message contains more than the configured limit of 2 headers"))
      }

      "with more repeated Connection headers than the configured limit" in new Test {
        // repeated Connection headers are merged into one, but each still counts towards maxHeaderCount so that a
        // flood cannot bypass the limit and force unbounded quadratic token accumulation
        override def parserSettings: ParserSettings = super.parserSettings.withMaxHeaderCount(2)
        """GET / HTTP/1.1
          |Connection: a
          |Connection: b
          |Connection: c""" should parseToError(
          BadRequest,
          ErrorInfo("HTTP message contains more than the configured limit of 2 headers"))
      }

      "with more repeated identical Content-Length headers than the configured limit" in new Test {
        // a repeated identical Content-Length header is dropped, but each still counts towards maxHeaderCount
        override def parserSettings: ParserSettings = super.parserSettings.withMaxHeaderCount(2)
        """GET / HTTP/1.1
          |Content-Length: 0
          |Content-Length: 0
          |Content-Length: 0""" should parseToError(
          BadRequest,
          ErrorInfo("HTTP message contains more than the configured limit of 2 headers"))
      }

      "with more repeated identical Content-Type headers than the configured limit" in new Test {
        // a repeated identical Content-Type header is dropped, but each still counts towards maxHeaderCount
        override def parserSettings: ParserSettings = super.parserSettings.withMaxHeaderCount(2)
        """GET / HTTP/1.1
          |Content-Type: text/plain
          |Content-Type: text/plain
          |Content-Type: text/plain""" should parseToError(
          BadRequest,
          ErrorInfo("HTTP message contains more than the configured limit of 2 headers"))
      }

      "with an unparseable Transfer-Encoding header value" in new Test {
        // the value cannot be modelled, so it would otherwise degrade to a RawHeader and the message would be framed
        // by Content-Length while an upstream that does understand it frames by chunked encoding
        """POST / HTTP/1.1
          |Host: x
          |Transfer-Encoding: "chunked"
          |Content-Length: 3
          |
          |abc""" should parseToError(BadRequest, ErrorInfo("Illegal `Transfer-Encoding` header value"))
      }

      "with a Transfer-Encoding that only starts with the name of a known coding or adds parameters to it" in
      new Test {
        // modelled as an extension coding, which is not supported: never read as chunked or framed by Content-Length
        """POST / HTTP/1.1
          |Host: x
          |Transfer-Encoding: chunkedx
          |Content-Length: 3
          |
          |abc""" should parseToError(BadRequest, ErrorInfo("Unsupported Transfer-Encoding 'chunkedx'"))

        """POST / HTTP/1.1
          |Host: x
          |Transfer-Encoding: chunked;x=1
          |Content-Length: 3
          |
          |abc""" should parseToError(BadRequest, ErrorInfo("Unsupported Transfer-Encoding 'chunked'"))

        """POST / HTTP/1.1
          |Host: x
          |Transfer-Encoding: gzipx, chunked
          |
          |0
          |
          |""" should parseToError(BadRequest, ErrorInfo("Multiple Transfer-Encoding entries not supported"))
      }

      "with an invalid Content-Length header value" in new Test {
        """GET / HTTP/1.0
          |Content-Length: 1.5
          |
          |abc""" should parseToError(BadRequest, ErrorInfo("Illegal `Content-Length` header value"))
      }

      "with whitespace inside the Content-Length header value" in new Test {
        """GET / HTTP/1.0
          |Content-Length: 1 2
          |
          |abc""" should parseToError(BadRequest, ErrorInfo("Illegal `Content-Length` header value"))
      }

      "with an empty Content-Length header value" in new Test {
        """GET / HTTP/1.0
          |Content-Length:
          |
          |abc""" should parseToError(BadRequest, ErrorInfo("Illegal `Content-Length` header value"))
      }

      "with Content-Length > Long.MaxSize" in new Test {
        // content-length = (Long.MaxValue + 1) * 10, which is 0 when calculated overflow
        """PUT /resource/yes HTTP/1.1
          |Content-length: 92233720368547758080
          |Host: x
          |
          |""" should parseToError(400: StatusCode,
          ErrorInfo("`Content-Length` header value must not exceed 63-bit integer range"))
      }

      "with a Content-Length header value as long as the configured limit" in new Test {
        s"""PUT / HTTP/1.1
           |Content-Length: ${"0" * 31}3
           |Host: x
           |
           |abc""" should parseTo(HttpRequest(PUT, "/", List(Host("x")), "abc".getBytes))
      }

      "with more leading zeros in the Content-Length header value than the configured limit" in new Test {
        s"""PUT / HTTP/1.1
           |Content-Length: ${"0" * 32}3
           |Host: x
           |
           |abc""" should parseToError(RequestHeaderFieldsTooLarge,
          ErrorInfo("HTTP header value exceeds the configured limit of 32 characters"))
      }

      "with more leading whitespace in the Content-Length header value than the configured limit" in new Test {
        s"""PUT / HTTP/1.1
           |Content-Length: ${" " * 32}3
           |Host: x
           |
           |abc""" should parseToError(RequestHeaderFieldsTooLarge,
          ErrorInfo("HTTP header value exceeds the configured limit of 32 characters"))
      }

      "with more trailing whitespace in the Content-Length header value than the configured limit" in new Test {
        s"""PUT / HTTP/1.1
           |Content-Length: 3${" " * 32}
           |Host: x
           |
           |abc""" should parseToError(RequestHeaderFieldsTooLarge,
          ErrorInfo("HTTP header value exceeds the configured limit of 32 characters"))
      }

      "with a Content-Length header value that passes the configured limit before its line ends" in new Test {
        // the limit must stop the parse as soon as it is reached, instead of buffering more input to find the line end
        for (filler <- Seq("0", " ", "3 "))
          withClue(s"filler '$filler': ") {
            Seq("PUT / HTTP/1.1\r\nContent-Length: ", filler.take(1) + filler.takeRight(1) * 16,
              filler.takeRight(1) * 16) should generalRawMultiParseTo(
              Left(MessageStartError(RequestHeaderFieldsTooLarge,
                ErrorInfo("HTTP header value exceeds the configured limit of 32 characters"))))
          }
      }

      "with several conflicting `Content-Type` headers" in new Test {
        """GET /data HTTP/1.1
          |Host: x
          |Content-Type: application/pdf
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 0
          |
          |""" should parseToError(400: StatusCode,
          ErrorInfo("HTTP message must not contain more than one Content-Type header"))
      }

      "with an illegal entity using CONNECT" in new Test {
        """CONNECT /resource/yes HTTP/1.1
          |Transfer-Encoding: chunked
          |Host: x
          |
          |""" should parseToError(422: StatusCode, ErrorInfo("CONNECT requests must not have an entity"))
      }
      "with an illegal entity using HEAD" in new Test {
        """HEAD /resource/yes HTTP/1.1
          |Content-length: 3
          |Host: x
          |
          |foo""" should parseToError(422: StatusCode, ErrorInfo("HEAD requests must not have an entity"))
      }
      "with an illegal entity using TRACE" in new Test {
        """TRACE /resource/yes HTTP/1.1
          |Transfer-Encoding: chunked
          |Host: x
          |
          |""" should parseToError(422: StatusCode, ErrorInfo("TRACE requests must not have an entity"))
      }

      "a request with an unsupported transfer encoding" in new Test {
        """PATCH /data HTTP/1.1
          |Transfer-Encoding: fancy
          |Content-Type: application/pdf
          |Host: ping
          |
          |0
          |
          |""" should parseToError(BadRequest, ErrorInfo("Unsupported Transfer-Encoding 'fancy'"))
      }

      "a chunked request with additional transfer encodings" in new Test {
        """PATCH /data HTTP/1.1
          |Transfer-Encoding: fancy, chunked
          |Content-Type: application/pdf
          |Host: ping
          |
          |0
          |
          |""" should parseToError(BadRequest, ErrorInfo("Multiple Transfer-Encoding entries not supported"))
      }

      "a chunked request with additional transfer encodings after chunked in multiple headers" in new Test {
        """PATCH /data HTTP/1.1
          |Transfer-Encoding: chunked
          |Transfer-Encoding: fancy
          |Content-Type: application/pdf
          |Host: ping
          |
          |0
          |
          |""" should parseToError(BadRequest, ErrorInfo("Multiple Transfer-Encoding entries not supported"))
      }

      "a chunked request with additional transfer encodings after chunked in one header" in new Test {
        """PATCH /data HTTP/1.1
          |Transfer-Encoding: chunked, fancy
          |Content-Type: application/pdf
          |Host: ping
          |
          |0
          |
          |""" should parseToError(BadRequest, ErrorInfo("Multiple Transfer-Encoding entries not supported"))
      }

      "a chunked request with a content length" in new Test {
        """PATCH /data HTTP/1.1
          |Transfer-Encoding: chunked
          |Content-Type: application/pdf
          |Content-Length: 7
          |Host: ping
          |
          |0
          |
          |""" should parseToError(BadRequest, ErrorInfo("A chunked request must not contain a Content-Length header"))
      }

      // RFC 9112, section 6.1: an HTTP/1.0 message with Transfer-Encoding has faulty framing
      "an HTTP/1.0 chunked request on a persistent connection" in new Test {
        """POST /data HTTP/1.0
          |Connection: keep-alive
          |Transfer-Encoding: chunked
          |
          |3
          |abc
          |0
          |
          |""" should parseToError(BadRequest,
          ErrorInfo("An HTTP/1.0 message must not contain a Transfer-Encoding header"))
      }

      "an HTTP/1.0 chunked request with a content length" in new Test {
        """POST /data HTTP/1.0
          |Content-Length: 3
          |Transfer-Encoding: chunked
          |
          |abc""" should parseToError(BadRequest,
          ErrorInfo("An HTTP/1.0 message must not contain a Transfer-Encoding header"))
      }
    }

    "report what it knows about a rejected request" - {
      "the method and the raw request target when the request target is illegal" in new Test {
        illegalRequestContextOf("GET /%% HTTP/1.1\r\n") should be(
          (Some(GET), Some("/%%"), None))
      }

      "the method, the raw request target and the protocol when the request line parsed" in new Test {
        illegalRequestContextOf("GET /abc HTTP/1.1\r\n\r\n") should be(
          (Some(GET), Some("/abc"), Some(`HTTP/1.1`)))
      }

      "nothing when the request failed before the method was known" in new Test {
        illegalRequestContextOf("BLAH /abc HTTP/1.1\r\n") should be((None, None, None))
      }

      "nothing from the previous request on the same connection" in new Test {
        // the parser reuses its fields for every message, a rejection must not report the previous request
        multiParse(newParser)(Seq("GET /previous HTTP/1.1\r\nHost: x\r\n\r\n", "BLAH /abc HTTP/1.1\r\n")) match {
          case Seq(Right(_), Left(MessageStartError(_, _, context))) =>
            (context.method, context.rawRequestTarget, context.protocol) should be((None, None, None))
          case other => fail(s"Expected a request followed by a MessageStartError but got $other")
        }
      }
    }
  }

  override def afterAll() = TestKit.shutdownActorSystem(system)

  private class Test {
    def awaitAtMost: FiniteDuration = 3.seconds.dilated
    var closeAfterResponseCompletion = Seq.empty[Boolean]
    var continueExpectations = Seq.empty[Boolean]

    class StrictEqualHttpRequest(val req: HttpRequest) {
      override def equals(other: scala.Any): Boolean = other match {
        case other: StrictEqualHttpRequest =>
          this.req.withEntity(HttpEntity.Empty) == other.req.withEntity(HttpEntity.Empty) &&
          this.req.entity.toStrict(awaitAtMost).awaitResult(awaitAtMost) ==
            other.req.entity.toStrict(awaitAtMost).awaitResult(awaitAtMost)
      }

      override def toString = req.toString
    }

    /** The context of the single `MessageStartError` that parsing `input` is expected to produce */
    def illegalRequestContextOf(input: String): (Option[HttpMethod], Option[String], Option[HttpProtocol]) =
      multiParse(newParser)(Seq(input)) match {
        case Seq(Left(MessageStartError(_, _, context))) =>
          (context.method, context.rawRequestTarget, context.protocol)
        case other => fail(s"Expected a single MessageStartError but got $other")
      }

    def strictEqualify[T](x: Either[T, HttpRequest]): Either[T, StrictEqualHttpRequest] =
      x.map(new StrictEqualHttpRequest(_))

    def parseTo(expected: HttpRequest*): Matcher[String] =
      multiParseTo(expected: _*).compose(_ :: Nil)

    def multiParseTo(expected: HttpRequest*): Matcher[Seq[String]] = multiParseTo(newParser, expected: _*)
    def multiParseTo(parser: HttpRequestParser, expected: HttpRequest*): Matcher[Seq[String]] =
      rawMultiParseTo(parser, expected: _*).compose(_.map(prep))

    def rawMultiParseTo(expected: HttpRequest*): Matcher[Seq[String]] =
      rawMultiParseTo(newParser, expected: _*)
    def rawMultiParseTo(parser: HttpRequestParser, expected: HttpRequest*): Matcher[Seq[String]] =
      generalRawMultiParseTo(parser, expected.map(Right(_)): _*)

    def rejectRawRequestLine(input: String, status: StatusCode, summaryPrefix: String): Unit = {
      val result = multiParse(newParser)(Seq(input))
      result.length shouldEqual 1
      result.head match {
        case Left(MessageStartError(`status`, info, _)) => info.summary should startWith(summaryPrefix)
        case other                                      =>
          fail(s"Expected a $status MessageStartError for ${input.flatMap(c =>
              if (c < 0x20) f"\\u${c.toInt}%04x" else c.toString)}" +
            s" but got $other")
      }
    }

    def parseToError(status: StatusCode, info: ErrorInfo): Matcher[String] =
      generalMultiParseTo(Left(MessageStartError(status, info))).compose(_ :: Nil)

    def generalMultiParseTo(expected: Either[RequestOutput, HttpRequest]*): Matcher[Seq[String]] =
      generalRawMultiParseTo(expected: _*).compose(_.map(prep))

    def generalRawMultiParseTo(expected: Either[RequestOutput, HttpRequest]*): Matcher[Seq[String]] =
      generalRawMultiParseTo(newParser, expected: _*)
    def generalRawMultiParseTo(
        parser: HttpRequestParser,
        expected: Either[RequestOutput, HttpRequest]*): Matcher[Seq[String]] =
      equal(expected.map(strictEqualify))
        .matcher[Seq[Either[RequestOutput, StrictEqualHttpRequest]]]
        // the illegal request context is asserted separately, it is not part of what these expectations describe
        .compose(multiParse(parser)(_).map(withoutIllegalRequestContext))

    def withoutIllegalRequestContext(
        output: Either[RequestOutput, StrictEqualHttpRequest]): Either[RequestOutput, StrictEqualHttpRequest] =
      output match {
        case Left(error: MessageStartError) => Left(error.copy(context = IllegalRequestContext.empty))
        case other                          => other
      }

    def multiParse(parser: HttpRequestParser)(input: Seq[String]): Seq[Either[RequestOutput, StrictEqualHttpRequest]] =
      Source(input.toList)
        .map(bytes => SessionBytes(TLSPlacebo.dummySession, ByteString(bytes)))
        .via(parser).named("parser")
        .splitWhen(x => x.isInstanceOf[MessageStart] || x.isInstanceOf[EntityStreamError])
        .prefixAndTail(1)
        .collect {
          case (Seq(RequestStart(method, uri, protocol, attrs, headers, createEntity, expectContinue, close)),
                entityParts) =>
            closeAfterResponseCompletion :+= close
            continueExpectations :+= expectContinue
            Right(HttpRequest(method, uri, headers, createEntity(entityParts), protocol))
          case (Seq(x @ (MessageStartError(_, _, _) | EntityStreamError(_))), rest) =>
            rest.runWith(Sink.cancelled)
            Left(x)
        }
        .concatSubstreams
        .flatMapConcat { x =>
          Source.future {
            x match {
              case Right(request) => compactEntity(request.entity).fast.map(x => Right(request.withEntity(x)))
              case Left(error)    => FastFuture.successful(Left(error))
            }
          }
        }
        .map(strictEqualify)
        .limit(100000).runWith(Sink.seq)
        .awaitResult(awaitAtMost)

    // the LF variant of this spec ends the start-line and header lines with a bare LF, which is only accepted with
    // `strict-line-parsing = off`
    /** The raw parser output for `head`, followed by `rest` one byte at a time */
    def parseInSingleBytes(head: String, rest: String): Seq[RequestOutput] =
      parseAll(head +: rest.map(_.toString))

    /** The raw parser output for `input`, with one byte per character */
    def parseAll(input: Seq[String]): Seq[RequestOutput] =
      Source(input.toVector)
        .map(part => SessionBytes(TLSPlacebo.dummySession, ByteString(part, "ISO-8859-1")))
        .via(newParser).runWith(Sink.seq).awaitResult(awaitAtMost)

    def withoutEntityCreators(outputs: Seq[RequestOutput]): Seq[Any] = outputs.map {
      case start: RequestStart => (start.method, start.uri, start.protocol, start.headers, start.closeRequested)
      case other               => other
    }

    protected def parserSettings: ParserSettings =
      ParserSettings(system).withStrictLineParsing(newLine == "\r\n")
    protected def websocketSettings: WebSocketSettings = WebSocketSettingsImpl.serverFromRoot(system.settings.config)
    protected def newParser =
      new HttpRequestParser(parserSettings, websocketSettings, false, HttpHeaderParser(parserSettings, system.log))

    private def compactEntity(entity: RequestEntity): Future[RequestEntity] =
      entity match {
        case x: Chunked => compactEntityChunks(x.chunks).fast.map(compacted => x.copy(chunks = source(compacted: _*)))
        case _          => entity.toStrict(awaitAtMost)
      }

    private def compactEntityChunks(data: Source[ChunkStreamPart, Any]): Future[Seq[ChunkStreamPart]] =
      data.limit(100000).runWith(Sink.seq)
        .fast.recover { case _: NoSuchElementException => Nil }

    def prep(response: String) = response.stripMarginWithNewline(newLine)

    /** The chunked coding requires CRLF line ends whatever the line ends of the start-line and header fields */
    def crlf(chunks: String) = chunks.stripMarginWithNewline("\r\n")
  }

  def source[T](elems: T*): Source[T, NotUsed] = Source(elems.toList)
}

class RequestParserCRLFSpec extends RequestParserSpec("CRLF", "\r\n")

class RequestParserLFSpec extends RequestParserSpec("LF", "\n")
