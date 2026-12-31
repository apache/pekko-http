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

import scala.concurrent.Future
import scala.util.{ Failure, Try }
import scala.xml.NodeSeq

import org.xml.sax.SAXParseException
import spray.json.DefaultJsonProtocol._

import org.apache.pekko
import pekko.http.scaladsl.marshallers.sprayjson.SprayJsonSupport._
import pekko.http.scaladsl.marshallers.xml.ScalaXmlSupport
import pekko.http.scaladsl.marshalling._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.HttpCharsets._
import pekko.http.scaladsl.model.MediaTypes._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.unmarshalling._
import pekko.testkit.EventFilter
import pekko.util.ByteString

import org.scalatest.Inside

class MarshallingDirectivesSpec extends RoutingSpec with Inside {
  import ScalaXmlSupport._

  private val iso88592 = HttpCharsets.getForKey("iso-8859-2").get
  implicit val IntUnmarshaller: FromEntityUnmarshaller[Int] =
    nodeSeqUnmarshaller(ContentTypeRange(`text/xml`, iso88592), `text/html`).map {
      case NodeSeq.Empty => throw Unmarshaller.NoContentException
      case x             => { val i = x.text.toInt; require(i >= 0); i }
    }
  implicit val TryIntUnmarshaller: FromEntityUnmarshaller[Try[Int]] =
    IntUnmarshaller.map {
      Try(_).recoverWith {
        case e: IllegalArgumentException => Failure(RejectionError(ValidationRejection(e.getMessage, Option(e))))
      }
    }

  val `text/xxml` = MediaType.customWithFixedCharset("text", "xxml", `UTF-8`)
  implicit val IntMarshaller: ToEntityMarshaller[Int] =
    Marshaller.oneOf[MediaType.NonBinary, Int, MessageEntity](`application/xhtml+xml`, `text/xxml`) { mediaType =>
      nodeSeqMarshaller(mediaType).wrap(mediaType) { (i: Int) => <int>{i}</int> }
    }

  "The 'entityAs' directive" should {
    "extract an object from the requests entity using the in-scope Unmarshaller" in {
      Put("/", <p>cool</p>) ~> {
        entity(as[NodeSeq]) { echoComplete }
      } ~> check { responseAs[String] shouldEqual "<p>cool</p>" }
    }
    "return a RequestEntityExpectedRejection rejection if the request has no entity" in {
      Put() ~> {
        entity(as[Int]) { echoComplete }
      } ~> check { rejection shouldEqual RequestEntityExpectedRejection }
    }
    "return an UnsupportedRequestContentTypeRejection if no matching unmarshaller is in scope" in {
      Put("/", HttpEntity(`text/css`.withCharset(`UTF-8`), "<p>cool</p>")) ~> {
        entity(as[NodeSeq]) { echoComplete }
      } ~> check {
        rejection shouldEqual UnsupportedRequestContentTypeRejection(
          supported = Set(`text/xml`, `application/xml`, `text/html`, `application/xhtml+xml`),
          contentType = Some(ContentType(`text/css`, `UTF-8`)))
      }
      Put("/", HttpEntity(ContentType(`text/xml`, `UTF-16`), "<int>26</int>")) ~> {
        entity(as[Int]) { echoComplete }
      } ~> check {
        rejection shouldEqual UnsupportedRequestContentTypeRejection(
          supported = Set(ContentTypeRange(`text/xml`, iso88592), `text/html`),
          contentType = Some(ContentType(`text/xml`, `UTF-16`)))
      }
    }
    "return an UnsupportedRequestContentTypeRejection for a missing charset if UTF-8 is not supported" in {
      val range = ContentTypeRange(`text/plain`, iso88592)
      implicit val latin2Unmarshaller: FromEntityUnmarshaller[String] =
        Unmarshaller.stringUnmarshaller.forContentTypes(range)
      Seq[ContentType](`text/plain`.withCharset(`UTF-8`), `text/plain`.withMissingCharset).foreach { contentType =>
        val request = Put("/", HttpEntity(contentType, "yeah".getBytes))
        val route = entity(as[String]) { echoComplete }

        request ~> route ~> check {
          rejection shouldEqual UnsupportedRequestContentTypeRejection(
            supported = Set(range),
            contentType = Some(contentType))
        }
        request ~> Route.seal(route) ~> check {
          status shouldEqual StatusCodes.UnsupportedMediaType
        }
      }
    }
    "cancel UnsupportedRequestContentTypeRejections if a subsequent `entity` directive succeeds" in {
      Put("/", HttpEntity(ContentTypes.`text/plain(UTF-8)`, "yeah")) ~> {
        entity(as[NodeSeq]) { _ => completeOk } ~
        entity(as[String]) { _ => validate(false, "Problem") { completeOk } }
      } ~> check { rejection shouldEqual ValidationRejection("Problem") }
    }
    "return a ValidationRejection if the request entity is semantically invalid (IllegalArgumentException)" in {
      Put("/", HttpEntity(ContentType(`text/xml`, iso88592), "<int>-3</int>")) ~> {
        entity(as[Int]) { _ => completeOk }
      } ~> check {
        inside(rejection) {
          case ValidationRejection("requirement failed", Some(_: IllegalArgumentException)) =>
        }
      }
    }
    "unwrap a RejectionError and return its exception" in {
      Put("/", HttpEntity(ContentType(`text/xml`, iso88592), "<int>-3</int>")) ~> {
        entity(as[Try[Int]]) { _ => completeOk }
      } ~> check {
        inside(rejection) {
          case ValidationRejection("requirement failed", Some(_: IllegalArgumentException)) =>
        }
      }
    }
    "return a MalformedRequestContentRejection if unmarshalling failed due to a not further classified error" in {
      Put("/", HttpEntity(ContentTypes.`text/xml(UTF-8)`, "<foo attr='illegal xml'")) ~> {
        entity(as[NodeSeq]) { _ => completeOk }
      } ~> check {
        inside(rejection) {
          case MalformedRequestContentRejection(
                "XML document structures must start and end within the same entity.", _: SAXParseException) =>
        }
      }
    }
    "extract an Option[T] from the requests entity using the in-scope Unmarshaller" in {
      Put("/", <p>cool</p>) ~> {
        entity(as[Option[NodeSeq]]) { echoComplete }
      } ~> check { responseAs[String] shouldEqual "Some(<p>cool</p>)" }
    }
    "extract an Option[T] as None if the request has no entity" in {
      Put() ~> {
        entity(as[Option[Int]]) { echoComplete }
      } ~> check { responseAs[String] shouldEqual "None" }
    }
    "return an UnsupportedRequestContentTypeRejection if no matching unmarshaller is in scope (for Option[T]s)" in {
      Put("/", HttpEntity(`text/css`.withCharset(`UTF-8`), "<p>cool</p>")) ~> {
        entity(as[Option[NodeSeq]]) { echoComplete }
      } ~> check {
        rejection shouldEqual UnsupportedRequestContentTypeRejection(
          supported = Set(`text/xml`, `application/xml`, `text/html`, `application/xhtml+xml`),
          contentType = Some(ContentType(`text/css`, `UTF-8`)))
      }
    }
    "properly extract with a super-unmarshaller" in {
      case class Person(name: String)
      val jsonUnmarshaller: FromEntityUnmarshaller[Person] = jsonFormat1(Person.apply)
      val xmlUnmarshaller: FromEntityUnmarshaller[Person] =
        ScalaXmlSupport.nodeSeqUnmarshaller(`text/xml`).map(seq => Person(seq.text))

      implicit val unmarshaller = Unmarshaller.firstOf(jsonUnmarshaller, xmlUnmarshaller)

      val route = entity(as[Person]) { echoComplete }

      Put("/", HttpEntity(ContentTypes.`text/xml(UTF-8)`, "<name>Peter Xml</name>")) ~> route ~> check {
        responseAs[String] shouldEqual "Person(Peter Xml)"
      }
      Put("/", HttpEntity(`application/json`, """{ "name": "Paul Json" }""")) ~> route ~> check {
        responseAs[String] shouldEqual "Person(Paul Json)"
      }
      Put("/", HttpEntity(ContentTypes.`text/plain(UTF-8)`, """name = Sir Text }""")) ~> route ~> check {
        rejection shouldEqual UnsupportedRequestContentTypeRejection(
          supported = Set(`application/json`, `text/xml`),
          contentType = Some(ContentTypes.`text/plain(UTF-8)`))
      }
    }
  }

  "The 'complete' directive" should {
    "respect an exact Accept range even when it or the wildcard has zero weight over HTTP/1.1" in {
      val route = complete(StatusCodes.OK, "plain text")(PredefinedToEntityMarshallers.StringMarshaller)

      // RFC 9110 sections 12.4.2 and 12.5.1: the most specific match sets the weight, including zero.
      Get().addHeader(RawHeader("Accept", "*/*;q=1, text/plain;q=0")) ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual StatusCodes.NotAcceptable
      }
      Get().addHeader(RawHeader("Accept", "text/plain;q=1, */*;q=0")) ~!> route ~> check {
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        status shouldEqual StatusCodes.OK
        contentType shouldEqual ContentTypes.`text/plain(UTF-8)`
        responseAs[String] shouldEqual "plain text"
      }
    }

    "respect media-range precedence for split and combined Accept fields over HTTP/1.1" in {
      val plainText = ContentTypes.`text/plain(UTF-8)`
      val json = ContentTypes.`application/json`
      val representations: ToEntityMarshaller[Int] = Marshaller.oneOf(
        Marshaller.withFixedContentType(plainText)((value: Int) => HttpEntity(plainText, value.toString)),
        Marshaller.withFixedContentType(json)((value: Int) => HttpEntity(json, s"""{"value":$value}""")))
      val route = extractRequest { request =>
        val count = request.headers.count(_.isInstanceOf[Accept])
        complete(StatusCodes.OK, List(RawHeader("X-Test-Accept-Fields", count.toString)), 42)(representations)
      }

      // The exact text/plain range takes precedence over text/* even though its quality is lower.
      val split = List(
        RawHeader("Accept", "application/json;q=0.8, text/*;q=0.9"),
        RawHeader("Accept", "text/plain;q=0.3"))
      val combined = List(RawHeader("Accept", "application/json;q=0.8, text/*;q=0.9, text/plain;q=0.3"))
      for ((fields, count) <- List(split -> "2", combined -> "1")) {
        Get().withHeaders(fields) ~!> route ~> check {
          response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
          status shouldEqual StatusCodes.OK
          header("X-Test-Accept-Fields").map(_.value) shouldEqual Some(count)
          contentType shouldEqual json
          responseAs[String] shouldEqual """{"value":42}"""
        }
      }
    }

    "apply a more specific Accept weight to each text format over HTTP/1.1" in {
      val flowed = `text/plain`.withParams(Map("format" -> "flowed", "delsp" -> "no")).withCharset(`UTF-8`)
      val fixed = `text/plain`.withParams(Map("format" -> "fixed")).withCharset(`UTF-8`)
      val representations = Marshaller.oneOf(
        // RFC 3676 section 4.2: the space before CRLF makes the first line flow into the next.
        Marshaller.withFixedContentType(flowed)((prefix: String) => HttpEntity(flowed, s"$prefix \r\nis ready.\r\n")),
        Marshaller.withFixedContentType(fixed)((prefix: String) => HttpEntity(fixed, s"$prefix is ready.\r\n")))
      val route = complete(StatusCodes.OK, "Your statement")(representations)

      // RFC 9110 section 12.5.1: the more specific range sets the weight only for the format it matches.
      val cases = List(
        ("flowed", Map("format" -> "fixed"), "Your statement is ready.\r\n"),
        ("fixed", Map("format" -> "flowed", "delsp" -> "no"), "Your statement \r\nis ready.\r\n"))
      for ((lowerPriorityFormat, expectedParams, expectedBody) <- cases) {
        val accept = RawHeader("Accept",
          s"text/*;q=0.9, text/plain;q=0.8, text/plain;format=$lowerPriorityFormat;q=0.2")
        Get().addHeader(accept) ~!> route ~> check {
          response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
          status shouldEqual StatusCodes.OK
          contentType.mediaType.mainType shouldEqual "text"
          contentType.mediaType.subType shouldEqual "plain"
          contentType.mediaType.params shouldEqual expectedParams
          contentType.charsetOption shouldEqual Some(`UTF-8`)
          responseAs[pekko.util.ByteString] shouldEqual pekko.util.ByteString(expectedBody)
        }
      }
    }

    "negotiate declared character sets in Accept media ranges over HTTP/1.1" in {
      val flowed = `text/plain`.withParams(Map("format" -> "flowed"))
      val utf8 = flowed.withCharset(`UTF-8`)
      val latin1 = flowed.withCharset(`ISO-8859-1`)
      val marshallers = Marshaller.oneOf(
        Marshaller.withFixedContentType(utf8)((value: String) => HttpEntity(utf8, value)),
        Marshaller.withFixedContentType(latin1)((value: String) => HttpEntity(latin1, value)))
      val route = complete(StatusCodes.OK, "café")(marshallers)

      val utf8Bytes = ByteString.fromArray(Array[Byte](0x63, 0x61, 0x66, 0xC3.toByte, 0xA9.toByte))
      val latin1Bytes = ByteString.fromArray(Array[Byte](0x63, 0x61, 0x66, 0xE9.toByte))
      for (range <- List("Text/Plain", "text/*")) {
        val accept = RawHeader("Accept", s"""$range; ChArSeT="LaTiN1";q=0.8, $range;q=0.4""")
        Get().addHeader(accept) ~!> route ~> check {
          response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
          status shouldEqual StatusCodes.OK
          contentType shouldEqual latin1
          responseAs[ByteString] shouldEqual latin1Bytes
        }
      }

      val format = RawHeader("Accept",
        "text/*;charset=ISO-8859-1;format=fixed;q=0.9, text/*;charset=ISO-8859-1;format=flowed;q=0.3, text/*;q=0.7")
      val charset = RawHeader("Accept", "text/plain;charset=ISO-8859-1;q=0.8, text/plain;q=0.4")
      val acceptCharset = RawHeader("Accept-Charset", "UTF-8, ISO-8859-1;q=0")
      val controlHeaders = List(
        List(format),
        List(charset, acceptCharset),
        List(RawHeader("Accept", "text/plain")))
      for (fields <- controlHeaders) {
        Get().withHeaders(fields) ~!> route ~> check {
          status shouldEqual StatusCodes.OK
          contentType shouldEqual utf8
          responseAs[ByteString] shouldEqual utf8Bytes
        }
      }
    }

    "prefer the explicit UTF-8 CSV representation for a charset-bearing Accept field over HTTP/1.1" in {
      val latin1 = `text/csv`.withCharset(`ISO-8859-1`)
      val utf8 = `text/csv`.withCharset(`UTF-8`)
      val marshallers = Marshaller.oneOf(
        Marshaller.withFixedContentType(latin1)((value: String) => HttpEntity(latin1, value)),
        Marshaller.withFixedContentType(utf8)((value: String) => HttpEntity(utf8, value)))
      val route = complete(StatusCodes.OK, "café")(marshallers)

      Get().addHeader(RawHeader("Accept", "text/csv; charset=utf-8")) ~!> route ~> check {
        status shouldEqual StatusCodes.OK
        contentType shouldEqual utf8
        responseAs[ByteString] shouldEqual ByteString.fromArray(Array[Byte](0x63, 0x61, 0x66, 0xC3.toByte, 0xA9.toByte))
      }
      Get().addHeader(RawHeader("Accept", "text/csv")) ~!> route ~> check {
        status shouldEqual StatusCodes.OK
        contentType shouldEqual latin1
        responseAs[ByteString] shouldEqual ByteString.fromArray(Array[Byte](0x63, 0x61, 0x66, 0xE9.toByte))
      }
      Get().addHeader(RawHeader("Accept", "text/csv; charset=iso-8859-1;q=0, text/csv;q=0.8")) ~!> route ~> check {
        status shouldEqual StatusCodes.OK
        contentType shouldEqual utf8
        responseAs[ByteString] shouldEqual ByteString.fromArray(Array[Byte](0x63, 0x61, 0x66, 0xC3.toByte, 0xA9.toByte))
      }
    }

    "preserve 200 OK for a single fixed-charset alternative when Accept names a different charset" in {
      val latin1 = `text/csv`.withCharset(`ISO-8859-1`)
      val marshaller = Marshaller.withFixedContentType(latin1)((value: String) => HttpEntity(latin1, value))
      val route = complete(StatusCodes.OK, "café")(marshaller)

      Get().addHeader(RawHeader("Accept", "text/csv; charset=utf-8")) ~!> route ~> check {
        status shouldEqual StatusCodes.OK
        contentType shouldEqual latin1
        responseAs[ByteString] shouldEqual ByteString.fromArray(Array[Byte](0x63, 0x61, 0x66, 0xE9.toByte))
      }
    }

    "honor charset aliases declared by a fixed representation over HTTP/1.1" in {
      val utf16be = `text/csv`.withCharset(HttpCharset.custom("UTF-16BE", "csUTF16BE"))
      val utf8 = ContentTypes.`text/csv(UTF-8)`
      val marshallers = Marshaller.oneOf(
        Marshaller.withFixedContentType(utf16be)((s: String) => HttpEntity(utf16be, s)),
        Marshaller.withFixedContentType(utf8)((s: String) => HttpEntity(utf8, s)))
      val route = complete(StatusCodes.OK, "café")(marshallers)
      val utf16beBytes = ByteString.fromArray(Array[Byte](0, 0x63, 0, 0x61, 0, 0x66, 0, 0xE9.toByte))
      val utf8Bytes = ByteString.fromArray(Array[Byte](0x63, 0x61, 0x66, 0xC3.toByte, 0xA9.toByte))
      val cases = List(
        ("text/csv; charset=csUtF16BE, text/csv; charset=utf-8;q=0.5", utf16be, utf16beBytes),
        ("text/csv; charset=UTF-16BE, text/csv; charset=utf-8;q=0.5", utf16be, utf16beBytes),
        ("text/csv", utf16be, utf16beBytes),
        ("text/csv; charset=utf-8", utf8, utf8Bytes))
      for ((accept, expectedType, expectedBytes) <- cases) {
        Get().addHeader(RawHeader("Accept", accept)) ~!> route ~> check {
          status shouldEqual StatusCodes.OK
          contentType shouldEqual expectedType
          responseAs[ByteString] shouldEqual expectedBytes
        }
      }
    }

    "reject a fixed charset that Accept excludes with q=0 over HTTP/1.1" in {
      val latin1 = `text/csv`.withCharset(`ISO-8859-1`)
      val marshaller = Marshaller.withFixedContentType(latin1)((value: String) => HttpEntity(latin1, value))
      val route = complete(StatusCodes.OK, "café")(marshaller)

      for (range <- List("text/csv", "text/*")) {
        Get().addHeader(RawHeader("Accept", s"$range;charset=iso-8859-1;q=0, $range;q=0.9")) ~!> route ~> check {
          status shouldEqual StatusCodes.NotAcceptable
        }
      }
      for (fallback <- List("text/csv;q=0", "text/*;q=0", "*/*;q=0")) {
        Get().addHeader(RawHeader("Accept", s"text/csv;charset=utf-8, $fallback")) ~!> route ~> check {
          status shouldEqual StatusCodes.NotAcceptable
        }
      }
      // A more specific range without a charset still wins over a wildcard exclusion.
      Get().addHeader(RawHeader("Accept", "text/csv;q=0.9, text/*;charset=iso-8859-1;q=0")) ~!> route ~> check {
        status shouldEqual StatusCodes.OK
        contentType shouldEqual latin1
      }
    }

    "match a fixed charset declared under an alias name over HTTP/1.1" in {
      val latin1 = `text/csv`.withCharset(HttpCharset.custom("latin1"))
      val utf8 = ContentTypes.`text/csv(UTF-8)`
      val marshallers = Marshaller.oneOf(
        Marshaller.withFixedContentType(utf8)((s: String) => HttpEntity(utf8, s)),
        Marshaller.withFixedContentType(latin1)((s: String) =>
          HttpEntity(latin1, ByteString(s.getBytes("ISO-8859-1")))))
      val route = complete(StatusCodes.OK, "café")(marshallers)

      Get().addHeader(RawHeader("Accept", "text/csv;charset=latin1, text/csv;charset=utf-8;q=0.5")) ~!> route ~> check {
        status shouldEqual StatusCodes.OK
        // The client-side parser normalizes the `latin1` alias to ISO-8859-1.
        contentType shouldEqual `text/csv`.withCharset(`ISO-8859-1`)
        responseAs[ByteString] shouldEqual ByteString.fromArray(Array[Byte](0x63, 0x61, 0x66, 0xE9.toByte))
      }
    }

    "retain unparameterized JSON representation behavior when Accept names a charset over HTTP/1.1" in {
      val json = ContentTypes.`application/json`
      val marshaller = Marshaller.withFixedContentType(json)((value: String) => HttpEntity(json, value))
      val route = complete(StatusCodes.OK, """{"version":1}""")(marshaller)

      Get().addHeader(RawHeader("Accept", "application/json;charset=UTF-8")) ~!> route ~> check {
        status shouldEqual StatusCodes.OK
        contentType shouldEqual json
        responseAs[String] shouldEqual """{"version":1}"""
      }
    }

    "properly marshal failed Futures even in a NoContent context (#589)" in {
      def doSomethingWhichReturnsAFailedFuture(): Future[String] =
        Future.failed(new Exception("oops"))

      val route =
        path("589") {
          complete(StatusCodes.NoContent, doSomethingWhichReturnsAFailedFuture())
        }

      EventFilter[Exception](pattern = "^Error during processing of request: 'oops'", occurrences = 1).intercept {
        Get("/589") ~> route ~> check {
          response.status shouldEqual StatusCodes.InternalServerError
          responseAs[String] shouldEqual "There was an internal server error."
        }
      }
    }
    "properly marshal successful Futures even in a NoContent context (#589)" in {
      def doSomethingWhichReturnsASuccessfulFuture(): Future[String] =
        Future.successful("hello!")

      val route =
        path("589") {
          complete(StatusCodes.NoContent, doSomethingWhichReturnsASuccessfulFuture())
        }

      Get("/589") ~> route ~> check {
        response.status shouldEqual StatusCodes.NoContent
        responseAs[String] shouldEqual "" // please note that this would be "hello!" for StatusCodes.OK case
      }
    }
  }

  "The 'completeWith' directive" should {
    "provide a completion function converting custom objects to an HttpEntity using the in-scope marshaller" in {
      Get() ~> completeWith(instanceOf[Int]) { prod => prod(42) } ~> check {
        responseEntity shouldEqual HttpEntity(ContentType(`application/xhtml+xml`, `UTF-8`), "<int>42</int>")
      }
    }
    "return a UnacceptedResponseContentTypeRejection rejection if no acceptable marshaller is in scope" in {
      Get() ~> Accept(`text/css`) ~> completeWith(instanceOf[Int]) { prod => prod(42) } ~> check {
        rejection shouldEqual UnacceptedResponseContentTypeRejection(Set(`application/xhtml+xml`, `text/xxml`))
      }
    }
    "convert the response content to an accepted charset" in {
      Get() ~> `Accept-Charset`(`UTF-8`) ~> completeWith(instanceOf[String]) { prod => prod("Hällö") } ~> check {
        responseEntity shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), "Hällö")
      }
    }
  }

  "The 'handleWith' directive" should {
    def times2(x: Int) = x * 2

    "support proper round-trip content unmarshalling/marshalling to and from a function" in (
      Put("/", HttpEntity(ContentTypes.`text/html(UTF-8)`, "<int>42</int>")) ~> Accept(`text/xxml`) ~> handleWith(
        times2)
      ~> check { responseEntity shouldEqual HttpEntity(`text/xxml`, "<int>84</int>") })

    "result in UnsupportedRequestContentTypeRejection rejection if there is no unmarshaller supporting the requests charset" in (
      Put("/", HttpEntity(ContentTypes.`text/xml(UTF-8)`, "<int>42</int>")) ~> Accept(`text/xml`) ~> handleWith(times2)
      ~> check {
        rejection shouldEqual UnsupportedRequestContentTypeRejection(
          supported = Set(ContentTypeRange(`text/xml`, iso88592), `text/html`),
          contentType = Some(ContentTypes.`text/xml(UTF-8)`))
      })

    "result in an UnacceptedResponseContentTypeRejection rejection if there is no marshaller supporting the requests Accept-Charset header" in (
      Put("/", HttpEntity(ContentTypes.`text/html(UTF-8)`, "<int>42</int>")) ~> addHeaders(Accept(`text/xxml`),
        `Accept-Charset`(`UTF-16`))                                          ~>
      handleWith(times2)                                                     ~> check {
        rejection shouldEqual UnacceptedResponseContentTypeRejection(Set(`application/xhtml+xml`, `text/xxml`))
      })
  }

  "The marshalling infrastructure for JSON" should {
    import spray.json._
    case class Foo(name: String)
    implicit val fooFormat: RootJsonFormat[Foo] = jsonFormat1(Foo.apply)
    val foo = Foo("Hällö")

    "render JSON with UTF-8 encoding if no `Accept-Charset` request header is present" in {
      Get() ~> complete(foo) ~> check {
        responseEntity shouldEqual HttpEntity(`application/json`, foo.toJson.compactPrint)
      }
    }
    "reject JSON rendering if an `Accept-Charset` request header requests a non-UTF-8 encoding" in {
      Get() ~> `Accept-Charset`(`ISO-8859-1`) ~> complete(foo) ~> check {
        rejection shouldEqual UnacceptedResponseContentTypeRejection(Set(ContentType(`application/json`)))
      }
    }
    "reject JSON rendering if an `Accept-Charset` request header requests an unknown encoding" in {
      Get() ~> `Accept-Charset`(HttpCharset("unknown")(Nil)) ~> complete(foo) ~> check {
        rejection shouldEqual UnacceptedResponseContentTypeRejection(Set(ContentType(`application/json`)))
      }
    }
    val acceptHeaderUtf = Accept.parseFromValueString("application/json;charset=utf8").toOption.get
    val acceptHeaderNonUtf = Accept.parseFromValueString("application/json;charset=ISO-8859-1").toOption.get
    "render JSON response when `Accept` header is present with the `charset` parameter ignoring it" in {
      Get().withHeaders(acceptHeaderUtf) ~> complete(foo) ~> check {
        responseEntity shouldEqual HttpEntity(`application/json`, foo.toJson.compactPrint)
      }
      Get().withHeaders(acceptHeaderNonUtf) ~> complete(foo) ~> check {
        responseEntity shouldEqual HttpEntity(`application/json`, foo.toJson.compactPrint)
      }
      Get().withHeaders(acceptHeaderNonUtf) ~> `Accept-Charset`(`UTF-8`) ~> complete(foo) ~> check {
        responseEntity shouldEqual HttpEntity(`application/json`, foo.toJson.compactPrint)
      }
    }
    "reject JSON rendering if an `Accept-Charset` request header requests a non-UTF-8 encoding ignoring the `charset` parameter in `Accept`" in {
      Get().addHeader(acceptHeaderNonUtf).addHeader(`Accept-Charset`(`ISO-8859-1`)) ~> complete(foo) ~> check {
        rejection shouldEqual UnacceptedResponseContentTypeRejection(Set(ContentType(`application/json`)))
      }
    }
    "render JSON response when `Accept` header is present" in {
      val acceptHeader = Accept(MediaRange(`application/json`))
      Get().withHeaders(acceptHeader) ~> complete(foo) ~> check {
        responseEntity shouldEqual HttpEntity(`application/json`, foo.toJson.compactPrint)
      }
    }
  }

  "The marshalling infrastructure for text" should {
    val foo = "Hällö"
    "render text with UTF-8 encoding if no `Accept-Charset` request header is present" in {
      Get() ~> complete(foo) ~> check {
        responseEntity shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), foo)
      }
    }
    "render text with requested encoding if an `Accept-Charset` request header requests a non-UTF-8 encoding" in {
      Get() ~> `Accept-Charset`(`ISO-8859-1`) ~> complete(foo) ~> check {
        responseEntity shouldEqual HttpEntity(ContentType(`text/plain`, `ISO-8859-1`), foo)
      }
    }

    "honor the same Accept-Charset weights in split and combined HTTP/1.1 fields" in {
      val utf8 = ContentTypes.`text/plain(UTF-8)`
      val latin1 = `text/plain`.withCharset(`ISO-8859-1`)
      val representations: ToEntityMarshaller[String] = Marshaller.oneOf(
        Marshaller.withFixedContentType(utf8)((value: String) => HttpEntity(utf8, value)),
        Marshaller.withFixedContentType(latin1)((value: String) => HttpEntity(latin1, value)))
      val route = complete(StatusCodes.OK, "café")(representations)
      val latin1Preferred = List("UTF-8;q=0.4", "ISO-8859-1;q=0.9")
      val utf8Preferred = List("UTF-8;q=0.9", "ISO-8859-1;q=0.4")
      val latin1Bytes = List[Byte](0x63, 0x61, 0x66, 0xE9.toByte)
      val utf8Bytes = List[Byte](0x63, 0x61, 0x66, 0xC3.toByte, 0xA9.toByte)

      // RFC 9110 sections 5.2, 5.3 and 12.5.2: the list has the same meaning across field lines.
      val cases = List(
        (latin1Preferred, latin1, latin1Bytes),
        (List(latin1Preferred.mkString(", ")), latin1, latin1Bytes),
        (utf8Preferred, utf8, utf8Bytes))
      for ((fields, expectedType, expectedBytes) <- cases) {
        val headers = RawHeader("Accept", "text/plain") :: fields.map(RawHeader("Accept-Charset", _))
        Get().withHeaders(headers) ~!> route ~> check {
          val body = responseEntity.dataBytes.runFold(pekko.util.ByteString.empty)(_ ++ _).futureValue
          response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
          status shouldEqual StatusCodes.OK
          contentType shouldEqual expectedType
          body.toList shouldEqual expectedBytes
        }
      }
    }

    "render text with UTF-8 encoding if an `Accept-Charset` request header requests an unknown encoding" in {
      Get() ~> `Accept-Charset`(HttpCharset("unknown")(Nil)) ~> complete(foo) ~> check {
        responseEntity shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), foo)
      }
    }
  }

  "The marshalling infrastructure for text/xml" should {
    val foo = <foo>Hällö</foo>
    "render XML with UTF-8 encoding if no `Accept-Charset` request header is present" in {
      Get() ~> complete(foo) ~> check {
        responseEntity shouldEqual HttpEntity(ContentType(`text/xml`, `UTF-8`), foo.toString)
      }
    }
    "render XML with requested encoding if an `Accept-Charset` request header requests a non-UTF-8 encoding" in {
      Get() ~> `Accept-Charset`(`ISO-8859-1`) ~> complete(foo) ~> check {
        responseEntity shouldEqual HttpEntity(ContentType(`text/xml`, `ISO-8859-1`), foo.toString)
      }
    }
    "render XML with UTF-8 encoding if an `Accept-Charset` request header requests an unknown encoding" in {
      Get() ~> `Accept-Charset`(HttpCharset("unknown")(Nil)) ~> complete(foo) ~> check {
        responseEntity shouldEqual HttpEntity(ContentType(`text/xml`, `UTF-8`), foo.toString)
      }
    }
  }
}
