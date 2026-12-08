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

import org.apache.pekko
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.StatusCodes._
import pekko.http.scaladsl.model.headers._

class CacheConditionDirectivesSpec extends RoutingSpec {

  "the `conditional` directive" should {
    val timestamp = DateTime.now - 2000
    val ifUnmodifiedSince = `If-Unmodified-Since`(timestamp)
    val ifModifiedSince = `If-Modified-Since`(timestamp)
    val tag = EntityTag("fresh")
    val responseHeaders = List(ETag(tag), `Last-Modified`(timestamp))

    def taggedAndTimestamped = conditional(tag, timestamp) { completeOk }
    def weak = conditional(tag.copy(weak = true), timestamp) { completeOk }
    def timestampedOnly = conditional(timestamp) { completeOk }

    "return OK for new resources" in {
      Get() ~> taggedAndTimestamped ~> check {
        status shouldEqual OK
        headers should contain theSameElementsAs responseHeaders
      }
    }

    "ignore If-Modified-Since for a successful POST" in {
      val route = post {
        conditional(timestamp) {
          entity(as[String]) { report =>
            complete(s"accepted: $report")
          }
        }
      }

      Post("/report", HttpEntity("updated report")) ~> ifModifiedSince ~> route ~> check {
        status shouldEqual OK
        responseAs[String] shouldEqual "accepted: updated report"
      }
    }

    "return OK for non-matching resources" in {
      Get() ~> `If-None-Match`(EntityTag("old")) ~> taggedAndTimestamped ~> check {
        status shouldEqual OK
        headers should contain theSameElementsAs responseHeaders
      }
      Get() ~> `If-Modified-Since`(timestamp - 1000) ~> taggedAndTimestamped ~> check {
        status shouldEqual OK
        headers should contain theSameElementsAs responseHeaders
      }
      Get()               ~> `If-None-Match`(EntityTag("old")) ~> `If-Modified-Since`(
        timestamp - 1000) ~> taggedAndTimestamped              ~> check {
        status shouldEqual OK
        headers should contain theSameElementsAs responseHeaders
      }
    }

    "ignore If-Modified-Since if If-None-Match is defined" in {
      Get() ~> `If-None-Match`(tag) ~> `If-Modified-Since`(timestamp - 1000) ~> taggedAndTimestamped ~> check {
        status shouldEqual NotModified
      }
      Get() ~> `If-None-Match`(EntityTag("old")) ~> ifModifiedSince ~> taggedAndTimestamped ~> check {
        status shouldEqual OK
      }
    }

    "return PreconditionFailed for matched but unsafe resources" in {
      Put() ~> `If-None-Match`(tag) ~> ifModifiedSince ~> taggedAndTimestamped ~> check {
        status shouldEqual PreconditionFailed
        headers shouldEqual Nil
      }
    }

    "return PreconditionFailed without invoking the inner route for PUT with If-None-Match wildcard" in {
      val handlerInvoked = new java.util.concurrent.atomic.AtomicBoolean(false)
      val write: Route = context => {
        handlerInvoked.set(true)
        completeOk(context)
      }
      val route = conditional(tag) { write }

      Put("/report", HttpEntity("updated report")) ~> `If-None-Match`.`*` ~> route ~> check {
        status shouldEqual PreconditionFailed
        handlerInvoked.get() shouldBe false
      }
    }

    "return NotModified for matching resources" in {
      Get() ~> `If-None-Match`.`*` ~> ifModifiedSince ~> taggedAndTimestamped ~> check {
        status shouldEqual NotModified
        headers should contain theSameElementsAs responseHeaders
      }
      Get() ~> `If-None-Match`(tag) ~> ifModifiedSince ~> taggedAndTimestamped ~> check {
        status shouldEqual NotModified
        headers should contain theSameElementsAs responseHeaders
      }
      Get() ~> `If-None-Match`(tag) ~> `If-Modified-Since`(timestamp + 1000) ~> taggedAndTimestamped ~> check {
        status shouldEqual NotModified
        headers should contain theSameElementsAs responseHeaders
      }
      Get() ~> `If-None-Match`(tag.copy(weak = true)) ~> ifModifiedSince ~> taggedAndTimestamped ~> check {
        status shouldEqual NotModified
        headers should contain theSameElementsAs responseHeaders
      }
      Get()                 ~> `If-None-Match`(tag, EntityTag("some"),
        EntityTag("other")) ~> ifModifiedSince ~> taggedAndTimestamped ~> check {
        status shouldEqual NotModified
        headers should contain theSameElementsAs responseHeaders
      }
    }

    "return NotModified when only one matching header is set" in {
      Get() ~> `If-None-Match`.`*` ~> taggedAndTimestamped ~> check {
        status shouldEqual NotModified
        headers should contain theSameElementsAs responseHeaders
      }
      Get() ~> `If-None-Match`(tag) ~> taggedAndTimestamped ~> check {
        status shouldEqual NotModified
        headers should contain theSameElementsAs responseHeaders
      }
      Get() ~> ifModifiedSince ~> taggedAndTimestamped ~> check {
        status shouldEqual NotModified
        headers should contain theSameElementsAs responseHeaders
      }
    }

    "revalidate the selected QUERY result with If-Modified-Since" in {
      val request = HttpRequest(HttpMethods.QUERY, entity = HttpEntity("status=active"))
      val route = query { taggedAndTimestamped }

      request ~> ifModifiedSince ~> route ~> check {
        status shouldEqual NotModified
        headers should contain theSameElementsAs responseHeaders
        response.entity shouldEqual HttpEntity.Empty
      }
      request ~> `If-Modified-Since`(timestamp - 1000) ~> route ~> check {
        status shouldEqual OK
        headers should contain theSameElementsAs responseHeaders
      }
      request ~> `If-None-Match`(EntityTag("old")) ~> ifModifiedSince ~> route ~> check {
        status shouldEqual OK
      }
      request ~> `If-None-Match`(tag) ~> ifModifiedSince ~> route ~> check {
        status shouldEqual PreconditionFailed
      }

      val dateOnlyRoute = query { timestampedOnly }
      request ~> `If-None-Match`(EntityTag("old")) ~> ifModifiedSince ~> dateOnlyRoute ~> check {
        status shouldEqual OK
      }
    }

    "evaluate If-Unmodified-Since for the selected QUERY result" in {
      val request = HttpRequest(HttpMethods.QUERY, entity = HttpEntity("status=active"))
      val route = query { timestampedOnly }

      for (date <- Seq(timestamp, DateTime.now + 86400000L)) {
        request ~> `If-Unmodified-Since`(date) ~> route ~> check {
          status shouldEqual OK
          header[`Last-Modified`] shouldEqual Some(`Last-Modified`(timestamp))
        }
      }
      request ~> `If-Unmodified-Since`(timestamp - 1000) ~> route ~> check {
        status shouldEqual PreconditionFailed
      }
    }

    "evaluate QUERY If-Match before date conditions" in {
      val request = HttpRequest(HttpMethods.QUERY, entity = HttpEntity("status=active"))
      val route = conditional(tag, timestamp) { complete("result") }
      val older = `If-Unmodified-Since`(timestamp - 1000)
      request.withHeaders(`If-Match`(tag), older) ~> route ~> check {
        status shouldEqual OK
      }
      request.withHeaders(`If-Match`(EntityTag("different")), `If-Unmodified-Since`(timestamp)) ~> route ~> check {
        status shouldEqual PreconditionFailed
      }
    }

    "evaluate all modeled QUERY If-Match tag lists with strong comparison" in {
      val request = HttpRequest(HttpMethods.QUERY, entity = HttpEntity("status=active"))
      val route = query { conditional(tag, timestamp) { complete("query-result") } }
      val first = `If-Match`(EntityTagRange(EntityTag("previous"), EntityTag("older")))
      val later = `If-Match`(EntityTagRange(EntityTag("another"), tag))
      val weakLater = `If-Match`(EntityTagRange(EntityTag("another"), tag.copy(weak = true)))

      request.withHeaders(first, later, `If-Unmodified-Since`(timestamp - 1000)) ~> route ~> check {
        status shouldEqual OK
        responseAs[String] shouldEqual "query-result"
      }
      request.withHeaders(first, weakLater, `If-Unmodified-Since`(timestamp)) ~> route ~> check {
        status shouldEqual PreconditionFailed
      }
    }

    "evaluate all modeled QUERY If-None-Match tag lists before date conditions" in {
      val request = HttpRequest(HttpMethods.QUERY, entity = HttpEntity("status=active"))
      val route = query { conditional(tag, timestamp) { complete("query-result") } }
      val first = `If-None-Match`(EntityTagRange(EntityTag("previous"), EntityTag("older")))
      val later = `If-None-Match`(EntityTagRange(EntityTag("another"), tag.copy(weak = true)))
      val nonMatchingLater = `If-None-Match`(EntityTagRange(EntityTag("another"), EntityTag("different")))

      request.withHeaders(first, later, ifModifiedSince) ~> route ~> check {
        status shouldEqual PreconditionFailed
      }
      request.withHeaders(first, nonMatchingLater, ifModifiedSince) ~> route ~> check {
        status shouldEqual OK
        responseAs[String] shouldEqual "query-result"
      }
    }

    "distinguish QUERY wildcard and concrete conditions on a date-only selected result" in {
      val request = HttpRequest(HttpMethods.QUERY, entity = HttpEntity("status=active"))
      val route = query { timestampedOnly }
      val older = `If-Unmodified-Since`(timestamp - 1000)
      request.withHeaders(`If-Match`(EntityTagRange.`*`), older) ~> route ~> check {
        status shouldEqual OK
      }
      request.withHeaders(`If-Match`(tag), `If-Unmodified-Since`(timestamp)) ~> route ~> check {
        status shouldEqual PreconditionFailed
      }
      request.withHeaders(`If-None-Match`(EntityTagRange.`*`)) ~> route ~> check {
        status shouldEqual PreconditionFailed
      }
    }

    "compare a valid future QUERY If-Modified-Since to the selected result" in {
      val request = HttpRequest(HttpMethods.QUERY, entity = HttpEntity("status=active"))
      request.withHeaders(`If-Modified-Since`(DateTime.now + 86400000L)) ~> timestampedOnly ~> check {
        status shouldEqual NotModified
        response.entity shouldEqual HttpEntity.Empty
      }
    }

    "return NotModified for matching weak resources" in {
      val weakTag = tag.copy(weak = true)
      Get() ~> `If-None-Match`(tag) ~> weak ~> check {
        status shouldEqual NotModified
        headers should contain theSameElementsAs (List(ETag(weakTag), `Last-Modified`(timestamp)))
      }
      Get() ~> `If-None-Match`(weakTag) ~> weak ~> check {
        status shouldEqual NotModified
        headers should contain theSameElementsAs (List(ETag(weakTag), `Last-Modified`(timestamp)))
      }
    }

    "compare weak and strong validators differently in lists over HTTP/1.1" in {
      val invoked = new java.util.concurrent.atomic.AtomicBoolean(false)
      val current = complete("current revision")
      val inner: Route = context => {
        invoked.set(true)
        current(context)
      }
      val route = conditional(tag) { inner }
      val weakList = "\"old\", W/\"fresh\""

      Get("/revision").addHeader(RawHeader("If-None-Match", weakList)) ~!> route ~> check {
        status shouldBe NotModified
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        header[ETag] shouldBe Some(ETag("fresh"))
        responseEntity.isKnownEmpty shouldBe true
        invoked.get() shouldBe false
      }

      Get("/revision").addHeader(RawHeader("If-Match", weakList)) ~!> route ~> check {
        status shouldBe PreconditionFailed
        responseEntity.discardBytes().future.futureValue shouldBe pekko.Done
        invoked.get() shouldBe false
      }

      Get("/revision").addHeader(RawHeader("If-Match", "\"old\", \"fresh\"")) ~!> route ~> check {
        status shouldBe OK
        responseAs[String] shouldBe "current revision"
        invoked.get() shouldBe true
      }
    }

    "treat wildcard If-Match as an existence check for a weak ETag over HTTP/1.1" in {
      val invoked = new java.util.concurrent.atomic.AtomicBoolean(false)
      val current = complete("current revision")
      val inner: Route = context => {
        invoked.set(true)
        current(context)
      }
      val route = conditional(EntityTag("revision-1", weak = true)) { inner }

      Get("/revision").addHeader(RawHeader("If-Match", "\"revision-1\"")) ~!> route ~> check {
        status shouldBe PreconditionFailed
        responseEntity.discardBytes().future.futureValue shouldBe pekko.Done
        invoked.get() shouldBe false
      }

      Get("/revision").addHeader(RawHeader("If-Match", "*")) ~!> route ~> check {
        status shouldBe OK
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        header[ETag].map(_.value) shouldBe Some("W/\"revision-1\"")
        responseAs[String] shouldBe "current revision"
        invoked.get() shouldBe true
      }
    }

    "evaluate If-Match before If-None-Match for an HTTP/1.1 range request" in {
      val invoked = new java.util.concurrent.atomic.AtomicBoolean(false)
      val read = complete("twelve months")
      val inner: Route = context => {
        invoked.set(true)
        read(context)
      }
      val route = conditional(tag) {
        withRangeSupport { inner }
      }
      val range = Range(ByteRange(7, 12))
      val stale = EntityTag("stale")

      // Put If-None-Match first to distinguish RFC precedence from header order.
      def request(ifMatch: EntityTag, ifNoneMatch: EntityTag): HttpRequest =
        Get("/revision").withHeaders(range, `If-None-Match`(ifNoneMatch), `If-Match`(ifMatch))

      request(stale, tag) ~!> route ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        status shouldBe PreconditionFailed
        responseEntity.discardBytes().future.futureValue shouldBe pekko.Done
        invoked.get() shouldBe false
      }

      request(tag, tag) ~!> route ~> check {
        status shouldBe NotModified
        header[ETag] shouldBe Some(ETag(tag))
        header[`Content-Range`] shouldBe None
        responseEntity.isKnownEmpty shouldBe true
        responseEntity.discardBytes().future.futureValue shouldBe pekko.Done
        invoked.get() shouldBe false
      }

      // When both preconditions pass, the same route still serves the requested bytes.
      request(tag, stale) ~!> route ~> check {
        status shouldBe PartialContent
        header[`Content-Range`].map(_.value) shouldBe Some("bytes 7-12/13")
        responseAs[String] shouldBe "months"
        invoked.get() shouldBe true
      }
    }

    "evaluate If-Unmodified-Since before If-None-Match for an HTTP/1.1 GET" in {
      val lastModified = DateTime(2024, 6, 3)
      val selectedTag = EntityTag("revision-1")
      val invoked = new java.util.concurrent.atomic.AtomicBoolean(false)
      val read = complete("current revision")
      val inner: Route = context => {
        invoked.set(true)
        read(context)
      }
      val route = conditional(selectedTag, lastModified) { inner }

      // Put the tag fields first: precondition order is independent of field order.
      def request(date: DateTime, firstTag: String): HttpRequest =
        Get("/revision").withHeaders(
          RawHeader("If-None-Match", firstTag),
          RawHeader("If-None-Match", "\"another-revision\""),
          `If-Unmodified-Since`(date))

      val weakMatch = "W/\"revision-1\""
      request(lastModified - 1000, weakMatch) ~!> route ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        status shouldBe PreconditionFailed
        responseEntity.discardBytes().future.futureValue shouldBe pekko.Done
        invoked.get() shouldBe false
      }

      request(lastModified, weakMatch) ~!> route ~> check {
        status shouldBe NotModified
        header[ETag] shouldBe Some(ETag("revision-1"))
        responseEntity.isKnownEmpty shouldBe true
        invoked.get() shouldBe false
      }

      request(lastModified, "\"old-revision\"") ~!> route ~> check {
        status shouldBe OK
        responseAs[String] shouldBe "current revision"
        invoked.get() shouldBe true
      }
    }

    "return normally for matching If-Match/If-Unmodified" in {
      Put() ~> `If-Match`.`*` ~> taggedAndTimestamped ~> check {
        status shouldEqual OK
        headers should contain theSameElementsAs responseHeaders
      }
      Put() ~> `If-Match`(tag) ~> taggedAndTimestamped ~> check {
        status shouldEqual OK
        headers should contain theSameElementsAs responseHeaders
      }
      Put() ~> ifUnmodifiedSince ~> taggedAndTimestamped ~> check {
        status shouldEqual OK
        headers should contain theSameElementsAs responseHeaders
      }
    }

    "return PreconditionFailed for non-matching If-Match/If-Unmodified" in {
      Put() ~> `If-Match`(EntityTag("old")) ~> taggedAndTimestamped ~> check {
        status shouldEqual PreconditionFailed
        headers shouldEqual Nil
      }
      Put() ~> `If-Unmodified-Since`(timestamp - 1000) ~> taggedAndTimestamped ~> check {
        status shouldEqual PreconditionFailed
        headers shouldEqual Nil
      }
    }

    "ignore If-Unmodified-Since if If-Match is defined" in {
      Put() ~> `If-Match`(tag) ~> `If-Unmodified-Since`(timestamp - 1000) ~> taggedAndTimestamped ~> check {
        status shouldEqual OK
      }
      Put() ~> `If-Match`(EntityTag("old")) ~> ifModifiedSince ~> taggedAndTimestamped ~> check {
        status shouldEqual PreconditionFailed
      }
    }

    "let a wildcard If-Match take precedence for a date-only HTTP/1.1 PUT" in {
      val lastModified = DateTime(2024, 1, 2, 3, 4, 5)
      val stale = `If-Unmodified-Since`(lastModified - 1000)
      val request = Put("/report", HttpEntity("updated report"))
      val updates = new java.util.concurrent.atomic.AtomicInteger(0)
      val route = put {
        conditional(lastModified) {
          entity(as[String]) { report =>
            updates.incrementAndGet()
            complete(report)
          }
        }
      }

      request.withHeaders(stale) ~!> route ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        status shouldBe PreconditionFailed
        responseEntity.discardBytes().future.futureValue shouldBe pekko.Done
        updates.get() shouldBe 0
      }
      request.withHeaders(`If-Match`.`*`, stale) ~!> route ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        status shouldBe OK
        responseAs[String] shouldBe "updated report"
        updates.get() shouldBe 1
      }
    }

    "not filter out a `Range` header if `If-Range` does match the timestamp" in {
      Get() ~> `If-Range`(timestamp) ~> Range(ByteRange(0, 10)) ~> {
        (conditional(tag, timestamp) & optionalHeaderValueByType(Range)) { echoComplete }
      } ~> check {
        status shouldEqual OK
        responseAs[String] should startWith("Some")
      }
    }

    "filter out a `Range` header if `If-Range` doesn't match the timestamp" in {
      Get() ~> `If-Range`(timestamp - 1000) ~> Range(ByteRange(0, 10)) ~> {
        (conditional(tag, timestamp) & optionalHeaderValueByType(Range)) { echoComplete }
      } ~> check {
        status shouldEqual OK
        responseAs[String] shouldEqual "None"
      }
    }

    "serve a partial GET response only for an exactly matching If-Range date" in {
      val lastModified = DateTime(2024, 1, 2, 3, 4, 5)
      val route = conditional(lastModified) {
        withRangeSupport {
          complete("ABCDEFGHIJ")
        }
      }
      val range = Range(ByteRange(2, 4))

      Get().withHeaders(range, `If-Range`(lastModified)) ~!> route ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        status shouldBe PartialContent
        header[`Content-Range`].map(_.value) shouldBe Some("bytes 2-4/10")
        responseAs[String] shouldBe "CDE"
      }

      Get().withHeaders(range, `If-Range`(lastModified + 1000)) ~!> route ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        status shouldBe OK
        header[`Content-Range`] shouldBe None
        responseAs[String] shouldBe "ABCDEFGHIJ"
      }
    }

    "evaluate If-Modified-Since before If-Range on a ranged GET over HTTP/1.1" in {
      val lastModified = DateTime(2024, 1, 2, 3, 4, 5)
      val earlier = lastModified - 1000
      val stale = EntityTag("stale")
      val reads = new java.util.concurrent.atomic.AtomicInteger
      val read = complete("ABCDEFGHIJ")
      val route = conditional(tag, lastModified) {
        withRangeSupport { context =>
          reads.incrementAndGet()
          read(context)
        }
      }

      def request(since: DateTime, validator: EntityTag): HttpRequest =
        Get("/revision").withHeaders(Range(ByteRange(2, 4)), `If-Range`(validator), `If-Modified-Since`(since))

      // RFC 9110 §§13.2.2 and 14.2: neither a matching nor a stale If-Range can override a 304.
      for (validator <- List(tag, stale)) {
        request(lastModified, validator) ~!> route ~> check {
          response.protocol shouldBe HttpProtocols.`HTTP/1.1`
          status shouldBe NotModified
          header[`Content-Range`] shouldBe None
          responseEntity.isKnownEmpty shouldBe true
          reads.get() shouldBe 0
        }
      }

      request(earlier, tag) ~!> route ~> check {
        status shouldBe PartialContent
        header[`Content-Range`].map(_.value) shouldBe Some("bytes 2-4/10")
        responseAs[String] shouldBe "CDE"
        reads.get() shouldBe 1
      }

      request(earlier, stale) ~!> route ~> check {
        status shouldBe OK
        header[`Content-Range`] shouldBe None
        responseAs[String] shouldBe "ABCDEFGHIJ"
        reads.get() shouldBe 2
      }
    }

    "not filter out a `Range` header if `If-Range` does match the ETag" in {
      Get() ~> `If-Range`(tag) ~> Range(ByteRange(0, 10)) ~> {
        (conditional(tag, timestamp) & optionalHeaderValueByType(Range)) { echoComplete }
      } ~> check {
        status shouldEqual OK
        responseAs[String] should startWith("Some")
      }
    }

    "filter out a `Range` header if `If-Range` doesn't match the ETag" in {
      Get() ~> `If-Range`(EntityTag("other")) ~> Range(ByteRange(0, 10)) ~> {
        (conditional(tag, timestamp) & optionalHeaderValueByType(Range)) { echoComplete }
      } ~> check {
        status shouldEqual OK
        responseAs[String] shouldEqual "None"
      }
    }

    "ignore `If-Match` if the ETag is omitted" in {
      Get() ~> `If-Match`(EntityTag("old")) ~> timestampedOnly ~> check {
        status shouldEqual OK
        headers should contain theSameElementsAs (List(`Last-Modified`(timestamp)))
      }
    }

    "ignore `If-None-Match` if the ETag is omitted" in {
      Get() ~> `If-None-Match`(EntityTag("old")) ~> timestampedOnly ~> check {
        status shouldEqual OK
        headers should contain theSameElementsAs (List(`Last-Modified`(timestamp)))
      }
    }

    for (method <- List(HttpMethods.GET, HttpMethods.HEAD)) {
      s"ignore If-Modified-Since for ${method.value} with a concrete If-None-Match but no ETag" in {
        val request = HttpRequest(method = method, headers = List(`If-None-Match`(EntityTag("old")), ifModifiedSince))
        request ~> timestampedOnly ~> check {
          status shouldEqual OK
          header[`Last-Modified`] shouldEqual Some(`Last-Modified`(timestamp))
        }
      }

      s"honor If-Modified-Since for ${method.value} without an If-None-Match or ETag" in {
        HttpRequest(method = method, headers = List(ifModifiedSince)) ~> timestampedOnly ~> check {
          status shouldEqual NotModified
          header[`Last-Modified`] shouldEqual Some(`Last-Modified`(timestamp))
        }
      }

      s"return NotModified for ${method.value} with a wildcard If-None-Match but no ETag, ignoring If-Modified-Since" in {
        // The date alone would select the representation, as it was modified after the given time.
        val request = HttpRequest(method = method,
          headers = List(`If-None-Match`.`*`, `If-Modified-Since`(timestamp - 1000)))
        request ~> timestampedOnly ~> check {
          status shouldEqual NotModified
          header[`Last-Modified`] shouldEqual Some(`Last-Modified`(timestamp))
        }
      }
    }

    "return PreconditionFailed for PUT with a wildcard If-None-Match but no ETag" in {
      Put() ~> `If-None-Match`.`*` ~> timestampedOnly ~> check {
        status shouldEqual PreconditionFailed
        headers shouldEqual Nil
      }
    }

    "ignore a wildcard If-None-Match when neither an ETag nor a modification date is known" in {
      Put() ~> `If-None-Match`.`*` ~> conditional(None, None) { completeOk } ~> check {
        status shouldEqual OK
      }
    }
  }

}
