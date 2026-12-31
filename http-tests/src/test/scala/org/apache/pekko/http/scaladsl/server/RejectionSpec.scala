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

package org.apache.pekko.http.scaladsl.server

import scala.jdk.CollectionConverters._

import org.apache.pekko

class RejectionSpec extends RoutingSpec {

  "The Transformation Rejection" should {

    "map to and from Java" in {
      import pekko.http.javadsl.{ server => jserver }
      val rejections = List(RequestEntityExpectedRejection)
      val jrejections: java.lang.Iterable[jserver.Rejection] =
        rejections.asJava.asInstanceOf[java.lang.Iterable[jserver.Rejection]]
      val jresult = TransformationRejection(identity).getTransform.apply(jrejections)

      val result = jresult.asScala.map(r => r.asInstanceOf[Rejection])
      result should ===(rejections)
    }
  }

  "The UnsupportedRequestContentTypeRejection" should {
    "have the same hash code as an equal rejection" in {
      import pekko.http.scaladsl.model._
      def rejection = UnsupportedRequestContentTypeRejection(
        Set(MediaTypes.`image/png`), Some(ContentTypes.`application/json`))

      rejection should ===(rejection)
      rejection.hashCode should ===(rejection.hashCode)
      Set(rejection, rejection) should have size 1
    }
  }

  "RejectionHandler.default".which {
    import pekko.http.scaladsl.model._

    implicit def myRejectionHandler: RejectionHandler =
      RejectionHandler.default
        .mapRejectionResponse {
          case res @ HttpResponse(_, _, ent: HttpEntity.Strict, _) =>
            val message = ent.data.utf8String.replaceAll("\"", """\"""")
            res.withEntity(HttpEntity(ContentTypes.`application/json`, s"""{"rejection": "$message"}"""))

          case x => x // pass through all other types of responses
        }

    val route =
      Route.seal(
        path("hello") {
          complete("Hello there")
        } ~
        path("unsupported-content-type") {
          parameters("provide-content-type".as[Boolean], "provide-supported".as[Boolean]) {
            (provideContentType, provideSupported) =>
              val supported =
                if (provideSupported) Set[ContentTypeRange](MediaTypes.`image/jpeg`, MediaTypes.`image/png`)
                else Set.empty[ContentTypeRange]

              val contentType =
                if (provideContentType) Some[ContentType](MediaTypes.`image/gif`)
                else None

              reject(UnsupportedRequestContentTypeRejection(supported, contentType))
          }
        })

    "mapRejectionResponse" should {
      "not affect normal responses" in {
        Get("/hello") ~> route ~> check {
          status should ===(StatusCodes.OK)
          contentType should ===(ContentTypes.`text/plain(UTF-8)`)
          responseAs[String] should ===("""Hello there""")
        }
      }
      "alter rejection response" in {
        Get("/nope") ~> route ~> check {
          status should ===(StatusCodes.NotFound)
          contentType should ===(ContentTypes.`application/json`)
          responseAs[String] should ===("""{"rejection": "The requested resource could not be found."}""")
        }
      }
    }
    "list each supported value only once" in {
      import pekko.http.scaladsl.model.headers.HttpEncodings
      import pekko.http.scaladsl.server.ContentNegotiator.Alternative

      def message(rejections: Rejection*): String = {
        val route = handleRejections(RejectionHandler.default)(ctx => ctx.reject(rejections: _*))
        Get() ~> route ~> check(responseAs[String])
      }

      def contentTypes(supported: ContentTypeRange*) =
        UnsupportedRequestContentTypeRejection(supported.toSet, Some(ContentTypes.`text/plain(UTF-8)`))
      message(
        contentTypes(MediaTypes.`image/jpeg`),
        contentTypes(MediaTypes.`image/jpeg`),
        contentTypes(MediaTypes.`image/jpeg`, MediaTypes.`image/png`)) should ===(
        "The request's Content-Type [text/plain; charset=UTF-8] is not supported. Expected:\nimage/jpeg or image/png")

      val json = Alternative(ContentTypes.`application/json`)
      val text = Alternative(MediaTypes.`text/plain`)
      val textWithoutCharset = Alternative(ContentType.WithMissingCharset(MediaTypes.`text/plain`))
      message(
        UnacceptedResponseContentTypeRejection(Set(json)),
        UnacceptedResponseContentTypeRejection(Set(json, text)),
        UnacceptedResponseContentTypeRejection(Set(textWithoutCharset))) should ===(
        s"Resource representation is only available with these types:\n${json.format}\n${text.format}")

      message(
        UnacceptedResponseEncodingRejection(Set(HttpEncodings.gzip)),
        UnacceptedResponseEncodingRejection(Set(HttpEncodings.gzip, HttpEncodings.deflate))) should ===(
        "Resource representation is only available with these Content-Encodings:\ngzip\ndeflate")
    }
    "UnsupportedRequestContentTypeRejection" should {
      "format error message without contentType and supported ranges" in {
        Get("/unsupported-content-type?provide-content-type=false&provide-supported=false") ~> route ~> check {
          status should ===(StatusCodes.UnsupportedMediaType)
          contentType should ===(ContentTypes.`application/json`)
          responseAs[String] should ===("""{"rejection": "The request's Content-Type is not supported."}""")
        }
      }
      "format error message with contentType and without supported ranges" in {
        Get("/unsupported-content-type?provide-content-type=true&provide-supported=false") ~> route ~> check {
          status should ===(StatusCodes.UnsupportedMediaType)
          contentType should ===(ContentTypes.`application/json`)
          responseAs[String] should ===("""{"rejection": "The request's Content-Type [image/gif] is not supported."}""")
        }
      }
      "format error message without contentType and with supported ranges" in {
        Get("/unsupported-content-type?provide-content-type=false&provide-supported=true") ~> route ~> check {
          status should ===(StatusCodes.UnsupportedMediaType)
          contentType should ===(ContentTypes.`application/json`)
          responseAs[String] should ===(
            """|{"rejection": "The request's Content-Type is not supported. Expected:
               |image/jpeg or image/png"}""".stripMargin)
        }
      }
      "format error message with contentType and with supported ranges" in {
        Get("/unsupported-content-type?provide-content-type=true&provide-supported=true") ~> route ~> check {
          status should ===(StatusCodes.UnsupportedMediaType)
          contentType should ===(ContentTypes.`application/json`)
          responseAs[String] should ===(
            """|{"rejection": "The request's Content-Type [image/gif] is not supported. Expected:
               |image/jpeg or image/png"}""".stripMargin)
        }
      }
    }
  }

  "RejectionHandler.default, for an unsupported request Content-Type," should {
    import pekko.http.scaladsl.model._
    import pekko.http.scaladsl.model.headers.`Accept-Patch`
    import pekko.http.scaladsl.unmarshalling.{ FromRequestUnmarshaller, Unmarshaller }

    val jsonPatch = MediaTypes.`application/json-patch+json`
    val mergePatch = MediaTypes.`application/merge-patch+json`
    def document(supported: ContentTypeRange*): FromRequestUnmarshaller[String] =
      Unmarshaller.messageUnmarshallerFromEntityUnmarshaller(
        Unmarshaller.stringUnmarshaller.forContentTypes(supported: _*))

    val route =
      Route.seal(
        path("document") {
          (patch | post) {
            entity(document(jsonPatch)) { _ => complete("json-patch") } ~
            entity(document(mergePatch, jsonPatch)) { _ => complete("merge-patch") }
          }
        } ~
        path("rejected") {
          parameter("supported") { supported =>
            val ranges = supported match {
              case "none"    => Set.empty[ContentTypeRange]
              case "ranges"  => Set[ContentTypeRange](MediaRanges.`application/*`, MediaRanges.`*/*`)
              case "mixed"   => Set[ContentTypeRange](MediaRanges.`application/*`, jsonPatch)
              case "charset" => Set[ContentTypeRange](ContentType(MediaTypes.`text/plain`, HttpCharsets.`UTF-8`))
            }
            reject(UnsupportedRequestContentTypeRejection(ranges, None))
          }
        })

    val xmlDocument = HttpEntity(ContentTypes.`text/xml(UTF-8)`, "<patch/>")

    "list the supported media types in Accept-Patch when the request method is PATCH" in {
      Patch("/document", xmlDocument) ~> route ~> check {
        status should ===(StatusCodes.UnsupportedMediaType)
        response.headers should ===(List(`Accept-Patch`(jsonPatch, mergePatch)))
        responseAs[String] should startWith("The request's Content-Type [text/xml; charset=UTF-8] is not supported.")
      }
    }
    "send no Accept-Patch when the request method is not PATCH" in {
      Post("/document", xmlDocument) ~> route ~> check {
        status should ===(StatusCodes.UnsupportedMediaType)
        response.headers should ===(Nil)
      }
    }
    "send no Accept-Patch when no supported media type is known" in {
      for (supported <- Seq("none", "ranges"))
        Patch(s"/rejected?supported=$supported") ~> route ~> check {
          status should ===(StatusCodes.UnsupportedMediaType)
          response.headers should ===(Nil)
        }
    }
    "leave media ranges out of Accept-Patch" in {
      Patch("/rejected?supported=mixed") ~> route ~> check {
        status should ===(StatusCodes.UnsupportedMediaType)
        response.headers should ===(List(`Accept-Patch`(jsonPatch)))
      }
    }
    "name the charset in Accept-Patch when only one is supported" in {
      Patch("/rejected?supported=charset") ~> route ~> check {
        status should ===(StatusCodes.UnsupportedMediaType)
        response.headers.map(_.toString) should ===(List("Accept-Patch: text/plain; charset=UTF-8"))
      }
    }
  }
}
