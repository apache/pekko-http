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

package org.apache.pekko.http.scaladsl.marshalling

import java.nio.charset.StandardCharsets

import scala.collection.immutable.ListMap

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.http.impl.util._
import pekko.http.scaladsl.marshallers.xml.ScalaXmlSupport._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.HttpCharsets._
import pekko.http.scaladsl.model.MediaTypes._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.testkit.MarshallingTestUtils
import pekko.stream.scaladsl.Source
import pekko.testkit.TestKit
import pekko.util.ByteString

import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import com.typesafe.config.ConfigFactory

class MarshallingSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll with MultipartMarshallers
    with MarshallingTestUtils {
  implicit val system: ActorSystem = ActorSystem(getClass.getSimpleName)
  import system.dispatcher

  override val testConfig = ConfigFactory.load()

  "The PredefinedToEntityMarshallers" - {
    "StringMarshaller should marshal strings to `text/plain` content in UTF-8" in {
      marshal("Ha“llo") shouldEqual HttpEntity("Ha“llo")
    }
    "DoneMarshaller should enable marshalling of org.apache.pekko.Done" in {
      marshal(pekko.Done) shouldEqual HttpEntity("")
    }
    "CharArrayMarshaller should marshal char arrays to `text/plain` content in UTF-8" in {
      marshal("Ha“llo".toCharArray) shouldEqual HttpEntity("Ha“llo")
    }
    "FormDataMarshaller should marshal FormData instances to application/x-www-form-urlencoded content" in {
      marshal(FormData(Map("name" -> "Bob", "pass" -> "hällo", "admin" -> ""))) shouldEqual
      HttpEntity(`application/x-www-form-urlencoded`, "name=Bob&pass=h%C3%A4llo&admin=")
    }
  }

  "The PredefinedToEntityMarshallers" - {
    "StringMarshaller should marshal response to `text/plain` content in UTF-8 when accept-charset is invalid" in {
      val invalidAcceptCharsetHeader = `Accept-Charset`(HttpCharsetRange(HttpCharset.custom("invalid")))
      val request = HttpRequest().withHeaders(invalidAcceptCharsetHeader)
      val responseEntity = marshalToResponse("Ha“llo", request).entity
      responseEntity.contentType.charsetOption shouldEqual Some(HttpCharsets.`UTF-8`)
      responseEntity.contentType.mediaType shouldEqual MediaTypes.`text/plain`
    }
    "CharArrayMarshaller should marshal response to `text/plain` content in UTF-8 when accept-charset is invalid" in {
      val invalidAcceptCharsetHeader = `Accept-Charset`(HttpCharsetRange(HttpCharset.custom("invalid")))
      val request = HttpRequest().withHeaders(invalidAcceptCharsetHeader)
      val responseEntity = marshalToResponse("Ha“llo".toCharArray(), request).entity
      responseEntity.contentType.charsetOption shouldEqual Some(HttpCharsets.`UTF-8`)
      responseEntity.contentType.mediaType shouldEqual MediaTypes.`text/plain`
    }
  }

  "The PredefinedToResponseMarshallers" - {
    "fromStatusCode should properly marshal a status code that doesn't allow an entity" in {
      marshalToResponse(StatusCodes.NoContent) shouldEqual HttpResponse(StatusCodes.NoContent,
        entity = HttpEntity.Empty)

      // no content-type negotiation for status code marshalling
      marshalToResponseForRequestAccepting(StatusCodes.NoContent, MediaTypes.`application/json`) shouldEqual
      HttpResponse(StatusCodes.NoContent, entity = HttpEntity.Empty)
    }
    "fromStatusCode should properly marshal a status code with a default message" in {
      marshalToResponse(StatusCodes.EnhanceYourCalm) shouldEqual
      HttpResponse(StatusCodes.EnhanceYourCalm, entity = HttpEntity(StatusCodes.EnhanceYourCalm.defaultMessage))

      // no content-type negotiation for status code marshalling
      marshalToResponseForRequestAccepting(StatusCodes.EnhanceYourCalm, MediaTypes.`application/json`) shouldEqual
      HttpResponse(StatusCodes.EnhanceYourCalm, entity = HttpEntity(StatusCodes.EnhanceYourCalm.defaultMessage))
    }
    val headers: Seq[HttpHeader] = RawHeader("X-Test", "test") :: Nil
    "fromStatusCodeAndHeaders should properly marshal for a status code that doesn't allow an entity" in {
      marshalToResponse(StatusCodes.NoContent -> headers) shouldEqual
      HttpResponse(StatusCodes.NoContent, headers = headers, entity = HttpEntity.Empty)

      // no content-type negotiation for status code marshalling
      marshalToResponseForRequestAccepting(StatusCodes.NoContent -> headers, MediaTypes.`application/json`) shouldEqual
      HttpResponse(StatusCodes.NoContent, headers = headers, entity = HttpEntity.Empty)
    }
    "fromStatusCodeAndHeaders should properly marshal for a status code with a default message" in {
      marshalToResponse(StatusCodes.EnhanceYourCalm -> headers) shouldEqual
      HttpResponse(StatusCodes.EnhanceYourCalm, headers = headers,
        entity = HttpEntity(StatusCodes.EnhanceYourCalm.defaultMessage))

      // no content-type negotiation for status code marshalling
      marshalToResponseForRequestAccepting(StatusCodes.EnhanceYourCalm -> headers,
        MediaTypes.`application/json`) shouldEqual
      HttpResponse(StatusCodes.EnhanceYourCalm, headers = headers,
        entity = HttpEntity(StatusCodes.EnhanceYourCalm.defaultMessage))
    }
    "fromStatusCodeAndHeadersAndValue should properly marshal for a status code that doesn't allow an entity" in {
      marshalToResponse((StatusCodes.NoContent, "This Content was intentionally left blank.")) shouldEqual
      HttpResponse(StatusCodes.NoContent, entity = HttpEntity.Empty)
    }
    "fromStatusCodeAndHeadersAndValue should properly marshal a status code with a default message" in {
      marshalToResponse((StatusCodes.EnhanceYourCalm, "Patience, young padawan!")) shouldEqual
      HttpResponse(StatusCodes.EnhanceYourCalm, entity = HttpEntity("Patience, young padawan!"))
    }
  }

  "The GenericMarshallers" - {
    "optionMarshaller should enable marshalling of Option[T]" in {

      marshal(Some("Ha“llo")) shouldEqual HttpEntity("Ha“llo")
      marshal(None: Option[String]) shouldEqual HttpEntity.Empty
    }
    "eitherMarshaller should enable marshalling of Either[A, B]" in {
      marshal[Either[Array[Char], String]](Right("right")) shouldEqual HttpEntity("right")
      marshal[Either[Array[Char], String]](Left("left".toCharArray)) shouldEqual HttpEntity("left")
    }
  }

  "Response negotiation" - {
    "run the selected fixed marshaller when vendor parameter values differ only by case" in {
      val vendor = MediaType.customBinary("application", "vnd.example", MediaType.NotCompressible)
      def fixed(version: String): ToResponseMarshaller[Unit] = {
        val ct = vendor.withParams(Map("version" -> version)).toContentType
        Marshaller.withFixedContentType[Unit, HttpResponse](ct)(_ =>
          HttpResponse(entity = HttpEntity(ct, ByteString(version))))
      }
      implicit val m: ToResponseMarshaller[Unit] = Marshaller.oneOf(fixed("A"), fixed("a"))
      val request = HttpRequest().withHeaders(Accept(MediaRange(vendor.withParams(Map("version" -> "a")))))
      val entity = marshalToResponse((), request).entity.asInstanceOf[HttpEntity.Strict]
      entity.contentType.mediaType.params shouldBe Map("version" -> "a")
      entity.data shouldBe ByteString("a")
    }

    "keep the winning open-charset media type and the negotiated charset" in {
      val text = MediaType.customWithOpenCharset("text", "vnd.example")
      def open(version: String): ToResponseMarshaller[Unit] = {
        val mt = text.withParams(Map("version" -> version))
        Marshaller.withOpenCharset[Unit, HttpResponse](mt) { (_, charset) =>
          HttpResponse(entity = HttpEntity(mt.withCharset(charset), ByteString(version)))
        }
      }
      implicit val m: ToResponseMarshaller[Unit] = Marshaller.oneOf(open("A"), open("a"))
      val request = HttpRequest().withHeaders(
        Accept(MediaRange(text.withParams(Map("version" -> "a")))),
        `Accept-Charset`(HttpCharsetRange(`ISO-8859-1`)))
      val entity = marshalToResponse((), request).entity.asInstanceOf[HttpEntity.Strict]
      entity.contentType.mediaType.params shouldBe Map("version" -> "a")
      entity.contentType.charsetOption shouldBe Some(`ISO-8859-1`)
      entity.data shouldBe ByteString("a")
    }

    "keep registration order for equally acceptable fixed and open alternatives" in {
      val mt = `text/plain`
      val ct = mt.withCharset(`UTF-8`)
      val fixed = Marshaller.withFixedContentType[Unit, HttpResponse](ct)(_ =>
        HttpResponse(entity = HttpEntity(ct, ByteString("fixed"))))
      val open = Marshaller.withOpenCharset[Unit, HttpResponse](mt) { (_, charset) =>
        HttpResponse(entity = HttpEntity(mt.withCharset(charset), ByteString("open")))
      }
      def body(first: ToResponseMarshaller[Unit], second: ToResponseMarshaller[Unit]): ByteString = {
        implicit val m: ToResponseMarshaller[Unit] = Marshaller.oneOf(first, second)
        marshalToResponse((), HttpRequest()).entity.asInstanceOf[HttpEntity.Strict].data
      }
      body(open, fixed) shouldBe ByteString("open")
      body(fixed, open) shouldBe ByteString("fixed")
    }
  }

  "The MultipartMarshallers" - {
    "select the second multipart alternative when only its exact boundary is accepted" in {
      val multipart = Multipart.General(`multipart/mixed`, Multipart.General.BodyPart.Strict(HttpEntity("report")))
      def alternative(boundary: String): ToResponseMarshaller[Unit] = {
        val entity = multipart.toEntity(boundary)
        Marshaller.withFixedContentType[Unit, HttpResponse](entity.contentType)(_ => HttpResponse(entity = entity))
      }

      implicit val marshaller: ToResponseMarshaller[Unit] =
        Marshaller.oneOf(alternative("Example"), alternative("example"))

      val accepted = MediaRange(`multipart/mixed`.withBoundary("example"))
      val response = marshalToResponseForRequestAccepting((), accepted)
      val entity = response.entity.asInstanceOf[HttpEntity.Strict]
      entity.contentType.toString shouldBe "multipart/mixed; boundary=example"
      entity.data shouldBe
      ByteString("--example\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\nreport\r\n--example--")
    }

    "multipartMarshaller should correctly marshal multipart content with" - {
      "no parts" in {
        marshal(Multipart.General(`multipart/mixed`)) shouldEqual HttpEntity(
          contentType = `multipart/mixed`.withBoundary(randomBoundaryValue).toContentType,
          data = ByteString(s"""
                      |--$randomBoundaryValue--""".stripMarginWithNewline("\r\n")))
      }
      "one empty part" in {
        marshal(Multipart.General(`multipart/mixed`, Multipart.General.BodyPart.Strict(""))) shouldEqual HttpEntity(
          contentType = `multipart/mixed`.withBoundary(randomBoundaryValue).toContentType,
          data = ByteString(s"""--$randomBoundaryValue
                      |Content-Type: text/plain; charset=UTF-8
                      |
                      |
                      |--$randomBoundaryValue--""".stripMarginWithNewline("\r\n")))
      }
      "one non-empty part" in {
        marshal(Multipart.General(`multipart/alternative`,
          Multipart.General.BodyPart.Strict(
            entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, "test@there.com"),
            headers =
              `Content-Disposition`(ContentDispositionTypes.`form-data`, Map("name" -> "email")) :: Nil))) shouldEqual
        HttpEntity(
          contentType = `multipart/alternative`.withBoundary(randomBoundaryValue).toContentType,
          data = ByteString(s"""--$randomBoundaryValue
                        |Content-Type: text/plain; charset=UTF-8
                        |Content-Disposition: form-data; name="email"
                        |
                        |test@there.com
                        |--$randomBoundaryValue--""".stripMarginWithNewline("\r\n")))
      }
      "two different parts" in {
        marshal(Multipart.General(
          `multipart/related`,
          Multipart.General.BodyPart.Strict(HttpEntity(`text/plain`.withCharset(`US-ASCII`),
            "first part, with a trailing linebreak\r\n")),
          Multipart.General.BodyPart.Strict(
            HttpEntity(`application/octet-stream`, ByteString("filecontent")),
            RawHeader("Content-Transfer-Encoding", "binary") :: Nil))) shouldEqual
        HttpEntity(
          contentType = `multipart/related`.withBoundary(randomBoundaryValue).toContentType,
          data = ByteString(s"""--$randomBoundaryValue
                      |Content-Type: text/plain; charset=US-ASCII
                      |
                      |first part, with a trailing linebreak
                      |
                      |--$randomBoundaryValue
                      |Content-Type: application/octet-stream
                      |Content-Transfer-Encoding: binary
                      |
                      |filecontent
                      |--$randomBoundaryValue--""".stripMarginWithNewline("\r\n")))
      }

      "the same part instance twice" in {
        val part = Multipart.General.BodyPart.Strict(HttpEntity("plain text"))
        val parts = Vector(part, part)
        val expected = HttpEntity(
          contentType = `multipart/mixed`.withBoundary(randomBoundaryValue).toContentType,
          data = ByteString(s"""--$randomBoundaryValue
                      |Content-Type: text/plain; charset=UTF-8
                      |
                      |plain text
                      |--$randomBoundaryValue
                      |Content-Type: text/plain; charset=UTF-8
                      |
                      |plain text
                      |--$randomBoundaryValue--""".stripMarginWithNewline("\r\n")))

        marshal(Multipart.General(`multipart/mixed`, Source(parts))) shouldEqual expected
        marshal(Multipart.General.Strict(`multipart/mixed`, parts)) shouldEqual expected
      }
    }

    "multipartFormDataMarshaller should correctly marshal 'multipart/form-data' content with" - {
      "two fields" in {
        marshal(Multipart.FormData(ListMap(
          "surname" -> HttpEntity("Mike"),
          "age" -> marshal(<int>42</int>)))) shouldEqual
        HttpEntity(
          contentType = `multipart/form-data`.withBoundary(randomBoundaryValue).toContentType,
          data = ByteString(s"""--$randomBoundaryValue
                      |Content-Type: text/plain; charset=UTF-8
                      |Content-Disposition: form-data; name="surname"
                      |
                      |Mike
                      |--$randomBoundaryValue
                      |Content-Type: text/xml; charset=UTF-8
                      |Content-Disposition: form-data; name="age"
                      |
                      |<int>42</int>
                      |--$randomBoundaryValue--""".stripMarginWithNewline("\r\n")))
      }

      "three files sharing one field name in order" in {
        val files = List("first.txt" -> "alpha", "second.txt" -> "bravo", "third.txt" -> "charlie")
        val parts = files.map { case (filename, content) =>
          Multipart.FormData.BodyPart.Strict("files", HttpEntity(`application/octet-stream`, ByteString(content)),
            Map("filename" -> filename))
        }
        val renderedParts = files.map { case (filename, content) =>
          s"--$randomBoundaryValue\r\n" +
          "Content-Type: application/octet-stream\r\n" +
          s"""Content-Disposition: form-data; filename="$filename"; name="files"""" +
          s"\r\n\r\n$content\r\n"
        }
        val expected = HttpEntity(
          `multipart/form-data`.withBoundary(randomBoundaryValue).toContentType,
          ByteString(renderedParts.mkString + s"--$randomBoundaryValue--"))

        withClue("strict: ") {
          marshal(Multipart.FormData.Strict(parts)) shouldEqual expected
        }
        withClue("streamed: ") {
          marshal(Multipart.FormData(Source(parts))) shouldEqual expected
        }
      }

      "no parts" in {
        val expected = marshal(Multipart.FormData.Strict(Nil))
        expected shouldEqual HttpEntity(
          `multipart/form-data`.withBoundary(randomBoundaryValue).toContentType,
          ByteString(s"\r\n--$randomBoundaryValue--"))

        withClue("empty source: ") {
          marshal(Multipart.FormData(Source.empty[Multipart.FormData.BodyPart])) shouldEqual expected
        }
        withClue("source that completes only after demand: ") {
          val part = Multipart.FormData.BodyPart.Strict("name", HttpEntity("value"))
          marshal(Multipart.FormData(Source(List(part, part)).filter(_ => false))) shouldEqual expected
        }
      }

      "two fields having a custom `Content-Disposition`" in {
        marshal(Multipart.FormData(Source(List(
          Multipart.FormData.BodyPart("attachment[0]",
            HttpEntity(`text/csv`.withCharset(`UTF-8`), "name,age\r\n\"John Doe\",20\r\n"),
            Map("filename" -> "attachment.csv")),
          Multipart.FormData.BodyPart("attachment[1]", HttpEntity("naice!".getBytes),
            Map("filename" -> "attachment2.csv"),
            List(RawHeader("Content-Transfer-Encoding", "binary"))))))) shouldEqual
        HttpEntity(
          contentType = `multipart/form-data`.withBoundary(randomBoundaryValue).toContentType,
          data = ByteString(s"""--$randomBoundaryValue
                        |Content-Type: text/csv; charset=UTF-8
                        |Content-Disposition: form-data; filename="attachment.csv"; name="attachment[0]"
                        |
                        |name,age
                        |"John Doe",20
                        |
                        |--$randomBoundaryValue
                        |Content-Type: application/octet-stream
                        |Content-Disposition: form-data; filename="attachment2.csv"; name="attachment[1]"
                        |Content-Transfer-Encoding: binary
                        |
                        |naice!
                        |--$randomBoundaryValue--""".stripMarginWithNewline("\r\n")))
      }
    }
  }

  override def afterAll() = TestKit.shutdownActorSystem(system)

  protected class FixedRandom extends java.util.Random {
    override def nextBytes(array: Array[Byte]): Unit = {
      val bytes = "my-stable-boundary".getBytes(StandardCharsets.UTF_8)
      bytes.copyToArray(array, 0, bytes.length)
    }
  }
  override protected val multipartBoundaryRandom = new FixedRandom // fix for stable value
  val randomBoundaryValue = super.randomBoundary()
}
