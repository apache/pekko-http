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

import scala.collection.immutable.TreeMap

import org.parboiled2.{ CharPredicate, Parser, Rule0, Rule1 }

import org.apache.pekko
import pekko.http.impl.util._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.model.{ MediaRange, MediaRanges, ParsingException }

private[parser] trait AcceptHeader { this: Parser with CommonRules with CommonActions =>
  import CharacterClasses._

  private val acceptQueryMediaRangeChar = tchar ++ '/'
  private val sfStringChar = CharPredicate('\u0020' to '\u0021', '\u0023' to '\u005B', '\u005D' to '\u007E')
  private val sfStringEscapedChar = CharPredicate('"', '\\')

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.1
  def accept = rule {
    listStart ~ zeroOrMore(`media-range-decl`).separatedBy(listSep) ~ listEnd ~ EOI ~> (Accept(_))
  }

  // https://www.rfc-editor.org/rfc/rfc5789.html#section-3.1
  def `accept-patch` = rule {
    listStart ~ oneOrMore(`accept-patch-media-type`).separatedBy(listSep) ~ listEnd ~ EOI ~> (`Accept-Patch`(_))
  }

  // a media type, not a media range: neither `*/*` nor `type/*`
  def `accept-patch-media-type` = rule {
    `media-type` ~> { (main: String, sub: String, params: Seq[(String, String)]) =>
      if (main == "*" || sub == "*") throw ParsingException(s"Illegal Accept-Patch media type '$main/$sub'")
      val mediaTypeParams = TreeMap(params: _*)
      getMediaType(main, sub, mediaTypeParams contains "charset", mediaTypeParams)
    }
  }

  // https://www.rfc-editor.org/rfc/rfc10008.html#section-3
  // Accept-Query uses Structured Fields syntax (RFC 9651): media types may appear
  // as tokens (application/json) or quoted strings ("application/jsonpath").
  def `accept-query` = rule {
    listStart ~ zeroOrMore(`accept-query-media-range-decl`).separatedBy(listSep) ~ listEnd ~ EOI ~> (`Accept-Query`(_))
  }

  def `accept-query-media-range-decl` = rule {
    `accept-query-media-range-def` ~ zeroOrMore(`accept-query-param`) ~> {
      (mediaRange: (String, String), params: Seq[(String, String)]) =>
        val (main, sub) = mediaRange
        val mediaRangeParams = TreeMap(params: _*)
        if (sub == "*") {
          val mainLower = main.toRootLowerCase
          MediaRanges.getForKey(mainLower) match {
            case Some(registered) =>
              if (mediaRangeParams.isEmpty) registered else MediaRange.customWithParams(mainLower, mediaRangeParams)
            case None => MediaRange.customWithParams(mainLower, mediaRangeParams)
          }
        } else {
          MediaRange(getMediaType(main, sub, mediaRangeParams contains "charset", mediaRangeParams))
        }
    }
  }

  def `accept-query-media-range-def` = rule {
    `sf-token`  ~> (parseAcceptQueryMediaRange _) |
    `sf-string` ~> (parseAcceptQueryMediaRange _)
  }

  def `accept-query-param` = rule {
    ';' ~ OWS ~ `sf-key` ~ '=' ~ `sf-param-value` ~> ((_, _))
  }

  def `sf-param-value`: Rule1[String] = rule {
    `sf-string` | `sf-token`
  }

  def `sf-key`: Rule1[String] = rule {
    capture((LOWER_ALPHA | '*') ~ zeroOrMore(LOWER_ALPHA | DIGIT | '_' | '-' | '.' | '*'))
  }

  def `sf-token`: Rule1[String] = rule {
    capture((ALPHA | '*') ~ zeroOrMore(tchar | ':' | '/')) ~ OWS
  }

  def `sf-string`: Rule1[String] = rule {
    DQUOTE ~ clearSB() ~ `sf-string-content` ~ push(sb.toString) ~ DQUOTE ~ OWS
  }

  private def `sf-string-content`: Rule0 =
    if (hasCapturedFieldWhitespace) {
      rule {
        zeroOrMore(
          `sf-string-char` ~ appendQuotedFieldChar(false) | '\\' ~ `sf-string-escaped-char` ~ appendSB())
      }
    } else rule { zeroOrMore(`sf-string-char` ~ appendSB() | '\\' ~ `sf-string-escaped-char` ~ appendSB()) }

  def `sf-string-char` = rule { sfStringChar }

  def `sf-string-escaped-char` = rule { sfStringEscapedChar }

  private def parseAcceptQueryMediaRange(value: String): (String, String) = {
    var slashIdx = -1
    var ix = 0
    while (ix < value.length) {
      val ch = value.charAt(ix)
      if (ch == '/') {
        if (slashIdx >= 0) invalidAcceptQueryMediaRange(value)
        slashIdx = ix
      } else if (!acceptQueryMediaRangeChar(ch)) invalidAcceptQueryMediaRange(value)
      ix += 1
    }

    if (slashIdx <= 0 || slashIdx == value.length - 1) invalidAcceptQueryMediaRange(value)

    val main = value.substring(0, slashIdx)
    val sub = value.substring(slashIdx + 1)
    if (main.indexOf('*') >= 0 && main != "*") invalidAcceptQueryMediaRange(value)
    if (sub.indexOf('*') >= 0 && sub != "*") invalidAcceptQueryMediaRange(value)
    if (main == "*" && sub != "*") invalidAcceptQueryMediaRange(value)

    (main, sub)
  }

  private def invalidAcceptQueryMediaRange(value: String): Nothing =
    throw ParsingException(s"Illegal Accept-Query media range '$value'")

  // RFC 9110 sections 5.6.6 and 12.5.1: parameter slots may be empty.
  def `media-range-decl` = rule {
    `media-range-def` ~ OWS ~ zeroOrMore(oneOrMore(ws(';')) ~ `media-range-parameter`) ~ zeroOrMore(ws(';')) ~> {
      (main, sub, params) =>
        if (sub == "*") {
          val mainLower = main.toRootLowerCase
          MediaRanges.getForKey(mainLower) match {
            case Some(registered) => if (params.isEmpty) registered else registered.withParams(TreeMap(params: _*))
            case None             => MediaRange.custom(mainLower, TreeMap(params: _*))
          }
        } else {
          val (p, q) = MediaRange.splitOffQValue(TreeMap(params: _*))
          MediaRange(getMediaType(main, sub, p contains "charset", p), q)
        }
    }
  }

  // Normalize only the case-insensitive quality key (RFC 9110 section 12.4.2).
  private def `media-range-parameter` = rule {
    parameter ~> ((param: (String, String)) => if (param._1 == "Q") ("q", param._2) else param)
  }

  // this specific ordering PREVENTS that next rule is allowed to parse `*/xyz` as a valid media range
  def `media-range-def` = rule {
    "*/*" ~ push("*") ~ push("*") |
    '*' ~ push("*") ~ push("*") |
    `type` ~ '/' ~
    ('*' ~ !tchar ~ push("*") | subtype)
  }
}
