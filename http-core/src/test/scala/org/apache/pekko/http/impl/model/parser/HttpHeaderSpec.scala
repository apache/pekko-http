/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.model.parser

import java.net.InetAddress
import java.time.Instant

import org.apache.pekko
import pekko.http.scaladsl.settings.ParserSettings.CookieParsingMode
import pekko.http.impl.model.parser.HeaderParser.Settings
import org.scalatest.matchers.{ MatchResult, Matcher }
import pekko.http.impl.util._
import pekko.http.scaladsl.model.{ HttpHeader, _ }
import pekko.http.scaladsl.model.MediaRanges._
import pekko.http.scaladsl.model.MediaType.WithOpenCharset
import pekko.http.scaladsl.model.MediaTypes._
import pekko.http.scaladsl.model.HttpCharsets._
import pekko.http.scaladsl.model.HttpMethods._
import pekko.http.scaladsl.model.headers.{ Trailer => `Trailer`, _ }
import pekko.http.scaladsl.model.headers.CacheDirectives._
import pekko.http.scaladsl.model.headers.HttpEncodings._
import pekko.util.ByteString

import org.scalatest.exceptions.TestFailedException
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

class HttpHeaderSpec extends AnyFreeSpec with Matchers {
  val `application/vnd.spray` = MediaType.applicationBinary("vnd.spray", MediaType.Compressible)
  val PROPFIND = HttpMethod.custom("PROPFIND")

  "normalize a UTC leap second in Date across all three HTTP-date forms" in {
    val canonical = "Sat, 31 Dec 2016 23:59:59 GMT"
    val clicks = 1483228799000L

    def assertDate(header: Date): Unit = {
      header.value shouldBe canonical
      header.date.second shouldBe 59
      header.date.clicks shouldBe clicks
    }

    for (value <- Seq("Sat, 31 Dec 2016 23:59:60 GMT", "Sat Dec 31 23:59:60 2016")) {
      HttpHeader.parse("Date", value) match {
        case HttpHeader.ParsingResult.Ok(header: Date, Nil) => assertDate(header)
        case other                                          => fail(s"Expected a modeled Date without warnings, got $other")
      }
    }

    val rfc850 = new HeaderParser("Saturday, 31-Dec-16 23:59:60 GMT" + org.parboiled2.EOI) {
      override protected def rfc850Now: Instant = Instant.parse("2026-01-01T00:00:00Z")
    }
    HeaderParser.dispatch(rfc850, "date") match {
      case HeaderParser.Success(header: Date) => assertDate(header)
      case other                              => fail(s"Expected a modeled Date, got $other")
    }

    pekko.http.javadsl.model.HttpHeader.parse("Date", "Tue, 30 Jun 2015 23:59:60 GMT") match {
      case header: pekko.http.javadsl.model.headers.Date =>
        header.date().second() shouldBe 59
        header.date().clicks() shouldBe 1435708799000L
        header.value() shouldBe "Tue, 30 Jun 2015 23:59:59 GMT"
      case other => fail(s"Expected a Java Date, got $other")
    }
  }

  "validate leap-second calendar limits for Date, Retry-After, and Expires" in {
    def assertRejected(name: String, value: String): Unit =
      withClue(s"$name: $value: ") {
        HttpHeader.parse(name, value) match {
          case HttpHeader.ParsingResult.Ok(header, errors) =>
            header shouldBe RawHeader(name, value)
            errors should not be empty
          case other => fail(s"Expected an unmodeled header with a parse error, got $other")
        }
      }

    // February ends on the 28th in 2015 but on the 29th in 2016.
    HttpHeader.parse("Date", "Sat, 28 Feb 2015 23:59:60 GMT") shouldBe
    HttpHeader.ParsingResult.Ok(Date(DateTime(2015, 2, 28, 23, 59, 59)), Nil)

    val invalidLeapSeconds = Seq(
      "Sun, 28 Feb 2016 23:59:60 GMT", // not the last day of the month
      "Fri, 30 Dec 2016 23:59:60 GMT",
      "Fri Dec 30 23:59:60 2016",
      "Sat, 31 Dec 2016 12:00:60 GMT", // not the last minute of the day
      "Sat, 31 Dec 2016 23:58:60 GMT",
      "Thu, 31 Dec 1970 23:59:60 GMT", // before UTC leap seconds existed
      "Sat, 31 Dec 2016 23:59:61 GMT")
    for {
      name <- Seq("Date", "Retry-After", "Expires")
      value <- invalidLeapSeconds
    } assertRejected(name, value)

    // Sunday is the rounded deadline's weekday, not the original date's.
    assertRejected("Retry-After", "Sun, 31 Dec 2016 23:59:60 GMT")

    // These date-valued headers retain the existing rejection behavior.
    val leapSecond = "Sat, 31 Dec 2016 23:59:60 GMT"
    for (name <- Seq("Last-Modified", "If-Modified-Since", "If-Unmodified-Since", "If-Range"))
      assertRejected(name, leapSecond)
    // The cookie-date algorithm has no leap seconds, and a cookie without a valid date counts as expired.
    HttpHeader.parse("Set-Cookie", s"a=b; Expires=$leapSecond") shouldBe
    HttpHeader.ParsingResult.Ok(`Set-Cookie`(HttpCookie("a", "b", expires = Some(DateTime.MinValue))), Nil)
  }

  "model a positive UTC leap second in Expires as the preceding second" in {
    HttpHeader.parse("Expires", "Sat, 31 Dec 2016 23:59:60 GMT") match {
      case HttpHeader.ParsingResult.Ok(header: Expires, Nil) =>
        header.date.clicks shouldBe 1483228799000L
        header.value shouldBe "Sat, 31 Dec 2016 23:59:59 GMT"
      case other => fail(s"Expected a modeled Expires without warnings, got $other")
    }

    pekko.http.javadsl.model.HttpHeader.parse("Expires", "Tue Jun 30 23:59:60 2015") match {
      case header: pekko.http.javadsl.model.headers.Expires =>
        header.date().clicks() shouldBe 1435708799000L
        header.value() shouldBe "Tue, 30 Jun 2015 23:59:59 GMT"
      case other => fail(s"Expected a Java Expires, got $other")
    }
  }

  "RFC 850 uses a rolling UTC timestamp cutoff without changing cookie expiry" in {
    def parseAt(now: String, name: String, value: String): HeaderParser.Result =
      HeaderParser.dispatch(new HeaderParser(value + org.parboiled2.EOI) {
          override protected def rfc850Now: Instant = Instant.parse(now)
        }, name)

    val now = "2026-11-23T12:00:00Z"
    parseAt(now, "expires", "Saturday, 31-Dec-16 23:59:60 GMT") shouldBe
    HeaderParser.Success(Expires(DateTime(2016, 12, 31, 23, 59, 59)))
    parseAt(now, "date", "Monday, 23-Nov-76 11:59:59 GMT") shouldBe
    HeaderParser.Success(Date(DateTime(2076, 11, 23, 11, 59, 59)))
    parseAt(now, "date", "Monday, 23-Nov-76 12:00:00 GMT") shouldBe
    HeaderParser.Success(Date(DateTime(2076, 11, 23, 12)))
    parseAt(now, "date", "Tuesday, 23-Nov-76 12:00:01 GMT") shouldBe
    HeaderParser.Success(Date(DateTime(1976, 11, 23, 12, 0, 1)))
    parseAt("2026-11-23T12:00:00.999Z", "date", "Tuesday, 23-Nov-76 12:00:01 GMT") shouldBe
    HeaderParser.Success(Date(DateTime(1976, 11, 23, 12, 0, 1)))
    parseAt("2026-11-23T12:00:01.001Z", "date", "Monday, 23-Nov-76 12:00:01 GMT") shouldBe
    HeaderParser.Success(Date(DateTime(2076, 11, 23, 12, 0, 1)))
    parseAt("2090-01-01T00:00:00Z", "date", "Sunday, 01-Jan-30 00:00:00 GMT") shouldBe
    HeaderParser.Success(Date(DateTime(2130, 1, 1)))
    val leapDay = "2024-02-29T12:00:00Z"
    parseAt(leapDay, "date", "Wednesday, 28-Feb-74 12:00:00 GMT") shouldBe
    HeaderParser.Success(Date(DateTime(2074, 2, 28, 12)))
    parseAt(leapDay, "date", "Thursday, 28-Feb-74 12:00:01 GMT") shouldBe
    HeaderParser.Success(Date(DateTime(1974, 2, 28, 12, 0, 1)))
    parseAt(now, "set-cookie", "sid=value; Expires=Tuesday, 23-Nov-76 12:00:00 GMT") shouldBe
    HeaderParser.Success(`Set-Cookie`(HttpCookie("sid", "value", expires = Some(DateTime(1976, 11, 23, 12)))))
  }

  "round a UTC leap-second Retry-After deadline up with the RFC 850 date form" in {
    val rfc850 = new HeaderParser("Saturday, 31-Dec-16 23:59:60 GMT" + org.parboiled2.EOI) {
      override protected def rfc850Now: Instant = Instant.parse("2026-01-01T00:00:00Z")
    }
    HeaderParser.dispatch(rfc850, "retry-after") shouldEqual
    HeaderParser.Success(`Retry-After`(DateTime(2017, 1, 1)))
  }

  "match day names, month names and GMT in HTTP-dates case-insensitively" in {
    val dayNames = Seq("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")
    val monthNames = Seq("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    def parseAt2026(name: String, value: String): HeaderParser.Result =
      HeaderParser.dispatch(new HeaderParser(value + org.parboiled2.EOI) {
          override protected def rfc850Now: Instant = Instant.parse("2026-01-01T00:00:00Z")
        }, name)

    // one date per month, which also covers every day of the week
    for (month <- 1 to 12) {
      val instant = DateTime(2026, month, 10 + month, 8, 12, 31)
      val dayName = dayNames(instant.weekday)
      val monthName = monthNames(month - 1)
      val imfFixdate = s"${dayName.take(3)}, ${instant.day} $monthName 2026 08:12:31 GMT"
      val rfc850 = s"$dayName, ${instant.day}-$monthName-26 08:12:31 GMT"
      val asctime = s"${dayName.take(3)} $monthName ${instant.day} 08:12:31 2026"
      imfFixdate shouldEqual instant.toRfc1123DateTimeString
      for {
        canonical <- Seq(imfFixdate, rfc850, asctime)
        value <-
          Seq(canonical, canonical.toLowerCase(java.util.Locale.ROOT), canonical.toUpperCase(java.util.Locale.ROOT))
        expected <- Seq[HttpHeader](Date(instant), Expires(instant), `Last-Modified`(instant),
          `If-Modified-Since`(instant), `If-Unmodified-Since`(instant), `If-Range`(instant), `Retry-After`(instant))
      } withClue(s"${expected.name}: $value: ") {
        parseAt2026(expected.lowercaseName, value) shouldEqual HeaderParser.Success(expected)
      }
    }

    HttpHeader.parse("Date", "wEd, 13 jUL 2011 08:12:31 gMt") shouldEqual
    HttpHeader.ParsingResult.Ok(Date(DateTime(2011, 7, 13, 8, 12, 31)), Nil)
    HttpHeader.parse("Date", "wed, 13 jul 2011 08:12:31 utc") shouldEqual
    HttpHeader.ParsingResult.Ok(Date(DateTime(2011, 7, 13, 8, 12, 31)), Nil)
    // a future expiry in lower case must not be read as already expired
    HttpHeader.parse("Expires", "thu, 01 jan 2099 00:00:00 gmt") shouldEqual
    HttpHeader.ParsingResult.Ok(Expires(DateTime(2099, 1, 1)), Nil)
    HttpHeader.parse("Set-Cookie", "sid=value; Expires=thu, 01 jan 2099 00:00:00 gmt; Path=/") shouldEqual
    HttpHeader.ParsingResult.Ok(
      `Set-Cookie`(HttpCookie("sid", "value", expires = Some(DateTime(2099, 1, 1)), path = Some("/"))), Nil)

    // only ASCII letters are matched: U+0130 and U+212A have `i` and `k` as their lower case
    for (value <- Seq("Fr\u0130, 15 Jul 2011 08:12:31 GMT", "Fr\u0130day, 15-Jul-11 08:12:31 GMT",
        "Fr\u0130 Jul 15 08:12:31 2011", "Wed, 13 Jul 2011 08:12:31 GM", "Wed, 13 July 2011 08:12:31 GMT"))
      HttpHeader.parse("Date", value) match {
        case HttpHeader.ParsingResult.Ok(_: RawHeader, errors) => errors should not be empty
        case other                                             => fail(s"Expected an unmodeled Date: $value with errors, got $other")
      }
  }

  "match the names in header values in any case, but only their ASCII letters" in {
    // U+0130 and U+212A have `i` and `k` as their lower case
    def parse(name: String, value: String): HttpHeader =
      HttpHeader.parse(name, value) match {
        case HttpHeader.ParsingResult.Ok(header, _) => header
        case other                                  => fail(s"Expected a header for `$name: $value`, got $other")
      }

    parse("Transfer-Encoding", "GZIP, cHUNKED") shouldEqual
    `Transfer-Encoding`(TransferEncodings.gzip, TransferEncodings.chunked)
    parse("Transfer-Encoding", "gz\u0130p, chunked") shouldBe a[RawHeader]
    parse("Transfer-Encoding", "chun\u212Aed") shouldBe a[RawHeader]

    parse("Content-Disposition", "INLINE") shouldEqual `Content-Disposition`(ContentDispositionTypes.inline)
    parse("Content-Disposition", "\u0130nline") shouldBe a[RawHeader]

    parse("Authorization", "BASIC QTpC") shouldEqual Authorization(BasicHttpCredentials("A", "B"))
    (parse("Authorization", "Bas\u0130c QTpC") should not).equal(Authorization(BasicHttpCredentials("A", "B")))

    parse("Expect", "100-CONTINUE") shouldEqual Expect.`100-continue`
    parse("Expect", "100-cont\u0130nue") shouldBe a[RawHeader]

    parse("Set-Cookie", "a=b; DOMAIN=x.org; SAMESITE=Lax") shouldEqual
    `Set-Cookie`(HttpCookie("a", "b", domain = Some("x.org")).withSameSite(SameSite.Lax))
    parse("Set-Cookie", "a=b; doma\u0130n=x.org") shouldBe a[RawHeader]
    parse("Set-Cookie", "a=b; sames\u0130te=Lax") shouldBe a[RawHeader]
  }

  "report the names that would have been valid in a header value" in {
    def summary(name: String, value: String): String =
      HttpHeader.parse(name, value) match {
        case HttpHeader.ParsingResult.Ok(_, List(error)) => error.summary
        case other                                       => fail(s"Expected an error for `$name: $value`, got $other")
      }

    summary("Content-Disposition", "=") should include("expected inline, attachment, form-data or disp-ext-type")
    summary("Date", "Thu, 01 Jan 2026 00:00:00 XXX") should include("expected gmt or utc")
  }

  "parse a standard space-padded asctime day in date response headers" in {
    val instant = DateTime(2026, 1, 5, 12, 34, 56)
    val value = "Mon Jan  5 12:34:56 2026"
    val canonical = "Mon, 05 Jan 2026 12:34:56 GMT"
    val headers = Seq[HttpHeader](Date(instant), Expires(instant), `Last-Modified`(instant), `Retry-After`(instant))

    for (expected <- headers) {
      HttpHeader.parse(expected.name, value) match {
        case HttpHeader.ParsingResult.Ok(header, Nil) =>
          header shouldEqual expected
          header.value shouldEqual canonical
        case other =>
          fail(s"Expected modeled ${expected.name}, got $other")
      }
    }
  }

  "Partitioned Set-Cookie" - {
    "recognizes the bare attribute without consuming other extensions" in {
      val cookie = HttpCookie("theme", "light").withSecure(true).withExtension("Priority=High").withPartitioned(true)
      val expected = `Set-Cookie`(cookie).renderedTo("theme=light; Secure; Priority=High; Partitioned")
      "Set-Cookie: theme=light; Secure; pArTiTiOnEd; Priority=High" =!= expected
      "Set-Cookie: theme=light; Secure; Priority=High; Partitioned" =!= expected
      "Set-Cookie: theme=light; Partitioned; First; Last" =!=
        `Set-Cookie`(HttpCookie("theme", "light").withPartitioned(true).withExtension("Last"))
          .renderedTo("theme=light; Last; Partitioned")
    }

    "keeps valued extensions and longer names generic" in {
      "Set-Cookie: theme=light; Partitioned=preview" =!=
        `Set-Cookie`(HttpCookie("theme", "light").withExtension("Partitioned=preview"))
      "Set-Cookie: theme=light; PartitionedPreview" =!=
        `Set-Cookie`(HttpCookie("theme", "light").withExtension("PartitionedPreview"))
    }

    "keeps typed and raw settings independently while rendering a shared bare marker once" in {
      val base = HttpCookie("theme", "light")
      val typed = base.withPartitioned(true)
      base.partitioned shouldBe false
      typed.secure shouldBe false
      (typed should not).equal(base)
      typed.withPath("/").partitioned shouldBe true
      typed.withPartitioned(false) shouldBe base

      val raw = base.withExtension("pArTiTiOnEd")
      val both = raw.withPartitioned(true)
      raw.partitioned shouldBe false
      both.extension shouldBe raw.extension
      val expected = "theme=light; pArTiTiOnEd"
      raw.toString shouldBe expected
      both.toString shouldBe expected
      both.withPartitioned(false) shouldBe raw
    }
  }

  "Secure and HttpOnly Set-Cookie attributes" - {
    "keep longer attribute names generic" in {
      "Set-Cookie: a=b; Secure-Foo; Path=/" =!=
        `Set-Cookie`(HttpCookie("a", "b", path = Some("/"), extension = Some("Secure-Foo")))
          .renderedTo("a=b; Path=/; Secure-Foo")
      "Set-Cookie: a=b; HttpOnlyPreview" =!=
        `Set-Cookie`(HttpCookie("a", "b", extension = Some("HttpOnlyPreview")))
      "Set-Cookie: a=b; securely=yes; Path=/" =!=
        `Set-Cookie`(HttpCookie("a", "b", path = Some("/"), extension = Some("securely=yes")))
          .renderedTo("a=b; Path=/; securely=yes")
      "Set-Cookie: a=b; Secure Foo" =!=
        `Set-Cookie`(HttpCookie("a", "b", extension = Some("Secure Foo")))
      // the flag after a longer name still counts
      "Set-Cookie: a=b; Secure-Foo; Secure; HttpOnlyPreview; HttpOnly" =!=
        `Set-Cookie`(HttpCookie("a", "b", secure = true, httpOnly = true, extension = Some("HttpOnlyPreview")))
          .renderedTo("a=b; Secure; HttpOnly; HttpOnlyPreview")
    }

    "set the flag when the attribute has a value" in {
      // RFC 6265 sections 5.2.5 and 5.2.6: only the attribute name counts
      for (attribute <- Seq("Secure", "sEcUrE", "Secure=", "Secure=true", "Secure=false", "secure = anything at all"))
        withClue(s"$attribute: ") {
          HttpHeader.parse("Set-Cookie", s"a=b; $attribute; Path=/") shouldEqual
          HttpHeader.ParsingResult.Ok(`Set-Cookie`(HttpCookie("a", "b", path = Some("/"), secure = true)), Nil)
          HttpHeader.parse("Set-Cookie", s"a=b; Path=/; $attribute") shouldEqual
          HttpHeader.ParsingResult.Ok(`Set-Cookie`(HttpCookie("a", "b", path = Some("/"), secure = true)), Nil)
        }
      for (attribute <- Seq("HttpOnly", "hTTPoNLY", "HttpOnly=", "HttpOnly=true", "httponly = 1"))
        withClue(s"$attribute: ") {
          HttpHeader.parse("Set-Cookie", s"a=b; $attribute; Path=/") shouldEqual
          HttpHeader.ParsingResult.Ok(`Set-Cookie`(HttpCookie("a", "b", path = Some("/"), httpOnly = true)), Nil)
          HttpHeader.parse("Set-Cookie", s"a=b; Path=/; $attribute") shouldEqual
          HttpHeader.ParsingResult.Ok(`Set-Cookie`(HttpCookie("a", "b", path = Some("/"), httpOnly = true)), Nil)
        }
      "Set-Cookie: a=b; Secure=true; HttpOnly=true" =!=
        `Set-Cookie`(HttpCookie("a", "b", secure = true, httpOnly = true)).renderedTo("a=b; Secure; HttpOnly")
    }
  }

  for (date <- Seq(
      "Sun, 06 Nov 1994 08:09:07 -0000",
      "Sunday, 06-Nov-94 08:09:07 -0000",
      "Sun Nov 06 08:09:07 1994 -0000",
      "Sun, 06 Nov 1994 8:9:7 -0000",
      "Sun Nov 06 8:9:7 1994 -0000")) {
    s"cookie expiry zero-offset suffix $date" in {
      s"Set-Cookie: sid=value; Expires=$date; Path=/" =!=
        `Set-Cookie`(HttpCookie("sid", "value", expires = Some(DateTime(1994, 11, 6, 8, 9, 7)), path = Some("/")))
          .renderedTo("sid=value; Expires=Sun, 06 Nov 1994 08:09:07 GMT; Path=/")
    }
  }

  for ((time, hour, minute, second) <- Seq(
      ("08:09:07", 8, 9, 7), ("8:9:7", 8, 9, 7), ("8:09:07", 8, 9, 7),
      ("08:9:07", 8, 9, 7), ("08:09:7", 8, 9, 7), ("0:0:0", 0, 0, 0), ("23:59:59", 23, 59, 59))) {
    s"cookie expiry time-width $time" in {
      val expected = DateTime(1994, 11, 6, hour, minute, second)
      val result = HttpHeader.parse("Set-Cookie", s"sid=value; Expires=Sun, 06 Nov 1994 $time GMT; Path=/")
      result match {
        case HttpHeader.ParsingResult.Ok(header: `Set-Cookie`, errors) =>
          errors shouldBe empty
          header.cookie.expires shouldEqual Some(expected)
          header.cookie.path shouldEqual Some("/")
          header.value shouldEqual s"sid=value; Expires=${expected.toRfc1123DateTimeString}; Path=/"
        case other => fail(s"Expected a modeled Set-Cookie, got $other")
      }
    }
  }

  for (date <- Seq("Sunday, 06-Nov-94 8:9:7 GMT", "Sun Nov 06 8:9:7 1994")) {
    s"cookie expiry time-width retains date shape $date" in {
      s"Set-Cookie: sid=value; Expires=$date; Path=/" =!=
        `Set-Cookie`(HttpCookie("sid", "value", expires = Some(DateTime(1994, 11, 6, 8, 9, 7)), path = Some("/")))
          .renderedTo("sid=value; Expires=Sun, 06 Nov 1994 08:09:07 GMT; Path=/")
    }
  }

  "cookie expiry month token prefixes work in the date formats of RFC 6265 and HTTP" in {
    val expected = DateTime(2024, 3, 12, 10, 20, 30)
    for (date <- Seq(
        "Tue, 12 March 2024 10:20:30 GMT",
        "Tue, 12 mArCh 2024 10:20:30 GMT",
        "Tue, 12 mAR 2024 10:20:30 GMT",
        "Tue, 12 MarchExtra 2024 10:20:30 GMT",
        "Tue, 12 Març 2024 10:20:30 GMT",
        "Tuesday, 12-March-24 10:20:30 GMT",
        "Tuesday, 12-mAr9:extra-24 10:20:30 GMT",
        "Tue March 12 10:20:30 2024",
        "Tue Mar9 12 10:20:30 2024")) {
      s"Set-Cookie: sid=value; Expires=$date; Path=/" =!=
        `Set-Cookie`(HttpCookie("sid", "value", expires = Some(expected), path = Some("/")))
          .renderedTo("sid=value; Expires=Tue, 12 Mar 2024 10:20:30 GMT; Path=/")
    }
  }

  "cookie expiry month token prefixes retain the date at the end of the header" in {
    "Set-Cookie: sid=value; Expires=Thu, 24-Sept-2026 20:48:10 GMT" =!=
      `Set-Cookie`(HttpCookie("sid", "value", expires = Some(DateTime(2026, 9, 24, 20, 48, 10))))
        .renderedTo("sid=value; Expires=Thu, 24 Sep 2026 20:48:10 GMT")
  }

  "cookie expiry dates with a wrong day name or without a valid date keep the cookie and its other attributes" in {
    val march12 = DateTime(2024, 3, 12, 10, 20, 30)
    val expired = DateTime.MinValue
    for {
      (date, expected) <- Seq(
        // the day name is not looked at
        "Tue, 12 Mar 2024 10:20:30 GMT" -> march12,
        "Mon, 12 Mar 2024 10:20:30 GMT" -> march12,
        "Mon, 12 MarchExtra 2024 10:20:30 GMT" -> march12,
        "Monday, 12-Mar-24 10:20:30 GMT" -> march12,
        "Mon Mar 12 10:20:30 2024" -> march12,
        // no such day, hour or second
        "Sat, 31 Feb 2024 10:20:30 GMT" -> expired,
        "Sat, 31 FebruaryExtra 2024 10:20:30 GMT" -> expired,
        "Saturday, 31-Feb-24 10:20:30 GMT" -> expired,
        "Tue, 12 Mar 2024 24:20:30 GMT" -> expired,
        "Tue Mar 12 10:20:60 2024" -> expired)
      padding <- Seq("", " ")
      attributes <- Seq(false, true)
    } withClue(s"Expires=$date$padding, attributes=$attributes: ") {
      val value = s"sid=value; Expires=$date$padding" + (if (attributes) "; Path=/; HttpOnly" else "")
      HttpHeader.parse("Set-Cookie", value) shouldEqual
      HttpHeader.ParsingResult.Ok(
        `Set-Cookie`(HttpCookie("sid", "value", expires = Some(expected),
          path = if (attributes) Some("/") else None, httpOnly = attributes)), Nil)
    }
  }

  "cookie expiry asctime dates give the same result with a one-digit and a two-digit day" in {
    val nov6 = DateTime(1994, 11, 6, 8, 49, 37)
    for {
      (weekday, time, expected) <- Seq(
        ("Sun", "08:49:37", nov6),
        ("Mon", "08:49:37", nov6), // the wrong weekday
        ("Sun", "24:49:37", DateTime.MinValue))
      // the standard form pads the day with a second space, which HttpHeader.parse turns into a single one
      day <- Seq("06", " 6", "6")
    } withClue(s"$weekday Nov $day $time 1994: ") {
      val header = `Set-Cookie`(HttpCookie("a", "b", expires = Some(expected), path = Some("/")))
      val value = s"a=b; Expires=$weekday Nov $day $time 1994; Path=/"
      HttpHeader.parse("Set-Cookie", value) shouldEqual HttpHeader.ParsingResult.Ok(header, Nil)
      // as a message parser passes the value on, without that normalization
      HeaderParser.parseFull("set-cookie", value) shouldEqual HeaderParser.Success(header)
    }
  }

  "cookie expiry dates with more tokens after them are read by their first tokens" in {
    def cookie(expires: DateTime) = HttpCookie("sid", "value", expires = Some(expires), path = Some("/"))
    for ((date, expected) <- Seq(
        "Tue, 12 MarchExtra 2024 10:20:30 GMT trailing" -> DateTime(2024, 3, 12, 10, 20, 30),
        "Tue, 12 Mar 2024 10:20:30 GMT trailing" -> DateTime(2024, 3, 12, 10, 20, 30),
        "Tue Mar 12 10:20:30 2024 trailing" -> DateTime(2024, 3, 12, 10, 20, 30),
        "Mon, 12 Mar 2024 10:20:30 GMT trailing" -> DateTime(2024, 3, 12, 10, 20, 30),
        "Mon, 12 March 2024 10:20:30 GMT trailing" -> DateTime(2024, 3, 12, 10, 20, 30),
        "Mon Mar 12 10:20:30 2024 trailing" -> DateTime(2024, 3, 12, 10, 20, 30),
        "Sat, 31 Feb 2024 10:20:30 GMT trailing" -> DateTime.MinValue,
        // no such date, and no such time: the cookie counts as expired, and the next attribute is kept
        "Sat, 31 FebruaryExtra 2024 10:20:30 GMT trailing" -> DateTime.MinValue,
        "Tue Mar9 12 10:20:60 2024 trailing" -> DateTime.MinValue)) {
      HttpHeader.parse("Set-Cookie", s"sid=value; Expires=$date; Path=/") match {
        case HttpHeader.ParsingResult.Ok(h: `Set-Cookie`, errors) =>
          errors shouldBe empty
          h.cookie shouldBe cookie(expected)
        case other => fail(s"Expected a modeled Set-Cookie for $date, got $other")
      }
    }
  }

  "cookie expiry dates in the token form of RFC 6265 section 5.1.1" - {
    val expected = DateTime(1994, 11, 6, 8, 49, 37)

    "are modeled with the attributes after them" in {
      for (date <- Seq(
          "06 Nov 1994 08:49:37 GMT", // no day name
          "6 Nov 1994 08:49:37 GMT",
          "Sun,06 Nov 1994 08:49:37 GMT", // no space after the comma
          "Sun, 06/Nov/1994 08:49:37 GMT", // other delimiters
          "Sun, 06.Nov.1994 08:49:37",
          "Sun, 06 Nov 1994 08:49:37", // no zone
          "Sun, 06 Nov 1994 08:49:37 PST", // the zone is not interpreted
          "Sun, 06 Nov 1994 08:49:37 +0000",
          "Sunday 06-nov-94 08:49:37 gmt",
          "Nov 6 1994 08:49:37", // any order
          "1994 Nov 6 08:49:37",
          "08:49:37 6 November 1994",
          "Sun Nov 6 08:49:37 1994",
          "Sun, 6th Nov 1994 8:49:37 GMT",
          "(Sun) 06 Nov 1994 [08:49:37]"))
        withClue(s"Expires=$date: ") {
          HttpHeader.parse("Set-Cookie", s"sid=x; Expires=$date; Path=/; HttpOnly") shouldEqual
          HttpHeader.ParsingResult.Ok(
            `Set-Cookie`(HttpCookie("sid", "x", expires = Some(expected), path = Some("/"), httpOnly = true)), Nil)
          HttpHeader.parse("Set-Cookie", s"sid=x; Expires=$date") shouldEqual
          HttpHeader.ParsingResult.Ok(`Set-Cookie`(HttpCookie("sid", "x", expires = Some(expected))), Nil)
        }
      "Set-Cookie: sid=x; Expires=06 Nov 1994 08:49:37 GMT; Path=/" =!=
        `Set-Cookie`(HttpCookie("sid", "x", expires = Some(expected), path = Some("/")))
          .renderedTo("sid=x; Expires=Sun, 06 Nov 1994 08:49:37 GMT; Path=/")
    }

    "count as expired without a date, and keep the attributes after them" in {
      for (date <- Seq("xxxx", "", "tomorrow", "06 Nov 1994", "08:49:37", "Nov 1994 08:49:37", "06 11 1994 08:49:37",
          "32 Nov 1994 08:49:37", "31 Nov 1994 08:49:37", "29 Feb 1995 08:49:37", "06 Nov 1994 24:49:37",
          "06 Nov 1994 08:60:37", "06 Nov 1994 08:49:60", "06 Nov 1600 08:49:37", "06 Nov 1700 08:49:37",
          "06 Nov 19945 08:49:37", "06 Nov 1994 08:49:375", "1994-11-06T08:49:37Z", "06 N\u00f6v 1994 08:49:37"))
        withClue(s"Expires=$date: ") {
          HttpHeader.parse("Set-Cookie", s"sid=x; Expires=$date; Path=/") shouldEqual
          HttpHeader.ParsingResult.Ok(
            `Set-Cookie`(HttpCookie("sid", "x", expires = Some(DateTime.MinValue), path = Some("/"))), Nil)
        }
      "Set-Cookie: sid=x; Expires=0; Path=/" =!=
        `Set-Cookie`(HttpCookie("sid", "x", expires = Some(DateTime.MinValue), path = Some("/")))
          .renderedTo("sid=x; Expires=Wed, 01 Jan 1800 00:00:00 GMT; Path=/")
    }

    "ignore an unknown SameSite and an empty Domain after them" in {
      for (attribute <- Seq("SameSite=Bogus", "Domain="))
        withClue(s"$attribute: ") {
          HttpHeader.parse("Set-Cookie", s"sid=x; Expires=06 Nov 1994 08:49:37; $attribute; Path=/") shouldEqual
          HttpHeader.ParsingResult.Ok(
            `Set-Cookie`(HttpCookie("sid", "x", expires = Some(expected), path = Some("/"))), Nil)
        }
    }

    "do not hide an attribute after them that is not valid" in {
      // such an attribute makes the header raw, with and without Expires and whatever the Expires value is
      for (expires <- Seq("", "Expires=garbage; ", "Expires=06 Nov 1994 08:49:37; ",
          "Expires=Sun, 06 Nov 1994 08:49:37 GMT; "))
        withClue(s"${expires}Domain=exa_mple.com: ") {
          HttpHeader.parse("Set-Cookie", s"sid=x; ${expires}Domain=exa_mple.com") match {
            case HttpHeader.ParsingResult.Ok(_: RawHeader, errors) => errors should not be empty
            case other                                             => fail(s"Expected a raw header with errors, got $other")
          }
        }
    }

    "follow the rules for each kind of token" in {
      import CommonRules.cookieDateFromTokens
      cookieDateFromTokens("06 Nov 1994 08:49:37") shouldEqual expected
      // the first token of each kind counts
      cookieDateFromTokens("06 Nov Dec 1994 1995 08:49:37 09:00:00") shouldEqual expected
      // a second number of one or two digits is the year, once the day is known
      cookieDateFromTokens("06 Nov 94 08:49:37") shouldEqual expected
      cookieDateFromTokens("06 07 Nov 1994 08:49:37") shouldEqual DateTime(2007, 11, 6, 8, 49, 37)
      cookieDateFromTokens("06 Nov 69 08:49:37") shouldEqual DateTime(2069, 11, 6, 8, 49, 37)
      cookieDateFromTokens("06 Nov 70 08:49:37") shouldEqual DateTime(1970, 11, 6, 8, 49, 37)
      cookieDateFromTokens("06 Nov 00 08:49:37") shouldEqual DateTime(2000, 11, 6, 8, 49, 37)
      cookieDateFromTokens("06 Nov 9999 23:59:59") shouldEqual DateTime(9999, 11, 6, 23, 59, 59)
      cookieDateFromTokens("29 Feb 2024 0:0:0") shouldEqual DateTime(2024, 2, 29)
      // a token may go on after the part that counts
      cookieDateFromTokens("06th NOVEMBER 1994AD 08:49:37h") shouldEqual expected
      cookieDateFromTokens("\t06\tNov\t1994\t08:49:37\t") shouldEqual expected
      // letters outside ASCII do not match a month
      cookieDateFromTokens("06 \u017fep 1994 08:49:37") shouldEqual DateTime.MinValue
      cookieDateFromTokens("06 Nov 199 08:49:37") shouldEqual DateTime.MinValue
      cookieDateFromTokens("") shouldEqual DateTime.MinValue
      cookieDateFromTokens(":: 1: :1 1:1 1:1: 12") shouldEqual DateTime.MinValue
    }
  }

  "cookie expiry month token prefixes do not extend shared HTTP dates" in {
    for (month <- Seq("March", "MarchExtra")) {
      HttpHeader.parse("Date", s"Tue, 12 $month 2024 10:20:30 GMT") match {
        case HttpHeader.ParsingResult.Ok(_: RawHeader, errors) => errors should not be empty
        case other                                             => fail(s"Expected an unmodeled Date with errors, got $other")
      }
    }
    "Date: Tue, 12 Mar 2024 10:20:30 GMT" =!= Date(DateTime(2024, 3, 12, 10, 20, 30))
  }

  "cookie expiry time-width does not extend shared HTTP dates" in {
    HttpHeader.parse("Date", "Sun, 06 Nov 1994 8:9:7 GMT") match {
      case HttpHeader.ParsingResult.Ok(_: RawHeader, errors) => errors should not be empty
      case other                                             => fail(s"Expected an unmodeled Date with errors, got $other")
    }
    "Expires: Sun, 06 Nov 1994 8:9:7 GMT" =!=
      Expires(DateTime.MinValue).renderedTo("Wed, 01 Jan 1800 00:00:00 GMT")
  }

  "cookie expiry dates with one-digit times out of range are not valid dates" in {
    for (time <- Seq("24:0:0", "8:60:0", "8:9:60"))
      HttpHeader.parse("Set-Cookie", s"sid=value; Expires=Sun, 06 Nov 1994 $time GMT") shouldEqual
      HttpHeader.ParsingResult.Ok(`Set-Cookie`(HttpCookie("sid", "value", expires = Some(DateTime.MinValue))), Nil)
  }

  "The HTTP header model must correctly parse and render the headers" - {

    "Accept retains an explicitly empty field" in {
      val value = ""
      s"Accept: $value" =!= Accept(Seq.empty).renderedTo(value)

      pekko.http.javadsl.model.HttpHeader.parse("Accept", value) match {
        case header: pekko.http.javadsl.model.headers.Accept =>
          header.getMediaRanges().iterator().hasNext shouldBe false
          header.value shouldBe value
        case other => fail(s"Expected a modeled empty Accept header, got $other")
      }
    }

    "Accept" in {
      "Accept: audio/midi;q=0.2, audio/basic" =!=
        Accept(`audio/midi`.withQValue(0.2), `audio/basic`)
      "Accept: text/plain;q=0.5, text/html,\r\n text/css;q=0.8" =!=
        Accept(`text/plain`.withQValue(0.5), `text/html`, `text/css`.withQValue(0.8)).renderedTo(
          "text/plain;q=0.5, text/html, text/css;q=0.8")
      "Accept: text/html, image/gif, image/jpeg, *;q=.2, */*;q=.2" =!=
        Accept(`text/html`, `image/gif`, `image/jpeg`, `*/*`.withQValue(0.2), `*/*`.withQValue(0.2)).renderedTo(
          "text/html, image/gif, image/jpeg, */*;q=0.2, */*;q=0.2")
      "Accept: application/vnd.spray" =!=
        Accept(`application/vnd.spray`)
      "Accept: */*, text/*; foo=bar, custom/custom; bar=\"b>az\"" =!=
        Accept(
          `*/*`,
          MediaRange.custom("text", Map("foo" -> "bar")),
          MediaType.customBinary("custom", "custom", MediaType.Compressible, params = Map("bar" -> "b>az")))
      "Accept: application/*+xml; version=2" =!=
        Accept(MediaType.customBinary("application", "*+xml", MediaType.Compressible, params = Map("version" -> "2")))
    }

    "Accept renders wildcard quality after its media parameters" in {
      val input = "text/*;q=0.5;level=1"
      val expected = "text/*; level=1;q=0.5"
      val parsed = Accept.parseFromValueString(input).fold(errors => fail(errors.mkString(", ")), parsed => parsed)
      val mediaRanges = parsed.mediaRanges.map(range => (range.mainType, range.params, range.qValue))
      mediaRanges shouldEqual Seq(("text", Map("level" -> "1"), 0.5f))

      val mediaRange = MediaRange.custom("text", Map("level" -> "1"), qValue = 0.5f)
      val legacyValue = "text/*;q=0.5; level=1"
      mediaRange.value shouldEqual legacyValue
      ContentTypeRange(mediaRange).value shouldEqual legacyValue
      Accept(mediaRange).value shouldEqual expected
      parsed.value shouldEqual expected
      pekko.http.javadsl.model.HttpHeader.parse("Accept", input).value() shouldEqual expected
    }

    "Accept-Charset" in {
      "Accept-Charset: *" =!= `Accept-Charset`(HttpCharsetRange.`*`)
      "Accept-Charset: UTF-8" =!= `Accept-Charset`(`UTF-8`)
      "Accept-Charset: utf16;q=1" =!= `Accept-Charset`(`UTF-16`).renderedTo("UTF-16")
      "Accept-Charset: utf-8; q=0.5, *" =!= `Accept-Charset`(`UTF-8`.withQValue(0.5), HttpCharsetRange.`*`).renderedTo(
        "UTF-8;q=0.5, *")
      "Accept-Charset: latin1, UTf-16; q=0, *;q=0.8" =!=
        `Accept-Charset`(`ISO-8859-1`, `UTF-16`.withQValue(0), HttpCharsetRange.`*`.withQValue(0.8)).renderedTo(
          "ISO-8859-1, UTF-16;q=0.0, *;q=0.8")
      `Accept-Charset`(`UTF-16`.withQValue(0.234567)).unsafeToString shouldEqual "Accept-Charset: UTF-16;q=0.235"
      "Accept-Charset: UTF-16, unsupported42" =!= `Accept-Charset`(`UTF-16`, HttpCharset.custom("unsupported42"))
    }

    "Access-Control-Allow-Credentials" in {
      "Access-Control-Allow-Credentials: true" =!= `Access-Control-Allow-Credentials`(allow = true)
    }

    "Access-Control-Allow-Headers" in {
      "Access-Control-Allow-Headers: Accept, X-My-Header" =!= `Access-Control-Allow-Headers`("Accept", "X-My-Header")
    }

    "Access-Control-Allow-Methods" in {
      "Access-Control-Allow-Methods: GET, POST" =!= `Access-Control-Allow-Methods`(GET, POST)
      "Access-Control-Allow-Methods: GET, PROPFIND, POST" =!= `Access-Control-Allow-Methods`(GET, PROPFIND, POST)
    }

    "Access-Control-Allow-Origin" in {
      "Access-Control-Allow-Origin: *" =!= `Access-Control-Allow-Origin`.`*`
      "Access-Control-Allow-Origin: null" =!= `Access-Control-Allow-Origin`.`null`
      "Access-Control-Allow-Origin: http://spray.io" =!= `Access-Control-Allow-Origin`("http://spray.io")
      "Access-Control-Allow-Origin: http://pekko.apache.org http://spray.io" =!=
        `Access-Control-Allow-Origin`.forRange(HttpOriginRange("http://pekko.apache.org", "http://spray.io"))
    }

    "Access-Control-Expose-Headers" in {
      "Access-Control-Expose-Headers: Accept, X-My-Header" =!= `Access-Control-Expose-Headers`("Accept", "X-My-Header")
    }

    "Access-Control-Max-Age" in {
      "Access-Control-Max-Age: 3600" =!= `Access-Control-Max-Age`(3600)
    }

    "Access-Control-Request-Headers" in {
      "Access-Control-Request-Headers: Accept, X-My-Header" =!= `Access-Control-Request-Headers`("Accept",
        "X-My-Header")
    }

    "Access-Control-Request-Method" in {
      "Access-Control-Request-Method: POST" =!= `Access-Control-Request-Method`(POST)
      "Access-Control-Request-Method: PROPFIND" =!= `Access-Control-Request-Method`(PROPFIND)
    }

    "Accept-Ranges" in {
      "Accept-Ranges: bytes" =!= `Accept-Ranges`(RangeUnits.Bytes)
      "Accept-Ranges: bytes, sausages" =!= `Accept-Ranges`(RangeUnits.Bytes, RangeUnits.Other("sausages"))
      "Accept-Ranges: none" =!= `Accept-Ranges`()
    }

    "Accept-Ranges range unit casing" in {
      "Accept-Ranges: bYtEs, BytesCustom" =!=
        `Accept-Ranges`(RangeUnits.Bytes, RangeUnits.Other("BytesCustom")).renderedTo("bytes, BytesCustom")
      "Accept-Ranges: nOnE" =!= `Accept-Ranges`().renderedTo("none")
      "Accept-Ranges: NoneCustom" =!= `Accept-Ranges`(RangeUnits.Other("NoneCustom"))
    }

    for (unit <- Seq("bytes-custom", "none-custom")) {
      s"Accept-Ranges extension unit $unit" in {
        val expected = `Accept-Ranges`(RangeUnits.Other(unit))
        s"Accept-Ranges: $unit" =!= expected.renderedTo(unit)
        pekko.http.javadsl.model.HttpHeader.parse("Accept-Ranges", unit) shouldEqual expected
      }
    }

    "Accept-Query" in {
      "Accept-Query: " =!= `Accept-Query`(Seq.empty[MediaRange])
      // basic token form
      "Accept-Query: application/json" =!= `Accept-Query`(MediaTypes.`application/json`)
      // multiple media ranges
      "Accept-Query: application/json, text/xml" =!=
        `Accept-Query`(MediaTypes.`application/json`, MediaTypes.`text/xml`)
      // full wildcard
      "Accept-Query: */*" =!= `Accept-Query`(MediaRanges.`*/*`)
      // type wildcard
      "Accept-Query: application/*" =!= `Accept-Query`(MediaRanges.`application/*`)
      // RFC 9651 Structured Fields: quoted string form (application/jsonpath is not predefined)
      val jsonPath = MediaType.customBinary("application", "jsonpath", MediaType.Compressible,
        allowArbitrarySubtypes = true)
      """Accept-Query: "application/jsonpath"""" =!=
        `Accept-Query`(jsonPath).renderedTo("application/jsonpath")
      // RFC 10008 requires the string form for media ranges that are not valid Structured Field tokens
      val leadingDigit = MediaType.customBinary("3", "example", MediaType.Compressible, allowArbitrarySubtypes = true)
      """Accept-Query: "3/example"""" =!=
        `Accept-Query`(leadingDigit).renderedTo(""""3/example"""")
      // RFC 10008 Section 3.2 example: mixed token and quoted-string forms with parameters
      """Accept-Query: "application/jsonpath", application/sql;charset="UTF-8"""" =!=
        `Accept-Query`(
          jsonPath,
          MediaType.customBinary("application", "sql", MediaType.Compressible,
            params = Map("charset" -> "UTF-8"), allowArbitrarySubtypes = true))
          .renderedTo("application/jsonpath, application/sql;charset=UTF-8")
      // Accept-Query parameters are Structured Field parameters, not Accept q-values
      "Accept-Query: application/json;q=quality" =!=
        `Accept-Query`(MediaTypes.`application/json`.withParams(Map("q" -> "quality")))
          .renderedTo("application/json;q=quality")
      """Accept-Query: application/json;q="0.5"""" =!=
        `Accept-Query`(MediaTypes.`application/json`.withParams(Map("q" -> "0.5")))
          .renderedTo("""application/json;q="0.5"""")
      val headerWithQValue = `Accept-Query`(MediaTypes.`application/json`.withQValue(0.8)).unsafeToString
      headerWithQValue shouldEqual "Accept-Query: application/json"
      val headerWithQParam = `Accept-Query`(MediaTypes.`application/json`.withParams(Map("charset" -> "utf-8",
        "q" -> "0.5"))).unsafeToString
      headerWithQParam shouldEqual """Accept-Query: application/json;charset=utf-8;q="0.5""""
      val HttpHeader.ParsingResult.Ok(wildcardWithQParam, Nil) =
        HttpHeader.parse("Accept-Query", """application/*;q="0.5"""")
      wildcardWithQParam.unsafeToString shouldEqual """Accept-Query: application/*;q="0.5""""
      HttpHeader.parse("Accept-Query", "*").errors should not be empty
      HttpHeader.parse("Accept-Query", "*/json").errors should not be empty
      HttpHeader.parse("Accept-Query", "3/example").errors should not be empty
      HttpHeader.parse("Accept-Query", "application/json;q=0.8").errors should not be empty
      HttpHeader.parse("Accept-Query", "application/json;Charset=UTF-8").errors should not be empty
      HttpHeader.parse("Accept-Query", """"application/json/extra"""").errors should not be empty
    }

    "Accept-Encoding" in {
      "Accept-Encoding: compress, gzip, fancy" =!=
        `Accept-Encoding`(compress, gzip, HttpEncoding.custom("fancy"))
      "Accept-Encoding: gzip, identity;q=0.5, *;q=0.0" =!=
        `Accept-Encoding`(gzip, identity.withQValue(0.5), HttpEncodingRange.`*`.withQValue(0))
          .renderedTo("gzip, identity;q=0.5, *;q=0.0")
      "Accept-Encoding: " =!= `Accept-Encoding`()
    }

    "Accept-Language" in {
      "Accept-Language: da, en-gb;q=0.8, en;q=0.7" =!=
        `Accept-Language`(Language("da"), Language("en", "gb").withQValue(0.8f), Language("en").withQValue(0.7f))
      "Accept-Language: de-CH-1901, *;q=0.0" =!=
        `Accept-Language`(Language("de", "CH", "1901"), LanguageRange.`*`.withQValue(0f))
      "Accept-Language: es-419, es" =!= `Accept-Language`(Language("es", "419"), Language("es"))
    }

    "Accept-Language preserves three-decimal weights for specific and wildcard ranges" in {
      val expected = `Accept-Language`(LanguageRange.One(Language("en", "US"), 0.874f), LanguageRange.`*`(0.873f))
      val parsed = HttpHeader.parse("Accept-Language", "en-US;q=0.874, *;q=0.873")
      parsed shouldBe HttpHeader.ParsingResult.Ok(expected, Nil)
    }

    "weights with more than three decimals keep their meaning when rendered" in {
      // RFC 9110 section 12.4.2: 0 means "not acceptable" and a sender generates at most three decimals
      "Accept-Language: en;q=0.0004, de;q=0.9999, fr;q=0" =!=
        `Accept-Language`(Language("en").withQValue(0.0004f), Language("de").withQValue(0.9999f),
          Language("fr").withQValue(0f)).renderedTo("en;q=0.001, de;q=0.999, fr;q=0.0")
      "Accept: text/html;q=0.0004, text/*;q=0.9999" =!=
        Accept(`text/html`.withQValue(0.0004f), `text/*`.withQValue(0.9999f))
          .renderedTo("text/html;q=0.001, text/*;q=0.999")
      "Accept-Charset: UTF-8;q=0.0004, *;q=0.9999" =!=
        `Accept-Charset`(`UTF-8`.withQValue(0.0004f), HttpCharsetRange.`*`.withQValue(0.9999f))
          .renderedTo("UTF-8;q=0.001, *;q=0.999")
      "Accept-Encoding: gzip;q=0.0004, *;q=0.9999" =!=
        `Accept-Encoding`(gzip.withQValue(0.0004f), HttpEncodingRange.`*`.withQValue(0.9999f))
          .renderedTo("gzip;q=0.001, *;q=0.999")

      // a second recipient sees the same acceptability and still a weight below 1
      val rendered = `Accept-Language`(Language("en").withQValue(0.0004f), Language("de").withQValue(0.9999f)).value
      val HttpHeader.ParsingResult.Ok(reparsed: `Accept-Language`, Nil) = HttpHeader.parse("Accept-Language", rendered)
      reparsed.languages.map(_.qValue) shouldEqual Seq(0.001f, 0.999f)

      // the smallest weight, which `RequestContext.withAcceptAll` adds to a request, must stay acceptable
      Accept(MediaRanges.`*/*;q=MIN`).value shouldEqual "*/*;q=0.001"
    }

    "case-insensitive content negotiation weights" in {
      for (key <- Seq("q", "Q")) {
        s"Accept: text/plain;Format=flowed;$key=0.5, text/*;$key=0.4" =!=
          Accept(`text/plain`.withParams(Map("Format" -> "flowed")).withQValue(0.5), `text/*`.withQValue(0.4))
            .renderedTo("text/plain; Format=flowed;q=0.5, text/*;q=0.4")
        s"Accept-Charset: UTF-8;$key=0.5" =!=
          `Accept-Charset`(`UTF-8`.withQValue(0.5)).renderedTo("UTF-8;q=0.5")
        s"Accept-Encoding: gzip;$key=0.5" =!= `Accept-Encoding`(gzip.withQValue(0.5)).renderedTo("gzip;q=0.5")
        s"Accept-Language: en-US;$key=0.5" =!=
          `Accept-Language`(Language("en", "US").withQValue(0.5)).renderedTo("en-US;q=0.5")
      }

      // Accept-Query is a Structured Field, where q is an ordinary media type parameter.
      "Accept-Query: application/json;q=quality" =!=
        `Accept-Query`(MediaRange(`application/json`.withParams(Map("q" -> "quality"))))
    }

    "Age" in {
      "Age: 3600" =!= Age(3600)
    }

    "Age with a list-based value is modeled as its first member" in {
      "Age: 5" =!= Age(5)
      for (value <- Seq("5, 10", "5,10", "5 , 10", "5\t,\t10", "5, 10, 15", "5,", "5, ", "5, abc", "5, -1"))
        withClue(s"Age: $value: ") {
          HttpHeader.parse("Age", value) shouldEqual HttpHeader.ParsingResult.Ok(Age(5), Nil)
        }
      "Age: 0002147483648, 1" =!= Age(Int.MaxValue).renderedTo(Int.MaxValue.toString)
      // the first member has to be valid: RFC 9111 section 5.1 only discards the members after it
      for (value <- Seq("abc, 5", ", 5", "-1, 5", "5 10", "5; 10", "5.0, 10", ""))
        HttpHeader.parse("Age", value) match {
          case HttpHeader.ParsingResult.Ok(_: RawHeader, errors) => errors should not be empty
          case other                                             => fail(s"Expected an unmodeled Age: $value with errors, got $other")
        }
    }

    "leading-zero modeled durations" - {
      val values = Seq(
        "000000000007" -> 7L,
        "000000000000" -> 0L,
        "7" -> 7L,
        "0002147483647" -> Int.MaxValue.toLong,
        "0002147483648" -> Int.MaxValue.toLong)

      val fields = Seq[(String, String => String, Long => HttpHeader)](
        ("Age", value => value, Age(_)),
        ("Cache-Control", value => s"max-age=$value", seconds => `Cache-Control`(`max-age`(seconds))),
        ("quoted Cache-Control", value => s"""max-age="$value"""", seconds => `Cache-Control`(`max-age`(seconds))),
        ("Access-Control-Max-Age", value => value, `Access-Control-Max-Age`(_)),
        ("Strict-Transport-Security", value => s"max-age=$value; includeSubDomains",
          seconds =>
            `Strict-Transport-Security`(seconds, includeSubDomains = true)),
        ("Set-Cookie", value => s"session=example; Max-Age=$value; Path=/",
          seconds =>
            `Set-Cookie`(HttpCookie("session", "example", maxAge = Some(seconds), path = Some("/")))),
        ("Retry-After", value => value, `Retry-After`(_)))

      for ((label, fieldValue, expectedHeader) <- fields) {
        s"preserve the value of $label" in {
          for ((value, seconds) <- values) {
            val expected = expectedHeader(seconds)
            val input = fieldValue(value)
            withClue(s"$label: $input: ") {
              HttpHeader.parse(expected.name, input) shouldBe HttpHeader.ParsingResult.Ok(expected, Nil)
              pekko.http.javadsl.model.HttpHeader.parse(expected.name, input) shouldBe expected
            }
          }
        }
      }
    }

    "Set-Cookie Max-Age of zero or less is modeled and expires the cookie" in {
      // RFC 6265 section 5.2.2: the value is an optional `-` followed by digits
      "Set-Cookie: sid=x; Max-Age=-1; Path=/" =!=
        `Set-Cookie`(HttpCookie("sid", "x", maxAge = Some(-1), path = Some("/")))
      "Set-Cookie: sid=x; Max-Age=0; Path=/" =!=
        `Set-Cookie`(HttpCookie("sid", "x", maxAge = Some(0), path = Some("/")))
      "Set-Cookie: sid=x; Max-Age=-0" =!=
        `Set-Cookie`(HttpCookie("sid", "x", maxAge = Some(0))).renderedTo("sid=x; Max-Age=0")
      "Set-Cookie: sid=x; max-age=-0042 ; Secure" =!=
        `Set-Cookie`(HttpCookie("sid", "x", maxAge = Some(-42), secure = true)).renderedTo("sid=x; Max-Age=-42; Secure")
      "Set-Cookie: sid=x; Max-Age=-99999999999999999999999; HttpOnly" =!=
        `Set-Cookie`(HttpCookie("sid", "x", maxAge = Some(-Int.MaxValue.toLong), httpOnly = true))
          .renderedTo("sid=x; Max-Age=-2147483647; HttpOnly")
      // the model renders what it parses
      val expired = `Set-Cookie`(HttpCookie("sid", "x").withMaxAge(-5).withPath("/"))
      HttpHeader.parse("Set-Cookie", expired.value) shouldEqual HttpHeader.ParsingResult.Ok(expired, Nil)
      pekko.http.javadsl.model.HttpHeader.parse("Set-Cookie", "sid=x; Max-Age=-1; Path=/") shouldEqual
      `Set-Cookie`(HttpCookie("sid", "x", maxAge = Some(-1), path = Some("/")))
    }

    "Set-Cookie Max-Age that is not a number is ignored without losing the other attributes" in {
      // RFC 6265 section 5.2.2: "ignore the cookie-av"
      for (maxAge <- Seq("abc", "12abc", "1.5", "-", "--1", "+1", "-1-", "1 2", "", "0x10", "\"1\""))
        withClue(s"Max-Age=$maxAge: ") {
          HttpHeader.parse("Set-Cookie", s"sid=x; Max-Age=$maxAge; Path=/; HttpOnly") shouldEqual
          HttpHeader.ParsingResult.Ok(`Set-Cookie`(HttpCookie("sid", "x", path = Some("/"), httpOnly = true)), Nil)
          HttpHeader.parse("Set-Cookie", s"sid=x; Path=/; Max-Age=$maxAge") shouldEqual
          HttpHeader.ParsingResult.Ok(`Set-Cookie`(HttpCookie("sid", "x", path = Some("/"))), Nil)
        }
      // a later valid Max-Age still counts
      "Set-Cookie: sid=x; Max-Age=abc; Max-Age=60" =!=
        `Set-Cookie`(HttpCookie("sid", "x", maxAge = Some(60))).renderedTo("sid=x; Max-Age=60")
      // an earlier valid Max-Age is kept
      "Set-Cookie: sid=x; Max-Age=60; Max-Age=abc" =!=
        `Set-Cookie`(HttpCookie("sid", "x", maxAge = Some(60))).renderedTo("sid=x; Max-Age=60")
    }

    "Set-Cookie SameSite with an unknown value counts as absent without losing the other attributes" in {
      for (sameSite <- Seq("Laxx", "Lax Strict", "undefined", "\"Lax\"", ""))
        withClue(s"SameSite=$sameSite: ") {
          HttpHeader.parse("Set-Cookie", s"sid=x; SameSite=$sameSite; Path=/; HttpOnly") shouldEqual
          HttpHeader.ParsingResult.Ok(`Set-Cookie`(HttpCookie("sid", "x", path = Some("/"), httpOnly = true)), Nil)
          HttpHeader.parse("Set-Cookie", s"sid=x; Path=/; SameSite=$sameSite") shouldEqual
          HttpHeader.ParsingResult.Ok(`Set-Cookie`(HttpCookie("sid", "x", path = Some("/"))), Nil)
        }
      // the last attribute counts
      "Set-Cookie: sid=x; SameSite=Strict; SameSite=Wrong" =!=
        `Set-Cookie`(HttpCookie("sid", "x")).renderedTo("sid=x")
      "Set-Cookie: sid=x; SameSite=Wrong; SameSite= Strict ; Secure" =!=
        `Set-Cookie`(HttpCookie("sid", "x", secure = true).withSameSite(SameSite.Strict))
          .renderedTo("sid=x; Secure; SameSite=Strict")
    }

    "Set-Cookie Domain with an empty value counts as absent without losing the other attributes" in {
      for (domain <- Seq("Domain=", "domain= "))
        withClue(s"'$domain': ") {
          HttpHeader.parse("Set-Cookie", s"sid=x; $domain; Path=/; HttpOnly") shouldEqual
          HttpHeader.ParsingResult.Ok(`Set-Cookie`(HttpCookie("sid", "x", path = Some("/"), httpOnly = true)), Nil)
          HttpHeader.parse("Set-Cookie", s"sid=x; Path=/; $domain") shouldEqual
          HttpHeader.ParsingResult.Ok(`Set-Cookie`(HttpCookie("sid", "x", path = Some("/"))), Nil)
        }
      // the last attribute counts
      "Set-Cookie: sid=x; Domain=example.com; Domain=; Secure; Partitioned" =!=
        `Set-Cookie`(HttpCookie("sid", "x", secure = true).withPartitioned(true))
          .renderedTo("sid=x; Secure; Partitioned")
      "Set-Cookie: sid=x; Domain=; Domain=example.com" =!=
        `Set-Cookie`(HttpCookie("sid", "x", domain = Some("example.com"))).renderedTo("sid=x; Domain=example.com")
    }

    "Allow" in {
      "Allow: " =!= Allow()
      "Allow: GET, PUT" =!= Allow(GET, PUT)
      "Allow: GET, PROPFIND, PUT" =!= Allow(GET, PROPFIND, PUT)
    }

    "Allow keeps method names distinct by case" in {
      import scala.jdk.CollectionConverters._

      val value = "GET, Get"
      val scalaAllow =
        Allow.parseFromValueString(value).fold(errors => fail(errors.mkString(", ")), parsed => parsed)
      scalaAllow.methods shouldBe Seq(GET, HttpMethod.custom("Get"))
      (scalaAllow.methods.head should be).theSameInstanceAs(GET)
      scalaAllow.value shouldBe value

      val javaAllow = pekko.http.javadsl.model.HttpHeader.parse("Allow", value) match {
        case header: pekko.http.javadsl.model.headers.Allow => header
        case other                                          => fail(s"Expected a modeled Allow header, got $other")
      }
      javaAllow.getMethods().asScala.iterator.map(_.name()).toVector shouldBe Vector("GET", "Get")
    }

    "Authorization" in {
      BasicHttpCredentials("Aladdin", "open sesame").token shouldEqual "QWxhZGRpbjpvcGVuIHNlc2FtZQ=="
      "Authorization: Basic QWxhZGRpbjpvcGVuIHNlc2FtZQ==" =!=
        Authorization(BasicHttpCredentials("Aladdin", "open sesame"))
      "Authorization: bAsIc QWxhZGRpbjpvcGVuIHNlc2FtZQ==" =!=
        Authorization(BasicHttpCredentials("Aladdin", "open sesame")).renderedTo(
          "Basic QWxhZGRpbjpvcGVuIHNlc2FtZQ==")
      "Authorization: Fancy QWxhZGRpbjpvcGVuIHNlc2FtZQ==" =!=
        Authorization(GenericHttpCredentials("Fancy", "QWxhZGRpbjpvcGVuIHNlc2FtZQ=="))
      """Authorization: Fancy yes="n:o", nonce=42""" =!=
        Authorization(GenericHttpCredentials("Fancy", Map("nonce" -> "42", "yes" -> "n:o"))).renderedTo(
          """Fancy nonce=42,yes="n:o"""")
      """Authorization: Fancy nonce="4\\2",yes=no""" =!=
        Authorization(GenericHttpCredentials("Fancy", Map("nonce" -> """4\2""", "yes" -> "no")))
      """Authorization: Other empty="",yes=no""" =!=
        Authorization(GenericHttpCredentials("Other", Map("empty" -> "", "yes" -> "no")))
      "Authorization: Basic Qm9iOg==" =!=
        Authorization(BasicHttpCredentials("Bob", ""))
      """Authorization: Digest name=Bob""" =!=
        Authorization(GenericHttpCredentials("Digest", Map("name" -> "Bob")))
      """Authorization: Bearer mF_9.B5f-4.1JqM/""" =!=
        Authorization(OAuth2BearerToken("mF_9.B5f-4.1JqM/"))
      "Authorization: NoParamScheme" =!=
        Authorization(GenericHttpCredentials("NoParamScheme", Map.empty[String, String]))
      "Authorization: NoTokenScheme" =!=
        Authorization(GenericHttpCredentials("NoTokenScheme", ""))
      "Authorization: QVFJQzV3TTJMWTRTZmN3Zk=" =!=
        ErrorInfo(
          "Illegal HTTP header 'Authorization': Invalid input '=', expected tchar, OWS, auth-param, token68 or 'EOI' (line 1, column 23)",
          """QVFJQzV3TTJMWTRTZmN3Zk=
            |                      ^""".stripMarginWithNewline("\n"))
    }

    "Authorization keeps a scheme that only starts with Basic or Bearer generic" in {
      // RFC 9110 section 11.4: credentials = auth-scheme [ 1*SP ( token68 / #auth-param ) ]
      "Authorization: BearerX" =!= Authorization(GenericHttpCredentials("BearerX", ""))
      "Authorization: BearerX mF_9.B5f-4.1JqM/" =!= Authorization(GenericHttpCredentials("BearerX", "mF_9.B5f-4.1JqM/"))
      "Authorization: BasicX abc" =!= Authorization(GenericHttpCredentials("BasicX", "abc"))
      "Authorization: Basic-v2 QWxhZGRpbjpvcGVuIHNlc2FtZQ==" =!=
        Authorization(GenericHttpCredentials("Basic-v2", "QWxhZGRpbjpvcGVuIHNlc2FtZQ=="))
      "Proxy-Authorization: BearerX" =!= `Proxy-Authorization`(GenericHttpCredentials("BearerX", ""))
      """Authorization: BearerX a=b""" =!= Authorization(GenericHttpCredentials("BearerX", Map("a" -> "b")))

      // without the separator the whole token is the scheme, not `Basic` or `Bearer` credentials
      "Authorization: BasicQWxhZGRpbjpvcGVuIHNlc2FtZQ" =!=
        Authorization(GenericHttpCredentials("BasicQWxhZGRpbjpvcGVuIHNlc2FtZQ", ""))
      Authorization.parseFromValueString("BasicQWxhZGRpbjpvcGVuIHNlc2FtZQ==").isLeft shouldEqual true
      Authorization.parseFromValueString("Bearer=").isLeft shouldEqual true

      // the modeled schemes still need their name and the separator only
      "Authorization: bearer mF_9.B5f-4.1JqM/" =!=
        Authorization(OAuth2BearerToken("mF_9.B5f-4.1JqM/")).renderedTo("Bearer mF_9.B5f-4.1JqM/")
      "Authorization: Basic   QWxhZGRpbjpvcGVuIHNlc2FtZQ==" =!=
        Authorization(BasicHttpCredentials("Aladdin", "open sesame")).renderedTo("Basic QWxhZGRpbjpvcGVuIHNlc2FtZQ==")
      "Authorization: Basic" =!= Authorization(GenericHttpCredentials("Basic", ""))
      "Authorization: Bearer" =!= Authorization(GenericHttpCredentials("Bearer", ""))
    }

    "Authorization does not model a value without a colon as BasicHttpCredentials" in {
      // RFC 7617 section 2: user-pass is the user-id, a single colon and the password
      "Authorization: Basic QWxpY2U=" =!= Authorization(GenericHttpCredentials("Basic", "QWxpY2U=")) // "Alice"
      "Authorization: bASIC QWxpY2U=" =!= Authorization(GenericHttpCredentials("bASIC", "QWxpY2U="))
      "Proxy-Authorization: Basic QWxpY2U=" =!=
        `Proxy-Authorization`(GenericHttpCredentials("Basic", "QWxpY2U="))
      "Authorization: Basic realm=\"x\"" =!=
        Authorization(GenericHttpCredentials("Basic", Map("realm" -> "x"))).renderedTo("Basic realm=x")
      // like other credentials, they are not part of the string representation of the header
      HttpHeader.parse("Authorization", "Basic QWxpY2U=") match {
        case HttpHeader.ParsingResult.Ok(header, errors) =>
          errors shouldBe empty
          header.toString shouldEqual "Authorization"
        case other => fail(s"unexpected result $other")
      }

      // the colon is what makes an empty password, an empty user-id or both valid
      "Authorization: Basic QWxpY2U6" =!= Authorization(BasicHttpCredentials("Alice", "")) // "Alice:"
      "Authorization: Basic OnNlY3JldA==" =!= Authorization(BasicHttpCredentials("", "secret")) // ":secret"
      "Authorization: Basic Og==" =!= Authorization(BasicHttpCredentials("", "")) // ":"
      // only the first colon separates
      "Authorization: Basic YTpiOmM=" =!= Authorization(BasicHttpCredentials("a", "b:c")) // "a:b:c"
    }

    "Cache-Control" in {
      "Cache-Control: no-cache, max-age=0" =!=
        `Cache-Control`(`no-cache`, `max-age`(0))
      "Cache-Control: private=\"Some-Field\"" =!=
        `Cache-Control`(`private`("Some-Field"))
      "Cache-Control: private, community=\"<UCI>\"" =!=
        `Cache-Control`(`private`(), CacheDirective.custom("community", Some("<UCI>")))
      "Cache-Control: max-age=1234567890123456789" =!=
        `Cache-Control`(`max-age`(Int.MaxValue)).renderedTo("max-age=2147483647")
      "Cache-Control: private, no-cache, no-cache=Set-Cookie, proxy-revalidate" =!=
        `Cache-Control`(`private`(), `no-cache`, `no-cache`("Set-Cookie"), `proxy-revalidate`).renderedTo(
          "private, no-cache, no-cache=\"Set-Cookie\", proxy-revalidate")
      "Cache-Control: no-cache=Set-Cookie" =!=
        `Cache-Control`(`no-cache`("Set-Cookie")).renderedTo("no-cache=\"Set-Cookie\"")
      "Cache-Control: private=\"a,b\", no-cache" =!=
        `Cache-Control`(`private`("a", "b"), `no-cache`)
      "Cache-Control: private, immutable" =!=
        `Cache-Control`(`private`(), immutableDirective)
    }

    "Cache-Control freshness lifetime directive names are case-insensitive" in {
      "Cache-Control: Max-Age=60, S-MaxAge=120, Max-Age-Policy=stable" =!=
        `Cache-Control`(`max-age`(60), `s-maxage`(120), CacheDirective.custom("Max-Age-Policy", Some("stable")))
          .renderedTo("max-age=60, s-maxage=120, Max-Age-Policy=stable")
      "Cache-Control: max-age=60, s-maxage=120" =!= `Cache-Control`(`max-age`(60), `s-maxage`(120))
    }

    "Cache-Control modeled name casing" - {
      for ((value, expected, rendered) <- Seq(
          ("No-StOrE", `no-store`, "no-store"),
          ("No-TrAnSfOrM", `no-transform`, "no-transform"),
          ("MaX-StAlE", `max-stale`(None), "max-stale"),
          ("MaX-StAlE=15", `max-stale`(Some(15)), "max-stale=15"),
          ("MiN-FrEsH=25", `min-fresh`(25), "min-fresh=25"),
          ("OnLy-If-CaChEd", `only-if-cached`, "only-if-cached"),
          ("PuBlIc", `public`, "public"),
          ("PrIvAtE", `private`(), "private"),
          ("""PrIvAtE="X-Color,X-Theme"""", `private`("X-Color", "X-Theme"), """private="X-Color,X-Theme""""),
          ("No-CaChE", `no-cache`, "no-cache"),
          ("""No-CaChE="X-Title"""", `no-cache`("X-Title"), """no-cache="X-Title""""),
          ("MuSt-ReVaLiDaTe", `must-revalidate`, "must-revalidate"),
          ("PrOxY-ReVaLiDaTe", `proxy-revalidate`, "proxy-revalidate"),
          ("ImMuTaBlE", immutableDirective, "immutable"))) {
        s"recognizes $value" in {
          s"Cache-Control: $value" =!= `Cache-Control`(expected).renderedTo(rendered)
        }
      }

      "preserves extension names sharing a modeled prefix" in {
        "Cache-Control: No-StOrE-Policy=Custom, PrIvAtE-Fields=Theme, MaX-StAlE-Policy=Long" =!=
          `Cache-Control`(
            CacheDirective.custom("No-StOrE-Policy", Some("Custom")),
            CacheDirective.custom("PrIvAtE-Fields", Some("Theme")),
            CacheDirective.custom("MaX-StAlE-Policy", Some("Long")))
      }
    }

    "Cache-Control quoted numeric argument interoperability" - {
      for ((incoming, canonical, expected) <- Seq(
          ("""max-age="60"""", "max-age=60", `max-age`(60)),
          ("""s-maxage="120"""", "s-maxage=120", `s-maxage`(120)),
          ("""max-stale="15"""", "max-stale=15", `max-stale`(Some(15L))),
          ("""min-fresh="25"""", "min-fresh=25", `min-fresh`(25)))) {
        s"normalizes $incoming" in {
          val typed = `Cache-Control`(expected)
          s"Cache-Control: $canonical" =!= typed
          s"Cache-Control: $incoming" =!= typed.renderedTo(canonical)
          org.apache.pekko.http.javadsl.model.HttpHeader.parse("Cache-Control", incoming) shouldBe typed
        }
      }

      "keeps bare max-stale, field-name arguments and extensions" in {
        "Cache-Control: max-stale" =!= `Cache-Control`(`max-stale`(None))
        """Cache-Control: no-cache="X-Theme,X-Color"""" =!= `Cache-Control`(`no-cache`("X-Theme", "X-Color"))
        """Cache-Control: preview-window="two words"""" =!= `Cache-Control`(
          CacheDirective.custom("preview-window", Some("two words")))
      }
    }

    "Cache-Control with whitespace before the list separator" in {
      "Cache-Control: no-store , public" =!=> "no-store, public"
      "Cache-Control: no-transform , public" =!=> "no-transform, public"
      "Cache-Control: only-if-cached , public" =!=> "only-if-cached, public"
      "Cache-Control: public , no-store" =!=> "public, no-store"
      "Cache-Control: private , no-store" =!=> "private, no-store"
      "Cache-Control: no-cache , no-store" =!=> "no-cache, no-store"
      "Cache-Control: must-revalidate , public" =!=> "must-revalidate, public"
      "Cache-Control: proxy-revalidate , public" =!=> "proxy-revalidate, public"
      "Cache-Control: immutable , public" =!=> "immutable, public"
      "Cache-Control: max-stale , public" =!=> "max-stale, public"
      "Cache-Control: no-store\t, public" =!=> "no-store, public"
      "Cache-Control: private=\"a\" , public" =!=> "private=\"a\", public"
      "Cache-Control: no-cache=\"a\" , public" =!=> "no-cache=\"a\", public"
      "Cache-Control: no-cache=\"a , b\"" =!= `Cache-Control`(`no-cache`("a", "b")).renderedTo("no-cache=\"a,b\"")
    }

    "Connection" in {
      "Connection: close" =!= Connection("close")
      "Connection: pipapo, close" =!= Connection("pipapo", "close")
    }

    "zero-directive Cache-Control is preserved without errors by generic parsing" in {
      val name = "cAcHe-CoNtRoL"
      for ((received, rawValue) <- Seq("" -> "", " \t" -> "", "," -> ",", ", ," -> ", ,")) {
        val raw = RawHeader(name, rawValue)
        HttpHeader.parse(name, received) shouldBe HttpHeader.ParsingResult.Ok(raw, Nil)
        org.apache.pekko.http.javadsl.model.HttpHeader.parse(name, received) shouldBe raw
      }
      HttpHeader.parse("X-Example", "") shouldBe HttpHeader.ParsingResult.Ok(RawHeader("X-Example", ""), Nil)
    }

    "zero-directive Cache-Control explicitly fails modeled parsing" in {
      for (value <- Seq("", " \t", ",", ", ,"))
        `Cache-Control`.parseFromValueString(value) shouldBe Left(
          List(ErrorInfo("Cache-Control requires at least one directive")))
      `Cache-Control`.parseFromValueString("max-age=60") shouldBe Right(`Cache-Control`(`max-age`(60)))
    }

    "list headers with empty list elements (RFC 9110 section 5.6.1)" in {
      "Cache-Control: no-store,, public" =!= `Cache-Control`(`no-store`, `public`).renderedTo("no-store, public")
      "Cache-Control: , no-store, public" =!= `Cache-Control`(`no-store`, `public`).renderedTo("no-store, public")
      "Cache-Control: no-store, public," =!= `Cache-Control`(`no-store`, `public`).renderedTo("no-store, public")
      "Cache-Control: ,, no-store , , public ,," =!=
        `Cache-Control`(`no-store`, `public`).renderedTo("no-store, public")
      "Cache-Control: no-cache=\"a,, b\"" =!= `Cache-Control`(`no-cache`("a", "b")).renderedTo("no-cache=\"a,b\"")
      "Connection: close,, foo" =!= Connection("close", "foo").renderedTo("close, foo")
      "Allow: GET,, POST" =!= Allow(GET, POST).renderedTo("GET, POST")
      "If-None-Match: \"a\",, \"b\"" =!=
        `If-None-Match`(EntityTag("a"), EntityTag("b")).renderedTo("\"a\", \"b\"")
      "Accept: text/plain,, text/html" =!=
        Accept(`text/plain`, `text/html`).renderedTo("text/plain, text/html")
      "Accept-Ranges: , bytes," =!= `Accept-Ranges`(RangeUnits.Bytes).renderedTo("bytes")
      "Range: bytes=0-1,, 3-4," =!= Range(ByteRange(0, 1), ByteRange(3, 4)).renderedTo("bytes=0-1, 3-4")
      "Transfer-Encoding: , gzip,, chunked" =!=
        `Transfer-Encoding`(TransferEncodings.gzip, TransferEncodings.chunked).renderedTo("gzip, chunked")
      "WWW-Authenticate: Basic realm=\"a\",, foo=bar,, Bearer," =!=
        `WWW-Authenticate`(HttpChallenge("Basic", Some("a"), Map("foo" -> "bar")), HttpChallenge("Bearer", None))
          .renderedTo("Basic realm=\"a\",foo=bar, Bearer")
    }

    "Connection with an empty list element is still recognised as closing the connection" in {
      val HttpHeader.ParsingResult.Ok(header, Nil) = HttpHeader.parse("Connection", "close,, foo")
      header shouldBe a[Connection]
      withClue(s"parsed header $header: ") { header.asInstanceOf[Connection].hasClose shouldBe true }
    }

    "a list header that requires an element but contains only empty list elements is not parsed" in {
      for ((name, value) <- List("Connection" -> ", ,", "If-None-Match" -> ",")) {
        val HttpHeader.ParsingResult.Ok(header, errors) = HttpHeader.parse(name, value)
        withClue(s"$name: $value parsed to $header: ") {
          header shouldBe a[RawHeader]
          errors should have size 1
        }
      }
    }

    "a list header that allows no elements accepts only empty list elements" in {
      val HttpHeader.ParsingResult.Ok(header, Nil) = HttpHeader.parse("Allow", ", ,")
      header shouldEqual Allow()
    }

    for (extensionType <- Seq("inline-preview", "AttachmentPreview", "form-data-preview")) {
      s"Content-Disposition preserves extension token $extensionType" in {
        val value = s"""$extensionType; filename="report.txt""""
        val expected =
          `Content-Disposition`(ContentDispositionTypes.Ext(extensionType), Map("filename" -> "report.txt"))
        s"Content-Disposition: $value" =!= expected
        pekko.http.javadsl.model.HttpHeader.parse("Content-Disposition", value) shouldBe expected
      }
    }

    "Content-Disposition recognizes complete built-in types case-insensitively" in {
      val builtIns = Seq("INLINE" -> ContentDispositionTypes.inline, "Attachment" -> ContentDispositionTypes.attachment,
        "FORM-DATA" -> ContentDispositionTypes.`form-data`)
      val filename = """filename="report.txt""""
      for ((spelling, disposition) <- builtIns) {
        val expected = `Content-Disposition`(disposition, Map("filename" -> "report.txt"))
        s"Content-Disposition: $spelling; $filename" =!= expected.renderedTo(s"${disposition.name}; $filename")
      }
    }

    "Content-Disposition" in {
      "Content-Disposition: form-data" =!= `Content-Disposition`(ContentDispositionTypes.`form-data`)
      "Content-Disposition: attachment; filename=\"file/txt\"; name=\"field1\"" =!=
        `Content-Disposition`(ContentDispositionTypes.attachment, Map("filename" -> "file/txt", "name" -> "field1"))
      "Content-Disposition: attachment; name=\"field1\"; other=\"\"" =!=
        `Content-Disposition`(ContentDispositionTypes.attachment, Map("name" -> "field1", "other" -> ""))
      "Content-Disposition: attachment; filename=\"x=2*2+1(?)\"; filename*=UTF-8''x%3D2%2A2+1%28%E2%82%AC%29" =!=
        `Content-Disposition`(ContentDispositionTypes.attachment, Map("filename" -> "x=2*2+1(€)"))
      "Content-Disposition: attachment; filename*=UTF-8''x%27%3D2%2A2+1%28%E2%82%AC%29; filename=\"x'=2*2+1(?)\"" =!=
        `Content-Disposition`(ContentDispositionTypes.attachment, Map("filename" -> "x'=2*2+1(€)")).renderedTo(
          "attachment; filename=\"x'=2*2+1(?)\"; filename*=UTF-8''x%27%3D2%2A2+1%28%E2%82%AC%29")
      "Content-Disposition: attachment; filename=\"naive\"; filename*=UTF-8''na%C3%AFve" <=!=
        `Content-Disposition`(ContentDispositionTypes.attachment, Map("filename" -> "naive", "filename*" -> "naïve"))
      "Content-Disposition: attachment; filename=\"naive\"; filename*=UTF-8''na%C3%AFve" <=!=
        `Content-Disposition`(ContentDispositionTypes.attachment, Map("filename*" -> "naïve", "filename" -> "naive"))
      "Content-Disposition: attachment; filename*=UTF-8''US-$%20rates" =!=
        `Content-Disposition`(ContentDispositionTypes.attachment, Map("filename" -> "US-$ rates")).renderedTo(
          "attachment; filename=\"US-$ rates\"")
      "Content-Disposition: attachment; filename=\"euro sign.txt\"; filename*=UTF-8''%E2%82%AC%20sign.txt" =!=
        `Content-Disposition`(ContentDispositionTypes.attachment, Map("filename" -> "€ sign.txt")).renderedTo(
          "attachment; filename=\"? sign.txt\"; filename*=UTF-8''%E2%82%AC%20sign.txt")
      "Content-Disposition: attachment; filename*=UTF-8''%E2%82%AC%20sign.txt" =!=
        `Content-Disposition`(ContentDispositionTypes.attachment, Map("filename" -> "€ sign.txt")).renderedTo(
          "attachment; filename=\"? sign.txt\"; filename*=UTF-8''%E2%82%AC%20sign.txt")
      "Content-Disposition: attachment; filename*=ISO-8859-1''t%e9l%e9phone" =!=
        `Content-Disposition`(ContentDispositionTypes.attachment, Map("filename" -> "téléphone")).renderedTo(
          "attachment; filename=\"t?l?phone\"; filename*=UTF-8''t%C3%A9l%C3%A9phone")
      "Content-Disposition: attachment; filename=\"téléphone\"" =!=
        `Content-Disposition`(ContentDispositionTypes.attachment, Map("filename" -> "téléphone")).renderedTo(
          "attachment; filename=\"t?l?phone\"; filename*=UTF-8''t%C3%A9l%C3%A9phone")
      "Content-Disposition: attachment; filename*=UTF-8'en-US'esc-%22%5C%25.x" =!=
        `Content-Disposition`(ContentDispositionTypes.attachment, Map("filename" -> "esc-\"\\%.x")).renderedTo(
          "attachment; filename=\"esc-???.x\"; filename*=UTF-8''esc-%22%5C%25.x")
    }

    "Content-Disposition accepts whitespace after filename* before the next parameter" in {
      val headerName = "Content-Disposition"
      val expected =
        `Content-Disposition`(ContentDispositionTypes.attachment, Map("filename" -> "report.txt", "size" -> "12"))
      for (separator <- Seq(";", " ;")) {
        val value = s"attachment; filename*=UTF-8''report.txt${separator} size=12"
        HttpHeader.parse(headerName, value) shouldBe HttpHeader.ParsingResult.Ok(expected, Nil)
        pekko.http.javadsl.model.HttpHeader.parse(headerName, value) shouldBe expected
      }
    }

    "Content-Encoding" in {
      "Content-Encoding: gzip" =!= `Content-Encoding`(gzip)
      "Content-Encoding: compress, pipapo" =!= `Content-Encoding`(compress, HttpEncoding.custom("pipapo"))
    }

    "Content-Encoding retains zero codings without generic diagnostics" in {
      val name = "cOnTeNt-EnCoDiNg"
      for ((received, rawValue) <- Seq("" -> "", " \t" -> "", "," -> ",", ", ," -> ", ,")) {
        val expected = RawHeader(name, rawValue)
        HttpHeader.parse(name, received) shouldBe HttpHeader.ParsingResult.Ok(expected, Nil)
        pekko.http.javadsl.model.HttpHeader.parse(name, received) shouldBe expected
        `Content-Encoding`.parseFromValueString(received) match {
          case Left(errors)  => errors.map(_.summary) shouldBe List("Content-Encoding requires at least one coding")
          case Right(header) => fail(s"Expected a zero-coding field to remain raw, got $header")
        }
      }
    }

    "Content-Encoding resolves a mixed-case registered coding" in {
      val value = "GZip, pipapo"
      val canonical = "gzip, pipapo"
      s"Content-Encoding: $value" =!= `Content-Encoding`(gzip, HttpEncoding.custom("pipapo")).renderedTo(canonical)

      pekko.http.javadsl.model.HttpHeader.parse("Content-Encoding", value) match {
        case header: pekko.http.javadsl.model.headers.ContentEncoding =>
          val encodings = header.getEncodings().iterator()
          encodings.next().value() shouldBe "gzip"
          encodings.next().value() shouldBe "pipapo"
          encodings.hasNext shouldBe false
          header.value shouldBe canonical
        case other => fail(s"Expected a modeled Content-Encoding header, got $other")
      }
    }

    "Vary preserves field names and detects a wildcard on any line" in {
      val fields = Vary("Origin", "Accept-Encoding")
      "Vary: Origin, Accept-Encoding" =!= fields
      "Vary: *" =!= Vary("*")
      "Vary: " =!= Vary(Seq.empty).renderedTo("")
      "Vary: X-*, origin, Origin" =!= Vary("X-*", "origin", "Origin")
      Vary("X-*").isWildcard shouldBe false
      val lines = Seq(fields, Vary("Accept"))
      val combined = Vary.combined(lines)
      combined.map(_.fieldNames) shouldBe Some(Seq("Origin", "Accept-Encoding", "Accept"))
      combined.map(_.isWildcard) shouldBe Some(false)
      Vary.combined(Vary("*") +: lines).map(_.isWildcard) shouldBe Some(true)
      Vary.parseFromValueString("Origin, *").map(_.isWildcard) shouldBe Right(true)
      Vary.parseFromValueString("bad name").isLeft shouldBe true
      an[IllegalArgumentException] should be thrownBy Vary("bad name")
    }

    "Vary.combined handles modeled and raw lines identically for responses and header sequences" in {
      def check(headers: Seq[HttpHeader], expected: Option[Vary]): Unit = {
        Vary.combined(headers) shouldBe expected
        Vary.combined(HttpResponse(headers = headers)) shouldBe expected
      }

      check(Seq(Vary("Origin"), RawHeader("X-Other", "*"), RawHeader("vArY", "Accept, origin")),
        Some(Vary("Origin", "Accept", "origin")))
      check(Seq(RawHeader("vary", "*")), Some(Vary("*")))
      check(Seq(Vary("Origin"), RawHeader("Vary", "bad name, *")), None)
      check(Seq(RawHeader("Vary", "")), Some(Vary(Seq.empty)))
      check(Seq.empty, Some(Vary(Seq.empty)))
    }

    "Content-Language parses ordered language tags and renders their original spelling" in {
      val expected = `Content-Language`(
        Language("zh-Hant-TW"),
        Language("es-419"),
        Language("en-US-u-ca-gregory"),
        Language("X-pekko"),
        Language("i-default"),
        Language("en"),
        Language("en"))
      "Content-Language: zh-Hant-TW, es-419, en-US-u-ca-gregory, X-pekko, i-default, en, en" =!=
        expected.renderedTo("zh-Hant-TW, es-419, en-US-u-ca-gregory, X-pekko, i-default, en, en")
      "Content-Language: " =!= `Content-Language`(Seq.empty).renderedTo("")
      `Content-Language`.parseFromValueString("de-CH-1901, zh-cmn-Hans-CN, en-x-pekko").map(_.languages) shouldBe
      Right(Seq(Language("de-CH-1901"), Language("zh-cmn-Hans-CN"), Language("en-x-pekko")))
    }

    "Content-Length" in {
      "Content-Length: 42" =!= `Content-Length`(42)
      val maximum = Long.MaxValue.toString
      s"Content-Length: $maximum" =!= `Content-Length`(Long.MaxValue)
      s"Content-Length: 000$maximum" =!= `Content-Length`(Long.MaxValue).renderedTo(maximum)
      org.apache.pekko.http.javadsl.model.HttpHeader.parse("Content-Length", maximum) shouldBe
      `Content-Length`(Long.MaxValue)

      val beyondMaximum = (BigInt(Long.MaxValue) + 1).toString
      HttpHeader.parse("Content-Length", beyondMaximum) match {
        case HttpHeader.ParsingResult.Ok(_: RawHeader, errors) => errors should not be empty
        case other                                             => fail(s"Expected a modeled-header parsing failure, got $other")
      }
      org.apache.pekko.http.javadsl.model.HttpHeader.parse("Content-Length", beyondMaximum) shouldBe a[RawHeader]
    }

    "Content-Location" in {
      "Content-Location: https://spray.io/secure" =!= `Content-Location`(Uri("https://spray.io/secure"))
      "Content-Location: /en-us/default.aspx?foo=bar" =!= `Content-Location`(Uri("/en-us/default.aspx?foo=bar"))
      "Content-Location: https://pekko.apache.org/#sec" =!= ErrorInfo(
        "Illegal HTTP header 'Content-Location': requirement failed",
        "Content-Location header URI must not contain a fragment")
    }

    "Content-Type" in {
      "Content-Type: application/pdf" =!=
        `Content-Type`(`application/pdf`)
      "Content-Type: application/json" =!=
        `Content-Type`(`application/json`)
      "Content-Type: text/plain; charset=utf8" =!=
        `Content-Type`(ContentType(`text/plain`, `UTF-8`)).renderedTo("text/plain; charset=UTF-8")
      "Content-Type: text/plain; Charset=utf8" =!=
        `Content-Type`(ContentType(`text/plain`, `UTF-8`)).renderedTo("text/plain; charset=UTF-8")
      "Content-Type: text/plain" =!=
        `Content-Type`(ContentType.WithMissingCharset(MediaTypes.`text/plain`)).renderedTo("text/plain")
      "Content-Type: text/xml2; version=3; charset=windows-1252" =!=
        `Content-Type`(MediaType.customWithOpenCharset("text", "xml2", params = Map("version" -> "3"))
          .withCharset(HttpCharsets.getForKey("windows-1252").get))
      "Content-Type: text/plain; charset=fancy-pants" =!=
        `Content-Type`(`text/plain`.withCharset(HttpCharset.custom("fancy-pants")))
      "Content-Type: multipart/mixed; boundary=ABC123" =!=
        `Content-Type`(`multipart/mixed`.withBoundary("ABC123"))
          .renderedTo("multipart/mixed; boundary=ABC123")
      "Content-Type: multipart/mixed; boundary=\"ABC/123\"" =!=
        `Content-Type`(`multipart/mixed`.withBoundary("ABC/123"))
          .renderedTo("""multipart/mixed; boundary="ABC/123"""")
      "Content-Type: application/*" =!=
        `Content-Type`(MediaType.customBinary("application", "*", MediaType.Compressible,
          allowArbitrarySubtypes = true))
    }

    "Content-Range" in {
      "Content-Range: bytes 42-1233/1234" =!= `Content-Range`(ContentRange(42, 1233, 1234))
      "Content-Range: bytes 42-1233/*" =!= `Content-Range`(ContentRange(42, 1233))
      "Content-Range: bytes */1234" =!= `Content-Range`(ContentRange.Unsatisfiable(1234))
      "Content-Range: bytes */12345678901234567890123456789" =!= `Content-Range`(
        ContentRange.Unsatisfiable(999999999999999999L))
        .renderedTo("bytes */999999999999999999")
    }

    "Content-Range distinguishes extension and byte ranges in the public model" in {
      def parseJava(value: String): pekko.http.javadsl.model.headers.ContentRange =
        pekko.http.javadsl.model.HttpHeader.parse("Content-Range", value)
          .asInstanceOf[pekko.http.javadsl.model.headers.ContentRange]

      val value = "items 2-4/12"
      val expected = `Content-Range`(RangeUnits.Other("items"), ContentRange.Other("2-4/12"))
      HttpHeader.parse("Content-Range", value) shouldBe HttpHeader.ParsingResult.Ok(expected, Nil)

      val extensionHeader = parseJava(value)
      extensionHeader.rangeUnit().name() shouldBe "items"
      val extensionRange = extensionHeader.contentRange()
      extensionRange.isByteContentRange() shouldBe false
      extensionRange.getOtherValue() shouldBe java.util.Optional.of("2-4/12")
      extensionRange.isOther() shouldBe true

      val byteRange = parseJava("bytes 2-4/12").contentRange()
      byteRange.isByteContentRange() shouldBe true
      byteRange.isOther() shouldBe false
    }

    "Content-Range range unit casing" in {
      "Content-Range: ByTeS 0-1/10" =!= `Content-Range`(ContentRange(0, 1, 10)).renderedTo("bytes 0-1/10")
    }

    "Cookie (RFC 6265)" in {
      "Cookie: SID=31d4d96e407aad42" =!= Cookie("SID" -> "31d4d96e407aad42")
      "Cookie: SID=31d4d96e407aad42; lang=en>US" =!= Cookie("SID" -> "31d4d96e407aad42", "lang" -> "en>US")
      "Cookie: a=1; b=2" =!= Cookie("a" -> "1", "b" -> "2")
      "Cookie: a=1;b=2" =!= Cookie("a" -> "1", "b" -> "2").renderedTo("a=1; b=2")
      "Cookie: a=1 ;b=2" =!= Cookie("a" -> "1", "b" -> "2").renderedTo("a=1; b=2")

      "Cookie: z=0;a=1,b=2" =!= Cookie("z" -> "0").renderedTo("z=0")
      """Cookie: a=1;b="test"""" =!= Cookie("a" -> "1", "b" -> "test").renderedTo("a=1; b=test")

      "Cookie: a=1; b=f\"d\"c\"; c=xyz" =!= Cookie("a" -> "1", "c" -> "xyz").renderedTo("a=1; c=xyz")
      "Cookie: a=1; b=ä; c=d" =!= Cookie("a" -> "1", "c" -> "d").renderedTo("a=1; c=d")

      "Cookie: a=1,2" =!=
        ErrorInfo(
          "Illegal HTTP header 'Cookie'",
          "Cookie header contained no parsable cookie values.")
    }

    "Cookie (Raw)" in {
      "Cookie: SID=31d4d96e407aad42" =!= Cookie("SID" -> "31d4d96e407aad42").withCookieParsingMode(
        CookieParsingMode.Raw)
      "Cookie: SID=31d4d96e407aad42; lang=en>US" =!= Cookie("SID" -> "31d4d96e407aad42",
        "lang" -> "en>US").withCookieParsingMode(CookieParsingMode.Raw)
      "Cookie: a=1; b=2" =!= Cookie("a" -> "1", "b" -> "2").withCookieParsingMode(CookieParsingMode.Raw)
      "Cookie: a=1;b=2" =!= Cookie("a" -> "1", "b" -> "2").renderedTo("a=1; b=2").withCookieParsingMode(
        CookieParsingMode.Raw)
      "Cookie: a=1 ;b=2" =!= Cookie(List(HttpCookiePair.raw("a" -> "1 "), HttpCookiePair("b" -> "2"))).renderedTo(
        "a=1 ; b=2").withCookieParsingMode(CookieParsingMode.Raw)

      "Cookie: z=0; a=1,b=2" =!= Cookie(List(HttpCookiePair("z" -> "0"),
        HttpCookiePair.raw("a" -> "1,b=2"))).withCookieParsingMode(CookieParsingMode.Raw)
      """Cookie: a=1;b="test"""" =!= Cookie(List(HttpCookiePair("a" -> "1"),
        HttpCookiePair.raw("b" -> "\"test\""))).renderedTo("a=1; b=\"test\"").withCookieParsingMode(
        CookieParsingMode.Raw)
      "Cookie: a=1; b=f\"d\"c\"; c=xyz" =!= Cookie(List(HttpCookiePair("a" -> "1"),
        HttpCookiePair.raw("b" -> "f\"d\"c\""), HttpCookiePair("c" -> "xyz"))).withCookieParsingMode(
        CookieParsingMode.Raw)
      "Cookie: a=1; b=ä; c=d" =!= Cookie(List(HttpCookiePair("a" -> "1"), HttpCookiePair.raw("b" -> "ä"),
        HttpCookiePair("c" -> "d"))).withCookieParsingMode(CookieParsingMode.Raw)
    }

    "Date" in {
      "Date: Wed, 13 Jul 2011 08:12:31 GMT" =!= Date(DateTime(2011, 7, 13, 8, 12, 31))
      "Date: Wed, 13-Jul-2011 08:12:31 GMT" =!= Date(DateTime(2011, 7, 13, 8, 12, 31)).renderedTo(
        "Wed, 13 Jul 2011 08:12:31 GMT")
      "Date: Wed, 13-Jul-11 08:12:31 GMT" =!= Date(DateTime(2011, 7, 13, 8, 12, 31)).renderedTo(
        "Wed, 13 Jul 2011 08:12:31 GMT")
      "Date: Mon, 13-Jul-70 08:12:31 GMT" =!= Date(DateTime(1970, 7, 13, 8, 12, 31)).renderedTo(
        "Mon, 13 Jul 1970 08:12:31 GMT")
      "Date: Fri, 23 Mar 1804 12:11:10 UTC" =!= Date(DateTime(1804, 3, 23, 12, 11, 10)).renderedTo(
        "Fri, 23 Mar 1804 12:11:10 GMT")
    }

    "parse valid IMF-fixdate month ends" in {
      val dates = Seq(
        "Thu, 29 Feb 2024 06:07:08 GMT" -> "2024-02-29T06:07:08Z",
        "Tue, 29 Feb 2000 11:12:13 GMT" -> "2000-02-29T11:12:13Z",
        "Sun, 31 Dec 2023 23:59:59 GMT" -> "2023-12-31T23:59:59Z")
      dates.foreach { case (value, expected) =>
        HttpHeader.parse("Date", value) match {
          case HttpHeader.ParsingResult.Ok(Date(date), Nil) => date.clicks shouldBe Instant.parse(expected).toEpochMilli
          case other                                        => fail(s"Expected a modeled Date without errors for $value, got $other")
        }
      }
    }

    "opaque entity-tag rendering" - {
      val tag = EntityTag("revision\\East")
      val weakTag = tag.copy(weak = true)
      val otherTag = EntityTag("West")
      for ((name, value, expected) <- Seq(
          ("ETag", """W/"revision\East"""", ETag(weakTag)),
          ("If-Match", """"revision\East", "West"""", `If-Match`(tag, otherTag)),
          ("If-None-Match", """W/"revision\East", "West"""", `If-None-Match`(weakTag, otherTag)),
          ("If-Range", """"revision\East"""", `If-Range`(tag)))) {
        s"$name preserves a literal backslash" in {
          val header = HttpHeader.parse(name, value) match {
            case HttpHeader.ParsingResult.Ok(header, Nil) => header
            case other                                    => fail(s"Expected a modeled $name without errors, got $other")
          }
          header shouldBe expected
          header.value shouldBe value
          HttpHeader.parse(name, header.value) shouldBe HttpHeader.ParsingResult.Ok(expected, Nil)
          org.apache.pekko.http.javadsl.model.HttpHeader.parse(name, value).value() shouldBe value

          val rendered = new ByteArrayRendering(64) ~~ header
          new String(rendered.get, java.nio.charset.StandardCharsets.ISO_8859_1) shouldBe s"$name: $value\r\n"
        }
      }

      "keeps empty and case-distinct tags unchanged" in {
        "ETag: \"\"" =!= ETag("")
        """ETag: "EaSt"""" =!= ETag("EaSt")
        EntityTag.matches(EntityTag("EaSt"), EntityTag("east"), weakComparison = true) shouldBe false
      }
    }

    "preserve commas inside opaque entity tags" in {
      val strong = EntityTag("rev,blue")
      val weak = EntityTag("rev,green", weak = true)
      val cases = Seq[(String, String, HttpHeader)](
        ("ETag", "\"rev,blue\"", ETag(strong)),
        ("ETag", "W/\"rev,green\"", ETag(weak)),
        ("If-Match", "\"rev,blue\", W/\"rev,green\"", `If-Match`(strong, weak)),
        ("If-None-Match", "W/\"rev,green\", \"rev,blue\"", `If-None-Match`(weak, strong)))

      cases.foreach { case (name, value, expected) =>
        withClue(s"$name: $value: ") {
          HttpHeader.parse(name, value) shouldBe HttpHeader.ParsingResult.Ok(expected, Nil)
        }
      }
    }

    "ETag" in {
      """ETag: "938fz3f83z3z38z"""" =!= ETag("938fz3f83z3z38z", weak = false)
      """ETag: W/"938fz3f83z3z38z"""" =!= ETag("938fz3f83z3z38z", weak = true)
    }

    "Expect" in {
      "Expect: 100-continue" =!= Expect.`100-continue`
    }

    "retain an unsupported Expect extension as a raw header with a diagnostic" in {
      val value = "example-extension=ready"
      HttpHeader.parse("Expect", value) match {
        case HttpHeader.ParsingResult.Ok(header: RawHeader, error :: Nil) =>
          header shouldBe RawHeader("Expect", value)
          error.summary should startWith("Illegal HTTP header 'Expect'")
        case other => fail(s"Expected a raw Expect field with one diagnostic, got $other")
      }
    }

    "Expires" in {
      "Expires: Wed, 13 Jul 2011 08:12:31 GMT" =!= Expires(DateTime(2011, 7, 13, 8, 12, 31))
      "Expires: 0" =!= Expires(DateTime.MinValue).renderedTo("Wed, 01 Jan 1800 00:00:00 GMT")
      "Expires: -1" =!= Expires(DateTime.MinValue).renderedTo("Wed, 01 Jan 1800 00:00:00 GMT")
      "Expires: " =!= Expires(DateTime.MinValue).renderedTo("Wed, 01 Jan 1800 00:00:00 GMT")
      "Expires: batman" =!= Expires(DateTime.MinValue).renderedTo("Wed, 01 Jan 1800 00:00:00 GMT")
    }

    "Host" in {
      "Host: www.spray.io:8080" =!= Host("www.spray.io", 8080)
      "Host: spray.io" =!= Host("spray.io")
      "Host: [2001:db8::1]:8080" =!= Host("[2001:db8::1]", 8080)
      "Host: [2001:db8::1]" =!= Host("[2001:db8::1]")
      "Host: [::FFFF:129.144.52.38]" =!= Host("[::FFFF:129.144.52.38]")
      "Host: spray.io:80000" =!= ErrorInfo("Illegal HTTP header 'Host': requirement failed", "Illegal port: 80000")
      "Host: 127.0.0.1:9000" =!= Host("127.0.0.1", 9000)
      "Host: 127.0.0.1" =!= Host("127.0.0.1")
    }

    "Host accepts an empty port and leading zeros in a port" in {
      // RFC 9110 section 7.2: Host = uri-host [ ":" port ], with port = *DIGIT from RFC 3986
      "Host: example.com:" =!= Host("example.com").renderedTo("example.com")
      "Host: [2001:db8::1]:" =!= Host("[2001:db8::1]").renderedTo("[2001:db8::1]")
      "Host: example.com:0008080" =!= Host("example.com", 8080).renderedTo("example.com:8080")
      "Host: example.com:00080000" =!=
        ErrorInfo("Illegal HTTP header 'Host': requirement failed", "Illegal port: 80000")
    }

    "If-Match dispatching" in {
      // https://github.com/akka/akka-http/issues/443 Check dispatching for "if-match" does not throw "RuleNotFound"
      import scala.util._
      import org.parboiled2.DynamicRuleHandler
      import org.parboiled2.support.hlist.{ ::, HNil }
      val Failure(cause) =
        Try(HeaderParser.dispatch(null.asInstanceOf[DynamicRuleHandler[HeaderParser, HttpHeader :: HNil]], "if-match"))
      cause.getClass should be(classOf[NullPointerException])
    }

    "If-Match" in {
      """If-Match: *""" =!= `If-Match`.`*`
      """If-Match: "938fz3f83z3z38z"""" =!= `If-Match`(EntityTag("938fz3f83z3z38z"))
      """If-Match: "938fz3f83z3z38z", "0293f34hhv0nc"""" =!=
        `If-Match`(EntityTag("938fz3f83z3z38z"), EntityTag("0293f34hhv0nc"))
      """If-Match: "a" , W/"b"""" =!= `If-Match`(EntityTag("a"), EntityTag("b", weak = true)).renderedTo(
        """"a", W/"b"""")
    }

    "If-Modified-Since" in {
      "If-Modified-Since: Wed, 13 Jul 2011 08:12:31 GMT" =!= `If-Modified-Since`(DateTime(2011, 7, 13, 8, 12, 31))
      "If-Modified-Since: Tue, 09 May 2017 18:49:57 GMT" =!= `If-Modified-Since`(DateTime(2017, 5, 9, 18, 49, 57))
      "If-Modified-Since: Tue, 9 May 2017 18:49:57 GMT" =!=> "Tue, 09 May 2017 18:49:57 GMT"
      "If-Modified-Since: Tue, 9 May 17 18:49:57 GMT" =!=> "Tue, 09 May 2017 18:49:57 GMT"
      "If-Modified-Since: Sat, 09 May 70 18:49:57 GMT" =!=> "Sat, 09 May 1970 18:49:57 GMT"
    }

    "only Expires gives `0` a meaning as a date" in {
      // RFC 9110 sections 13.1.3 and 13.1.4: a conditional date that is not a valid HTTP-date is ignored
      for (name <- Seq("If-Modified-Since", "If-Unmodified-Since", "Last-Modified", "Date"); value <- Seq("0", " 0 "))
        HttpHeader.parse(name, value) match {
          case HttpHeader.ParsingResult.Ok(RawHeader(`name`, "0"), errors) => errors should not be empty
          case other                                                       => fail(s"Expected an unmodeled $name: 0 with errors, got $other")
        }
      // RFC 9111 section 5.3: an invalid Expires date, "especially the value 0", means already expired
      "Expires: 0" =!= Expires(DateTime.MinValue).renderedTo("Wed, 01 Jan 1800 00:00:00 GMT")
      "Expires: 0 GMT" =!= Expires(DateTime.MinValue).renderedTo("Wed, 01 Jan 1800 00:00:00 GMT")
      "Set-Cookie: sid=value; Expires=0; Path=/" =!=
        `Set-Cookie`(HttpCookie("sid", "value", expires = Some(DateTime.MinValue), path = Some("/")))
          .renderedTo("sid=value; Expires=Wed, 01 Jan 1800 00:00:00 GMT; Path=/")
      // a validator that cannot match: the Range is ignored, as before
      "If-Range: 0" =!= `If-Range`(DateTime.MinValue).renderedTo("Wed, 01 Jan 1800 00:00:00 GMT")
      "Retry-After: 0" =!= `Retry-After`(0)
    }

    "If-None-Match" in {
      """If-None-Match: *""" =!= `If-None-Match`.`*`
      """If-None-Match: "938fz3f83z3z38z"""" =!= `If-None-Match`(EntityTag("938fz3f83z3z38z"))
      """If-None-Match: "938fz3f83z3z38z", "0293f34hhv0nc"""" =!=
        `If-None-Match`(EntityTag("938fz3f83z3z38z"), EntityTag("0293f34hhv0nc"))
      """If-None-Match: W/"938fz3f83z3z38z"""" =!= `If-None-Match`(EntityTag("938fz3f83z3z38z", weak = true))
      """If-None-Match: W/"a" , "b"""" =!= `If-None-Match`(EntityTag("a", weak = true), EntityTag("b")).renderedTo(
        """W/"a", "b"""")
    }

    "If-Range" in {
      """If-Range: "abcdefg"""" =!= `If-Range`(Left(EntityTag("abcdefg")))
      """If-Range: Wed, 13 Jul 2011 08:12:31 GMT""" =!= `If-Range`(Right(DateTime(2011, 7, 13, 8, 12, 31)))
      "If-Range: Sun Nov  6 08:49:37 1994" =!=
        `If-Range`(Right(DateTime(1994, 11, 6, 8, 49, 37))).renderedTo("Sun, 06 Nov 1994 08:49:37 GMT")
    }

    "If-Unmodified-Since" in {
      "If-Unmodified-Since: Wed, 13 Jul 2011 08:12:31 GMT" =!= `If-Unmodified-Since`(DateTime(2011, 7, 13, 8, 12, 31))
    }

    "Last-Modified" in {
      "Last-Modified: Wed, 13 Jul 2011 08:12:31 GMT" =!= `Last-Modified`(DateTime(2011, 7, 13, 8, 12, 31))
    }

    "Location retains a fragment in a relative URI reference" in {
      val fragment = "overview"
      val value = s"/guide#$fragment"
      val expected = Location(Uri(path = Uri.Path.Empty / "guide", fragment = Some(fragment)))
      s"Location: $value" =!= expected.renderedTo(value)

      val javaHeader = pekko.http.javadsl.model.HttpHeader.parse("Location", value)
      javaHeader shouldBe expected
      val javaUri = javaHeader.asInstanceOf[pekko.http.javadsl.model.headers.Location].getUri()
      javaUri.fragment() shouldBe java.util.Optional.of(fragment)
      javaHeader.value() shouldBe value
    }

    "Location distinguishes absent and explicitly empty fragments" in {
      Seq(
        ("/guide", None, java.util.Optional.empty[String]()),
        ("/guide#", Some(""), java.util.Optional.of(""))).foreach {
        case (value, fragment, javaFragment) =>
          val expected = Location(Uri(path = Uri.Path.Empty / "guide", fragment = fragment))
          withClue(s"Location: $value: ") {
            HttpHeader.parse("Location", value) shouldBe HttpHeader.ParsingResult.Ok(expected, Nil)
            val javaHeader = pekko.http.javadsl.model.HttpHeader.parse("Location", value)
            javaHeader.asInstanceOf[pekko.http.javadsl.model.headers.Location].getUri().fragment() shouldBe javaFragment
          }
      }
    }

    "Location" in {
      "Location: https://spray.io/secure" =!= Location(Uri("https://spray.io/secure"))
      "Location: /en-us/default.aspx" =!= Location(Uri("/en-us/default.aspx"))
      "Location: https://spray.io/{sec}" =!= Location(Uri("https://spray.io/{sec}")).renderedTo(
        "https://spray.io/%7Bsec%7D")
      "Location: https://spray.io/ sec" =!= ErrorInfo(
        "Illegal HTTP header 'Location': Invalid input ' ', " +
        "expected segment, '/', '?', '#' or 'EOI' (line 1, column 18)", "https://spray.io/ sec\n                 ^")
    }

    "Link anchor accepts quoted and token URI references" in {
      val quoted = """</page>; anchor="chapter"; rel=next"""
      val bare = "</page>; anchor=chapter; rel=next"
      val expected = Link(Uri("/page"), LinkParams.anchor(Uri("chapter")), LinkParams.next)

      Seq(quoted, bare).foreach { value =>
        s"Link: $value" =!= expected.renderedTo(quoted)
        val parsed = pekko.http.javadsl.model.HttpHeader.parse("Link", value)
        parsed shouldBe expected
        parsed.value shouldBe quoted
      }
    }

    "Link standard parameter names are case-insensitive" in {
      val encodedTitle = "UTF-8'fr'Caf%C3%A9%20du%20coin"
      val value = """</page>; REL=prev; Anchor="/contents"; Rev=chapter; HREFLANG=de-DE; """ +
        s"""Media=print; TITLE="Cafe du coin"; Title*=$encodedTitle; TYPE=application/json"""
      val rendered = """</page>; rel=prev; anchor="/contents"; rev=chapter; hreflang=de-DE; """ +
        s"""media=print; title="Cafe du coin"; title*=$encodedTitle; type=application/json"""
      val expected = Link(Uri("/page"), LinkParams.prev, LinkParams.anchor(Uri("/contents")), LinkParams.rev("chapter"),
        LinkParams.hreflang(Language("de", "DE")), LinkParams.media("print"), LinkParams.title("Cafe du coin"),
        LinkParams.`title*`(encodedTitle), LinkParams.`type`(`application/json`))

      s"Link: $rendered" =!= expected
      s"Link: $value" =!= expected.renderedTo(rendered)
    }

    "Link standard hreflang accepts quoted language tags" in {
      val value = """</page>; rel=alternate; hreflang=de-DE; hreflang="es-419"; hreflang="sr-Latn-RS""""
      val rendered = "</page>; rel=alternate; hreflang=de-DE; hreflang=es-419; hreflang=sr-Latn-RS"
      val expected = Link(Uri("/page"), LinkParams.rel("alternate"), LinkParams.hreflang(Language("de", "DE")),
        LinkParams.hreflang(Language("es", "419")), LinkParams.hreflang(Language("sr", "Latn", "RS")))

      s"Link: $value" =!= expected.renderedTo(rendered)
    }

    "Link" in {
      "Link: </?page=2>; rel=next" =!= Link(Uri("/?page=2"), LinkParams.next)
      "Link: <https://spray.io>; rel=next" =!= Link(Uri("https://spray.io"), LinkParams.next)
      """Link: </>; rel=prev, </page/2>; rel="next"""" =!=
        Link(LinkValue(Uri("/"), LinkParams.prev), LinkValue(Uri("/page/2"), LinkParams.next)).renderedTo(
          "</>; rel=prev, </page/2>; rel=next")

      """Link: </>; rel="x.y-z http://spray.io"""" =!= Link(Uri("/"), LinkParams.rel("x.y-z http://spray.io"))
      """Link: </>; title="My Title"""" =!= Link(Uri("/"), LinkParams.title("My Title"))
      """Link: </>; rel=next; title="My Title"""" =!= Link(Uri("/"), LinkParams.next, LinkParams.title("My Title"))
      """Link: </>; anchor="http://example.com"""" =!= Link(Uri("/"), LinkParams.anchor(Uri("http://example.com")))
      """Link: </>; rev=foo; hreflang=de-de; media=print; type=application/json""" =!=
        Link(Uri("/"), LinkParams.rev("foo"), LinkParams.hreflang(Language("de", "de")), LinkParams.media("print"),
          LinkParams.`type`(`application/json`))
      // empty parameter slots in the media type, as for Content-Type
      """Link: </>; type="application/json;;foo=bar;"""" =!=
        Link(Uri("/"), LinkParams.`type`(`application/json`.withParams(Map("foo" -> "bar")))).renderedTo(
          """</>; type="application/json; foo=bar"""")

      /* Link header field examples from RFC 8288 section 3.5. */
      """Link: <http://example.com/TheBook/chapter2>; rel="previous"; title="previous chapter"""" =!=
        Link(Uri("http://example.com/TheBook/chapter2"), LinkParams.rel("previous"),
          LinkParams.title("previous chapter"))
          .renderedTo("""<http://example.com/TheBook/chapter2>; rel=previous; title="previous chapter"""")

      """Link: </>; rel="http://example.net/foo"""" =!= Link(Uri("/"), LinkParams.rel("http://example.net/foo"))
        .renderedTo("""</>; rel="http://example.net/foo"""")

      """Link: <http://example.org/>; rel="start http://example.net/relation/other"""" =!= Link(
        Uri("http://example.org/"),
        LinkParams.rel("start http://example.net/relation/other"))

      // RFC 8288 section 3.3 requires parsers to ignore any rel parameters after the first.
      "Link: </>; rel=prev; rel=next" =!=> "</>; rel=prev"

      // make sure we still parse unquoted rel uri
      """Link: <http://example.org/>; rel=http://example.net/relation/other""" =!=> """<http://example.org/>; rel="http://example.net/relation/other""""
      """Link: </>; rev=http://example.net/foo""" =!=> """</>; rev="http://example.net/foo""""
    }

    "Link accepts a link-value without parameters" in {
      // RFC 8288 section 3: link-value = "<" URI-Reference ">" *( OWS ";" OWS link-param )
      "Link: <http://example.com/>" =!= Link(Seq(LinkValue(Uri("http://example.com/"), Nil)))
      "Link: <http://a/>, <http://b/>" =!=
        Link(Seq(LinkValue(Uri("http://a/"), Nil), LinkValue(Uri("http://b/"), Nil)))
      "Link: </a> , </b>; rel=next,</c>" =!=
        Link(Seq(LinkValue(Uri("/a"), Nil), LinkValue(Uri("/b"), LinkParams.next), LinkValue(Uri("/c"), Nil)))
          .renderedTo("</a>, </b>; rel=next, </c>")
      // a parameter separator still needs a parameter
      Link.parseFromValueString("</a>;").isLeft shouldEqual true
      Link.parseFromValueString("</a>; , </b>").isLeft shouldEqual true
    }

    "Link extension attributes" in {
      val expected = Link(Uri("/site.css"), LinkParams.rel("preload"), LinkParams.extension("as", "style"),
        LinkParams.extension("x-enabled"), LinkParams.title("Styles"), LinkParams.extension("x-empty", ""),
        LinkParams.extension("x-label", "team \"blue\""), LinkParams.extension("x-tag", "first"),
        LinkParams.extension("x-tag", "second"))
      val value =
        """</site.css>; rel=preload; as=style; x-enabled; title="Styles"; x-empty=""; x-label="team \"blue\""; x-tag=first; x-tag=second"""

      s"Link: $value" =!= expected.renderedTo(value)
      s"Link: ${value.replace("as=style", "As = \"style\"")}" =!= expected.renderedTo(value)

      val spaced = Link(Uri("/site.css"), LinkParams.rel("preload"), LinkParams.extension("x-label", "team  notes"))
      HeaderParser.parseFull("link", "</site.css>; rel=preload; x-label=\"team  notes\"",
        HeaderParser.DefaultSettings) shouldBe HeaderParser.Success(spaced)
    }

    "Link model keeps a bare extension after a media type hint" in {
      val link = Link(LinkValue(Uri("/site.css"),
        List(
          LinkParams.rel("preload"), LinkParams.`type`(`text/css`),
          LinkParams.extension("x-enabled"), LinkParams.extension("as", "style"))))

      HttpHeader.parse("Link", link.value) match {
        case HttpHeader.ParsingResult.Ok(parsed: Link, Nil) =>
          parsed.values should have size 1
          val params = parsed.values.head.params
          params.map(_.key) shouldBe Seq("rel", "type", "x-enabled", "as")
          params.head.value shouldBe "preload"
          params(1).value match {
            case mediaType: MediaType =>
              mediaType.value shouldBe "text/css"
              mediaType.params shouldBe empty
            case other => fail(s"Expected a plain media type, got $other")
          }
          params.drop(2).collect { case p: LinkParams.Extension => p.valueOption } shouldBe Seq(None, Some("style"))
        case other => fail(s"Expected a modeled Link without warnings, got $other")
      }
      link.value shouldBe """</site.css>; rel=preload; type="text/css"; x-enabled; as=style"""
    }

    "Link type round-trips quoted MIME parameters with escaping and following extensions" in {
      val mediaType = MediaType.customMultipart("mixed", Map("boundary" -> """a"b\c"""))
      val link = Link(
        Uri("/calendar"),
        LinkParams.rel("alternate"),
        LinkParams.`type`(mediaType),
        LinkParams.extension("as", "fetch"))
      val expected =
        """</calendar>; rel=alternate; type="multipart/mixed; boundary=\"a\\\"b\\\\c\""; as=fetch"""
      link.value shouldBe expected
      s"Link: $expected" =!= link

      val emptyParamType = `application/json`.withParams(Map("profile" -> ""))
      val emptyParamLink = Link(Uri("/schema"), LinkParams.rel("describedby"), LinkParams.`type`(emptyParamType))
      val expectedEmpty = """</schema>; rel=describedby; type="application/json; profile=\"\"""""
      emptyParamLink.value shouldBe expectedEmpty
      s"Link: $expectedEmpty" =!= emptyParamLink
    }

    "Link quoted type forwards customMediaTypes settings" in {
      val customType =
        MediaType.customWithFixedCharset("application", "vnd.example.report", HttpCharsets.`UTF-8`)
      val settings = HeaderParser.Settings(customMediaTypes = {
        case ("application", "vnd.example.report") => Some(customType)
        case _                                     => None
      })
      val raw =
        """</report>; rel=alternate; type="application/vnd.example.report; profile=\"spring report\""; as=fetch"""

      HttpHeader.parse("Link", raw, settings) match {
        case HttpHeader.ParsingResult.Ok(parsed: Link, Nil) =>
          val params = parsed.values.head.params
          params.map(_.key) shouldBe Seq("rel", "type", "as")
          params(1) match {
            case LinkParams.`type`(mt: MediaType.WithFixedCharset) =>
              mt.mainType shouldBe "application"
              mt.subType shouldBe "vnd.example.report"
              mt.charset shouldBe HttpCharsets.`UTF-8`
              mt.params shouldBe Map("profile" -> "spring report")
            case other => fail(s"Expected registered custom MediaType.WithFixedCharset, got $other")
          }
          params(2) shouldBe LinkParams.extension("as", "fetch")
        case other => fail(s"Expected modeled Link with custom media type, got $other")
      }

      HttpHeader.parse("Link", raw, HeaderParser.DefaultSettings) match {
        case HttpHeader.ParsingResult.Ok(parsed: Link, Nil) =>
          parsed.values.head.params(1) match {
            case LinkParams.`type`(mt) => mt.binary shouldBe true
            case other                 => fail(s"Expected fallback binary MediaType, got $other")
          }
        case other => fail(s"Expected modeled Link with default settings, got $other")
      }
    }

    "Link invalid quoted type falls back to RawHeader" in {
      for (raw <- Seq(
          """</site.css>; rel=preload; type="not-a-media-type"""",
          """</site.css>; rel=preload; type=""""",
          """</site.css>; rel=preload; type="multipart/mixed; boundary=\"spring fair\" trailing"""")) {
        HttpHeader.parse("Link", raw) match {
          case HttpHeader.ParsingResult.Ok(header: RawHeader, errors) =>
            header shouldBe RawHeader("Link", raw)
            errors shouldBe List(ErrorInfo("Illegal HTTP header 'Link'", "Illegal Link type parameter"))
          case other => fail(s"Expected RawHeader fallback for $raw, got $other")
        }
      }

      val unterminated = """</site.css>; rel=preload; type="text/css; broken=\"unterminated"""
      HttpHeader.parse("Link", unterminated) match {
        case HttpHeader.ParsingResult.Ok(header: RawHeader, errors) =>
          header shouldBe RawHeader("Link", unterminated)
          errors should not be empty
        case other => fail(s"Expected RawHeader fallback for $unterminated, got $other")
      }
    }

    "Origin" in {
      "Origin: null" =!= Origin(Nil)
      "Origin: http://spray.io" =!= Origin("http://spray.io")
    }

    "Proxy-Authenticate" in {
      "Proxy-Authenticate: Basic realm=\"WallyWorld\",attr=\"val>ue\", Fancy realm=\"yeah\"" =!=
        `Proxy-Authenticate`(HttpChallenge("Basic", Some("WallyWorld"), Map("attr" -> "val>ue")),
          HttpChallenge("Fancy", Some("yeah")))
      """Proxy-Authenticate: NTLM TlRMTVNTUAABAAAABzIAAAYABgArAAAACwALACAAAABXT1JLU1RBVElPTkRPTUFJTg==""" =!=
        `Proxy-Authenticate`(HttpChallenge("NTLM", None,
          Map("" -> "TlRMTVNTUAABAAAABzIAAAYABgArAAAACwALACAAAABXT1JLU1RBVElPTkRPTUFJTg==")))
    }

    "Proxy-Authorization" in {
      """Proxy-Authorization: Fancy nonce="4\\2",yes=no""" =!=
        `Proxy-Authorization`(GenericHttpCredentials("Fancy", Map("nonce" -> """4\2""", "yes" -> "no")))
      "Proxy-Authorization: Fancy QWxhZGRpbjpvcGVuIHNlc2FtZQ==" =!=
        `Proxy-Authorization`(GenericHttpCredentials("Fancy", "QWxhZGRpbjpvcGVuIHNlc2FtZQ=="))
    }

    "Referer" in {
      "Referer: https://spray.io/secure" =!= Referer(Uri("https://spray.io/secure"))
      "Referer: /en-us/default.aspx?foo=bar" =!= Referer(Uri("/en-us/default.aspx?foo=bar"))
      "Referer: https://pekko.apache.org/#sec" =!= ErrorInfo(
        "Illegal HTTP header 'Referer': requirement failed",
        "Referer header URI must not contain a fragment")
    }

    "Retry-After" in {
      "Retry-After: 120" =!= `Retry-After`(120)
      "Retry-After: Wed, 21 Oct 2015 07:28:00 GMT" =!= `Retry-After`(DateTime(2015, 10, 21, 7, 28))
    }

    "Server" in {
      "Server: as fghf.fdf/xx" =!= `Server`(Vector(ProductVersion("as"), ProductVersion("fghf.fdf", "xx")))
    }

    "Available-Dictionary" in {
      val hash = ByteString(java.util.Base64.getDecoder.decode("pZGm1Av0IEBKARczz7exkNYsZb8LzaMrV7J32a2fFG4="))
      "Available-Dictionary: :pZGm1Av0IEBKARczz7exkNYsZb8LzaMrV7J32a2fFG4=:" =!= `Available-Dictionary`(hash)
      an[IllegalArgumentException] should be thrownBy `Available-Dictionary`(hash.drop(1))
      HttpHeader.parse("Available-Dictionary", "pZGm1Av0IEBKARczz7exkNYsZb8LzaMrV7J32a2fFG4=") should beInvalid
      HttpHeader.parse("Available-Dictionary", ":AAAA:") should beInvalid
      HttpHeader.parse("Available-Dictionary", ":not base64:") should beInvalid
      // parameters are ignored (RFC 9651 section 3.3)
      "Available-Dictionary: :pZGm1Av0IEBKARczz7exkNYsZb8LzaMrV7J32a2fFG4=:;a=1;b" =!=
        `Available-Dictionary`(hash).renderedTo(":pZGm1Av0IEBKARczz7exkNYsZb8LzaMrV7J32a2fFG4=:")
      // also with a Display String as the value (RFC 9651 section 3.3.8)
      "Available-Dictionary: :pZGm1Av0IEBKARczz7exkNYsZb8LzaMrV7J32a2fFG4=:;a=%\"f%c3%bc, (x);\";b" =!=
        `Available-Dictionary`(hash).renderedTo(":pZGm1Av0IEBKARczz7exkNYsZb8LzaMrV7J32a2fFG4=:")
      HttpHeader.parse("Available-Dictionary",
        ":pZGm1Av0IEBKARczz7exkNYsZb8LzaMrV7J32a2fFG4=:;a=%\"open") should beInvalid
    }

    "Dictionary-ID" in {
      """Dictionary-ID: "dictionary-12345"""" =!= `Dictionary-ID`("dictionary-12345")
      """Dictionary-ID: "with \"quote\" and \\"""" =!= `Dictionary-ID`("""with "quote" and \""")
      an[IllegalArgumentException] should be thrownBy `Dictionary-ID`("a" * 1025)
      an[IllegalArgumentException] should be thrownBy `Dictionary-ID`("caf\u00e9")
      HttpHeader.parse("Dictionary-ID", "token") should beInvalid
      // parameters are ignored (RFC 9651 section 3.3)
      """Dictionary-ID: "dictionary-12345";a=1;b""" =!=
        `Dictionary-ID`("dictionary-12345").renderedTo("\"dictionary-12345\"")
    }

    "Use-As-Dictionary" in {
      """Use-As-Dictionary: match="/app/*/main.js"""" =!= `Use-As-Dictionary`("/app/*/main.js")
      """Use-As-Dictionary: match="/product/*", match-dest=("document" "frame"), id="v1", type=other""" =!=
        `Use-As-Dictionary`("/product/*", Seq("document", "frame"), "v1", "other")
      // the defaults are not rendered, and members that are not known are ignored
      """Use-As-Dictionary: unknown, other=1;a=b, match="/*";p, match-dest=(), id="", type=raw, list=(1 a "b")""" =!=
        `Use-As-Dictionary`("/*").renderedTo("""match="/*"""")
      // a member or parameter that is a Display String is ignored as well (RFC 9651 section 3.3.8)
      """Use-As-Dictionary: match="/*";p=%"a, b", note=%"f%c3%bc, (x);", list=(%"a" 1)""" =!=
        `Use-As-Dictionary`("/*").renderedTo("""match="/*"""")

      // whitespace around the whole value, around the separators and in inner lists
      val expected = HttpHeader.ParsingResult.Ok(`Use-As-Dictionary`("/*", Seq("a", "b"), "v1"), Nil)
      HttpHeader.parse("Use-As-Dictionary", """  match="/*", match-dest=("a" "b"), id="v1"  """) shouldEqual expected
      HttpHeader.parse("Use-As-Dictionary", """match="/*" ,match-dest=( "a"  "b" )  ,  id="v1"""") shouldEqual expected
      HttpHeader.parse("Use-As-Dictionary", """match="/*"; p=1, match-dest=("a" "b"), id="v1"""") shouldEqual expected
      // but not around the '=' of a member
      HttpHeader.parse("Use-As-Dictionary", """match ="/*"""") should beInvalid
      HttpHeader.parse("Use-As-Dictionary", """match= "/*"""") should beInvalid
      HttpHeader.parse("Available-Dictionary", ": pZGm1Av0IEBKARczz7exkNYsZb8LzaMrV7J32a2fFG4=:") should beInvalid

      HttpHeader.parse("Use-As-Dictionary", """id="v1"""") should beInvalid // no match
      HttpHeader.parse("Use-As-Dictionary", "match=token") should beInvalid
      HttpHeader.parse("Use-As-Dictionary", """match="/*", match-dest="document"""") should beInvalid
      HttpHeader.parse("Use-As-Dictionary", """match="/*", id=1""") should beInvalid
      HttpHeader.parse("Use-As-Dictionary", """match="/*", type="raw"""") should beInvalid
      an[IllegalArgumentException] should be thrownBy `Use-As-Dictionary`("/*", dictionaryType = "not a token")
    }

    "Strict-Transport-Security" in {
      "Strict-Transport-Security: max-age=31536000" =!= `Strict-Transport-Security`(maxAge = 31536000)
      "Strict-Transport-Security: max-age=31536000" =!= `Strict-Transport-Security`(maxAge = 31536000,
        includeSubDomains = false)
      "Strict-Transport-Security: max-age=31536000; includeSubDomains" =!= `Strict-Transport-Security`(
        maxAge = 31536000, includeSubDomains = true)
      "Strict-Transport-Security: includeSubDomains ; max-age=1" =!= `Strict-Transport-Security`(
        maxAge = 1, includeSubDomains = true).renderedTo("max-age=1; includeSubDomains")
      "Strict-Transport-Security: max-age=1; includeSubDomains ;" =!= `Strict-Transport-Security`(
        maxAge = 1, includeSubDomains = true).renderedTo("max-age=1; includeSubDomains")
    }

    "Strict-Transport-Security ignores a directive whose name only starts with includeSubDomains" in {
      "Strict-Transport-Security: max-age=10; includeSubDomainsX" =!= `Strict-Transport-Security`(maxAge = 10)
        .renderedTo("max-age=10")
      "Strict-Transport-Security: includeSubDomainsX; max-age=10" =!= `Strict-Transport-Security`(maxAge = 10)
        .renderedTo("max-age=10")
      "Strict-Transport-Security: max-age=10; includeSubDomainsX; preload" =!= `Strict-Transport-Security`(maxAge = 10)
        .renderedTo("max-age=10")
      "Strict-Transport-Security: max-age=10; includeSubDomains-preview=1" =!= `Strict-Transport-Security`(maxAge = 10)
        .renderedTo("max-age=10")
      // the real directive next to a look-alike is still recognized, in any case
      "Strict-Transport-Security: max-age=10; includeSubDomainsX; INCLUDESUBDOMAINS" =!= `Strict-Transport-Security`(
        maxAge = 10, includeSubDomains = true).renderedTo("max-age=10; includeSubDomains")
      // a value that does not follow the directive grammar is still not modeled
      `Strict-Transport-Security`.parseFromValueString("max-age=10; includeSubDomains junk").isLeft shouldEqual true
      `Strict-Transport-Security`.parseFromValueString("max-age=10; includeSubDomains=x").isLeft shouldEqual true
    }

    "TE" in {
      "TE: chunked" =!= TE(TransferEncodings.chunked)
      "TE: gzip" =!= TE(TransferEncodings.gzip)
      "TE: trailers" =!= TE(TransferEncodings.trailers)
      "TE: someextension" =!= TE(TransferEncodings.Extension("someextension"))
    }

    "TE models a coding that only starts with the name of a known coding as an extension" in {
      "TE: gzipx" =!= TE(TransferEncodings.Extension("gzipx"))
      "TE: chunkedx, trailersx" =!= TE(TransferEncodings.Extension("chunkedx"),
        TransferEncodings.Extension("trailersx"))
      "TE: gzipx;q=0.5" =!= TE(TransferEncodings.Extension("gzipx", Map("q" -> "0.5"))).renderedTo("gzipx; q=0.5")
      "TE: deflatex; q=0.5, gzip;q=0.5, trailers" =!= TE(
        TransferEncodings.Extension("deflatex", Map("q" -> "0.5")),
        TransferEncodings.Extension("gzip", Map("q" -> "0.5")),
        TransferEncodings.trailers).renderedTo("deflatex; q=0.5, gzip; q=0.5, trailers")
    }

    "TE keeps the parameters of a known coding" in {
      "TE: gzip;x=1" =!= TE(TransferEncodings.Extension("gzip", Map("x" -> "1"))).renderedTo("gzip; x=1")
      "TE: gzip;x=1;q=0.5, trailers" =!= TE(
        TransferEncodings.Extension("gzip", Map("x" -> "1", "q" -> "0.5")), TransferEncodings.trailers)
        .renderedTo("gzip; q=0.5; x=1, trailers")
    }

    "TE preserves modeled weights for built-in transfer codings" in {
      val gzip = TransferEncodings.Extension("gzip", Map("q" -> "0"))
      val deflate = TransferEncodings.Extension("deflate", Map("q" -> "0.125"))
      val compress = TransferEncodings.Extension("compress", Map("q" -> "1.000"))
      "TE: gzip; q=0, DEFLATE; Q=0.125, compress; q=1.000, trailers" =!=
        TE(gzip, deflate, compress, TransferEncodings.trailers)
          .renderedTo("gzip; q=0, deflate; q=0.125, compress; q=1.000, trailers")
      "TE: trailers, deflate;q=0.125, gzip" =!=
        TE(TransferEncodings.trailers, deflate, TransferEncodings.gzip).renderedTo("trailers, deflate; q=0.125, gzip")
      "TE: gzip; q=1." =!= TE(TransferEncodings.Extension("gzip", Map("q" -> "1.")))

      val HttpHeader.ParsingResult.Ok(header: TE, Nil) = HttpHeader.parse("TE", "DEFLATE; Q=0.125"): @unchecked
      HttpHeader.parse("TE", header.value) shouldEqual HttpHeader.ParsingResult.Ok(header, Nil)

      val javaHeader: pekko.http.javadsl.model.headers.TE = header
      val coding = javaHeader.getAcceptableEncodings().iterator().next()
      coding.name() shouldEqual "deflate"
      coding.getParams().get("q") shouldEqual "0.125"
      coding should not be (TransferEncodings.deflate)
    }

    "Transfer-Encoding" in {
      "Transfer-Encoding: chunked" =!= `Transfer-Encoding`(TransferEncodings.chunked)
      "Transfer-Encoding: cHuNkEd" =!= `Transfer-Encoding`(TransferEncodings.chunked).renderedTo("chunked")
      "Transfer-Encoding: gzip" =!= `Transfer-Encoding`(TransferEncodings.gzip)
      "Transfer-Encoding: trailers" =!= `Transfer-Encoding`(TransferEncodings.trailers)
      "Transfer-Encoding: someextension" =!= `Transfer-Encoding`(TransferEncodings.Extension("someextension"))
    }

    "Transfer-Encoding models a coding that only starts with the name of a known coding as an extension" in {
      "Transfer-Encoding: gzipx" =!= `Transfer-Encoding`(TransferEncodings.Extension("gzipx"))
      "Transfer-Encoding: chunkedx" =!= `Transfer-Encoding`(TransferEncodings.Extension("chunkedx"))
      "Transfer-Encoding: deflatex, compress-2, trailers.x" =!= `Transfer-Encoding`(
        TransferEncodings.Extension("deflatex"),
        TransferEncodings.Extension("compress-2"),
        TransferEncodings.Extension("trailers.x"))
      "Transfer-Encoding: CHUNKEDx, gzip, chunked" =!= `Transfer-Encoding`(
        TransferEncodings.Extension("CHUNKEDx"), TransferEncodings.gzip, TransferEncodings.chunked)

      val HttpHeader.ParsingResult.Ok(header: `Transfer-Encoding`, Nil) =
        HttpHeader.parse("Transfer-Encoding", "chunkedx"): @unchecked
      header.isChunked shouldEqual false
    }

    "Transfer-Encoding keeps the parameters of a known coding" in {
      "Transfer-Encoding: gzip;x=1" =!=
        `Transfer-Encoding`(TransferEncodings.Extension("gzip", Map("x" -> "1"))).renderedTo("gzip; x=1")
      "Transfer-Encoding: deflate ; level=\"9\", chunked" =!= `Transfer-Encoding`(
        TransferEncodings.Extension("deflate", Map("level" -> "9")), TransferEncodings.chunked)
        .renderedTo("deflate; level=9, chunked")

      // a coding with parameters is not the plain coding
      val HttpHeader.ParsingResult.Ok(header: `Transfer-Encoding`, Nil) =
        HttpHeader.parse("Transfer-Encoding", "chunked;x=1"): @unchecked
      header shouldEqual `Transfer-Encoding`(TransferEncodings.Extension("chunked", Map("x" -> "1")))
      header.isChunked shouldEqual false
    }

    "Range" in {
      "Range: bytes=0-1" =!= Range(ByteRange(0, 1))
      "Range: bytes=0-" =!= Range(ByteRange.fromOffset(0))
      "Range: bytes=-1" =!= Range(ByteRange.suffix(1))
      "Range: bytes=0-1, 2-3, -99" =!= Range(ByteRange(0, 1), ByteRange(2, 3), ByteRange.suffix(99))
    }

    "Range range unit casing" in {
      "Range: bYtEs=0-1" =!= Range(ByteRange(0, 1)).renderedTo("bytes=0-1")
      // RFC 9110 verified erratum 7306 clarifies OWS after '='.
      "Range: bytes= 0-1" =!= Range(ByteRange(0, 1)).renderedTo("bytes=0-1")
    }

    "Range and Content-Range numbers keep their value behind leading zeros" in {
      val zeros = "0" * 19 // more digits than the 18-digit cap, but the same value
      s"Range: bytes=-${zeros}5" =!= Range(ByteRange.suffix(5)).renderedTo("bytes=-5")
      s"Range: bytes=${zeros}1-2" =!= Range(ByteRange(1, 2)).renderedTo("bytes=1-2")
      s"Range: bytes=1-${zeros}2" =!= Range(ByteRange(1, 2)).renderedTo("bytes=1-2")
      s"Range: bytes=${zeros}7-" =!= Range(ByteRange.fromOffset(7)).renderedTo("bytes=7-")
      s"Range: bytes=${zeros}0-${zeros}0" =!= Range(ByteRange(0, 0)).renderedTo("bytes=0-0")
      s"Content-Range: bytes ${zeros}42-${zeros}1233/${zeros}1234" =!=
        `Content-Range`(ContentRange(42, 1233, 1234)).renderedTo("bytes 42-1233/1234")
      s"Content-Range: bytes */${zeros}1234" =!=
        `Content-Range`(ContentRange.Unsatisfiable(1234)).renderedTo("bytes */1234")

      // 18 significant digits are still exact, more are still capped
      s"Range: bytes=-${zeros}123456789012345678" =!=
        Range(ByteRange.suffix(123456789012345678L)).renderedTo("bytes=-123456789012345678")
      s"Range: bytes=-${zeros}1234567890123456789" =!=
        Range(ByteRange.suffix(999999999999999999L)).renderedTo("bytes=-999999999999999999")
      "Range: bytes=-1234567890123456789" =!=
        Range(ByteRange.suffix(999999999999999999L)).renderedTo("bytes=-999999999999999999")
    }

    "Sec-WebSocket-Accept" in {
      "Sec-WebSocket-Accept: ZGgwOTM0Z2owcmViamRvcGcK" =!= `Sec-WebSocket-Accept`("ZGgwOTM0Z2owcmViamRvcGcK")
    }
    "retain the Sec-WebSocket-Extensions case-class API" in {
      val extensions = Vector(WebSocketExtension("permessage-deflate"))
      val original = new `Sec-WebSocket-Extensions`(extensions)
      val `Sec-WebSocket-Extensions`(extracted) = original.copy()
      extracted shouldEqual extensions
      original.productArity shouldEqual 1
      original.copy(extensions = Vector(WebSocketExtension("x-custom"))) shouldEqual
      `Sec-WebSocket-Extensions`(Vector(WebSocketExtension("x-custom")))
    }

    "carry parser metadata without changing Sec-WebSocket-Extensions value semantics" in {
      val extensions = Vector(WebSocketExtension("permessage-deflate"))
      val ordinary = `Sec-WebSocket-Extensions`(extensions)
      val marked = `Sec-WebSocket-Extensions`.fromParser(extensions, invalidPerMessageDeflateParameterSyntax = true)
      val `Sec-WebSocket-Extensions`(extracted) = marked
      ordinary.invalidPerMessageDeflateParameterSyntax shouldBe false
      marked.invalidPerMessageDeflateParameterSyntax shouldBe true
      marked.copy().invalidPerMessageDeflateParameterSyntax shouldBe true
      extracted shouldEqual extensions
      marked.productArity shouldEqual ordinary.productArity
      marked shouldEqual ordinary
      ordinary shouldEqual marked
      marked.hashCode shouldEqual ordinary.hashCode
      marked.value shouldEqual ordinary.value
    }

    "Sec-WebSocket-Extensions" in {
      "Sec-WebSocket-Extensions: abc" =!=
        `Sec-WebSocket-Extensions`(Vector(WebSocketExtension("abc")))
      "Sec-WebSocket-Extensions: abc, def" =!=
        `Sec-WebSocket-Extensions`(Vector(WebSocketExtension("abc"), WebSocketExtension("def")))
      "Sec-WebSocket-Extensions: abc; param=2; use_y, def" =!=
        `Sec-WebSocket-Extensions`(Vector(WebSocketExtension("abc", Map("param" -> "2", "use_y" -> "")),
          WebSocketExtension("def")))
      "Sec-WebSocket-Extensions: abc; param=\",xyz\", def" =!=
        `Sec-WebSocket-Extensions`(Vector(WebSocketExtension("abc", Map("param" -> ",xyz")), WebSocketExtension("def")))

      // Extension offer examples: https://www.rfc-editor.org/rfc/rfc7692.html#section-7.1.3
      "Sec-WebSocket-Extensions: permessage-deflate" =!=
        `Sec-WebSocket-Extensions`(Vector(WebSocketExtension("permessage-deflate")))
      "Sec-WebSocket-Extensions: permessage-deflate; client_max_window_bits; server_max_window_bits=10" =!=
        `Sec-WebSocket-Extensions`(Vector(WebSocketExtension("permessage-deflate",
          Map("client_max_window_bits" -> "", "server_max_window_bits" -> "10"))))
      "Sec-WebSocket-Extensions: permessage-deflate; server_max_window_bits=\"10\"" =!=
        `Sec-WebSocket-Extensions`(Vector(WebSocketExtension("permessage-deflate",
          Map("server_max_window_bits" -> "10")))).renderedTo("permessage-deflate; server_max_window_bits=10")
      "Sec-WebSocket-Extensions: permessage-deflate; client_max_window_bits; server_max_window_bits=10, permessage-deflate; client_max_window_bits" =!=
        `Sec-WebSocket-Extensions`(Vector(
          WebSocketExtension("permessage-deflate",
            Map("client_max_window_bits" -> "", "server_max_window_bits" -> "10")),
          WebSocketExtension("permessage-deflate", Map("client_max_window_bits" -> ""))))
    }
    "Sec-WebSocket-Key" in {
      "Sec-WebSocket-Key: c2Zxb3JpbmgyMzA5dGpoMDIzOWdlcm5vZ2luCg==" =!= `Sec-WebSocket-Key`(
        "c2Zxb3JpbmgyMzA5dGpoMDIzOWdlcm5vZ2luCg==")
    }
    "Sec-WebSocket-Protocol" in {
      "Sec-WebSocket-Protocol: chat" =!= `Sec-WebSocket-Protocol`(Vector("chat"))
      "Sec-WebSocket-Protocol: chat, superchat" =!= `Sec-WebSocket-Protocol`(Vector("chat", "superchat"))
    }
    "Sec-WebSocket-Version" in {
      "Sec-WebSocket-Version: 25" =!= `Sec-WebSocket-Version`(Vector(25))
      "Sec-WebSocket-Version: 13, 8, 7" =!= `Sec-WebSocket-Version`(Vector(13, 8, 7))
      "Sec-WebSocket-Version: 13 , 8" =!= `Sec-WebSocket-Version`(Vector(13, 8)).renderedTo("13, 8")

      "Sec-WebSocket-Version: 255" =!= `Sec-WebSocket-Version`(Vector(255))
      "Sec-WebSocket-Version: 0" =!= `Sec-WebSocket-Version`(Vector(0))
    }

    "Set-Cookie" in {
      "Set-Cookie: SID=\"31d4d96e407aad42\"" =!=
        `Set-Cookie`(HttpCookie("SID", "31d4d96e407aad42")).renderedTo("SID=31d4d96e407aad42")
      "Set-Cookie: SID=31d4d96e407aad42; Domain=example.com; Path=/" =!=
        `Set-Cookie`(HttpCookie("SID", "31d4d96e407aad42", path = Some("/"), domain = Some("example.com")))
      "Set-Cookie: lang=en-US; Expires=Wed, 09 Jun 2021 10:18:14 GMT; Path=/hello" =!=
        `Set-Cookie`(HttpCookie("lang", "en-US", expires = Some(DateTime(2021, 6, 9, 10, 18, 14)),
          path = Some("/hello")))
      "Set-Cookie: name=123; Max-Age=12345; Secure" =!=
        `Set-Cookie`(HttpCookie("name", "123", maxAge = Some(12345), secure = true))
      "Set-Cookie: name=123; HttpOnly; fancyPants" =!=
        `Set-Cookie`(HttpCookie("name", "123", httpOnly = true, extension = Some("fancyPants")))
      "Set-Cookie: foo=bar; domain=example.com; Path=/this is a path with blanks; extension with blanks" =!=
        `Set-Cookie`(HttpCookie("foo", "bar", domain = Some("example.com"), path = Some("/this is a path with blanks"),
          extension = Some("extension with blanks"))).renderedTo(
          "foo=bar; Domain=example.com; Path=/this is a path with blanks; extension with blanks")

      // SameSite values
      "Set-Cookie: name=123; SameSite=Lax" =!=
        `Set-Cookie`(HttpCookie("name", "123").withSameSite(SameSite.Lax))
      "Set-Cookie: name=123; SameSite=Strict" =!=
        `Set-Cookie`(HttpCookie("name", "123").withSameSite(SameSite.Strict))
      "Set-Cookie: name=123; SameSite=None" =!=
        `Set-Cookie`(HttpCookie("name", "123").withSameSite(SameSite.None))
      "Set-Cookie: name=123" =!=
        `Set-Cookie`(HttpCookie("name", "123").withSameSite(None))
      "Set-Cookie: name=123; SameSite=sTRIct" =!=
        `Set-Cookie`(HttpCookie("name", "123").withSameSite(SameSite.Strict)).renderedTo("name=123; SameSite=Strict")
      "Set-Cookie: name=123; SameSite=lAX" =!=
        `Set-Cookie`(HttpCookie("name", "123").withSameSite(SameSite.Lax)).renderedTo("name=123; SameSite=Lax")
      "Set-Cookie: name=123; SameSite=NONE" =!=
        `Set-Cookie`(HttpCookie("name", "123").withSameSite(SameSite.None)).renderedTo("name=123; SameSite=None")
      "Set-Cookie: name=123; SameSite=Wrong" =!=
        `Set-Cookie`(HttpCookie("name", "123")).renderedTo("name=123")
      "Set-Cookie: name=123" =!=
        `Set-Cookie`(HttpCookie("name", "123").withSameSite(SameSite("Wrong"))).renderedTo("name=123")

      // test all weekdays
      "Set-Cookie: lang=; Expires=Sun, 07 Dec 2014 00:42:55 GMT; Max-Age=12345" =!=
        `Set-Cookie`(HttpCookie("lang", "", expires = Some(DateTime(2014, 12, 7, 0, 42, 55)), maxAge = Some(12345)))
      "Set-Cookie: lang=; Expires=Sunday, 07 Dec 2014 00:42:55 GMT; Max-Age=12345" =!=
        `Set-Cookie`(HttpCookie("lang", "", expires = Some(DateTime(2014, 12, 7, 0, 42, 55)), maxAge = Some(12345)))
          .renderedTo("lang=; Expires=Sun, 07 Dec 2014 00:42:55 GMT; Max-Age=12345")

      "Set-Cookie: lang=; Expires=Mon, 08 Dec 2014 00:42:55 GMT; Max-Age=12345" =!=
        `Set-Cookie`(HttpCookie("lang", "", expires = Some(DateTime(2014, 12, 8, 0, 42, 55)), maxAge = Some(12345)))
      "Set-Cookie: lang=; Expires=Monday, 08 Dec 2014 00:42:55 GMT; Max-Age=12345" =!=
        `Set-Cookie`(HttpCookie("lang", "", expires = Some(DateTime(2014, 12, 8, 0, 42, 55)), maxAge = Some(12345)))
          .renderedTo("lang=; Expires=Mon, 08 Dec 2014 00:42:55 GMT; Max-Age=12345")

      "Set-Cookie: lang=; Expires=Tue, 09 Dec 2014 00:42:55 GMT; Max-Age=12345" =!=
        `Set-Cookie`(HttpCookie("lang", "", expires = Some(DateTime(2014, 12, 9, 0, 42, 55)), maxAge = Some(12345)))
      "Set-Cookie: lang=; Expires=Tuesday, 09 Dec 2014 00:42:55 GMT; Max-Age=12345" =!=
        `Set-Cookie`(HttpCookie("lang", "", expires = Some(DateTime(2014, 12, 9, 0, 42, 55)), maxAge = Some(12345)))
          .renderedTo("lang=; Expires=Tue, 09 Dec 2014 00:42:55 GMT; Max-Age=12345")

      "Set-Cookie: lang=; Expires=Wed, 10 Dec 2014 00:42:55 GMT; Max-Age=12345" =!=
        `Set-Cookie`(HttpCookie("lang", "", expires = Some(DateTime(2014, 12, 10, 0, 42, 55)), maxAge = Some(12345)))
      "Set-Cookie: lang=; Expires=Wednesday, 10 Dec 2014 00:42:55 GMT; Max-Age=12345" =!=
        `Set-Cookie`(HttpCookie("lang", "", expires = Some(DateTime(2014, 12, 10, 0, 42, 55)), maxAge = Some(12345)))
          .renderedTo("lang=; Expires=Wed, 10 Dec 2014 00:42:55 GMT; Max-Age=12345")

      "Set-Cookie: lang=; Expires=Thu, 11 Dec 2014 00:42:55 GMT; Max-Age=12345" =!=
        `Set-Cookie`(HttpCookie("lang", "", expires = Some(DateTime(2014, 12, 11, 0, 42, 55)), maxAge = Some(12345)))
      "Set-Cookie: lang=; Expires=Thursday, 11 Dec 2014 00:42:55 GMT; Max-Age=12345" =!=
        `Set-Cookie`(HttpCookie("lang", "", expires = Some(DateTime(2014, 12, 11, 0, 42, 55)), maxAge = Some(12345)))
          .renderedTo("lang=; Expires=Thu, 11 Dec 2014 00:42:55 GMT; Max-Age=12345")

      "Set-Cookie: lang=; Expires=Fri, 12 Dec 2014 00:42:55 GMT; Max-Age=12345" =!=
        `Set-Cookie`(HttpCookie("lang", "", expires = Some(DateTime(2014, 12, 12, 0, 42, 55)), maxAge = Some(12345)))
      "Set-Cookie: lang=; Expires=Friday, 12 Dec 2014 00:42:55 GMT; Max-Age=12345" =!=
        `Set-Cookie`(HttpCookie("lang", "", expires = Some(DateTime(2014, 12, 12, 0, 42, 55)), maxAge = Some(12345)))
          .renderedTo("lang=; Expires=Fri, 12 Dec 2014 00:42:55 GMT; Max-Age=12345")

      "Set-Cookie: lang=; Expires=Sat, 13 Dec 2014 00:42:55 GMT; Max-Age=12345" =!=
        `Set-Cookie`(HttpCookie("lang", "", expires = Some(DateTime(2014, 12, 13, 0, 42, 55)), maxAge = Some(12345)))
      "Set-Cookie: lang=; Expires=Saturday, 13 Dec 2014 00:42:55 GMT; Max-Age=12345" =!=
        `Set-Cookie`(HttpCookie("lang", "", expires = Some(DateTime(2014, 12, 13, 0, 42, 55)), maxAge = Some(12345)))
          .renderedTo("lang=; Expires=Sat, 13 Dec 2014 00:42:55 GMT; Max-Age=12345")

      // the weekday is not looked at
      "Set-Cookie: lang=; Expires=Mon, 13 Dec 2014 00:42:55 GMT; Max-Age=12345" =!=
        `Set-Cookie`(HttpCookie("lang", "", expires = Some(DateTime(2014, 12, 13, 0, 42, 55)), maxAge = Some(12345)))
          .renderedTo("lang=; Expires=Sat, 13 Dec 2014 00:42:55 GMT; Max-Age=12345")

      "Set-Cookie: lang=; Expires=xxxx" =!=
        `Set-Cookie`(HttpCookie("lang", "", expires = Some(DateTime.MinValue)))
          .renderedTo("lang=; Expires=Wed, 01 Jan 1800 00:00:00 GMT")

      "Set-Cookie: lang=; domain=----" =!=
        ErrorInfo(
          "Illegal HTTP header 'Set-Cookie': Invalid input '-', expected OWS, domain-value, [;] or 'EOI' (line 1, column 15)",
          "lang=; domain=----\n              ^")

      // extra examples from play
      "Set-Cookie: PLAY_FLASH=\"success=found\"; Path=/; HTTPOnly" =!=
        `Set-Cookie`(HttpCookie("PLAY_FLASH", "success=found", path = Some("/"), httpOnly = true))
          .renderedTo("PLAY_FLASH=success=found; Path=/; HttpOnly")
      "Set-Cookie: PLAY_FLASH=; Expires=Sun, 07 Dec 2014 22:48:47 GMT; Path=/; HTTPOnly" =!=
        `Set-Cookie`(HttpCookie("PLAY_FLASH", "", expires = Some(DateTime(2014, 12, 7, 22, 48, 47)), path = Some("/"),
          httpOnly = true))
          .renderedTo("PLAY_FLASH=; Expires=Sun, 07 Dec 2014 22:48:47 GMT; Path=/; HttpOnly")
    }

    "Upgrade" in {
      "Upgrade: abc, def" =!= Upgrade(Vector(UpgradeProtocol("abc"), UpgradeProtocol("def")))
      "Upgrade: abc, def/38.1" =!= Upgrade(Vector(UpgradeProtocol("abc"), UpgradeProtocol("def", Some("38.1"))))

      "Upgrade: websocket" =!= Upgrade(Vector(UpgradeProtocol("websocket")))
    }

    "User-Agent" in {
      "User-Agent: Mozilla/5.0 (Macintosh; Intel Mac OS X 10_8_3) AppleWebKit/537.31" =!=
        `User-Agent`(ProductVersion("Mozilla", "5.0", "Macintosh; Intel Mac OS X 10_8_3"),
          ProductVersion("AppleWebKit", "537.31"))
      "User-Agent: foo(bar)(baz)" =!=
        `User-Agent`(ProductVersion("foo", "", "bar"), ProductVersion(comment = "baz")).renderedTo("foo (bar) (baz)")
    }

    "WWW-Authenticate" in {
      "WWW-Authenticate: Basic" =!=
        `WWW-Authenticate`(HttpChallenge("Basic", None))
      "WWW-Authenticate: Basic realm=\"WallyWorld\"" =!=
        `WWW-Authenticate`(HttpChallenge("Basic", Some("WallyWorld")))
      "WWW-Authenticate: BaSiC rEaLm=WallyWorld" =!=
        `WWW-Authenticate`(HttpChallenge("BaSiC", "WallyWorld")).renderedTo("BaSiC realm=\"WallyWorld\"")
      "WWW-Authenticate: Basic realm=\"foo<bar\"" =!= `WWW-Authenticate`(HttpChallenge("Basic", Some("foo<bar")))
      """WWW-Authenticate: Digest
                           realm="testrealm@host.com",
                           qop="auth,auth-int",
                           nonce=dcd98b7102dd2f0e8b11d0f600bfb0c093,
                           opaque=5ccc069c403ebaf9f0171e9517f40e41""".stripMarginWithNewline("\r\n") =!=
        `WWW-Authenticate`(HttpChallenge("Digest", "testrealm@host.com",
          Map(
            "nonce" -> "dcd98b7102dd2f0e8b11d0f600bfb0c093",
            "opaque" -> "5ccc069c403ebaf9f0171e9517f40e41",
            "qop" -> "auth,auth-int"))).renderedTo(
          "Digest realm=\"testrealm@host.com\",nonce=dcd98b7102dd2f0e8b11d0f600bfb0c093,opaque=5ccc069c403ebaf9f0171e9517f40e41,qop=\"auth,auth-int\"")
      "WWW-Authenticate: Basic realm=\"WallyWorld\",attr=\"val>ue\", Fancy realm=\"yeah\"" =!=
        `WWW-Authenticate`(HttpChallenge("Basic", Some("WallyWorld"), Map("attr" -> "val>ue")),
          HttpChallenge("Fancy", Some("yeah")))
      "WWW-Authenticate: Basic another=\"val>ue\",attr=value" =!=
        `WWW-Authenticate`(HttpChallenge("Basic", None, Map("another" -> "val>ue", "attr" -> "value")))
      "WWW-Authenticate: Basic attr=value" =!=
        `WWW-Authenticate`(HttpChallenge("Basic", None, Map("attr" -> "value")))
      """WWW-Authenticate: Fancy realm="Secure Area",nonce=42""" =!=
        `WWW-Authenticate`(HttpChallenge("Fancy", Some("Secure Area"), Map("nonce" -> "42")))
      """WWW-Authenticate: NTLM TlRMTVNTUAABAAAABzIAAAYABgArAAAACwALACAAAABXT1JLU1RBVElPTkRPTUFJTg==""" =!=
        `WWW-Authenticate`(HttpChallenge("NTLM", None,
          Map("" -> "TlRMTVNTUAABAAAABzIAAAYABgArAAAACwALACAAAABXT1JLU1RBVElPTkRPTUFJTg==")))
    }

    "X-Forwarded-For" in {
      "X-Forwarded-For: 1.2.3.4" =!= `X-Forwarded-For`(remoteAddress("1.2.3.4"))
      "X-Forwarded-For: 1.2.3.4" <=!= `X-Forwarded-For`(remoteAddress("1.2.3.4", Some(56789)))
      "X-Forwarded-For: 234.123.5.6, 8.8.8.8" =!= `X-Forwarded-For`(remoteAddress("234.123.5.6"),
        remoteAddress("8.8.8.8"))
      "X-Forwarded-For: 1.2.3.4, unknown" =!= `X-Forwarded-For`(remoteAddress("1.2.3.4"), RemoteAddress.Unknown)
      "X-Forwarded-For: 192.0.2.43, 2001:db8:cafe:0:0:0:0:17" =!= `X-Forwarded-For`(remoteAddress("192.0.2.43"),
        remoteAddress("2001:db8:cafe::17"))
      "X-Forwarded-For: 1234:5678:9abc:def1:2345:6789:abcd:ef00" =!= `X-Forwarded-For`(
        remoteAddress("1234:5678:9abc:def1:2345:6789:abcd:ef00"))
      "X-Forwarded-For: 1234:567:9a:d:2:67:abc:ef00" =!= `X-Forwarded-For`(remoteAddress("1234:567:9a:d:2:67:abc:ef00"))
      "X-Forwarded-For: 2001:db8:85a3::8a2e:370:7334" =!=> "2001:db8:85a3:0:0:8a2e:370:7334"
      "X-Forwarded-For: 1:2:3:4:5:6:7:8" =!= `X-Forwarded-For`(remoteAddress("1:2:3:4:5:6:7:8"))
      "X-Forwarded-For: 1:2:3:4:5:6:7:8" <=!= `X-Forwarded-For`(remoteAddress("1:2:3:4:5:6:7:8", Some(9)))
      "X-Forwarded-For: ::2:3:4:5:6:7:8" =!=> "0:2:3:4:5:6:7:8"
      "X-Forwarded-For: ::3:4:5:6:7:8" =!=> "0:0:3:4:5:6:7:8"
      "X-Forwarded-For: ::4:5:6:7:8" =!=> "0:0:0:4:5:6:7:8"
      "X-Forwarded-For: ::5:6:7:8" =!=> "0:0:0:0:5:6:7:8"
      "X-Forwarded-For: ::6:7:8" =!=> "0:0:0:0:0:6:7:8"
      "X-Forwarded-For: ::7:8" =!=> "0:0:0:0:0:0:7:8"
      "X-Forwarded-For: ::8" =!=> "0:0:0:0:0:0:0:8"
      "X-Forwarded-For: 1:2:3:4:5:6:7::" =!=> "1:2:3:4:5:6:7:0"
      "X-Forwarded-For: 1:2:3:4:5:6::" =!=> "1:2:3:4:5:6:0:0"
      "X-Forwarded-For: 1:2:3:4:5::" =!=> "1:2:3:4:5:0:0:0"
      "X-Forwarded-For: 1:2:3:4::" =!=> "1:2:3:4:0:0:0:0"
      "X-Forwarded-For: 1:2:3::" =!=> "1:2:3:0:0:0:0:0"
      "X-Forwarded-For: 1:2::" =!=> "1:2:0:0:0:0:0:0"
      "X-Forwarded-For: 1::" =!=> "1:0:0:0:0:0:0:0"
      "X-Forwarded-For: 1::3:4:5:6:7:8" =!=> "1:0:3:4:5:6:7:8"
      "X-Forwarded-For: 1:2::4:5:6:7:8" =!=> "1:2:0:4:5:6:7:8"
      "X-Forwarded-For: 1:2:3::5:6:7:8" =!=> "1:2:3:0:5:6:7:8"
      "X-Forwarded-For: 1:2:3:4::6:7:8" =!=> "1:2:3:4:0:6:7:8"
      "X-Forwarded-For: 1:2:3:4:5::7:8" =!=> "1:2:3:4:5:0:7:8"
      "X-Forwarded-For: 1:2:3:4:5:6::8" =!=> "1:2:3:4:5:6:0:8"
      "X-Forwarded-For: ::" =!=> "0:0:0:0:0:0:0:0"
      "X-Forwarded-For: 1.2.3.4 , 5.6.7.8" =!= `X-Forwarded-For`(remoteAddress("1.2.3.4"),
        remoteAddress("5.6.7.8")).renderedTo("1.2.3.4, 5.6.7.8")
      "X-Forwarded-For: ::1 , 5.6.7.8" =!=> "0:0:0:0:0:0:0:1, 5.6.7.8"
      "X-Forwarded-For: unknown , 5.6.7.8" =!= `X-Forwarded-For`(RemoteAddress.Unknown,
        remoteAddress("5.6.7.8")).renderedTo("unknown, 5.6.7.8")
      "X-Forwarded-For: 1.2.3.4, pekko.apache.org" =!=
        ErrorInfo(
          "Illegal HTTP header 'X-Forwarded-For': Invalid input 'p', expected WSP, CRLF, ',' or addr (line 1, column 10)",
          "1.2.3.4, pekko.apache.org\n         ^")
    }

    "X-Forwarded-For matches the unknown placeholder case-insensitively" in {
      "X-Forwarded-For: Unknown" =!= `X-Forwarded-For`(RemoteAddress.Unknown).renderedTo("unknown")
      "X-Forwarded-For: UNKNOWN" =!= `X-Forwarded-For`(RemoteAddress.Unknown).renderedTo("unknown")
      "X-Forwarded-For: 192.0.2.1, Unknown" =!= `X-Forwarded-For`(remoteAddress("192.0.2.1"), RemoteAddress.Unknown)
        .renderedTo("192.0.2.1, unknown")
      "X-Forwarded-For: UnKnOwN, 192.0.2.1, 2001:db8::1" =!= `X-Forwarded-For`(RemoteAddress.Unknown,
        remoteAddress("192.0.2.1"), remoteAddress("2001:db8::1")).renderedTo("unknown, 192.0.2.1, 2001:db8:0:0:0:0:0:1")
      // the placeholder still has to be a complete list member
      `X-Forwarded-For`.parseFromValueString("unknownhost").isLeft shouldEqual true
      `X-Forwarded-For`.parseFromValueString("192.0.2.1, Unknown-proxy").isLeft shouldEqual true
    }

    "X-Forwarded-Host" in {
      "X-Forwarded-Host: 1.2.3.4" =!= `X-Forwarded-Host`(Uri.Host("1.2.3.4"))
      "X-Forwarded-Host: [2001:db8:cafe:0:0:0:0:17]" =!= `X-Forwarded-Host`(Uri.Host("2001:db8:cafe:0:0:0:0:17"))
      "X-Forwarded-Host: [1234:5678:9abc:def1:2345:6789:abcd:ef00]" =!= `X-Forwarded-Host`(
        Uri.Host("1234:5678:9abc:def1:2345:6789:abcd:ef00"))
      "X-Forwarded-Host: [1234:567:9a:d:2:67:abc:ef00]" =!= `X-Forwarded-Host`(Uri.Host("1234:567:9a:d:2:67:abc:ef00"))
      "X-Forwarded-Host: [1:2:3:4:5:6:7:8]" =!= `X-Forwarded-Host`(Uri.Host("1:2:3:4:5:6:7:8"))
      "X-Forwarded-Host: pekko.apache.org" =!= `X-Forwarded-Host`(Uri.Host("pekko.apache.org"))
      "X-Forwarded-Host: [1:2:3:4::6:7:8]" =!= `X-Forwarded-Host`(Uri.Host("1:2:3:4::6:7:8"))
    }

    "X-Forwarded-Proto" in {
      "X-Forwarded-Proto: http" =!= `X-Forwarded-Proto`("http")
      "X-Forwarded-Proto: https" =!= `X-Forwarded-Proto`("https")
      "X-Forwarded-Proto: pekko" =!= `X-Forwarded-Proto`("pekko")
    }

    "X-Real-Ip" in {
      "X-Real-Ip: 1.2.3.4" =!= `X-Real-Ip`(remoteAddress("1.2.3.4"))
      "X-Real-Ip: 1.2.3.4" <=!= `X-Real-Ip`(remoteAddress("1.2.3.4", Some(56789)))
      "X-Real-Ip: 2001:db8:cafe:0:0:0:0:17" =!= `X-Real-Ip`(remoteAddress("2001:db8:cafe:0:0:0:0:17"))
      "X-Real-Ip: 1234:5678:9abc:def1:2345:6789:abcd:ef00" =!= `X-Real-Ip`(
        remoteAddress("1234:5678:9abc:def1:2345:6789:abcd:ef00"))
      "X-Real-Ip: 1234:567:9a:d:2:67:abc:ef00" =!= `X-Real-Ip`(remoteAddress("1234:567:9a:d:2:67:abc:ef00"))
      "X-Real-Ip: 2001:db8:85a3::8a2e:370:7334" =!=> "2001:db8:85a3:0:0:8a2e:370:7334"
      "X-Real-Ip: 1:2:3:4:5:6:7:8" =!= `X-Real-Ip`(remoteAddress("1:2:3:4:5:6:7:8"))
      "X-Real-Ip: 1:2:3:4:5:6:7:8" <=!= `X-Real-Ip`(remoteAddress("1:2:3:4:5:6:7:8", Some(9)))
      "X-Real-Ip: ::2:3:4:5:6:7:8" =!=> "0:2:3:4:5:6:7:8"
      "X-Real-Ip: ::3:4:5:6:7:8" =!=> "0:0:3:4:5:6:7:8"
      "X-Real-Ip: ::4:5:6:7:8" =!=> "0:0:0:4:5:6:7:8"
      "X-Real-Ip: ::5:6:7:8" =!=> "0:0:0:0:5:6:7:8"
      "X-Real-Ip: ::6:7:8" =!=> "0:0:0:0:0:6:7:8"
      "X-Real-Ip: ::7:8" =!=> "0:0:0:0:0:0:7:8"
      "X-Real-Ip: ::8" =!=> "0:0:0:0:0:0:0:8"
      "X-Real-Ip: 1:2:3:4:5:6:7::" =!=> "1:2:3:4:5:6:7:0"
      "X-Real-Ip: 1:2:3:4:5:6::" =!=> "1:2:3:4:5:6:0:0"
      "X-Real-Ip: 1:2:3:4:5::" =!=> "1:2:3:4:5:0:0:0"
      "X-Real-Ip: 1:2:3:4::" =!=> "1:2:3:4:0:0:0:0"
      "X-Real-Ip: 1:2:3::" =!=> "1:2:3:0:0:0:0:0"
      "X-Real-Ip: 1:2::" =!=> "1:2:0:0:0:0:0:0"
      "X-Real-Ip: 1::" =!=> "1:0:0:0:0:0:0:0"
      "X-Real-Ip: 1::3:4:5:6:7:8" =!=> "1:0:3:4:5:6:7:8"
      "X-Real-Ip: 1:2::4:5:6:7:8" =!=> "1:2:0:4:5:6:7:8"
      "X-Real-Ip: 1:2:3::5:6:7:8" =!=> "1:2:3:0:5:6:7:8"
      "X-Real-Ip: 1:2:3:4::6:7:8" =!=> "1:2:3:4:0:6:7:8"
      "X-Real-Ip: 1:2:3:4:5::7:8" =!=> "1:2:3:4:5:0:7:8"
      "X-Real-Ip: 1:2:3:4:5:6::8" =!=> "1:2:3:4:5:6:0:8"
      "X-Real-Ip: ::" =!=> "0:0:0:0:0:0:0:0"
      "X-Real-Ip: pekko.apache.org" =!=
        ErrorInfo(
          "Illegal HTTP header 'X-Real-Ip': Invalid input 'p', expected ip-v4-address or ip-v6-address (line 1, column 1)",
          "pekko.apache.org\n^")
    }

    "Trailer" in {
      "Trailer: one" =!= `Trailer`(Seq("one"))
      "Trailer: one, two" =!= `Trailer`(Seq("one", "two"))
      "Trailer: ignore,spacing,          between,    values" =!=> "ignore, spacing, between, values"
      "Trailer: Content-MD5 , ETag,  X-Custom-Field" =!= `Trailer`(Seq("Content-MD5", "ETag", "X-Custom-Field"))
        .renderedTo("Content-MD5, ETag, X-Custom-Field")
      "Trailer: content-md5, ETAG, X-Custom-Field" =!= `Trailer`(Seq("content-md5", "ETAG", "X-Custom-Field"))
      "Trailer: " =!= ErrorInfo(
        summary = "Illegal HTTP header 'Trailer': Trailer values must not be empty",
        detail = "No valid header names specified")
      "Trailer: X-Custom-Hash, X-Custom-Signature" =!= `Trailer`(Seq("X-Custom-Hash", "X-Custom-Signature"))
      "Trailer: Content@Md5" =!= ErrorInfo(
        summary =
          "Illegal HTTP header 'Trailer': Invalid input '@', expected tchar, OWS, listSep, listEnd or 'EOI' (line 1, column 8)",
        detail = "Content@Md5\n       ^")
      "Trailer: Content-Length" =!= ErrorInfo(
        summary = "Illegal HTTP header 'Trailer': Trailer values must not contain forbidden header names",
        detail = "Trailer contained [Content-Length]")
    }

    "RawHeader" in {
      "X-Space-Ranger: no, this rock!" =!= RawHeader("X-Space-Ranger", "no, this rock!")
    }
  }

  "The header parser should" - {
    import HttpHeader._
    "not accept illegal header names" in {
      parse("X:", "a") shouldEqual ParsingResult.Error(ErrorInfo("Illegal HTTP header name", "X:"))
      parse(" X", "a") shouldEqual ParsingResult.Error(ErrorInfo("Illegal HTTP header name", " X"))
      parse("", "a") shouldEqual ParsingResult.Error(ErrorInfo("Illegal HTTP header name", ""))
      an[IllegalHeaderException] should be thrownBy pekko.http.javadsl.model.HttpHeader.parse("", "a")
    }
    "not accept illegal header values" in {
      parse("Foo", "ba\u0000r") shouldEqual ParsingResult.Error(ErrorInfo(
        "Illegal HTTP header value: Invalid input '\\u0000', expected field-value-char, FWS or 'EOI' (line 1, column 3)",
        // the detail is logged under the default `error-logging-verbosity = full`, so the NUL is escaped in it too
        "ba\\u0000r\n  ^"))
    }
    "allow UTF8 characters in RawHeaders" in {
      parse("Flood-Resistant-Hammerdrill", "árvíztűrő ütvefúrógép") shouldEqual
      ParsingResult.Ok(RawHeader("Flood-Resistant-Hammerdrill", "árvíztűrő ütvefúrógép"), Nil)
    }
    "compress value whitespace into single spaces and trim" in {
      parse("Foo", " b  a \tr\t") shouldEqual ParsingResult.Ok(RawHeader("Foo", "b a r"), Nil)
    }
    "resolve obs-fold occurrences" in {
      parse("Foo", "b\r\n\ta \r\n r") shouldEqual ParsingResult.Ok(RawHeader("Foo", "b a r"), Nil)
    }

    "parse with custom uri parsing mode" in {
      val targetUri = Uri("http://example.org/?abc=def=ghi", Uri.ParsingMode.Relaxed)
      HttpHeader.parse("location", "http://example.org/?abc=def=ghi",
        HeaderParser.Settings(uriParsingMode = Uri.ParsingMode.Relaxed)) shouldEqual
      ParsingResult.Ok(Location(targetUri), Nil)
    }
    "parse content-type with custom media types" in {
      // Override the application/json media type and give it an open instead of fixed charset.
      // This allows us to support various third-party agents which use an explicit charset.
      val openJson: WithOpenCharset = MediaType.customWithOpenCharset("application", "json")

      def checkContentType(headerValue: String, contentType: ContentType) = {
        val customMediaTypes: MediaTypes.FindCustom = {
          case ("application", "json") => Some(openJson)
          case _                       => None
        }
        val headerParserSettings = HeaderParser.Settings(customMediaTypes = customMediaTypes)
        val header = `Content-Type`(contentType)
        HttpHeader.parse("content-type", headerValue, headerParserSettings) shouldEqual ParsingResult.Ok(header, Nil)
        header.unsafeToString shouldEqual s"Content-Type: $headerValue"
      }

      checkContentType("application/json", ContentType.WithMissingCharset(openJson))
      checkContentType("application/json; charset=UTF-8", ContentType(openJson, HttpCharsets.`UTF-8`))
    }
    "fail gracefully for deeply nested header comments" in {
      parse("User-Agent", "(" * 10000).errors.head shouldEqual
      ErrorInfo("Illegal HTTP header 'User-Agent': Illegal header value", "Header comment nested too deeply")
    }

    "not break when header-value is null" in {
      val errors = parse("Content-Disposition", null).errors
      errors should have size 1
      errors.head shouldBe an[ErrorInfo]
    }

  }

  // an invalid value of a modeled header is kept as a raw header, together with the error
  def beInvalid: Matcher[HttpHeader.ParsingResult] =
    Matcher {
      case HttpHeader.ParsingResult.Ok(_: RawHeader, errors) if errors.nonEmpty =>
        MatchResult(matches = true, "", "")
      case other => MatchResult(matches = false, s"$other was not invalid", "")
    }

  implicit class TestLine(line: String) {
    def =!=(testHeader: TestExample) = testHeader(line)
    def <=!=(header: HttpHeader) = {
      header.unsafeToString shouldEqual line
    }
    def =!=>(expectedRendering: String) = {
      val Array(name, value) = line.split(": ", 2)
      val HttpHeader.ParsingResult.Ok(header, Nil) = HttpHeader.parse(name, value)
      header.unsafeToString shouldEqual header.renderedTo(expectedRendering).rendering("")
    }
  }
  sealed trait TestExample extends (String => Unit)
  implicit class TestHeader(val header: HttpHeader) extends TestExample { outer =>
    def apply(line: String) = {
      val Array(name, value) = line.split(": ", 2)
      val parseResult = HttpHeader.parse(name, value, settings)
      parseResult should renderFromHeaderTo(this, line)
      val HttpHeader.ParsingResult.Ok(parsedHeader, Nil) = parseResult
      try parsedHeader should equal(header)
      catch {
        case e: TestFailedException if parsedHeader.toString == header.unsafeToString =>
          def className[T](t: T): String = scala.reflect.NameTransformer.decode(t.getClass.getName)
          throw new AssertionError(
            s"Test equals failed with equal toString. parsedHeader class was ${className(parsedHeader)}, " +
            s"header class was ${className(header)}", e)
      }
    }
    def rendering(line: String): String = line
    def settings: HeaderParser.Settings = HeaderParser.DefaultSettings
    def renderedTo(expectedRendering: String): TestHeader =
      new TestHeader(header) {
        override def rendering(line: String): String =
          header match {
            case x: ModeledHeader => x.name + ": " + expectedRendering
            case _                => expectedRendering
          }

        override def settings: Settings = outer.settings
      }
    def withCookieParsingMode(mode: CookieParsingMode): TestHeader =
      withParserSettings(Settings(settings.uriParsingMode, mode))

    def withParserSettings(newSettings: HeaderParser.Settings): TestHeader =
      new TestHeader(header) {
        override def rendering(line: String): String = outer.rendering(line)
        override def settings = newSettings
      }
  }
  implicit class TestError(expectedError: ErrorInfo) extends TestExample {
    def apply(line: String) = {
      val Array(name, value) = line.split(": ", 2)
      val HttpHeader.ParsingResult.Ok(_, error :: Nil) = HttpHeader.parse(name, value)
      error shouldEqual expectedError
    }
  }

  def renderFromHeaderTo(header: TestHeader, line: String): Matcher[HttpHeader.ParsingResult] =
    Matcher {
      case HttpHeader.ParsingResult.Ok(h, Nil) =>
        MatchResult(
          h.unsafeToString === header.rendering(line),
          s"doesn't render to '${header.rendering(line)}' but '${h.unsafeToString}'", "XXX")
      case result =>
        val info = result.errors.head
        fail(s"Input `${header.header}` failed to parse:\n${info.summary}\n${info.detail}")
    }

  def remoteAddress(ip: String, port: Option[Int] = None) = RemoteAddress(InetAddress.getByName(ip), port)
}
