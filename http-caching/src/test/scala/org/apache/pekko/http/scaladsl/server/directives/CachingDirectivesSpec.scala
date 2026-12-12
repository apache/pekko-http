/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2017-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.scaladsl.server.directives

import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.Future
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.caching.scaladsl.{ CachingSettings, LfuCacheSettings }
import pekko.http.impl.util._
import pekko.http.scaladsl.model.{ ContentType, ContentTypes, HttpEntity, HttpRequest, HttpResponse, Uri }
import pekko.http.scaladsl.model.HttpMethods.{ GET, QUERY }
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.model.headers.CacheDirectives._
import pekko.http.scaladsl.server.{ ExceptionHandler, RequestContext, RouteResult }
import pekko.http.scaladsl.server.Directives._
import pekko.http.scaladsl.testkit.ScalatestRouteTest
import pekko.testkit._
import pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class CachingDirectivesSpec extends AnyWordSpec with Matchers with ScalatestRouteTest with CachingDirectives {

  val simpleKeyer: PartialFunction[RequestContext, Uri] = {
    case r: RequestContext if r.request.method == GET => r.request.uri
  }

  val countingService = {
    var i = 0
    cache(routeCache, simpleKeyer) {
      complete {
        i += 1
        i.toString
      }
    }
  }
  val errorService = {
    var i = 0
    cache(routeCache, simpleKeyer) {
      complete {
        i += 1
        HttpResponse(500 + i)
      }
    }
  }

  "the cache directive" should {
    "return and cache the response of the first GET" in {
      Get() ~> countingService ~> check { responseAs[String] shouldEqual "1" }
    }
    "return the cached response for a second GET" in {
      Get() ~> countingService ~> check { responseAs[String] shouldEqual "1" }
    }
    "return the cached response also for HttpFailures on GETs" in {
      Get() ~> errorService ~> check { response shouldEqual HttpResponse(501) }
    }
    "not cache responses for PUTs" in {
      Put() ~> countingService ~> check { responseAs[String] shouldEqual "2" }
    }
    "not cache responses for GETs if the request contains a `Cache-Control: no-cache` header" in {
      Get() ~> addHeader(`Cache-Control`(`no-cache`)) ~> countingService ~> check { responseAs[String] shouldEqual "3" }
    }
    "not cache responses for GETs if the request contains a `Cache-Control: max-age=0` header" in {
      Get() ~> addHeader(`Cache-Control`(`max-age`(0))) ~> countingService ~> check {
        responseAs[String] shouldEqual "4"
      }
    }

    "bypass cached results for split and combined no-cache request fields over HTTP/1.1" in {
      val revision = new java.util.concurrent.atomic.AtomicReference("cached revision")
      val reads = new java.util.concurrent.atomic.AtomicInteger
      val route = cache(routeCache, simpleKeyer) {
        complete {
          val _ = reads.incrementAndGet()
          revision.get()
        }
      }
      val timeout = 5.seconds.dilated
      val http = pekko.http.scaladsl.Http()
      val binding = http.newServerAt("127.0.0.1", 0).bind(route).awaitResult(timeout)
      try {
        val uri = Uri(s"http://127.0.0.1:${binding.localAddress.getPort}/revision")
        def fetch(headers: RawHeader*): pekko.util.ByteString = {
          val response = http.singleRequest(Get(uri).withHeaders(headers.toList)).awaitResult(timeout)
          val body = response.entity.toStrict(timeout).awaitResult(timeout).data
          response.status.intValue shouldBe 200
          response.protocol.value shouldBe "HTTP/1.1"
          body
        }

        val cached = pekko.util.ByteString("cached revision")
        fetch() shouldBe cached
        revision.set("split revision")
        val maxAge = RawHeader("Cache-Control", "max-age=60")
        fetch(maxAge) shouldBe cached
        reads.get() shouldBe 1

        // RFC 9110 sections 5.2 and 5.3 give split and comma-combined Cache-Control the same field value.
        fetch(maxAge, RawHeader("Cache-Control", "no-cache")) shouldBe pekko.util.ByteString("split revision")
        reads.get() shouldBe 2

        revision.set("combined revision")
        fetch(RawHeader("Cache-Control", "max-age=60, no-cache")) shouldBe pekko.util.ByteString("combined revision")
        reads.get() shouldBe 3

        fetch() shouldBe cached
        reads.get() shouldBe 3
      } finally binding.terminate(timeout).awaitResult(timeout + timeout)
    }

    "key opted-in QUERY results by target, payload and declared media type" in {
      type Key = (Uri, ContentType, ByteString)
      val keyer: PartialFunction[RequestContext, Key] =
        Function.unlift { ctx =>
          ctx.request match {
            case HttpRequest(QUERY, uri, _, HttpEntity.Strict(contentType, data), _) =>
              Some((uri, contentType, data))
            case _ => None
          }
        }
      val misses = new AtomicInteger
      val cachedResults = routeCache[Key]
      val route = query {
        cache(cachedResults, keyer) {
          complete(misses.incrementAndGet().toString)
        }
      }
      val original = HttpRequest(QUERY, entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, "team=blue"))
      val differentBody = original.withEntity(HttpEntity(ContentTypes.`text/plain(UTF-8)`, "team=green"))
      val differentType =
        original.withEntity(HttpEntity(ContentTypes.`application/octet-stream`, ByteString("team=blue")))
      original                   ~> route ~> check { responseAs[String] shouldEqual "1" }
      original                   ~> route ~> check { responseAs[String] shouldEqual "1" }
      differentBody              ~> route ~> check { responseAs[String] shouldEqual "2" }
      differentType              ~> route ~> check { responseAs[String] shouldEqual "3" }
      original.withUri("/other") ~> route ~> check { responseAs[String] shouldEqual "4" }
    }

    "be transparent to exceptions thrown from its inner route" in {
      case object MyException extends SingletonException
      val myExceptionHandler = ExceptionHandler {
        case MyException => complete("Good")
      }

      Get() ~> handleExceptions(myExceptionHandler)(cache(routeCache, simpleKeyer) {
        _ => throw MyException // thrown directly
      }) ~> check { responseAs[String] shouldEqual "Good" }

      Get() ~> handleExceptions(myExceptionHandler)(cache(routeCache, simpleKeyer) {
        _.fail(MyException) // bubbling up
      }) ~> check { responseAs[String] shouldEqual "Good" }
    }
    "don't block cache when directive processing is slow" in {
      // Below we configure enough threads to run this blocking work load in parallel, so 100 times Thread.sleep(100) should still execute quickly
      // (creating threads will still take some time).
      // However, there was a bug where the directive is directly executed inside of `ConcurrentHashMap.computeIfAbsent`. When you block inside
      // of `computeIfAbsent` you will block hash map nodes and subsequent access to this node may run into the lock.
      // When done correctly, we immediate return a Future which is entered into the cache quickly and avoid this kind of locking.

      // small caches will have fewer nodes and will lock up with less concurrency
      val settings = CachingSettings(system).withLfuCacheSettings(LfuCacheSettings(system).withInitialCapacity(2))

      val route = cache(routeCache(settings), simpleKeyer) {
        get {
          path(IntNumber) { i =>
            // do some heavy work *before* returning a route
            Thread.sleep(100)
            complete("")
          }
        }
      }

      implicit val executor = system.dispatcher
      val routeFunc = RouteResult.routeToFunction(route)

      Future.traverse(1 to 1000) { i =>
        routeFunc(Get(s"/$i"))
      }.awaitResult(10.second.dilated)
    }
  }

  override def testConfigSource: String =
    """pekko.actor.default-dispatcher.fork-join-executor {
      |  parallelism-min = 1000
      |  parallelism-max = 1000
      |}
      |""".stripMargin
}
