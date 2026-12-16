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
package unmarshalling
package sse

import java.util.{ List => JList }

import scala.concurrent.Future

import org.apache.pekko
import pekko.NotUsed
import pekko.http.scaladsl.model.HttpEntity
import pekko.http.scaladsl.model.MediaTypes.`text/event-stream`
import pekko.http.scaladsl.model.sse.ServerSentEvent
import pekko.http.scaladsl.settings.ServerSentEventSettings
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec

object EventStreamUnmarshallingSpec {

  val events: Seq[ServerSentEvent] =
    1.to(666).map(n => ServerSentEvent(n.toString))

  // Also used by EventStreamUnmarshallingTest.java
  val eventsAsJava: JList[javadsl.model.sse.ServerSentEvent] = {
    import scala.jdk.CollectionConverters._
    events.asJava.asInstanceOf[JList[javadsl.model.sse.ServerSentEvent]]
  }

  // Also used by EventStreamUnmarshallingTest.java
  val entity: HttpEntity = streamEntity(events)

  def streamEntity(events: Seq[ServerSentEvent]): HttpEntity =
    HttpEntity(`text/event-stream`, Source(events).map(_.encode))
}

final class EventStreamUnmarshallingSpec extends AsyncWordSpec with Matchers with BaseUnmarshallingSpec {
  import EventStreamUnmarshallingSpec._

  import pekko.http.scaladsl.unmarshalling.sse.EventStreamUnmarshalling._

  "A HTTP entity with media-type text/event-stream" should {
    "be unmarshallable to an EventStream" in {
      Unmarshal(entity)
        .to[Source[ServerSentEvent, NotUsed]]
        .flatMap(_.runWith(Sink.seq))
        .map(_ shouldBe events)
    }
    "ignore one leading UTF-8 BOM without counting it as line data" in {
      val settings = ServerSentEventSettings(system).withLineLength(10).withMaxEventSize(11)
      implicit val fromEventsStream = EventStreamUnmarshalling.fromEventsStream(settings)

      val bom = ByteString.fromArray(Array(0xEF.toByte, 0xBB.toByte, 0xBF.toByte))
      val payload = ByteString("data:hello\n\ndata:a\uFEFFb\n\n")
      val unknownField = bom ++ ByteString("data:!\n\n")
      val newline = ByteString("\n")
      val inputs = Vector(
        Vector(payload),
        Vector(bom ++ payload),
        Vector(bom.take(1), bom.drop(1) ++ payload),
        Vector(bom.take(2), bom.drop(2) ++ payload),
        Vector(bom.take(1), bom.slice(1, 2), bom.drop(2) ++ payload),
        Vector(newline ++ unknownField ++ payload),
        Vector(bom ++ newline ++ unknownField ++ payload),
        Vector(bom ++ unknownField ++ payload))
      val expected = Vector(ServerSentEvent("hello"), ServerSentEvent("a\uFEFFb"))

      Future.traverse(inputs) { chunks =>
        Unmarshal(HttpEntity(`text/event-stream`, Source(chunks)))
          .to[Source[ServerSentEvent, NotUsed]]
          .flatMap(_.runWith(Sink.seq))
      }.map(_ shouldBe Vector.fill(inputs.size)(expected))
    }

    "not receive any empty events by default" in {
      Unmarshal(streamEntity(ServerSentEvent.heartbeat +: events :+ ServerSentEvent.heartbeat))
        .to[Source[ServerSentEvent, NotUsed]]
        .flatMap(_.runWith(Sink.seq))
        .map(_ shouldBe events)
    }
    "receive empty events when enabled" in {
      val allEvents = ServerSentEvent.heartbeat +: events :+ ServerSentEvent.heartbeat
      implicit val fromEventsStream =
        EventStreamUnmarshalling.fromEventsStream(ServerSentEventSettings(system).withEmitEmptyEvents(true))
      Unmarshal(streamEntity(allEvents))
        .to[Source[ServerSentEvent, NotUsed]]
        .flatMap(_.runWith(Sink.seq))
        .map(_ shouldBe allEvents)
    }
    "preserve blank data lines during unmarshalling" in {
      val payload = ByteString(
        ": comment\n\n" +
        "data\n\n" +
        "data:\n\n" +
        "data\ndata: first\ndata:\ndata: second\ndata\n\n" +
        "data:\ndata\n\n")
      val nonEmpty = Vector(ServerSentEvent("\nfirst\n\nsecond\n"), ServerSentEvent("\n"))

      for {
        filtered <- Unmarshal(HttpEntity(`text/event-stream`, payload))
          .to[Source[ServerSentEvent, NotUsed]]
          .flatMap(_.runWith(Sink.seq))
        all <- {
          implicit val fromEventsStream =
            EventStreamUnmarshalling.fromEventsStream(ServerSentEventSettings(system).withEmitEmptyEvents(true))
          Unmarshal(HttpEntity(`text/event-stream`, payload))
            .to[Source[ServerSentEvent, NotUsed]]
            .flatMap(_.runWith(Sink.seq))
        }
      } yield {
        filtered shouldBe nonEmpty
        all shouldBe (Vector(ServerSentEvent.heartbeat, ServerSentEvent.heartbeat) ++ nonEmpty)
      }
    }
  }
}
