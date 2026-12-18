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

package org.apache.pekko.http.scaladsl.model

import scala.collection.mutable.ListBuffer
import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration._
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.javadsl.model.headers.ModeledCustomHeaderFactory
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.headers.{ ModeledCustomHeader, ModeledCustomHeaderCompanion, RawHeader }
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.testkit.TestDuration

class ModeledCustomHeaderLookupSpec extends PekkoSpecWithMaterializer {
  private val headerName = "X-Report-Level"

  private final class ScalaReportLevel(
      override val value: String,
      override val companion: ModeledCustomHeaderCompanion[ScalaReportLevel])
      extends ModeledCustomHeader[ScalaReportLevel] {
    override def renderInRequests: Boolean = true
    override def renderInResponses: Boolean = true
  }

  private final class ScalaReportLevelCompanion extends ModeledCustomHeaderCompanion[ScalaReportLevel] {
    val parsedValues = ListBuffer.empty[String]
    val badLevel = new IllegalArgumentException("Unknown report level")
    override def name: String = headerName
    override def parse(value: String): Try[ScalaReportLevel] = {
      parsedValues += value
      value match {
        case "compact" | "full" => Success(new ScalaReportLevel(value, this))
        case _                  => Failure(badLevel)
      }
    }
  }

  private final class JavaReportLevelFactory extends ModeledCustomHeaderFactory[JavaModeledHeaderLookupFixture] {
    val parsedValues = ListBuffer.empty[String]
    val badLevel = new IllegalArgumentException("Unknown report level")
    override def name(): String = headerName
    override protected def parse(value: String): JavaModeledHeaderLookupFixture = {
      parsedValues += value
      value match {
        case "compact" | "full" => new JavaModeledHeaderLookupFixture(headerName, value)
        case _                  => throw badLevel
      }
    }
  }

  "Explicit modeled custom header lookup" should {
    "parse only the first matching raw request and response field on an HTTP/1.1 connection" in {
      val observed = Promise[HttpRequest]()
      val host = "127.0.0.1"
      val timeout = 5.seconds.dilated
      val binding = Await.result(
        Http().newServerAt(host, 0).withSettings(ServerSettings(system).withEnableHttp2(false)).bindSync { request =>
          val _ = observed.trySuccess(request)
          HttpResponse(
            status = StatusCodes.NoContent,
            headers = List(RawHeader("x-report-level", "full"), RawHeader("x-report-level", "compact")))
        },
        timeout)

      def check(message: HttpMessage, expectedFields: List[String], expectedFirst: String): Unit = {
        message.protocol shouldBe HttpProtocols.`HTTP/1.1`
        message.headers.filter(_.is("x-report-level")).map {
          case raw: RawHeader => raw.value
          case other          => fail(s"Expected a raw report level field, got $other")
        } shouldBe expectedFields

        message.header[ScalaReportLevel] shouldBe None
        message.headers[ScalaReportLevel] shouldBe empty
        message.getHeader(classOf[JavaModeledHeaderLookupFixture]).isPresent shouldBe false
        message.getHeaders(classOf[JavaModeledHeaderLookupFixture]).iterator().hasNext shouldBe false

        val companion = new ScalaReportLevelCompanion
        companion.findIn(message).map(_.map(_.value)) shouldBe Success(Some(expectedFirst))
        companion.parsedValues.toList shouldBe List(expectedFirst)

        val factory = new JavaReportLevelFactory
        factory.findIn(message).get().value() shouldBe expectedFirst
        factory.parsedValues.toList shouldBe List(expectedFirst)
      }

      try {
        val request = HttpRequest(uri = "/report",
          headers = List(RawHeader("x-report-level", "compact"), RawHeader("x-report-level", "full")))
        val response = Await.result(
          Source.single(request)
            .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
            .runWith(Sink.head),
          timeout)

        val receivedRequest = Await.result(observed.future, timeout)
        receivedRequest.method shouldBe HttpMethods.GET
        receivedRequest.uri.path.toString shouldBe "/report"
        response.status shouldBe StatusCodes.NoContent
        check(receivedRequest, List("compact", "full"), "compact")
        check(response, List("full", "compact"), "full")
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }

    "leave absent fields optional without invoking a custom parser" in {
      val message = HttpRequest(headers = List(RawHeader("X-Report-Format", "text")))
      val companion = new ScalaReportLevelCompanion
      val factory = new JavaReportLevelFactory

      val scalaResult = companion.findIn(message)
      scalaResult shouldBe Success(None)
      scalaResult.map(_.fold("compact")(_.value)) shouldBe Success("compact")
      val javaResult = factory.findIn(message)
      javaResult.isPresent shouldBe false
      javaResult.orElse(new JavaModeledHeaderLookupFixture(headerName, "compact")).value() shouldBe "compact"
      companion.parsedValues shouldBe empty
      factory.parsedValues shouldBe empty
    }

    "reparse foreign ModeledCustomHeader instances with the same field name without ClassCastException" in {
      val scalaCompanion = new ScalaReportLevelCompanion
      val scalaHeader = scalaCompanion.parse("compact").get
      val factory = new JavaReportLevelFactory
      val messageWithScalaHeader = HttpRequest(headers = List(scalaHeader))
      val converted: JavaModeledHeaderLookupFixture = factory.findIn(messageWithScalaHeader).get()
      converted.value() shouldBe "compact"
      factory.parsedValues.toList shouldBe List("compact")

      val messageWithJavaHeader = HttpRequest(headers = List(converted))
      (factory.findIn(messageWithJavaHeader).get() eq converted) shouldBe true
      factory.parsedValues.toList shouldBe List("compact")
    }

    "return an already modeled instance without reparsing it" in {
      val companion = new ScalaReportLevelCompanion
      val modeled = companion.parse("compact").get
      companion.parsedValues.clear()
      val message = HttpRequest(headers = List(modeled, RawHeader("X-Report-Level", "full")))
      val found = companion.findIn(message)
      found.map(_.map(_.value)) shouldBe Success(Some("compact"))
      (found.get.get eq modeled) shouldBe true
      companion.parsedValues shouldBe empty

      val factory = new JavaReportLevelFactory
      val javaModeled = new JavaModeledHeaderLookupFixture(headerName, "compact")
      val javaMessage = pekko.http.javadsl.model.HttpRequest.create()
        .withHeaders(java.util.List.of(javaModeled))
      val javaFound = factory.findIn(javaMessage)
      (javaFound.get() eq javaModeled) shouldBe true
      factory.parsedValues shouldBe empty
    }

    "report a custom grammar failure for the first field instead of treating it as absent" in {
      val message = HttpRequest(headers =
        List(RawHeader("X-Report-Level", "summary"), RawHeader("X-Report-Level", "compact")))
      val companion = new ScalaReportLevelCompanion
      val factory = new JavaReportLevelFactory

      companion.findIn(message) shouldBe Failure(companion.badLevel)
      val failure = intercept[IllegalArgumentException](factory.findIn(message))
      failure shouldBe theSameInstanceAs(factory.badLevel)
      companion.parsedValues.toList shouldBe List("summary")
      factory.parsedValues.toList shouldBe List("summary")
    }
  }
}
