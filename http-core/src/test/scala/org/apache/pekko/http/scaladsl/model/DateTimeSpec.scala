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

package org.apache.pekko.http.scaladsl.model

import java.time.{ YearMonth, ZoneOffset }
import java.util.TimeZone
import scala.util.Random
import org.apache.pekko
import org.scalatest.matchers.{ MatchResult, Matcher }
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class DateTimeSpec extends AnyWordSpec with Matchers {

  val GMT = TimeZone.getTimeZone("GMT")
  val specificClicks = DateTime(2011, 7, 12, 14, 8, 12).clicks
  val startClicks = DateTime(1800, 1, 1, 0, 0, 0).clicks
  val maxClickDelta = DateTime(2199, 12, 31, 23, 59, 59).clicks - startClicks
  val random = new Random()
  val httpDateTimes = LazyList.continually {
    DateTime(startClicks + math.abs(random.nextLong()) % maxClickDelta)
  }

  "DateTime calendar components" should {
    val months = for {
      year <- Seq(1900, 2000, 2023, 2024, 2100)
      month <- 1 to 12
    } yield YearMonth.of(year, month)

    "reject a day beyond the end of a short month" in {
      months.filter(_.lengthOfMonth() < 31).foreach { month =>
        withClue(s"$month: ") {
          an[IllegalArgumentException] should be thrownBy
          DateTime(month.getYear, month.getMonthValue, month.lengthOfMonth() + 1)
        }
      }
    }

    "preserve each real month end and its UTC instant" in {
      months.foreach { month =>
        val lastDay = month.atEndOfMonth()
        val date = DateTime(lastDay.getYear, lastDay.getMonthValue, lastDay.getDayOfMonth)
        val expected = lastDay.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli
        withClue(s"$month: ") {
          date.clicks shouldEqual expected
          val roundTrip = DateTime(date.clicks)
          (roundTrip.year, roundTrip.month, roundTrip.day) shouldEqual
          ((lastDay.getYear, lastDay.getMonthValue, lastDay.getDayOfMonth))
          date.weekday shouldEqual (lastDay.getDayOfWeek.getValue % 7)
        }
      }
    }
  }

  "DateTime.toRfc1123DateTimeString" should {
    "properly print a known date" in {
      DateTime(specificClicks).toRfc1123DateTimeString shouldEqual "Tue, 12 Jul 2011 14:08:12 GMT"
      DateTime(2011, 7, 12, 14, 8, 12).toRfc1123DateTimeString shouldEqual "Tue, 12 Jul 2011 14:08:12 GMT"
    }
    "behave exactly as a corresponding formatting via SimpleDateFormat" in {
      val Rfc1123Format = {
        val fmt = new java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", java.util.Locale.US)
        fmt.setTimeZone(GMT)
        fmt
      }
      def rfc1123Format(dt: DateTime) = Rfc1123Format.format(new java.util.Date(dt.clicks))
      val matchSimpleDateFormat: Matcher[DateTime] = Matcher { (dt: DateTime) =>
        MatchResult(
          dt.toRfc1123DateTimeString == rfc1123Format(dt),
          dt.toRfc1123DateTimeString + " != " + rfc1123Format(dt),
          dt.toRfc1123DateTimeString + " == " + rfc1123Format(dt))
      }
      all(httpDateTimes.take(10000)) should matchSimpleDateFormat
    }
  }

  "DateTime.toIsoDateTimeString" should {
    "properly print a known date" in {
      DateTime(specificClicks).toIsoDateTimeString shouldEqual "2011-07-12T14:08:12"
    }
  }

  "DateTime.fromIsoDateTimeString" should {
    "properly parse a legal string" in {
      DateTime.fromIsoDateTimeString("2011-07-12T14:08:12") shouldBe Some(DateTime(specificClicks))
    }
    "properly parse a legal extended string" in {
      DateTime.fromIsoDateTimeString("2011-07-12T14:08:12.123Z") shouldBe Some(DateTime(specificClicks))
    }
    "fail on an illegal string" in {
      DateTime.fromIsoDateTimeString("2011-07-12T14:08:12x") shouldBe None
      DateTime.fromIsoDateTimeString("2011-07-12T14:08_12") shouldBe None
      DateTime.fromIsoDateTimeString("201A-07-12T14:08:12") shouldBe None
      DateTime.fromIsoDateTimeString("2011-13-12T14:08:12") shouldBe None
    }
    "fail on an illegal extended string" in {
      DateTime.fromIsoDateTimeString("2011-07-12T14:08:12.") shouldBe None
      DateTime.fromIsoDateTimeString("2011-07-12T14:08:12.a") shouldBe None
      DateTime.fromIsoDateTimeString("2011-07-12T14:08:12.Z") shouldBe None
      DateTime.fromIsoDateTimeString("2011-07-12T14:08:12.1") shouldBe None
      DateTime.fromIsoDateTimeString("2011-07-12T14:08:12.12") shouldBe None
      DateTime.fromIsoDateTimeString("2011-07-12T14:08:12.123") shouldBe None
      DateTime.fromIsoDateTimeString("2011-07-12T14:08:12.1234") shouldBe None
      DateTime.fromIsoDateTimeString("2011-07-12T14:08:12.1Z") shouldBe None
      DateTime.fromIsoDateTimeString("2011-07-12T14:08:12.12Z") shouldBe None
      DateTime.fromIsoDateTimeString("2011-07-12T14:08:12.1234Z") shouldBe None
    }
  }

  "DateTime.apply(clicks)" should {
    "round down to full seconds on both sides of the epoch" in {
      val cases = Seq(
        (1001L, 1000L, "1970-01-01T00:00:01"),
        (999L, 0L, "1970-01-01T00:00:00"),
        (0L, 0L, "1970-01-01T00:00:00"),
        (-1L, -1000L, "1969-12-31T23:59:59"),
        (-999L, -1000L, "1969-12-31T23:59:59"),
        (-1000L, -1000L, "1969-12-31T23:59:59"),
        (-1001L, -2000L, "1969-12-31T23:59:58"))
      cases.foreach { case (clicks, expectedClicks, expectedString) =>
        withClue(s"$clicks: ") {
          val date = DateTime(clicks)
          date.clicks shouldEqual expectedClicks
          date.toIsoDateTimeString shouldEqual expectedString
          pekko.http.javadsl.model.DateTime.create(clicks) shouldEqual date
        }
      }
    }
    "agree with fromIsoDateTimeString for an instant before the epoch" in {
      DateTime.fromIsoDateTimeString("1969-12-31T23:59:59.999Z") shouldBe Some(DateTime(-1L))
    }
    "round down the result of plus and minus" in {
      DateTime(0L) - 1 shouldEqual DateTime(1969, 12, 31, 23, 59, 59)
      DateTime(-1000L) + 999 shouldEqual DateTime(1969, 12, 31, 23, 59, 59)
      DateTime(-1000L) + 1000 shouldEqual DateTime(1970, 1, 1)
    }
    "accept the smallest supported value and reject the one before it" in {
      DateTime(DateTime.MinValue.clicks + 1) shouldEqual DateTime.MinValue
      an[IllegalArgumentException] should be thrownBy DateTime(DateTime.MinValue.clicks - 1)
    }
  }

  "The two DateTime implementations" should {
    "allow for transparent round-trip conversions" in {
      def roundTrip(dt: DateTime) = DateTime(dt.year, dt.month, dt.day, dt.hour, dt.minute, dt.second)
      val roundTripOk: Matcher[DateTime] = Matcher { (dt: DateTime) =>
        MatchResult(
          { val rt = roundTrip(dt); dt == rt && dt.weekday == rt.weekday },
          dt.toRfc1123DateTimeString + " != " + roundTrip(dt).toRfc1123DateTimeString,
          dt.toRfc1123DateTimeString + " == " + roundTrip(dt).toRfc1123DateTimeString)
      }
      all(httpDateTimes.take(10000)) should roundTripOk
    }
    "properly represent DateTime.MinValue" in {
      DateTime.MinValue.toString shouldEqual "1800-01-01T00:00:00"
      DateTime(DateTime.MinValue.clicks).toString shouldEqual "1800-01-01T00:00:00"
    }
    "properly represent DateTime.MaxValue" in {
      DateTime.MaxValue.toString shouldEqual "2199-12-31T23:59:59"
      DateTime(DateTime.MaxValue.clicks).toString shouldEqual "2199-12-31T23:59:59"
    }
  }
}
