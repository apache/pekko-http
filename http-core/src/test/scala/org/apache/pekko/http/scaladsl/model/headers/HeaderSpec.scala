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

package org.apache.pekko.http.scaladsl.model.headers

import org.apache.pekko
import pekko.http.impl.util._

import java.net.InetAddress
import pekko.http.scaladsl.model.{ headers, Trailer => _, _ }
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

class HeaderSpec extends AnyFreeSpec with Matchers {
  "Java RangeUnit factory should" - {
    import pekko.http.javadsl.model.headers.{
      ByteRange => JavaByteRange,
      ContentRange => JavaContentRange,
      Range => JavaRange,
      RangeUnit => JavaRangeUnit,
      RangeUnits => JavaRangeUnits
    }

    "use the canonical byte unit for standard ASCII spellings" in {
      Seq("bytes", "BYTES", "ByTeS").foreach { spelling =>
        val unit = JavaRangeUnit.create(spelling)
        (unit should be).theSameInstanceAs(JavaRangeUnits.BYTES)
        unit.name() shouldEqual "bytes"
        val range = JavaRange.create(unit, JavaByteRange.createSlice(0, 1))
        (range.rangeUnit() should be).theSameInstanceAs(JavaRangeUnits.BYTES)
        range.value() shouldEqual "bytes=0-1"
        val contentRange = pekko.http.javadsl.model.ContentRange.create(0, 1, 2)
        JavaContentRange.create(unit, contentRange).value() shouldEqual "bytes 0-1/2"
      }
    }

    "retain non-matching names without Unicode case folding" in {
      Seq("Example-Units", "byte\u017f").foreach { spelling =>
        val unit = JavaRangeUnit.create(spelling)
        unit.name() shouldEqual spelling
        unit shouldEqual RangeUnits.Other(spelling)
      }
    }
  }

  "HttpCookie should" - {
    "have the same hash code as an equal cookie" in {
      def plain = HttpCookie("theme", "blue")
      def full = plain
        .withExpires(DateTime(2027, 1, 2, 3, 4, 5))
        .withMaxAge(10L)
        .withDomain("example.com")
        .withPath("/a")
        .withSecure(true)
        .withHttpOnly(true)
        .withExtension("ext")
        .withSameSite(SameSite.Strict)
        .withPartitioned(true)

      Seq(() => plain, () => full).foreach { cookie =>
        cookie() shouldEqual cookie()
        cookie().hashCode shouldEqual cookie().hashCode
        Set(cookie(), cookie()) should have size 1
        `Set-Cookie`(cookie()).hashCode shouldEqual `Set-Cookie`(cookie()).hashCode
      }
      Set(plain, full) should have size 2
    }
  }

  "ErrorInfo should" - {
    "have the same hash code as an equal one" in {
      def info = new ErrorInfo("summary", "detail", "header")
      info shouldEqual info
      info.hashCode shouldEqual info.hashCode
      Set(info, info, info.withSummary("other")) should have size 2
    }
  }

  "Priority should" - {
    "combine received field lines in order without replacing the raw headers" in {
      // #priority-header
      val request = HttpRequest(headers = List(
        RawHeader("Priority", """u=5, hint="image, font";weight=1.5"""),
        RawHeader("priority", "u=1, i=?0")))
      val receivedPriority = Priority.fromHeaders(request.headers)
      val outgoing = Priority(urgency = Some(5), incremental = Some(true))
      // #priority-header

      val priority = receivedPriority.get
      priority.urgency shouldEqual Some(1)
      priority.incremental shouldEqual Some(false)
      priority.value shouldEqual """u=5, hint="image, font";weight=1.5, u=1, i=?0"""
      request.headers shouldEqual List(
        RawHeader("Priority", """u=5, hint="image, font";weight=1.5"""),
        RawHeader("priority", "u=1, i=?0"))
      request.header[Priority] shouldEqual None
      outgoing.toString shouldEqual "Priority: u=5, i"
      Priority.fromHeaders(List(outgoing)) shouldEqual Some(outgoing)
      outgoing.renderInRequests shouldEqual true
      outgoing.renderInResponses shouldEqual true
    }

    "distinguish omitted hints from explicitly specified defaults on a response" in {
      val omittedIncremental = Priority(3)
      val explicitIncremental = Priority(Some(3), Some(false))
      val incrementalOnly = Priority(None, Some(true))

      Priority.fromHeaders(HttpResponse(headers = List(omittedIncremental)).headers).get.incremental shouldEqual None
      Priority.fromHeaders(HttpResponse(headers = List(explicitIncremental)).headers).get.incremental shouldEqual
      Some(false)
      omittedIncremental.value shouldEqual "u=3"
      explicitIncremental.value shouldEqual "u=3, i=?0"
      incrementalOnly.value shouldEqual "i"
      val receivedIncrementalOnly = Priority.fromHeaders(HttpResponse(headers = List(incrementalOnly)).headers).get
      receivedIncrementalOnly.urgency shouldEqual None
      receivedIncrementalOnly.incremental shouldEqual Some(true)
      Priority.fromHeaders(Nil) shouldEqual None
    }

    "keep a dictionary of opaque extensions when neither known hint is present" in {
      val value = """label="a, b";visible, image=picture/webp, data=:YWJj:, timing=1.25"""
      val priority = Priority.parseFromValueString(s" $value ").toOption.get

      priority.urgency shouldEqual None
      priority.incremental shouldEqual None
      priority.value shouldEqual value
    }

    "project known hints independently when a sibling member cannot be projected" in {
      val outOfRangeUrgency = Priority.fromHeaders(List(RawHeader("Priority", "u=8, i"))).get
      outOfRangeUrgency.urgency shouldEqual None
      outOfRangeUrgency.incremental shouldEqual Some(true)
      outOfRangeUrgency.value shouldEqual "u=8, i"

      val negativeUrgency = Priority.fromHeaders(List(RawHeader("Priority", "u=-1, i=?0"))).get
      negativeUrgency.urgency shouldEqual None
      negativeUrgency.incremental shouldEqual Some(false)
      negativeUrgency.value shouldEqual "u=-1, i=?0"

      val integerIncremental = Priority.fromHeaders(List(RawHeader("Priority", "u=1, i=1"))).get
      integerIncremental.urgency shouldEqual Some(1)
      integerIncremental.incremental shouldEqual None
      integerIncremental.value shouldEqual "u=1, i=1"

      val innerListUrgency = Priority.fromHeaders(List(RawHeader("Priority", "u=(1), i"))).get
      innerListUrgency.urgency shouldEqual None
      innerListUrgency.incremental shouldEqual Some(true)
      innerListUrgency.value shouldEqual "u=(1), i"
    }

    "reject malformed Structured Field dictionaries" in {
      import pekko.http.impl.model.parser.StructuredFieldDictionary

      val malformed = Seq(
        "u=1,",
        "U=1",
        "i=?2",
        """x="unclosed""",
        """x="bad\escape"""",
        "x=:***:",
        "x=1234567890123456",
        "x=1.2345",
        "u=1\t")
      for (value <- malformed) {
        withClue(s"dictionary '$value': ") {
          StructuredFieldDictionary.parse(value) shouldEqual None
        }
      }
      StructuredFieldDictionary.parse("u=1 ").isDefined shouldBe true
      StructuredFieldDictionary.parse("u=1\t, i").isDefined shouldBe true
      Priority.parseFromValueString("") shouldBe a[Left[?, ?]]
    }

    "reject invalid Priority factory arguments" in {
      intercept[IllegalArgumentException](Priority(-1))
      intercept[IllegalArgumentException](Priority(8))
      intercept[IllegalArgumentException](Priority(None, None))
    }

    "read ordinary Structured Field dictionary members with inner lists and parameters" in {
      import pekko.http.impl.model.parser.StructuredFieldDictionary
      import StructuredFieldDictionary.{ BooleanMember, IntegerMember, OpaqueMember }

      val value = """group=(primary "secondary asset";visible);v=1, order=-1, toggled=?1, image=picture/webp, """ +
        """size=2.5, bytes=:YWJj:, text="a \"quoted\", title", order=2"""
      val fields = StructuredFieldDictionary.parse(value).get

      fields.keysIterator.toList shouldEqual List("group", "order", "toggled", "image", "size", "bytes", "text")
      fields("group") shouldEqual OpaqueMember
      fields("toggled") shouldEqual BooleanMember(true)
      fields("order") shouldEqual IntegerMember(2)
    }
  }

  "Cookie factories should" - {
    import pekko.http.javadsl.model.headers.{ Cookie => JavaCookie }

    "accept a plain cookie value" in {
      Cookie("theme", "dark").cookies.head.value shouldEqual "dark"
      JavaCookie.create("theme", "dark").getCookies.iterator().next().value() shouldEqual "dark"
    }

    "reject a semicolon in a cookie value" in {
      an[IllegalArgumentException] should be thrownBy Cookie("theme", ";")
      an[IllegalArgumentException] should be thrownBy JavaCookie.create("theme", ";")
    }

    "reject an empty cookie name" in {
      def rejected(create: => Any) = (the[IllegalArgumentException] thrownBy create).getMessage should
        include("cookie name must not be empty")

      rejected(Cookie("", "dark"))
      rejected(JavaCookie.create("", "dark"))
      rejected(HttpCookiePair("", "dark"))
      rejected(HttpCookiePair.raw("", "dark"))
      rejected(HttpCookie("", "dark"))
      // `copy` goes through the constructor too
      rejected(HttpCookie("theme", "dark").withName(""))
    }
  }

  "Sec-WebSocket-Accept should" - {
    "produce the RFC 6455 handshake example" in {
      `Sec-WebSocket-Accept`.forKey(`Sec-WebSocket-Key`("dGhlIHNhbXBsZSBub25jZQ==")).key shouldEqual
      "s3pPLMBiTxaQ9kYGzzhZRbK+xOo="
    }
  }

  "Sec-WebSocket-Key should" - {
    // RFC 6455 section 4.1: the key is a base64-encoded (RFC 4648 section 4) 16-byte value
    "be valid for 16 base64-encoded bytes" in {
      `Sec-WebSocket-Key`("dGhlIHNhbXBsZSBub25jZQ==").isValid shouldBe true
      `Sec-WebSocket-Key`(new Array[Byte](16)).isValid shouldBe true
      `Sec-WebSocket-Key`(Array.fill[Byte](16)(-1)).isValid shouldBe true
    }
    "not be valid for anything else" in {
      Seq(
        "not!base64!", // 9 alphabet characters: the previous decoder returned null
        "not base64",
        "",
        "=",
        "====",
        "dGhlIHNhbXBsZSBub25jZQ", // 16 bytes without padding
        "dGhlIHNhbXBsZSBub25jZQ=", // 16 bytes with one padding character
        "dGhlIHNhbXBsZSBub25jZQ===",
        "dGhl!HNhbXBsZSBub25jZQ==", // a character outside the alphabet
        "dGhl\r\nIHNhbXBsZSBub25jZQ==", // 16 bytes with a line break
        "dG=lIHNhbXBsZSBub25jZQ==", // padding in the middle
        "dGhlIHNhbXBsZSBub25j-_==", // base64url alphabet
        "dGhlIHNhbXBsZSBub25jZ\u0151==", // not ASCII
        "dGhlIHNhbXBsZSBub24=", // 14 bytes
        "dGhlIHNhbXBsZSBub25jZTE=", // 17 bytes
        "c2Zxb3JpbmgyMzA5dGpoMDIzOWdlcm5vZ2luCg==" // 29 bytes
      ).foreach { key =>
        withClue(s"[$key]: ") {
          `Sec-WebSocket-Key`(key).isValid shouldBe false
        }
      }
    }
  }

  "ModeledCompanion should" - {
    "provide parseFromValueString method" - {
      "successful parse run" in {
        headers.`Cache-Control`.parseFromValueString(
          "private, no-cache, no-cache=Set-Cookie, proxy-revalidate, s-maxage=1000") shouldEqual
        Right(headers.`Cache-Control`(
          CacheDirectives.`private`(),
          CacheDirectives.`no-cache`,
          CacheDirectives.`no-cache`("Set-Cookie"),
          CacheDirectives.`proxy-revalidate`,
          CacheDirectives.`s-maxage`(1000)))
      }
      "failing parse run" in {
        val Left(List(ErrorInfo(summary, detail))) = headers.`Last-Modified`.parseFromValueString("abc")
        summary should startWith("Illegal HTTP header 'Last-Modified': Invalid input 'a'")
        summary should endWith("(line 1, column 1)")
        detail shouldEqual
        """abc
            |^""".stripMarginWithNewline("\n")

      }
    }
  }

  "Accept-Encoding should preserve three-decimal quality weights" in {
    import scala.jdk.CollectionConverters._

    val value = "gzip;q=0.001, deflate;q=0.999, identity;q=1.000"
    val weights = Vector(0.001f, 0.999f, 1.0f)
    val rendered = "gzip;q=0.001, deflate;q=0.999, identity"

    val scalaHeader =
      headers.`Accept-Encoding`.parseFromValueString(value).fold(errors => fail(errors.mkString(", ")), identity)
    scalaHeader.encodings.map(_.qValue) shouldEqual weights
    scalaHeader.value shouldEqual rendered

    val javaHeader = pekko.http.javadsl.model.HttpHeader.parse("Accept-Encoding", value)
    val javaEncoding = javaHeader match {
      case header: pekko.http.javadsl.model.headers.AcceptEncoding => header
      case other                                                   => fail(s"Expected a modeled Accept-Encoding, got $other")
    }
    javaEncoding.getEncodings().asScala.iterator.map(_.qValue()).toVector shouldEqual weights
    javaHeader.value() shouldEqual rendered
  }

  "MediaType should" - {
    "provide parse method" - {
      "successful parse run" in {
        MediaType.parse("application/gnutar") shouldEqual Right(MediaTypes.`application/gnutar`)
      }
      "ignore empty parameter slots while preserving multipart parameters" in {
        MediaType.parse("multipart/form-data;;boundary=x;") shouldEqual Right(
          MediaTypes.`multipart/form-data`.withBoundary("x"))
      }
      "failing parse run" in {
        val Left(List(ErrorInfo(summary, detail))) = MediaType.parse("application//gnutar")
        summary shouldEqual
        "Illegal HTTP header 'Content-Type': Invalid input '/', expected subtype (line 1, column 13)"
        detail shouldEqual
        """application//gnutar
            |            ^""".stripMarginWithNewline("\n")
      }
    }
  }

  "ContentType should" - {
    "provide parse method" - {
      "successful parse run" in {
        ContentType.parse("text/plain; charset=UTF8") shouldEqual Right(
          MediaTypes.`text/plain`.withCharset(HttpCharsets.`UTF-8`))
      }
      "preserve spaces in ordinary quoted media metadata" in {
        val doubleSpace = """application/vnd.example.notes; label="spring  edition""""
        val singleSpace = """application/vnd.example.notes; label="spring edition""""
        val bareToken = "application/vnd.example.notes; label=spring-edition"
        val quotedToken = """application/vnd.example.notes; label="spring-edition""""

        for ((input, label, rendered) <- List(
            (doubleSpace, "spring  edition", doubleSpace),
            (singleSpace, "spring edition", singleSpace),
            (bareToken, "spring-edition", bareToken),
            (quotedToken, "spring-edition", bareToken))) {
          val scalaContentType = ContentType.parse(input).fold(errors => fail(errors.mkString(", ")), identity)
          scalaContentType.mediaType.params("label") shouldEqual label
          scalaContentType.value shouldEqual rendered
          pekko.http.javadsl.model.ContentTypes.parse(input).value shouldEqual rendered
        }
      }
      "ignore empty parameter slots" in {
        ContentType.parse("text/plain;;charset=UTF-8") shouldEqual Right(
          MediaTypes.`text/plain`.withCharset(HttpCharsets.`UTF-8`))
        ContentType.parse("multipart/form-data;;boundary=x") shouldEqual Right(
          MediaTypes.`multipart/form-data`.withBoundary("x").toContentType)
        ContentType.parse("text/plain ; ") shouldEqual ContentType.parse("text/plain")
        ContentType.parse("text/plain; ; charset=UTF8; ; ") shouldEqual Right(
          MediaTypes.`text/plain`.withCharset(HttpCharsets.`UTF-8`))
        ContentType.parse("""text/plain; ; example="a;b"; charset=UTF8;""") shouldEqual
        ContentType.parse("""text/plain; example="a;b"; charset=UTF8""")
      }
      "resolve bare and quoted registered charset aliases" in {
        Seq("text/plain; charset=LaTiN1", "text/plain; charset=\"LaTiN1\"").foreach { value =>
          withClue(s"$value: ") {
            val contentType = ContentType.parse(value).fold(errors => fail(errors.mkString(", ")), identity)
            contentType.charsetOption shouldEqual Some(HttpCharsets.`ISO-8859-1`)
            contentType.value shouldEqual "text/plain; charset=ISO-8859-1"
          }
        }
      }
      "render without empty parameter slots" in {
        ContentType.parse("application/json;").map(_.toString) shouldEqual Right("application/json")
      }
      "reject a nonempty parameter without a value" in {
        val Left(List(ErrorInfo(summary, detail))) = ContentType.parse("text/plain; ; invalid;")
        summary shouldEqual
        "Illegal HTTP header 'Content-Type': Invalid input ';', expected tchar, OWS or ws (line 1, column 22)"
        detail shouldEqual
        """text/plain; ; invalid;
            |                     ^""".stripMarginWithNewline("\n")
      }
      "failing parse run" in {
        val Left(List(ErrorInfo(summary, detail))) = ContentType.parse("text/plain, charset=UTF8")
        summary shouldEqual
        "Illegal HTTP header 'Content-Type': Invalid input ',', expected tchar, OWS, ws or 'EOI' (line 1, column 11)"
        detail shouldEqual
        """text/plain, charset=UTF8
            |          ^""".stripMarginWithNewline("\n")
      }
    }
  }

  "Accept should" - {
    "ignore empty slots before parameters and after media ranges" in {
      val expected = Right(Accept(MediaTypes.`text/plain`))
      Seq("text/plain", "text/plain;", "text/plain;;", "text/plain ; ; ").foreach { value =>
        Accept.parseFromValueString(value) shouldEqual expected
      }
    }
    "preserve media parameters and weights while ignoring empty slots" in {
      val Right(parsed) = Accept.parseFromValueString("""text/plain;;example="a;b"; ;q=0.5; ;""")
      parsed shouldEqual Accept(MediaRange(MediaTypes.`text/plain`.withParams(Map("example" -> "a;b")), 0.5f))
      parsed.mediaRanges.head.params shouldEqual Map("example" -> "a;b")
      parsed.mediaRanges.head.qValue shouldEqual 0.5f
    }
    "preserve wildcard parameters, weights and range order" in {
      val Right(parsed) = Accept.parseFromValueString(
        "text/*;;level=1;;q=0.5;, application/json;, */*;;q=0;")
      parsed shouldEqual Accept(
        MediaRanges.`text/*`.withParams(Map("level" -> "1", "q" -> "0.5")),
        MediaRange(MediaTypes.`application/json`),
        MediaRanges.`*/*`.withQValue(0f))
      parsed.mediaRanges.map(_.qValue) shouldEqual Seq(0.5f, 1f, 0f)
      parsed.mediaRanges.map(_.params) shouldEqual Seq(Map("level" -> "1"), Map.empty, Map.empty)
    }
    "take the weight of a single media type range from a q parameter given to withParams" in {
      val range = MediaRange(MediaTypes.`application/json`).withParams(Map("q" -> "0.5"))
      range.qValue shouldEqual 0.5f
      range.params shouldEqual Map.empty
      range.matches(MediaTypes.`application/json`) shouldEqual true
      range shouldEqual MediaRange(MediaTypes.`application/json`, 0.5f)
      Accept(range).value shouldEqual "application/json;q=0.5"

      val withOtherParam = MediaRange(MediaTypes.`text/plain`).withParams(Map("format" -> "flowed", "q" -> "0.25"))
      withOtherParam.qValue shouldEqual 0.25f
      withOtherParam.params shouldEqual Map("format" -> "flowed")
    }
    "keep the weight of a single media type range if withParams is given no q parameter" in {
      val range = MediaRange(MediaTypes.`text/plain`, 0.5f).withParams(Map("format" -> "flowed"))
      range.qValue shouldEqual 0.5f
      range.params shouldEqual Map("format" -> "flowed")
    }
    "render the same value as the equivalent header without empty slots" in {
      val Right(parsed) = Accept.parseFromValueString("text/plain;;q=0.5;, application/json;")
      val Right(canonical) = Accept.parseFromValueString("text/plain;q=0.5, application/json")
      parsed shouldEqual canonical
      parsed.value shouldEqual canonical.value
    }
  }

  "Retry-After should" - {
    "provide parseFromValueString method" - {
      "parse decimal delays and render them without padding" in {
        for ((value, seconds) <- Seq("0" -> 0L, "011" -> 11L, "00000000000011" -> 11L, "120" -> 120L)) {
          val parsed = headers.`Retry-After`.parseFromValueString(value)
          parsed shouldEqual Right(headers.`Retry-After`(seconds))

          val javaHeader: pekko.http.javadsl.model.headers.RetryAfter = parsed.toOption.get
          javaHeader.getDelaySeconds.orElseThrow().longValue shouldEqual seconds
          javaHeader.getDateTime.isEmpty shouldBe true
          javaHeader.value shouldEqual seconds.toString
        }
      }
      "parse and render an HTTP date" in {
        val value = "Wed, 21 Oct 2015 07:28:00 GMT"
        val parsed = headers.`Retry-After`.parseFromValueString(value)
        parsed shouldEqual Right(headers.`Retry-After`(DateTime(2015, 10, 21, 7, 28)))

        val javaHeader: pekko.http.javadsl.model.headers.RetryAfter = parsed.toOption.get
        javaHeader.getDelaySeconds.isEmpty shouldBe true
        javaHeader.getDateTime.orElseThrow() shouldEqual DateTime(2015, 10, 21, 7, 28)
        javaHeader.value shouldEqual value
      }
      "round a UTC leap-second deadline up and render the next representable HTTP date" in {
        val expected = headers.`Retry-After`(DateTime(2017, 1, 1))
        val canonical = "Sun, 01 Jan 2017 00:00:00 GMT"
        for (value <- Seq("Sat, 31 Dec 2016 23:59:60 GMT", "Sat Dec 31 23:59:60 2016")) {
          val Right(parsed) = headers.`Retry-After`.parseFromValueString(value)
          parsed shouldEqual expected
          parsed.value shouldEqual canonical
          headers.`Retry-After`.parseFromValueString(parsed.value) shouldEqual Right(expected)
        }

        val javaHeader = pekko.http.javadsl.model.HttpHeader.parse("Retry-After", "Tue, 30 Jun 2015 23:59:60 GMT")
        javaHeader match {
          case header: pekko.http.javadsl.model.headers.RetryAfter =>
            header.getDelaySeconds.isEmpty shouldBe true
            val date = header.getDateTime.orElseThrow()
            date.clicks() shouldBe 1435708800000L
            val rebuilt = pekko.http.javadsl.model.DateTime.create(
              date.year(), date.month(), date.day(), date.hour(), date.minute(), date.second())
            rebuilt shouldEqual date
            header.value() shouldEqual "Wed, 01 Jul 2015 00:00:00 GMT"
          case other => fail(s"Expected a Java RetryAfter, got $other")
        }
      }
      "round a leap-second deadline within the calendar range, not the millisecond constructor range" in {
        // Synthetic month-end boundary cases exercise DateTime's date range, not the history of leap seconds.
        val Right(parsed) = headers.`Retry-After`.parseFromValueString("Tue, 31 Dec 2199 23:59:60 GMT")
        parsed shouldEqual headers.`Retry-After`(DateTime(2200, 1, 1))
        parsed.value shouldEqual "Wed, 01 Jan 2200 00:00:00 GMT"

        val Left(List(error)) = headers.`Retry-After`.parseFromValueString("Fri, 31 Dec 9999 23:59:60 GMT")
        error.formatPretty should include("No representable HTTP-date after the leap second")
      }
      "failing parse run" in {
        val Left(List(ErrorInfo(summary2, detail2))) = `Retry-After`.parseFromValueString("-10")
        summary2 should startWith("Illegal HTTP header 'Retry-After': Invalid input '-'")
        summary2 should endWith("(line 1, column 1)")
        detail2 shouldEqual "-10\n^"
        val Left(List(ErrorInfo(summary3, detail3))) = `Retry-After`.parseFromValueString("2015-10-21H07:28:00Z")
        summary3 shouldEqual
        "Illegal HTTP header 'Retry-After': Invalid input '-', expected DIGIT, OWS or 'EOI' (line 1, column 5)"
      }
      "escape control characters in the error line" in {
        // the error line is logged under the default `error-logging-verbosity = full`
        val Left(List(ErrorInfo(summary, detail))) = `Retry-After`.parseFromValueString("12\u001b[31m")
        summary should startWith("Illegal HTTP header value: Invalid input '\\u001b'")
        detail shouldEqual "12\\u001b[31m\n  ^"
      }
    }
  }

  "Age and the Cache-Control directives with delta-seconds should" - {
    import CacheDirectives._
    import pekko.http.javadsl.model.headers.{ Age => JavaAge, CacheDirectives => JavaCacheDirectives }

    "render a negative number of seconds as 0 and keep it in the model" in {
      for (seconds <- Seq(-1L, Long.MinValue)) withClue(s"$seconds: ") {
        Age(seconds).toString shouldEqual "Age: 0"
        Age(seconds).deltaSeconds shouldEqual seconds
        `Cache-Control`(`max-age`(seconds), `s-maxage`(seconds)).value shouldEqual "max-age=0, s-maxage=0"
        `Cache-Control`(`max-age`(seconds), `max-stale`(Some(seconds)), `min-fresh`(seconds)).value shouldEqual
        "max-age=0, max-stale=0, min-fresh=0"
        `max-age`(seconds).deltaSeconds shouldEqual seconds

        JavaAge.create(seconds).value shouldEqual "0"
        JavaAge.create(seconds).deltaSeconds shouldEqual seconds
        JavaCacheDirectives.MAX_AGE(seconds).value shouldEqual "max-age=0"
        JavaCacheDirectives.S_MAXAGE(seconds).value shouldEqual "s-maxage=0"
        JavaCacheDirectives.MAX_STALE(seconds).value shouldEqual "max-stale=0"
        JavaCacheDirectives.MIN_FRESH(seconds).value shouldEqual "min-fresh=0"
      }
    }

    "render zero and positive numbers of seconds as they are" in {
      for (seconds <- Seq(0L, 1L, Long.MaxValue)) {
        Age(seconds).value shouldEqual seconds.toString
        `Cache-Control`(`max-age`(seconds), `s-maxage`(seconds)).value shouldEqual
        s"max-age=$seconds, s-maxage=$seconds"
        `Cache-Control`(`max-stale`(Some(seconds)), `min-fresh`(seconds)).value shouldEqual
        s"max-stale=$seconds, min-fresh=$seconds"
      }
      `Cache-Control`(`max-stale`(None)).value shouldEqual "max-stale"
    }
  }

  "Strict-Transport-Security should" - {
    "provide parseFromValueString method" - {
      "successful parse run" in {
        headers.`Strict-Transport-Security`.parseFromValueString("max-age=30") shouldEqual Right(
          headers.`Strict-Transport-Security`(30, false))
        headers.`Strict-Transport-Security`.parseFromValueString("max-age=30; includeSubDomains") shouldEqual Right(
          headers.`Strict-Transport-Security`(30, true))
        headers.`Strict-Transport-Security`.parseFromValueString("includeSubDomains; max-age=30") shouldEqual Right(
          headers.`Strict-Transport-Security`(30, true))
      }
      "successful parse run with ignored directives" in {
        headers.`Strict-Transport-Security`.parseFromValueString(
          "max-age=30; includeSubDomains; preload; dummy") shouldEqual
        Right(headers.`Strict-Transport-Security`(30, true))
        headers.`Strict-Transport-Security`.parseFromValueString(
          "max-age=30; includeSubDomains; foo=bar; preload") shouldEqual
        Right(headers.`Strict-Transport-Security`(30, true))
      }
      "successful parse run with trailing semicolons" in {
        headers.`Strict-Transport-Security`.parseFromValueString("max-age=30;") shouldEqual Right(
          headers.`Strict-Transport-Security`(30, false))
        headers.`Strict-Transport-Security`.parseFromValueString("max-age=30; includeSubDomains;;;") shouldEqual Right(
          headers.`Strict-Transport-Security`(30, true))
      }
      "failing parse run because of missing max-age directive" in {
        val Left(List(ErrorInfo(summary, detail))) =
          `Strict-Transport-Security`.parseFromValueString("includeSubDomains")
        summary shouldEqual "Illegal HTTP header 'Strict-Transport-Security'"
        detail shouldEqual "exactly one 'max-age' directive required"
      }
      "failing parse run because of too many max-age directives" in {
        val Left(List(ErrorInfo(summary, detail))) =
          `Strict-Transport-Security`.parseFromValueString("max-age=30; max-age=30")
        summary shouldEqual "Illegal HTTP header 'Strict-Transport-Security'"
        detail shouldEqual "exactly one 'max-age' directive required"
      }
      "failing parse run because of too many includeSubDomains directives" in {
        val Left(List(ErrorInfo(summary, detail))) =
          `Strict-Transport-Security`.parseFromValueString("max-age=30; includeSubDomains; includeSubDomains")
        summary shouldEqual "Illegal HTTP header 'Strict-Transport-Security'"
        detail shouldEqual "at most one 'includeSubDomains' directive allowed"
      }
    }
  }

  "Link should render ordinary title data with RFC quoted-pairs" in {
    val uri = Uri("/guide")
    Link(uri, LinkParams.next, LinkParams.title("""Guide "Blue" \ Notes""")).value shouldEqual
    """</guide>; rel=next; title="Guide \"Blue\" \\ Notes""""

    Link(uri, LinkParams.next, LinkParams.title("Guide Notes")).value shouldEqual
    """</guide>; rel=next; title="Guide Notes""""
  }

  "Link should quote media queries that are not HTTP tokens" in {
    val uri = Uri("/guide.css")
    val stylesheet = LinkParams.rel("stylesheet")

    Link(uri, stylesheet, LinkParams.media("screen")).value shouldEqual
    "</guide.css>; rel=stylesheet; media=screen"
    Link(uri, stylesheet, LinkParams.media("(color)")).value shouldEqual
    """</guide.css>; rel=stylesheet; media="(color)""""
    Link(uri, stylesheet, LinkParams.media("screen, print")).value shouldEqual
    """</guide.css>; rel=stylesheet; media="screen, print""""
  }

  "All request headers should" - {

    "render in request" in {
      val requestHeaders = Vector[HttpHeader](
        Accept(MediaRanges.`*/*`),
        `Accept-Charset`(HttpCharsetRange(HttpCharsets.`UTF-8`)),
        `Accept-Encoding`(HttpEncodingRange(HttpEncodings.gzip)),
        `Accept-Language`(LanguageRange(Language("sv_SE"))),
        `Access-Control-Request-Headers`("Host"),
        `Access-Control-Request-Method`(HttpMethods.GET),
        Authorization(BasicHttpCredentials("johan", "correcthorsebatterystaple")),
        `Cache-Control`(CacheDirectives.`max-age`(3000)),
        Connection("upgrade"),
        `Content-Length`(2000),
        `Content-Disposition`(ContentDispositionTypes.inline),
        `Content-Encoding`(HttpEncodings.gzip),
        `Content-Range`(ContentRange.Default(1, 20, None)),
        `Content-Type`(ContentTypes.`text/xml(UTF-8)`),
        Cookie("cookie", "with-chocolate"),
        Date(DateTime(2016, 2, 4, 9, 9, 0)),
        Expect.`100-continue`,
        Host("example.com"),
        `If-Match`(EntityTag("hash")),
        `If-Modified-Since`(DateTime(2016, 2, 4, 9, 9, 0)),
        `If-None-Match`(EntityTagRange(EntityTag("hashhash"))),
        `If-Range`(DateTime(2016, 2, 4, 9, 9, 0)),
        `If-Unmodified-Since`(DateTime(2016, 2, 4, 9, 9, 0)),
        `Last-Event-ID`("123"),
        Link(Uri("http://example.com"), LinkParams.`title*`("example")),
        Origin(HttpOrigin("http", Host("example.com"))),
        `Proxy-Authorization`(BasicHttpCredentials("johan", "correcthorsebatterystaple")),
        Range(RangeUnits.Bytes, Vector(ByteRange(1, 1024))),
        Referer(Uri("http://example.com/")),
        `Sec-WebSocket-Extensions`(Vector(WebSocketExtension("permessage-deflate"),
          WebSocketExtension("client_max_window_bits"))),
        `Sec-WebSocket-Protocol`(Vector("chat", "superchat")),
        `Sec-WebSocket-Key`("dGhlIHNhbXBsZSBub25jZQ"),
        `Sec-WebSocket-Version`(Vector(13)),
        TE(TransferEncodings.trailers),
        `Transfer-Encoding`(TransferEncodings.chunked),
        Upgrade(Vector(UpgradeProtocol("HTTP", Some("2.0")))),
        `User-Agent`("Pekko HTTP Client 2.4"),
        `X-Forwarded-For`(RemoteAddress(InetAddress.getByName("192.168.0.1"))),
        `X-Forwarded-Host`(Uri.Host(InetAddress.getByName("192.168.0.2"))),
        `X-Forwarded-Proto`("https"),
        `X-Real-Ip`(RemoteAddress(InetAddress.getByName("192.168.1.1"))),
        Trailer(Seq("X-My-Trailer", "X-My-Other-Trailer")))

      requestHeaders.foreach { header =>
        header shouldBe Symbol("renderInRequests")
      }
    }
  }

  "All response headers should" - {

    "render in response" in {
      val responseHeaders = Vector[HttpHeader](
        `Accept-Ranges`(RangeUnits.Bytes),
        `Accept-Query`(MediaTypes.`application/json`),
        `Access-Control-Allow-Credentials`(true),
        `Access-Control-Allow-Headers`("X-Custom"),
        `Access-Control-Allow-Methods`(HttpMethods.GET),
        `Access-Control-Allow-Origin`(HttpOrigin("http://example.com")),
        `Access-Control-Expose-Headers`("X-Custom"),
        `Access-Control-Max-Age`(2000),
        Age(2000),
        Allow(HttpMethods.GET),
        `Cache-Control`(CacheDirectives.`no-cache`),
        Connection("close"),
        `Content-Length`(2000),
        `Content-Disposition`(ContentDispositionTypes.inline),
        `Content-Encoding`(HttpEncodings.gzip),
        `Content-Range`(ContentRange.Default(1, 20, None)),
        `Content-Type`(ContentTypes.`text/xml(UTF-8)`),
        Date(DateTime(2016, 2, 4, 9, 9, 0)),
        ETag("suchhashwow"),
        Expires(DateTime(2016, 2, 4, 9, 9, 0)),
        `Last-Modified`(DateTime(2016, 2, 4, 9, 9, 0)),
        Link(Uri("http://example.com"), LinkParams.`title*`("example")),
        Location(Uri("http://example.com")),
        `Proxy-Authenticate`(HttpChallenge("Basic", Some("example.com"))),
        `Sec-WebSocket-Accept`("dGhlIHNhbXBsZSBub25jZQ"),
        `Sec-WebSocket-Extensions`(Vector(WebSocketExtension("foo"))),
        `Sec-WebSocket-Version`(Vector(13)),
        Server("Pekko-HTTP/2.4"),
        `Set-Cookie`(HttpCookie("sessionId", "b0eb8b8b3ad246")),
        `Transfer-Encoding`(TransferEncodings.chunked),
        Upgrade(Vector(UpgradeProtocol("HTTP", Some("2.0")))),
        `WWW-Authenticate`(HttpChallenge("Basic", Some("example.com"))),
        `Retry-After`(120),
        Trailer(Seq("X-My-Trailer", "X-My-Other-Trailer")))

      responseHeaders.foreach { header =>
        header shouldBe Symbol("renderInResponses")
      }
    }
  }
  "HttpCookie factories should" - {
    "retain an ordinary name and value" in {
      val cookie = HttpCookie("theme", "dark")
      cookie.name shouldEqual "theme"
      cookie.value shouldEqual "dark"
    }

    "reject a non-token cookie name" in {
      val error = the[IllegalArgumentException] thrownBy HttpCookie(" ", "dark")
      error.getMessage should include("not allowed in cookie name")
    }

    "reject a semicolon in a cookie value" in {
      val error = the[IllegalArgumentException] thrownBy HttpCookie("theme", ";")
      error.getMessage should include("not allowed in cookie content")
    }
  }
  "RawHeader should" - {
    "check for valid arguments" - {
      "successful parse run" in {
        RawHeader("foo", "bar").toString shouldEqual "foo: bar"
      }
      "failing parse run" in {
        an[IllegalArgumentException] should be thrownBy RawHeader(null, "bar")
        an[IllegalArgumentException] should be thrownBy RawHeader("foo", null)
      }
    }
  }
  "Raw-Request-URI should" - {
    "accept any request target made of visible ASCII" in {
      `Raw-Request-URI`("/def%80%fe%ff").uri shouldEqual "/def%80%fe%ff"
      `Raw-Request-URI`("/a+b=c?d=e&f=%2B#g").uri shouldEqual "/a+b=c?d=e&f=%2B#g"
      // every visible ASCII character, 0x21 to 0x7E
      val allVisible = (0x21 to 0x7E).map(_.toChar).mkString
      `Raw-Request-URI`(allVisible).uri shouldEqual allVisible
    }
    "reject anything that cannot be sent as a request target" in {
      // the value is written into the request line as given: a space, CR or LF would end the target early and let
      // what follows be read as the protocol, a header or a second request
      val e = the[IllegalArgumentException] thrownBy `Raw-Request-URI`("/a HTTP/1.0")
      e.getMessage should include("found U+0020 at index 2")
      an[IllegalArgumentException] should be thrownBy `Raw-Request-URI`("/a\u000d\u000aHost: evil")
      an[IllegalArgumentException] should be thrownBy `Raw-Request-URI`("/a\u000aX: y")
      an[IllegalArgumentException] should be thrownBy `Raw-Request-URI`("/a\u0009b")
      an[IllegalArgumentException] should be thrownBy `Raw-Request-URI`("/a\u0000b")
      an[IllegalArgumentException] should be thrownBy `Raw-Request-URI`("/a\u007fb")
      // rendered a character at a time truncated to a byte, so a character outside ASCII is not sent as itself:
      // U+010D would land on the wire as 0x0D, a CR
      an[IllegalArgumentException] should be thrownBy `Raw-Request-URI`("/a\u010d")
      an[IllegalArgumentException] should be thrownBy `Raw-Request-URI`("/caf\u00e9")
      an[IllegalArgumentException] should be thrownBy `Raw-Request-URI`("")
      // `copy` goes through the constructor too
      an[IllegalArgumentException] should be thrownBy `Raw-Request-URI`("/a").copy(uri = "/a\u000d\u000a")
    }
  }
}
