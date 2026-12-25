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

import org.apache.pekko
import pekko.http.scaladsl.model.sse.ServerSentEvent
import pekko.stream.scaladsl.{ Sink, Source }

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec

final class ServerSentEventParserSpec extends AsyncWordSpec with Matchers with BaseUnmarshallingSpec {

  "A ServerSentEventParser" should {
    "parse ServerSentEvents correctly (and filter empty events)" in {
      val input = """|data: event 1 line 1
                     |data:event 1 line 2
                     |
                     |data: event 2
                     |:This is a comment and must be ignored
                     |ignore: this is an ignored field
                     |event: Only the last event should be considered
                     |event: event 2 event
                     |id: Only the last id should be considered
                     |id: 42
                     |retry: 123
                     |retry: 512
                     |
                     |
                     |event
                     |:no data means event gets ignored
                     |
                     |data:
                     |
                     |data
                     |:empty data is considered an event
                     |
                     |data:
                     |:empty data means event gets ignored
                     |
                     |data: event 3
                     |id
                     |event
                     |retry
                     |:empty id is possible
                     |:empty event is ignored
                     |:empty retry is ignored
                     |
                     |data: event 4
                     |event:
                     |retry: not numeric
                     |:empty event is ignored
                     |:invalid retry is ignored
                     |
                     |data: incomplete
                     |""".stripMargin
      Source(input.linesIterator.toVector)
        .via(new ServerSentEventParser(1048576, emitEmptyEvents = false))
        .runWith(Sink.seq)
        .map(
          _ shouldBe Vector(
            ServerSentEvent("event 1 line 1\nevent 1 line 2"),
            ServerSentEvent("event 2", Some("event 2 event"), Some("42"), Some(512)),
            ServerSentEvent("event 3", None, Some("")),
            ServerSentEvent("event 4")))
    }
    "parse data values containing Unicode line terminators (U+0085, U+2028, U+2029)" in {
      // WHATWG SSE spec: lines end only on CR/LF/CRLF; these Unicode chars are ordinary content
      val nel = "\u0085" // NEL
      val ls = "\u2028" // LINE SEPARATOR
      val ps = "\u2029" // PARAGRAPH SEPARATOR
      val input = Vector(
        s"data: before${nel}after",
        "",
        s"data: before${ls}after",
        "",
        s"data: before${ps}after",
        "")
      Source(input)
        .via(new ServerSentEventParser(1048576, emitEmptyEvents = false))
        .runWith(Sink.seq)
        .map(
          _ shouldBe Vector(
            ServerSentEvent(s"before${nel}after"),
            ServerSentEvent(s"before${ls}after"),
            ServerSentEvent(s"before${ps}after")))
    }
    "parse ServerSentEvents correctly (and pass empty events)" in {
      val input = """|data: event 1 line 1
                     |data:event 1 line 2
                     |
                     |data: event 2
                     |:This is a comment and must be ignored
                     |ignore: this is an ignored field
                     |event: Only the last event should be considered
                     |event: event 2 event
                     |id: Only the last id should be considered
                     |id: 42
                     |retry: 123
                     |retry: 512
                     |
                     |
                     |event
                     |:no data means event gets ignored
                     |
                     |data:
                     |
                     |data
                     |:empty data is considered an event
                     |
                     |data:
                     |:empty data means event gets ignored
                     |
                     |data: event 3
                     |id
                     |event
                     |retry
                     |:empty id is possible
                     |:empty event is ignored
                     |:empty retry is ignored
                     |
                     |data: event 4
                     |event:
                     |retry: not numeric
                     |:empty event is ignored
                     |:invalid retry is ignored
                     |
                     |data: incomplete
                     |""".stripMargin
      Source(input.linesIterator.toVector)
        .via(new ServerSentEventParser(1048576, emitEmptyEvents = true))
        .runWith(Sink.seq)
        .map(
          _ shouldBe Vector(
            ServerSentEvent("event 1 line 1\nevent 1 line 2"),
            ServerSentEvent("event 2", Some("event 2 event"), Some("42"), Some(512)),
            // Separate blocks with `data:`, bare `data` and `data:` each dispatch a heartbeat.
            ServerSentEvent.heartbeat,
            ServerSentEvent.heartbeat,
            ServerSentEvent.heartbeat,
            ServerSentEvent("event 3", None, Some("")),
            ServerSentEvent("event 4")))
    }
    "ignore a retry field whose value has anything but digits, or is too large" in {
      val ignored = List("+512", "+0", "-1", " 512", "512 ", "5 12", "", "2147483648", "\u0665\u0661\u0662")
      val input = ignored.zipWithIndex.flatMap { case (retry, ix) => List(s"data: $ix", s"retry: $retry", "") } ++
        List("data: valid", "retry: 0512", "", "data: zero", "retry: 512", "retry: 0", "", "data: kept", "retry: 512",
          "retry: -1", "")
      Source(input)
        .via(new ServerSentEventParser(1048576, emitEmptyEvents = false))
        .runWith(Sink.seq)
        .map(
          _ shouldBe
          ignored.indices.map(ix => ServerSentEvent(ix.toString)) ++
          Vector(ServerSentEvent("valid", 512), ServerSentEvent("zero", 0), ServerSentEvent("kept", 512)))
    }
    "ignore an id field whose value contains U+0000 NULL" in {
      val input = Vector(
        "data: only",
        "id: a\u0000b",
        "",
        "data: after",
        "id: kept",
        "id: \u0000",
        "",
        "data: before",
        "id: \u0000",
        "id: set",
        "",
        "data: no-nul",
        "id: 0",
        "")
      Source(input)
        .via(new ServerSentEventParser(1048576, emitEmptyEvents = false))
        .runWith(Sink.seq)
        .map(
          _ shouldBe Vector(
            ServerSentEvent("only"),
            ServerSentEvent("after", None, Some("kept")),
            ServerSentEvent("before", None, Some("set")),
            ServerSentEvent("no-nul", None, Some("0"))))
    }
    "clear the event type that was set earlier in the same event with an empty event field" in {
      val input = Vector(
        "event: foo",
        "event:",
        "data: colon",
        "",
        "event: foo",
        "event",
        "data: bare",
        "",
        "event: foo",
        "event: ",
        "data: space",
        "",
        "event: foo",
        "event:",
        "event: bar",
        "data: set-again",
        "",
        "event: foo",
        "event:  ",
        "data: blank-type",
        "")
      Source(input)
        .via(new ServerSentEventParser(1048576, emitEmptyEvents = false))
        .runWith(Sink.seq)
        .map(
          _ shouldBe Vector(
            ServerSentEvent("colon"),
            ServerSentEvent("bare"),
            ServerSentEvent("space"),
            ServerSentEvent("set-again", "bar"),
            // only one space after the colon is removed, the second one is the type
            ServerSentEvent("blank-type", " ")))
    }
    "preserve leading, internal, and trailing empty data fields while ignoring comment-only events" in {
      val input = Vector(
        ": comment only",
        "",
        "event: no-data",
        "",
        "data:",
        "",
        "data",
        "",
        "data: ",
        "",
        "data:  ",
        "",
        "data:",
        "data: leading",
        "",
        "data: a",
        "data:",
        "data",
        "data: b",
        "",
        "data: trailing",
        "data:",
        "",
        "data",
        "data:",
        "")
      val nonEmpty = Vector(
        ServerSentEvent(" "),
        ServerSentEvent("\nleading"),
        ServerSentEvent("a\n\n\nb"),
        ServerSentEvent("trailing\n"),
        ServerSentEvent("\n"))

      for {
        filtered <- Source(input)
          .via(new ServerSentEventParser(1048576, emitEmptyEvents = false))
          .runWith(Sink.seq)
        all <- Source(input)
          .via(new ServerSentEventParser(1048576, emitEmptyEvents = true))
          .runWith(Sink.seq)
      } yield {
        filtered shouldBe nonEmpty
        all shouldBe (Vector.fill(3)(ServerSentEvent.heartbeat) ++ nonEmpty)
      }
    }
  }
}
