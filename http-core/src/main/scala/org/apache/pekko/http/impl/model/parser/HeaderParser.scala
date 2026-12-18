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

import java.util.{ BitSet => JBitSet }

import scala.collection.mutable.LongMap
import scala.util.control.NonFatal

import org.parboiled2._
import org.parboiled2.support.hlist._

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.impl.util.SingletonException
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.HttpCookiePair
import pekko.http.scaladsl.settings.ParserSettings
import pekko.http.scaladsl.settings.ParserSettings.CookieParsingMode
import pekko.http.scaladsl.settings.ParserSettings.{
  IllegalResponseHeaderNameProcessingMode,
  IllegalResponseHeaderValueProcessingMode
}
import pekko.util.ConstantFun

/**
 * INTERNAL API.
 */
@InternalApi
private[http] class HeaderParser(
    val input: ParserInput,
    settings: HeaderParser.Settings = HeaderParser.DefaultSettings)
    extends Parser with DynamicRuleHandler[HeaderParser, HttpHeader :: HNil]
    with CommonRules
    with AcceptCharsetHeader
    with AcceptEncodingHeader
    with AcceptHeader
    with AcceptLanguageHeader
    with CacheControlHeader
    with ContentDispositionHeader
    with ContentTypeHeader
    with CommonActions
    with IpAddressParsing
    with LinkHeader
    with SimpleHeaders
    with StringBuilding
    with WebSocketHeaders {
  import CharacterClasses._

  // Keep the existing normalized value for field validation, grammar and RawHeader fallback.
  // Only the modeled quoted-string rules can restore whitespace as data (RFC 9110 §§5.5, 5.6.3–4).
  private var fieldValueHasQuote = false
  private var linearWhitespaceEnd = 0
  private var fieldWhitespace: HeaderParser.FieldWhitespace = null

  private var timeDependentDate = false
  protected override def markTimeDependentDate(): Unit = timeDependentDate = true

  override def customMediaTypes = settings.customMediaTypes
  protected def maxCommentParsingDepth: Int = settings.maxCommentParsingDepth

  // Field values: https://www.rfc-editor.org/rfc/rfc9110.html#section-5.5
  // Historical reference for this rule: RFC 7230 erratum 4189.
  def `header-field-value`: Rule1[String] = rule {
    FWS ~ clearSB() ~ run {
      fieldValueHasQuote = false
      fieldWhitespace = null
    } ~ `field-value` ~ FWS ~ EOI ~ push(sb.toString)
  }
  def `field-value` = {
    var fwsStart = cursor
    rule {
      zeroOrMore(`field-value-chunk`).separatedBy { // zeroOrMore because we need to also accept empty values
        run { fwsStart = cursor } ~ FWS ~ &(`field-value-char`) ~ run { appendFieldWhitespace(fwsStart) }
      }
    }
  }
  def `field-value-chunk` = rule { oneOrMore(`field-value-char` ~ appendFieldChar()) }
  def `field-value-char` = rule { VCHAR | `obs-text` }
  def FWS = rule { zeroOrMore(WSP) ~ run { linearWhitespaceEnd = cursor } ~ zeroOrMore(`obs-fold`) }
  def `obs-fold` = rule { CRLF ~ oneOrMore(WSP) }

  private def appendFieldChar(): Rule0 = rule { run(recordFieldChar(lastChar)) }

  private def recordFieldChar(ch: Char): Unit = {
    if (ch == DQUOTE) fieldValueHasQuote = true
    sb.append(ch)
  }

  private def appendFieldWhitespace(start: Int): Unit = {
    val end = cursor
    if (end > start) {
      // A quote is only a cheap hint to record candidate runs; the modeled grammar knows their role.
      // Do not restore obsolete folds, which retain their existing normalization.
      if (fieldValueHasQuote && end == linearWhitespaceEnd && (end > start + 1 || input.charAt(start) != SP)) {
        val spans = fieldWhitespace match {
          case existing: HeaderParser.CapturedFieldWhitespace => existing
          case _                                              =>
            val captured = new HeaderParser.CapturedFieldWhitespace(input)
            fieldWhitespace = captured
            captured
        }
        spans.add(sb.length(), start, end)
      }
      sb.append(SP)
    }
  }

  protected override def hasCapturedFieldWhitespace: Boolean = fieldWhitespace ne null

  protected override def hasWireContentTypeTabs: Boolean =
    fieldWhitespace.isInstanceOf[HeaderParser.WireContentTypeTabs]

  protected override def appendQuotedFieldChar(allowTabs: Boolean): Rule0 = rule {
    run(appendPreparedFieldChar(lastChar, allowTabs))
  }

  private def appendPreparedFieldChar(ch: Char, allowTabs: Boolean): Unit = {
    if (ch != SP || !fieldWhitespace.appendAt(cursor - 1, allowTabs, sb)) sb.append(ch)
  }

  // The normalized value and its recorded spans come from this parser's successful header-field-value rule.
  private[http] def parsePreparedField(headerName: String, value: String): HeaderParser.Result =
    HeaderParser.parseFullValue(headerName, value, settings, () => (), fieldWhitespace)

  ///////////////// DynamicRuleHandler //////////////

  override type Result = HeaderParser.Result
  def parser: HeaderParser = this
  def success(result: HttpHeader :: HNil): Result = HeaderParser.Success(result.head)
  def parseError(error: ParseError): HeaderParser.Failure = {
    val formatter = new ErrorFormatter(showLine = false)
    HeaderParser.Failure(ErrorInfo(formatter.format(error, input), ParseErrorLine.render(error, input)))
  }
  def failure(error: Throwable): HeaderParser.Failure =
    HeaderParser.Failure {
      error match {
        case IllegalUriException(info)           => info
        case NonFatal(e) if e.getMessage == null => ErrorInfo.fromCompoundString(e.toString)
        case NonFatal(e)                         => ErrorInfo.fromCompoundString(e.getMessage)
      }
    }
  def ruleNotFound(ruleName: String): Result = HeaderParser.RuleNotFound

  def newUriParser(input: ParserInput): UriParser = new UriParser(input, uriParsingMode = settings.uriParsingMode)

  def `cookie-value`: Rule1[String] =
    settings.cookieParsingMode match {
      case CookieParsingMode.RFC6265 => rule { `cookie-value-rfc-6265` }
      case CookieParsingMode.Raw     => rule { `cookie-value-raw` }
    }

  def createCookiePair(name: String, value: String): HttpCookiePair = settings.cookieParsingMode match {
    case CookieParsingMode.RFC6265 => HttpCookiePair(name, value)
    case CookieParsingMode.Raw     => HttpCookiePair.raw(name, value)
  }
}

/**
 * INTERNAL API.
 */
@InternalApi
private[http] object HeaderParser {
  sealed trait Result
  case class Success(header: HttpHeader) extends Result
  case class Failure(info: ErrorInfo) extends Result
  case object RuleNotFound extends Result

  object EmptyCookieException extends SingletonException("Cookie header contained no parsable cookie values.")

  def lookupParser(headerName: String, settings: Settings = DefaultSettings): Option[String => HeaderParser.Result] =
    lookupParserWithTimeDependence(headerName, settings).map { parse => (value: String) => parse(value, () => ()) }

  private[http] def lookupParserWithTimeDependence(
      headerName: String,
      settings: Settings): Option[(String, () => Unit) => HeaderParser.Result] =
    Some { (value: String, markTimeDependent: () => Unit) =>
      parseFullValue(headerName, value, settings, markTimeDependent, null)
    }

  // The wire path retains the normalized input for parsing diagnostics and raw fallback. Only the
  // quoted-string grammar can see the recorded tab positions.
  private[http] def parseContentTypeWithWireTabs(
      value: String,
      settings: Settings,
      markTimeDependent: () => Unit,
      positions: JBitSet,
      trimStart: Int): Result =
    parseFullValue("content-type", value, settings, markTimeDependent, new WireContentTypeTabs(positions, trimStart))

  private def parseFullValue(
      headerName: String,
      value: String,
      settings: Settings,
      markTimeDependent: () => Unit,
      fieldWhitespace: FieldWhitespace): Result = {
    import org.parboiled2.EOI
    val v = value + EOI // this makes sure the parser isn't broken even if there's no trailing garbage in this value
    val parser = new HeaderParser(v, settings)
    if (fieldWhitespace ne null) parser.fieldWhitespace = fieldWhitespace
    val result = dispatch(parser, headerName)
    if (parser.timeDependentDate) markTimeDependent()
    result match {
      case r @ Success(_) if parser.cursor == v.length => r
      case r @ Success(_)                              =>
        Failure(ErrorInfo(
          "Header parsing error",
          s"Rule for $headerName accepted trailing garbage. Is the parser missing a trailing EOI?"))
      case Failure(e) =>
        Failure(e.copy(summary = e.summary.filterNot(_ == EOI), detail = e.detail.filterNot(_ == EOI)))
      case RuleNotFound => RuleNotFound
    }
  }

  private final class WhitespaceRun(val start: Int, val end: Int)

  private sealed trait FieldWhitespace {
    def appendAt(offset: Int, allowTabs: Boolean, destination: java.lang.StringBuilder): Boolean
  }

  private final class WireContentTypeTabs(positions: JBitSet, trimStart: Int) extends FieldWhitespace {
    def appendAt(offset: Int, allowTabs: Boolean, destination: java.lang.StringBuilder): Boolean = {
      val restore = allowTabs && positions.get(offset + trimStart)
      if (restore) destination.append(CharacterClasses.HTAB)
      restore
    }
  }

  private final class CapturedFieldWhitespace(input: ParserInput) extends FieldWhitespace {
    private val runs = new LongMap[WhitespaceRun](4)

    def add(offset: Int, start: Int, end: Int): Unit =
      runs.update(offset.toLong, new WhitespaceRun(start, end))

    def appendAt(offset: Int, allowTabs: Boolean, destination: java.lang.StringBuilder): Boolean = {
      // Look up by cursor, rather than consuming runs: the modeled parser can backtrack.
      val run = runs.getOrElse(offset.toLong, null)
      if (run eq null) false
      else {
        val originalLength = destination.length()
        var i = run.start
        while (i < run.end) {
          val ch = input.charAt(i)
          if (!allowTabs && ch == CharacterClasses.HTAB) {
            // Structured Fields strings allow SP but not HTAB. Keep the previous normalization for those runs.
            destination.setLength(originalLength)
            return false
          }
          destination.append(ch)
          i += 1
        }
        true
      }
    }
  }

  def parseFull(headerName: String, value: String, settings: Settings = DefaultSettings): HeaderParser.Result =
    lookupParser(headerName, settings).map(_(value)).getOrElse(HeaderParser.RuleNotFound)

  val (dispatch, ruleNames) = DynamicRuleDispatch[HeaderParser, HttpHeader :: HNil](
    "accept",
    "accept-charset",
    "accept-encoding",
    "accept-language",
    "accept-query",
    "accept-ranges",
    "access-control-allow-credentials",
    "access-control-allow-headers",
    "access-control-allow-methods",
    "access-control-allow-origin",
    "access-control-expose-headers",
    "access-control-max-age",
    "access-control-request-headers",
    "access-control-request-method",
    "accept",
    "age",
    "allow",
    "authorization",
    "cache-control",
    "connection",
    "content-disposition",
    "content-encoding",
    "content-language",
    "content-length",
    "content-location",
    "content-range",
    "content-type",
    "cookie",
    "date",
    "etag",
    "expect",
    "expires",
    "host",
    "if-match",
    "if-modified-since",
    "if-none-match",
    "if-range",
    "if-unmodified-since",
    "last-modified",
    "link",
    "location",
    "origin",
    "proxy-authenticate",
    "proxy-authorization",
    "range",
    "referer",
    "retry-after",
    "server",
    "sec-websocket-accept",
    "sec-websocket-extensions",
    "sec-websocket-key",
    "sec-websocket-protocol",
    "sec-websocket-version",
    "set-cookie",
    "strict-transport-security",
    "te",
    "transfer-encoding",
    "upgrade",
    "user-agent",
    "www-authenticate",
    "x-forwarded-for",
    "x-forwarded-host",
    "x-forwarded-proto",
    "x-real-ip",
    "trailer")

  abstract class Settings {
    def uriParsingMode: Uri.ParsingMode
    def cookieParsingMode: ParserSettings.CookieParsingMode
    def customMediaTypes: MediaTypes.FindCustom
    def maxCommentParsingDepth: Int
    def illegalResponseHeaderNameProcessingMode: IllegalResponseHeaderNameProcessingMode
    def illegalResponseHeaderValueProcessingMode: IllegalResponseHeaderValueProcessingMode
  }
  def Settings(
      uriParsingMode: Uri.ParsingMode = Uri.ParsingMode.Relaxed,
      cookieParsingMode: ParserSettings.CookieParsingMode = ParserSettings.CookieParsingMode.RFC6265,
      customMediaTypes: MediaTypes.FindCustom = ConstantFun.scalaAnyTwoToNone,
      maxCommentParsingDepth: Int = 5,
      modeValue: IllegalResponseHeaderValueProcessingMode =
        ParserSettings.IllegalResponseHeaderValueProcessingMode.Error,
      modeName: IllegalResponseHeaderNameProcessingMode = ParserSettings.IllegalResponseHeaderNameProcessingMode.Error)
      : Settings = {

    val _uriParsingMode = uriParsingMode
    val _cookieParsingMode = cookieParsingMode
    val _customMediaTypes = customMediaTypes
    val _maxCommentParsingDepth = maxCommentParsingDepth
    val _illegalResponseHeaderValueProcessingMode = modeValue
    val _illegalResponseHeaderNameProcessingMode = modeName

    new Settings {
      def uriParsingMode: Uri.ParsingMode = _uriParsingMode
      def cookieParsingMode: CookieParsingMode = _cookieParsingMode
      def customMediaTypes: MediaTypes.FindCustom = _customMediaTypes
      def maxCommentParsingDepth: Int = _maxCommentParsingDepth

      def illegalResponseHeaderValueProcessingMode: IllegalResponseHeaderValueProcessingMode =
        _illegalResponseHeaderValueProcessingMode

      def illegalResponseHeaderNameProcessingMode: IllegalResponseHeaderNameProcessingMode =
        _illegalResponseHeaderNameProcessingMode
    }
  }
  val DefaultSettings: Settings = Settings()
}
