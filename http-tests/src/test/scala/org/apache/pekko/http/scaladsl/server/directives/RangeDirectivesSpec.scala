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

  "The withQueryRangeSupport directive" should {
    val queryRequest = HttpRequest(HttpMethods.QUERY, entity = HttpEntity("team=blue"))
    val range = Range(ByteRange(1, 2))
    val tag = EntityTag("blue-v1")
    val selectedVariant = AttributeKey[String]("selected-query-variant")
    val result = HttpResponse(entity = "abcdef", headers = List(ETag(tag))).addAttribute(selectedVariant, "blue")
    val route = withQueryRangeSupport() { complete(result) }

    "slice the selected QUERY response, not the request entity" in {
      queryRequest ~> route ~> check {
        status shouldEqual OK
        response.attribute(selectedVariant) shouldEqual Some("blue")
      }
      queryRequest.withHeaders(range) ~> route ~> check {
        status shouldEqual PartialContent
        response.attribute(selectedVariant) shouldEqual Some("blue")
        header[`Content-Range`] shouldEqual Some(`Content-Range`(ContentRange(1, 2, 6)))
        header[`Accept-Ranges`] shouldEqual Some(`Accept-Ranges`(RangeUnits.Bytes))
        responseAs[ByteString] shouldEqual ByteString("bc")
      }
    }

    "preserve selected response attributes in multipart QUERY ranges" in {
      val multipartRoute = mapSettings(_.withRangeCoalescingThreshold(1L)) { route }
      val ranges = Range(ByteRange(0, 0), ByteRange(4, 5))

      queryRequest.withHeaders(ranges) ~> multipartRoute ~> check {
        status shouldEqual PartialContent
        response.attribute(selectedVariant) shouldEqual Some("blue")
        mediaType.withParams(Map.empty) shouldEqual MediaTypes.`multipart/byteranges`
        header[`Content-Range`] shouldBe empty
        val parts = responseAs[Multipart.ByteRanges].parts.limit(3).mapAsync(1) { part =>
          part.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map(part.contentRange -> _)
        }
        parts.runWith(Sink.seq).futureValue shouldEqual Seq(
          ContentRange(0, 0, 6) -> ByteString("a"),
          ContentRange(4, 5, 6) -> ByteString("ef"))
      }
    }

    "leave QUERY range handling opt-in and leave other methods alone" in {
      queryRequest.withHeaders(range) ~> withRangeSupport { complete(result) } ~> check {
        status shouldEqual OK
        header[`Accept-Ranges`] shouldBe empty
        responseAs[String] shouldEqual "abcdef"
      }
      Get() ~> addHeader(range) ~> route ~> check {
        status shouldEqual OK
        header[`Accept-Ranges`] shouldBe empty
      }
    }

    "honor If-Range with the selected response's matching strong ETag" in {
      queryRequest.withHeaders(range, `If-Range`(tag)) ~> route ~> check {
        status shouldEqual PartialContent
        responseAs[String] shouldEqual "bc"
      }
    }

    "compose with conditional's ETag without requiring a duplicate response field" in {
      val selected = conditional(tag) { withQueryRangeSupport() { complete("abcdef") } }
      queryRequest.withHeaders(range, `If-Range`(tag)) ~> selected ~> check {
        status shouldEqual PartialContent
        header[ETag] shouldEqual Some(ETag(tag))
        responseAs[String] shouldEqual "bc"
      }
    }

    "see the ETag already added to the result by an inner conditional" in {
      val selected = withQueryRangeSupport() { conditional(tag) { complete("abcdef") } }
      queryRequest.withHeaders(range, `If-Range`(tag)) ~> selected ~> check {
        status shouldEqual PartialContent
        header[ETag] shouldEqual Some(ETag(tag))
        responseAs[String] shouldEqual "bc"
      }
    }

    "prefer an explicit result ETag over conditional's default field" in {
      val selected = conditional(EntityTag("previous")) { route }
      queryRequest.withHeaders(range, `If-Range`(EntityTag("previous"))) ~> selected ~> check {
        status shouldEqual OK
        header[ETag] shouldEqual Some(ETag(tag))
        responseAs[String] shouldEqual "abcdef"
      }
    }

    "ignore Range if If-Range cannot be verified against the selected response" in {
      val validators = List(`If-Range`(EntityTag("other")), `If-Range`(DateTime(2025, 1, 1)))
      for (validator <- validators)
        queryRequest.withHeaders(range, validator) ~> route ~> check {
          status shouldEqual OK
          header[`Content-Range`] shouldBe empty
          responseAs[String] shouldEqual "abcdef"
        }
    }

    "not use a weak selected ETag for If-Range" in {
      val weak = HttpResponse(entity = "abcdef", headers = List(ETag(EntityTag("blue-v1", weak = true))))
      queryRequest.withHeaders(range, `If-Range`(tag)) ~>
      withQueryRangeSupport() { complete(weak) }       ~> check {
        status shouldEqual OK
        responseAs[String] shouldEqual "abcdef"
      }
    }

    "leave an unknown-length result intact without advertising byte ranges" in {
      val streamed = HttpEntity.Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, Source.single(ByteString("abcdef")))
      queryRequest.withHeaders(range) ~> withQueryRangeSupport() { complete(streamed) } ~> check {
        status shouldEqual OK
        header[`Accept-Ranges`] shouldBe empty
        responseAs[String] shouldEqual "abcdef"
      }
    }

    "enforce the range count limit even for an unknown-length result" in {
      val streamed = HttpEntity.Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, Source.single(ByteString("abcdef")))
      val limited = (mapSettings(_.withRangeCountLimit(1)) & withQueryRangeSupport()) { complete(streamed) }
      val ranges = Range(ByteRange(0, 0), ByteRange(2, 2))
      queryRequest.withHeaders(ranges) ~> limited ~> check {
        rejection shouldEqual TooManyRangesRejection(1)
      }
      queryRequest.withHeaders(ranges, `If-Range`(tag)) ~> limited ~> check {
        status shouldEqual OK
        responseAs[String] shouldEqual "abcdef"
      }
    }

    "cancel a selected response stream when a QUERY range is rejected" in {
      val overLimit = Range(ByteRange(0, 0), ByteRange(2, 2))
      val outside = Range(ByteRange(8, 9))
      val cases = List(
        (overLimit, false, None),
        (outside, true, Some(`Content-Range`(ContentRange.Unsatisfiable(6)))))
      for ((ranges, knownLength, expectedContentRange) <- cases) {
        val body = TestPublisher.probe[ByteString]()
        val data = Source.fromPublisher(body)
        val contentType = ContentTypes.`text/plain(UTF-8)`
        val entity =
          if (knownLength) HttpEntity.Default(contentType, 6, data)
          else HttpEntity.Chunked.fromData(contentType, data)
        val limit = mapSettings(_.withRangeCountLimit(1)) & withQueryRangeSupport()
        val selected = limit { complete(result.withEntity(entity)) }

        val http = Http()
        val host = "127.0.0.1"
        val timeout = 5.seconds.dilated
        val binding = Await.result(http.newServerAt(host, 0).bind(selected), timeout)
        try {
          val request = queryRequest.withHeaders(ranges, `If-Range`(tag))
          val response = Await.result(
            Source.single(request)
              .via(http.connectionTo(host).toPort(binding.localAddress.getPort).http())
              .runWith(Sink.head),
            timeout)
          val _ = Await.result(response.entity.discardBytes().future, timeout)
          response.status shouldEqual RangeNotSatisfiable
          response.header[`Content-Range`] shouldEqual expectedContentRange
          body.expectCancellation()
        } finally {
          val _ = Await.result(binding.terminate(1.second.dilated), timeout)
        }
      }
    }

    "reject an over-limit QUERY range before running the inner route when If-Range is absent" in {
      val ranges = Range(ByteRange(0, 0), ByteRange(2, 2))
      val invoked = new java.util.concurrent.atomic.AtomicBoolean(false)
      val limited = (mapSettings(_.withRangeCountLimit(1)) & withQueryRangeSupport()) {
        extractRequest { _ =>
          invoked.set(true)
          complete(NotFound -> "not selected")
        }
      }
      queryRequest.withHeaders(ranges) ~> limited ~> check {
        rejection shouldEqual TooManyRangesRejection(1)
        invoked.get() shouldEqual false
      }
      // With If-Range present the limit still applies only after a would-be 200 response,
      // so a non-success response is preserved.
      queryRequest.withHeaders(ranges, `If-Range`(DateTime(2025, 1, 1))) ~> limited ~> check {
        status shouldEqual NotFound
        responseAs[String] shouldEqual "not selected"
        invoked.get() shouldEqual true
      }
    }

    "require an exact match and an explicitly strong Last-Modified date for If-Range" in {
      val lastModified = DateTime(2025, 1, 1)
      val selected = conditional(lastModified) {
        withQueryRangeSupport(lastModifiedIsStrong = true) { complete("abcdef") }
      }
      queryRequest.withHeaders(range, `If-Range`(lastModified)) ~> selected ~> check {
        status shouldEqual PartialContent
        responseAs[String] shouldEqual "bc"
      }
      queryRequest.withHeaders(range, `If-Range`(lastModified + 1000)) ~> selected ~> check {
        status shouldEqual OK
        responseAs[String] shouldEqual "abcdef"
      }
      val defaultStrength = conditional(lastModified) { withQueryRangeSupport() { complete("abcdef") } }
      queryRequest.withHeaders(range, `If-Range`(lastModified)) ~> defaultStrength ~> check {
        status shouldEqual OK
        responseAs[String] shouldEqual "abcdef"
      }
    }

    "evaluate revalidation before range selection" in {
      val lastModified = DateTime(2025, 1, 1)
      queryRequest.withHeaders(range, `If-Modified-Since`(lastModified)) ~>
      conditional(lastModified) { route }                                ~> check {
        status shouldEqual NotModified
        header[`Content-Range`] shouldBe empty
        response.entity shouldEqual HttpEntity.Empty
      }
    }

    "return the original empty QUERY result for a satisfiable suffix range" in {
      val emptyResult = result.withEntity(HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString.empty))
      val emptyRoute = Route.seal(withQueryRangeSupport() { complete(emptyResult) })

      queryRequest.withHeaders(Range(ByteRange.suffix(1))) ~> emptyRoute ~> check {
        status shouldEqual OK
        (response.entity should be).theSameInstanceAs(emptyResult.entity)
        response.attribute(selectedVariant) shouldEqual Some("blue")
        header[ETag] shouldEqual Some(ETag(tag))
        header[`Accept-Ranges`] shouldEqual Some(`Accept-Ranges`(RangeUnits.Bytes))
        header[`Content-Range`] shouldBe empty
      }

      queryRequest.withHeaders(Range(ByteRange(0, 0))) ~> emptyRoute ~> check {
        status shouldEqual RangeNotSatisfiable
        header[`Content-Range`] shouldEqual Some(`Content-Range`(ContentRange.Unsatisfiable(0)))
      }
    }

    "return 416 for an unsatisfiable range using the selected response length" in {
      queryRequest.withHeaders(Range(ByteRange(8, 9))) ~> Route.seal(route) ~> check {
        status shouldEqual RangeNotSatisfiable
        header[`Content-Range`] shouldEqual Some(`Content-Range`(ContentRange.Unsatisfiable(6)))
      }
    }
  }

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

    for ((kind, entity, length) <- Seq[(String, ResponseEntity, Option[Long])](
        ("unknown", HttpEntity(ContentTypes.`application/octet-stream`, Source.single(ByteString("abc"))), None),
        ("known zero", HttpEntity.Empty, Some(0L)),
        ("known positive", HttpEntity("abc"), Some(3L)))) {
      s"return a sealed 416 for a single range with $kind representation length" in {
        val requested = ByteRange(100, 200)
        val expectedHeaders = length.map(n => `Content-Range`(ContentRange.Unsatisfiable(n))).toList

        Get() ~> addHeader(Range(requested)) ~> Route.seal(wrs(complete(HttpResponse(entity = entity)))) ~> check {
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
}
