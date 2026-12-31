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

import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util._
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.StatusCodes._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.settings.ServerSettings
import pekko.http.scaladsl.testkit.RouteTestTimeout
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.testkit._
import pekko.util.ByteString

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

    for (method <- List(HttpMethods.GET, HttpMethods.HEAD)) {
      s"compare If-Unmodified-Since with Last-Modified for an HTTP/1.1 ${method.value}" in {
        implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(5.seconds.dilated)
        // The conditional directive must see HEAD itself, not a GET from transparent HEAD handling.
        implicit val settings: ServerSettings = ServerSettings(system).withTransparentHeadRequests(false)
        val lastModified = DateTime(2024, 6, 3)
        val later = DateTime.now + 1.day.toMillis
        val earlier = DateTime(2024, 6, 2)
        val reads = new java.util.concurrent.atomic.AtomicInteger(0)
        val report: Route = context => {
          val _ = reads.incrementAndGet()
          complete("Current report")(context)
        }
        val dateOnly = conditional(lastModified) { report }
        val tagged = conditional(EntityTag("current"), lastModified) { report }
        def route(expectedDate: DateTime, selected: Route): Route = extractRequest { parsed =>
          parsed.method shouldBe method
          parsed.header[`If-Unmodified-Since`] shouldBe Some(`If-Unmodified-Since`(expectedDate))
          selected
        }
        def request(date: DateTime): HttpRequest =
          HttpRequest(method = method, uri = "/report", headers = List(`If-Unmodified-Since`(date)))

        request(later) ~!> route(later, dateOnly) ~> check {
          response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
          status shouldEqual OK
          header[`Last-Modified`] shouldBe Some(`Last-Modified`(lastModified))
          if (method == HttpMethods.GET) responseAs[String] shouldEqual "Current report"
          else responseEntity.discardBytes().future.futureValue shouldBe pekko.Done
        }

        def checkRejected(req: HttpRequest, expectedDate: DateTime, selected: Route) =
          req ~!> route(expectedDate, selected) ~> check {
            response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
            status shouldEqual PreconditionFailed
            responseEntity.discardBytes().future.futureValue shouldBe pekko.Done
            reads.get() shouldBe 1
          }

        withClue("An older date fails the precondition: ") {
          checkRejected(request(earlier), earlier, dateOnly)
        }
        withClue("A concrete If-Match takes precedence over the same later date: ") {
          checkRejected(request(later).addHeader(`If-Match`(EntityTag("previous"))), later, tagged)
        }
      }
    }

    "compare If-Unmodified-Since with Last-Modified for a PUT with a future date" in {
      val later = DateTime.now + 1.day.toMillis
      val updates = new java.util.concurrent.atomic.AtomicInteger(0)
      val route = put {
        conditional(timestamp) {
          entity(as[String]) { report =>
            val _ = updates.incrementAndGet()
            complete(s"updated: $report")
          }
        }
      }

      Put("/report", HttpEntity("revision 2")) ~> `If-Unmodified-Since`(later) ~> route ~> check {
        status shouldEqual OK
        responseAs[String] shouldEqual "updated: revision 2"
        updates.get() shouldBe 1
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

    "preserve the OPTIONS handler and default date for a wildcard with no ETag" in {
      val lastModified = DateTime(2024, 6, 3)
      val route = conditional(lastModified) {
        options {
          respondWithHeader(Allow(HttpMethods.OPTIONS)) {
            complete("report capabilities")
          }
        }
      }

      Options("/report") ~> `If-None-Match`.`*` ~> route ~> check {
        status shouldBe OK
        header[Allow] shouldBe Some(Allow(HttpMethods.OPTIONS))
        header[`Last-Modified`] shouldBe Some(`Last-Modified`(lastModified))
        header[ETag] shouldBe None
        responseAs[String] shouldBe "report capabilities"
      }
    }

    "ignore conditional request fields on resource OPTIONS over HTTP/1.1" in {
      val lastModified = DateTime(2024, 6, 3)
      val route = path("report") {
        extractRequest { request =>
          request.header[`If-None-Match`] shouldBe Some(`If-None-Match`(EntityTag("fresh")))
          conditional(tag, lastModified) {
            options {
              respondWithHeader(Allow(HttpMethods.OPTIONS)) {
                complete("report capabilities")
              }
            }
          }
        }
      }

      Options("/report").addHeader(RawHeader("If-None-Match", "\"fresh\"")) ~!> route ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        status shouldBe OK
        header[Allow] shouldBe Some(Allow(HttpMethods.OPTIONS))
        header[ETag] shouldBe Some(ETag("fresh"))
        header[`Last-Modified`] shouldBe Some(`Last-Modified`(lastModified))
        responseAs[String] shouldBe "report capabilities"
      }
    }

    "ignore conditional request fields on TRACE" in {
      val lastModified = DateTime(2024, 6, 3)
      val route = path("report") {
        conditional(tag, lastModified) {
          method(HttpMethods.TRACE) {
            complete("trace response")
          }
        }
      }

      HttpRequest(HttpMethods.TRACE, "/report").addHeader(`If-None-Match`(tag)) ~> route ~> check {
        status shouldBe OK
        header[ETag] shouldBe Some(ETag(tag))
        header[`Last-Modified`] shouldBe Some(`Last-Modified`(lastModified))
        responseAs[String] shouldBe "trace response"
      }

      HttpRequest(HttpMethods.TRACE, "/report").addHeader(`If-Match`(EntityTag("stale"))) ~> route ~> check {
        status shouldBe OK
        header[ETag] shouldBe Some(ETag(tag))
        header[`Last-Modified`] shouldBe Some(`Last-Modified`(lastModified))
        responseAs[String] shouldBe "trace response"
      }
    }

    "revalidate selected QUERY results over HTTP/1.1 with tag conditions taking precedence" in {
      val selectedDate = DateTime(2025, 3, 1, 12, 0, 0)
      val resultCalls = new java.util.concurrent.atomic.AtomicInteger(0)
      def report(tag: Option[EntityTag]): Route = query {
        entity(as[String]) { payload =>
          val completeResult = complete(s"results for $payload")
          val result: Route = context => {
            val _ = resultCalls.incrementAndGet()
            completeResult(context)
          }
          // The fixed query payload has these selected-result validators.
          conditional(tag, Some(selectedDate)) { result }
        }
      }
      val dateOnly = report(None)
      val tagged = report(Some(EntityTag("current")))
      def request(conditions: HttpHeader*): HttpRequest =
        HttpRequest(
          method = HttpMethods.QUERY,
          uri = Uri("/report"),
          headers = List(`If-Modified-Since`(selectedDate)) ++ conditions,
          entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, "north zone"))

      request() ~!> dateOnly ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        status shouldBe NotModified
        header[`Last-Modified`].map(_.value) shouldBe Some("Sat, 01 Mar 2025 12:00:00 GMT")
        responseEntity.isKnownEmpty shouldBe true
        resultCalls.get() shouldBe 0
      }

      request(`If-None-Match`(EntityTag("previous"))) ~!> dateOnly ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        status shouldBe OK
        responseAs[String] shouldBe "results for north zone"
        header[`Last-Modified`].map(_.value) shouldBe Some("Sat, 01 Mar 2025 12:00:00 GMT")
        resultCalls.get() shouldBe 1
      }

      request(`If-None-Match`(EntityTag("current"))) ~!> tagged ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        // RFC 10008 §2.6: a matching conditional QUERY revalidation is a 304, like GET (not 412).
        status shouldBe NotModified
        responseEntity.isKnownEmpty shouldBe true
        resultCalls.get() shouldBe 1
      }
    }

    "evaluate QUERY If-Unmodified-Since against the result and prefer If-Match" in {
      val selectedDate = DateTime(2025, 3, 1, 12, 0, 0)
      val beforeResult = `If-Unmodified-Since`(selectedDate - 1000)
      val afterResult = `If-Unmodified-Since`(DateTime(2099, 3, 1, 12, 0, 0))
      val request = HttpRequest(method = HttpMethods.QUERY, entity = HttpEntity("north zone"))
      val dateOnly = conditional(selectedDate) { completeOk }
      val weaklyTagged = conditional(EntityTag("current", weak = true), selectedDate) { completeOk }

      request.withHeaders(beforeResult) ~> dateOnly ~> check {
        status shouldBe PreconditionFailed
      }
      request.withHeaders(afterResult) ~> dateOnly ~> check {
        status shouldBe OK
      }
      request.withHeaders(beforeResult, `If-Match`.`*`) ~> weaklyTagged ~> check {
        status shouldBe OK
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

    "evaluate modeled QUERY If-Match tag lists with strong comparison" in {
      val request = HttpRequest(HttpMethods.QUERY, entity = HttpEntity("status=active"))
      val route = query { conditional(tag, timestamp) { complete("query-result") } }
      val first = `If-Match`(EntityTagRange(EntityTag("previous"), EntityTag("older")))
      val later = `If-Match`(EntityTagRange(EntityTag("another"), tag))
      val weakLater = `If-Match`(EntityTagRange(EntityTag("another"), tag.copy(weak = true)))

      request.withHeaders(first, later) ~> route ~> check {
        status shouldEqual OK
        responseAs[String] shouldEqual "query-result"
      }
      request.withHeaders(first, weakLater) ~> route ~> check {
        status shouldEqual PreconditionFailed
      }
      request.withHeaders(first, later, `If-Unmodified-Since`(timestamp - 1000)) ~> route ~> check {
        status shouldEqual OK
        responseAs[String] shouldEqual "query-result"
      }
    }

    "evaluate modeled QUERY If-None-Match tag lists with weak comparison" in {
      val request = HttpRequest(HttpMethods.QUERY, entity = HttpEntity("status=active"))
      val route = query { conditional(tag, timestamp) { complete("query-result") } }
      val first = `If-None-Match`(EntityTagRange(EntityTag("previous"), EntityTag("older")))
      val later = `If-None-Match`(EntityTagRange(EntityTag("another"), tag.copy(weak = true)))
      val nonMatchingLater = `If-None-Match`(EntityTagRange(EntityTag("another"), EntityTag("different")))

      request.withHeaders(first, later) ~> route ~> check {
        // RFC 10008 §2.6: a matching conditional QUERY revalidates like GET, with 304.
        status shouldEqual NotModified
      }
      request.withHeaders(first, nonMatchingLater) ~> route ~> check {
        status shouldEqual OK
        responseAs[String] shouldEqual "query-result"
      }
      val note = new CustomHeader {
        override def name: String = "X-Note"
        override def value: String = "example"
        override def renderInRequests(): Boolean = true
        override def renderInResponses(): Boolean = false
      }
      for (additional <- List[HttpHeader](ifModifiedSince, note)) {
        request.withHeaders(first, later, additional) ~> route ~> check {
          status shouldEqual NotModified
        }
      }
    }

    "keep the first modeled decision when an application mixes raw and modeled lines of the same field" in {
      // Use the application request model: the default wire parser would model all these valid field values.
      def statusFor(fields: HttpHeader*): StatusCode =
        Get().withHeaders(fields.toList) ~> taggedAndTimestamped ~> check { status }

      val old = EntityTag("old")
      val rawMatch = RawHeader("If-Match", "\"another\"")
      statusFor(`If-Match`(old), `If-Match`(tag)) shouldEqual OK
      statusFor(`If-Match`(old), `If-Match`(tag), rawMatch) shouldEqual PreconditionFailed
      statusFor(`If-Match`(tag), `If-Match`(old), rawMatch) shouldEqual OK

      val rawNoneMatch = RawHeader("If-None-Match", "\"another\"")
      statusFor(`If-None-Match`(old), `If-None-Match`(tag)) shouldEqual NotModified
      statusFor(`If-None-Match`(old), `If-None-Match`(tag), rawNoneMatch) shouldEqual OK
      statusFor(`If-None-Match`(tag), `If-None-Match`(old), rawNoneMatch) shouldEqual NotModified
    }

    "ignore If-Modified-Since and If-Unmodified-Since when the field is repeated" in {
      def statusFor(request: HttpRequest, fields: HttpHeader*): StatusCode =
        request.withHeaders(fields.toList) ~> taggedAndTimestamped ~> check { status }
      val staleUnmodifiedSince = `If-Unmodified-Since`(timestamp - 1000)

      // Controls: one field line decides.
      statusFor(Get(), ifModifiedSince) shouldEqual NotModified
      statusFor(Put(), staleUnmodifiedSince) shouldEqual PreconditionFailed

      statusFor(Get(), ifModifiedSince, ifModifiedSince) shouldEqual OK
      statusFor(Get(), ifModifiedSince, `If-Modified-Since`(timestamp - 1000)) shouldEqual OK
      statusFor(Head(), ifModifiedSince, ifModifiedSince) shouldEqual OK
      statusFor(Put(), staleUnmodifiedSince, staleUnmodifiedSince) shouldEqual OK
      statusFor(Put(), staleUnmodifiedSince, ifUnmodifiedSince) shouldEqual OK
      statusFor(Get(), staleUnmodifiedSince, staleUnmodifiedSince) shouldEqual OK

      // A line that was not modeled still makes the field a list.
      statusFor(Get(), ifModifiedSince, RawHeader("If-Modified-Since", "yesterday")) shouldEqual OK
      statusFor(Get(), RawHeader("If-Modified-Since", "yesterday"), ifModifiedSince) shouldEqual OK
      statusFor(Put(), staleUnmodifiedSince, RawHeader("If-Unmodified-Since", "yesterday")) shouldEqual OK

      // The other fields are still evaluated.
      statusFor(Get(), ifModifiedSince, ifModifiedSince, `If-None-Match`(tag)) shouldEqual NotModified
      statusFor(Put(), ifModifiedSince, ifModifiedSince, staleUnmodifiedSince) shouldEqual PreconditionFailed
      statusFor(Put(), staleUnmodifiedSince, staleUnmodifiedSince, `If-Match`(EntityTag("old"))) shouldEqual
      PreconditionFailed
    }

    "ignore repeated If-Modified-Since field lines over HTTP/1.1" in {
      implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(5.seconds.dilated)
      val lastModified = DateTime(2024, 6, 3)
      val date = "Mon, 03 Jun 2024 00:00:00 GMT"
      val route = extractRequest { parsed =>
        // Both lines are valid dates on their own, so the parser models both.
        parsed.headers.collect { case h: `If-Modified-Since` => h.date } shouldBe List(lastModified, lastModified)
        conditional(lastModified) { complete("Current report") }
      }

      Get("/report").withHeaders(RawHeader("If-Modified-Since", date)) ~!> conditional(lastModified) {
        complete("Current report")
      } ~> check {
        status shouldEqual NotModified
      }
      Get("/report").withHeaders(RawHeader("If-Modified-Since", date),
        RawHeader("If-Modified-Since", date)) ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual OK
        header[`Last-Modified`] shouldBe Some(`Last-Modified`(lastModified))
        responseAs[String] shouldEqual "Current report"
      }
    }

    "apply repeated modeled tag lists on GET, HEAD, and PUT" in {
      val unrelated = EntityTagRange(EntityTag("previous"), EntityTag("older"))
      val strongMatch = EntityTagRange(EntityTag("another"), tag)
      val weakMatch = EntityTagRange(EntityTag("another"), tag.copy(weak = true))
      val earlier = timestamp - 1000
      val route = conditional(tag, timestamp) { complete("current revision") }
      val matchHeaders = List(`If-Match`(unrelated), `If-Match`(strongMatch), `If-Unmodified-Since`(earlier))
      val noneMatchHeaders = List(`If-None-Match`(unrelated), `If-None-Match`(weakMatch), `If-Modified-Since`(earlier))

      Get().withHeaders(`If-Unmodified-Since`(earlier)) ~> route ~> check {
        status shouldEqual PreconditionFailed
      }
      val wireRoute = extractRequest { request =>
        val matchLines = request.headers.collect {
          case `If-Match`(EntityTagRange.Default(tags)) => tags.map(_.tag)
        }
        matchLines shouldEqual List(List("previous", "older"), List("another", "fresh"))
        request.header[`If-Unmodified-Since`].isDefined shouldBe true
        route
      }
      locally {
        implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(5.seconds.dilated)
        Get().withHeaders(matchHeaders) ~!> wireRoute ~> check {
          response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
          status shouldEqual OK
          responseAs[String] shouldEqual "current revision"
        }
      }
      Head().withHeaders(noneMatchHeaders) ~> route ~> check {
        status shouldEqual NotModified
        header[ETag] shouldBe Some(ETag(tag))
      }
      Put("/report", HttpEntity("replacement")).withHeaders(noneMatchHeaders) ~> route ~> check {
        status shouldEqual PreconditionFailed
      }
    }

    "give repeated If-None-Match priority over If-Modified-Since on HTTP/1.1" in {
      implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(5.seconds.dilated)

      val lastModified = DateTime(2024, 6, 3)
      val invoked = new java.util.concurrent.atomic.AtomicBoolean(false)
      val current = complete("current revision")
      val inner: Route = context => {
        invoked.set(true)
        current(context)
      }
      val route = conditional(tag, lastModified) { inner }

      // Put the date first: field order must not change precondition precedence.
      def request(laterTags: String, date: DateTime): HttpRequest =
        Get("/revision").withHeaders(
          `If-Modified-Since`(date),
          RawHeader("If-None-Match", "\"previous\", \"older\""),
          RawHeader("If-None-Match", laterTags))

      def checkParsedFields(laterTag: EntityTag, date: DateTime): Route = extractRequest { request =>
        val tagLists = request.headers.collect { case `If-None-Match`(EntityTagRange.Default(tags)) => tags }
        tagLists shouldBe List(
          List(EntityTag("previous"), EntityTag("older")),
          List(EntityTag("another"), laterTag))
        request.header[`If-Modified-Since`] shouldBe Some(`If-Modified-Since`(date))
        route
      }

      val earlier = lastModified - 1000
      val matched = checkParsedFields(EntityTag("fresh", weak = true), earlier)
      request("\"another\", W/\"fresh\"", earlier) ~!> matched ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        status shouldBe NotModified
        header[ETag] shouldBe Some(ETag("fresh"))
        responseEntity.isKnownEmpty shouldBe true
        invoked.get() shouldBe false
      }

      val mismatched = checkParsedFields(EntityTag("different"), lastModified)
      request("\"another\", \"different\"", lastModified) ~!> mismatched ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        status shouldBe OK
        responseAs[String] shouldBe "current revision"
        invoked.get() shouldBe true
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

    "revalidate a selected language representation over HTTP/1.1" in {
      val english = Language("en")
      val french = Language("fr")
      val route = selectPreferredLanguage(english, french) { selected =>
        val (revision, greeting) =
          if (selected == french) (EntityTag("greeting-fr-v1"), "Bonjour, voilà Pekko !")
          else (EntityTag("greeting-en-v1"), "Hello from Pekko!")
        // RFC 9110 sections 13.1.2 and 15.4.5: validate the selected representation and keep
        // the same Vary field on an otherwise bodyless 304.
        respondWithHeader(RawHeader("Vary", "Accept-Language")) {
          conditional(revision) {
            respondWithHeader(`Content-Language`(selected)) {
              complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, greeting))
            }
          }
        }
      }

      val timeout = scala.concurrent.duration.FiniteDuration(5, java.util.concurrent.TimeUnit.SECONDS)
      def await[T](result: scala.concurrent.Future[T]): T = scala.concurrent.Await.result(result, timeout)
      val http = pekko.http.scaladsl.Http()
      val binding = await(http.newServerAt("127.0.0.1", 0).bind(route))
      try {
        val uri = Uri(s"http://127.0.0.1:${binding.localAddress.getPort}/greeting")
        def fetch(language: Language, validator: Option[EntityTag] = None): (HttpResponse, pekko.util.ByteString) = {
          val request = HttpRequest(uri = uri, headers = List(`Accept-Language`(language)))
          val conditionalRequest = validator.fold(request)(tag => request.addHeader(`If-None-Match`(tag)))
          val response = await(http.singleRequest(conditionalRequest))
          val body = await(response.entity.toStrict(timeout)).data
          response.protocol shouldBe HttpProtocols.`HTTP/1.1`
          val vary = response.headers.filter(_.is("vary")).flatMap(_.value.split(","))
          vary.map(_.trim.toLowerCase(java.util.Locale.ROOT)).toSet shouldBe Set("accept-language")
          (response, body)
        }

        val (en, englishBody) = fetch(english)
        en.status shouldBe OK
        en.header[ETag] shouldBe Some(ETag("greeting-en-v1"))
        en.header[`Content-Language`] shouldBe Some(`Content-Language`(Language("en")))
        englishBody shouldBe pekko.util.ByteString("Hello from Pekko!")

        val (fr, frenchBody) = fetch(french, en.header[ETag].map(_.etag))
        fr.status shouldBe OK
        fr.header[ETag] shouldBe Some(ETag("greeting-fr-v1"))
        fr.header[`Content-Language`] shouldBe Some(`Content-Language`(Language("fr")))
        frenchBody shouldBe pekko.util.ByteString("Bonjour, voilà Pekko !")

        val (notModified, emptyBody) = fetch(french, fr.header[ETag].map(_.etag))
        notModified.status shouldBe NotModified
        notModified.header[ETag] shouldBe Some(ETag("greeting-fr-v1"))
        emptyBody shouldBe pekko.util.ByteString.empty
      } finally scala.concurrent.Await.result(binding.terminate(timeout), timeout + timeout)
    }

    "preserve cache metadata when a conditional GET returns 304 over HTTP/1.1" in {
      import pekko.http.scaladsl.Http
      import pekko.stream.scaladsl.{ Sink, Source, TLSPlacebo }
      import pekko.util.ByteString

      val route = selectPreferredLanguage(Language("en"), Language("fr")) { selected =>
        // RFC 9110 section 15.4.5: include these fields on a 304 if the corresponding 200 sends them.
        respondWithHeaders(
          RawHeader("Vary", "Accept-Language"),
          `Content-Location`(Uri(s"/greeting/${selected.primaryTag}")),
          `Cache-Control`(CacheDirectives.`max-age`(120)),
          Expires(DateTime(2037, 1, 1))) {
          conditional(EntityTag(s"edition-${selected.primaryTag}")) {
            complete(if (selected.primaryTag == "fr") "Bonjour" else "Hello")
          }
        }
      }

      val server = Http().serverLayer().atop(TLSPlacebo()).reversed.join(Route.toFlow(route))
      val client = Http().clientLayer(Host("example.org")).atop(TLSPlacebo())
      val request = HttpRequest(uri = "/greeting", headers = List(`Accept-Language`(Language("fr"))))
      val revalidate = request.addHeader(`If-None-Match`(EntityTag("edition-fr")))
      val replies = Source(List(request, revalidate)).via(client.join(server)).mapAsync(1) { response =>
        response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map(data => response -> data)(system.dispatcher)
      }.runWith(Sink.seq).futureValue

      val results = replies.map { case (response, data) => response.status -> data }
      results shouldBe Seq(OK -> ByteString("Bonjour"), NotModified -> ByteString.empty)
      val expected = List(
        "content-location" -> "/greeting/fr",
        "etag" -> "\"edition-fr\"",
        "cache-control" -> "max-age=120",
        "expires" -> "Thu, 01 Jan 2037 00:00:00 GMT")
      for ((response, _) <- replies) {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        response.headers.count(_.is("date")) shouldBe 1
        response.header[Date] should not be empty
        val vary = response.headers.filter(_.is("vary")).map(_.value.toLowerCase(java.util.Locale.ROOT))
        vary shouldBe List("accept-language")
        for ((name, value) <- expected) {
          withClue(s"$name: ") {
            response.headers.filter(_.is(name)).map(_.value) shouldBe List(value)
          }
        }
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

    "evaluate later preconditions after If-Match succeeds for an HTTP/1.1 PUT" in {
      val lastModified = DateTime(2024, 6, 3)
      val selectedTag = EntityTag("report-v1")
      val nonMatchingTag = EntityTag("earlier-report", weak = true)
      val staleDate = `If-Unmodified-Since`(lastModified - 1000)
      val originalReport = "current report"
      val replacementReport = "replacement report"
      val stored = new java.util.concurrent.atomic.AtomicReference[String](originalReport)
      val writes = new java.util.concurrent.atomic.AtomicInteger
      val updatedValidators = List(ETag("report-v2"), `Last-Modified`(lastModified + 1000))
      val route = put {
        conditional(selectedTag, lastModified) {
          entity(as[String]) { report =>
            stored.set(report)
            val _ = writes.incrementAndGet()
            complete(HttpResponse(headers = updatedValidators, entity = HttpEntity("report updated")))
          }
        }
      }

      def request(includeIfMatch: Boolean, noneMatch: EntityTag): HttpRequest = {
        val put = Put("/report", HttpEntity(replacementReport)).withHeaders(staleDate, `If-None-Match`(noneMatch))
        if (includeIfMatch) put.addHeader(`If-Match`(selectedTag)) else put
      }

      // RFC 9110 sections 13.1.4 and 13.2.2: a successful If-Match skips the stale date,
      // but does not suppress the subsequent If-None-Match check.
      val blocked = List(
        request(includeIfMatch = false, noneMatch = nonMatchingTag),
        request(includeIfMatch = true, noneMatch = selectedTag.copy(weak = true)))
      for (req <- blocked) {
        req ~!> route ~> check {
          response.protocol shouldBe HttpProtocols.`HTTP/1.1`
          status shouldBe PreconditionFailed
          responseEntity.discardBytes().future.futureValue shouldBe pekko.Done
          writes.get() shouldBe 0
          stored.get() shouldBe originalReport
        }
      }

      request(includeIfMatch = true, noneMatch = nonMatchingTag) ~!> route ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        status shouldBe OK
        headers.filter(_.is("etag")) shouldBe Seq(ETag("report-v2"))
        headers.filter(_.is("last-modified")) shouldBe Seq(`Last-Modified`(DateTime(2024, 6, 3, 0, 0, 1)))
        responseAs[String] shouldBe "report updated"
        writes.get() shouldBe 1
        stored.get() shouldBe replacementReport
      }
    }

    "return normally for matching If-Match/If-Unmodified" in {
      Put() ~> `If-Match`.`*` ~> taggedAndTimestamped ~> check {
        status shouldEqual OK
        headers shouldEqual Nil
      }
      Put() ~> `If-Match`(tag) ~> taggedAndTimestamped ~> check {
        status shouldEqual OK
        headers shouldEqual Nil
      }
      Put() ~> ifUnmodifiedSince ~> taggedAndTimestamped ~> check {
        status shouldEqual OK
        headers shouldEqual Nil
      }
    }

    "omit pre-write validators after transforming a PUT representation over HTTP/1.1" in {
      val stored = new java.util.concurrent.atomic.AtomicReference(pekko.util.ByteString("original"))
      val route = put {
        conditional(tag, timestamp) {
          entity(as[pekko.util.ByteString]) { bytes =>
            stored.set(bytes ++ pekko.util.ByteString("!"))
            complete(NoContent)
          }
        }
      }
      val request = Put("/report", HttpEntity("replacement"))
      request.withHeaders(`If-Match`(EntityTag("stale"))) ~!> route ~> check {
        status shouldBe PreconditionFailed
        responseEntity.discardBytes().future.futureValue shouldBe pekko.Done
        stored.get() shouldBe pekko.util.ByteString("original")
      }
      request.withHeaders(`If-Match`(tag)) ~!> route ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        status shouldBe NoContent
        header[ETag] shouldBe None
        header[`Last-Modified`] shouldBe None
        responseEntity.discardBytes().future.futureValue shouldBe pekko.Done
        stored.get() shouldBe pekko.util.ByteString("replacement!")
      }
    }

    "omit pre-write validators on unconditional 201 Created PUT responses" in {
      val route = put {
        conditional(tag, timestamp) {
          complete(HttpResponse(Created))
        }
      }
      Put("/report", HttpEntity("created")) ~> route ~> check {
        status shouldEqual Created
        headers shouldEqual Nil
      }
    }

    "keep only the route's explicit validators after storing a PUT unchanged over HTTP/1.1" in {
      val previous = DateTime(2024, 1, 1, 3, 4, 5)
      val storedValidatorSets = List(
        List[HttpHeader](ETag(EntityTag("stored"))),
        List[HttpHeader](`Last-Modified`(previous + 1000)),
        List[HttpHeader](ETag(EntityTag("stored")), `Last-Modified`(previous + 1000)))
      for (validators <- storedValidatorSets) {
        val stored = new java.util.concurrent.atomic.AtomicReference(pekko.util.ByteString("original"))
        val writtenHeaders = validators :+ RawHeader("X-Revision", "2")
        val route = put {
          conditional(tag, previous) {
            entity(as[pekko.util.ByteString]) { bytes =>
              stored.set(bytes)
              complete(HttpResponse(NoContent, headers = writtenHeaders))
            }
          }
        }

        Put("/report", HttpEntity("replacement")).withHeaders(`If-Match`(tag)) ~!> route ~> check {
          response.protocol shouldBe HttpProtocols.`HTTP/1.1`
          status shouldBe NoContent
          headers.filter(h => h.is("etag") || h.is("last-modified")) shouldEqual validators
          headers.filter(_.is("x-revision")).map(_.value) shouldEqual List("2")
          responseEntity.discardBytes().future.futureValue shouldBe pekko.Done
          stored.get() shouldBe pekko.util.ByteString("replacement")
        }
      }
    }

    "keep validator defaults on redirects and failures from the inner PUT route" in {
      for (result <- List(HttpResponse(SeeOther, headers = List(Location("/report"))), HttpResponse(Conflict))) {
        val route = conditional(tag, timestamp) { complete(result) }
        Put("/report", HttpEntity("replacement")) ~> `If-Match`(tag) ~> route ~> check {
          status shouldEqual result.status
          headers should contain allElementsOf responseHeaders
        }
      }
    }

    "keep validator defaults on successful GET, HEAD, PATCH, and DELETE responses" in {
      for (method <- List(HttpMethods.GET, HttpMethods.HEAD, HttpMethods.PATCH, HttpMethods.DELETE)) {
        HttpRequest(method = method, uri = "/report") ~> taggedAndTimestamped ~> check {
          status shouldEqual OK
          headers should contain theSameElementsAs responseHeaders
        }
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

    "ignore an If-Unmodified-Since or If-Modified-Since value of `0`, which is not an HTTP-date" in {
      // RFC 9110 sections 13.1.3 and 13.1.4: such a field is ignored. Use the header as the parser models it.
      def parsed(name: String): HttpHeader = HttpHeader.parse(name, "0") match {
        case HttpHeader.ParsingResult.Ok(header, _) => header
        case other                                  => fail(s"Unexpected parsing result $other")
      }
      for (request <- Seq(Get(), Put())) {
        request ~> addHeader(parsed("If-Unmodified-Since")) ~> taggedAndTimestamped ~> check {
          status shouldEqual OK
        }
        request ~> addHeader(parsed("If-Unmodified-Since")) ~> timestampedOnly ~> check {
          status shouldEqual OK
        }
        request ~> addHeader(parsed("If-Modified-Since")) ~> timestampedOnly ~> check {
          status shouldEqual OK
        }
      }
      // a valid date before the modification date still fails the precondition
      Put() ~> `If-Unmodified-Since`(DateTime.MinValue) ~> timestampedOnly ~> check {
        status shouldEqual PreconditionFailed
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

    "ignore If-Unmodified-Since if If-Match is `*` and no ETag was supplied" in {
      val stale = `If-Unmodified-Since`(timestamp - 1000)

      // Control: without If-Match the date decides.
      Put() ~> stale ~> timestampedOnly ~> check {
        status shouldEqual PreconditionFailed
      }
      Put() ~> `If-Match`.`*` ~> stale ~> timestampedOnly ~> check {
        status shouldEqual OK
        headers shouldEqual Nil
      }
      Get() ~> `If-Match`.`*` ~> stale ~> timestampedOnly ~> check {
        status shouldEqual OK
        headers should contain theSameElementsAs List(`Last-Modified`(timestamp))
      }
      // The later steps still run.
      Get() ~> `If-Match`.`*` ~> stale ~> ifModifiedSince ~> timestampedOnly ~> check {
        status shouldEqual NotModified
      }
      Put() ~> `If-Match`.`*` ~> stale ~> `If-None-Match`.`*` ~> timestampedOnly ~> check {
        status shouldEqual PreconditionFailed
      }
      // A concrete tag list cannot be evaluated without an ETag, so the date still decides.
      Put() ~> `If-Match`(EntityTag("v1")) ~> stale ~> timestampedOnly ~> check {
        status shouldEqual PreconditionFailed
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

    "ignore an unsatisfiable resume range when the representation's date has changed over HTTP/1.1" in {
      val oldDate = DateTime(2024, 1, 2, 3, 4, 5)
      val newDate = DateTime(2024, 1, 3, 3, 4, 5)
      def revision(date: DateTime, content: String): Route =
        conditional(date) { withRangeSupport { complete(content) } }

      // Each revision has a distinct modification second and no ETag, so its date is a strong validator.
      val current = new java.util.concurrent.atomic.AtomicReference(revision(oldDate, "ABCDEFGHIJ"))
      val route: Route = ctx => current.get()(ctx)
      val host = "127.0.0.1"
      val http = pekko.http.scaladsl.Http()
      val binding = http.newServerAt(host, 0).bind(route).futureValue
      try {
        val get = Get(s"http://$host:${binding.localAddress.getPort}/revision")
        def fetch(headers: HttpHeader*): (HttpResponse, String) = {
          val response = http.singleRequest(get.withHeaders(headers.toList)).futureValue
          val body = response.entity.toStrict(testKitSettings.DefaultTimeout.duration).futureValue.data.utf8String
          response.protocol shouldBe HttpProtocols.`HTTP/1.1`
          (response, body)
        }

        val (first, prefix) = fetch(Range(ByteRange(0, 4)))
        first.status shouldBe PartialContent
        first.header[`Content-Range`].map(_.value) shouldBe Some("bytes 0-4/10")
        first.header[ETag] shouldBe None
        prefix shouldBe "ABCDE"
        val original = first.header[`Last-Modified`].getOrElse(fail("Missing original Last-Modified")).date
        original shouldBe oldDate

        current.set(revision(newDate, "xyz"))
        val resume = Range(ByteRange.fromOffset(5))
        // RFC 9110 section 13.1.5: a stale If-Range makes the range irrelevant, even if it is now unsatisfiable.
        val (replacement, fullBody) = fetch(resume, `If-Range`(original))
        replacement.status shouldBe OK
        replacement.header[`Content-Range`] shouldBe None
        replacement.header[ETag] shouldBe None
        fullBody shouldBe "xyz"
        val updated = replacement.header[`Last-Modified`].getOrElse(fail("Missing updated Last-Modified")).date
        updated shouldBe newDate

        val (unsatisfied, _) = fetch(resume, `If-Range`(updated))
        unsatisfied.status shouldBe RangeNotSatisfiable
        unsatisfied.header[`Content-Range`].map(_.value) shouldBe Some("bytes */3")
      } finally binding.unbind().futureValue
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

    "ignore Range and If-Range for transparent HEAD without removing either request header" in {
      val observed = TestProbe()
      val range = Range(ByteRange(2, 4))
      val stale = `If-Range`(EntityTag("old"))
      val route = get {
        conditional(tag) {
          withRangeSupport {
            extractRequest { request =>
              observed.ref ! ((request.method, request.header[Range], request.header[`If-Range`]))
              complete("ABCDEFGHIJ")
            }
          }
        }
      }

      val host = "127.0.0.1"
      val timeout = 3.seconds.dilated
      val settings = ServerSettings(system).withEnableHttp2(false).withTransparentHeadRequests(true)
      val handler = Route.toFunction(route)
      val binding = Http().newServerAt(host, 0).withSettings(settings)
        .bind(handler).awaitResult(timeout)
      val path = "/revision"

      try {
        val requests = List(
          HttpRequest(HttpMethods.HEAD, path, headers = List(range)),
          HttpRequest(HttpMethods.HEAD, path, headers = List(range, stale)),
          HttpRequest(HttpMethods.GET, path, headers = List(range)),
          HttpRequest(HttpMethods.GET, path, headers = List(range, stale)))

        val responses = Source(requests)
          .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
          .mapAsync(1) { response =>
            response.protocol shouldBe HttpProtocols.`HTTP/1.1`
            response.header[`Accept-Ranges`] shouldBe Some(`Accept-Ranges`(RangeUnits.Bytes))
            response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map { body =>
              (response.status, response.entity.contentLengthOption, response.header[`Content-Range`].map(_.value),
                body.utf8String)
            }
          }
          .runWith(Sink.seq)

        responses.awaitResult(timeout) shouldBe Seq(
          (OK, Some(10L), None, ""),
          (OK, Some(10L), None, ""),
          (PartialContent, Some(3L), Some("bytes 2-4/10"), "CDE"),
          (OK, Some(10L), None, "ABCDEFGHIJ"))

        observed.expectMsg((HttpMethods.GET, Some(range), None))
        observed.expectMsg((HttpMethods.GET, Some(range), Some(stale)))
        observed.expectMsg((HttpMethods.GET, Some(range), None))
        observed.expectMsg((HttpMethods.GET, None, Some(stale)))
      } finally binding.terminate(1.second.dilated).awaitResult(timeout)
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

    "ignore Range when only the opaque tag matches If-Range over HTTP/1.1" in {
      val partial = withRangeSupport { complete("ABCDEFGHIJ") }
      val strongRoute = conditional(EntityTag("resume-v1")) { partial }
      val weakRoute = conditional(EntityTag("resume-v1", weak = true)) { partial }
      val useWeakTag = new java.util.concurrent.atomic.AtomicBoolean(false)
      val route: Route = context => (if (useWeakTag.get()) weakRoute else strongRoute) (context)

      val timeout = scala.concurrent.duration.FiniteDuration(5, java.util.concurrent.TimeUnit.SECONDS)
      def await[T](result: scala.concurrent.Future[T]): T = scala.concurrent.Await.result(result, timeout)
      val http = pekko.http.scaladsl.Http()
      val binding = await(http.newServerAt("127.0.0.1", 0).bind(route))
      try {
        val uri = Uri(s"http://127.0.0.1:${binding.localAddress.getPort}/revision")
        def fetch(headers: HttpHeader*): (HttpResponse, String) = {
          val response = await(http.singleRequest(HttpRequest(uri = uri, headers = headers.toList)))
          val body = await(response.entity.toStrict(timeout)).data.utf8String
          response.protocol shouldBe HttpProtocols.`HTTP/1.1`
          (response, body)
        }

        val (initial, firstBytes) = fetch(Range(ByteRange(0, 1)))
        initial.status shouldBe PartialContent
        initial.header[`Content-Range`].map(_.value) shouldBe Some("bytes 0-1/10")
        firstBytes shouldBe "AB"
        val validator = initial.header[ETag].getOrElse(fail("Expected a strong ETag on the partial response"))
        validator.value shouldBe "\"resume-v1\""

        val range = Range(ByteRange(2, 4))
        val ifRange = `If-Range`(validator.etag)
        val (continued, nextBytes) = fetch(range, ifRange)
        continued.status shouldBe PartialContent
        continued.header[ETag] shouldBe Some(validator)
        continued.header[`Content-Range`].map(_.value) shouldBe Some("bytes 2-4/10")
        nextBytes shouldBe "CDE"

        // RFC 9110 sections 8.8.3.2 and 13.1.5: the same opaque tag is not a strong match if it is now weak.
        useWeakTag.set(true)
        val (restarted, allBytes) = fetch(range, ifRange)
        restarted.status shouldBe OK
        restarted.header[ETag].map(_.value) shouldBe Some("W/\"resume-v1\"")
        restarted.header[`Content-Range`] shouldBe None
        allBytes shouldBe "ABCDEFGHIJ"
      } finally scala.concurrent.Await.result(binding.terminate(timeout), timeout + timeout)
    }

    "ignore `If-Match` if the ETag is omitted" in {
      Get() ~> `If-Match`(EntityTag("old")) ~> timestampedOnly ~> check {
        status shouldEqual OK
        headers should contain theSameElementsAs (List(`Last-Modified`(timestamp)))
      }
      // Existing routes that nest conditional(lastModified) around an inner conditional(eTag) keep working.
      val nestedRoute = conditional(timestamp) { conditional(tag) { completeOk } }
      Put() ~> `If-Match`(tag) ~> nestedRoute ~> check {
        status shouldEqual OK
        header[ETag] shouldBe None
        header[`Last-Modified`] shouldBe None
      }
    }

    "evaluate a concrete If-Match before the date on conditionalWithoutEntityTag GET over HTTP/1.1" in {
      implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(5.seconds.dilated)
      val lastModified = DateTime(2024, 6, 3)
      val request = Get("/report").addHeader(RawHeader("If-Unmodified-Since", "Mon, 03 Jun 2024 00:00:00 GMT"))
      val reads = new java.util.concurrent.atomic.AtomicInteger(0)
      val report: Route = context => {
        val _ = reads.incrementAndGet()
        complete("Date-only report")(context)
      }
      val route = extractRequest { parsed =>
        parsed.header[`If-Unmodified-Since`] shouldBe Some(`If-Unmodified-Since`(lastModified))
        conditionalWithoutEntityTag(lastModified) { report }
      }

      request ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual OK
        header[`Last-Modified`] shouldBe Some(`Last-Modified`(lastModified))
        header[ETag] shouldBe None
        responseAs[String] shouldEqual "Date-only report"
      }
      request.addHeader(RawHeader("If-Match", "\"previous\"")) ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual PreconditionFailed
        responseEntity.discardBytes().future.futureValue shouldBe pekko.Done
        reads.get() shouldBe 1
      }
    }

    "evaluate a concrete and wildcard If-Match on conditionalWithoutEntityTag PUT and DELETE over HTTP/1.1" in {
      implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(5.seconds.dilated)
      val lastModified = DateTime(2024, 6, 3)
      val writes = new java.util.concurrent.atomic.AtomicInteger(0)
      val writeRoute = conditionalWithoutEntityTag(lastModified) {
        context =>
          val _ = writes.incrementAndGet()
          complete("written")(context)
      }

      Put("/report", HttpEntity("replacement")).withHeaders(
        RawHeader("If-Unmodified-Since", "Mon, 03 Jun 2024 00:00:00 GMT"),
        RawHeader("If-Match", "\"v1\"")) ~!> writeRoute ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual PreconditionFailed
        responseEntity.discardBytes().future.futureValue shouldBe pekko.Done
        writes.get() shouldBe 0
      }

      Delete("/report").withHeaders(
        RawHeader("If-Unmodified-Since", "Mon, 03 Jun 2024 00:00:00 GMT"),
        RawHeader("If-Match", "\"v1\"")) ~!> writeRoute ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual PreconditionFailed
        responseEntity.discardBytes().future.futureValue shouldBe pekko.Done
        writes.get() shouldBe 0
      }

      // RFC 9110 §§13.1.1 and 13.2.2: If-Match: * matches the existing date-only representation
      // and takes precedence over a stale If-Unmodified-Since.
      Put("/report", HttpEntity("replacement")).withHeaders(
        RawHeader("If-Unmodified-Since", "Sun, 02 Jun 2024 00:00:00 GMT"),
        RawHeader("If-Match", "*")) ~!> writeRoute ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual OK
        header[`Last-Modified`] shouldBe None
        responseAs[String] shouldEqual "written"
        writes.get() shouldBe 1
      }
    }

    "ignore a concrete If-Match when neither an ETag nor a modification date is known" in {
      for (method <- List(HttpMethods.GET, HttpMethods.PUT)) {
        HttpRequest(method = method, headers = List(`If-Match`(EntityTag("old")))) ~>
        conditional(None, None) { completeOk }                                     ~> check {
          status shouldEqual OK
          headers shouldEqual Nil
        }
      }
    }

    for (method <- List(HttpMethods.GET, HttpMethods.HEAD, HttpMethods.PUT, HttpMethods.PATCH, HttpMethods.DELETE,
        HttpMethods.POST)) {
      s"return PreconditionFailed without invoking the inner route for ${method.value} with a concrete If-Match on conditionalWithoutEntityTag" in {
        val invoked = new java.util.concurrent.atomic.AtomicInteger(0)
        val route = conditionalWithoutEntityTag(timestamp) { context =>
          val _ = invoked.incrementAndGet()
          completeOk(context)
        }
        val request = HttpRequest(method = method, headers = List(`If-Match`(EntityTag("v1")), ifUnmodifiedSince))
        request ~> route ~> check {
          status shouldEqual PreconditionFailed
          headers shouldEqual Nil
          invoked.get() shouldBe 0
        }
      }

      s"allow ${method.value} with wildcard If-Match on conditionalWithoutEntityTag and skip If-Unmodified-Since" in {
        val staleDate = `If-Unmodified-Since`(timestamp - 1000)
        val request = HttpRequest(method = method, headers = List(`If-Match`.`*`, staleDate))
        request ~> conditionalWithoutEntityTag(timestamp) { completeOk } ~> check {
          status shouldEqual OK
          if (method == HttpMethods.PUT) header[`Last-Modified`] shouldBe None
          else header[`Last-Modified`] shouldEqual Some(`Last-Modified`(timestamp))
        }
      }
    }

    for (method <- List(HttpMethods.GET, HttpMethods.HEAD, HttpMethods.PUT, HttpMethods.DELETE)) {
      s"continue to If-None-Match after wildcard If-Match on conditionalWithoutEntityTag ${method.value}" in {
        val request = HttpRequest(method = method, headers = List(`If-Match`.`*`, `If-None-Match`.`*`))
        request ~> conditionalWithoutEntityTag(timestamp) { completeOk } ~> check {
          if (method == HttpMethods.GET || method == HttpMethods.HEAD) {
            status shouldEqual NotModified
            header[`Last-Modified`] shouldEqual Some(`Last-Modified`(timestamp))
          } else {
            status shouldEqual PreconditionFailed
            headers shouldEqual Nil
          }
        }
      }
    }

    "treat `If-Match` on QUERY like on GET if the ETag is omitted" in {
      val stale = `If-Unmodified-Since`(timestamp - 1000)
      for (method <- List(HttpMethods.GET, HttpMethods.QUERY)) withClue(s"${method.value}: ") {
        HttpRequest(method = method, headers = List(`If-Match`(EntityTag("old")))) ~> timestampedOnly ~> check {
          status shouldEqual OK
          headers should contain theSameElementsAs (List(`Last-Modified`(timestamp)))
        }
        // A concrete tag list is skipped, so the date still decides.
        HttpRequest(method = method, headers = List(`If-Match`(EntityTag("old")), stale)) ~> timestampedOnly ~> check {
          status shouldEqual PreconditionFailed
        }
        // The wildcard needs no ETag and takes precedence over the date.
        HttpRequest(method = method, headers = List(`If-Match`.`*`, stale)) ~> timestampedOnly ~> check {
          status shouldEqual OK
          headers should contain theSameElementsAs (List(`Last-Modified`(timestamp)))
        }
      }
    }

    "ignore `If-None-Match` if the ETag is omitted" in {
      Get() ~> `If-None-Match`(EntityTag("old")) ~> timestampedOnly ~> check {
        status shouldEqual OK
        headers should contain theSameElementsAs (List(`Last-Modified`(timestamp)))
      }
    }

    for (method <- List(HttpMethods.GET, HttpMethods.HEAD, HttpMethods.QUERY)) {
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

      s"ignore a future If-Modified-Since for ${method.value}" in {
        val future = `If-Modified-Since`(DateTime.now + 1.day.toMillis)
        HttpRequest(method = method, headers = List(future)) ~> timestampedOnly ~> check {
          status shouldEqual OK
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

    "ignore If-Modified-Since for an HTTP/1.1 GET with a concrete tag and no current ETag" in {
      val date = "Sun, 02 Feb 2020 12:00:00 GMT"
      val previousTag = "\"previous\""
      val since = RawHeader("If-Modified-Since", date)
      val tag = RawHeader("If-None-Match", previousTag)
      val observed = new java.util.concurrent.atomic.AtomicReference[Option[(Option[String], Option[String])]](None)
      val dateOnly = conditional(DateTime(2020, 2, 2, 12, 0, 0)) { complete("dated report") }
      val route = extractRequest { request =>
        val parsedDate = request.header[`If-Modified-Since`].map(_.value)
        val parsedTag = request.header[`If-None-Match`].map(_.value)
        observed.set(Some((parsedDate, parsedTag)))
        dateOnly
      }

      Get("/dated-report").withHeaders(since) ~!> route ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        observed.get() shouldBe Some((Some(date), None))
        status shouldBe NotModified
        headers.exists(_.is("etag")) shouldBe false
        responseEntity.isKnownEmpty shouldBe true
      }

      // RFC 9110 section 13.1.3 gives If-None-Match precedence even without a current ETag.
      Get("/dated-report").withHeaders(since, tag) ~!> route ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        observed.get() shouldBe Some((Some(date), Some(previousTag)))
        status shouldBe OK
        header[`Last-Modified`].map(_.value) shouldBe Some(date)
        headers.exists(_.is("etag")) shouldBe false
        responseAs[String] shouldBe "dated report"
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

    "ignore Range for a tag-form If-Range in conditionalWithoutEntityTag" in {
      val route = conditionalWithoutEntityTag(timestamp) { RangeDirectives.withRangeSupport { complete("0123456789") } }
      Get() ~> Range(ByteRange(0, 3)) ~> `If-Range`(EntityTag("v1")) ~> route ~> check {
        status shouldEqual OK
        responseAs[String] shouldEqual "0123456789"
      }
    }
  }

}
