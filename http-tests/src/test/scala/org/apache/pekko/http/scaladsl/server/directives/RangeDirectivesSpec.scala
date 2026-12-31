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

import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }

import scala.concurrent.Await
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util._
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.StatusCodes._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.testkit.RouteTestTimeout
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.stream.testkit.TestPublisher
import pekko.testkit._
import pekko.util.ByteString

import org.scalatest.{ Inside, Inspectors }

class RangeDirectivesSpec extends RoutingSpec with Inspectors with Inside {
  lazy val wrs =
    mapSettings(_.withRangeCountLimit(10).withRangeCoalescingThreshold(1L)) &
    withRangeSupport

  def bytes(length: Byte) = Array.tabulate[Byte](length)(_.toByte)

  "Closed byte range endpoint conversion" should {
    "match unbounded arithmetic at the representation and Long boundaries" in {
      val lengths = Seq(1L, 2L, Long.MaxValue)
      val ends = Seq(0L, 1L, Long.MaxValue - 1L, Long.MaxValue)
      for {
        length <- lengths
        end <- ends
      } {
        val expected = (BigInt(end) + 1).min(BigInt(length))
        withClue(s"end=$end, length=$length: ") {
          BigInt(ByteRangeEnd.exclusiveOffset(end, length)) shouldBe expected
        }
      }
    }
  }

  "The `withRangeSupport` directive" should {
    def completeWithRangedBytes(length: Byte) =
      wrs(complete(HttpEntity.Default(ContentTypes.`application/octet-stream`, length,
        Source(bytes(length).map(ByteString(_)).toVector))))

    "return an Accept-Ranges(bytes) header for GET requests" in {
      Get() ~> { wrs { complete("any") } } ~> check {
        headers should contain(`Accept-Ranges`(RangeUnits.Bytes))
      }
    }

    "not return an Accept-Ranges(bytes) header for non-GET requests" in {
      Put() ~> { wrs { complete("any") } } ~> check {
        headers should not contain `Accept-Ranges`(RangeUnits.Bytes)
      }
    }

    "return a Content-Range header for a ranged request with a single range" in {
      Get() ~> addHeader(Range(ByteRange(0, 1))) ~> completeWithRangedBytes(10) ~> check {
        headers should contain(`Content-Range`(ContentRange(0, 1, 10)))
        status shouldEqual PartialContent
        responseAs[Array[Byte]] shouldEqual bytes(2)
      }
    }

    for (requested <- Seq(
        Range(ByteRange(3, 5)),
        Range(ByteRange(3, 5), ByteRange(10, 12)),
        Range(ByteRange(10, 12), ByteRange(3, 5)))) {
      s"return the single satisfiable range over HTTP/1.1 for ${requested.value}" in {
        Get().withHeaders(requested) ~!> completeWithRangedBytes(10) ~> check {
          response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
          status shouldEqual PartialContent
          headers.filter(_.is("content-range")) shouldEqual List(`Content-Range`(ContentRange(3, 5, 10)))
          contentType shouldEqual ContentTypes.`application/octet-stream`
          responseEntity.contentLengthOption shouldEqual Some(3L)
          responseAs[Array[Byte]] shouldEqual Array[Byte](3, 4, 5)
        }
      }
    }

    "clamp a closed range to the representation length over HTTP/1.1" in {
      implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(5.seconds.dilated)
      val request = Get().withHeaders(Range(ByteRange(7, 12)))
      request ~!> completeWithRangedBytes(10) ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual PartialContent
        headers.filter(_.is("content-range")).map(_.value) shouldEqual List("bytes 7-9/10")
        responseEntity.contentLengthOption shouldEqual Some(3L)
        responseAs[Array[Byte]] shouldEqual Array[Byte](7, 8, 9)
      }
    }

    "return a partial response for a ranged request with a single range with undefined lastBytePosition" in {
      Get() ~> addHeader(Range(ByteRange.fromOffset(5))) ~> completeWithRangedBytes(10) ~> check {
        responseAs[Array[Byte]] shouldEqual Array[Byte](5, 6, 7, 8, 9)
      }
    }

    "return a partial response for a ranged request with a single suffix range" in {
      Get() ~> addHeader(Range(ByteRange.suffix(1))) ~> completeWithRangedBytes(10) ~> check {
        responseAs[Array[Byte]] shouldEqual Array[Byte](9)
      }
    }

    "return a partial response for a ranged request with a overlapping suffix range" in {
      Get() ~> addHeader(Range(ByteRange.suffix(100))) ~> completeWithRangedBytes(10) ~> check {
        responseAs[Array[Byte]] shouldEqual bytes(10)
      }
    }

    "preserve response metadata in a single-range HTTP/1.1 response" in {
      val timeout = 5.seconds.dilated
      val fullResponse = HttpResponse(
        headers = List(
          `Cache-Control`(CacheDirectives.`max-age`(120)),
          ETag("asset-v1"),
          Expires(DateTime(2037, 1, 1)),
          `Content-Location`(Uri("/variants/asset")),
          RawHeader("Vary", "Accept-Language")),
        entity = HttpEntity(ContentTypes.`application/octet-stream`, ByteString("ABCDEFGHIJ")))
      val route = withRangeSupport { complete(fullResponse) }
      val request = Get("/asset")
      val cases = List(
        (request, OK, ByteString("ABCDEFGHIJ"), List.empty[String]),
        (request.withHeaders(Range(ByteRange(2, 4))), PartialContent, ByteString("CDE"), List("bytes 2-4/10")))

      // RFC 9110 section 15.3.7: a 206 carries these fields when the corresponding 200 sends them.
      val expectedMetadata = List(
        "cache-control" -> "max-age=120",
        "etag" -> "\"asset-v1\"",
        "expires" -> "Thu, 01 Jan 2037 00:00:00 GMT",
        "content-location" -> "/variants/asset")

      val host = "127.0.0.1"
      val http = Http()
      val binding = http.newServerAt(host, 0).bind(route).awaitResult(timeout)
      try {
        val replies = Source(cases.map(_._1))
          .via(http.connectionTo(host).toPort(binding.localAddress.getPort).http())
          .mapAsync(1)(reply => reply.entity.toStrict(timeout).map(entity => reply -> entity.data))
          .runWith(Sink.seq)
          .awaitResult(timeout)

        replies should have size 2
        for (((_, expectedStatus, expectedBytes, expectedRanges), (reply, received)) <- cases.zip(replies)) {
          val headers = reply.headers
          reply.protocol shouldEqual HttpProtocols.`HTTP/1.1`
          reply.status shouldEqual expectedStatus
          received shouldEqual expectedBytes
          reply.entity.contentLengthOption shouldEqual Some(expectedBytes.length.toLong)
          headers.filter(_.is("content-range")).map(_.value) shouldEqual expectedRanges

          headers.count(_.is("date")) shouldEqual 1
          reply.header[Date] should not be empty
          for ((name, value) <- expectedMetadata) {
            withClue(s"$name: ") {
              headers.filter(_.is(name)).map(_.value) shouldEqual List(value)
            }
          }
          val varyValues = headers.filter(_.is("vary")).map(_.value)
          varyValues should have size 1
          varyValues.head.equalsIgnoreCase("Accept-Language") shouldBe true
        }
      } finally binding.terminate(1.second.dilated).awaitResult(timeout)
    }

    "ignore an unknown range unit over HTTP/1.1 while still serving a known byte range" in {
      implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(5.seconds.dilated)
      val seenRange = new AtomicReference[Option[String]](None)
      val route = extractRequest { request =>
        seenRange.set(request.headers.find(_.is("range")).map(_.value))
        withRangeSupport { complete("0123456789") }
      }

      Get().withHeaders(RawHeader("Range", "items=1-3")) ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        seenRange.get() shouldBe Some("items=1-3")
        status shouldEqual OK
        headers.exists(_.is("content-range")) shouldBe false
        responseAs[String] shouldEqual "0123456789"
      }

      Get().withHeaders(RawHeader("Range", "bytes=1-3")) ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        seenRange.get() shouldBe Some("bytes=1-3")
        status shouldEqual PartialContent
        headers.filter(_.is("content-range")).map(_.value) shouldEqual List("bytes 1-3/10")
        responseAs[String] shouldEqual "123"
      }
    }

    "ignore a Range field that is repeated" in {
      val route = wrs { complete("0123456789") }
      def checkFullResponse(fields: HttpHeader*) =
        Get().withHeaders(fields.toList) ~> route ~> check {
          status shouldEqual OK
          headers should contain(`Accept-Ranges`(RangeUnits.Bytes))
          headers.exists(_.is("content-range")) shouldBe false
          responseAs[String] shouldEqual "0123456789"
        }

      // Control: one field line is applied.
      Get().withHeaders(Range(ByteRange(0, 4))) ~> route ~> check {
        status shouldEqual PartialContent
        responseAs[String] shouldEqual "01234"
      }

      checkFullResponse(Range(ByteRange(0, 4)), Range(ByteRange(5, 9)))
      checkFullResponse(Range(ByteRange(0, 4)), Range(ByteRange(0, 4)))
      // The combined field names a range unit that is not understood.
      checkFullResponse(Range(ByteRange(0, 4)), RawHeader("Range", "items=5-9"))
      checkFullResponse(RawHeader("Range", "items=5-9"), Range(ByteRange(0, 4)))
      // Each line alone would be rejected.
      checkFullResponse(Range(ByteRange(100, 200)), Range(ByteRange(300, 400)))
      checkFullResponse(Range((0 to 20).map(i => ByteRange(i, i))), Range(ByteRange(0, 4)))
    }

    "ignore repeated Range field lines over HTTP/1.1 like the combined single line" in {
      implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(5.seconds.dilated)
      val seenRanges = new AtomicReference[List[HttpHeader]](Nil)
      val route = extractRequest { request =>
        seenRanges.set(request.headers.filter(_.is("range")).toList)
        withRangeSupport { complete("0123456789") }
      }

      Get().withHeaders(RawHeader("Range", "bytes=0-4"), RawHeader("Range", "bytes=5-9")) ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        // Both lines are valid on their own, so the parser models both.
        seenRanges.get() shouldBe List(Range(ByteRange(0, 4)), Range(ByteRange(5, 9)))
        status shouldEqual OK
        headers.exists(_.is("content-range")) shouldBe false
        responseAs[String] shouldEqual "0123456789"
      }

      Get().withHeaders(RawHeader("Range", "bytes=0-4, bytes=5-9")) ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        seenRanges.get().map(_.value) shouldBe List("bytes=0-4, bytes=5-9")
        status shouldEqual OK
        headers.exists(_.is("content-range")) shouldBe false
        responseAs[String] shouldEqual "0123456789"
      }
    }

    "ignore Range on POST while serving the same byte range on GET over HTTP/1.1" in {
      implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(5.seconds.dilated)
      val requested = RawHeader("Range", "bytes=1-3")
      val seenRange = new AtomicReference[Option[(HttpMethod, String)]](None)
      val route = withRangeSupport {
        extractRequest { request =>
          seenRange.set(request.header[Range].map(range => (request.method, range.value)))
          complete("ABCDEFGHIJ")
        }
      }

      // RFC 9110 section 14.2 defines Range handling for GET, not POST.
      Post().withHeaders(requested) ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        seenRange.get() shouldBe Some((HttpMethods.POST, "bytes=1-3"))
        status shouldEqual OK
        headers.exists(_.is("content-range")) shouldBe false
        responseAs[String] shouldEqual "ABCDEFGHIJ"
      }

      Get().withHeaders(requested) ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        seenRange.get() shouldBe Some((HttpMethods.GET, "bytes=1-3"))
        status shouldEqual PartialContent
        headers.filter(_.is("content-range")).map(_.value) shouldEqual List("bytes 1-3/10")
        responseAs[String] shouldEqual "BCD"
      }
    }

    "be transparent to non-200 responses" in {
      Get() ~> addHeader(Range(ByteRange(1, 2))) ~> Route.seal(wrs(reject())) ~> check {
        status == NotFound
        headers.exists { case `Content-Range`(_, _) => true; case _ => false } shouldEqual false
      }
    }

    "ignore byte ranges on an accepted GET response over HTTP/1.1" in {
      implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(5.seconds.dilated)
      val requested = Range(ByteRange(1, 3))
      val route = withRangeSupport {
        path("pending") {
          complete(HttpResponse(status = Accepted, entity = HttpEntity("report pending")))
        } ~ path("ready") {
          complete("ABCDEFGHIJ")
        }
      }

      // RFC 9110 section 14.2: evaluate Range only if the response without it would be 200.
      Get("/pending").withHeaders(requested) ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual Accepted
        headers.exists(_.is("content-range")) shouldBe false
        responseAs[String] shouldEqual "report pending"
      }

      Get("/ready").withHeaders(requested) ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual PartialContent
        headers.filter(_.is("content-range")).map(_.value) shouldEqual List("bytes 1-3/10")
        responseAs[String] shouldEqual "BCD"
      }
    }

    "leave an empty representation intact for a satisfiable suffix range over HTTP/1.1" in {
      implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(5.seconds.dilated)
      val request = Get().withHeaders(Range(ByteRange.suffix(2)))
      val emptyResponse = HttpResponse(headers = List(ETag("empty")))

      request ~!> withRangeSupport(complete(emptyResponse)) ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual OK
        header[ETag] shouldEqual Some(ETag("empty"))
        headers.exists(_.is("content-range")) shouldBe false
        responseEntity.isKnownEmpty shouldBe true
      }

      request ~!> withRangeSupport(complete("abcd")) ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual PartialContent
        headers.filter(_.is("content-range")).map(_.value) shouldEqual List("bytes 2-3/4")
        responseAs[String] shouldEqual "cd"
      }
    }

    "reject an unsatisfiable single range" in {
      Get() ~> addHeader(Range(ByteRange(100, 200))) ~> completeWithRangedBytes(10) ~> check {
        rejection shouldEqual UnsatisfiableRangeRejection(ByteRange(100, 200) :: Nil, 10)
      }
    }

    "return an unsatisfied range with length zero over HTTP/1.1" in {
      implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(5.seconds.dilated)
      val request = Get().withHeaders(RawHeader("Range", "bytes=1-2"))
      val route = withRangeSupport { complete(HttpResponse(entity = HttpEntity.Empty)) }

      request ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual RangeNotSatisfiable
        // RFC 9110 sections 14.4 and 15.5.17: this is the complete representation length, not the requested offset.
        headers.filter(_.is("content-range")).map(_.value) shouldEqual List("bytes */0")
      }
    }

    "ignore Range for a response entity of unknown length" in {
      val chunks = List("abc", "def", "ghi")
      def data = Source(chunks.map(ByteString(_)))
      val closeDelimited = HttpEntity.CloseDelimited(ContentTypes.`application/octet-stream`, data)
      val chunked = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, data)

      for {
        entity <- List[ResponseEntity](closeDelimited, chunked)
        range <- List(None, Some(Range(ByteRange(0, 4))), Some(Range(ByteRange(100, 200))),
          Some(Range(ByteRange.suffix(2))), Some(Range(ByteRange(0, 1), ByteRange(4, 5))))
      } {
        Get().withHeaders(range.toList) ~> Route.seal(wrs(complete(HttpResponse(entity = entity)))) ~> check {
          status shouldEqual OK
          headers shouldBe empty // neither Content-Range nor Accept-Ranges
          responseEntity.isInstanceOf[UniversalEntity] shouldBe false
          responseAs[String] shouldEqual "abcdefghi"
        }
      }
    }

    "return an Accept-Ranges(bytes) header for an entity of known length, also with a partial response" in {
      val ranges = List(None, Some(Range(ByteRange(0, 1))), Some(Range(ByteRange(0, 1), ByteRange(7, 8))))
      for ((range, expectedStatus) <- ranges.zip(List(OK, PartialContent, PartialContent)))
        Get().withHeaders(range.toList) ~> completeWithRangedBytes(10) ~> check {
          status shouldEqual expectedStatus
          headers.filter(_.is("accept-ranges")) shouldEqual List(`Accept-Ranges`(RangeUnits.Bytes))
        }
    }

    "send a chunked response in full for a ranged GET over HTTP/1.1" in {
      implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(5.seconds.dilated)
      val route = withRangeSupport {
        complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, Source(List("abc", "def", "ghi").map(ByteString(_)))))
      }

      Get().withHeaders(RawHeader("Range", "bytes=0-4")) ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual OK
        headers.exists(header => header.is("content-range") || header.is("accept-ranges")) shouldBe false
        responseAs[String] shouldEqual "abcdefghi"
      }
    }

    for ((kind, route, length) <- Seq[(String, Route, Option[Long])](
        // The directive knows the length whenever it rejects, but an application's own rejection may not.
        ("unknown", reject(UnsatisfiableRangeRejection(ByteRange(100, 200) :: Nil, -1)), None),
        ("known zero", wrs(complete(HttpResponse(entity = HttpEntity.Empty))), Some(0L)),
        ("known positive", wrs(complete(HttpResponse(entity = HttpEntity("abc")))), Some(3L)))) {
      s"return a sealed 416 for a single range with $kind representation length" in {
        val requested = ByteRange(100, 200)
        val expectedHeaders = length.map(n => `Content-Range`(ContentRange.Unsatisfiable(n))).toList

        Get() ~> addHeader(Range(requested)) ~> Route.seal(route) ~> check {
          status shouldEqual RangeNotSatisfiable
          headers.filter(_.is("content-range")) shouldEqual expectedHeaders
          responseAs[String] shouldEqual s"None of the following requested Ranges were satisfiable:\n$requested"
        }
      }
    }

    "reject an unsatisfiable single suffix range with length 0" in {
      Get() ~> addHeader(Range(ByteRange.suffix(0))) ~> completeWithRangedBytes(42) ~> check {
        rejection shouldEqual UnsatisfiableRangeRejection(ByteRange.suffix(0) :: Nil, 42)
      }
    }

    "return two disjoint multipart ranges over HTTP/1.1 with default settings" in {
      val originalType = ContentTypes.`application/octet-stream`
      val entity = HttpEntity(originalType, ByteString("alpha" + ".".repeat(200) + "omega"))
      val requested = Range(ByteRange(0, 4), ByteRange(205, 209))
      val timeout = 3.seconds.dilated

      Get().withHeaders(requested) ~!> withRangeSupport(complete(entity)) ~> check {
        status shouldEqual PartialContent
        headers.exists(_.is("content-range")) shouldBe false
        mediaType.withParams(Map.empty) shouldEqual MediaTypes.`multipart/byteranges`
        mediaType.params.get("boundary").exists(_.nonEmpty) shouldBe true

        val parts = Await.result(responseAs[Multipart.ByteRanges].toStrict(timeout), timeout).strictParts
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        parts.size shouldEqual 2
        parts.map { part =>
          (part.rangeUnit, part.contentRange, part.entity.contentType, part.entity.data)
        } should contain theSameElementsAs Seq(
          (RangeUnits.Bytes, ContentRange(0, 4, 210), originalType, ByteString("alpha")),
          (RangeUnits.Bytes, ContentRange(205, 209, 210), originalType, ByteString("omega")))
      }
    }

    "return a mediaType of 'multipart/byteranges' for a ranged request with multiple ranges" in {
      Get() ~> addHeader(Range(ByteRange(0, 10), ByteRange(0, 10))) ~> completeWithRangedBytes(10) ~> check {
        mediaType.withParams(Map.empty) shouldEqual MediaTypes.`multipart/byteranges`
      }
    }

    "return a 'multipart/byteranges' for a ranged request with multiple coalesced ranges and expect ranges in ascending order" in {
      Get() ~> addHeader(Range(ByteRange(5, 10), ByteRange(0, 1), ByteRange(1, 2))) ~> {
        wrs { complete("Some random and not super short entity.") }
      } ~> check {
        header[`Content-Range`] should be(None)
        val parts = Await.result(responseAs[Multipart.ByteRanges].parts.limit(1000).runWith(Sink.seq), 1.second.dilated)
        parts.size shouldEqual 2
        inside(parts(0)) {
          case Multipart.ByteRanges.BodyPart(range, entity, unit, headers) =>
            range shouldEqual ContentRange.Default(0, 2, Some(39))
            unit shouldEqual RangeUnits.Bytes
            Await.result(entity.dataBytes.utf8String, 100.millis.dilated) shouldEqual "Som"
        }
        inside(parts(1)) {
          case Multipart.ByteRanges.BodyPart(range, entity, unit, headers) =>
            range shouldEqual ContentRange.Default(5, 10, Some(39))
            unit shouldEqual RangeUnits.Bytes
            Await.result(entity.dataBytes.utf8String, 100.millis.dilated) shouldEqual "random"
        }
      }
    }

    "return a 'multipart/byteranges' for a ranged request with multiple ranges if entity data source isn't reusable" in {
      val content = "Some random and not super short entity."

      val usages = new AtomicInteger(0)
      def entityData() = Source.single(ByteString(content)).mapMaterializedValue { _ =>
        if (usages.incrementAndGet() > 1) throw new IllegalStateException("Source must only be used once.")

        ()
      }

      Get() ~> addHeader(Range(ByteRange(5, 10), ByteRange(0, 1), ByteRange(1, 2))) ~> {
        wrs { complete(HttpEntity.Default(ContentTypes.`text/plain(UTF-8)`, content.length, entityData())) }
      } ~> check {
        header[`Content-Range`] should be(None)
        val parts = Await.result(responseAs[Multipart.ByteRanges].parts.limit(1000).runWith(Sink.seq), 1.second.dilated)
        parts.size shouldEqual 2
      }
    }

    "reject a request with too many requested ranges" in {
      val ranges = (1 to 20).map(a => ByteRange.fromOffset(a))
      Get() ~> addHeader(Range(ranges)) ~> completeWithRangedBytes(100) ~> check {
        rejection shouldEqual TooManyRangesRejection(10)
      }
    }
  }

  "The `withQueryRangeSupport` directive" should {
    val query = HttpRequest(HttpMethods.QUERY, entity = HttpEntity("team=blue"))
    val range = Range(ByteRange(1, 2))
    val tag = EntityTag("blue-v1")
    val variant = AttributeKey[String]("variant")
    val result = HttpResponse(entity = "abcdef").addAttribute(variant, "blue")
    val route = withQueryRangeSupport { complete(result) }

    def expectPartialResult(): Unit = {
      status shouldEqual PartialContent
      header[`Content-Range`] shouldEqual Some(`Content-Range`(ContentRange(1, 2, 6)))
      header[`Accept-Ranges`] shouldEqual Some(`Accept-Ranges`(RangeUnits.Bytes))
      responseAs[String] shouldEqual "bc"
    }
    def expectCompleteResult(): Unit = {
      status shouldEqual OK
      header[`Content-Range`] shouldBe empty
      responseAs[String] shouldEqual "abcdef"
    }

    "return the requested range of a result without validators" in {
      query ~> route ~> check {
        expectCompleteResult()
        header[`Accept-Ranges`] shouldEqual Some(`Accept-Ranges`(RangeUnits.Bytes))
      }
      query.withHeaders(range) ~> route ~> check {
        expectPartialResult()
        response.attribute(variant) shouldEqual Some("blue")
      }
    }

    "return the complete result for a Range field that is repeated" in {
      query.withHeaders(range, Range(ByteRange(4, 5)))          ~> route ~> check(expectCompleteResult())
      query.withHeaders(range, RawHeader("Range", "items=4-5")) ~> route ~> check(expectCompleteResult())
    }

    "return multiple ranges as 'multipart/byteranges'" in {
      val disjointRanges = mapSettings(_.withRangeCoalescingThreshold(1L)) { route }

      query.withHeaders(Range(ByteRange(0, 0), ByteRange(4, 5))) ~> disjointRanges ~> check {
        status shouldEqual PartialContent
        header[`Content-Range`] shouldBe empty
        response.attribute(variant) shouldEqual Some("blue")
        mediaType.withParams(Map.empty) shouldEqual MediaTypes.`multipart/byteranges`
        val parts =
          responseAs[Multipart.ByteRanges].toStrict(1.second.dilated).awaitResult(1.second.dilated).strictParts
        parts.map(part => part.contentRange -> part.entity.data) shouldEqual Seq(
          ContentRange(0, 0, 6) -> ByteString("a"),
          ContentRange(4, 5, 6) -> ByteString("ef"))
      }
    }

    "be transparent to GET, as `withRangeSupport` is to QUERY" in {
      Get().withHeaders(range) ~> route ~> check {
        expectCompleteResult()
        header[`Accept-Ranges`] shouldBe empty
      }
      query.withHeaders(range) ~> withRangeSupport { complete(result) } ~> check {
        expectCompleteResult()
        header[`Accept-Ranges`] shouldBe empty
      }
    }

    "return a partial result for an If-Range with the strong ETag given to `conditional`" in {
      query.withHeaders(range, `If-Range`(tag)) ~!> conditional(tag) { route } ~> check {
        expectPartialResult()
        header[ETag] shouldEqual Some(ETag(tag))
      }
    }

    "return the complete result for an If-Range that is not known to be true" in {
      val weakTag = tag.copy(weak = true)
      val date = DateTime(2025, 1, 1)
      for ((selected, ifRange) <- Seq(
          conditional(tag) -> Seq(`If-Range`(EntityTag("blue-v0"))),
          conditional(tag) -> Seq(`If-Range`(weakTag)),
          conditional(weakTag) -> Seq(`If-Range`(weakTag)),
          conditional(tag) -> Seq(`If-Range`(tag), `If-Range`(EntityTag("blue-v0"))),
          conditional(tag) -> Seq(`If-Range`(date)),
          // The date matches, but nothing says that it is a strong validator.
          conditional(tag, date) -> Seq(`If-Range`(date)),
          conditional(date) -> Seq(`If-Range`(date)),
          conditional(date) -> Seq(`If-Range`(tag)),
          pass -> Seq(`If-Range`(tag)),
          pass -> Seq(RawHeader("If-Range", tag.toString))))
        query.withHeaders(range +: ifRange) ~> selected { route } ~> check {
          withClue(ifRange) { expectCompleteResult() }
        }
    }

    "evaluate the preconditions before the range" in {
      query.withHeaders(range, `If-None-Match`(tag), `If-Range`(tag)) ~> conditional(tag) { route } ~> check {
        status shouldEqual NotModified
        header[`Content-Range`] shouldBe empty
      }
    }

    "reject too many ranges before running the inner route, unless If-Range makes them irrelevant" in {
      val runs = new AtomicInteger
      val limited = (mapSettings(_.withRangeCountLimit(1)) & conditional(tag) & withQueryRangeSupport) {
        extractRequest { _ =>
          runs.incrementAndGet()
          complete(result)
        }
      }
      val ranges = Range(ByteRange(0, 0), ByteRange(2, 2))

      for (headers <- Seq(Seq(ranges), Seq(ranges, `If-Range`(tag))))
        query.withHeaders(headers) ~> limited ~> check {
          rejection shouldEqual TooManyRangesRejection(1)
          runs.get() shouldEqual 0
        }
      query.withHeaders(ranges, `If-Range`(EntityTag("blue-v0"))) ~> limited ~> check {
        expectCompleteResult()
        runs.get() shouldEqual 1
      }
    }

    "reject an unsatisfiable range and cancel the result" in {
      val requested = ByteRange(8, 9)
      val data = TestPublisher.probe[ByteString]()
      val entity = HttpEntity.Default(ContentTypes.`text/plain(UTF-8)`, 6, Source.fromPublisher(data))

      query.withHeaders(Range(requested)) ~> withQueryRangeSupport { complete(entity) } ~> check {
        rejection shouldEqual UnsatisfiableRangeRejection(requested :: Nil, 6)
        data.expectCancellation()
      }
      query.withHeaders(Range(requested)) ~> Route.seal(route) ~> check {
        status shouldEqual RangeNotSatisfiable
        header[`Content-Range`] shouldEqual Some(`Content-Range`(ContentRange.Unsatisfiable(6)))
      }
    }

    "return a result of unknown length completely" in {
      val chunked = HttpEntity(ContentTypes.`text/plain(UTF-8)`, Source.single(ByteString("abcdef")))
      query.withHeaders(range) ~> withQueryRangeSupport { complete(chunked) } ~> check {
        header[`Accept-Ranges`] shouldBe empty
        expectCompleteResult()
      }
    }

    "leave an empty result intact for a satisfiable suffix range" in {
      query.withHeaders(Range(ByteRange.suffix(1))) ~> withQueryRangeSupport { complete(HttpResponse()) } ~> check {
        status shouldEqual OK
        header[`Content-Range`] shouldBe empty
        response.entity shouldEqual HttpEntity.Empty
      }
    }

    "be transparent to non-200 responses" in {
      query.withHeaders(range) ~> withQueryRangeSupport { complete(result.withStatus(Accepted)) } ~> check {
        status shouldEqual Accepted
        header[`Content-Range`] shouldBe empty
        responseAs[String] shouldEqual "abcdef"
      }
    }
  }
}
