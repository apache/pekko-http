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
import pekko.http.scaladsl.settings.OversizedSseStrategy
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
    "report the id and retry of events without data with the next dispatched event" in {
      val input = Vector(
        "id: 42",
        "",
        "data: id",
        "",
        "retry: 250",
        "",
        "data: retry",
        "",
        "id: 1",
        "",
        "id: 2",
        "retry: 5",
        "",
        ": a comment only",
        "",
        "data: both",
        "",
        "id: 3",
        "retry: 7",
        "",
        "data: own",
        "id: 4",
        "retry: 8",
        "",
        "id: 5",
        "",
        "id",
        "",
        "data: reset",
        "",
        "event: no-data",
        "id: 6",
        "",
        "data: type",
        "")
      Source(input)
        .via(new ServerSentEventParser(1048576, emitEmptyEvents = false))
        .runWith(Sink.seq)
        .map(
          _ shouldBe Vector(
            ServerSentEvent("id", None, Some("42")),
            ServerSentEvent("retry", 250),
            ServerSentEvent("both", None, Some("2"), Some(5)),
            ServerSentEvent("own", None, Some("4"), Some(8)),
            ServerSentEvent("reset", None, Some("")),
            // the type of an event without data is dropped, its id is not
            ServerSentEvent("type", None, Some("6"))))
    }
    "report the id and retry of a filtered heartbeat with the next dispatched event" in {
      val input = Vector("data:", "id: 7", "retry: 9", "", "data: next", "")
      for {
        filtered <- Source(input)
          .via(new ServerSentEventParser(1048576, emitEmptyEvents = false))
          .runWith(Sink.seq)
        all <- Source(input)
          .via(new ServerSentEventParser(1048576, emitEmptyEvents = true))
          .runWith(Sink.seq)
      } yield {
        filtered shouldBe Vector(ServerSentEvent("next", None, Some("7"), Some(9)))
        all shouldBe Vector(ServerSentEvent("", None, Some("7"), Some(9)), ServerSentEvent("next"))
      }
    }
    "not count a kept id and retry towards the size of the next event" in {
      // "id: 12345" and "retry: 100" are kept. They are not part of the event that follows, which is within the
      // limit of 24 as it is received, so it is dispatched as it was before these fields were kept.
      val kept = Vector("id: 12345", "retry: 100", "", "data: 0123456789", "")
      // The same fields in one event are over the limit. Its id and retry were read before the line that is too
      // much, so they are kept in turn.
      val oversized = Vector("id: 67890", "retry: 200", "data: 0123456789", "", "data: next", "")
      for {
        failing <- Source(kept)
          .via(new ServerSentEventParser(24, emitEmptyEvents = false))
          .runWith(Sink.seq)
        skipping <- Source(kept ++ oversized)
          .via(new ServerSentEventParser(24, emitEmptyEvents = false, OversizedSseStrategy.LogAndSkip))
          .runWith(Sink.seq)
      } yield {
        failing shouldBe Vector(ServerSentEvent("0123456789", None, Some("12345"), Some(100)))
        skipping shouldBe Vector(
          ServerSentEvent("0123456789", None, Some("12345"), Some(100)),
          ServerSentEvent("next", None, Some("67890"), Some(200)))
      }
    }
    "count an id that replaces a kept one towards the size of its own event" in {
      // "id: 6" and the data line are 25 together, one more than the limit. The kept "id: 12345" is not subtracted.
      val input = Vector("id: 12345", "", "id: 6", "data: 012345678901234", "", "data: next", "")
      Source(input)
        .via(new ServerSentEventParser(24, emitEmptyEvents = false, OversizedSseStrategy.LogAndSkip))
        .runWith(Sink.seq)
        .map(_ shouldBe Vector(ServerSentEvent("next", None, Some("6"))))
    }
    "keep the id and retry over an oversized event that is skipped or sent to dead letters" in {
      val input = Vector(
        "id: 1",
        "retry: 2",
        "",
        "data: 0123456789012345678901234",
        // the rest of an oversized event is skipped without being read
        "data: more",
        "id: 9",
        "",
        "data: next",
        "",
        "data: last",
        "")
      val expected = Vector(ServerSentEvent("next", None, Some("1"), Some(2)), ServerSentEvent("last"))
      for {
        skipped <- Source(input)
          .via(new ServerSentEventParser(24, emitEmptyEvents = false, OversizedSseStrategy.LogAndSkip))
          .runWith(Sink.seq)
        deadLettered <- Source(input)
          .via(new ServerSentEventParser(24, emitEmptyEvents = false, OversizedSseStrategy.DeadLetter))
          .runWith(Sink.seq)
      } yield {
        skipped shouldBe expected
        deadLettered shouldBe expected
      }
    }
    "report a kept id with an oversized event that is truncated, or in the failure for it" in {
      val input = Vector("id: 1", "", "data: ok", "data: 0123456789012345678", "", "data: next", "")
      for {
        truncated <- Source(input)
          .via(new ServerSentEventParser(24, emitEmptyEvents = false, OversizedSseStrategy.Truncate))
          .runWith(Sink.seq)
        failure <- recoverToExceptionIf[IllegalStateException] {
          Source(input)
            .via(new ServerSentEventParser(24, emitEmptyEvents = false, OversizedSseStrategy.FailStream))
            .runWith(Sink.seq)
        }
      } yield {
        // the truncated event is dispatched, so it is the one that reports the kept id
        truncated shouldBe Vector(ServerSentEvent("ok", None, Some("1")), ServerSentEvent("next"))
        // the id in the message is the one the event would have been dispatched with
        failure.getMessage should startWith("Oversized SSE Event at ID: 1 with size: ")
        failure.getMessage should include("exceeds max-event-size: 24.")
      }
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
