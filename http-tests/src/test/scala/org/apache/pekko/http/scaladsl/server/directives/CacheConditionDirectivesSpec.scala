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

    "let a wildcard If-Match take precedence for a date-only PUT" in {
      val request = Put("/report", HttpEntity("updated report"))
      val stale = `If-Unmodified-Since`(timestamp - 1000)
      val updates = new java.util.concurrent.atomic.AtomicInteger(0)
      val update: Route = context => {
        updates.incrementAndGet()
        completeOk(context)
      }
      val route = conditional(timestamp) { update }

      request ~> stale ~> route ~> check {
        status shouldEqual PreconditionFailed
        updates.get() shouldBe 0
      }
      request ~> `If-Match`.`*` ~> stale ~> route ~> check {
        status shouldEqual OK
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
  }

}
