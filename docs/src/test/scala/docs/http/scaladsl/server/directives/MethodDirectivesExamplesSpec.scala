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

package docs.http.scaladsl.server.directives

import org.apache.pekko
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.{ Accept, `Accept-Query`, Allow, `Content-Location`, Location }
import pekko.http.scaladsl.server.Route
import pekko.http.scaladsl.server.RoutingSpec
import docs.CompileOnlySpec

class MethodDirectivesExamplesSpec extends RoutingSpec with CompileOnlySpec {

  "delete-method" in {
    // #delete-method
    val route = delete { complete("This is a DELETE request.") }

    // tests:
    Delete("/") ~> route ~> check {
      responseAs[String] shouldEqual "This is a DELETE request."
    }
    // #delete-method
  }

  "get-method" in {
    // #get-method
    val route = get { complete("This is a GET request.") }

    // tests:
    Get("/") ~> route ~> check {
      responseAs[String] shouldEqual "This is a GET request."
    }
    // #get-method
  }

  "head-method" in {
    // #head-method
    val route = head { complete("This is a HEAD request.") }

    // tests:
    Head("/") ~> route ~> check {
      responseAs[String] shouldEqual "This is a HEAD request."
    }
    // #head-method
  }

  "options-method" in {
    // #options-method
    val route = options { complete("This is an OPTIONS request.") }

    // tests:
    Options("/") ~> route ~> check {
      responseAs[String] shouldEqual "This is an OPTIONS request."
    }
    // #options-method
  }

  "patch-method" in {
    // #patch-method
    val route = patch { complete("This is a PATCH request.") }

    // tests:
    Patch("/", "patch content") ~> route ~> check {
      responseAs[String] shouldEqual "This is a PATCH request."
    }
    // #patch-method
  }

  "post-method" in {
    // #post-method
    val route = post { complete("This is a POST request.") }

    // tests:
    Post("/", "post content") ~> route ~> check {
      responseAs[String] shouldEqual "This is a POST request."
    }
    // #post-method
  }

  "put-method" in {
    // #put-method
    val route = put { complete("This is a PUT request.") }

    // tests:
    Put("/", "put content") ~> route ~> check {
      responseAs[String] shouldEqual "This is a PUT request."
    }
    // #put-method
  }

  "query-method" in {
    // #query-method
    val route = query { complete("This is a QUERY request.") }

    // tests:
    HttpRequest(method = HttpMethods.QUERY, uri = "/", entity = HttpEntity("query content")) ~> route ~> check {
      responseAs[String] shouldEqual "This is a QUERY request."
    }
    // #query-method
  }

  "query-media-negotiation" in {
    val supported = MediaTypes.`application/x-www-form-urlencoded`
    val advertised = `Accept-Query`(MediaRange(supported))
    val route = Route.seal(query {
      extractRequestEntity { incoming =>
        if (incoming.contentType.mediaType != supported)
          complete(HttpResponse(StatusCodes.UnsupportedMediaType, headers = List(advertised)))
        else
          formField("topic") {
            case "books" => complete("books")
            case _       => complete(StatusCodes.UnprocessableContent)
          }
      }
    })

    def request(entity: RequestEntity): HttpRequest =
      HttpRequest(method = HttpMethods.QUERY, uri = "/search", entity = entity)

    request(HttpEntity(ContentTypes.`application/json`, """{"topic":"books"}""")) ~> route ~> check {
      status shouldEqual StatusCodes.UnsupportedMediaType
      header[`Accept-Query`] shouldEqual Some(advertised)
    }
    request(FormData("limit" -> "10").toEntity) ~> route ~> check {
      status shouldEqual StatusCodes.BadRequest
    }
    val formContentType = FormData("topic" -> "books").toEntity.contentType
    request(HttpEntity(formContentType, pekko.util.ByteString("""{"topic":"books"}"""))) ~> route ~> check {
      status shouldEqual StatusCodes.BadRequest
    }
    request(FormData("topic" -> "unknown").toEntity) ~> route ~> check {
      status shouldEqual StatusCodes.UnprocessableContent
    }
    val valid = request(FormData("topic" -> "books").toEntity)
    valid.addHeader(Accept(MediaRange(MediaTypes.`application/json`))) ~> route ~> check {
      status shouldEqual StatusCodes.NotAcceptable
    }
    valid ~> route ~> check {
      status shouldEqual StatusCodes.OK
      responseAs[String] shouldEqual "books"
    }
  }

  "query-options-and-head-discovery" in {
    import HttpMethods._
    val advertised = `Accept-Query`(MediaTypes.`application/x-www-form-urlencoded`)
    val supported = Allow(OPTIONS, HEAD, QUERY)
    val route = path("search") {
      concat(
        options { respondWithHeader(supported) { complete(StatusCodes.OK) } },
        head { respondWithHeader(advertised) { complete(HttpResponse(StatusCodes.OK)) } },
        query { complete("books") })
    }

    Options("/search") ~> route ~> check {
      status shouldEqual StatusCodes.OK
      header[Allow] shouldEqual Some(supported)
    }
    Head("/search?topic=books") ~> route ~> check {
      status shouldEqual StatusCodes.OK
      header[`Accept-Query`] shouldEqual Some(advertised)
      response.entity shouldEqual HttpEntity.Empty
    }
  }

  "query-result-locations" in {
    val result = Uri("/results/books")
    val equivalent = Uri("/queries/books")
    val route = concat(
      path("search") {
        query {
          formField("topic") {
            case "books" =>
              complete(HttpResponse(headers = List(`Content-Location`(result), Location(equivalent)),
                entity = HttpEntity("books")))
            case _ => complete(StatusCodes.UnprocessableContent)
          }
        }
      },
      get {
        concat(
          path("results" / "books") { complete("books") },
          path("queries" / "books") { complete("books") })
      })

    HttpRequest(method = HttpMethods.QUERY, uri = "/search", entity = FormData("topic" -> "books").toEntity) ~>
    route                                                                                                    ~> check {
      status shouldEqual StatusCodes.OK
      header[`Content-Location`] shouldEqual Some(`Content-Location`(result))
      header[Location] shouldEqual Some(Location(equivalent))
      responseAs[String] shouldEqual "books"
    }
    Get(result) ~> route ~> check {
      status shouldEqual StatusCodes.OK
      responseAs[String] shouldEqual "books"
    }
    Get(equivalent) ~> route ~> check {
      status shouldEqual StatusCodes.OK
      responseAs[String] shouldEqual "books"
    }
  }

  "query-redirect-locations" in {
    val target = Uri("/new-search")
    val equivalent = Uri("/queries/books")
    val redirects: Seq[(StatusCodes.Redirection, Uri)] = Seq(
      StatusCodes.MovedPermanently -> target,
      StatusCodes.Found -> target,
      StatusCodes.TemporaryRedirect -> target,
      StatusCodes.PermanentRedirect -> target,
      StatusCodes.SeeOther -> equivalent)
    val request =
      HttpRequest(method = HttpMethods.QUERY, uri = "/search", entity = FormData("topic" -> "books").toEntity)

    for ((code, destination) <- redirects) {
      request ~> query { redirect(destination, code) } ~> check {
        status shouldEqual code
        header[Location] shouldEqual Some(Location(destination))
      }
    }
  }

  "method-example" in {
    // #method-example
    val route = method(HttpMethods.PUT) { complete("This is a PUT request.") }

    // tests:
    Put("/", "put content") ~> route ~> check {
      responseAs[String] shouldEqual "This is a PUT request."
    }

    Get("/") ~> Route.seal(route) ~> check {
      status shouldEqual StatusCodes.MethodNotAllowed
      responseAs[String] shouldEqual "HTTP method not allowed, supported methods: PUT"
    }
    // #method-example
  }

  "extractMethod-example" in {
    // #extractMethod-example
    val route =
      concat(
        get {
          complete("This is a GET request.")
        },
        extractMethod { method =>
          complete(s"This ${method.name} request, clearly is not a GET!")
        })

    // tests:
    Get("/") ~> route ~> check {
      responseAs[String] shouldEqual "This is a GET request."
    }

    Put("/") ~> route ~> check {
      responseAs[String] shouldEqual "This PUT request, clearly is not a GET!"
    }
    Head("/") ~> route ~> check {
      responseAs[String] shouldEqual "This HEAD request, clearly is not a GET!"
    }
    // #extractMethod-example
  }

  "overrideMethodWithParameter-0" in {
    // #overrideMethodWithParameter-0
    val route =
      overrideMethodWithParameter("method") {
        concat(
          get {
            complete("This looks like a GET request.")
          },
          post {
            complete("This looks like a POST request.")
          })
      }

    // tests:
    Get("/?method=POST") ~> route ~> check {
      responseAs[String] shouldEqual "This looks like a POST request."
    }
    Post("/?method=get") ~> route ~> check {
      responseAs[String] shouldEqual "This looks like a GET request."
    }

    Get("/?method=hallo") ~> route ~> check {
      status shouldEqual StatusCodes.NotImplemented
    }
    // #overrideMethodWithParameter-0
  }

}
