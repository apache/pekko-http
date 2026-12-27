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
  }

  "Unmarshaller.UnsupportedContentTypeException" - {
    import Unmarshaller.UnsupportedContentTypeException
    import MediaTypes.{ `image/png`, `text/plain` }

    "should be equal to another one with the same content types" in {
      val a = UnsupportedContentTypeException(Some(ContentTypes.`application/json`), `image/png`)
      val b = UnsupportedContentTypeException(Some(ContentTypes.`application/json`), `image/png`)
      a should ===(b)
      a.hashCode should ===(b.hashCode)
    }
    "should not be equal to another one with different content types" in {
      val a = UnsupportedContentTypeException(Some(ContentTypes.`application/json`), `image/png`)
      a should !==(UnsupportedContentTypeException(Some(ContentTypes.`application/json`), `text/plain`))
      a should !==(UnsupportedContentTypeException(Some(ContentTypes.`text/csv(UTF-8)`), `image/png`))
    }
    "should be equal to an exception of the Java DSL only if the content types are the same, in both directions" in {
      import scala.jdk.OptionConverters._
      type JavaException = pekko.http.javadsl.unmarshalling.Unmarshaller.UnsupportedContentTypeException
      def javaException(actual: Option[ContentType], supported: ContentTypeRange): JavaException =
        new JavaException(actual.map(c => c: pekko.http.javadsl.model.ContentType).toJava, supported)

      val json = Some(ContentTypes.`application/json`)
      val scalaException: JavaException = UnsupportedContentTypeException(json, `image/png`)

      val same = javaException(json, `image/png`)
      scalaException.equals(same) should ===(true)
      same.equals(scalaException) should ===(true)
      scalaException.hashCode should ===(same.hashCode)
      same.toScala() should ===(scalaException)

      Seq(javaException(json, `text/plain`), javaException(None, `image/png`)).foreach { other =>
        scalaException.equals(other) should ===(false)
        other.equals(scalaException) should ===(false)
      }
    }
  }

  override def afterAll() = TestKit.shutdownActorSystem(system)
}
