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

package org.apache.pekko.http.impl.engine.client

import scala.concurrent.ExecutionContext

import com.typesafe.config.ConfigFactory
import scala.concurrent.duration._
import scala.reflect.ClassTag
import scala.util.control.NoStackTrace

import org.scalatest.Inside
import org.apache.pekko
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.util.ByteString
import pekko.event.NoLogging
import pekko.stream.{ ClosedShape, Materializer }
import pekko.stream.TLSProtocol._
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.StreamTestKit
import pekko.stream.scaladsl._
import pekko.http.scaladsl.model.HttpEntity._
import pekko.http.scaladsl.model.HttpMethods._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers._
import pekko.http.impl.engine.rendering.{
  DateHeaderRendering,
  HttpResponseRendererFactory,
  RenderSupport,
  ResponseRenderingContext,
  ResponseRenderingOutput
}
import pekko.http.impl.util._
import pekko.testkit._

class LowLevelOutgoingConnectionSpec extends PekkoSpecWithMaterializer with Inside {
  implicit val dispatcher: ExecutionContext = system.dispatcher

  "The connection-level client implementation" should {

    "handle a request/response round-trip".which {

      "has a request with empty entity" in new TestSetup {
        sendStandardRequest()
        sendWireData(
          """HTTP/1.1 200 OK
            |Content-Length: 0
            |
            |""")

        expectResponse() shouldEqual HttpResponse()

        requestsSub.sendComplete()
        netOut.expectComplete()
        netInSub.sendComplete()
        responses.expectComplete()
      }

      "preserves a relative Location in a 201 Created response" in new TestSetup {
        val target = Uri("http://example.com/reports/")
        requestsSub.sendNext(HttpRequest(POST, target.toRelative))
        expectWireData(
          """POST /reports/ HTTP/1.1
            |Host: example.com
            |User-Agent: pekko-http/test
            |Content-Length: 0
            |
            |""")

        sendWireData(
          """HTTP/1.1 201 Created
            |Location: 42
            |Content-Type: text/plain
            |Content-Length: 12
            |
            |Report ready""")

        val response = expectResponse()
        response.status shouldBe StatusCodes.Created
        val location = response.header[Location].getOrElse(fail("Expected a modeled Location header"))
        location.uri.isRelative shouldBe true
        location.uri.toString shouldBe "42"
        location.uri.resolvedAgainst(target).toString shouldBe "http://example.com/reports/42"
        val entity = response.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated)
        entity.data shouldBe ByteString("Report ready")

        requestsSub.sendComplete()
        netOut.expectComplete()
        netInSub.sendComplete()
        responses.expectComplete()
      }

      "preserves a path-relative Location in a 301 before the next application request" in new TestSetup {
        requestsSub.sendNext(HttpRequest(uri = Uri("/guide/old")))
        expectWireData(
          """GET /guide/old HTTP/1.1
            |Host: example.com
            |User-Agent: pekko-http/test
            |
            |""")

        sendWireData(
          """HTTP/1.1 301 Moved Permanently
            |Location: current
            |Content-Length: 0
            |
            |""")

        val response = expectResponse()
        response.status shouldBe StatusCodes.MovedPermanently
        val location = response.header[Location].getOrElse(fail("Expected a modeled Location header"))
        location.uri.isRelative shouldBe true
        location.uri.toString shouldBe "current"

        requestsSub.sendNext(HttpRequest(uri = Uri("/health")))
        expectWireData(
          """GET /health HTTP/1.1
            |Host: example.com
            |User-Agent: pekko-http/test
            |
            |""")
        sendWireData(
          """HTTP/1.1 200 OK
            |Content-Length: 5
            |
            |ready""")

        val nextResponse = expectResponse()
        nextResponse.status shouldBe StatusCodes.OK
        val entity = nextResponse.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated)
        entity.data shouldBe ByteString("ready")

        requestsSub.sendComplete()
        netOut.expectComplete()
        closeNetworkInput()
        responses.expectComplete()
      }

      "preserves a path-relative Location and body in a 308 response to a POST" in new TestSetup {
        requestsSub.sendNext(HttpRequest(POST, Uri("/reports/source")))
        expectWireData(
          """POST /reports/source HTTP/1.1
            |Host: example.com
            |User-Agent: pekko-http/test
            |Content-Length: 0
            |
            |""")

        sendWireData(
          """HTTP/1.1 308 Permanent Redirect
            |Location: published
            |Content-Type: text/plain
            |Content-Length: 5
            |
            |moved""")

        val response = expectResponse()
        response.status shouldBe StatusCodes.PermanentRedirect
        val location = response.header[Location].getOrElse(fail("Expected a modeled Location header"))
        location.uri.isRelative shouldBe true
        location.uri.toString shouldBe "published"
        val entity = response.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated)
        entity.data shouldBe ByteString("moved")

        sendStandardRequest()
        sendWireData(
          """HTTP/1.1 200 OK
            |Content-Length: 0
            |
            |""")
        expectResponse().status shouldBe StatusCodes.OK

        requestsSub.sendComplete()
        netOut.expectComplete()
        closeNetworkInput()
        responses.expectComplete()
      }

      "has a request with default entity" in new TestSetup {
        val probe = TestPublisher.manualProbe[ByteString]()
        requestsSub.sendNext(HttpRequest(PUT,
          entity = HttpEntity(ContentTypes.`application/octet-stream`, 8, Source.fromPublisher(probe))))
        expectWireData(
          """PUT / HTTP/1.1
            |Host: example.com
            |User-Agent: pekko-http/test
            |Content-Type: application/octet-stream
            |Content-Length: 8
            |
            |""")
        val sub = probe.expectSubscription()
        sub.expectRequest()
        sub.sendNext(ByteString("ABC"))
        expectWireData("ABC")
        sub.sendNext(ByteString("DEF"))
        expectWireData("DEF")
        sub.sendNext(ByteString("XY"))
        expectWireData("XY")
        sub.sendComplete()

        sendWireData(
          """HTTP/1.1 200 OK
            |Content-Length: 0
            |
            |""")

        expectResponse() shouldEqual HttpResponse()

        requestsSub.sendComplete()
        netOut.expectComplete()
        netInSub.sendComplete()
        responses.expectComplete()
      }

      "preserves a relative Content-Location in a 200 POST response" in new TestSetup {
        val target = Uri("http://example.com/orders/")
        requestsSub.sendNext(HttpRequest(POST, target.toRelative))
        expectWireData(
          """POST /orders/ HTTP/1.1
            |Host: example.com
            |User-Agent: pekko-http/test
            |Content-Length: 0
            |
            |""")

        sendWireData(
          """HTTP/1.1 200 OK
            |Content-Location: receipts/42
            |Content-Type: text/plain
            |Content-Length: 10
            |
            |Receipt 42""")

        val response = expectResponse()
        response.status shouldBe StatusCodes.OK
        val receipt = response.header[`Content-Location`].getOrElse(fail("Expected a modeled Content-Location header"))
        receipt.uri.isRelative shouldBe true
        receipt.uri.toString shouldBe "receipts/42"
        receipt.uri.resolvedAgainst(target).toString shouldBe "http://example.com/orders/receipts/42"
        response.header("location") shouldBe None
        val entity = response.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated)
        entity.data shouldBe ByteString("Receipt 42")

        requestsSub.sendComplete()
        netOut.expectComplete()
        netInSub.sendComplete()
        responses.expectComplete()
      }

      "preserves both Content-Language tags from separate response fields" in new TestSetup {
        sendStandardRequest()
        sendWireData(
          """HTTP/1.1 200 OK
            |Content-Language: en
            |Content-Language: en
            |Content-Type: text/plain
            |Content-Length: 7
            |
            |Receipt""")

        val response = expectResponse()
        response.status shouldBe StatusCodes.OK
        val tags = response.headers[`Content-Language`].flatMap(_.languages)
        tags.map(tag => (tag.primaryTag, tag.subTags)) shouldBe Seq(("en", Nil), ("en", Nil))
        val entity = response.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated)
        entity.data shouldBe ByteString("Receipt")

        requestsSub.sendComplete()
        netOut.expectComplete()
        netInSub.sendComplete()
        responses.expectComplete()
      }

      "has a response with a chunked entity" in new TestSetup {
        sendStandardRequest()
        sendWireData(
          """HTTP/1.1 200 OK
            |Transfer-Encoding: chunked
            |
            |""")

        val HttpResponse(_, _, HttpEntity.Chunked(ct, chunks), _) = expectResponse()
        ct shouldEqual ContentTypes.`application/octet-stream`

        val probe = TestSubscriber.manualProbe[ChunkStreamPart]()
        chunks.runWith(Sink.fromSubscriber(probe))
        val sub = probe.expectSubscription()

        sendWireData("3\nABC\n")
        sub.request(1)
        probe.expectNext(HttpEntity.Chunk("ABC"))

        sendWireData("4\nDEFX\n")
        sub.request(1)
        probe.expectNext(HttpEntity.Chunk("DEFX"))

        sendWireData("0\n\n")
        sub.request(1)
        probe.expectNext(HttpEntity.LastChunk)
        sub.request(1)
        probe.expectComplete()

        requestsSub.sendComplete()
        netOut.expectComplete()
        responses.expectComplete()
      }

      "publish ordered Connection options on an ordinary HTTP/1.1 response" in Utils.assertAllStagesStopped(
        new TestSetup {
          try {
            sendStandardRequest()
            sendWireData("""HTTP/1.1 200 OK
                           |Connection: keep-alive
                           |X-Between: ordinary
                           |Connection: example-option
                           |Content-Length: 5
                           |
                           |hello""")

            val response = expectResponse()
            response.status shouldBe StatusCodes.OK
            response.headers.collect { case connection: Connection => connection.tokens } shouldBe
            Seq(Seq("keep-alive", "example-option"))
            response.headers.map(_.lowercaseName) shouldBe Seq("connection", "x-between")
            response.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated).data shouldBe ByteString("hello")

            sendStandardRequest()
            sendWireData("""HTTP/1.1 200 OK
                           |Connection: keep-alive
                           |Content-Length: 0
                           |
                           |""")
            val next = expectResponse()
            next.headers.collect { case connection: Connection => connection.tokens } shouldBe Seq(Seq("keep-alive"))
            next.entity.isKnownEmpty shouldBe true
          } finally {
            netOutSub.cancel()
            responsesSub.cancel()
          }
        })

      "has a response with a chunked entity and Connection: close" in new TestSetup {
        sendStandardRequest()

        sendWireData(
          """HTTP/1.1 200 OK
            |Transfer-Encoding: chunked
            |Connection: close
            |
            |""")
        sendWireData("3\nABC\n")
        sendWireData("4\nDEFX\n")
        sendWireData("0\n\n")

        val HttpResponse(_, _, HttpEntity.Chunked(ct, chunks), _) = expectResponse()
        ct shouldEqual ContentTypes.`application/octet-stream`

        val probe = TestSubscriber.manualProbe[ChunkStreamPart]()
        chunks.runWith(Sink.fromSubscriber(probe))
        val sub = probe.expectSubscription()
        sub.request(4)
        probe.expectNext(HttpEntity.Chunk("ABC"))
        probe.expectNext(HttpEntity.Chunk("DEFX"))
        probe.expectNext(HttpEntity.LastChunk)
        probe.expectComplete()

        // explicit `requestsSub.sendComplete()` not needed
        netOut.expectComplete()
        responses.expectComplete()
      }

      "has a request with a chunked entity and Connection: close" in new TestSetup {
        requestsSub.sendNext(HttpRequest(
          entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, Source(List("ABC", "DEFX").map(ByteString(_)))),
          headers = List(Connection("close"))))

        expectWireData(
          """GET / HTTP/1.1
            |Connection: close
            |Host: example.com
            |User-Agent: pekko-http/test
            |Transfer-Encoding: chunked
            |Content-Type: text/plain; charset=UTF-8
            |
            |""")
        expectWireData("3\nABC\n")
        expectWireData("4\nDEFX\n")
        expectWireData("0\n\n")

        sendWireData(
          """HTTP/1.1 200 OK
            |Connection: close
            |Content-Length: 0
            |
            |""")

        expectResponse()

        // explicit `requestsSub.sendComplete()` not needed
        responses.expectComplete()
        netOut.expectComplete()
      }

      "has a request with a overridden User-Agent RawHeader" in new TestSetup {
        val request = HttpRequest().addHeader(RawHeader("User-Agent", "pekko-http/test-overridden"))
        requestsSub.sendNext(request)
        expectWireData(
          """GET / HTTP/1.1
            |User-Agent: pekko-http/test-overridden
            |Host: example.com
            |
            |""")

        sendWireData(
          """HTTP/1.1 200 OK
            |Content-Length: 0
            |
            |""")

        expectResponse() shouldEqual HttpResponse()

        requestsSub.sendComplete()
        netOut.expectComplete()
        netInSub.sendComplete()
        responses.expectComplete()
      }

      "has a request with a overridden Host RawHeader" in new TestSetup {
        val request = HttpRequest().addHeader(RawHeader("Host", "testhost.com"))
        requestsSub.sendNext(request)
        expectWireData(
          """GET / HTTP/1.1
            |Host: testhost.com
            |User-Agent: pekko-http/test
            |
            |""")

        sendWireData(
          """HTTP/1.1 200 OK
            |Content-Length: 0
            |
            |""")

        expectResponse() shouldEqual HttpResponse()

        requestsSub.sendComplete()
        netOut.expectComplete()
        netInSub.sendComplete()
        responses.expectComplete()
      }

      "exhibits eager request stream completion" in new TestSetup {
        requestsSub.sendNext(HttpRequest())
        requestsSub.sendComplete()
        expectWireData(
          """GET / HTTP/1.1
            |Host: example.com
            |User-Agent: pekko-http/test
            |
            |""")

        sendWireData(
          """HTTP/1.1 200 OK
            |Content-Length: 0
            |
            |""")

        expectResponse() shouldEqual HttpResponse()

        netOut.expectComplete()
        netInSub.sendComplete()
        responses.expectComplete()
      }
    }

    "complete an HTTP/1.1 fixed-length body when the peer closes after its final segment" in
    StreamTestKit.assertAllStagesStopped(new TestSetup {
      val first = ByteString("first body segment")
      val last = ByteString("last body segment")

      sendStandardRequest()
      sendWireData(
        """HTTP/1.1 200 OK
          |Content-Type: application/octet-stream
          |Content-Length: 35
          |
          |""")
      val received = expectResponse()
      received.status shouldBe StatusCodes.OK
      received.protocol shouldBe HttpProtocols.`HTTP/1.1`
      received.entity shouldBe a[HttpEntity.Default]
      received.entity.contentLengthOption shouldBe Some(35L)

      val body = TestSubscriber.probe[ByteString]()
      received.entity.dataBytes.runWith(Sink.fromSubscriber(body))
      body.request(3)
      sendWireData(first)
      body.expectNext(first)

      // The peer completes its transport input only after sending all the declared bytes.
      sendWireData(last)
      closeNetworkInput()

      body.expectNext(last).expectComplete()
      responses.expectComplete()
      netOut.expectComplete()
      requestsSub.expectCancellation()
    })

    "close the connection if response entity stream has been cancelled" in new TestSetup(
      config = "pekko.http.client.cancelled-response-entity-drain-timeout = 0") {
      // two requests are sent in order to make sure that connection
      // isn't immediately closed after the first one by the server
      requestsSub.sendNext(HttpRequest())
      requestsSub.sendNext(HttpRequest())
      requestsSub.sendComplete()

      expectWireData(
        """GET / HTTP/1.1
          |Host: example.com
          |User-Agent: pekko-http/test
          |
          |""")

      // two chunks sent by server
      sendWireData(
        """HTTP/1.1 200 OK
          |Transfer-Encoding: chunked
          |
          |6
          |abcdef
          |6
          |abcdef
          |0
          |
          |""")

      inside(expectResponse()) {
        case HttpResponse(StatusCodes.OK, _, HttpEntity.Chunked(_, data), _) =>
          val dataProbe = TestSubscriber.manualProbe[ChunkStreamPart]()
          // but only one consumed by server
          data.take(1).to(Sink.fromSubscriber(dataProbe)).run()
          val sub = dataProbe.expectSubscription()
          sub.request(1)
          dataProbe.expectNext(Chunk(ByteString("abcdef")))
          dataProbe.expectComplete()
          // connection is closed once requested elements are consumed
          netInSub.expectCancellation()
      }
    }

    "deliver the rest of a response after the network has stopped accepting requests" in new TestSetup(
      // apply a cancellation right away, so that the test does not need to wait for it
      config = "pekko.http.client.stream-cancellation-delay = 0s") {
      // includes the cancellation strategy, unlike the blueprint alone
      override def clientLayer: Http.ClientLayer = Http().clientLayer(Host("example.com"), settings, NoLogging)

      sendStandardRequest()
      sendWireData(
        """HTTP/1.1 200 OK
          |Connection: close
          |Content-Length: 6
          |
          |abc""")
      val HttpResponse(StatusCodes.OK, _, entity, _) = expectResponse(): @unchecked
      val data = TestSubscriber.probe[ByteString]()
      entity.dataBytes.runWith(Sink.fromSubscriber(data))
      data.requestNext(ByteString("abc"))

      // This is what the TLS stage does when the server has closed the connection while the end of the response is still
      // buffered because the user has not read it yet.
      netOutSub.cancel()
      requestsSub.expectCancellation()
      sendWireData(ByteString("def"))
      closeNetworkInput()

      data.request(2)
      data.expectNext(ByteString("def"))
      data.expectComplete()
      responses.expectComplete()
    }

    "read the rest of a cancelled response entity and" should {
      // Timing out is tested separately. Everything else must not depend on the time.
      val drainConfig = """
        pekko.http.client.cancelled-response-entity-drain-timeout = 1 hour
        pekko.http.client.cancelled-response-entity-drain-max-bytes = 20
        """
      class DrainSetup(config: String = "") extends TestSetup(config = drainConfig + "\n" + config) {
        val appFailure = new RuntimeException("The application failed to read the response") with NoStackTrace

        /** Reads the given number of elements and then fails, or cancels at once if it is zero. */
        def failAfter(response: HttpResponse, elements: Int): Unit = {
          // when all stages have stopped, the connection has been told about the cancellation
          val entityMaterializer = Materializer(system)
          StreamTestKit.assertAllStagesStopped {
            if (elements == 0) response.entity.dataBytes.runWith(Sink.cancelled)(entityMaterializer)
            else
              response.entity.dataBytes.zipWithIndex.runWith(Sink.foreach { case (_, ix) =>
                if (ix == elements - 1) throw appFailure
              })(entityMaterializer).failed.awaitResult(3.seconds.dilated) shouldBe appFailure
          }(entityMaterializer)
          entityMaterializer.shutdown()
        }

        def expectClosed(): Unit = {
          netInSub.expectCancellation()
          responses.expectError(appFailure)
        }

        def expectNextRequestAndResponse(): Unit = {
          sendStandardRequest()
          sendWireData(
            """HTTP/1.1 204 No Content
              |
              |""")
          expectResponse().status shouldEqual StatusCodes.NoContent
        }
        def sendFixedLength(contentLength: Int, data: String, headers: String = ""): Unit =
          sendWireData(s"HTTP/1.1 200 OK\r\nContent-Length: $contentLength\r\n$headers\r\n$data")
        def sendChunked(data: String): Unit =
          sendWireData(ByteString(s"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n$data"))
        def sendBytes(data: String): Unit = sendWireData(ByteString(data))
      }

      "reuse the connection after an entity with Content-Length" in new DrainSetup {
        sendStandardRequest()
        sendFixedLength(25, "1234567890")
        // 15 of 25 bytes are left, only what is left counts
        failAfter(expectResponse(), elements = 1)
        sendBytes("12345")
        sendBytes("1234567890")

        expectNextRequestAndResponse()
      }

      "reuse the connection after an entity that was cancelled without reading it" in new DrainSetup {
        sendStandardRequest()
        sendFixedLength(20, "1234567890")
        failAfter(expectResponse(), elements = 0)
        sendBytes("1234567890")

        expectNextRequestAndResponse()
      }

      "reuse the connection after a chunked entity with a trailer" in new DrainSetup {
        sendStandardRequest()
        sendChunked("3\r\nabc\r\n")
        failAfter(expectResponse(), elements = 1)
        sendBytes("a\r\n1234567890\r\n")
        sendBytes("a;ext=1\r\n1234567890\r\n0\r\nX-Trail")
        sendBytes("er: value\r\n\r\n")

        expectNextRequestAndResponse()
      }

      "only then send a request that is waiting" in new DrainSetup {
        sendStandardRequest()
        requestsSub.sendNext(HttpRequest())
        requestsSub.sendComplete()
        sendFixedLength(20, "1234567890")
        failAfter(expectResponse(), elements = 1)
        netOutSub.request(1)
        sendBytes("12345")
        netOut.expectNoMessage(100.millis)
        sendBytes("67890")

        netOut.expectNext().utf8String should startWith("GET / HTTP/1.1\r\n")
        sendFixedLength(0, "")
        expectResponse().status shouldEqual StatusCodes.OK
        responses.expectComplete()
      }

      "not apply the maximum content length" in new DrainSetup("""
        pekko.http.client.parsing.max-content-length = 5
        pekko.http.client.cancelled-response-entity-drain-max-bytes = 100
        """) {
        sendStandardRequest()
        sendChunked("3\r\nabc\r\n")
        failAfter(expectResponse(), elements = 1)
        sendBytes("a\r\n1234567890\r\n0\r\n\r\n")

        expectNextRequestAndResponse()
      }

      "close the connection when there are too many bytes" in new DrainSetup {
        sendStandardRequest()
        sendChunked("3\r\nabc\r\n")
        failAfter(expectResponse(), elements = 1)
        sendBytes("14\r\n12345678901234567890\r\n")
        sendBytes("1\r\n1\r\n")

        expectClosed()
      }

      "close the connection when it takes too long" in new DrainSetup(
        "pekko.http.client.cancelled-response-entity-drain-timeout = 1 ms") {
        sendStandardRequest()
        sendFixedLength(20, "1234567890")
        failAfter(expectResponse(), elements = 1)

        expectClosed()
      }

      "close the connection when the server closes it before the end of the entity" in new DrainSetup {
        sendStandardRequest()
        sendFixedLength(20, "1234567890")
        failAfter(expectResponse(), elements = 1)
        closeNetworkInput()

        responses.expectError(appFailure)
      }

      "close the connection when it fails before the end of the entity" in new DrainSetup {
        sendStandardRequest()
        sendFixedLength(20, "1234567890")
        failAfter(expectResponse(), elements = 1)
        netInSub.sendError(new RuntimeException("Connection reset by peer") with NoStackTrace)

        responses.expectError(appFailure)
      }

      "close the connection when the rest of the entity is malformed" in new DrainSetup {
        sendStandardRequest()
        sendChunked("3\r\nabc\r\n")
        failAfter(expectResponse(), elements = 1)
        sendBytes("not a chunk size\r\n")

        expectClosed()
      }

      "close the connection at once when Content-Length shows that there are too many bytes" in new DrainSetup {
        sendStandardRequest()
        sendFixedLength(31, "1234567890")
        failAfter(expectResponse(), elements = 1)

        expectClosed()
      }

      "close the connection at once when draining is switched off" in {
        for (setting <- Seq("timeout", "max-bytes"))
          new DrainSetup(s"pekko.http.client.cancelled-response-entity-drain-$setting = 0") {
            sendStandardRequest()
            sendFixedLength(20, "1234567890")
            failAfter(expectResponse(), elements = 1)

            expectClosed()
          }
      }

      "close the connection at once when it can't be reused" in {
        new DrainSetup {
          sendStandardRequest()
          sendFixedLength(20, "1234567890", headers = "Connection: close\r\n")
          failAfter(expectResponse(), elements = 1)

          expectClosed()
        }
        new DrainSetup {
          requestsSub.sendNext(HttpRequest(headers = Connection("close") :: Nil))
          netOutSub.request(1)
          netOut.expectNext().utf8String should include("Connection: close\r\n")
          // does not repeat the header
          sendFixedLength(20, "1234567890")
          failAfter(expectResponse(), elements = 1)

          expectClosed()
        }
        new DrainSetup {
          sendStandardRequest()
          // delimited by the end of the connection
          sendWireData(ByteString("HTTP/1.1 200 OK\r\n\r\nabc"))
          failAfter(expectResponse(), elements = 1)

          expectClosed()
        }
      }

      "close the connection at once while the request entity is still being sent" in new DrainSetup {
        val requestEntity = TestPublisher.probe[ByteString]()
        requestsSub.sendNext(HttpRequest(HttpMethods.POST,
          entity = HttpEntity(ContentTypes.`application/octet-stream`, 6, Source.fromPublisher(requestEntity))))
        expectWireData(
          """POST / HTTP/1.1
            |Host: example.com
            |User-Agent: pekko-http/test
            |Content-Type: application/octet-stream
            |Content-Length: 6
            |
            |""")
        requestEntity.sendNext(ByteString("abc"))
        expectWireData("abc")

        sendFixedLength(20, "1234567890")
        failAfter(expectResponse(), elements = 1)

        expectClosed()
        requestEntity.expectCancellation()
      }

      "reuse the connection when the request entity has been sent" in new DrainSetup {
        requestsSub.sendNext(HttpRequest(HttpMethods.POST,
          entity = HttpEntity(ContentTypes.`application/octet-stream`, 3, Source.single(ByteString("abc")))))
        expectWireData(
          """POST / HTTP/1.1
            |Host: example.com
            |User-Agent: pekko-http/test
            |Content-Type: application/octet-stream
            |Content-Length: 3
            |
            |""")
        expectWireData("abc")
        netOutSub.request(1)

        sendFixedLength(20, "1234567890")
        failAfter(expectResponse(), elements = 1)
        sendBytes("1234567890")

        expectNextRequestAndResponse()
      }
    }

    "proceed to next response once previous response's entity has been drained" in new TestSetup {
      def twice(action: => Unit): Unit = { action; action }

      twice {
        requestsSub.sendNext(HttpRequest())

        expectWireData(
          """GET / HTTP/1.1
            |Host: example.com
            |User-Agent: pekko-http/test
            |
            |""")

        sendWireData(
          """HTTP/1.1 200 OK
            |Transfer-Encoding: chunked
            |
            |6
            |abcdef
            |0
            |
            |""")

        val whenComplete = expectResponse().entity.dataBytes.runWith(Sink.ignore)
        whenComplete.futureValue should be(pekko.Done)
      }
    }

    "handle empty 205 responses on a persistent connection" should {
      for ((framing, body) <- Seq(
          "Content-Length: 0" -> "",
          "Transfer-Encoding: chunked" -> "0\n\n")) {
        s"consume $framing before the next response" in new TestSetup {
          sendStandardRequest()
          sendWireData(s"HTTP/1.1 205 Reset Content\n$framing\n\n$body")
          val reset = expectResponse()
          reset.status shouldEqual StatusCodes.ResetContent
          reset.entity.isKnownEmpty shouldBe true

          sendStandardRequest()
          sendWireData("HTTP/1.1 200 OK\nContent-Length: 0\n\n")
          expectResponse() shouldEqual HttpResponse()

          requestsSub.sendComplete()
          netOut.expectComplete()
          netInSub.sendComplete()
          responses.expectComplete()
        }
      }
    }

    "deliver an empty 205 without framing headers immediately on a persistent connection" in new TestSetup {
      sendStandardRequest()
      sendWireData("HTTP/1.1 205 Reset Content\n\n")
      val reset = expectResponse()
      reset.status shouldEqual StatusCodes.ResetContent
      reset.entity.isKnownEmpty shouldBe true

      // A server that keeps the connection open must not stall the next response.
      sendStandardRequest()
      sendWireData("HTTP/1.1 200 OK\nContent-Length: 0\n\n")
      expectResponse() shouldEqual HttpResponse()

      requestsSub.sendComplete()
      netOut.expectComplete()
      netInSub.sendComplete()
      responses.expectComplete()
    }

    "handle several requests on one persistent connection".which {
      "preserve case-distinct opaque ETags" in new TestSetup {
        for ((wireTag, expectedTag, expectedWeak) <- List(
            ("\"AbC\"", "AbC", false),
            ("\"aBc\"", "aBc", false),
            ("W/\"AbC\"", "AbC", true))) {
          sendStandardRequest()
          sendWireData(s"HTTP/1.1 200 OK\nETag: $wireTag\nContent-Length: 0\n\n")

          val response = expectResponse()
          response.status shouldBe StatusCodes.OK
          val tag = response.header[ETag].map(header => (header.etag.tag, header.etag.weak))
          tag shouldBe Some((expectedTag, expectedWeak))
        }

        requestsSub.sendComplete()
        netOut.expectComplete()
        netInSub.sendComplete()
        responses.expectComplete()
      }

      "has a first response that was chunked" in new TestSetup {
        requestsSub.sendNext(HttpRequest())
        expectWireData(
          """GET / HTTP/1.1
            |Host: example.com
            |User-Agent: pekko-http/test
            |
            |""")

        sendWireData(
          """HTTP/1.1 200 OK
            |Transfer-Encoding: chunked
            |
            |""")

        val HttpResponse(_, _, HttpEntity.Chunked(_, chunks), _) = expectResponse()

        val probe = TestSubscriber.manualProbe[ChunkStreamPart]()
        chunks.runWith(Sink.fromSubscriber(probe))
        val sub = probe.expectSubscription()

        sendWireData("3\nABC\n")
        sub.request(1)
        probe.expectNext(HttpEntity.Chunk("ABC"))

        sendWireData("0\n\n")
        sub.request(1)
        probe.expectNext(HttpEntity.LastChunk)
        sub.request(1)
        probe.expectComplete()

        // simulate that response is received before method bypass reaches response parser
        sendWireData(
          """HTTP/1.1 200 OK
            |Content-Length: 0
            |
            |""")

        responsesSub.request(1)

        requestsSub.sendNext(HttpRequest())
        expectWireData(
          """GET / HTTP/1.1
            |Host: example.com
            |User-Agent: pekko-http/test
            |
            |""")
        requestsSub.sendComplete()
        responses.expectNext(HttpResponse())

        netOut.expectComplete()
        netInSub.sendComplete()
        responses.expectComplete()
      }
    }

    "reuse a connection when the consumer of a chunked response entity stops at the last chunk" in new TestSetup {
      sendStandardRequest()
      sendWireData(
        """HTTP/1.1 200 OK
          |Transfer-Encoding: chunked
          |
          |6
          |report
          |0
          |
          |""")

      // the rendering of a relayed entity stops at the last chunk, without waiting for the end of the stream
      inside(expectResponse().entity) {
        case Chunked(_, chunks) =>
          chunks.via(RenderSupport.ChunkTransformer.flow).runWith(Sink.fold(ByteString.empty)(_ ++ _))
            .awaitResult(3.seconds.dilated) shouldEqual ByteString("6\r\nreport\r\n0\r\n\r\n")
      }

      sendStandardRequest()
      sendWireData("HTTP/1.1 200 OK\nContent-Length: 4\n\nnext")
      expectResponse() shouldEqual HttpResponse(entity = HttpEntity.Strict(ContentTypes.`application/octet-stream`,
        ByteString("next")))

      requestsSub.sendComplete()
      netOut.expectComplete()
      closeNetworkInput()
      responses.expectComplete()
    }

    "reuse a connection after a chunked response with a declared trailer" in new TestSetup {
      val timeout = 3.seconds.dilated
      sendStandardRequest()
      sendWireData(
        """HTTP/1.1 200 OK
          |Transfer-Encoding: chunked
          |Trailer: X-Report-State
          |
          |6
          |report
          |0
          |X-Report-State: complete
          |
          |""")

      val first = expectResponse()
      first.status shouldEqual StatusCodes.OK
      first.protocol shouldEqual HttpProtocols.`HTTP/1.1`
      first.header[headers.Trailer] shouldEqual Some(headers.Trailer(Seq("X-Report-State")))
      first.headers.exists(_.is("x-report-state")) shouldBe false
      inside(first.entity) {
        case Chunked(_, chunks) =>
          chunks.runWith(Sink.seq).awaitResult(timeout) shouldEqual Seq(
            Chunk("report"),
            LastChunk(trailer = List(RawHeader("X-Report-State", "complete"))))
      }

      // The first response stream, including its trailer, has completed before this GET is sent.
      sendStandardRequest()
      sendWireData("HTTP/1.1 200 OK\nContent-Length: 4\n\nnext")

      val second = expectResponse()
      second.status shouldEqual StatusCodes.OK
      val body = second.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).awaitResult(timeout)
      body shouldEqual ByteString("next")

      requestsSub.sendComplete()
      netOut.expectComplete()
      closeNetworkInput()
      responses.expectComplete()
    }

    "process the illegal response header value properly".which {

      val illegalChar = '\u0001'
      val escapeChar = "\\u%04x".format(illegalChar.toInt)

      "catch illegal response header value by default" in new TestSetup {
        sendStandardRequest()
        sendWireData(
          s"""HTTP/1.1 200 OK
              |Some-Header: value1$illegalChar
              |Other-Header: value2
              |
              |""")

        responsesSub.request(1)
        val error @ IllegalResponseException(info) = responses.expectError()
        info.summary shouldEqual s"""Illegal character '$escapeChar' in header value"""
        netOut.expectError(error)
        requestsSub.expectCancellation()
        netInSub.expectCancellation()
      }

      val ignoreConfig =
        """
          pekko.http.parsing.illegal-response-header-value-processing-mode = ignore
        """
      "ignore illegal response header value if setting the config to ignore" in new TestSetup(config = ignoreConfig) {
        sendStandardRequest()
        sendWireData(
          s"""HTTP/1.1 200 OK
              |Some-Header: value1$illegalChar
              |Other-Header: value2
              |
              |""")

        val HttpResponse(_, headers, _, _) = expectResponse()
        val headerStr = headers.map(h => s"${h.name}: ${h.value}").mkString(",")
        headerStr shouldEqual "Some-Header: value1,Other-Header: value2"
      }

      val ignoreNameConfig =
        """
          pekko.http.parsing.illegal-response-header-name-processing-mode = ignore
        """
      "ignore illegal response header name if setting the config to ignore" in new TestSetup(
        config = ignoreNameConfig) {
        sendStandardRequest()
        sendWireData(
          s"""HTTP/1.1 200 OK
              |Some Header: value1
              |Other-Header: value2
              |
              |""")

        val HttpResponse(_, headers, _, _) = expectResponse()
        val headerStr = headers.map(h => s"${h.name}: ${h.value}").mkString(",")
        headerStr shouldEqual "Some Header: value1,Other-Header: value2"
      }

      val warnConfig =
        """
          pekko.http.parsing.illegal-response-header-value-processing-mode = warn
        """
      "ignore illegal response header value and log a warning message if setting the config to warn" in new TestSetup(
        config = warnConfig) {
        sendStandardRequest()
        sendWireData(
          s"""HTTP/1.1 200 OK
              |Some-Header: value1$illegalChar
              |Other-Header: value2
              |
              |""")

        val HttpResponse(_, headers, _, _) = expectResponse()
        val headerStr = headers.map(h => s"${h.name}: ${h.value}").mkString(",")
        headerStr shouldEqual "Some-Header: value1,Other-Header: value2"
      }
    }

    val warnNameConfig =
      """
          pekko.http.parsing.illegal-response-header-name-processing-mode = warn
        """
    "ignore illegal response header name and log a warning message if setting the config to warn" in new TestSetup(
      config = warnNameConfig) {
      sendStandardRequest()
      sendWireData(
        s"""HTTP/1.1 200 OK
              |Some Header: value1
              |Other-Header: value2
              |
              |""")

      val HttpResponse(_, headers, _, _) = expectResponse()
      val headerStr = headers.map(h => s"${h.name}: ${h.value}").mkString(",")
      headerStr shouldEqual "Some Header: value1,Other-Header: value2"
    }

    "produce proper errors".which {

      "catch the request entity stream being shorter than the Content-Length" in new TestSetup {
        val probe = TestPublisher.manualProbe[ByteString]()
        requestsSub.sendNext(HttpRequest(PUT,
          entity = HttpEntity(ContentTypes.`application/octet-stream`, 8, Source.fromPublisher(probe))))
        expectWireData(
          """PUT / HTTP/1.1
            |Host: example.com
            |User-Agent: pekko-http/test
            |Content-Type: application/octet-stream
            |Content-Length: 8
            |
            |""")
        val sub = probe.expectSubscription()
        sub.expectRequest()
        sub.sendNext(ByteString("ABC"))
        expectWireData("ABC")
        sub.sendNext(ByteString("DEF"))
        expectWireData("DEF")
        sub.sendComplete()

        val InvalidContentLengthException(info) = netOut.expectError()
        info.summary shouldEqual
        "HTTP message had declared Content-Length 8 but entity data stream amounts to 2 bytes less"
        netInSub.sendComplete()
        responsesSub.request(1)
        responses.expectError().getMessage should equal(
          "HTTP message had declared Content-Length 8 but entity data stream amounts to 2 bytes less")
      }

      "catch the request entity stream being longer than the Content-Length" in new TestSetup {
        val probe = TestPublisher.manualProbe[ByteString]()
        requestsSub.sendNext(HttpRequest(PUT,
          entity = HttpEntity(ContentTypes.`application/octet-stream`, 8, Source.fromPublisher(probe))))
        expectWireData(
          """PUT / HTTP/1.1
            |Host: example.com
            |User-Agent: pekko-http/test
            |Content-Type: application/octet-stream
            |Content-Length: 8
            |
            |""")
        val sub = probe.expectSubscription()
        sub.expectRequest()
        sub.sendNext(ByteString("ABC"))
        expectWireData("ABC")
        sub.sendNext(ByteString("DEF"))
        expectWireData("DEF")
        sub.sendNext(ByteString("XYZ"))

        val InvalidContentLengthException(info) = netOut.expectError()
        info.summary shouldEqual
        "HTTP message had declared Content-Length 8 but entity data stream amounts to more bytes"
        netInSub.sendComplete()
        responsesSub.request(1)
        responses.expectError().getMessage should equal(
          "HTTP message had declared Content-Length 8 but entity data stream amounts to more bytes")
      }

      "catch illegal response starts" in new TestSetup {
        sendStandardRequest()
        sendWireData(
          """HTTP/1.2 200 OK
            |
            |""")

        responsesSub.request(1)
        val error @ IllegalResponseException(info) = responses.expectError()
        info.formatPretty shouldEqual
        "The server-side protocol or HTTP version is not supported: start of response: [48 54 54 50 2F 31 2E 32 20 32 30 30 20 4F 4B 0D  | HTTP/1.2 200 OK.]"
        netOut.expectError(error)
        requestsSub.expectCancellation()
        netInSub.expectCancellation()
      }

      "catch illegal response chunks" in new TestSetup {
        sendStandardRequest()
        sendWireData(
          """HTTP/1.1 200 OK
            |Transfer-Encoding: chunked
            |
            |""")

        responsesSub.request(1)
        val HttpResponse(_, _, HttpEntity.Chunked(ct, chunks), _) = responses.expectNext()
        ct shouldEqual ContentTypes.`application/octet-stream`

        val probe = TestSubscriber.manualProbe[ChunkStreamPart]()
        chunks.runWith(Sink.fromSubscriber(probe))
        val sub = probe.expectSubscription()

        sendWireData("3\nABC\n")
        sub.request(1)
        probe.expectNext(HttpEntity.Chunk("ABC"))

        sendWireData("4\nDEFXX")
        sub.request(1)
        val _ @EntityStreamException(info) = probe.expectError()
        info.summary shouldEqual "Illegal chunk termination"

        responses.expectComplete()
        netOut.expectComplete()
        requestsSub.expectCancellation()
        netInSub.expectCancellation()
      }

      "fail a chunked response entity when the connection closes before the first chunk" in new TestSetup {
        sendStandardRequest()

        // The peer starts a normal response, but its application has not produced a body chunk yet.
        val response = HttpResponse(entity = Chunked(ContentTypes.`application/octet-stream`, Source.maybe))
        val ResponseRenderingOutput.HttpData(initialHeaders) = Source.single(ResponseRenderingContext(response))
          .via(new HttpResponseRendererFactory(None, 256, NoLogging, DateHeaderRendering()).renderer)
          .runWith(Sink.head)
          .awaitResult(3.seconds.dilated)
        sendWireData(initialHeaders)

        val received = expectResponse()
        received.status shouldBe StatusCodes.OK
        val Chunked(_, chunks) = received.entity
        val probe = TestSubscriber.manualProbe[ChunkStreamPart]()
        chunks.runWith(Sink.fromSubscriber(probe))
        probe.expectSubscription().request(1)

        closeNetworkInput()

        probe.expectError() shouldBe an[EntityStreamException]
        responses.expectComplete()
        netOut.expectComplete()
        requestsSub.expectCancellation()
      }

      for ((phase, lineEnding) <- List(
          "before the status line ends" -> "",
          "after the status line but before the headers end" -> "\r\n"))
        s"catch a response start truncation $phase" in new TestSetup {
          sendStandardRequest()
          sendWireData(s"HTTP/1.1 200 OK$lineEnding")
          netInSub.sendComplete()

          responsesSub.request(1)
          val error @ IllegalResponseException(info) = responses.expectError()
          info.summary shouldEqual "Illegal HTTP message start"
          netOut.expectError(error)
          requestsSub.expectCancellation()
        }
    }

    def isDefinedVia = afterWord("is defined via")
    "support response length verification".which(isDefinedVia {
      import HttpEntity._

      class LengthVerificationTest(maxContentLength: Int) extends TestSetup(maxContentLength) {
        val entityBase = "0123456789ABCD"

        def sendStrictResponseWithLength(bytes: Int) =
          sendWireData(
            s"""HTTP/1.1 200 OK
               |Content-Length: $bytes
               |
               |${entityBase.take(bytes)}""")
        def sendDefaultResponseWithLength(bytes: Int) = {
          sendWireData(
            s"""HTTP/1.1 200 OK
               |Content-Length: $bytes
               |
               |${entityBase.take(3)}""")
          sendWireData(entityBase.slice(3, 7))
          sendWireData(entityBase.slice(7, bytes))
        }
        def sendChunkedResponseWithLength(bytes: Int) =
          sendWireData(
            s"""HTTP/1.1 200 OK
               |Transfer-Encoding: chunked
               |
               |3
               |${entityBase.take(3)}
               |4
               |${entityBase.slice(3, 7)}
               |${bytes - 7}
               |${entityBase.slice(7, bytes)}
               |0
               |
               |""")
        def sendCloseDelimitedResponseWithLength(bytes: Int) = {
          sendWireData(
            s"""HTTP/1.1 200 OK
               |
               |${entityBase.take(3)}""")
          sendWireData(entityBase.slice(3, 7))
          sendWireData(entityBase.slice(7, bytes))
          netInSub.sendComplete()
        }

        implicit class XResponse(response: HttpResponse) {
          val timeout = 500.millis.dilated

          def expectStrictEntityWithLength(bytes: Int) =
            response shouldEqual HttpResponse(
              entity = Strict(ContentTypes.`application/octet-stream`, ByteString(entityBase.take(bytes))))

          def expectEntity[T <: HttpEntity: ClassTag](bytes: Int) =
            inside(response) {
              case HttpResponse(_, _, entity: T, _) =>
                entity.toStrict(100.millis.dilated).awaitResult(timeout).data.utf8String shouldEqual entityBase.take(
                  bytes)
            }

          def expectSizeErrorInEntityOfType[T <: HttpEntity: ClassTag](limit: Int, actualSize: Option[Long] = None) =
            inside(response) {
              case HttpResponse(_, _, entity: T, _) =>
                def gatherBytes = entity.dataBytes.runFold(ByteString.empty)(_ ++ _).awaitResult(timeout)
                (the[RuntimeException] thrownBy gatherBytes).getCause shouldEqual EntityStreamSizeException(limit,
                  actualSize)
            }
        }
      }

      "the config setting (strict entity)" in new LengthVerificationTest(maxContentLength = 10) {
        sendStandardRequest()
        sendStrictResponseWithLength(10)
        expectResponse().expectStrictEntityWithLength(10)

        // entities that would be strict but have a Content-Length > the configured maximum are delivered
        // as single element Default entities!
        sendStandardRequest()
        sendStrictResponseWithLength(11)
        expectResponse().expectSizeErrorInEntityOfType[Default](limit = 10, actualSize = Some(11))
      }

      "the config setting (default entity)" in new LengthVerificationTest(maxContentLength = 10) {
        sendStandardRequest()
        sendDefaultResponseWithLength(10)
        expectResponse().expectEntity[Default](10)

        sendStandardRequest()
        sendDefaultResponseWithLength(11)
        expectResponse().expectSizeErrorInEntityOfType[Default](limit = 10, actualSize = Some(11))
      }

      "the config setting (chunked entity)" in new LengthVerificationTest(maxContentLength = 10) {
        sendStandardRequest()
        sendChunkedResponseWithLength(10)
        expectResponse().expectEntity[Chunked](10)

        sendStandardRequest()
        sendChunkedResponseWithLength(11)
        expectResponse().expectSizeErrorInEntityOfType[Chunked](limit = 10)
      }

      "a header value limit smaller than a valid response chunk" in new TestSetup(maxResponseContentLength = 128) {
        override def settings: ClientConnectionSettings = {
          val base = super.settings
          base.withParserSettings(base.parserSettings.withMaxHeaderValueLength(16).withMaxChunkSize(64))
        }

        val body = ByteString("the payload is not a header value")
        body.length should be > settings.parserSettings.maxHeaderValueLength
        sendStandardRequest()
        sendWireData(
          s"""HTTP/1.1 200 OK
             |Transfer-Encoding: chunked
             |
             |${Integer.toHexString(body.length)}
             |${body.utf8String}
             |0
             |
             |""")

        val response = expectResponse()
        response.status shouldBe StatusCodes.OK
        inside(response.entity) {
          case Chunked(_, chunks) =>
            chunks.runWith(Sink.seq).awaitResult(1.second.dilated) shouldEqual Seq(Chunk(body), LastChunk)
        }

        requestsSub.sendComplete()
        netOut.expectComplete()
        netInSub.sendComplete()
        responses.expectComplete()
      }

      "the config setting (close-delimited entity)" in {
        new LengthVerificationTest(maxContentLength = 10) {
          sendStandardRequest()
          sendCloseDelimitedResponseWithLength(10)
          expectResponse().expectEntity[CloseDelimited](10)
        }
        new LengthVerificationTest(maxContentLength = 10) {
          sendStandardRequest()
          sendCloseDelimitedResponseWithLength(11)
          expectResponse().expectSizeErrorInEntityOfType[CloseDelimited](limit = 10)
        }
      }

      "a smaller programmatically-set limit (strict entity)" in new LengthVerificationTest(maxContentLength = 12) {
        sendStandardRequest()
        sendStrictResponseWithLength(10)
        expectResponse().mapEntity(_.withSizeLimit(10)).expectStrictEntityWithLength(10)

        // entities that would be strict but have a Content-Length > the configured maximum are delivered
        // as single element Default entities!
        sendStandardRequest()
        sendStrictResponseWithLength(11)
        expectResponse().mapEntity(_.withSizeLimit(10))
          .expectSizeErrorInEntityOfType[Default](limit = 10, actualSize = Some(11))
      }

      "a smaller programmatically-set limit (default entity)" in new LengthVerificationTest(maxContentLength = 12) {
        sendStandardRequest()
        sendDefaultResponseWithLength(10)
        expectResponse().mapEntity(_.withSizeLimit(10)).expectEntity[Default](10)

        sendStandardRequest()
        sendDefaultResponseWithLength(11)
        expectResponse().mapEntity(_.withSizeLimit(10))
          .expectSizeErrorInEntityOfType[Default](limit = 10, actualSize = Some(11))
      }

      "a smaller programmatically-set limit (chunked entity)" in new LengthVerificationTest(maxContentLength = 12) {
        sendStandardRequest()
        sendChunkedResponseWithLength(10)
        expectResponse().mapEntity(_.withSizeLimit(10)).expectEntity[Chunked](10)

        sendStandardRequest()
        sendChunkedResponseWithLength(11)
        expectResponse().mapEntity(_.withSizeLimit(10)).expectSizeErrorInEntityOfType[Chunked](limit = 10)
      }

      "a smaller programmatically-set limit (close-delimited entity)" in {
        new LengthVerificationTest(maxContentLength = 12) {
          sendStandardRequest()
          sendCloseDelimitedResponseWithLength(10)
          expectResponse().mapEntity(_.withSizeLimit(10)).expectEntity[CloseDelimited](10)
        }
        new LengthVerificationTest(maxContentLength = 12) {
          sendStandardRequest()
          sendCloseDelimitedResponseWithLength(11)
          expectResponse().mapEntity(_.withSizeLimit(10)).expectSizeErrorInEntityOfType[CloseDelimited](limit = 10)
        }
      }

      "a larger programmatically-set limit (strict entity)" in new LengthVerificationTest(maxContentLength = 8) {
        // entities that would be strict but have a Content-Length > the configured maximum are delivered
        // as single element Default entities!
        sendStandardRequest()
        sendStrictResponseWithLength(10)
        expectResponse().mapEntity(_.withSizeLimit(10)).expectEntity[Default](10)

        sendStandardRequest()
        sendStrictResponseWithLength(11)
        expectResponse().mapEntity(_.withSizeLimit(10))
          .expectSizeErrorInEntityOfType[Default](limit = 10, actualSize = Some(11))
      }

      "a larger programmatically-set limit (default entity)" in new LengthVerificationTest(maxContentLength = 8) {
        sendStandardRequest()
        sendDefaultResponseWithLength(10)
        expectResponse().mapEntity(_.withSizeLimit(10)).expectEntity[Default](10)

        sendStandardRequest()
        sendDefaultResponseWithLength(11)
        expectResponse().mapEntity(_.withSizeLimit(10))
          .expectSizeErrorInEntityOfType[Default](limit = 10, actualSize = Some(11))
      }

      "a larger programmatically-set limit (chunked entity)" in new LengthVerificationTest(maxContentLength = 8) {
        sendStandardRequest()
        sendChunkedResponseWithLength(10)
        expectResponse().mapEntity(_.withSizeLimit(10)).expectEntity[Chunked](10)

        sendStandardRequest()
        sendChunkedResponseWithLength(11)
        expectResponse().mapEntity(_.withSizeLimit(10))
          .expectSizeErrorInEntityOfType[Chunked](limit = 10)
      }

      "a larger programmatically-set limit (close-delimited entity)" in {
        new LengthVerificationTest(maxContentLength = 8) {
          sendStandardRequest()
          sendCloseDelimitedResponseWithLength(10)
          expectResponse().mapEntity(_.withSizeLimit(10)).expectEntity[CloseDelimited](10)
        }
        new LengthVerificationTest(maxContentLength = 8) {
          sendStandardRequest()
          sendCloseDelimitedResponseWithLength(11)
          expectResponse().mapEntity(_.withSizeLimit(10)).expectSizeErrorInEntityOfType[CloseDelimited](limit = 10)
        }
      }
    })

    "support requests with an `Expect: 100-continue` headers".which {

      "have a strict entity and receive a `100 Continue` response" in new TestSetup {
        requestsSub.sendNext(HttpRequest(POST, headers = List(Expect.`100-continue`), entity = "ABCDEF"))
        expectWireData(
          """POST / HTTP/1.1
            |Expect: 100-continue
            |Host: example.com
            |User-Agent: pekko-http/test
            |Content-Type: text/plain; charset=UTF-8
            |Content-Length: 6
            |
            |""")
        netOutSub.request(1)
        netOut.expectNoMessage(50.millis)

        sendWireData(
          """HTTP/1.1 100 Continue
            |
            |""")

        netOut.expectNext().utf8String shouldEqual "ABCDEF"

        sendWireData(
          """HTTP/1.1 200 OK
            |Content-Length: 0
            |
            |""")

        expectResponse() shouldEqual HttpResponse()

        requestsSub.sendComplete()
        netOut.expectComplete()
        netInSub.sendComplete()
        responses.expectComplete()
      }

      "send the request body after Early Hints and Continue, before the final response" in new TestSetup {
        val request = HttpRequest(POST, uri = "/upload", headers = List(Expect.`100-continue`), entity = "sample")
        requestsSub.sendNext(request)
        expectWireData(
          """POST /upload HTTP/1.1
            |Expect: 100-continue
            |Host: example.com
            |User-Agent: pekko-http/test
            |Content-Type: text/plain; charset=UTF-8
            |Content-Length: 6
            |
            |""")

        sendWireData("HTTP/1.1 103 Early Hints\nLink: </preview.css>; rel=preload\n\n")
        sendWireData("HTTP/1.1 100 Continue\n\n")

        // The actual upload must reach the transport before a final response is sent.
        expectWireData("sample")
        sendWireData(
          """HTTP/1.1 200 OK
            |Date: Tue, 01 Dec 2026 10:00:00 GMT
            |Content-Length: 6
            |Link: </report.css>; rel=preload
            |
            |stored""")

        val response = expectResponse()
        response.status shouldBe StatusCodes.OK
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        response.headers.filter(_.is("link")).map(_.value) shouldBe List("</report.css>; rel=preload")
        val body = response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).awaitResult(3.seconds.dilated)
        body shouldBe ByteString("stored")

        requestsSub.sendComplete()
        netOut.expectComplete()
        closeNetworkInput()
        responses.expectComplete()
      }

      "have a default entity and receive a `100 Continue` response" in new TestSetup {
        val entityParts = List("ABC", "DE", "FGH").map(ByteString(_))
        requestsSub.sendNext(HttpRequest(POST, headers = List(Expect.`100-continue`),
          entity = HttpEntity(ContentTypes.`application/octet-stream`, 8, Source(entityParts))))
        expectWireData(
          """POST / HTTP/1.1
            |Expect: 100-continue
            |Host: example.com
            |User-Agent: pekko-http/test
            |Content-Type: application/octet-stream
            |Content-Length: 8
            |
            |""")
        netOutSub.request(1)
        netOut.expectNoMessage(50.millis)

        sendWireData(
          """HTTP/1.1 100 Continue
            |
            |""")

        netOut.expectNext().utf8String shouldEqual "ABC"
        expectWireData("DE")
        expectWireData("FGH")

        sendWireData(
          """HTTP/1.1 200 OK
            |Content-Length: 0
            |
            |""")

        expectResponse() shouldEqual HttpResponse()

        requestsSub.sendComplete()
        netOut.expectComplete()
        netInSub.sendComplete()
        responses.expectComplete()
      }

      "receive a normal response" in new TestSetup {
        requestsSub.sendNext(HttpRequest(POST, headers = List(Expect.`100-continue`), entity = "ABCDEF"))
        expectWireData(
          """POST / HTTP/1.1
            |Expect: 100-continue
            |Host: example.com
            |User-Agent: pekko-http/test
            |Content-Type: text/plain; charset=UTF-8
            |Content-Length: 6
            |
            |""")
        netOutSub.request(1)
        netOut.expectNoMessage(50.millis)

        sendWireData(
          """HTTP/1.1 200 OK
            |Content-Length: 0
            |
            |""")

        expectResponse() shouldEqual HttpResponse()

        expectWireData("ABCDEF")

        requestsSub.sendComplete()
        netOut.expectComplete()
        netInSub.sendComplete()
        responses.expectComplete()
      }

      "receive an error response" in new TestSetup {
        requestsSub.sendNext(HttpRequest(POST, headers = List(Expect.`100-continue`), entity = "ABCDEF"))
        requestsSub.sendComplete()
        expectWireData(
          """POST / HTTP/1.1
            |Expect: 100-continue
            |Host: example.com
            |User-Agent: pekko-http/test
            |Content-Type: text/plain; charset=UTF-8
            |Content-Length: 6
            |
            |""")
        netOutSub.request(1)
        netOut.expectNoMessage(50.millis)

        sendWireData(
          """HTTP/1.1 400 Bad Request
            |Content-Length: 0
            |
            |""")

        expectResponse() shouldEqual HttpResponse(400)

        netOut.expectComplete()
        netInSub.sendComplete()
        responses.expectComplete()
      }

      for (explanation <- Seq("", "sorry"))
        s"not send another request after an error response with ${explanation.length} bytes" in new TestSetup {
          requestsSub.sendNext(HttpRequest(PUT, "/first", headers = List(Expect.`100-continue`), entity = "ABCDEF"))
          // The server can take the start of this request for the entity that the first one has announced.
          requestsSub.sendNext(HttpRequest(uri = "/second"))
          expectWireData(
            """PUT /first HTTP/1.1
              |Expect: 100-continue
              |Host: example.com
              |User-Agent: pekko-http/test
              |Content-Type: text/plain; charset=UTF-8
              |Content-Length: 6
              |
              |""")
          netOutSub.request(2)

          sendWireData(
            s"""HTTP/1.1 417 Expectation Failed
               |Content-Length: ${explanation.length}
               |
               |""")
          val response = expectResponse()
          response.status shouldEqual StatusCodes.ExpectationFailed
          val received = response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _)
          if (explanation.nonEmpty) sendWireData(explanation)
          received.awaitResult(3.seconds.dilated).utf8String shouldEqual explanation

          netOut.expectComplete()
          netInSub.expectCancellation()
          responses.expectComplete()
        }
    }

    "ignore interim 1xx responses" in new TestSetup {
      sendStandardRequest()
      sendWireData(
        """HTTP/1.1 102 Processing
          |Content-Length: 0
          |
          |""")
      sendWireData(
        """HTTP/1.1 102 Processing
          |Content-Length: 0
          |
          |""")
      sendWireData(
        """HTTP/1.1 200 OK
          |Content-Length: 0
          |
          |""")

      expectResponse() shouldEqual HttpResponse()

      requestsSub.sendComplete()
      netOut.expectComplete()
      netInSub.sendComplete()
      responses.expectComplete()
    }

    "report the unexpected close of a connection between an interim and the final response" in new TestSetup {
      sendStandardRequest()
      sendWireData(
        """HTTP/1.1 103 Early Hints
          |Link: </style.css>; rel=preload
          |
          |""")
      closeNetworkInput()

      responsesSub.request(1)
      responses.expectError() shouldBe an[OutgoingConnectionBlueprint.UnexpectedConnectionClosureException]
    }

    "fail the request and close the connection for a 101 response" in new TestSetup {
      sendStandardRequest()
      sendWireData(
        """HTTP/1.1 101 Switching Protocols
          |Connection: Upgrade
          |Upgrade: example/1
          |
          |""")

      responsesSub.request(1)
      val error @ IllegalResponseException(info) = responses.expectError()
      info.summary shouldEqual
      "Received a 101 Switching Protocols response, which is only supported with the client-side WebSocket API"
      netOut.expectError(error)
      requestsSub.expectCancellation()
      netInSub.expectCancellation()
    }

    "keep the final Link after multiple HTTP/1.1 Early Hints" in new TestSetup {
      val timeout = 3.seconds.dilated
      sendStandardRequest()
      sendWireData("HTTP/1.1 103 Early Hints\nLink: </preview.css>; rel=preload\n\n")
      sendWireData("HTTP/1.1 103 Early Hints\nLink: </preview.js>; rel=preload\n\n")
      sendWireData(
        """HTTP/1.1 200 OK
          |Content-Length: 7
          |Link: </theme.css>; rel=preload
          |
          |welcome""")

      val response = expectResponse()
      response.status shouldEqual StatusCodes.OK
      response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
      response.headers.filter(_.is("link")).map(_.value) shouldEqual List("</theme.css>; rel=preload")
      val body = response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).awaitResult(timeout)
      body shouldEqual ByteString("welcome")

      requestsSub.sendComplete()
      netOut.expectComplete()
      closeNetworkInput()
      responses.expectComplete()
    }

    "keep final HTTP/1.1 responses associated after 103 Early Hints" in new TestSetup {
      sendStandardRequest()
      sendWireData(
        """HTTP/1.1 103 Early Hints
          |Link: </site.css>; rel=preload; as=style
          |
          |HTTP/1.1 200 OK
          |Content-Length: 5
          |
          |hello""")

      val getResponse = expectResponse()
      getResponse.status shouldEqual StatusCodes.OK
      getResponse.headers.exists(_.is("link")) shouldBe false
      getResponse.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated).data.utf8String shouldEqual "hello"

      requestsSub.sendNext(HttpRequest(method = HttpMethods.HEAD, uri = "/metadata"))
      expectWireData(
        """HEAD /metadata HTTP/1.1
          |Host: example.com
          |User-Agent: pekko-http/test
          |
          |""")
      sendWireData(
        """HTTP/1.1 200 OK
          |Content-Length: 9
          |
          |""")

      val headResponse = expectResponse()
      headResponse.status shouldEqual StatusCodes.OK
      headResponse.entity.contentLengthOption shouldEqual Some(9L)
      headResponse.entity.dataBytes.runWith(Sink.seq).awaitResult(3.seconds.dilated) shouldBe empty

      requestsSub.sendComplete()
      netOut.expectComplete()
      closeNetworkInput()
      responses.expectComplete()
    }

    def withPendingStatus(settings: ClientConnectionSettings, allowsEntity: Boolean): ClientConnectionSettings = {
      val pending = StatusCodes.custom(199, "Pending", "", isSuccess = false, allowsEntity = allowsEntity)
      settings.withParserSettings(settings.parserSettings.withCustomStatusCodes(pending))
    }

    "wait for the final HTTP/1.1 response after a registered informational status" in new TestSetup {
      override def settings = withPendingStatus(super.settings, allowsEntity = false)

      val timeout = 3.seconds.dilated
      requestsSub.sendNext(HttpRequest(method = HEAD, uri = "/report"))
      expectWireData(
        """HEAD /report HTTP/1.1
          |Host: example.com
          |User-Agent: pekko-http/test
          |
          |""")
      sendWireData(
        """HTTP/1.1 199 Pending
          |X-Progress: preparing
          |
          |HTTP/1.1 200 OK
          |Content-Length: 8
          |
          |""")

      val headResponse = expectResponse()
      headResponse.status shouldEqual StatusCodes.OK
      headResponse.headers.exists(_.is("x-progress")) shouldBe false
      headResponse.entity.contentLengthOption shouldEqual Some(8L)
      headResponse.entity.dataBytes.runWith(Sink.seq).awaitResult(timeout) shouldBe empty

      sendStandardRequest()
      sendWireData(
        """HTTP/1.1 200 OK
          |Content-Length: 5
          |
          |ready""")

      val getResponse = expectResponse()
      getResponse.status shouldEqual StatusCodes.OK
      getResponse.entity.toStrict(timeout).awaitResult(timeout).data shouldEqual ByteString("ready")

      requestsSub.sendComplete()
      netOut.expectComplete()
      closeNetworkInput()
      responses.expectComplete()
    }

    "read the final HTTP/1.1 body after a registered informational status that allows an entity" in new TestSetup {
      override def settings = withPendingStatus(super.settings, allowsEntity = true)

      sendStandardRequest()
      // The registered entity policy does not change the framing of a 1xx response.
      sendWireData(
        """HTTP/1.1 199 Pending
          |
          |HTTP/1.1 202 Accepted
          |Content-Length: 4
          |
          |done""")

      val response = expectResponse()
      response.status shouldEqual StatusCodes.Accepted
      val timeout = 3.seconds.dilated
      response.entity.toStrict(timeout).awaitResult(timeout).data shouldEqual ByteString("done")

      requestsSub.sendComplete()
      netOut.expectComplete()
      closeNetworkInput()
      responses.expectComplete()
    }

    "reuse a connection after a HEAD response with chunked transfer metadata" in new TestSetup {
      val timeout = 3.seconds.dilated
      requestsSub.sendNext(HttpRequest(method = HttpMethods.HEAD, uri = "/report"))
      expectWireData(
        """HEAD /report HTTP/1.1
          |Host: example.com
          |User-Agent: pekko-http/test
          |
          |""")
      sendWireData("HTTP/1.1 200 OK\nTransfer-Encoding: chunked\n\n")

      val headResponse = expectResponse()
      headResponse.status shouldEqual StatusCodes.OK
      headResponse.protocol shouldEqual HttpProtocols.`HTTP/1.1`
      val headBody = headResponse.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).awaitResult(timeout)
      headBody shouldEqual ByteString.empty

      sendStandardRequest()
      sendWireData("HTTP/1.1 200 OK\nContent-Length: 5\n\nready")

      val getResponse = expectResponse()
      getResponse.status shouldEqual StatusCodes.OK
      getResponse.protocol shouldEqual HttpProtocols.`HTTP/1.1`
      val getBody = getResponse.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).awaitResult(timeout)
      getBody shouldEqual ByteString("ready")

      requestsSub.sendComplete()
      netOut.expectComplete()
      closeNetworkInput()
      responses.expectComplete()
    }

    List(
      ("without Content-Length", Option.empty[Long]),
      ("with zero Content-Length", Some(0L)),
      ("with positive Content-Length", Some(6L))).foreach {
      case (description, declaredLength) =>
        s"receive an HTTP/1.1 HEAD 200 response $description" in new TestSetup {
          requestsSub.sendNext(HttpRequest(method = HttpMethods.HEAD))
          expectWireData(
            """HEAD / HTTP/1.1
              |Host: example.com
              |User-Agent: pekko-http/test
              |
              |""")

          val header = declaredLength.fold("")(length => s"Content-Length: $length\r\n")
          sendWireData(ByteString(s"HTTP/1.1 200 OK\r\n$header\r\n"))

          val response = expectResponse()
          response.status shouldEqual StatusCodes.OK
          response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
          response.entity.contentLengthOption shouldEqual Some(declaredLength.getOrElse(0L))
          val chunks = response.entity.dataBytes.runWith(Sink.seq).awaitResult(3.seconds.dilated)
          if (declaredLength.exists(_ > 0L)) {
            response.entity shouldBe a[HttpEntity.Default]
            chunks shouldBe empty
          } else {
            response.entity shouldEqual HttpEntity.Empty
            chunks.forall(_.isEmpty) shouldBe true
          }

          requestsSub.sendComplete()
          netOut.expectComplete()
          netInSub.sendComplete()
          responses.expectComplete()
        }
    }
  }

  class TestSetup(maxResponseContentLength: Int = -1, config: String = "") {
    val requests = TestPublisher.manualProbe[HttpRequest]()
    val responses = TestSubscriber.manualProbe[HttpResponse]()

    def settings = {
      val s = ClientConnectionSettings(
        ConfigFactory.parseString(config).withFallback(system.settings.config)).withUserAgentHeader(
        Some(`User-Agent`(List(ProductVersion("pekko-http", "test")))))
      if (maxResponseContentLength < 0) s
      else s.withParserSettings(s.parserSettings.withMaxContentLength(maxResponseContentLength))
    }

    def clientLayer: Http.ClientLayer = OutgoingConnectionBlueprint(Host("example.com"), settings, NoLogging)

    val (netOut, netIn) = {
      val netOut = TestSubscriber.manualProbe[ByteString]()
      val netIn = TestPublisher.manualProbe[ByteString]()

      RunnableGraph.fromGraph(GraphDSL.createGraph(clientLayer) { implicit b => client =>
        import GraphDSL.Implicits._
        Source.fromPublisher(netIn)    ~> Flow[ByteString].map(SessionBytes(null, _))             ~> client.in2
        client.out1                    ~> Flow[SslTlsOutbound].collect { case SendBytes(x) => x } ~> Sink.fromSubscriber(netOut)
        Source.fromPublisher(requests) ~> client.in1
        client.out2                    ~> Sink.fromSubscriber(responses)
        ClosedShape
      }).run()

      netOut -> netIn
    }

    def wipeDate(string: String) =
      string.fastSplit('\n').map {
        case s if s.startsWith("Date:") => "Date: XXXX\r"
        case s                          => s
      }.mkString("\n")

    val netInSub = netIn.expectSubscription()
    val netOutSub = netOut.expectSubscription()
    val requestsSub = requests.expectSubscription()
    val responsesSub = responses.expectSubscription()

    requestsSub.expectRequest(16)
    netInSub.expectRequest(16)

    def sendWireData(data: String): Unit = sendWireData(ByteString(data.stripMarginWithNewline("\r\n"), "ASCII"))
    def sendWireData(data: ByteString): Unit = netInSub.sendNext(data)

    def expectWireData(s: String) = {
      netOutSub.request(1)
      netOut.expectNext().utf8String shouldEqual s.stripMarginWithNewline("\r\n")
    }

    def closeNetworkInput(): Unit = netInSub.sendComplete()

    def sendStandardRequest() = {
      requestsSub.sendNext(HttpRequest())
      expectWireData(
        """GET / HTTP/1.1
          |Host: example.com
          |User-Agent: pekko-http/test
          |
          |""")
    }

    def expectResponse() = {
      responsesSub.request(1)
      responses.expectNext()
    }

  }
}
