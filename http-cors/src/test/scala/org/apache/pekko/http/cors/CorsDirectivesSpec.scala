/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.http.cors

import scala.concurrent.Await
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.cors.scaladsl.CorsRejection
import pekko.http.cors.scaladsl.model.{ HttpHeaderRange, HttpOriginMatcher }
import pekko.http.cors.scaladsl.settings.CorsSettings
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.server.{ Directives, Route }
import pekko.http.scaladsl.testkit.ScalatestRouteTest
import pekko.stream.scaladsl.Keep
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.testkit.TestDuration

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class CorsDirectivesSpec extends AnyWordSpec with Matchers with Directives with ScalatestRouteTest {
  import HttpMethods._

  import pekko.http.cors.scaladsl.CorsDirectives._

  val actual = "actual"
  val exampleOrigin = HttpOrigin("http://example.com")
  val exampleStatus = StatusCodes.Created

  val referenceSettings = CorsSettings("")

  // override config for the ActorSystem to test `cors()`
  override def testConfigSource: String =
    """
      |pekko.http.cors {
      |  allow-credentials = false
      |}
      |""".stripMargin

  def route(settings: CorsSettings, responseHeaders: Seq[HttpHeader] = Nil): Route =
    cors(settings) {
      complete(HttpResponse(exampleStatus, responseHeaders, HttpEntity(actual)))
    }

  "The cors() directive" should {
    "extract its settings from the actor system" in {
      val route = cors() {
        complete(HttpResponse(exampleStatus, Nil, HttpEntity(actual)))
      }

      Get() ~> Origin(exampleOrigin) ~> route ~> check {
        responseAs[String] shouldBe actual
        response.status shouldBe exampleStatus
        response.headers should contain theSameElementsAs Seq(
          Vary("Origin"),
          `Access-Control-Allow-Origin`.*)
      }
    }
  }

  "The cors(settings) directive" should {
    for {
      allowCredentials <- Seq(true, false)
      origin <- Seq(None, Some(Origin(exampleOrigin)), Some(Origin(HttpOrigin("https://other.example"))),
        Some(Origin(Seq.empty)))
    } {
      s"vary responses by Origin with credentials=$allowCredentials and origin=${origin.map(_.value)}" in {
        val request = origin.fold(Get())(o => Get().withHeaders(o))
        request ~> route(referenceSettings.withAllowCredentials(allowCredentials)) ~> check {
          response.status shouldBe exampleStatus
          response.headers.filter(_.is("vary")) shouldBe Seq(Vary("Origin"))
        }
      }
    }

    for {
      (existing, expectOriginAdded) <- Seq(
        (Seq(RawHeader("Vary", "Accept-Encoding")), true),
        (Seq(RawHeader("Vary", "origin")), false),
        (Seq(RawHeader("Vary", "*")), false),
        (Seq(RawHeader("Vary", "Accept-Encoding, oRiGiN")), false),
        (Seq(RawHeader("Vary", "Accept-Encoding"), RawHeader("Vary", "Origin")), false),
        (Seq(RawHeader("Vary", "Accept-Encoding"), RawHeader("Vary", "*")), false),
        (Seq(Vary("Accept-Encoding"), RawHeader("vary", "Accept")), true),
        (Seq(Vary("Accept-Encoding"), RawHeader("vary", "oRiGiN")), false),
        (Seq(Vary("*"), RawHeader("Vary", "Accept-Encoding")), false),
        (Seq(Vary("Origin"), RawHeader("Vary", "bad name")), true),
        (Seq(Vary("*"), RawHeader("Vary", "bad name")), true),
        (Seq(RawHeader("Vary", "bad name, Origin")), true))
    } {
      s"preserve $existing and add a modeled Vary: Origin only when needed" in {
        Get() ~> Origin(exampleOrigin) ~> route(referenceSettings, existing) ~> check {
          val expected = if (expectOriginAdded) Vary("Origin") +: existing else existing
          response.headers.filter(_.is("vary")) shouldBe expected
        }
      }
    }

    "vary a completed alternative inside cors" in {
      Get() ~> cors(referenceSettings) { reject ~ complete(actual) } ~> check {
        responseAs[String] shouldBe actual
        response.headers should contain(Vary("Origin"))
      }
    }

    "leave a completed alternative outside cors unchanged" in {
      Get() ~> (cors(referenceSettings) { reject } ~ complete(actual)) ~> check {
        responseAs[String] shouldBe actual
        response.headers.filter(_.is("vary")) shouldBe empty
      }
    }

    "preserve generic response headers apart from Vary when not strict" in {
      val settings = referenceSettings
      val responseHeaders = Seq(Host("my-host"), `Access-Control-Max-Age`(60))
      Get() ~> {
        route(settings, responseHeaders)
      } ~> check {
        responseAs[String] shouldBe actual
        response.status shouldBe exampleStatus
        // Existing response headers are untouched, including the CORS-related ones.
        response.headers shouldBe Vary("Origin") +: responseHeaders
      }
    }

    "reject requests without Origin header when strict" in {
      val settings = referenceSettings.withAllowGenericHttpRequests(false)
      Get() ~> {
        route(settings)
      } ~> check {
        rejection shouldBe CorsRejection(CorsRejection.Malformed)
      }
    }

    "accept actual requests with a single Origin" in {
      val settings = referenceSettings
      Get() ~> Origin(exampleOrigin) ~> {
        route(settings)
      } ~> check {
        responseAs[String] shouldBe actual
        response.status shouldBe exampleStatus
        response.headers should contain theSameElementsAs Seq(
          Vary("Origin"),
          `Access-Control-Allow-Origin`(exampleOrigin),
          `Access-Control-Allow-Credentials`(true))
      }
    }

    "reject an actual request listing a disallowed origin next to an allowed one" in {
      val settings = referenceSettings.withAllowedOrigins(HttpOriginMatcher(exampleOrigin))
      val disallowedOrigin = HttpOrigin("http://evil.com")

      // the response echoes back every origin given, so accepting because one of them matches would echo the
      // disallowed origin back to the caller
      Get() ~> Origin(Seq(exampleOrigin, disallowedOrigin)) ~> {
        route(settings)
      } ~> check {
        rejection shouldBe CorsRejection(CorsRejection.InvalidOrigin(Seq(exampleOrigin, disallowedOrigin)))
      }
    }

    "accept pre-flight requests with a null origin when allowed-origins = `*`" in {
      val settings = referenceSettings
      Options() ~> Origin(Seq.empty) ~> `Access-Control-Request-Method`(GET) ~> {
        route(settings)
      } ~> check {
        status shouldBe StatusCodes.OK
        response.headers should contain theSameElementsAs Seq(
          Vary("Origin"),
          `Access-Control-Allow-Origin`.`null`,
          `Access-Control-Allow-Methods`(settings.allowedMethods),
          `Access-Control-Max-Age`(1800),
          `Access-Control-Allow-Credentials`(true))
      }
    }

    "reject pre-flight requests with a null origin when allowed-origins != `*`" in {
      val settings = referenceSettings.withAllowedOrigins(HttpOriginMatcher(exampleOrigin))
      Options() ~> Origin(Seq.empty) ~> `Access-Control-Request-Method`(GET) ~> {
        route(settings)
      } ~> check {
        rejection shouldBe CorsRejection(CorsRejection.InvalidOrigin(Seq.empty))
      }
    }

    "accept actual requests with a null Origin" in {
      val settings = referenceSettings
      Get() ~> Origin(Seq.empty) ~> {
        route(settings)
      } ~> check {
        responseAs[String] shouldBe actual
        response.status shouldBe exampleStatus
        response.headers should contain theSameElementsAs Seq(
          Vary("Origin"),
          `Access-Control-Allow-Origin`.`null`,
          `Access-Control-Allow-Credentials`(true))
      }
    }

    "accept actual requests with an Origin matching an allowed subdomain" in {
      val subdomainMatcher = HttpOriginMatcher(HttpOrigin("http://*.example.com"))
      val subdomainOrigin = HttpOrigin("http://sub.example.com")

      val settings = referenceSettings.withAllowedOrigins(subdomainMatcher)
      Get() ~> Origin(subdomainOrigin) ~> {
        route(settings)
      } ~> check {
        responseAs[String] shouldBe actual
        response.status shouldBe exampleStatus
        response.headers should contain theSameElementsAs Seq(
          Vary("Origin"),
          `Access-Control-Allow-Origin`(subdomainOrigin),
          `Access-Control-Allow-Credentials`(true))
      }
    }

    "return `Access-Control-Allow-Origin: *` to actual request only when credentials are not allowed" in {
      val settings = referenceSettings.withAllowCredentials(false)
      Get() ~> Origin(exampleOrigin) ~> {
        route(settings)
      } ~> check {
        responseAs[String] shouldBe actual
        response.status shouldBe exampleStatus
        response.headers shouldBe Seq(
          Vary("Origin"),
          `Access-Control-Allow-Origin`.*)
      }
    }

    "return `Access-Control-Expose-Headers` to actual request with all the exposed headers in the settings" in {
      val exposedHeaders = Seq("X-a", "X-b", "X-c")
      val settings = referenceSettings.withExposedHeaders(exposedHeaders)
      Get() ~> Origin(exampleOrigin) ~> {
        route(settings)
      } ~> check {
        responseAs[String] shouldBe actual
        response.status shouldBe exampleStatus
        response.headers shouldBe Seq(
          Vary("Origin"),
          `Access-Control-Allow-Origin`(exampleOrigin),
          `Access-Control-Expose-Headers`(exposedHeaders),
          `Access-Control-Allow-Credentials`(true))
      }
    }

    "remove CORS-related headers from the original response before adding the new ones" in {
      val settings = referenceSettings.withExposedHeaders(Seq("X-good"))
      val responseHeaders = Seq(
        Host("my-host"), // untouched
        `Access-Control-Allow-Origin`("http://bad.com"), // replaced
        `Access-Control-Expose-Headers`("X-bad"), // replaced
        `Access-Control-Allow-Credentials`(false), // replaced
        `Access-Control-Allow-Methods`(HttpMethods.POST), // removed
        `Access-Control-Allow-Headers`("X-bad"), // removed
        `Access-Control-Max-Age`(60) // removed
      )
      Get() ~> Origin(exampleOrigin) ~> {
        route(settings, responseHeaders)
      } ~> check {
        responseAs[String] shouldBe actual
        response.status shouldBe exampleStatus
        response.headers should contain theSameElementsAs Seq(
          Vary("Origin"),
          `Access-Control-Allow-Origin`(exampleOrigin),
          `Access-Control-Expose-Headers`("X-good"),
          `Access-Control-Allow-Credentials`(true),
          Host("my-host"))
      }
    }

    "accept valid pre-flight requests" in {
      val settings = referenceSettings
      Options() ~> Origin(exampleOrigin) ~> `Access-Control-Request-Method`(GET) ~> {
        route(settings)
      } ~> check {
        response.entity shouldBe HttpEntity.Empty
        status shouldBe StatusCodes.OK
        response.headers should contain theSameElementsAs Seq(
          Vary("Origin"),
          `Access-Control-Allow-Origin`(exampleOrigin),
          `Access-Control-Allow-Methods`(settings.allowedMethods),
          `Access-Control-Max-Age`(1800),
          `Access-Control-Allow-Credentials`(true))
      }
    }

    for (connection <- Seq(None, Some(Connection("keep-alive")), Some(Connection("close")))) {
      val close = connection.exists(_.hasClose)
      val connectionDescription = connection.fold("no Connection header")(header => s"Connection: ${header.value}")
      val expectation = if (close) "close an HTTP/1.1 connection" else "keep an HTTP/1.1 connection usable"

      s"$expectation after a pre-flight request with $connectionDescription" in {
        val timeout = 3.seconds.dilated
        val host = "127.0.0.1"
        val settings = referenceSettings.withAllowedOrigins(HttpOriginMatcher(exampleOrigin))
        val binding = Await.result(Http().newServerAt(host, 0).bind(cors(settings) {
            get { complete(actual) }
          }), timeout)

        try {
          val (requests, responses) = TestSource[HttpRequest]()
            .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
            .toMat(TestSink[HttpResponse]())(Keep.both)
            .run()

          try {
            responses.request(1)
            requests.sendNext(HttpRequest(OPTIONS,
              headers = Seq(Origin(exampleOrigin), `Access-Control-Request-Method`(GET)) ++ connection))

            val preflight = responses.expectNext()
            preflight.protocol shouldBe HttpProtocols.`HTTP/1.1`
            preflight.status shouldBe StatusCodes.OK
            preflight.entity.isKnownEmpty shouldBe true
            preflight.header[`Access-Control-Allow-Origin`] shouldBe Some(`Access-Control-Allow-Origin`(exampleOrigin))

            if (close) {
              preflight.header[Connection] shouldBe connection
              // Keep the request source open so completion must come from the connection.
              responses.expectComplete()
              requests.expectCancellation()
            } else {
              responses.request(1)
              requests.sendNext(HttpRequest(GET, headers = Seq(Origin(exampleOrigin))))

              val response = responses.expectNext()
              response.status shouldBe StatusCodes.OK
              response.header[`Access-Control-Allow-Origin`] shouldBe Some(`Access-Control-Allow-Origin`(exampleOrigin))
              Await.result(response.entity.toStrict(timeout), timeout).data.utf8String shouldBe actual

              requests.sendComplete()
              responses.expectComplete()
            }
          } finally responses.cancel()
        } finally Await.result(binding.unbind(), timeout)
      }
    }

    "accept actual requests with OPTION method" in {
      val settings = referenceSettings
      Options() ~> Origin(exampleOrigin) ~> {
        route(settings)
      } ~> check {
        responseAs[String] shouldBe actual
        response.status shouldBe exampleStatus
        response.headers should contain theSameElementsAs Seq(
          Vary("Origin"),
          `Access-Control-Allow-Origin`(exampleOrigin),
          `Access-Control-Allow-Credentials`(true))
      }
    }

    "reject actual requests with invalid origin" when {
      "the origin is null" in {
        val settings = referenceSettings.withAllowedOrigins(HttpOriginMatcher(exampleOrigin))
        Get() ~> Origin(Seq.empty) ~> {
          route(settings)
        } ~> check {
          rejection shouldBe CorsRejection(CorsRejection.InvalidOrigin(Seq.empty))
        }
      }
      "there is one origin" in {
        val settings = referenceSettings.withAllowedOrigins(HttpOriginMatcher(exampleOrigin))
        val invalidOrigin = HttpOrigin("http://invalid.com")
        Get() ~> Origin(invalidOrigin) ~> {
          route(settings)
        } ~> check {
          rejection shouldBe CorsRejection(CorsRejection.InvalidOrigin(Seq(invalidOrigin)))
        }
      }
    }

    "reject pre-flight requests with invalid origin" in {
      val settings = referenceSettings.withAllowedOrigins(HttpOriginMatcher(exampleOrigin))
      val invalidOrigin = HttpOrigin("http://invalid.com")
      Options() ~> Origin(invalidOrigin) ~> `Access-Control-Request-Method`(GET) ~> {
        route(settings)
      } ~> check {
        rejection shouldBe CorsRejection(CorsRejection.InvalidOrigin(Seq(invalidOrigin)))
      }
    }

    "reject pre-flight requests with invalid method" in {
      val settings = referenceSettings
      val invalidMethod = PATCH
      Options() ~> Origin(exampleOrigin) ~> `Access-Control-Request-Method`(invalidMethod) ~> {
        route(settings)
      } ~> check {
        rejection shouldBe CorsRejection(CorsRejection.InvalidMethod(invalidMethod))
      }
    }

    "reject pre-flight requests with invalid header" in {
      val settings = referenceSettings.withAllowedHeaders(HttpHeaderRange())
      val invalidHeader = "X-header"
      Options()                                       ~> Origin(exampleOrigin) ~> `Access-Control-Request-Method`(GET) ~>
      `Access-Control-Request-Headers`(invalidHeader) ~> {
        route(settings)
      } ~> check {
        rejection shouldBe CorsRejection(CorsRejection.InvalidHeaders(Seq(invalidHeader)))
      }
    }

    "reject pre-flight requests with request fields that cannot be parsed" in {
      val unparseableMethod = RawHeader("Access-Control-Request-Method", "BAD METHOD")
      val unparseableHeaders = RawHeader("Access-Control-Request-Headers", "X-Custom, Bad Header")
      for (requestFields <- Seq(
          Seq(unparseableMethod),
          Seq(unparseableHeaders),
          Seq(`Access-Control-Request-Method`(GET), unparseableHeaders)))
        Options().withHeaders(Origin(exampleOrigin) +: requestFields) ~> {
          route(referenceSettings)
        } ~> check {
          rejection shouldBe CorsRejection(CorsRejection.Malformed)
        }

      // only an OPTIONS request can be a pre-flight request
      Get().withHeaders(Origin(exampleOrigin), unparseableMethod) ~> {
        route(referenceSettings)
      } ~> check {
        responseAs[String] shouldBe actual
      }
    }

    "reject pre-flight requests with request fields that cannot be parsed when read from a connection" in {
      val timeout = 3.seconds.dilated
      val sealedRoute = handleRejections(corsRejectionHandler) { route(referenceSettings) }
      val binding = Await.result(Http().newServerAt("127.0.0.1", 0).bind(sealedRoute), timeout)
      try {
        for (requestFields <- Seq(
            Seq(RawHeader("Access-Control-Request-Method", "BAD METHOD")),
            Seq(`Access-Control-Request-Method`(GET),
              RawHeader("Access-Control-Request-Headers", "X-Custom, Bad Header")))) {
          val request = HttpRequest(OPTIONS, s"http://127.0.0.1:${binding.localAddress.getPort}/",
            Origin(exampleOrigin) +: requestFields)
          val response = Await.result(Http().singleRequest(request).flatMap(_.toStrict(timeout)), timeout)
          response.status shouldBe StatusCodes.BadRequest
          response.entity shouldBe HttpEntity("CORS: malformed request")
        }
      } finally Await.result(binding.unbind(), timeout)
    }

    "reject pre-flight requests with multiple origins" in {
      val settings = referenceSettings.withAllowGenericHttpRequests(false)
      Options() ~> Origin(exampleOrigin, exampleOrigin) ~> `Access-Control-Request-Method`(GET) ~> {
        route(settings)
      } ~> check {
        rejection shouldBe CorsRejection(CorsRejection.Malformed)
      }
    }
  }

  "the default rejection handler" should {
    val settings = referenceSettings
      .withAllowGenericHttpRequests(false)
      .withAllowedOrigins(HttpOriginMatcher(exampleOrigin))
      .withAllowedHeaders(HttpHeaderRange())
    val sealedRoute = handleRejections(corsRejectionHandler) { route(settings) }

    "handle the malformed request cause" in {
      Get() ~> {
        sealedRoute
      } ~> check {
        status shouldBe StatusCodes.BadRequest
        entityAs[String] shouldBe "CORS: malformed request"
      }
    }

    "handle a request with invalid origin" when {
      "the origin is null" in {
        Get() ~> Origin(Seq.empty) ~> {
          sealedRoute
        } ~> check {
          status shouldBe StatusCodes.BadRequest
          entityAs[String] shouldBe s"CORS: invalid origin 'null'"
        }
      }
      "there is one origin" in {
        Get() ~> Origin(HttpOrigin("http://invalid.com")) ~> {
          sealedRoute
        } ~> check {
          status shouldBe StatusCodes.BadRequest
          entityAs[String] shouldBe s"CORS: invalid origin 'http://invalid.com'"
        }
      }
      "there are two origins" in {
        Get() ~> Origin(HttpOrigin("http://invalid1.com"), HttpOrigin("http://invalid2.com")) ~> {
          sealedRoute
        } ~> check {
          status shouldBe StatusCodes.BadRequest
          entityAs[String] shouldBe s"CORS: invalid origin 'http://invalid1.com http://invalid2.com'"
        }
      }
    }

    "handle a pre-flight request with invalid method" in {
      Options() ~> Origin(exampleOrigin) ~> `Access-Control-Request-Method`(PATCH) ~> {
        sealedRoute
      } ~> check {
        status shouldBe StatusCodes.BadRequest
        entityAs[String] shouldBe s"CORS: invalid method 'PATCH'"
      }
    }

    "handle a pre-flight request with invalid headers" in {
      Options()                                      ~> Origin(exampleOrigin) ~> `Access-Control-Request-Method`(GET) ~>
      `Access-Control-Request-Headers`("X-a", "X-b") ~> {
        sealedRoute
      } ~> check {
        status shouldBe StatusCodes.BadRequest
        entityAs[String] shouldBe s"CORS: invalid headers 'X-a X-b'"
      }
    }

    "handle multiple CORS rejections" in {
      Options()                                      ~> Origin(HttpOrigin("http://invalid.com")) ~> `Access-Control-Request-Method`(PATCH) ~>
      `Access-Control-Request-Headers`("X-a", "X-b") ~> {
        sealedRoute
      } ~> check {
        status shouldBe StatusCodes.BadRequest
        entityAs[String] shouldBe
        s"CORS: invalid origin 'http://invalid.com', invalid method 'PATCH', invalid headers 'X-a X-b'"
      }
    }
  }
}
