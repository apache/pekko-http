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

import java.nio.charset.Charset

import scala.collection.immutable.TreeMap

import org.parboiled2.Parser

import org.apache.pekko
import pekko.http.impl.model.parser.CharacterClasses.HEXDIG
import pekko.http.impl.model.parser.CharacterClasses.`attr-char`
import pekko.http.impl.util._
import pekko.http.scaladsl.model.Uri
import pekko.http.scaladsl.model.headers._

private[parser] trait ContentDispositionHeader { this: Parser with CommonRules with CommonActions =>

  // http://tools.ietf.org/html/rfc6266#section-4.1
  def `content-disposition` = rule {
    `disposition-type` ~ zeroOrMore(ws(';') ~ `disposition-parm`) ~ EOI ~> { p =>
      val all = TreeMap(p: _*)
      // https://tools.ietf.org/html/rfc6266#section-4.3
      // when both "filename" and "filename*" are present in a single header field value,
      //   recipients SHOULD pick "filename*" and ignore "filename"
      all.get("filename*").map(fExt => all - "filename*" + ("filename" -> fExt)).getOrElse(all)
    } ~> (`Content-Disposition`(_, _))
  }

  def `disposition-type` = rule(
    ignoreAsciiCase("inline") ~ !CharacterClasses.tchar ~ OWS ~ push(ContentDispositionTypes.inline)
    | ignoreAsciiCase("attachment") ~ !CharacterClasses.tchar ~ OWS ~ push(ContentDispositionTypes.attachment)
    | ignoreAsciiCase("form-data") ~ !CharacterClasses.tchar ~ OWS ~ push(ContentDispositionTypes.`form-data`)
    | `disp-ext-type` ~>
    (ContentDispositionTypes.Ext(_)))

  def `disp-ext-type` = rule { token }

  def `disposition-parm` = rule { (`filename-parm` | `disp-ext-parm`) ~> (_ -> _) }

  // A complete extended filename may have SP or HTAB before the next parameter separator (RFC 6266 §4.1).
  def `filename-parm` = rule(
    ignoreAsciiCase("filename") ~ OWS ~ ws('=') ~ push("filename") ~ word
    | ignoreAsciiCase("filename*") ~ OWS ~ ws('=') ~ push("filename*") ~ `ext-value` ~
    optional(oneOrMore(CharacterClasses.WSP) ~ &(';')))

  def `disp-ext-parm` = rule(
    token ~ ws('=') ~ word
    | `ext-token` ~ ws('=') ~ `ext-value`)

  def `ext-token` = rule { // token which ends with '*'
    token ~> (s => test(s.endsWith('*')) ~ push(s))
  }

  // https://www.rfc-editor.org/rfc/rfc8187.html#section-3.2.1
  def `ext-value` = rule {
    (charset ~ '\'' ~ optional(language) ~ '\'' ~ capture(`value-chars`)) ~> (decodeExtValue(_, _, _))
  }

  def charset = rule {
    ignoreAsciiCase("utf-8") ~ push(UTF8) |
    ignoreAsciiCase("iso-8859-1") ~ push(ISO88591)
    // | `mime-charset` // reserved for future use
  }

  def `value-chars` = rule {
    zeroOrMore(`pct-encoded` | `attr-char`)
  }

  def `pct-encoded` = rule {
    '%' ~ HEXDIG ~ HEXDIG
  }

  def decodeExtValue(cs: Charset, language: Option[Language], extValue: String): String =
    Uri.decode(extValue, cs)
}
