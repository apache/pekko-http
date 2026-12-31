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
package marshalling
package sse

import scala.concurrent.Await
import scala.concurrent.duration.DurationInt

import org.apache.pekko
import pekko.NotUsed
import pekko.http.scaladsl.model.MediaTypes.`text/event-stream`
import pekko.http.scaladsl.model.sse.ServerSentEvent
import pekko.http.scaladsl.server.Directives
import pekko.http.scaladsl.testkit.RouteTest
import pekko.http.scaladsl.testkit.TestFrameworkInterface.Scalatest
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class EventStreamMarshallingSpec extends AnyWordSpec with Matchers with RouteTest with Scalatest {
  import Directives._

  import pekko.http.scaladsl.marshalling.sse.EventStreamMarshalling._

  "A source of ServerSentEvents" should {
    "be marshallable to a HTTP response" in {
      val events = List(ServerSentEvent("1"), ServerSentEvent("2\r\n 3"))
      val route = complete(Source(events))
      Get() ~> route ~> check {
        mediaType shouldBe `text/event-stream`
        Await.result(responseEntity.dataBytes.runWith(Sink.seq), 3.seconds) shouldBe
        Seq(ByteString("data:1\n\n"), ByteString("data:2\ndata:  3\n\n"))
      }
    }

    "keep the line ends of the data when read back" in {
      import pekko.http.scaladsl.unmarshalling.sse.EventStreamUnmarshalling._

      val events = List(
        ServerSentEvent("a\rb"),
        ServerSentEvent("a\r\nb", "type", "id"),
        ServerSentEvent("a\revent:other\rid:other\rretry:1", "type", "id"),
        ServerSentEvent("a\r\rdata:b"))
      val route = complete(Source(events))
      Get() ~> route ~> check {
        val received = Await.result(responseAs[Source[ServerSentEvent, NotUsed]].runWith(Sink.seq), 3.seconds)
        received shouldBe List(
          ServerSentEvent("a\nb"),
          ServerSentEvent("a\nb", "type", "id"),
          ServerSentEvent("a\nevent:other\nid:other\nretry:1", "type", "id"),
          ServerSentEvent("a\n\ndata:b"))
      }
    }

    "keep leading spaces when read back" in {
      import pekko.http.scaladsl.unmarshalling.sse.EventStreamUnmarshalling._

      val events = List(
        ServerSentEvent(" "),
        ServerSentEvent(" a"),
        ServerSentEvent("a\n  b\n\n \n c "),
        ServerSentEvent("a", " type", " id"),
        ServerSentEvent("a", " ", " "))
      val route = complete(Source(events))
      Get() ~> route ~> check {
        Await.result(responseAs[Source[ServerSentEvent, NotUsed]].runWith(Sink.seq), 3.seconds) shouldBe events
      }
    }
  }
}
