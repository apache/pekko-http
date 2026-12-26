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
import java.net.InetSocketAddress

import scala.concurrent.duration._
import scala.concurrent.Await
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.Matcher
import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.event.NoLogging
import pekko.util.ByteString
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.HttpEntity._
import pekko.http.scaladsl.model.HttpMethods._
import pekko.http.scaladsl.model.headers._
import pekko.http.impl.util._
import pekko.stream.scaladsl._
import pekko.testkit._
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

class RequestRendererSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {
  val testConf: Config = ConfigFactory.parseString("""
    pekko.event-handlers = ["pekko.testkit.TestEventListener"]
    pekko.loglevel = WARNING""")
  implicit val system: ActorSystem = ActorSystem(getClass.getSimpleName, testConf)
  import system.dispatcher

  "The request preparation logic should" - {
    "properly render an unchunked" - {

      "GET request without headers and without body" in new TestSetup() {
        HttpRequest(GET, "/abc") should renderTo {
          """GET /abc HTTP/1.1
            |Host: test.com:8080
            |User-Agent: pekko-http/1.0.0
            |
            |"""
        }
      }

      "supply the root path for an empty origin-form path and preserve the query" in new TestSetup() {
        val cases = Seq(Uri./ -> "/", Uri("?") -> "/?", Uri("?page=2") -> "/?page=2")
        for ((uri, target) <- cases)
          HttpRequest(GET, uri) should renderTo {
            s"""GET $target HTTP/1.1
               |Host: test.com:8080
               |User-Agent: pekko-http/1.0.0
               |
               |"""
          }
      }

      "preserve root OPTIONS, explicit asterisk, and absolute proxy targets" in new TestSetup() {
        val cases = Seq(Uri("?page=2") -> "/?page=2", Uri("*") -> "*")
        for ((uri, target) <- cases)
          HttpRequest(OPTIONS, uri) should renderTo {
            s"""OPTIONS $target HTTP/1.1
               |Host: test.com:8080
               |User-Agent: pekko-http/1.0.0
               |Content-Length: 0
               |
               |"""
          }
        HttpRequest(GET, Uri("http://test.com:8080?page=2")) should renderTo {
          """GET http://test.com:8080?page=2 HTTP/1.1
            |Host: test.com:8080
            |User-Agent: pekko-http/1.0.0
            |
            |"""
        }
      }

      "GET request with a URI that requires encoding" in new TestSetup() {
        HttpRequest(GET, "/abc<def") should renderTo {
          """GET /abc%3Cdef HTTP/1.1
            |Host: test.com:8080
            |User-Agent: pekko-http/1.0.0
            |
            |"""
        }
      }

      "GET request to a literal IPv6 address" in new TestSetup(serverAddress = new InetSocketAddress("[::1]", 8080)) {
        HttpRequest(GET, uri = "/abc") should renderTo {
          """GET /abc HTTP/1.1
            |Host: [0:0:0:0:0:0:0:1]:8080
            |User-Agent: pekko-http/1.0.0
            |
            |"""
        }
      }

      "leave out a Content-Type with characters that are illegal in a header" in new TestSetup() {
        val Right(contentType) = ContentType.parse("text/x-foo; a=\"b\u010d\u010aTransfer-Encoding: chunked\"")
        HttpRequest(POST, "/abc", List(Host("spray.io")), HttpEntity(contentType, ByteString("hi"))) should renderTo {
          """POST /abc HTTP/1.1
            |Host: spray.io
            |User-Agent: pekko-http/1.0.0
            |Content-Length: 2
            |
            |hi"""
        }
      }

      "POST request, a few headers (incl. a custom Host header) and no body" in new TestSetup() {
        HttpRequest(POST, "/abc/xyz",
          List(
            RawHeader("X-Fancy", "naa"),
            Link(Uri("http://pekko.apache.org"), LinkParams.first),
            Host("spray.io", 9999))) should renderTo {
          """POST /abc/xyz HTTP/1.1
            |X-Fancy: naa
            |Link: <http://pekko.apache.org>; rel=first
            |Host: spray.io:9999
            |User-Agent: pekko-http/1.0.0
            |Content-Length: 0
            |
            |"""
        }
      }

      "PUT request, a few headers and a body" in new TestSetup() {
        HttpRequest(PUT, "/abc/xyz",
          List(
            RawHeader("X-Fancy", "naa"),
            RawHeader("Cache-Control", "public"),
            Host("spray.io"))).withEntity("The content please!") should renderTo {
          """PUT /abc/xyz HTTP/1.1
            |X-Fancy: naa
            |Cache-Control: public
            |Host: spray.io
            |User-Agent: pekko-http/1.0.0
            |Content-Type: text/plain; charset=UTF-8
            |Content-Length: 19
            |
            |The content please!"""
        }
      }

      "PUT request, a few headers and a body with suppressed content type" in new TestSetup() {
        HttpRequest(PUT, "/abc/xyz",
          List(
            RawHeader("X-Fancy", "naa"),
            RawHeader("Cache-Control", "public"),
            Host("spray.io")),
          HttpEntity(ContentTypes.NoContentType, ByteString("The content please!"))) should renderTo {
          """PUT /abc/xyz HTTP/1.1
            |X-Fancy: naa
            |Cache-Control: public
            |Host: spray.io
            |User-Agent: pekko-http/1.0.0
            |Content-Length: 19
            |
            |The content please!"""
        }
      }

      "PUT request with Content-Location metadata" in new TestSetup() {
        HttpRequest(PUT, "/draft", List(`Content-Location`(Uri("previous"))))
          .withEntity("draft") should renderTo {
          """PUT /draft HTTP/1.1
            |Content-Location: previous
            |Host: test.com:8080
            |User-Agent: pekko-http/1.0.0
            |Content-Type: text/plain; charset=UTF-8
            |Content-Length: 5
            |
            |draft"""
        }
      }

      "PUT request with a custom Transfer-Encoding header (chunked instead of Content-Length)" in new TestSetup() {
        HttpRequest(PUT, "/abc/xyz", List(`Transfer-Encoding`(TransferEncodings.Extension("fancy"))))
          .withEntity("The content please!") should renderTo {
          """PUT /abc/xyz HTTP/1.1
              |Transfer-Encoding: fancy, chunked
              |Host: test.com:8080
              |User-Agent: pekko-http/1.0.0
              |Content-Type: text/plain; charset=UTF-8
              |
              |13
              |The content please!
              |0
              |
              |"""
        }
      }

      "PUT request with a custom Transfer-Encoding header and a Default entity" in new TestSetup() {
        HttpRequest(PUT, "/abc/xyz", List(`Transfer-Encoding`(TransferEncodings.gzip)),
          HttpEntity.Default(ContentTypes.`text/plain(UTF-8)`, 19,
            source(ByteString("The content"), ByteString(" please!")))) should renderTo {
          """PUT /abc/xyz HTTP/1.1
              |Transfer-Encoding: gzip, chunked
              |Host: test.com:8080
              |User-Agent: pekko-http/1.0.0
              |Content-Type: text/plain; charset=UTF-8
              |
              |b
              |The content
              |8
              | please!
              |0
              |
              |"""
        }
      }

      "POST request with a custom Transfer-Encoding header and no body" in new TestSetup() {
        HttpRequest(POST, "/abc/xyz", List(`Transfer-Encoding`(TransferEncodings.Extension("fancy")))) should
        renderTo {
          """POST /abc/xyz HTTP/1.1
              |Transfer-Encoding: fancy, chunked
              |Host: test.com:8080
              |User-Agent: pekko-http/1.0.0
              |
              |0
              |
              |"""
        }
      }

      "HEAD request with a custom Transfer-Encoding header (no request content, so no chunked body)" in
      new TestSetup() {
        HttpRequest(HEAD, "/abc/xyz", List(`Transfer-Encoding`(TransferEncodings.Extension("fancy")))) should
        renderTo {
          """HEAD /abc/xyz HTTP/1.1
              |Transfer-Encoding: fancy
              |Host: test.com:8080
              |User-Agent: pekko-http/1.0.0
              |
              |"""
        }
      }

      "DELETE request without headers and without body" in new TestSetup() {
        HttpRequest(DELETE, "/abc") should renderTo {
          """DELETE /abc HTTP/1.1
            |Host: test.com:8080
            |User-Agent: pekko-http/1.0.0
            |
            |"""
        }
      }
    }

    "proper render a chunked" - {

      "PUT request with empty chunk stream and custom Content-Type" in new TestSetup() {
        HttpRequest(PUT, "/abc/xyz", entity = Chunked(ContentTypes.`text/plain(UTF-8)`, Source.empty)) should renderTo {
          """PUT /abc/xyz HTTP/1.1
            |Host: test.com:8080
            |User-Agent: pekko-http/1.0.0
            |Content-Type: text/plain; charset=UTF-8
            |Content-Length: 0
            |
            |"""
        }
      }

      "POST request with body" in new TestSetup() {
        HttpRequest(POST, "/abc/xyz",
          entity = Chunked(
            ContentTypes.`text/plain(UTF-8)`,
            source("XXXX", "ABCDEFGHIJKLMNOPQRSTUVWXYZ"))) should renderTo {
          """POST /abc/xyz HTTP/1.1
              |Host: test.com:8080
              |User-Agent: pekko-http/1.0.0
              |Transfer-Encoding: chunked
              |Content-Type: text/plain; charset=UTF-8
              |
              |4
              |XXXX
              |1a
              |ABCDEFGHIJKLMNOPQRSTUVWXYZ
              |0
              |
              |"""
        }
      }

      "POST request with data chunk extensions" in
      new TestSetup(serverAddress = InetSocketAddress.createUnresolved("test.com", 8080)) {
        val chunks: List[ChunkStreamPart] =
          List(Chunk(ByteString("first"), "label=sample;part=first"), Chunk("second"), LastChunk)
        HttpRequest(POST, "/chunk-extensions",
          entity = Chunked(ContentTypes.`application/octet-stream`, Source(chunks))) should renderTo {
          """POST /chunk-extensions HTTP/1.1
            |Host: test.com:8080
            |User-Agent: pekko-http/1.0.0
            |Transfer-Encoding: chunked
            |Content-Type: application/octet-stream
            |
            |5;label=sample;part=first
            |first
            |6
            |second
            |0
            |
            |"""
        }
      }

      "POST request with chunked body and explicit LastChunk" in new TestSetup() {
        val chunks =
          List(
            ChunkStreamPart("XXXX"),
            ChunkStreamPart("ABCDEFGHIJKLMNOPQRSTUVWXYZ"),
            LastChunk)

        HttpRequest(POST, "/abc/xyz",
          entity = Chunked(
            ContentTypes.`text/plain(UTF-8)`,
            Source(chunks))) should renderTo {
          """POST /abc/xyz HTTP/1.1
            |Host: test.com:8080
            |User-Agent: pekko-http/1.0.0
            |Transfer-Encoding: chunked
            |Content-Type: text/plain; charset=UTF-8
            |
            |4
            |XXXX
            |1a
            |ABCDEFGHIJKLMNOPQRSTUVWXYZ
            |0
            |
            |"""
        }
      }

      "POST request with chunked body and trailer fields that are not allowed in a trailer section" in new TestSetup() {
        val chunks =
          List(
            ChunkStreamPart("XXXX"),
            LastChunk("",
              List(
                RawHeader("X-Checksum", "abc"),
                RawHeader("Content-Length", "4"),
                RawHeader("Transfer-Encoding", "chunked"),
                Host("other.example.com"),
                RawHeader("Connection", "close"),
                RawHeader("Trailer", "X-Checksum"),
                RawHeader("Content-Type", "text/html"))))

        HttpRequest(POST, "/abc/xyz",
          entity = Chunked(
            ContentTypes.`text/plain(UTF-8)`,
            Source(chunks))) should renderTo {
          """POST /abc/xyz HTTP/1.1
            |Host: test.com:8080
            |User-Agent: pekko-http/1.0.0
            |Transfer-Encoding: chunked
            |Content-Type: text/plain; charset=UTF-8
            |
            |4
            |XXXX
            |0
            |X-Checksum: abc
            |
            |"""
        }
      }

      "POST request with chunked body and extra LastChunks at the end (which should be ignored)" in new TestSetup() {
        val chunks =
          List(
            ChunkStreamPart("XXXX"),
            ChunkStreamPart("ABCDEFGHIJKLMNOPQRSTUVWXYZ"),
            LastChunk,
            LastChunk)

        HttpRequest(POST, "/abc/xyz",
          entity = Chunked(
            ContentTypes.`text/plain(UTF-8)`,
            Source(chunks))) should renderTo {
          """POST /abc/xyz HTTP/1.1
            |Host: test.com:8080
            |User-Agent: pekko-http/1.0.0
            |Transfer-Encoding: chunked
            |Content-Type: text/plain; charset=UTF-8
            |
            |4
            |XXXX
            |1a
            |ABCDEFGHIJKLMNOPQRSTUVWXYZ
            |0
            |
            |"""
        }
      }

      "POST request with custom Transfer-Encoding header" in new TestSetup() {
        HttpRequest(POST, "/abc/xyz", List(`Transfer-Encoding`(TransferEncodings.Extension("fancy"))),
          entity =
            Chunked(ContentTypes.`text/plain(UTF-8)`, source("XXXX", "ABCDEFGHIJKLMNOPQRSTUVWXYZ"))) should renderTo {
          """POST /abc/xyz HTTP/1.1
              |Transfer-Encoding: fancy, chunked
              |Host: test.com:8080
              |User-Agent: pekko-http/1.0.0
              |Content-Type: text/plain; charset=UTF-8
              |
              |4
              |XXXX
              |1a
              |ABCDEFGHIJKLMNOPQRSTUVWXYZ
              |0
              |
              |"""
        }
      }

      "POST request with several Transfer-Encoding headers (one field, with chunked once as the final coding)" in
      new TestSetup() {
        val fancy = `Transfer-Encoding`(TransferEncodings.Extension("fancy"))
        val gzipChunked = `Transfer-Encoding`(TransferEncodings.gzip, TransferEncodings.chunked)
        val onlyChunked = `Transfer-Encoding`(TransferEncodings.chunked)
        val other = RawHeader("X-Fancy", "of course")

        for {
          (headers, expected) <- List(
            List(fancy, other, gzipChunked) -> "fancy, gzip, chunked",
            List(gzipChunked, other, fancy) -> "gzip, fancy, chunked",
            List(onlyChunked, fancy, onlyChunked, other) -> "fancy, chunked")
          entity <- List[RequestEntity](Chunked(ContentTypes.`text/plain(UTF-8)`, source("XXXX")), "XXXX")
        } HttpRequest(POST, "/abc/xyz", headers, entity) should renderTo {
          s"""POST /abc/xyz HTTP/1.1
             |X-Fancy: of course
             |Transfer-Encoding: $expected
             |Host: test.com:8080
             |User-Agent: pekko-http/1.0.0
             |Content-Type: text/plain; charset=UTF-8
             |
             |4
             |XXXX
             |0
             |
             |"""
        }
      }

      "POST request with a transfer coding that is illegal in a header (framed as without the coding)" in
      new TestSetup() {
        val fancy = `Transfer-Encoding`(TransferEncodings.Extension("fancy"))
        val illegal = `Transfer-Encoding`(TransferEncodings.Extension("b\r\nad"))

        for (transferEncodings <- List(List(illegal), List(illegal, fancy), List(fancy, illegal))) {
          HttpRequest(POST, "/abc/xyz", transferEncodings,
            Chunked(ContentTypes.`text/plain(UTF-8)`, source("XXXX"))) should renderTo {
            """POST /abc/xyz HTTP/1.1
              |Host: test.com:8080
              |User-Agent: pekko-http/1.0.0
              |Transfer-Encoding: chunked
              |Content-Type: text/plain; charset=UTF-8
              |
              |4
              |XXXX
              |0
              |
              |"""
          }
          HttpRequest(POST, "/abc/xyz", transferEncodings, "XXXX") should renderTo {
            """POST /abc/xyz HTTP/1.1
              |Host: test.com:8080
              |User-Agent: pekko-http/1.0.0
              |Content-Type: text/plain; charset=UTF-8
              |Content-Length: 4
              |
              |XXXX"""
          }
        }
      }
    }

    "properly handle the User-Agent header" - {
      "if no default is set and no explicit User-Agent header given" in new TestSetup(None) {
        HttpRequest(GET, "/abc") should renderTo {
          """GET /abc HTTP/1.1
            |Host: test.com:8080
            |
            |"""
        }
      }
      "if a default is set but an explicit User-Agent header given" in new TestSetup() {
        HttpRequest(GET, "/abc", List(`User-Agent`("user-ua/1.0"))) should renderTo {
          """GET /abc HTTP/1.1
            |User-Agent: user-ua/1.0
            |Host: test.com:8080
            |
            |"""
        }
      }
    }
    "render a CustomHeader header" - {
      "if renderInRequests = true" in new TestSetup(None) {
        case class MyHeader(number: Int) extends CustomHeader {
          def renderInRequests = true
          def renderInResponses = false
          def name: String = "X-My-Header"
          def value: String = s"No$number"
        }
        HttpRequest(GET, "/abc", List(MyHeader(5))) should renderTo {
          """GET /abc HTTP/1.1
            |X-My-Header: No5
            |Host: test.com:8080
            |
            |"""
        }
      }
      "not if renderInRequests = false" in new TestSetup(None) {
        case class MyInternalHeader(number: Int) extends CustomHeader {
          def renderInRequests = false
          def renderInResponses = false
          def name: String = "X-My-Internal-Header"
          def value: String = s"No$number"
        }
        HttpRequest(GET, "/abc", List(MyInternalHeader(5))) should renderTo {
          """GET /abc HTTP/1.1
            |Host: test.com:8080
            |
            |"""
        }
      }
    }

    "properly use URI from Raw-Request-URI header if present" - {
      "preserve an explicit target for a pathless URI and preserve CONNECT authority" in new TestSetup() {
        val cases = Seq((GET, Uri("?page=2"), "/selected"), (CONNECT, Uri./, "test.com:8080"))
        for ((method, uri, target) <- cases)
          HttpRequest(method, uri, List(`Raw-Request-URI`(target))) should renderTo {
            s"""${method.value} $target HTTP/1.1
               |Host: test.com:8080
               |User-Agent: pekko-http/1.0.0
               |
               |"""
          }
      }

      "GET request with Raw-Request-URI" in new TestSetup() {
        HttpRequest(GET, "/abc", List(`Raw-Request-URI`("/def"))) should renderTo {
          """GET /def HTTP/1.1
            |Host: test.com:8080
            |User-Agent: pekko-http/1.0.0
            |
            |"""
        }
      }

      "GET request with Raw-Request-URI sends raw URI even with invalid utf8 characters" in new TestSetup() {
        HttpRequest(GET, "/abc", List(`Raw-Request-URI`("/def%80%fe%ff"))) should renderTo {
          """GET /def%80%fe%ff HTTP/1.1
            |Host: test.com:8080
            |User-Agent: pekko-http/1.0.0
            |
            |"""
        }
      }
    }
  }

  override def afterAll() = TestKit.shutdownActorSystem(system)

  class TestSetup(
      val userAgent: Option[`User-Agent`] = Some(`User-Agent`("pekko-http/1.0.0")),
      serverAddress: InetSocketAddress = new InetSocketAddress("test.com", 8080))
      extends HttpRequestRendererFactory(userAgent, requestHeaderSizeHint = 64, NoLogging) {

    def awaitAtMost: FiniteDuration = 4.seconds.dilated

    def renderTo(expected: String): Matcher[HttpRequest] =
      equal(expected.stripMarginWithNewline("\r\n")).matcher[String].compose { request =>
        val byteStringSource = renderToSource(RequestRenderingContext(request, Host(serverAddress)))
        val future = byteStringSource.limit(1000).runWith(Sink.seq).map(_.reduceLeft(_ ++ _).utf8String)
        Await.result(future, awaitAtMost)
      }
  }

  def source[T](elems: T*) = Source(elems.toList)
}
