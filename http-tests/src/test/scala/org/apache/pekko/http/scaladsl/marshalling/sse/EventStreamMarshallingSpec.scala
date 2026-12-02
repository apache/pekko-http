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
import pekko.http.scaladsl.model.MediaTypes.`text/event-stream`
import pekko.http.scaladsl.model.sse.ServerSentEvent
import pekko.http.scaladsl.server.Directives
import pekko.http.scaladsl.testkit.RouteTest
import pekko.http.scaladsl.testkit.TestFrameworkInterface.Scalatest
import pekko.http.scaladsl.unmarshalling.sse.EventStreamParser
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class EventStreamMarshallingSpec extends AnyWordSpec with Matchers with RouteTest with Scalatest {
  import Directives._

  import pekko.http.scaladsl.marshalling.sse.EventStreamMarshalling._

  "A source of ServerSentEvents" should {
    "preserve one space as an event's data through the production SSE parser" in {
      Get() ~> complete(Source.single(ServerSentEvent(" "))) ~> check {
        val parsed = responseEntity.dataBytes.via(EventStreamParser(4096, 8192, emitEmptyEvents = false))
        Await.result(parsed.runWith(Sink.seq), 3.seconds).map(_.data) shouldBe Seq(" ")
      }
    }

    "be marshallable to a HTTP response" in {
      val events = List(ServerSentEvent("1"), ServerSentEvent("2\r\n 3"))
      val route = complete(Source(events))
      Get() ~> route ~> check {
        mediaType shouldBe `text/event-stream`
        Await.result(responseEntity.dataBytes.runWith(Sink.seq), 3.seconds) shouldBe
        Seq(ByteString("data:1\n\n"), ByteString("data:2\ndata:  3\n\n"))
      }
    }
  }
}
