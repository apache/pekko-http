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

package org.apache.pekko.http.impl.model.parser

import java.time.{ Instant, LocalDateTime, YearMonth, ZoneOffset }

import scala.collection.immutable.TreeMap

import org.parboiled2._
import org.parboiled2.support.hlist._

import org.apache.pekko
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers._

private[parser] trait CommonRules extends StringBuilding { this: Parser =>
  import CommonRules._
  protected def hasCapturedFieldWhitespace: Boolean
  protected def appendQuotedFieldChar(allowTabs: Boolean): Rule0
  protected def maxCommentParsingDepth: Int
  protected def markTimeDependentDate(): Unit = ()
  protected def rfc850Now: Instant = Instant.now()

  import CharacterClasses._

  // ******************************************************************************************
  // ABNF core rules: https://www.rfc-editor.org/rfc/rfc5234.html#appendix-B.1
  // ******************************************************************************************
  def CRLF = rule { CR ~ LF }

  def OCTET = rule { ANY }

  // ******************************************************************************************
  // Whitespace: https://www.rfc-editor.org/rfc/rfc9110.html#section-5.6.3
  // See https://www.rfc-editor.org/rfc/rfc9112.html#section-5.2 for obsolete HTTP/1 line folding.
  // ******************************************************************************************

  def OWS = rule { zeroOrMore(optional(CRLF) ~ oneOrMore(WSP)) } // extended with `obs-fold`

  def RWS = rule { oneOrMore(optional(CRLF) ~ oneOrMore(WSP)) } // extended with `obs-fold`

  // ******************************************************************************************
  // RFC 9110 sections 5.6.2, 5.6.4, and 5.6.5: tokens, quoted strings, and comments.
  // https://www.rfc-editor.org/rfc/rfc9110.html#section-5.6.2
  // ******************************************************************************************
  def word = rule { token | `quoted-string` }

  def token: Rule1[String] = rule { capture(token0) ~ OWS }

  def `quoted-string`: Rule1[String] = rule {
    DQUOTE ~ clearSB() ~ `quoted-string-content` ~ push(sb.toString) ~ DQUOTE ~ OWS
  }

  private def `quoted-string-content`: Rule0 =
    if (hasCapturedFieldWhitespace) {
      rule {
        zeroOrMore(
          qdtext ~ appendQuotedFieldChar(true) | '\\' ~ (`quotable-base` | `obs-text`) ~ appendQuotedFieldChar(true))
      }
    } else rule { zeroOrMore(qdtext ~ appendSB() | `quoted-pair`) }

  def qdtext = rule { `qdtext-base` | `obs-text` }

  def `obs-text` = rule { "\u0080" - "\uFFFE" }

  def `quoted-pair` = rule { '\\' ~ (`quotable-base` | `obs-text`) ~ appendSB() }

  // builds a string via the StringBuilding StringBuilder
  def comment(maxNesting: Int = maxCommentParsingDepth): Rule0 = rule {
    ws('(') ~ clearSB() ~ zeroOrMore(ctext | `quoted-cpair` | `nested-comment`(maxNesting)) ~ ws(')')
  }

  def `nested-comment`(maxNesting: Int) =
    if (maxNesting == 0)
      throw new ParsingException(ErrorInfo("Illegal header value", "Header comment nested too deeply"))
    else {
      var saved: String = null
      rule {
        &('(') ~ run { saved = sb.toString } ~
        (comment(maxNesting - 1) ~ prependSB(saved + " (") ~ appendSB(
          ')') | setSB(saved) ~ test(false))
      }
    }

  def ctext = rule { (`ctext-base` | `obs-text`) ~ appendSB() }

  def `quoted-cpair` = `quoted-pair`

  // ******************************************************************************************
  // https://www.rfc-editor.org/rfc/rfc9111.html#section-5.3
  // ******************************************************************************************

  // Do not extend freshness when DateTime cannot represent the leap second (RFC 9111 §4.2).
  def `expires-date`: Rule1[DateTime] = rule {
    (parseHttpDate(PreviousSecond) | zeroOrMore(ANY) ~ push(DateTime.MinValue)) ~ OWS
  }

  // ******************************************************************************************
  // https://www.rfc-editor.org/rfc/rfc9110.html#section-5.6.7
  // but more lenient where we have already seen differing implementations in the field
  // ******************************************************************************************

  def `HTTP-date`: Rule1[DateTime] = rule { parseHttpDate(RejectLeapSecond) }

  def dateHeaderValue: Rule1[DateTime] = rule { parseHttpDate(PreviousSecond) }

  // RFC 9110 §5.6.7 includes leap seconds in HTTP-date. For the absolute Retry-After deadline,
  // round up to preserve the minimum wait requested by a redirect (§10.2.3). This is a DateTime
  // representation choice, not a rounding rule in the RFC.
  def retryAfterDateValue: Rule1[DateTime] = rule { parseHttpDate(NextSecond) }

  private def parseHttpDate(leapSecondPolicy: LeapSecondPolicy): Rule1[DateTime] = rule {
    (`rfc850-date`(leapSecondPolicy) | `IMF-fixdate`(leapSecondPolicy) | parseAsctimeDate(leapSecondPolicy)) ~ OWS
  }

  // `0` is not an HTTP-date. Only Expires gives it a meaning: already expired (RFC 9111 §5.3), which `expires-date`
  // covers with its fallback. A conditional date that is not an HTTP-date has to be ignored (RFC 9110 §13.1.3 and
  // §13.1.4), so the shared rules must not model it. If-Range keeps its existing result: a validator that cannot match.
  def zeroAsMinDate: Rule1[DateTime] = rule { '0' ~ push(DateTime.MinValue) }

  // `cookie-IMF-fixdate` below is a copy of this rule for cookie Expires dates: keep the two in sync when
  // the date shape changes.
  private def `IMF-fixdate`(leapSecondPolicy: LeapSecondPolicy): Rule1[DateTime] = rule {
    (`day-name-l` | `day-name`) ~ ", " ~ (date1 | date2) ~ ' ' ~ `time-of-day` ~ ' ' ~ `GMT-or-UTC` ~> {
      (wkday, day, month, year, hour, min, sec) =>
        createDateTime(year, month, day, hour, min, sec, wkday, leapSecondPolicy)
    }
  }

  // RFC 9111 §4.2: all date formats are specified to be case-sensitive, but a recipient should match the field
  // value case-insensitively. That covers the names of days and months and the time zone.
  // `ignoreCase` alone also takes U+0130 and U+212A for `i` and `k`: only ASCII letters make up a name.
  private def dateName(lowerCaseName: String): Rule0 = rule {
    ignoreCase(lowerCaseName) ~ test(matchedIsAscii(lowerCaseName.length))
  }

  private def `GMT-or-UTC`: Rule0 = rule { dateName("gmt") | dateName("utc") }

  def `day-name` = rule(
    dateName("sun") ~ push(0) | dateName("mon") ~ push(1) | dateName("tue") ~ push(2) | dateName("wed") ~ push(3) |
    dateName("thu") ~ push(4) | dateName("fri") ~ push(5) | dateName("sat") ~ push(6))

  def date1 = rule { day ~ `date-sep` ~ month ~ `date-sep` ~ year }

  def day = rule { digit2 | digit }

  def month = rule(
    dateName("jan") ~ push(1) | dateName("feb") ~ push(2) | dateName("mar") ~ push(3) | dateName("apr") ~ push(4) |
    dateName("may") ~ push(5) | dateName("jun") ~ push(6) | dateName("jul") ~ push(7) | dateName("aug") ~ push(8) |
    dateName("sep") ~ push(9) | dateName("oct") ~ push(10) | dateName("nov") ~ push(11) | dateName("dec") ~ push(12))

  def year = rule { digit4 | digit2 ~> (y => if (y <= 69) y + 2000 else y + 1900) }

  def `time-of-day` = rule { hour ~ ':' ~ minute ~ ':' ~ second }
  def hour = rule { digit2 }
  def minute = rule { digit2 }
  def second = rule { digit2 }

  private def `rfc850-date`(leapSecondPolicy: LeapSecondPolicy): Rule1[DateTime] = rule {
    `day-name-l` ~ ", " ~ digit2 ~ '-' ~ month ~ '-' ~ digit2 ~ ' ' ~ `time-of-day` ~ ' ' ~ dateName("gmt") ~> {
      (wkday: Int, day: Int, month: Int, twoDigitYear: Int, hour: Int, min: Int, sec: Int) =>
        markTimeDependentDate()
        val cutoff = LocalDateTime.ofInstant(rfc850Now, ZoneOffset.UTC).plusYears(50)
        val recentYear = cutoff.getYear - Math.floorMod(cutoff.getYear - twoDigitYear, 100)
        // Compare the month/day/hour/minute/second without constructing a date in the wrong century first.
        def withinYear(m: Int, d: Int, h: Int, mm: Int, ss: Int): Int = ((((m * 32) + d) * 24 + h) * 60 + mm) * 60 + ss
        val beyondCutoff = recentYear == cutoff.getYear &&
          withinYear(month, day, hour, min, sec) > withinYear(
            cutoff.getMonthValue, cutoff.getDayOfMonth, cutoff.getHour, cutoff.getMinute, cutoff.getSecond)
        val year = if (beyondCutoff) recentYear - 100 else recentYear
        createDateTime(year, month, day, hour, min, sec, wkday, leapSecondPolicy)
    }
  }

  // per #17714, parse two digit year to https://tools.ietf.org/html/rfc6265#section-5.1.1
  def date2 = rule { day ~ '-' ~ month ~ '-' ~ (digit2 ~> (y => if (y <= 69) y + 2000 else y + 1900)) }

  def `day-name-l` = rule(
    dateName("sunday") ~ push(0) | dateName("monday") ~ push(1) | dateName("tuesday") ~ push(2) |
    dateName("wednesday") ~ push(3) | dateName("thursday") ~ push(4) | dateName("friday") ~ push(5) |
    dateName("saturday") ~ push(6))

  private def parseAsctimeDate(leapSecondPolicy: LeapSecondPolicy): Rule1[DateTime] = rule {
    // HttpHeader.parse normalizes the space padding before a one-digit asctime day.
    `day-name` ~ ' ' ~ (date3 | month ~ ' ' ~ digit) ~ ' ' ~ `time-of-day` ~ ' ' ~ year ~> {
      (wkday, month, day, hour, min, sec, year) =>
        createDateTime(year, month, day, hour, min, sec, wkday, leapSecondPolicy)
    }
  }

  def date3 = rule { month ~ ' ' ~ (digit2 | ' ' ~ digit) }

  // ******************************************************************************************
  // https://www.rfc-editor.org/rfc/rfc9110.html#section-12.4.2
  // ******************************************************************************************

  def weight = rule { ws(';') ~ anyOf("qQ") ~ OWS ~ ws('=') ~ qvalue } // also allow whitespace around '='

  def qvalue = rule { // a bit more lenient than the spec
    capture('0' ~ optional('.' ~ zeroOrMore(DIGIT))
      | '.' ~ oneOrMore(DIGIT)
      | '1' ~ optional('.' ~ zeroOrMore('0'))) ~> (_.toFloat) ~ OWS
  }

  // ******************************************************************************************
  // https://www.rfc-editor.org/rfc/rfc9110.html#section-8.3.1
  // ******************************************************************************************

  // RFC 9110 sections 5.6.6 and 8.3.1: parameter slots may be empty. Shared by `Content-Type` and the `type`
  // parameter of `Link`.
  def `media-type`: RuleN[String :: String :: Seq[(String, String)] :: HNil] = rule {
    `type` ~ '/' ~ subtype ~ zeroOrMore(oneOrMore(ws(';')) ~ parameter) ~ zeroOrMore(ws(';'))
  }

  def `type` = rule { token }

  def subtype = rule { token }

  def parameter = rule { attribute ~ ws('=') ~ value ~> ((_, _)) }

  def attribute = rule { token }

  def value = rule { word }

  // ******************************************************************************************
  // http://tools.ietf.org/html/rfc4647#section-2.1
  // ******************************************************************************************
  def language = rule {
    `primary-tag` ~ zeroOrMore('-' ~ `sub-tag`) ~> (Language(_, _))
  }

  def `primary-tag` = rule { capture(oneOrMore(ALPHA)) ~ OWS }

  def `sub-tag` = rule { capture(oneOrMore(ALPHANUM)) ~ OWS }

  // ******************************************************************************************
  // http://tools.ietf.org/html/rfc4647#section-2.1
  // ******************************************************************************************

  def `auth-scheme` = rule { token }

  def `auth-param` = rule { token ~ ws('=') ~ word }

  def `token68` = rule { capture(oneOrMore(`token68-start`) ~ zeroOrMore('=')) ~ OWS }

  def challenge = rule {
    `challenge-or-credentials` ~> { (scheme, tokenAndParams) =>
      tokenAndParams match {
        case ("", Nil)    => HttpChallenge(scheme, None)
        case (token, Nil) => HttpChallenge(scheme, None, Map("" -> token))
        case (_, params)  => {
          val (realms, otherParams) = params.partition(_._1.equalsIgnoreCase("realm"))
          HttpChallenge(scheme, realms.headOption.map(_._2), TreeMap(otherParams: _*))
        }
      }
    }
  }

  def `challenge-or-credentials`: Rule2[String, (String, Seq[(String, String)])] = rule {
    `auth-scheme` ~ (
      oneOrMore(`auth-param` ~> (_ -> _)).separatedBy(listSep) ~> (x => ("", x))
      | `token68`                                              ~> (x => (x, Nil))
      | push(("", Nil)))
  }

  // ******************************************************************************************
  // https://www.rfc-editor.org/rfc/rfc9111.html#section-1.2.2
  // ******************************************************************************************

  def `delta-seconds` = rule { longNumberCappedAtIntMaxValue }

  // ******************************************************************************************
  // https://www.rfc-editor.org/rfc/rfc9110.html#section-8.8.3
  // ******************************************************************************************

  def `entity-tag` = rule {
    ("W/" ~ push(true) | push(false)) ~ `opaque-tag` ~> ((weak, tag) => EntityTag(tag, weak))
  }

  def `opaque-tag` = rule { '"' ~ capture(zeroOrMore(`etagc-base` | `obs-text`)) ~ '"' }

  // ******************************************************************************************
  // RFC 9110 sections 11.2 through 11.4: authentication parameters, challenges, and credentials.
  // https://www.rfc-editor.org/rfc/rfc9110.html#section-11.2
  // ******************************************************************************************
  def credentials = rule {
    `basic-credential-def` | `oauth2-bearer-token` | `generic-credentials`
  }

  // RFC 9110 section 11.4: the scheme is a whole token and whitespace separates it from the credentials, so a
  // longer scheme name that only starts with `Basic` or `Bearer` is left to `generic-credentials`.
  def `basic-credential-def` = rule {
    ignoreCase("basic") ~ RWS ~ `basic-cookie` ~> (BasicHttpCredentials(_))
  }

  def `basic-cookie` = rule { `token68` }

  // http://tools.ietf.org/html/rfc6750#section-2.1
  def `oauth2-bearer-token` = rule {
    ignoreCase("bearer") ~ RWS ~ `token68` ~> (OAuth2BearerToken(_))
  }

  def `generic-credentials` = rule {
    `challenge-or-credentials` ~>
    ((scheme, tokenAndParams) => {
      val (token, params) = tokenAndParams
      GenericHttpCredentials(scheme, token, TreeMap(params: _*))
    })
  }

  /**
   * Either `Some(cookiePair)` if the cookie pair is parsable using the giving cookie parsing mode
   * or None, otherwise.
   */
  def `optional-cookie-pair`: Rule1[Option[HttpCookiePair]] = rule {
    (`cookie-pair` ~ &(`cookie-separator`) ~> (Some(_: HttpCookiePair))) |
    // fallback that parses and discards everything until the next semicolon
    (zeroOrMore(!`cookie-separator` ~ ANY) ~ &(`cookie-separator`) ~ push(None))
  }

  def `cookie-pair`: Rule1[HttpCookiePair] = rule {
    `cookie-name` ~ ws('=') ~ this.`cookie-value` ~> (this.createCookiePair _)
  }

  def `cookie-name` = rule { token }

  // abstract methods need to be implemented depending on actual cookie parsing mode
  def `cookie-value`: Rule1[String]
  def createCookiePair(name: String, value: String): HttpCookiePair

  // ******************************************************************************************
  // https://tools.ietf.org/html/rfc6265#section-4.1.1
  // ******************************************************************************************
  def `cookie-value-rfc-6265` = rule {
    ('"' ~ capture(zeroOrMore(`cookie-octet-rfc-6265`)) ~ '"' | capture(zeroOrMore(`cookie-octet-rfc-6265`))) ~ OWS
  }

  def `cookie-value-raw` = rule {
    capture(zeroOrMore(`cookie-octet-raw`)) ~ OWS
  }

  def `cookie-av` = rule {
    `expires-av` | `max-age-av` | `domain-av` | `path-av` | `same-site-av` | `secure-av` | `httponly-av` |
    `partitioned-av` | `extension-av`
  }

  def `expires-av` = rule {
    ignoreCase("expires=") ~ OWS ~ `cookie-expires-date` ~> { (c: HttpCookie, dt: DateTime) => c.withExpires(dt) }
  }

  // Cookie receivers accept one or two digits per time component and interpret dates as UTC (RFC 6265, section 5.1.1).
  // Keep this separate from HTTP-date. A value that is one of the date shapes up to the end of the attribute keeps
  // the validation of that shape, including the day name: each shape rule tests for the end of the attribute before
  // it validates. The cookie shapes include the HTTP-date shapes that were tried here before. Any other value goes
  // through the cookie-date token algorithm of that section. A cookie without a date in the value, such as `0`,
  // counts as expired, as before. The value ends at the `;` of the next attribute, which is not part of it.
  def `cookie-expires-date`: Rule1[DateTime] = rule {
    (`cookie-IMF-fixdate` | `cookie-asctime-date` | cookieImfDate(true) | cookieAsctimeDate(true) |
    capture(zeroOrMore(noneOf(";"))) ~> ((value: String) => cookieDateFromTokens(value))) ~ OWS
  }

  def `cookie-time-of-day` = rule { (digit2 | digit) ~ ':' ~ (digit2 | digit) ~ ':' ~ (digit2 | digit) }

  // Accept complete English names as well as abbreviations in cookie month tokens (RFC 6265, section 5.1.1).
  // This is a compatibility extension of the supported date shapes, not the full cookie-date token algorithm.
  private def `cookie-month`: Rule1[Int] = rule {
    ignoreCase("jan") ~ optional(ignoreCase("uary")) ~ push(1) |
    ignoreCase("feb") ~ optional(ignoreCase("ruary")) ~ push(2) |
    ignoreCase("mar") ~ optional(ignoreCase("ch")) ~ push(3) |
    ignoreCase("apr") ~ optional(ignoreCase("il")) ~ push(4) |
    ignoreCase("may") ~ push(5) |
    ignoreCase("jun") ~ optional(ignoreCase("e")) ~ push(6) |
    ignoreCase("jul") ~ optional(ignoreCase("y")) ~ push(7) |
    ignoreCase("aug") ~ optional(ignoreCase("ust")) ~ push(8) |
    ignoreCase("sep") ~ optional(ignoreCase("tember")) ~ push(9) |
    ignoreCase("oct") ~ optional(ignoreCase("ober")) ~ push(10) |
    ignoreCase("nov") ~ optional(ignoreCase("ember")) ~ push(11) |
    ignoreCase("dec") ~ optional(ignoreCase("ember")) ~ push(12)
  }

  // RFC 6265 §5.1.1 identifies the month by the first three letters. Try an additional
  // non-delimiter suffix only after existing date forms fail so their error handling stays intact.
  private def cookieMonthSuffix(extended: Boolean): Rule0 =
    if (extended) rule { oneOrMore(ALPHANUM | ':' | `obs-text`) } else rule { MATCH }

  // Check that the date shape is complete, up to the end of the attribute, before running calendar and weekday
  // validation. Once recognized, a shape reports validation errors. Otherwise the token algorithm reads the value.
  private def cookieExpiryBoundary: Rule0 = rule { &(OWS ~ (anyOf(";") | EOI)) }

  // Keep cookie-date1/2/3 in sync with date1/2/3 above, including the two-digit year mapping.
  // Only the month rule differs.
  private def `cookie-date1`(extended: Boolean) = rule {
    day ~ `date-sep` ~ `cookie-month` ~ cookieMonthSuffix(extended) ~ `date-sep` ~ year
  }

  private def `cookie-date2`(extended: Boolean) = rule {
    day ~ '-' ~ `cookie-month` ~ cookieMonthSuffix(extended) ~ '-' ~
    (digit2 ~> (y => if (y <= 69) y + 2000 else y + 1900))
  }

  private def `cookie-date3`(extended: Boolean) =
    rule { `cookie-month` ~ cookieMonthSuffix(extended) ~ ' ' ~ (digit2 | ' ' ~ digit) }

  // Copy of `IMF-fixdate` with cookie-specific month names, time width and the `-0000` zone.
  def `cookie-IMF-fixdate`: Rule1[DateTime] = cookieImfDate(false)

  private def cookieImfDate(extended: Boolean) = rule {
    (`day-name-l` | `day-name`) ~ ", " ~
    (`cookie-date1`(extended) | `cookie-date2`(extended)) ~ ' ' ~ `cookie-time-of-day` ~ ' ' ~
    (`GMT-or-UTC` | "-0000") ~ cookieExpiryBoundary ~> {
      (wkday, day, month, year, hour, min, sec) => createDateTime(year, month, day, hour, min, sec, wkday)
    }
  }

  // Like `parseAsctimeDate`, but with cookie-specific month names, time width and an optional ` -0000` zone.
  def `cookie-asctime-date`: Rule1[DateTime] = cookieAsctimeDate(false)

  private def cookieAsctimeDate(extended: Boolean) = rule {
    `day-name` ~ ' ' ~ `cookie-date3`(extended) ~ ' ' ~ `cookie-time-of-day` ~ ' ' ~ year ~
    optional(" -0000") ~ cookieExpiryBoundary ~> {
      (wkday, month, day, hour, min, sec, year) => createDateTime(year, month, day, hour, min, sec, wkday)
    }
  }

  // RFC 6265 §5.2.2: the value is an optional `-` followed by digits. Zero or less means that the cookie has already
  // expired. Any other value is not an error: the attribute is ignored and the other attributes still count.
  def `max-age-av` = rule {
    ignoreCase("max-age=") ~ OWS ~
    (`cookie-max-age` ~ &(anyOf(";") | EOI) ~> { (c: HttpCookie, seconds: Long) => c.withMaxAge(seconds) }
    | zeroOrMore(`av-octet`) ~ OWS          ~> { (c: HttpCookie) => c })
  }

  // Like the positive values, the negative ones are capped: their magnitude makes no difference.
  private def `cookie-max-age`: Rule1[Long] = rule {
    longNumberCappedAtIntMaxValue | '-' ~ longNumberCappedAtIntMaxValue ~> ((seconds: Long) => -seconds)
  }

  // An empty value counts as no attribute, and the last attribute counts, as for SameSite below and in browsers.
  def `domain-av` = rule {
    ignoreCase("domain=") ~ OWS ~
    (`domain-value`       ~> { (c: HttpCookie, domainName: String) => c.withDomain(domainName) }
    | &(anyOf(";") | EOI) ~> { (c: HttpCookie) => c.copy(domain = None) })
  }

  // https://tools.ietf.org/html/rfc1034#section-3.5 relaxed by https://tools.ietf.org/html/rfc1123#section-2
  // to also allow digits at the start of a label
  def `domain-value` = rule {
    optional('.') ~ capture(oneOrMore(oneOrMore(oneOrMore(ALPHANUM)).separatedBy('-')).separatedBy('.')) ~ OWS
  }

  def `path-av` = rule {
    ignoreCase("path=") ~ OWS ~ `path-value` ~> { (c: HttpCookie, pathValue: String) => c.withPath(pathValue) }
  }

  // http://www.rfc-editor.org/errata_search.php?rfc=6265
  def `path-value` = rule {
    capture(zeroOrMore(`av-octet`)) ~ OWS
  }

  // RFC 6265bis §5.6.7: an unknown value counts as "Default", which is the same as no attribute.
  def `same-site-av` = rule {
    ignoreCase("samesite=") ~ OWS ~ `same-site-value` ~> { (c: HttpCookie, sameSiteValue: String) =>
      c.withSameSite(sameSite = SameSite(sameSiteValue.trim))
    }
  }

  def `same-site-value` = rule {
    capture(zeroOrMore(`av-octet`)) ~ OWS
  }

  def `secure-av` = rule {
    ignoreCase("secure") ~ flagAttributeEnd ~> { (cookie: HttpCookie) => cookie.withSecure(true) }
  }

  def `httponly-av` = rule {
    ignoreCase("httponly") ~ flagAttributeEnd ~> { (cookie: HttpCookie) => cookie.withHttpOnly(true) }
  }

  // RFC 6265 §5.2.5 and §5.2.6: the flag is set when the whole attribute name matches, whatever the value is.
  // A longer name that only starts with the name of a flag is left to `extension-av`.
  private def flagAttributeEnd: Rule0 = rule {
    OWS ~ optional('=' ~ zeroOrMore(`av-octet`)) ~ &(anyOf(";") | EOI)
  }

  def `partitioned-av` = rule {
    ignoreCase("partitioned") ~ OWS ~ &(anyOf(";") | EOI) ~> { (cookie: HttpCookie) => cookie.withPartitioned(true) }
  }

  // http://www.rfc-editor.org/errata_search.php?rfc=6265
  def `extension-av` = rule {
    !(ignoreCase("expires=")
    | ignoreCase("max-age=")
    | ignoreCase("domain=")
    | ignoreCase("path=")
    | ignoreCase("samesite=")) ~
    capture(zeroOrMore(`av-octet`)) ~ OWS ~> { (c: HttpCookie, s: String) => c.withExtension(s) }
  }

  // ******************************************************************************************
  // http://tools.ietf.org/html/rfc6454#section-7.1
  // ******************************************************************************************
  def `origin-list-or-null` = rule {
    "null" ~ OWS ~ push(Seq.empty[HttpOrigin]) | `origin-list`
  }

  def `origin-list` = rule {
    oneOrMore(capture(oneOrMore(VCHAR)) ~> (HttpOrigin(_))).separatedBy(SP) ~ OWS // offload to URL parser
  }

  // ******************************************************************************************
  // Byte ranges: https://www.rfc-editor.org/rfc/rfc9110.html#section-14.1.2
  // Content-Range: https://www.rfc-editor.org/rfc/rfc9110.html#section-14.4
  // ******************************************************************************************

  def `byte-content-range` = rule { `bytes-unit` ~ (`byte-range-resp` | `unsatisfied-range`) }

  def `byte-range` = rule {
    `first-byte-pos` ~ ws('-') ~ `last-byte-pos`
  }

  def `byte-range-resp` = rule {
    `byte-range` ~ ws('/') ~ (`complete-length` ~> (Some(_)) | ws('*') ~ push(None)) ~> (ContentRange(_, _, _))
  }

  def `byte-range-set` = rule {
    listStart ~ oneOrMore(`byte-range-spec` | `suffix-byte-range-spec`).separatedBy(listSep) ~ listEnd
  }

  def `byte-range-spec` = rule {
    `first-byte-pos` ~ ws('-') ~ (`last-byte-pos` ~> (ByteRange(_: Long, _)) | run(ByteRange.fromOffset(_)))
  }

  def `byte-ranges-specifier` = rule { `bytes-unit` ~ ws('=') ~ `byte-range-set` }

  // Preserve the existing lowercase path; new case variants must match a whole unit name.
  def `bytes-unit` = rule { ("bytes" | ignoreCase("bytes") ~ !tchar) ~ OWS ~ push(RangeUnits.Bytes) }

  def `complete-length` = rule { longNumberCapped }

  def `first-byte-pos` = rule { longNumberCapped }

  def `last-byte-pos` = rule { longNumberCapped }

  def `other-content-range` = rule { `other-range-unit` ~ `other-range-resp` }

  def `other-range-resp` = rule { capture(zeroOrMore(ANY)) ~> (ContentRange.Other(_)) }

  def `other-range-set` = rule { oneOrMore(VCHAR) ~ OWS }

  def `other-range-unit` = rule { token ~> (RangeUnits.Other(_)) }

  def `other-ranges-specifier` = rule { `other-range-unit` ~ ws('=') ~ `other-range-set` }

  // Accept-Ranges also accepts extension units, so a built-in name must match the whole token.
  def `range-unit` = rule { `bytes-unit` ~ !tchar | `other-range-unit` }

  def `suffix-byte-range-spec` = rule { '-' ~ `suffix-length` ~> (ByteRange.suffix(_)) }

  def `suffix-length` = rule { longNumberCapped }

  def `unsatisfied-range` = rule { '*' ~ '/' ~ `complete-length` ~> (ContentRange.Unsatisfiable(_)) }

  // ******************************************************************************************
  // https://www.rfc-editor.org/rfc/rfc9110.html#section-10.1.5
  // ******************************************************************************************

  def product = rule { token ~ (ws('/') ~ `product-version` | push("")) }

  def `product-version` = rule { token }

  def `product-or-comment` = rule(
    product ~ comment() ~> (ProductVersion(_, _, sb.toString))
    | product           ~> (ProductVersion(_, _))
    | comment() ~ push(ProductVersion("", "", sb.toString)))

  def products = rule {
    `product-or-comment` ~ zeroOrMore(`product-or-comment`) ~> (_ +: _)
  }

  // ******************************************************************************************
  // HTTP/1 transfer codings: https://www.rfc-editor.org/rfc/rfc9112.html#section-7
  // TE also recognizes the separate trailers token: https://www.rfc-editor.org/rfc/rfc9110.html#section-10.1.4
  // ******************************************************************************************

  def `transfer-coding` = rule(
    ignoreCase("chunked") ~ knownTransferCodingEnd ~ push(TransferEncodings.chunked)
    | ignoreCase("gzip") ~ knownTransferCodingEnd ~ push(TransferEncodings.gzip)
    | ignoreCase("deflate") ~ knownTransferCodingEnd ~ push(TransferEncodings.deflate)
    | ignoreCase("compress") ~ knownTransferCodingEnd ~ push(TransferEncodings.compress)
    | ignoreCase("trailers") ~ knownTransferCodingEnd ~ push(TransferEncodings.trailers)
    | `transfer-extension`)

  // A known name is the predefined coding only when it is the whole coding. A longer token (`gzipx`) and a known
  // name with parameters (`gzip;x=1`) are left to `transfer-extension`.
  private def knownTransferCodingEnd: Rule0 = rule { !tchar ~ OWS ~ !';' }

  def `transfer-extension` = rule {
    token ~ zeroOrMore(ws(';') ~ `transfer-parameter`) ~> (p => TreeMap(p: _*)) ~> (TransferEncodings.Extension(_, _))
  }

  def `transfer-parameter` = rule { token ~ ws('=') ~ word ~> (_ -> _) }

  // ******************************************************************************************
  //                                    helpers
  // ******************************************************************************************
  def token0 = rule { oneOrMore(tchar) }

  // RFC 9110 section 5.6.1 allows optional whitespace on both sides of the separator, and a recipient must accept
  // and ignore empty list elements: `listSep` therefore also takes up empty interior elements, `listStart` leading
  // and `listEnd` trailing ones. Empty elements do not count towards the elements a `1#element` list requires.
  def listSep = rule { OWS ~ oneOrMore(',' ~ OWS) }
  def listStart = rule { zeroOrMore(ws(',')) }
  def listEnd = rule { zeroOrMore(OWS ~ ',') ~ OWS }

  def digit = rule { DIGIT ~ push(digitInt(lastChar)) }

  def digit2 = rule { DIGIT ~ DIGIT ~ push(digitInt(charAt(-2)) * 10 + digitInt(lastChar)) }

  def digit4 = rule {
    DIGIT ~ DIGIT ~ DIGIT ~ DIGIT ~ push(
      digitInt(charAt(-4)) * 1000 + digitInt(charAt(-3)) * 100 + digitInt(charAt(-2)) * 10 + digitInt(lastChar))
  }

  def ws(c: Char) = rule { c ~ OWS }
  def ws(s: String) = rule { s ~ OWS }

  // RFC 9111 §1.2.2: leading zeros do not count toward the magnitude of a delta-seconds value.
  // Skip them without copying, but leave one digit for the bounded capture when the value is zero.
  def longNumberCappedAtIntMaxValue = rule {
    zeroOrMore('0' ~ &(DIGIT)) ~
    capture((1 to 11).times(DIGIT)) ~> (s => math.min(s.toLong, Int.MaxValue)) ~ zeroOrMore(DIGIT) ~ OWS
  }

  // parses a potentially long series of digits and extracts its Long value capping at 999,999,999,999,999,999 in case of overflows
  // Leading zeros do not count toward the 18 digits: skip them without copying, but leave one digit for a zero value.
  def longNumberCapped = rule(
    zeroOrMore('0' ~ &(DIGIT)) ~
    (capture((1 to 18).times(DIGIT)) ~ !DIGIT ~> (_.toLong)
    | oneOrMore(DIGIT) ~ push(999999999999999999L)) ~ OWS)

  private def digitInt(c: Char): Int = c - '0'

  private def createDateTime(
      year: Int,
      month: Int,
      day: Int,
      hour: Int,
      min: Int,
      sec: Int,
      wkday: Int,
      leapSecondPolicy: LeapSecondPolicy = RejectLeapSecond): DateTime = {
    val isLeapSecond = sec == 60 && leapSecondPolicy != RejectLeapSecond && hour == 23 && min == 59 &&
      year >= 1972 && day == YearMonth.of(year, month).lengthOfMonth
    // Validate the weekday on the original calendar date, before possibly advancing into the next day.
    val dt = DateTime(year, month, day, hour, min, if (isLeapSecond) 59 else sec)
    if (dt.weekday != wkday)
      throw ParsingException(s"Illegal weekday in date $dt: is '${DateTime.weekday(wkday)}' but " +
        s"should be '${DateTime.weekday(dt.weekday)}'")
    if (isLeapSecond && leapSecondPolicy == NextSecond) {
      // The millisecond constructor has a narrower range than the calendar component constructor.
      if (month < 12) DateTime(year, month + 1, 1)
      else {
        if (year == 9999) throw ParsingException("No representable HTTP-date after the leap second")
        DateTime(year + 1, 1, 1)
      }
    } else dt
  }

  // Whether the `length` characters before the cursor are all ASCII, e.g. after an `ignoreCase` match.
  protected def matchedIsAscii(length: Int): Boolean = {
    var offset = -length
    while (offset < 0) {
      if (charAt(offset) >= 0x80) return false
      offset += 1
    }
    true
  }

  def httpMethodDef = rule {
    token ~> { s =>
      HttpMethods.getForKey(s) match {
        case Some(m) => m
        case None    => HttpMethod.custom(s)
      }
    }
  }

  def newUriParser(input: ParserInput): UriParser
  def uriReference: Rule1[Uri] = rule { runSubParser(this.newUriParser(_).`URI-reference-pushed`) }
}

private[parser] object CommonRules {
  private sealed trait LeapSecondPolicy
  private case object RejectLeapSecond extends LeapSecondPolicy
  private case object PreviousSecond extends LeapSecondPolicy
  private case object NextSecond extends LeapSecondPolicy

  private val cookieMonthPrefixes =
    Array("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")

  /**
   * The cookie-date algorithm of RFC 6265 section 5.1.1. The value is split into tokens at the delimiters. The
   * first token of each kind counts: a time, a day of the month, a month and a year, in any order. All other
   * tokens are skipped, such as a day name or a time zone, and the date is taken as UTC.
   *
   * Returns `DateTime.MinValue`, which stands for an expired cookie, if the value has no such date, if the date
   * does not exist or if it is before the first year that `DateTime` can represent.
   */
  def cookieDateFromTokens(value: String): DateTime = {
    val end = value.length
    var hour = -1
    var minute = -1
    var second = -1
    var day = -1
    var month = -1
    var year = -1

    def digitCount(from: Int, tokenEnd: Int): Int = {
      var ix = from
      while (ix < tokenEnd && CharacterClasses.DIGIT(value.charAt(ix))) ix += 1
      ix - from
    }
    def number(from: Int, count: Int): Int = {
      var result = 0
      var ix = from
      while (ix < from + count) {
        result = result * 10 + (value.charAt(ix) - '0')
        ix += 1
      }
      result
    }
    // time = hms-time ( non-digit *OCTET ), with one or two digits per field
    def readTime(start: Int, tokenEnd: Int): Boolean = {
      val hourDigits = digitCount(start, tokenEnd)
      val minuteStart = start + hourDigits + 1
      val minuteDigits = digitCount(minuteStart, tokenEnd)
      val secondStart = minuteStart + minuteDigits + 1
      val secondDigits = digitCount(secondStart, tokenEnd)
      def twoAtMost(digits: Int) = digits == 1 || digits == 2
      val matches = twoAtMost(hourDigits) && twoAtMost(minuteDigits) && twoAtMost(secondDigits) &&
        value.charAt(minuteStart - 1) == ':' && value.charAt(secondStart - 1) == ':'
      if (matches) {
        hour = number(start, hourDigits)
        minute = number(minuteStart, minuteDigits)
        second = number(secondStart, secondDigits)
      }
      matches
    }
    // month = one of the twelve three-letter prefixes in any case, then anything. Only ASCII letters match.
    def readMonth(start: Int, tokenEnd: Int): Boolean = {
      def prefixed(name: String): Boolean = {
        var ix = 0
        while (ix < 3 && value.charAt(start + ix) < 0x80 && (value.charAt(start + ix) | 0x20) == name.charAt(ix))
          ix += 1
        ix == 3
      }
      var index = 0
      if (tokenEnd - start >= 3)
        while (index < 12 && month < 0) {
          if (prefixed(cookieMonthPrefixes(index))) month = index + 1
          index += 1
        }
      month > 0
    }

    var ix = 0
    while (ix < end) {
      val start = ix
      while (ix < end && !isCookieDateDelimiter(value.charAt(ix))) ix += 1
      if (ix > start) {
        // A token is tried as each kind that was not found yet, in this order.
        val digits = digitCount(start, ix)
        if (hour < 0 && readTime(start, ix)) ()
        else if (day < 0 && (digits == 1 || digits == 2)) day = number(start, digits)
        else if (month < 0 && readMonth(start, ix)) ()
        else if (year < 0 && digits >= 2 && digits <= 4) year = number(start, digits)
      } else ix += 1 // a delimiter
    }

    if (hour < 0 || day < 0 || month < 0 || year < 0) DateTime.MinValue
    else {
      val fullYear = if (year >= 70 && year <= 99) year + 1900 else if (year <= 69) year + 2000 else year
      // The algorithm takes years from 1601 on. Earlier than 1800, the cookie has expired just the same.
      if (fullYear < 1800 || hour > 23 || minute > 59 || second > 59 ||
        day < 1 || day > YearMonth.of(fullYear, month).lengthOfMonth) DateTime.MinValue
      else DateTime(fullYear, month, day, hour, minute, second)
    }
  }

  // delimiter = %x09 / %x20-2F / %x3B-40 / %x5B-60 / %x7B-7E
  private def isCookieDateDelimiter(c: Char): Boolean =
    c == 0x09 || (c >= 0x20 && c <= 0x2F) || (c >= 0x3B && c <= 0x40) || (c >= 0x5B && c <= 0x60) ||
    (c >= 0x7B && c <= 0x7E)
}
