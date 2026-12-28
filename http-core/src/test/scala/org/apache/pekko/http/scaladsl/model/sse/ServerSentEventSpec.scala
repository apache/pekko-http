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

package org.apache.pekko.http
package scaladsl
package model
package sse

import org.apache.pekko.util.ByteString
import org.scalatestplus.scalacheck.ScalaCheckDrivenPropertyChecks
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class ServerSentEventSpec extends AnyWordSpec with Matchers with ScalaCheckDrivenPropertyChecks {

  "Creating a ServerSentEvent" should {
    "throw an IllegalArgumentException if type contains a \n or \r character" in {
      an[IllegalArgumentException] should be thrownBy ServerSentEvent("data", "type\n")
      an[IllegalArgumentException] should be thrownBy ServerSentEvent("data", "type\rtype")
    }

    "throw an IllegalArgumentException if id contains a \n or \r character" in {
      an[IllegalArgumentException] should be thrownBy ServerSentEvent("data", id = Some("id\n"))
      an[IllegalArgumentException] should be thrownBy ServerSentEvent("data", id = Some("id\rid"))
    }

    "throw an IllegalArgumentException if retry is negative" in {
      forAll("retry") { (n: Int) =>
        whenever(n < 0) {
          an[IllegalArgumentException] should be thrownBy ServerSentEvent("data", n)
        }
      }
    }
  }

  "A ServerSentEvent heartbeat" should {
    "be an empty ServerSentEvent" in {
      val event = ServerSentEvent.heartbeat
      event shouldBe ServerSentEvent("")
    }
  }

  "Calling encode" should {
    "return a single data line" in {
      val event = ServerSentEvent("data")
      event.encode shouldBe ByteString.fromString("data:data\n\n")
    }

    "add a space before a value that starts with a space, because the receiver removes one" in {
      ServerSentEvent(" ").encode shouldBe ByteString.fromString("data:  \n\n")
      ServerSentEvent("  data ").encode shouldBe ByteString.fromString("data:   data \n\n")
      ServerSentEvent(" data1\ndata2\r\n data3\r\r ").encode shouldBe ByteString.fromString(
        "data:  data1\ndata:data2\ndata:  data3\ndata:\ndata:  \n\n")
      ServerSentEvent("data", " type", " id").encode shouldBe ByteString.fromString(
        "data:data\nevent:  type\nid:  id\n\n")
    }

    "not add a space before a value that starts with a tab" in {
      ServerSentEvent("\tdata", "\ttype", "\tid").encode shouldBe ByteString.fromString(
        "data:\tdata\nevent:\ttype\nid:\tid\n\n")
    }

    "return multiple data lines" in {
      val event = ServerSentEvent("data1\ndata2\n")
      event.encode shouldBe ByteString.fromString("data:data1\ndata:data2\ndata:\n\n")
    }

    "return data lines and an event line" in {
      val event = ServerSentEvent("data1\ndata2", "type")
      event.encode shouldBe ByteString.fromString("data:data1\ndata:data2\nevent:type\n\n")
    }

    "return a data line and an id line" in {
      val event = ServerSentEvent("data", id = Some("id"))
      event.encode shouldBe ByteString.fromString("data:data\nid:id\n\n")
    }

    "return a retry line for a retry of zero" in {
      ServerSentEvent("data", 0).encode shouldBe ByteString.fromString("data:data\nretry:0\n\n")
    }

    "return a data line and a retry line" in {
      val event = ServerSentEvent("data", 42)
      event.encode shouldBe ByteString.fromString("data:data\nretry:42\n\n")
    }

    "return all possible lines" in {
      val event = ServerSentEvent("data", Some("type"), Some("id"), Some(42))
      event.encode shouldBe ByteString.fromString("data:data\nevent:type\nid:id\nretry:42\n\n")
    }

    "not return and an event line for an empty type" in {
      val event = ServerSentEvent("data1\ndata2", "")
      event.encode shouldBe ByteString.fromString("data:data1\ndata:data2\n\n")
    }

    "return a data line for each line that ends with a \\r" in {
      val event = ServerSentEvent("data1\rdata2\r")
      event.encode shouldBe ByteString.fromString("data:data1\ndata:data2\ndata:\n\n")
    }

    "return a single line end for a \\r\\n" in {
      val event = ServerSentEvent("data1\r\ndata2\n\rdata3")
      event.encode shouldBe ByteString.fromString("data:data1\ndata:data2\ndata:\ndata:data3\n\n")
    }

    "keep text after a \\r in the data of the event" in {
      val event = ServerSentEvent("data\revent:other\r\rdata:more", "type", "id")
      event.encode shouldBe ByteString.fromString(
        "data:data\ndata:event:other\ndata:\ndata:data:more\nevent:type\nid:id\n\n")
    }
  }
}
