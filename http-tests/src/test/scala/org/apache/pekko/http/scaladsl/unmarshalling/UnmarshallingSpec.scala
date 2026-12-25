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

package org.apache.pekko.http.scaladsl.unmarshalling

import java.nio.charset.StandardCharsets
import java.util.UUID

import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.MediaType.WithFixedCharset
import pekko.http.scaladsl.testkit.ScalatestUtils
import pekko.http.scaladsl.unmarshalling.Unmarshaller.EitherUnmarshallingException
import pekko.testkit._

import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import com.typesafe.config.ConfigFactory

class UnmarshallingSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll with ScalatestUtils {
  implicit val system: ActorSystem = ActorSystem(getClass.getSimpleName)

  override val testConfig = ConfigFactory.load()

  "The PredefinedFromEntityUnmarshallers" - {
    "stringUnmarshaller should unmarshal `text/plain` content in UTF-8 to Strings" in {
      Unmarshal(HttpEntity("Hällö")).to[String] should evaluateTo("Hällö")
    }
    "stringUnmarshaller should assume UTF-8 for textual content type with missing charset" in {
      Unmarshal(HttpEntity(MediaTypes.`text/plain`.withMissingCharset, "Hällö".getBytes(StandardCharsets.UTF_8))).to[
        String] should evaluateTo("Hällö")
    }
    "charArrayUnmarshaller should unmarshal `text/plain` content in UTF-8 to char arrays" in {
      Unmarshal(HttpEntity("árvíztűrő ütvefúrógép")).to[Array[Char]] should evaluateTo(
        "árvíztűrő ütvefúrógép".toCharArray)
    }
  }

  "The PredefinedFromStringUnmarshallers" - {
    "booleanUnmarshaller should unmarshal '1' => true '0' => false" in {
      Unmarshal("1").to[Boolean] should evaluateTo(true)
      Unmarshal("0").to[Boolean] should evaluateTo(false)
    }
    "uuidUnmarshaller should unmarshal valid uuid" in {
      val uuid = UUID.randomUUID()
      Unmarshal(uuid.toString).to[UUID] should evaluateTo(uuid)
    }
    "uuidUnmarshaller should unmarshal variant 0 uuid" in {
      val uuid = UUID.fromString("733a018b-5f16-4699-0e1a-1d3f6f0d0315")
      Unmarshal(uuid.toString).to[UUID] should evaluateTo(uuid)
    }
    "uuidUnmarshaller should unmarshal future variant uuid" in {
      val uuid = UUID.fromString("733a018b-5f16-4699-fe1a-1d3f6f0d0315")
      Unmarshal(uuid.toString).to[UUID] should evaluateTo(uuid)
    }
    "uuidUnmarshaller should unmarshal nil uuid" in {
      Unmarshal("00000000-0000-0000-0000-000000000000").to[UUID] should evaluateTo(
        UUID.fromString("00000000-0000-0000-0000-000000000000"))
    }
  }

  "The GenericUnmarshallers" - {
    implicit val rawInt: FromEntityUnmarshaller[Int] =
      Unmarshaller(implicit ex => bs => bs.toStrict(1.second.dilated).map(_.data.utf8String.toInt))
    implicit val rawlong: FromEntityUnmarshaller[Long] =
      Unmarshaller(implicit ex => bs => bs.toStrict(1.second.dilated).map(_.data.utf8String.toLong))

    "eitherUnmarshaller should unmarshal its Right value" in {
      // we'll find:
      // PredefinedFromEntityUnmarshallers.eitherUnmarshaller[String, Int] will be found
      //
      // which finds:
      //   rawInt: FromEntityUnmarshaller[Int]
      //  +
      //   stringUnmarshaller: FromEntityUnmarshaller[String]

      val testRight = Unmarshal(HttpEntity("42")).to[Either[String, Int]]
      Await.result(testRight, 1.second.dilated) should ===(Right(42))
    }

    "eitherUnmarshaller should unmarshal its Left value" in {
      val testLeft = Unmarshal(HttpEntity("I'm not a number, I'm a free man!")).to[Either[String, Int]]
      Await.result(testLeft, 1.second.dilated) should ===(Left("I'm not a number, I'm a free man!"))
    }

    "eitherUnmarshaller report both error messages if unmarshalling failed" in {
      type ImmenseChoice = Either[Long, Int]
      val testLeft = Unmarshal(HttpEntity("I'm not a number, I'm a free man!")).to[ImmenseChoice]
      val ex = intercept[EitherUnmarshallingException] {
        Await.result(testLeft, 1.second.dilated)
      }

      ex.getMessage should include("Either[long, int]")
      ex.getMessage should include("attempted int first")
      ex.getMessage should include("Right failure: For input string")
      ex.getMessage should include("Left failure: For input string")
    }
  }

  "Unmarshaller.forContentTypes" - {
    implicit val ec: ExecutionContext = system.dispatcher

    "should handle media ranges of types with missing charset by assuming UTF-8 charset when matching" in {
      val um = Unmarshaller.stringUnmarshaller.forContentTypes(MediaTypes.`text/plain`)
      Await.result(um(HttpEntity(MediaTypes.`text/plain`.withMissingCharset, "Hêllö".getBytes(StandardCharsets.UTF_8))),
        1.second.dilated) should ===("Hêllö")
    }

    "should handle custom media types case insensitively when matching" in {
      val `application/CuStOm`: WithFixedCharset =
        MediaType.customWithFixedCharset("application", "CuStOm", HttpCharsets.`UTF-8`)
      val `application/custom`: WithFixedCharset =
        MediaType.customWithFixedCharset("application", "custom", HttpCharsets.`UTF-8`)

      val um = Unmarshaller.stringUnmarshaller.forContentTypes(`application/CuStOm`)
      Await.result(um(HttpEntity(`application/custom`, "customValue")), 1.second.dilated) should ===("customValue")
    }

    "should match a charset range against an alias of its charset" in {
      val utf16be = HttpCharset.custom("UTF-16BE", "csUTF16BE")
      val range = ContentTypeRange(MediaTypes.`text/plain`, utf16be)

      range.matches(MediaTypes.`text/plain`.withCharset(HttpCharset.custom("csutf16be"))) should ===(true)
      range.matches(MediaTypes.`text/plain`.withCharset(HttpCharsets.`UTF-16LE`)) should ===(false)
      ContentTypeRange(MediaTypes.`text/plain`, HttpCharset.custom("csUTF16BE"))
        .matches(MediaTypes.`text/plain`.withCharset(utf16be)) should ===(true)
    }

    "should unmarshal an entity that names a supported charset by an alias" in {
      // The JVM knows this alias of UTF-16BE, so the entity can be decoded under the name it was sent with.
      val utf16be = HttpCharset.custom("UTF-16BE", "UnicodeBigUnmarked")
      val um = Unmarshaller.stringUnmarshaller.forContentTypes(ContentTypeRange(MediaTypes.`text/plain`, utf16be))
      val contentType =
        ContentType.parse("text/plain; charset=UnicodeBigUnmarked").fold(errors => fail(errors.toString), identity)

      Await.result(um(HttpEntity(contentType, "Hêllö".getBytes(StandardCharsets.UTF_16BE))),
        1.second.dilated) should ===("Hêllö")

      // An alias that the JVM does not know matches the range, but the string unmarshaller cannot decode it.
      val unknownToJvm = HttpCharset.custom("UTF-16BE", "x-example-utf16be")
      val um2 =
        Unmarshaller.stringUnmarshaller.forContentTypes(ContentTypeRange(MediaTypes.`text/plain`, unknownToJvm))
      val contentType2 =
        ContentType.parse("text/plain; charset=x-example-utf16be").fold(errors => fail(errors.toString), identity)
      val failure =
        Await.result(um2(HttpEntity(contentType2, "Hêllö".getBytes(StandardCharsets.UTF_16BE))).failed,
          1.second.dilated)
      failure shouldBe a[java.nio.charset.UnsupportedCharsetException]
    }
  }

  override def afterAll() = TestKit.shutdownActorSystem(system)
}
