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
import pekko.http.scaladsl.model.{
  ContentType,
  ContentTypes,
  HttpCharsets,
  HttpEntity,
  HttpMethod,
  HttpMethods,
  HttpProtocols,
  HttpRequest,
  HttpResponse,
  MediaTypes,
  StatusCodes
}
import pekko.http.scaladsl.model.headers.Allow
import pekko.http.scaladsl.server._
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.scaladsl.Source
import pekko.testkit._
import pekko.util.ByteString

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

    "isolate transparent HEAD between two listeners using the same routing handler" in {
      val route =
        path("report") {
          // The path directive copies the context before this inner rejection handler sees it.
          Route.seal(get { complete("report") })
        } ~ path("declared") {
          get { complete("declared report") } ~ head { complete("") }
        } ~ path("submit") {
          put { complete("submitted") }
        } ~ path("disabled") {
          respondWithHeader(Allow()) { complete(StatusCodes.MethodNotAllowed) }
        } ~ path("manual") {
          respondWithHeader(Allow(HttpMethods.GET)) { complete(StatusCodes.MethodNotAllowed) }
        } ~ path("attributes") {
          get {
            extractRequest { incoming => complete(incoming.attributes.size.toString) }
          }
        }
      val handler = Route.toFunction(route)
      val settings = ServerSettings(system).withEnableHttp2(false).withRemoteAddressAttribute(false)
      val timeout = 3.seconds.dilated
      val host = "127.0.0.1"

      def withListener(transparentHead: Boolean)(check: String => Unit): Unit = {
        val binding = Http().newServerAt(host, 0)
          .withSettings(settings.withTransparentHeadRequests(transparentHead))
          .withMaterializer(materializer)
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

      withListener(transparentHead = true) { enabled =>
        withListener(transparentHead = false) { disabled =>
          checkAllow(s"$enabled/report", Set(HttpMethods.GET, HttpMethods.HEAD))
          checkAllow(s"$disabled/report", Set(HttpMethods.GET))
          checkAllow(s"$enabled/report", Set(HttpMethods.GET, HttpMethods.HEAD))
          checkAllow(s"$enabled/declared", Set(HttpMethods.GET, HttpMethods.HEAD))
          checkAllow(s"$enabled/submit", Set(HttpMethods.PUT))
          checkAllow(s"$enabled/disabled", Set.empty)
          checkAllow(s"$enabled/manual", Set(HttpMethods.GET))

          val transparentHead = request(HttpMethods.HEAD, s"$enabled/report")
          transparentHead.status shouldEqual StatusCodes.OK
          transparentHead.entity.toStrict(timeout).awaitResult(timeout).data shouldEqual ByteString.empty
          val ordinaryHead = request(HttpMethods.HEAD, s"$disabled/report")
          ordinaryHead.status shouldEqual StatusCodes.MethodNotAllowed
          ordinaryHead.entity.toStrict(timeout).awaitResult(timeout).data shouldEqual ByteString.empty

          for (base <- Seq(enabled, disabled)) {
            val inspected = request(HttpMethods.GET, s"$base/attributes")
            inspected.status shouldEqual StatusCodes.OK
            inspected.entity.toStrict(timeout).awaitResult(timeout).data.utf8String shouldEqual "0"
          }
        }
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

    "preserve GET representation metadata on a transparent HEAD over HTTP/1.1" in {
      implicit val serverSettings: ServerSettings =
        ServerSettings(system).withEnableHttp2(false).withTransparentHeadRequests(true)
      val contentType = ContentType(MediaTypes.`text/plain`, HttpCharsets.`UTF-16LE`)
      val route = path("report") {
        get { complete(HttpEntity(contentType, "café")) }
      }

      // RFC 9110 sections 8.6 and 9.3.2: HEAD has no body but can advertise the GET byte length.
      val getBytes = ByteString(0x63, 0, 0x61, 0, 0x66, 0, 0xE9, 0)
      for ((request, expectedBody) <- List(Get("/report") -> getBytes, Head("/report") -> ByteString.empty))
        withClue(s"${request.method.value} /report: ") {
          request ~!> route ~> check {
            response.protocol shouldBe HttpProtocols.`HTTP/1.1`
            status shouldBe StatusCodes.OK
            responseEntity.contentType.toString shouldBe "text/plain; charset=UTF-16LE"
            responseEntity.contentLengthOption shouldBe Some(8L)
            responseEntity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe expectedBody
          }
        }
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

class TransparentHeadMethodDirectivesSpec extends RoutingSpec {
  override def testConfigSource: String =
    super.testConfigSource + "\npekko.http.server.transparent-head-requests = on\n"

  "the default routing rejection handler" should {
    "advertise the same methods in the route testkit and over HTTP" in {
      val route = Route.seal(path("report") { get { completeOk } })

      def checkAllowedMethods(): Unit = {
        status shouldEqual StatusCodes.MethodNotAllowed
        header[Allow].map(_.methods) shouldEqual Some(Seq(HttpMethods.GET, HttpMethods.HEAD))
      }

      Post("/report")           ~> route ~> check { checkAllowedMethods() }
      Post("/report") ~!> route ~> check { checkAllowedMethods() }
    }
  }
}
