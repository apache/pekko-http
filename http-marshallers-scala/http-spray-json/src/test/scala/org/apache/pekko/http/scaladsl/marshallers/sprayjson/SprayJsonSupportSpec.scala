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

package org.apache.pekko.http.scaladsl.marshallers.sprayjson

import scala.concurrent.{ Await, ExecutionContext }
import scala.concurrent.duration._

import spray.json.{ JsArray, JsNumber, JsObject, JsString, JsValue }
import spray.json.RootJsonFormat

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.http.scaladsl.marshalling.Marshal
import pekko.http.scaladsl.model.MessageEntity
import pekko.http.scaladsl.unmarshalling.Unmarshal
import pekko.util.ByteString

import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class SprayJsonSupportSpec extends AnyWordSpec with Matchers with ScalaFutures with BeforeAndAfterAll {
  import SprayJsonSupport._
  import SprayJsonSupportSpec._
  import spray.json.DefaultJsonProtocol._

  implicit val exampleFormat: RootJsonFormat[Example] = jsonFormat1(Example.apply)
  implicit val sys: ActorSystem = ActorSystem("SprayJsonSupportSpec")
  implicit val ec: ExecutionContext = sys.dispatcher

  override def afterAll(): Unit = {
    Await.result(sys.terminate(), 10.seconds)
    super.afterAll()
  }

  val TestString =
    "Contains all UTF-8 characters: 2-byte: £, 3-byte: ﾖ, 4-byte: 😁, 4-byte as a literal surrogate pair: \uD83D\uDE01"

  "SprayJsonSupport" should {
    "allow round trip via Marshal / Unmarshal case class <-> HttpEntity" in {
      val init = Example(TestString)

      val js = Marshal(init).to[MessageEntity].futureValue
      val example = Unmarshal(js).to[Example].futureValue

      example should ===(init)
    }
    "allow round trip via Marshal / Unmarshal JsValue <-> HttpEntity" in {
      val init = JsArray(JsString(TestString))

      val js = Marshal(init).to[MessageEntity].futureValue
      val example = Unmarshal(js).to[JsValue].futureValue

      example should ===(init)
    }
    "allow Unmarshalling from ByteString -> case class" in {
      val init = Example(TestString)
      val js = ByteString(s"""{"username": "$TestString"}""")
      val example = Unmarshal(js).to[Example].futureValue

      example should ===(init)
    }
    "allow Unmarshalling from a sliced ByteString that is not compact" in {
      val json = s"""{"username": "$TestString", "id": 12345, "score": -1.5e3}"""
      val js = (ByteString("garbage") ++ ByteString(json) ++ ByteString("garbage")).compact.drop(7).dropRight(7)
      js.isCompact should ===(false)

      Unmarshal(js).to[JsValue].futureValue should ===(
        JsObject("username" -> JsString(TestString), "id" -> JsNumber(12345), "score" -> JsNumber(-1500)))
    }
    "allow Unmarshalling from a ByteString made of several fragments" in {
      val json = ByteString(s"""{"username": "$TestString", "id": 12345, "score": -1.5e3}""")
      // split inside a multi-byte character and inside a number, each fragment has its own array
      val js = json.grouped(5).map(group => ByteString(group.toArray)).foldLeft(ByteString.empty)(_ ++ _)
      js.isCompact should ===(false)

      Unmarshal(js).to[JsValue].futureValue should ===(
        JsObject("username" -> JsString(TestString), "id" -> JsNumber(12345), "score" -> JsNumber(-1500)))
    }
  }

  "SprayJsonByteStringParserInput" should {
    "slice strings and char arrays at an offset" in {
      val input = new SprayJsonByteStringParserInput(ByteString("xx£ﾖ12345yy").drop(1))

      // "x£ﾖ12345yy": '£' is 2 bytes and 'ﾖ' is 3 bytes
      input.length should ===(13)
      input.sliceString(1, 6) should ===("£ﾖ")
      input.sliceString(6, 11) should ===("12345")
      new String(input.sliceCharArray(6, 11)) should ===("12345")
    }
  }
}

object SprayJsonSupportSpec {
  case class Example(username: String)
}
