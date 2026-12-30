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

import java.security.SecureRandom

import scala.concurrent.{ Await, ExecutionContext, Future }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util._
import pekko.http.scaladsl.marshalling.{ Marshal, MultipartMarshallers }
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.settings.ParserSettings
import pekko.http.scaladsl.model.MediaTypes._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.util.FastFuture._
import pekko.stream.scaladsl._
import pekko.testkit._
import pekko.util.ByteString

import org.scalatest.matchers.Matcher

trait MultipartUnmarshallersSpec extends PekkoSpecWithMaterializer {
  implicit val ec: ExecutionContext = system.dispatcher

  def lineFeed: String

  private val entityBuilders: Seq[(String, (ContentType, ByteString) => RequestEntity)] = Seq(
    "Strict" -> ((ct: ContentType, bytes: ByteString) => HttpEntity(ct, bytes)),
    "Default, one-byte ByteStrings" ->
    ((ct: ContentType, bytes: ByteString) =>
      HttpEntity.Default(ct, bytes.length, Source(bytes.grouped(1).toList))))

  "The MultipartUnmarshallers." should {

    "multipartGeneralUnmarshaller should correctly unmarshal 'multipart/*' content with" should {
      for ((entityName, buildEntity) <- entityBuilders) {
        s"part media parameters and quoted charset after a preceding part ($entityName)" in {
          val content = """--params
                           |Content-Type: text/plain; charset=UTF-8
                           |
                           |first
                           |--params
                           |Content-Type: text/plain; format=flowed; charset="ISO-8859-1"
                           |
                           |café
                           |--params--""".stripMarginWithNewline(lineFeed)
          val bytes = ByteString(content, "ISO-8859-1")
          val entity = buildEntity(`multipart/mixed`.withBoundary("params"), bytes)
          val partType = ContentType(`text/plain`.withParams(Map("format" -> "flowed")), HttpCharsets.`ISO-8859-1`)
          Unmarshal(entity).to[Multipart.General] should haveParts(
            Multipart.General.BodyPart.Strict(HttpEntity(ContentTypes.`text/plain(UTF-8)`, "first")),
            Multipart.General.BodyPart.Strict(HttpEntity(partType, "caf\u00e9")))
        }
      }
      "an empty part" in {
        val entity = HttpEntity(
          `multipart/mixed`.withBoundary("XYZABC"),
          ByteString("""--XYZABC
                       |--XYZABC--""".stripMarginWithNewline(lineFeed)))
        Unmarshal(entity).to[Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`)))
      }
      "two empty parts" in {
        Unmarshal(HttpEntity(
          `multipart/mixed`.withBoundary("XYZABC"),
          ByteString("""--XYZABC
                       |--XYZABC
                       |--XYZABC--""".stripMarginWithNewline(lineFeed)))).to[Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`)),
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`)))
      }
      "a part without entity and missing header separation CRLF" in {
        Unmarshal(HttpEntity(
          `multipart/mixed`.withBoundary("XYZABC"),
          ByteString("""--XYZABC
                       |Content-type: text/xml; charset=UTF-8
                       |Age: 12
                       |--XYZABC--""".stripMarginWithNewline(lineFeed)))).to[Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/xml(UTF-8)`), List(Age(12))))
      }
      "consecutive parts without header separation, each keeping its own headers" in {
        Unmarshal(HttpEntity(
          `multipart/mixed`.withBoundary("XYZABC"),
          ByteString("""--XYZABC
                       |Age: 12
                       |--XYZABC
                       |Age: 13
                       |--XYZABC
                       |--XYZABC--""".stripMarginWithNewline(lineFeed)))).to[Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`), List(Age(12))),
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`), List(Age(13))),
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`)))
      }
      "a part without header separation not carrying its Content-Type into the next part" in {
        Unmarshal(HttpEntity(
          `multipart/mixed`.withBoundary("XYZABC"),
          ByteString("""--XYZABC
                       |Content-type: text/xml; charset=UTF-8
                       |--XYZABC
                       |--XYZABC--""".stripMarginWithNewline(lineFeed)))).to[Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/xml(UTF-8)`)),
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`)))
      }
      "parts without header separation counting headers per part, not across parts" in {
        implicit val parserSettings: ParserSettings = ParserSettings(system).withMaxHeaderCount(2)
        Unmarshal(HttpEntity(
          `multipart/mixed`.withBoundary("XYZABC"),
          ByteString("""--XYZABC
                       |Age: 12
                       |X-Foo: bar
                       |--XYZABC
                       |Age: 13
                       |X-Foo: baz
                       |--XYZABC--""".stripMarginWithNewline(lineFeed)))).to[Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`),
            List(Age(12), RawHeader("X-Foo", "bar"))),
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`),
            List(Age(13), RawHeader("X-Foo", "baz"))))
      }
      "an implicitly typed part (without headers) (Strict)" in {
        Unmarshal(HttpEntity(
          `multipart/mixed`.withBoundary("XYZABC"),
          ByteString("""--XYZABC
                       |
                       |Perfectly fine part content.
                       |--XYZABC--""".stripMarginWithNewline(lineFeed)))).to[Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(HttpEntity(ContentTypes.`text/plain(UTF-8)`,
            "Perfectly fine part content.")))
      }
      "an implicitly typed part (without headers) (Default)" in {
        val content = """--XYZABC
                        |
                        |Perfectly fine part content.
                        |--XYZABC--""".stripMarginWithNewline(lineFeed)
        val byteStrings = content.map(c => ByteString(c.toString)) // one-char ByteStrings
        Unmarshal(HttpEntity.Default(`multipart/mixed`.withBoundary("XYZABC"), content.length, Source(byteStrings)))
          .to[Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(HttpEntity(ContentTypes.`text/plain(UTF-8)`,
            "Perfectly fine part content.")))
      }
      "one non-empty form-data part" in {
        Unmarshal(HttpEntity(
          `multipart/form-data`.withBoundary("-"),
          ByteString("""---
                       |Content-type: text/plain; charset=UTF8
                       |content-disposition: form-data; name="email"
                       |
                       |test@there.com
                       |-----""".stripMarginWithNewline(lineFeed)))).to[Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(
            HttpEntity(ContentTypes.`text/plain(UTF-8)`, "test@there.com"),
            List(`Content-Disposition`(ContentDispositionTypes.`form-data`, Map("name" -> "email")))))
      }
      "two different parts" in {
        Unmarshal(HttpEntity(
          `multipart/mixed`.withBoundary("12345"),
          ByteString("""--12345
                       |
                       |first part, with a trailing newline
                       |
                       |--12345
                       |Content-Type: application/octet-stream
                       |Content-Transfer-Encoding: binary
                       |
                       |filecontent
                       |--12345--""".stripMarginWithNewline(lineFeed)))).to[Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(HttpEntity(ContentTypes.`text/plain(UTF-8)`,
            s"first part, with a trailing newline${lineFeed}")),
          Multipart.General.BodyPart.Strict(
            HttpEntity(`application/octet-stream`, ByteString("filecontent")),
            List(RawHeader("Content-Transfer-Encoding", "binary"))))
      }
      "illegal headers" in (
        Unmarshal(HttpEntity(
          `multipart/form-data`.withBoundary("XYZABC"),
          ByteString("""--XYZABC
                       |Date: unknown
                       |content-disposition: form-data; name=email
                       |
                       |test@there.com
                       |--XYZABC--""".stripMarginWithNewline(lineFeed)))).to[Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(
            HttpEntity(ContentTypes.`text/plain(UTF-8)`, "test@there.com"),
            List(
              RawHeader("date", "unknown"),
              `Content-Disposition`(ContentDispositionTypes.`form-data`, Map("name" -> "email"))))))
      "a full example (Strict)" in {
        Unmarshal(HttpEntity(
          `multipart/mixed`.withBoundary("12345"),
          ByteString("""preamble and
                       |more preamble
                       |--12345
                       |
                       |first part, implicitly typed
                       |--12345
                       |Content-Type: application/octet-stream
                       |
                       |second part, explicitly typed
                       |--12345--
                       |epilogue and
                       |more epilogue""".stripMarginWithNewline(lineFeed)))).to[Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(HttpEntity(ContentTypes.`text/plain(UTF-8)`,
            "first part, implicitly typed")),
          Multipart.General.BodyPart.Strict(HttpEntity(`application/octet-stream`,
            ByteString("second part, explicitly typed"))))
      }
      "a full example (Strict) containing a CR in the body part" in {
        Unmarshal(HttpEntity(
          `multipart/mixed`.withBoundary("12345"),
          ByteString("""preamble and
                       |more preamble
                       |--12345
                       |
                       |first part, impliINSERT_CR_HEREcitly typed
                       |--12345
                       |Content-Type: application/octet-stream
                       |
                       |second part, explicitly typed
                       |--12345--
                       |epilogue and
                       |more epilogue""".stripMarginWithNewline(lineFeed).replaceAll("INSERT_CR_HERE", "\r")))).to[
          Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(HttpEntity(ContentTypes.`text/plain(UTF-8)`,
            "first part, impli\rcitly typed")),
          Multipart.General.BodyPart.Strict(HttpEntity(`application/octet-stream`,
            ByteString("second part, explicitly typed"))))
      }
      "a full example (Default)" in {
        val content = """preamble and
                        |more preamble
                        |--12345
                        |
                        |first part, implicitly typed
                        |--12345
                        |Content-Type: application/octet-stream
                        |
                        |second part, explicitly typed
                        |--12345--
                        |epilogue and
                        |more epilogue""".stripMarginWithNewline(lineFeed)
        val byteStrings = content.map(c => ByteString(c.toString)) // one-char ByteStrings
        Unmarshal(HttpEntity.Default(`multipart/mixed`.withBoundary("12345"), content.length, Source(byteStrings)))
          .to[Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(HttpEntity(ContentTypes.`text/plain(UTF-8)`,
            "first part, implicitly typed")),
          Multipart.General.BodyPart.Strict(HttpEntity(`application/octet-stream`,
            ByteString("second part, explicitly typed"))))
      }
      "a full example (Default) containing a CR in the body part" in {
        val content = """preamble and
                        |more preamble
                        |--12345
                        |
                        |first paINSERT_CR_HERErt, implicitly typed
                        |--12345
                        |Content-Type: application/octet-stream
                        |
                        |second part, explicitly typed
                        |--12345--
                        |epilogue and
                        |more epilogue""".stripMarginWithNewline(lineFeed).replaceAll("INSERT_CR_HERE", "\r")
        val byteStrings = content.map(c => ByteString(c.toString)) // one-char ByteStrings
        Unmarshal(HttpEntity.Default(`multipart/mixed`.withBoundary("12345"), content.length, Source(byteStrings)))
          .to[Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(HttpEntity(ContentTypes.`text/plain(UTF-8)`,
            "first pa\rrt, implicitly typed")),
          Multipart.General.BodyPart.Strict(HttpEntity(`application/octet-stream`,
            ByteString("second part, explicitly typed"))))
      }
      for ((entityName, buildEntity) <- entityBuilders) {
        s"a preamble that contains the boundary in lines with another line end ($entityName)" in {
          // RFC 2046, section 5.1.1: the preamble is to be ignored, the first boundary line tells the line end in use
          val otherLineFeed = if (lineFeed == "\n") "\r\n" else "\n"
          for (preambleLine <- Seq("the boundary is XYZABC", "the boundary line is --XYZABC")) {
            val bytes = ByteString(
              preambleLine + otherLineFeed +
              """more preamble
                |--XYZABC
                |Age: 12
                |
                |first
                |--XYZABC--""".stripMarginWithNewline(lineFeed))
            withClue(s"preamble line '$preambleLine': ") {
              Unmarshal(buildEntity(`multipart/mixed`.withBoundary("XYZABC"), bytes)).to[Multipart.General] should
              haveParts(
                Multipart.General.BodyPart.Strict(HttpEntity(ContentTypes.`text/plain(UTF-8)`, "first"),
                  List(Age(12))))
            }
          }
        }
      }
      "a boundary with spaces" in {
        Unmarshal(HttpEntity(
          `multipart/mixed`.withBoundary("simple boundary"),
          ByteString("""--simple boundary
                       |--simple boundary--""".stripMarginWithNewline(lineFeed)))).to[
          Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`)))
      }
      "a boundary of more than 70 characters" in {
        // RFC 2046 limits the boundary that a composer creates, not the one that a parser accepts
        val boundary = "0123456789" * 10
        Unmarshal(HttpEntity(
          `multipart/mixed`.withBoundary(boundary),
          ByteString(s"--$boundary$lineFeed${lineFeed}data$lineFeed--$boundary--"))).to[
          Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(HttpEntity(ContentTypes.`text/plain(UTF-8)`, "data")))
      }
      "parts without header separation in a streamed entity" in {
        // the stream of each of these parts has to be cancelled for the next part to arrive
        val bytes = ByteString("""--XYZABC
                                 |Age: 12
                                 |--XYZABC
                                 |--XYZABC
                                 |Age: 13
                                 |--XYZABC--""".stripMarginWithNewline(lineFeed))
        Unmarshal(HttpEntity.Default(`multipart/mixed`.withBoundary("XYZABC"), bytes.length, Source.single(bytes)))
          .to[Multipart.General] should haveParts(
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`), List(Age(12))),
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`)),
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`), List(Age(13))))
      }
      "content that is split at any position" in {
        val bytes = ByteString(
          """preamble with --XYZABC and
            |--XYZABCD in it
            |--XYZABC
            |Age: 12
            |X-Foo: a: b
            | c
            |
            |first
            |--XYZABC
            |Age: 13
            |--XYZABC
            |--XYZABC
            |
            |--XYZ
            |--XYZABC--""".stripMarginWithNewline(lineFeed))
        val expected = haveParts[Multipart.General](
          Multipart.General.BodyPart.Strict(HttpEntity(ContentTypes.`text/plain(UTF-8)`, "first"),
            List(Age(12), RawHeader("X-Foo", "a: b c"))),
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`), List(Age(13))),
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`)),
          Multipart.General.BodyPart.Strict(HttpEntity(ContentTypes.`text/plain(UTF-8)`, "--XYZ")))
        def unmarshal(parts: List[ByteString]) =
          Unmarshal(HttpEntity.Default(`multipart/mixed`.withBoundary("XYZABC"), bytes.length, Source(parts)))
            .to[Multipart.General]

        for (ix <- 1 until bytes.length)
          withClue(s"split at $ix: ")(unmarshal(List(bytes.take(ix), bytes.drop(ix))) should expected)
        withClue("split everywhere: ")(unmarshal(bytes.grouped(1).toList) should expected)
      }
      for ((entityName, buildEntity) <- entityBuilders) {
        s"transport padding after the first and the closing boundary ($entityName)" in {
          // RFC 2046, section 5.1.1: spaces and tabs may follow the boundary of a delimiter line
          val bytes = ByteString(
            """--XYZABC<SP>
              |Age: 12
              |
              |first
              |--XYZABC--<SP>
              |""".stripMarginWithNewline(lineFeed).replace("<SP>", " "))
          Unmarshal(buildEntity(`multipart/mixed`.withBoundary("XYZABC"), bytes)).to[Multipart.General] should
          haveParts(
            Multipart.General.BodyPart.Strict(HttpEntity(ContentTypes.`text/plain(UTF-8)`, "first"), List(Age(12))))
        }
      }
      "transport padding after boundaries, in content that is split at any position" in {
        val longestPadding = " \t" * 39
        val bytes = ByteString(
          """preamble
            |--XYZABC<TAB>with more preamble
            |--XYZABC<SP><TAB>
            |Age: 12
            |
            |first
            |--XYZABC<TAB>
            |--XYZABC<SP><SP>
            |Age: 13
            |--XYZABC<LONGEST>
            |
            |fourth
            |--XYZABC and more
            |--XYZABC<LONGEST><SP>
            |--XYZABC<SP>--
            |--XYZABC--<SP><TAB>
            |epilogue""".stripMarginWithNewline(lineFeed)
            .replace("<SP>", " ").replace("<TAB>", "\t").replace("<LONGEST>", longestPadding))
        val expected = haveParts[Multipart.General](
          Multipart.General.BodyPart.Strict(HttpEntity(ContentTypes.`text/plain(UTF-8)`, "first"), List(Age(12))),
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`)),
          Multipart.General.BodyPart.Strict(HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`), List(Age(13))),
          // a boundary is content when something else than padding follows it, or more padding than is accepted
          Multipart.General.BodyPart.Strict(HttpEntity(ContentTypes.`text/plain(UTF-8)`,
            Seq("fourth", "--XYZABC and more", s"--XYZABC$longestPadding ", "--XYZABC --").mkString(lineFeed))))
        def unmarshal(entity: RequestEntity) = Unmarshal(entity).to[Multipart.General]
        def streamed(parts: List[ByteString]) =
          unmarshal(HttpEntity.Default(`multipart/mixed`.withBoundary("XYZABC"), bytes.length, Source(parts)))

        withClue("strict: ")(unmarshal(HttpEntity(`multipart/mixed`.withBoundary("XYZABC"), bytes)) should expected)
        for (ix <- 1 until bytes.length)
          withClue(s"split at $ix: ")(streamed(List(bytes.take(ix), bytes.drop(ix))) should expected)
        withClue("split everywhere: ")(streamed(bytes.grouped(1).toList) should expected)
      }
      "a preamble that contains the boundary with padding in lines with another line end, split at any position" in {
        // only a boundary line tells the line end in use, also when spaces or tabs follow the boundary
        val otherLineFeed = if (lineFeed == "\n") "\r\n" else "\n"
        val bytes = ByteString(
          Seq("the boundary is XYZABC ", "the boundary line is --XYZABC \t", "").mkString(otherLineFeed) +
          """more preamble
            |--XYZABC<SP><TAB>
            |Age: 12
            |
            |first
            |--XYZABC--<SP>""".stripMarginWithNewline(lineFeed).replace("<SP>", " ").replace("<TAB>", "\t"))
        val expected = haveParts[Multipart.General](
          Multipart.General.BodyPart.Strict(HttpEntity(ContentTypes.`text/plain(UTF-8)`, "first"), List(Age(12))))
        def unmarshal(entity: RequestEntity) = Unmarshal(entity).to[Multipart.General]
        def streamed(parts: List[ByteString]) =
          unmarshal(HttpEntity.Default(`multipart/mixed`.withBoundary("XYZABC"), bytes.length, Source(parts)))

        withClue("strict: ")(unmarshal(HttpEntity(`multipart/mixed`.withBoundary("XYZABC"), bytes)) should expected)
        for (ix <- 1 until bytes.length)
          withClue(s"split at $ix: ")(streamed(List(bytes.take(ix), bytes.drop(ix))) should expected)
        withClue("split everywhere: ")(streamed(bytes.grouped(1).toList) should expected)
      }
      "a preamble in which the closing boundary comes before the first part" in {
        // which line end is in use is only known from the first boundary line, the closing boundary is found after that
        val bytes = ByteString(
          """preamble
            |--XYZABC--
            |--XYZABC
            |
            |not a part
            |--XYZABC--""".stripMarginWithNewline(lineFeed))
        for (parts <- Seq(List(bytes), bytes.grouped(1).toList))
          Unmarshal(HttpEntity.Default(`multipart/mixed`.withBoundary("XYZABC"), bytes.length, Source(parts)))
            .to[Multipart.General] should haveParts()
      }
      // The time to parse these used to grow with the square of their length, because every read started again at the
      // beginning of the preamble or the header line.
      for ((name, preamble, value) <- Seq(
          ("a long preamble", "a" * 200000, "a"),
          ("a long preamble with boundaries that do not count", "\n--XYZABC-" * 20000, "a"),
          ("a long header value", "", "a" * 200000),
          ("a header value of many folded lines", "", "a\r\n " * 50000 + "a")))
        s"$name that arrives in single bytes" in {
          implicit val parserSettings: ParserSettings = ParserSettings(system).withMaxHeaderValueLength(400000)
          val content = preamble +
            s"$lineFeed--XYZABC${lineFeed}X-Foo: $value$lineFeed${lineFeed}abc$lineFeed--XYZABC--"
          val entity = HttpEntity.Default(`multipart/mixed`.withBoundary("XYZABC"), content.length,
            Source(content.map(c => ByteString(c.toByte))))
          val parts = Unmarshal(entity).to[Multipart.General].flatMap(_.toStrict(10.seconds.dilated))
            .awaitResult(10.seconds.dilated).strictParts
          parts shouldEqual Seq(Multipart.General.BodyPart.Strict(
            HttpEntity(ContentTypes.`text/plain(UTF-8)`, "abc"), List(RawHeader("X-Foo", value.replace("\r\n ", " ")))))
        }
      "many small parts received in one go" in {
        val num = 5000
        val singlePart =
          """--12345
            |
            |data
            |""".stripMarginWithNewline(lineFeed)

        val manyParts = singlePart * num + "--12345--"

        val content = ByteString(manyParts)

        Unmarshal(HttpEntity.Default(`multipart/mixed`.withBoundary("12345"), content.length, Source.single(content)))
          .to[Multipart.General]
          .flatMap(_.toStrict(1.second.dilated))
          .awaitResult(5.second.dilated)
          .strictParts.size shouldBe num
      }
    }

    "multipartGeneralUnmarshaller should reject illegal multipart content with" should {
      "an empty entity" in {
        Await.result(Unmarshal(HttpEntity(`multipart/mixed`.withBoundary("XYZABC"), ByteString.empty))
            .to[Multipart.General].failed, 1.second.dilated).getMessage shouldEqual "Unexpected end of multipart entity"
      }
      "an entity without initial boundary" in {
        Await.result(
          Unmarshal(HttpEntity(
            `multipart/mixed`.withBoundary("XYZABC"),
            ByteString("""this is
                       |just preamble text""".stripMarginWithNewline(lineFeed))))
            .to[Multipart.General].failed, 1.second.dilated).getMessage shouldEqual "Unexpected end of multipart entity"
      }
      for ((entityName, buildEntity) <- entityBuilders) {
        s"a part that the entity ends in ($entityName)" in {
          val unexpectedEnd = ParsingException("Unexpected end of multipart entity")
          def failure(body: String) =
            Await.result(
              Unmarshal(buildEntity(`multipart/mixed`.withBoundary("XYZABC"), ByteString(body)))
                .to[Multipart.General]
                .flatMap(_.toStrict(1.second.dilated)).failed,
              1.second.dilated)

          // too short to tell it from the start of a boundary
          failure(s"--XYZABC$lineFeed${lineFeed}short") shouldEqual unexpectedEnd
          failure(s"--XYZABC$lineFeed${lineFeed}a part that is longer than a boundary line") shouldEqual unexpectedEnd
          // the last line of the part ends in another line end than the one in use
          val otherLineFeed = if (lineFeed == "\n") "\r" else "\n"
          failure(s"--XYZABC${lineFeed}Content-Type: text/csv$lineFeed${lineFeed}1,2,3,4,5,6,7,8,9" +
            s"$otherLineFeed--XYZABC--") shouldEqual unexpectedEnd
        }
      }
      "more parts than the configured limit" in {
        implicit val parserSettings: ParserSettings = ParserSettings(system).withMaxPartCount(2)
        val singlePart =
          """--12345
            |
            |data
            |""".stripMarginWithNewline(lineFeed)

        Await.result(
          Unmarshal(HttpEntity(`multipart/mixed`.withBoundary("12345"), ByteString(singlePart * 3 + "--12345--")))
            .to[Multipart.General].failed,
          1.second.dilated).getMessage shouldEqual
        "multipart entity contains more than the configured limit of 2 parts"
      }
      "more empty parts than the configured limit" in {
        implicit val parserSettings: ParserSettings = ParserSettings(system).withMaxPartCount(2)
        val body = ("--12345" + lineFeed) * 5 + "--12345--"

        Await.result(
          Unmarshal(HttpEntity(`multipart/mixed`.withBoundary("12345"), ByteString(body)))
            .to[Multipart.General].failed,
          1.second.dilated).getMessage shouldEqual
        "multipart entity contains more than the configured limit of 2 parts"
      }
      "a stray boundary" in {
        Await.result(
          Unmarshal(HttpEntity(
            `multipart/form-data`.withBoundary("ABC"),
            ByteString("""--ABC
                       |Content-type: text/plain; charset=UTF8
                       |--ABCContent-type: application/json
                       |content-disposition: form-data; name="email"
                       |-----""".stripMarginWithNewline(lineFeed))))
            .to[Multipart.General].failed,
          1.second.dilated).getMessage shouldEqual "Illegal multipart boundary in message content"
      }
      "more transport padding than is accepted after the boundary that ends the headers of a part" in {
        Await.result(
          Unmarshal(HttpEntity(
            `multipart/mixed`.withBoundary("ABC"),
            ByteString(s"--ABC${lineFeed}Age: 12$lineFeed--ABC${" " * 79}$lineFeed--ABC--")))
            .to[Multipart.General].failed,
          1.second.dilated).getMessage shouldEqual "Illegal multipart boundary in message content"
      }
      "duplicate Content-Type header" in {
        Await.result(
          Unmarshal(HttpEntity(
            `multipart/form-data`.withBoundary("-"),
            ByteString("""---
                       |Content-type: text/plain; charset=UTF8
                       |Content-type: application/json
                       |content-disposition: form-data; name="email"
                       |
                       |test@there.com
                       |-----""".stripMarginWithNewline(lineFeed))))
            .to[Multipart.General].failed, 1.second.dilated).getMessage shouldEqual
        "multipart part must not contain more than one Content-Type header"
      }
      "more repeated identical Content-Type headers than the configured limit" in {
        // a repeated identical Content-Type header is dropped, but each still counts towards maxHeaderCount
        implicit val parserSettings: ParserSettings = ParserSettings(system).withMaxHeaderCount(2)
        Await.result(
          Unmarshal(HttpEntity(
            `multipart/form-data`.withBoundary("-"),
            ByteString("""---
                       |Content-type: text/plain; charset=UTF8
                       |Content-type: text/plain; charset=UTF8
                       |Content-type: text/plain; charset=UTF8
                       |
                       |test@there.com
                       |-----""".stripMarginWithNewline(lineFeed))))
            .to[Multipart.General].failed, 1.second.dilated).getMessage shouldEqual
        "multipart part contains more than the configured limit of 2 headers"
      }
      "a first Content-Type header after reaching the configured header limit" in {
        implicit val parserSettings: ParserSettings = ParserSettings(system).withMaxHeaderCount(2)
        Await.result(
          Unmarshal(HttpEntity(
            `multipart/form-data`.withBoundary("-"),
            ByteString("""---
                       |X-First: 1
                       |X-Second: 2
                       |Content-type: text/plain; charset=UTF8
                       |
                       |test@there.com
                       |-----""".stripMarginWithNewline(lineFeed))))
            .to[Multipart.General].failed, 1.second.dilated).getMessage shouldEqual
        "multipart part contains more than the configured limit of 2 headers"
      }
      "a missing header-separating CRLF (in Strict entity)" in {
        Await.result(
          Unmarshal(HttpEntity(
            `multipart/form-data`.withBoundary("-"),
            ByteString("""---
                       |not good here
                       |-----""".stripMarginWithNewline(lineFeed))))
            .to[Multipart.General].failed,
          1.second.dilated).getMessage shouldEqual "Illegal character ' ' in header name"
      }
      "a missing header-separating CRLF (in Default entity)" in {
        val content = """---
                        |
                        |ok
                        |---
                        |not ok
                        |-----""".stripMarginWithNewline(lineFeed)
        val byteStrings = content.map(c => ByteString(c.toString)) // one-char ByteStrings
        val contentType = `multipart/form-data`.withBoundary("-")
        Await.result(Unmarshal(HttpEntity.Default(contentType, content.length, Source(byteStrings)))
            .to[Multipart.General]
            .flatMap(_.toStrict(1.second.dilated)).failed,
          1.second.dilated).getMessage shouldEqual "Illegal character ' ' in header name"
      }
      "a body part header with an empty name" in {
        Await.result(
          Unmarshal(HttpEntity(
            `multipart/form-data`.withBoundary("-"),
            ByteString("""---
                       |: no name
                       |
                       |content
                       |-----""".stripMarginWithNewline(lineFeed))))
            .to[Multipart.General].failed,
          1.second.dilated).getMessage shouldEqual "Illegal empty header name"
      }
      for ((entityName, buildEntity) <- entityBuilders) {
        s"a Content-Type without a boundary parameter ($entityName)" in {
          val entity = buildEntity(ContentType(`multipart/form-data`), ByteString("--XYZABC--"))
          val message = "Content-Type with a multipart media type must have a 'boundary' parameter"

          Await.result(Unmarshal(entity).to[Multipart.General].failed, 1.second.dilated) shouldEqual
          ParsingException(message)
          Await.result(Unmarshal(entity).to[Multipart.FormData].failed, 1.second.dilated) shouldEqual
          ParsingException(message)
        }
      }
      "a boundary with a trailing space" in {
        Await.result(
          Unmarshal(HttpEntity(`multipart/mixed`.withBoundary("simple boundary "), ByteString.empty))
            .to[Multipart.General].failed, 1.second.dilated).getMessage shouldEqual
        "requirement failed: 'boundary' parameter of multipart Content-Type must not end with a space char"
      }
      "a boundary with an illegal character" in {
        Await.result(
          Unmarshal(HttpEntity(`multipart/mixed`.withBoundary("simple&boundary"), ByteString.empty))
            .to[Multipart.General].failed, 1.second.dilated).getMessage shouldEqual
        "requirement failed: 'boundary' parameter of multipart Content-Type contains illegal character '&'"
      }
    }

    "multipartByteRangesUnmarshaller should correctly unmarshal multipart/byteranges content with" should {
      for ((entityName, buildEntity) <- entityBuilders) {
        s"part media parameters and quoted charset after a preceding part ($entityName)" in {
          val content = """--params
                           |Content-Type: text/plain; charset=UTF-8
                           |Content-Range: bytes 0-4/9
                           |
                           |first
                           |--params
                           |Content-Type: text/plain; format=flowed; charset="ISO-8859-1"
                           |Content-Range: bytes 5-8/9
                           |
                           |café
                           |--params--""".stripMarginWithNewline(lineFeed)
          val bytes = ByteString(content, "ISO-8859-1")
          val entity = buildEntity(`multipart/byteranges`.withBoundary("params"), bytes)
          val partType = ContentType(`text/plain`.withParams(Map("format" -> "flowed")), HttpCharsets.`ISO-8859-1`)
          Unmarshal(entity).to[Multipart.ByteRanges] should haveParts(
            Multipart.ByteRanges.BodyPart.Strict(ContentRange(0, 4, 9),
              HttpEntity(ContentTypes.`text/plain(UTF-8)`, "first")),
            Multipart.ByteRanges.BodyPart.Strict(ContentRange(5, 8, 9), HttpEntity(partType, "caf\u00e9")))
        }
      }
      "two different parts" in {
        Unmarshal(HttpEntity(
          `multipart/byteranges`.withBoundary("12345"),
          ByteString("""--12345
                     |Content-Range: bytes 0-2/26
                     |Content-Type: text/plain; charset=UTF-8
                     |
                     |ABC
                     |--12345
                     |Content-Range: bytes 23-25/26
                     |Content-Type: text/plain; charset=UTF-8
                     |
                     |XYZ
                     |--12345--""".stripMarginWithNewline(lineFeed)))).to[Multipart.ByteRanges] should haveParts(
          Multipart.ByteRanges.BodyPart.Strict(ContentRange(0, 2, 26),
            HttpEntity(ContentTypes.`text/plain(UTF-8)`, "ABC")),
          Multipart.ByteRanges.BodyPart.Strict(ContentRange(23, 25, 26),
            HttpEntity(ContentTypes.`text/plain(UTF-8)`, "XYZ")))
      }
    }

    "with `modeled-header-parsing = off`" should {
      implicit val parserSettings: ParserSettings = ParserSettings(system).withModeledHeaderParsing(false)

      for ((entityName, buildEntity) <- entityBuilders) {
        s"unmarshal the parts of a 'multipart/form-data' entity ($entityName)" in {
          val entity = buildEntity(
            `multipart/form-data`.withBoundary("XYZABC"),
            ByteString("""--XYZABC
                         |Content-Disposition: form-data; name=email
                         |
                         |test@there.com
                         |--XYZABC
                         |content-disposition: form-data; name="userfile"; filename="test.dat"
                         |Content-Type: application/octet-stream
                         |Age: 12
                         |X-Part: other
                         |
                         |filecontent
                         |--XYZABC--""".stripMarginWithNewline(lineFeed)))
          Unmarshal(entity).to[Multipart.FormData] should haveParts(
            Multipart.FormData.BodyPart.Strict("email", HttpEntity("test@there.com")),
            Multipart.FormData.BodyPart.Strict(
              "userfile",
              HttpEntity(`application/octet-stream`, ByteString("filecontent")),
              Map("filename" -> "test.dat"),
              List(RawHeader("Age", "12"), RawHeader("X-Part", "other"))))
        }

        s"unmarshal the parts of a 'multipart/byteranges' entity ($entityName)" in {
          val entity = buildEntity(
            `multipart/byteranges`.withBoundary("XYZABC"),
            ByteString("""--XYZABC
                         |Content-Range: bytes 0-2/26
                         |Content-Type: text/plain; charset=UTF-8
                         |
                         |ABC
                         |--XYZABC
                         |content-range: bytes 23-25/26
                         |Content-Type: text/plain; charset=UTF-8
                         |Age: 12
                         |
                         |XYZ
                         |--XYZABC--""".stripMarginWithNewline(lineFeed)))
          Unmarshal(entity).to[Multipart.ByteRanges] should haveParts(
            Multipart.ByteRanges.BodyPart.Strict(ContentRange(0, 2, 26), HttpEntity("ABC")),
            Multipart.ByteRanges.BodyPart.Strict(ContentRange(23, 25, 26), HttpEntity("XYZ"), RangeUnits.Bytes,
              List(RawHeader("Age", "12"))))
        }

        s"give the disposition of the parts of a 'multipart/mixed' entity ($entityName)" in {
          val entity = buildEntity(
            `multipart/mixed`.withBoundary("XYZABC"),
            ByteString("""--XYZABC
                         |Content-Disposition: attachment; filename="test.dat"
                         |Age: 12
                         |
                         |filecontent
                         |--XYZABC--""".stripMarginWithNewline(lineFeed)))
          val part = Await.result(
            Unmarshal(entity).to[Multipart.General].flatMap(_.toStrict(1.second.dilated)), 1.second.dilated)
            .strictParts.head
          part.dispositionType shouldEqual Some(ContentDispositionTypes.attachment)
          part.dispositionParams shouldEqual Map("filename" -> "test.dat")
          part.headers shouldEqual List(
            `Content-Disposition`(ContentDispositionTypes.attachment, Map("filename" -> "test.dat")),
            RawHeader("Age", "12"))
        }
      }
    }

    "multipartFormDataUnmarshaller should correctly unmarshal 'multipart/form-data' content" should {
      "accept a mixed-case boundary parameter name without changing its value" in {
        val boundary = "Example-Boundary-aB"
        val part = Multipart.FormData.BodyPart.Strict("note", HttpEntity(ContentTypes.`text/plain(UTF-8)`, "hello"))
        val form = Multipart.FormData.Strict(Seq(part))
        val contentType = ContentType.parse(s"multipart/form-data; Boundary=$boundary")
          .getOrElse(fail("Expected a valid multipart Content-Type"))
        val entity = HttpEntity(contentType, form.toEntity(boundary).data)

        Unmarshal(entity).to[Multipart.FormData] should haveParts(part)
      }

      for ((entityName, buildEntity) <- entityBuilders) {
        s"part media parameters and quoted charset after a preceding part ($entityName)" in {
          val content = """--params
                           |Content-Type: text/plain; charset=UTF-8
                           |Content-Disposition: form-data; name="first"
                           |
                           |first
                           |--params
                           |Content-Type: text/plain; format=flowed; charset="ISO-8859-1"
                           |Content-Disposition: form-data; name="field"
                           |
                           |café
                           |--params--""".stripMarginWithNewline(lineFeed)
          val bytes = ByteString(content, "ISO-8859-1")
          val entity = buildEntity(`multipart/form-data`.withBoundary("params"), bytes)
          val partType = ContentType(`text/plain`.withParams(Map("format" -> "flowed")), HttpCharsets.`ISO-8859-1`)
          Unmarshal(entity).to[Multipart.FormData] should haveParts(
            Multipart.FormData.BodyPart.Strict("first", HttpEntity(ContentTypes.`text/plain(UTF-8)`, "first")),
            Multipart.FormData.BodyPart.Strict("field", HttpEntity(partType, "caf\u00e9")))
        }
      }
      for ((entityName, buildEntity) <- entityBuilders) {
        s"preserve files sharing one field name in wire order ($entityName)" in {
          val files = List("first.txt" -> "alpha", "second.txt" -> "bravo", "third.txt" -> "charlie")
          val boundary = "same-field"
          val content = files.map { case (filename, data) =>
            List(
              s"--$boundary",
              "Content-Type: application/octet-stream",
              s"""Content-Disposition: form-data; name="files"; filename="$filename"""",
              "",
              data,
              "").mkString(lineFeed)
          }.mkString + s"--$boundary--"
          val entity = buildEntity(`multipart/form-data`.withBoundary(boundary), ByteString(content))
          val expected = files.map { case (filename, data) =>
            Multipart.FormData.BodyPart.Strict("files", HttpEntity(`application/octet-stream`, ByteString(data)),
              Map("filename" -> filename))
          }

          Unmarshal(entity).to[Multipart.FormData].flatMap(_.toStrict(1.second.dilated)) should haveParts(expected: _*)
        }
      }

      if (lineFeed == "\r\n") {
        for ((entityName, buildEntity) <- entityBuilders) {
          s"preserve carriage returns at the end of a form-data part ($entityName)" in {
            val boundary = "trailing-cr"
            val header = ByteString(
              s"--$boundary$lineFeed" +
              s"""Content-Disposition: form-data; name="note"$lineFeed""" +
              s"Content-Type: application/octet-stream$lineFeed$lineFeed")
            val end = ByteString(s"$lineFeed--$boundary--$lineFeed")

            for (count <- 0 to 3) {
              // The delimiter's CRLF is not part of the body; the preceding carriage returns are.
              val data = ByteString("note" + "\r" * count)
              val entity = buildEntity(`multipart/form-data`.withBoundary(boundary), header ++ data ++ end)
              Unmarshal(entity).to[Multipart.FormData] should haveParts(
                Multipart.FormData.BodyPart.Strict("note", HttpEntity(`application/octet-stream`, data)))
            }
          }
        }
      }

      "round-trip a filename with consecutive ASCII spaces in strict and streamed form data" in {
        val filename = "sample  report.txt"
        val part = Multipart.FormData.BodyPart.Strict("upload",
          HttpEntity(`application/octet-stream`, ByteString("data")), Map("filename" -> filename))
        val boundary = "filename-spaces"
        val strict = Multipart.FormData.Strict(Seq(part)).toEntity(boundary)
        val streamed = Multipart.FormData(Source.single(part)).toEntity(boundary)

        strict.data.utf8String should include(s"""filename="$filename"""")
        Unmarshal(strict).to[Multipart.FormData] should haveParts(part)
        Unmarshal(streamed).to[Multipart.FormData] should haveParts(part)
      }

      "with a percent-encoded filename, exposed raw and decoded on request" in {
        val parts = Unmarshal(HttpEntity(
          `multipart/form-data`.withBoundary("XYZABC"),
          ByteString("""--XYZABC
                       |Content-Disposition: form-data; name="file"; filename="caf%C3%A9 100%25.txt"
                       |Content-Type: application/octet-stream
                       |
                       |data
                       |--XYZABC--""".stripMarginWithNewline(lineFeed))))
          .to[Multipart.FormData]
          .flatMap(_.toStrict(1.second.dilated))
          .awaitResult(5.second.dilated)
          .strictParts
        parts should have size 1
        parts.head.filename shouldEqual Some("caf%C3%A9 100%25.txt")
        parts.head.percentDecodedFilename shouldEqual Some("café 100%.txt")
      }
      "with one element and no explicit content-type" in {
        Unmarshal(HttpEntity(
          `multipart/form-data`.withBoundary("XYZABC"),
          ByteString("""--XYZABC
                       |content-disposition: form-data; name=email
                       |
                       |test@there.com
                       |--XYZABC--""".stripMarginWithNewline(lineFeed)))).to[Multipart.FormData] should haveParts(
          Multipart.FormData.BodyPart.Strict("email", HttpEntity(ContentTypes.`text/plain(UTF-8)`, "test@there.com")))
      }
      "with one element" in {
        Unmarshal(HttpEntity(
          `multipart/form-data`.withBoundary("XYZABC"),
          ByteString("""--XYZABC
                       |content-disposition: form-data; name=email
                       |Content-Type: application/octet-stream
                       |
                       |test@there.com
                       |--XYZABC--""".stripMarginWithNewline(lineFeed)))).to[Multipart.FormData] should haveParts(
          Multipart.FormData.BodyPart.Strict("email",
            HttpEntity(`application/octet-stream`, ByteString("test@there.com"))))
      }
      "with one element and name value in quotes" in {
        Unmarshal(HttpEntity(
          `multipart/form-data`.withBoundary("XYZABC"),
          ByteString("""--XYZABC
            |content-disposition: form-data; name="email"
            |Content-Type: application/octet-stream
            |
            |test@there.com
            |--XYZABC--""".stripMarginWithNewline(lineFeed)))).to[Multipart.FormData] should haveParts(
          Multipart.FormData.BodyPart.Strict("email",
            HttpEntity(`application/octet-stream`, ByteString("test@there.com"))))
      }
      "without decoding a part body that carries a Content-Encoding header" in {
        // RFC 7578 section 4.8: form-data parts ignore Content-Encoding, so the body must be passed through as is.
        // The body is real gzip data, so a decoder (even one that fell back to the raw bytes on failure) would change it.
        val gzipped = {
          val bytes = new java.io.ByteArrayOutputStream
          val gzip = new java.util.zip.GZIPOutputStream(bytes)
          gzip.write("These are the original, uncompressed bytes.".getBytes("UTF-8"))
          gzip.close()
          ByteString(bytes.toByteArray)
        }
        val header = ByteString("""--XYZABC
                                  |Content-Disposition: form-data; name="file"; filename="data.txt"
                                  |Content-Type: application/octet-stream
                                  |Content-Encoding: gzip
                                  |
                                  |""".stripMarginWithNewline(lineFeed))
        val content = header ++ gzipped ++ ByteString(lineFeed + "--XYZABC--")

        val parts = Unmarshal(HttpEntity(`multipart/form-data`.withBoundary("XYZABC"), content))
          .to[Multipart.FormData]
          .flatMap(_.toStrict(1.second.dilated))
          .awaitResult(5.second.dilated)
          .strictParts
        parts should have size 1
        val part = parts.head
        part.name shouldEqual "file"
        part.filename shouldEqual Some("data.txt")
        part.entity shouldEqual HttpEntity(`application/octet-stream`, gzipped)
      }
      "with a file" in {
        Unmarshal {
          HttpEntity.Default(
            contentType = `multipart/form-data`.withBoundary("XYZABC"),
            contentLength = 1, // not verified during unmarshalling
            data = Source {
              List(
                ByteString {
                  """--XYZABC
                    |Content-Disposition: form-data; name="email"
                    |Content-Type: application/octet-stream
                    |
                    |test@there.com
                    |--XYZABC
                    |Content-Dispo""".stripMarginWithNewline(lineFeed)
                },
                ByteString {
                  """sition: form-data; name="userfile"; filename="test€.dat"
                    |Content-Type: application/pdf
                    |Content-Transfer-Encoding: binary
                    |Content-Additional-1: anything
                    |Content-Additional-2: really-anything
                    |
                    |filecontent
                    |--XYZABC--""".stripMarginWithNewline(lineFeed)
                })
            })
        }.to[Multipart.FormData].flatMap(_.toStrict(1.second.dilated)) should haveParts(
          Multipart.FormData.BodyPart.Strict("email",
            HttpEntity(`application/octet-stream`, ByteString("test@there.com"))),
          Multipart.FormData.BodyPart.Strict("userfile", HttpEntity(`application/pdf`, ByteString("filecontent")),
            Map("filename" -> "test€.dat"),
            List(
              RawHeader("Content-Transfer-Encoding", "binary"),
              RawHeader("Content-Additional-1", "anything"),
              RawHeader("Content-Additional-2", "really-anything")))) // verifies order of headers is preserved
      }
      // TODO: reactivate after multipart/form-data unmarshalling integrity verification is implemented
      // see https://github.com/akka/akka/issues/18908
      //
      //      "reject illegal multipart content" in {
      //        val Left(MalformedContent(msg, _)) = HttpEntity(`multipart/form-data` withBoundary "XYZABC", "--noboundary--").as[MultipartFormData]
      //        msg shouldEqual "Missing start boundary"
      //      }
      //      "reject illegal form-data content" in {
      //        val Left(MalformedContent(msg, _)) = HttpEntity(`multipart/form-data` withBoundary "XYZABC",
      //          """|--XYZABC
      //            |content-disposition: form-data; named="email"
      //            |
      //            |test@there.com
      //            |--XYZABC--""".stripMargin).as[MultipartFormData]
      //        msg shouldEqual "Illegal multipart/form-data content: unnamed body part (no Content-Disposition header or no 'name' parameter)"
      //      }
    }
  }

  def haveParts[T <: Multipart](parts: Multipart.BodyPart.Strict*): Matcher[Future[T]] =
    equal(parts).matcher[Seq[Multipart.BodyPart.Strict]].compose { x =>
      Await.result(
        x
          .fast.flatMap {
            _.parts
              .mapAsync(Int.MaxValue)(_.toStrict(1.second.dilated))
              .grouped(100)
              .runWith(Sink.head)
          }
          .fast.recover { case _: NoSuchElementException => Nil }, 5.second.dilated)
    }
}

class MultipartUnmarshallersSpecCRLF extends MultipartUnmarshallersSpec {
  override def lineFeed = "\r\n"

  "Default multipart boundary generation" should {
    "reuse a secure random source across marshallers" in {
      class InspectableMarshallers extends MultipartMarshallers {
        def boundaryRandom: java.util.Random = multipartBoundaryRandom
      }
      val random = new InspectableMarshallers().boundaryRandom
      random shouldBe a[SecureRandom]
      (new InspectableMarshallers().boundaryRandom should be).theSameInstanceAs(random)
    }

    "round-trip the standard boundary format through direct entities and marshalling" in {
      val part = Multipart.FormData.BodyPart.Strict("name", HttpEntity("value"))
      val models = Seq[Multipart.FormData](
        Multipart.FormData.Strict(Seq(part)),
        Multipart.FormData(Source.single(part)))

      for (model <- models) {
        val marshalled = Marshal(model)
          .to[RequestEntity](MultipartMarshallers.multipartMarshaller[Multipart.FormData], ec)
          .awaitResult(1.second.dilated)

        for (entity <- Seq(model.toEntity, marshalled)) {
          (entity.contentType.mediaType.params("boundary") should fullyMatch).regex("[A-Za-z0-9+-]{24}")
          Unmarshal(entity).to[Multipart.FormData] should haveParts(part)
        }
      }
    }

    "limit an overridden length so that the boundary has at most 70 characters" in {
      object LongBoundaryMarshallers extends MultipartMarshallers {
        override protected def multipartBoundaryLength: Int = 64
      }
      val part = Multipart.FormData.BodyPart.Strict("name", HttpEntity("value"))
      val entity = Marshal(Multipart.FormData.Strict(Seq(part)))
        .to[RequestEntity](LongBoundaryMarshallers.multipartMarshaller[Multipart.FormData], ec)
        .awaitResult(1.second.dilated)

      (entity.contentType.mediaType.params("boundary") should fullyMatch).regex("[A-Za-z0-9+-]{68}")
      Unmarshal(entity).to[Multipart.FormData] should haveParts(part)
    }
  }
}

class MultipartUnmarshallersSpecLF extends MultipartUnmarshallersSpec {
  override def lineFeed = "\n"
}
