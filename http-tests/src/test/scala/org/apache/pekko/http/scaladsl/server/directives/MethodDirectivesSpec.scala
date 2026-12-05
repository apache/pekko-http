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

package org.apache.pekko.http.scaladsl.server.directives

import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util._
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpMethods, HttpRequest, StatusCodes }
import pekko.http.scaladsl.model.headers.Allow
import pekko.http.scaladsl.server._
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.scaladsl.Source
import pekko.testkit._

class MethodDirectivesSpec extends RoutingSpec {

  "get | put" should {
    lazy val getOrPut = (get | put) { completeOk }

    "block POST requests" in {
      Post() ~> getOrPut ~> check { handled shouldEqual false }
    }
    "include the allowed methods in a sealed 405 response" in {
      Post() ~> Route.seal(getOrPut) ~> check {
        status shouldEqual StatusCodes.MethodNotAllowed
        header[Allow].map(_.methods.toSet) shouldEqual Some(Set(HttpMethods.GET, HttpMethods.PUT))
      }
    }
    "let GET requests pass" in {
      Get() ~> getOrPut ~> check { response shouldEqual Ok }
    }
    "let PUT requests pass" in {
      Put() ~> getOrPut ~> check { response shouldEqual Ok }
    }
  }

  "a 405 response" should {
    import pekko.http.scaladsl.model.{ HttpMethod, HttpProtocols, HttpResponse }

    "preserve an explicitly empty Allow on an HTTP/1.1 405 response" in {
      val disabledResource = path("disabled") {
        respondWithHeader(Allow()) {
          complete(StatusCodes.MethodNotAllowed, "Resource temporarily disabled")
        }
      }

      Get("/disabled") ~!> disabledResource ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual StatusCodes.MethodNotAllowed
        headers.count(_.is("allow")) shouldEqual 1
        header[Allow].map(_.methods) shouldEqual Some(Seq.empty[HttpMethod])
        responseAs[String] shouldEqual "Resource temporarily disabled"
      }
    }

    "advertise HEAD only when the listener handles it transparently" in {
      val route =
        path("report") {
          get { complete("report") }
        } ~ path("declared") {
          get { complete("declared report") } ~ head { complete("") }
        } ~ path("submit") {
          put { complete("submitted") }
        } ~ path("disabled") {
          respondWithHeader(Allow()) { complete(StatusCodes.MethodNotAllowed) }
        }
      val handler = Route.toFunction(route)
      val settings = ServerSettings(system).withEnableHttp2(false)
      val timeout = 3.seconds.dilated
      val host = "127.0.0.1"

      def withListener(transparentHead: Boolean)(check: String => Unit): Unit = {
        val binding = Http().newServerAt(host, 0)
          .withSettings(settings.withTransparentHeadRequests(transparentHead))
          .bind(handler)
          .awaitResult(timeout)
        try check(s"http://$host:${binding.localAddress.getPort}")
        finally binding.terminate(1.second.dilated).awaitResult(timeout)
      }

      def request(method: HttpMethod, uri: String): HttpResponse =
        Http().singleRequest(HttpRequest(method, uri = uri)).awaitResult(timeout)

      def checkAllow(uri: String, methods: Set[HttpMethod]): Unit = {
        val response = request(HttpMethods.POST, uri)
        response.entity.discardBytes().future.awaitResult(timeout)
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        response.status shouldEqual StatusCodes.MethodNotAllowed
        response.headers.count(_.is("allow")) shouldEqual 1
        val allowed = response.header[Allow].getOrElse(fail("Expected a modeled Allow field")).methods
        allowed.size shouldEqual methods.size
        allowed.toSet shouldEqual methods
      }

      withListener(transparentHead = true) { base =>
        val response = request(HttpMethods.HEAD, s"$base/report")
        response.status shouldEqual StatusCodes.OK
        response.entity.toStrict(timeout).awaitResult(timeout).data.isEmpty shouldBe true
        checkAllow(s"$base/report", Set(HttpMethods.GET, HttpMethods.HEAD))
        checkAllow(s"$base/declared", Set(HttpMethods.GET, HttpMethods.HEAD))
        checkAllow(s"$base/submit", Set(HttpMethods.PUT))
        checkAllow(s"$base/disabled", Set.empty)
      }
      withListener(transparentHead = false) { base =>
        checkAllow(s"$base/report", Set(HttpMethods.GET))
      }
    }
  }

  "head" should {
    val headRoute = head {
      complete(HttpEntity.Default(
        ContentTypes.`application/octet-stream`,
        12345L,
        Source.empty))
    }

    "allow manual complete" in {
      Head() ~> headRoute ~> check {
        status shouldEqual StatusCodes.OK

        val lengthF = response._3.dataBytes.runFold(0)((c, _) => c + 1)
        val length = lengthF.futureValue
        length shouldEqual 0
      }
    }
  }

  "query" should {
    lazy val queryRoute = query { completeOk }

    "block GET requests" in {
      Get() ~> queryRoute ~> check { handled shouldEqual false }
    }
    "let QUERY requests pass" in {
      HttpRequest(method = HttpMethods.QUERY) ~> queryRoute ~> check { response shouldEqual Ok }
    }
  }

  "two failed `get` directives" should {
    "only result in a single Rejection" in {
      Put() ~> {
        get { completeOk } ~
        get { completeOk }
      } ~> check {
        rejections shouldEqual List(MethodRejection(HttpMethods.GET))
      }
    }
  }

  "overrideMethodWithParameter" should {
    "change the request method" in {
      Get("/?_method=put") ~> overrideMethodWithParameter("_method") {
        get { complete("GET") } ~
        put { complete("PUT") }
      } ~> check { responseAs[String] shouldEqual "PUT" }
    }
    "not affect the request when not specified" in {
      Get() ~> overrideMethodWithParameter("_method") {
        get { complete("GET") } ~
        put { complete("PUT") }
      } ~> check { responseAs[String] shouldEqual "GET" }
    }
    "complete with 501 Not Implemented when not a valid method" in {
      Get("/?_method=hallo") ~> overrideMethodWithParameter("_method") {
        get { complete("GET") } ~
        put { complete("PUT") }
      } ~> check { status shouldEqual StatusCodes.NotImplemented }
    }
  }

  "resource-local Allow" should {
    "advertise only the target resource's methods on HTTP/1.1 OPTIONS and a default 405" in {
      import pekko.http.scaladsl.model.HttpProtocols

      val route =
        path("report") {
          get { complete("report") } ~
          put { complete("updated report") } ~
          options {
            respondWithHeader(Allow(HttpMethods.GET, HttpMethods.PUT, HttpMethods.OPTIONS)) {
              complete("report capabilities")
            }
          }
        } ~ path("archive") {
          post { complete("archived report") }
        }
      val expectedMethods = Some(Set("GET", "PUT", "OPTIONS"))

      Options("/report") ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual StatusCodes.OK
        headers.count(_.is("allow")) shouldEqual 1
        header[Allow].map(_.methods.map(_.value).toSet) shouldEqual expectedMethods
        responseAs[String] shouldEqual "report capabilities"
      }
      Post("/report") ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual StatusCodes.MethodNotAllowed
        headers.count(_.is("allow")) shouldEqual 1
        header[Allow].map(_.methods.map(_.value).toSet) shouldEqual expectedMethods
        responseAs[String] should startWith("HTTP method not allowed")
      }
    }
  }

  "MethodRejections under a successful match" should {
    "be cancelled if the match happens after the rejection" in {
      Put() ~> {
        get { completeOk } ~
        put { reject(RequestEntityExpectedRejection) }
      } ~> check {
        rejections shouldEqual List(RequestEntityExpectedRejection)
      }
    }
    "be cancelled if the match happens after the rejection (example 2)" in {
      Put() ~> {
        (get & complete(Ok)) ~ (put & reject(RequestEntityExpectedRejection))
      } ~> check {
        rejections shouldEqual List(RequestEntityExpectedRejection)
      }
    }
    "be cancelled if the match happens before the rejection" in {
      Put() ~> {
        put { reject(RequestEntityExpectedRejection) } ~ get { completeOk }
      } ~> check {
        rejections shouldEqual List(RequestEntityExpectedRejection)
      }
    }
    "be cancelled if the match happens before the rejection (example 2)" in {
      Put() ~> {
        (put & reject(RequestEntityExpectedRejection)) ~ (get & complete(Ok))
      } ~> check {
        rejections shouldEqual List(RequestEntityExpectedRejection)
      }
    }
  }
}
