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

import java.lang.Iterable
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util
import javax.net.ssl.SSLSession

import scala.annotation.tailrec
import scala.collection.immutable
import scala.collection.immutable.TreeMap
import scala.jdk.OptionConverters._
import scala.reflect.ClassTag
import scala.util.{ Failure, Success, Try }

import org.parboiled2.CharPredicate
import org.parboiled2.util.Base64

import org.apache.pekko
import pekko.annotation.{ ApiMayChange, InternalApi }
import pekko.event.Logging
import pekko.http.impl.model.parser.{ CharacterClasses, LanguageTagSyntax }
import pekko.http.impl.model.parser.CharacterClasses.`attr-char`
import pekko.http.impl.model.parser.StructuredFieldDictionary
import pekko.http.impl.util._
import pekko.http.javadsl.{ model => jm }
import pekko.http.scaladsl.model._
import pekko.stream.scaladsl.ScalaSessionAPI
import pekko.util.ByteString

sealed abstract class ModeledCompanion[T: ClassTag] extends Renderable {
  val name = ModeledCompanion.nameFromClass(getClass)
  val lowercaseName = name.toRootLowerCase
  private val nameAndColonSpaceBytes = (name + ": ").asciiBytes
  final def render[R <: Rendering](r: R): r.type = r ~~ nameAndColonSpaceBytes

  /**
   * Parses the given value into a header of this type. Returns `Right[T]` if parsing
   * was successful and `Left(errors)` otherwise.
   */
  def parseFromValueString(value: String): Either[List[ErrorInfo], T] =
    HttpHeader.parse(name, value) match {
      case HttpHeader.ParsingResult.Ok(header: T, Nil) => Right(header)
      case res                                         => Left(res.errors)
    }
}

/** INTERNAL API */
@InternalApi
private[pekko] object ModeledCompanion {
  def nameFromClass[T](clazz: Class[T]): String = {
    val name = {
      val n = Logging.simpleName(clazz).replace("$minus", "-")
      if (n.last == '$') n.dropRight(1) // drop trailing $
      else n
    }

    val dollarIndex = name.indexOf('$')
    if (dollarIndex != -1) name.drop(dollarIndex + 1)
    else name
  }
}

sealed trait ModeledHeader extends HttpHeader with Serializable {
  def renderInRequests: Boolean = false // default implementation
  def renderInResponses: Boolean = false // default implementation
  def name: String = companion.name
  private var _value: String = null
  def value: String = {
    if (_value eq null) _value = renderValue(new StringRendering).get
    _value
  }
  def lowercaseName: String = companion.lowercaseName
  final def render[R <: Rendering](r: R): r.type = renderValue(companion.render(r))
  protected[http] def renderValue[R <: Rendering](r: R): r.type
  protected def companion: ModeledCompanion[?]
}

private[headers] sealed trait RequestHeader extends ModeledHeader { override def renderInRequests = true }
private[headers] sealed trait ResponseHeader extends ModeledHeader { override def renderInResponses = true }
private[headers] sealed trait RequestResponseHeader extends RequestHeader with ResponseHeader
private[headers] sealed trait SyntheticHeader extends ModeledHeader

/**
 * Superclass for user-defined custom headers defined by implementing `name` and `value`.
 *
 * Prefer to extend `ModeledCustomHeader` and `ModeledCustomHeaderCompanion` instead if
 * planning to use the defined header in match clauses (e.g. in the routing layer of Pekko HTTP),
 * as they allow the custom header to be matched from [[RawHeader]] and vice-versa.
 */
abstract class CustomHeader extends jm.headers.CustomHeader {
  def lowercaseName: String = name.toRootLowerCase
  final def render[R <: Rendering](r: R): r.type = r ~~ name ~~ ':' ~~ ' ' ~~ value
}

/**
 * To be extended by companion object of a custom header extending `ModeledCustomHeader`.
 * Implements necessary apply and unapply methods to make the such defined header feel "native".
 */
abstract class ModeledCustomHeaderCompanion[H <: ModeledCustomHeader[H]] {
  def name: String
  private var _lowercaseName: String = null
  def lowercaseName: String = {
    if (_lowercaseName eq null) _lowercaseName = name.toRootLowerCase
    _lowercaseName
  }

  def parse(value: String): Try[H]

  def apply(value: String): H =
    parse(value) match {
      case Success(parsed) => parsed
      case Failure(ex)     =>
        throw new IllegalArgumentException(s"Unable to construct custom header by parsing: '$value'", ex)
    }

  def unapply(h: HttpHeader): Option[String] = h match {
    case _: RawHeader    => if (h.lowercaseName == lowercaseName) Some(h.value) else None
    case _: CustomHeader => if (h.lowercaseName == lowercaseName) Some(h.value) else None
    case _               => None
  }

  final implicit val implicitlyLocatableCompanion: ModeledCustomHeaderCompanion[H] = this
}

/**
 * Support class for building user-defined custom headers defined by implementing `name` and `value`.
 * By implementing a `ModeledCustomHeader` instead of [[CustomHeader]] directly, all needed unapply
 * methods are provided for this class, such that it can be pattern matched on from [[RawHeader]] and
 * the other way around as well.
 */
abstract class ModeledCustomHeader[H <: ModeledCustomHeader[H]] extends CustomHeader { this: H =>
  def companion: ModeledCustomHeaderCompanion[H]

  final override def name = companion.name
  final override def lowercaseName = companion.lowercaseName
}

import pekko.http.impl.util.JavaMapping.Implicits._

// https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.1
object Accept extends ModeledCompanion[Accept] {
  def apply(firstMediaRange: MediaRange, otherMediaRanges: MediaRange*): Accept =
    apply(firstMediaRange +: otherMediaRanges)
  // RFC 9110 section 12.5.1 recommends rendering the weight after all media-range parameters.
  implicit val mediaRangesRenderer: Renderer[immutable.Iterable[MediaRange]] =
    Renderer.genericSeqRenderer[Renderable, MediaRange](Rendering.`, `, Rendering.Empty)(
      Renderer.RenderableRenderer, MediaRange.AcceptRangeRenderer)
}
final case class Accept(mediaRanges: Seq[MediaRange]) extends jm.headers.Accept with RequestHeader {
  import Accept.mediaRangesRenderer
  override def renderInResponses: Boolean = true
  def renderValue[R <: Rendering](r: R): r.type = r ~~ mediaRanges
  protected def companion = Accept
  def acceptsAll = mediaRanges.exists(mr => mr.isWildcard && mr.qValue > 0f)

  /** Java API */
  def getMediaRanges: Iterable[jm.MediaRange] = mediaRanges.asJava
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.2
object `Accept-Charset` extends ModeledCompanion[`Accept-Charset`] {
  def apply(first: HttpCharsetRange, more: HttpCharsetRange*): `Accept-Charset` =
    apply(Seq(first +: more: _*))
  implicit val charsetRangesRenderer: Renderer[immutable.Iterable[HttpCharsetRange]] =
    Renderer.defaultSeqRenderer[HttpCharsetRange] // cache
}
final case class `Accept-Charset`(charsetRanges: Seq[HttpCharsetRange]) extends jm.headers.AcceptCharset
    with RequestHeader {
  import `Accept-Charset`.charsetRangesRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ charsetRanges
  protected def companion = `Accept-Charset`

  /** Java API */
  def getCharsetRanges: Iterable[jm.HttpCharsetRange] = charsetRanges.asJava
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.3
object `Accept-Encoding` extends ModeledCompanion[`Accept-Encoding`] {
  def apply(): `Accept-Encoding` =
    apply(Seq.empty)
  def apply(firstEncoding: HttpEncodingRange, otherEncodings: HttpEncodingRange*): `Accept-Encoding` =
    apply(firstEncoding +: otherEncodings)
  implicit val encodingsRenderer: Renderer[immutable.Iterable[HttpEncodingRange]] =
    Renderer.defaultSeqRenderer[HttpEncodingRange] // cache
}
final case class `Accept-Encoding`(encodings: Seq[HttpEncodingRange]) extends jm.headers.AcceptEncoding
    with RequestHeader {
  import `Accept-Encoding`.encodingsRenderer
  override def renderInResponses: Boolean = true
  def renderValue[R <: Rendering](r: R): r.type = r ~~ encodings
  protected def companion = `Accept-Encoding`

  /** Java API */
  def getEncodings: Iterable[jm.headers.HttpEncodingRange] = encodings.asJava
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.4
object `Accept-Language` extends ModeledCompanion[`Accept-Language`] {
  def apply(first: LanguageRange, more: LanguageRange*): `Accept-Language` = apply(Seq(first +: more: _*))
  implicit val languagesRenderer: Renderer[immutable.Iterable[LanguageRange]] =
    Renderer.defaultSeqRenderer[LanguageRange] // cache
}
final case class `Accept-Language`(languages: Seq[LanguageRange]) extends jm.headers.AcceptLanguage
    with RequestHeader {
  import `Accept-Language`.languagesRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ languages
  protected def companion = `Accept-Language`

  /** Java API */
  def getLanguages: Iterable[jm.headers.LanguageRange] = languages.asJava
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-14.3
object `Accept-Ranges` extends ModeledCompanion[`Accept-Ranges`] {
  def apply(): `Accept-Ranges` =
    apply(Seq.empty)
  def apply(firstRangeUnit: RangeUnit, otherRangeUnits: RangeUnit*): `Accept-Ranges` =
    apply(firstRangeUnit +: otherRangeUnits)
  implicit val rangeUnitsRenderer: Renderer[immutable.Iterable[RangeUnit]] = Renderer.defaultSeqRenderer[RangeUnit] // cache
}
final case class `Accept-Ranges`(rangeUnits: Seq[RangeUnit]) extends jm.headers.AcceptRanges
    with ResponseHeader {
  import `Accept-Ranges`.rangeUnitsRenderer
  def renderValue[R <: Rendering](r: R): r.type = if (rangeUnits.isEmpty) r ~~ "none" else r ~~ rangeUnits
  protected def companion = `Accept-Ranges`

  /** Java API */
  def getRangeUnits: Iterable[jm.headers.RangeUnit] = rangeUnits.asJava
}

// https://www.rfc-editor.org/rfc/rfc10008.html#section-3
object `Accept-Query` extends ModeledCompanion[`Accept-Query`] {
  def apply(firstMediaRange: MediaRange, otherMediaRanges: MediaRange*): `Accept-Query` =
    apply(firstMediaRange +: otherMediaRanges)

  private val sfTokenChar: CharPredicate = CharacterClasses.tchar ++ ":/"

  private implicit val mediaRangeRenderer: Renderer[MediaRange] = new Renderer[MediaRange] {
    def render[R <: Rendering](r: R, mediaRange: MediaRange): r.type = {
      renderSfTokenOrString(r, mediaRangeValue(mediaRange))
      mediaRange.params.foreach {
        case (key, value) =>
          r ~~ ';' ~~ key.toRootLowerCase ~~ '='
          renderSfTokenOrString(r, value)
      }
      r
    }
  }

  implicit val mediaRangesRenderer: Renderer[immutable.Iterable[MediaRange]] = Renderer.defaultSeqRenderer[MediaRange] // cache

  private def mediaRangeValue(mediaRange: MediaRange): String =
    mediaRange match {
      case MediaRange.One(mediaType, _) => mediaType.mainType + '/' + mediaType.subType
      case _                            => mediaRange.mainType + "/*"
    }

  private def renderSfTokenOrString[R <: Rendering](r: R, value: String): r.type =
    if (isSfToken(value)) r ~~ value else r ~~#! value

  private def isSfToken(value: String): Boolean =
    value.nonEmpty && isSfTokenStart(value.charAt(0)) && {
      var ix = 1
      var valid = true
      while (valid && ix < value.length) {
        valid = sfTokenChar(value.charAt(ix))
        ix += 1
      }
      valid
    }

  private def isSfTokenStart(ch: Char): Boolean =
    CharacterClasses.ALPHA(ch) || ch == '*'
}
final case class `Accept-Query`(mediaRanges: Seq[MediaRange]) extends jm.headers.AcceptQuery
    with ResponseHeader {
  import `Accept-Query`.mediaRangesRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ mediaRanges
  protected def companion = `Accept-Query`

  /** Java API */
  def getMediaRanges: Iterable[jm.MediaRange] = mediaRanges.asJava
}

// https://www.w3.org/TR/cors/#access-control-allow-credentials-response-header
object `Access-Control-Allow-Credentials` extends ModeledCompanion[`Access-Control-Allow-Credentials`]
final case class `Access-Control-Allow-Credentials`(allow: Boolean)
    extends jm.headers.AccessControlAllowCredentials with ResponseHeader {
  def renderValue[R <: Rendering](r: R): r.type = r ~~ allow.toString
  protected def companion = `Access-Control-Allow-Credentials`
}

// https://www.w3.org/TR/cors/#access-control-allow-headers-response-header
object `Access-Control-Allow-Headers` extends ModeledCompanion[`Access-Control-Allow-Headers`] {
  def apply(firstHeader: String, otherHeaders: String*): `Access-Control-Allow-Headers` =
    apply(firstHeader +: otherHeaders)
  implicit val headersRenderer: Renderer[immutable.Iterable[String]] = Renderer.defaultSeqRenderer[String] // cache
}
final case class `Access-Control-Allow-Headers`(headers: Seq[String])
    extends jm.headers.AccessControlAllowHeaders with ResponseHeader {
  import `Access-Control-Allow-Headers`.headersRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ headers
  protected def companion = `Access-Control-Allow-Headers`

  /** Java API */
  def getHeaders: Iterable[String] = headers.asJava
}

// https://www.w3.org/TR/cors/#access-control-allow-methods-response-header
object `Access-Control-Allow-Methods` extends ModeledCompanion[`Access-Control-Allow-Methods`] {
  def apply(firstMethod: HttpMethod, otherMethods: HttpMethod*): `Access-Control-Allow-Methods` =
    apply(firstMethod +: otherMethods)
  implicit val methodsRenderer: Renderer[immutable.Iterable[HttpMethod]] = Renderer.defaultSeqRenderer[HttpMethod] // cache
}
final case class `Access-Control-Allow-Methods`(methods: Seq[HttpMethod])
    extends jm.headers.AccessControlAllowMethods with ResponseHeader {
  import `Access-Control-Allow-Methods`.methodsRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ methods
  protected def companion = `Access-Control-Allow-Methods`

  /** Java API */
  def getMethods: Iterable[jm.HttpMethod] = methods.asJava
}

// https://www.w3.org/TR/cors/#access-control-allow-origin-response-header
object `Access-Control-Allow-Origin` extends ModeledCompanion[`Access-Control-Allow-Origin`] {
  val `*` = forRange(HttpOriginRange.`*`)
  val `null` = forRange(HttpOriginRange())
  def apply(origin: HttpOrigin) = forRange(HttpOriginRange(origin))

  /**
   * Creates an `Access-Control-Allow-Origin` header for the given origin range.
   *
   * CAUTION: Even though allowed by the spec (https://www.w3.org/TR/cors/#access-control-allow-origin-response-header)
   * `Access-Control-Allow-Origin` headers with more than a single origin appear to be largely unsupported in the field.
   * Make sure to thoroughly test such usages with all expected clients!
   */
  def forRange(range: HttpOriginRange) = new `Access-Control-Allow-Origin`(range)
}
final case class `Access-Control-Allow-Origin` private (range: HttpOriginRange)
    extends jm.headers.AccessControlAllowOrigin with ResponseHeader {
  def renderValue[R <: Rendering](r: R): r.type = r ~~ range
  protected def companion = `Access-Control-Allow-Origin`
}

// https://www.w3.org/TR/cors/#access-control-expose-headers-response-header
object `Access-Control-Expose-Headers` extends ModeledCompanion[`Access-Control-Expose-Headers`] {
  def apply(firstHeader: String, otherHeaders: String*): `Access-Control-Expose-Headers` =
    apply(firstHeader +: otherHeaders)
  implicit val headersRenderer: Renderer[immutable.Iterable[String]] = Renderer.defaultSeqRenderer[String] // cache
}
final case class `Access-Control-Expose-Headers`(headers: Seq[String])
    extends jm.headers.AccessControlExposeHeaders with ResponseHeader {
  import `Access-Control-Expose-Headers`.headersRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ headers
  protected def companion = `Access-Control-Expose-Headers`

  /** Java API */
  def getHeaders: Iterable[String] = headers.asJava
}

// https://www.w3.org/TR/cors/#access-control-max-age-response-header
object `Access-Control-Max-Age` extends ModeledCompanion[`Access-Control-Max-Age`]
final case class `Access-Control-Max-Age`(deltaSeconds: Long) extends jm.headers.AccessControlMaxAge
    with ResponseHeader {
  def renderValue[R <: Rendering](r: R): r.type = r ~~ deltaSeconds
  protected def companion = `Access-Control-Max-Age`
}

// https://www.w3.org/TR/cors/#access-control-request-headers-request-header
object `Access-Control-Request-Headers` extends ModeledCompanion[`Access-Control-Request-Headers`] {
  def apply(firstHeader: String, otherHeaders: String*): `Access-Control-Request-Headers` =
    apply(firstHeader +: otherHeaders)
  implicit val headersRenderer: Renderer[immutable.Iterable[String]] = Renderer.defaultSeqRenderer[String] // cache
}
final case class `Access-Control-Request-Headers`(headers: Seq[String])
    extends jm.headers.AccessControlRequestHeaders with RequestHeader {
  import `Access-Control-Request-Headers`.headersRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ headers
  protected def companion = `Access-Control-Request-Headers`

  /** Java API */
  def getHeaders: Iterable[String] = headers.asJava
}

// https://www.w3.org/TR/cors/#access-control-request-method-request-header
object `Access-Control-Request-Method` extends ModeledCompanion[`Access-Control-Request-Method`]
final case class `Access-Control-Request-Method`(method: HttpMethod) extends jm.headers.AccessControlRequestMethod
    with RequestHeader {
  def renderValue[R <: Rendering](r: R): r.type = r ~~ method
  protected def companion = `Access-Control-Request-Method`
}

// https://www.rfc-editor.org/rfc/rfc9111.html#section-5.1
object Age extends ModeledCompanion[Age]
final case class Age(deltaSeconds: Long) extends jm.headers.Age with ResponseHeader {
  // An age computed from a date is negative if the clocks differ. RFC 9111 section 4.2.3 takes 0 for it.
  def renderValue[R <: Rendering](r: R): r.type = r ~~ math.max(0L, deltaSeconds)
  protected def companion = Age
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-10.2.1
object Allow extends ModeledCompanion[Allow] {
  def apply(): `Allow` =
    apply(Seq.empty)
  def apply(firstMethod: HttpMethod, otherMethods: HttpMethod*): Allow =
    apply(firstMethod +: otherMethods)
  implicit val methodsRenderer: Renderer[immutable.Iterable[HttpMethod]] = Renderer.defaultSeqRenderer[HttpMethod] // cache
}
final case class Allow(methods: Seq[HttpMethod]) extends jm.headers.Allow with ResponseHeader {
  import Allow.methodsRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ methods
  protected def companion = Allow

  /** Java API */
  def getMethods: Iterable[jm.HttpMethod] = methods.asJava
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-11.6.2
object Authorization extends ModeledCompanion[Authorization]
final case class Authorization(credentials: HttpCredentials) extends jm.headers.Authorization with RequestHeader
    with SensitiveHttpHeader {
  def renderValue[R <: Rendering](r: R): r.type = r ~~ credentials
  protected def companion = Authorization
}

// https://www.rfc-editor.org/rfc/rfc9842#section-2.2
object `Available-Dictionary` extends ModeledCompanion[`Available-Dictionary`]

/** @param hash the SHA-256 hash of the dictionary */
final case class `Available-Dictionary`(hash: ByteString) extends jm.headers.AvailableDictionary with RequestHeader {
  require(hash.length == 32, s"hash must be a SHA-256 hash of 32 bytes, was ${hash.length} bytes")
  def renderValue[R <: Rendering](r: R): r.type =
    r ~~ ':' ~~ Base64.rfc2045().encodeToString(hash.toArray, false) ~~ ':'
  protected def companion = `Available-Dictionary`

  /** Java API */
  def getHash: ByteString = hash
}

// https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2
object `Cache-Control` extends ModeledCompanion[`Cache-Control`] {
  def apply(first: CacheDirective, more: CacheDirective*): `Cache-Control` = apply(Seq(first +: more: _*))
  override def parseFromValueString(value: String): Either[List[ErrorInfo], `Cache-Control`] =
    super.parseFromValueString(value) match {
      // A legal field with no directives is accepted as raw, not as a modeled Cache-Control value.
      case Left(Nil) => Left(ErrorInfo("Cache-Control requires at least one directive") :: Nil)
      case result    => result
    }

  implicit val directivesRenderer: Renderer[immutable.Iterable[CacheDirective]] =
    Renderer.defaultSeqRenderer[CacheDirective] // cache
}
final case class `Cache-Control`(directives: Seq[CacheDirective]) extends jm.headers.CacheControl
    with RequestResponseHeader {
  require(directives.nonEmpty, "directives must not be empty")
  import `Cache-Control`.directivesRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ directives
  protected def companion = `Cache-Control`

  /** Java API */
  def getDirectives: Iterable[jm.headers.CacheDirective] = directives.asJava
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-7.6.1
object Connection extends ModeledCompanion[Connection] {
  def apply(first: String, more: String*): Connection = apply(Seq(first +: more: _*))
  implicit val tokensRenderer: Renderer[immutable.Iterable[String]] = Renderer.defaultSeqRenderer[String] // cache
}
final case class Connection(tokens: Seq[String]) extends jm.headers.Connection
    with RequestResponseHeader {
  require(tokens.nonEmpty, "tokens must not be empty")
  import Connection.tokensRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ tokens
  def hasClose = has("close")
  def hasKeepAlive = has("keep-alive")
  def hasUpgrade = has("upgrade")
  def append(tokens: Seq[String]) = Connection(this.tokens ++ tokens)
  @tailrec private def has(item: String, ix: Int = 0): Boolean =
    if (ix < tokens.length)
      if (tokens(ix).equalsIgnoreCase(item)) true
      else has(item, ix + 1)
    else false
  protected def companion = Connection

  /** Java API */
  def getTokens: Iterable[String] = tokens.asJava
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-8.6
object `Content-Length` extends ModeledCompanion[`Content-Length`]

/**
 * Instances of this class will only be created transiently during header parsing and will never appear
 * in HttpMessage.header. To access the Content-Length, see subclasses of HttpEntity.
 */
final case class `Content-Length` private[pekko] (length: Long) extends jm.headers.ContentLength
    with RequestResponseHeader {
  def renderValue[R <: Rendering](r: R): r.type = r ~~ length
  protected def companion = `Content-Length`
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-8.7
object `Content-Location` extends ModeledCompanion[`Content-Location`]
final case class `Content-Location`(uri: Uri) extends jm.headers.ContentLocation with ResponseHeader {
  require(uri.fragment.isEmpty, "Content-Location header URI must not contain a fragment")
  require(uri.authority.userinfo.isEmpty, "Content-Location header URI must not contain a userinfo component")

  override def renderInRequests: Boolean = true

  def renderValue[R <: Rendering](r: R): r.type = { import UriRendering.UriRenderer; r ~~ uri }
  protected def companion = `Content-Location`

  /** Java API */
  def getUri: pekko.http.javadsl.model.Uri = uri.asJava
}

/**
 * RFC 6266 allows a token or a quoted string for `filename` (see https://www.rfc-editor.org/rfc/rfc6266.html#section-4.1).
 * Pekko HTTP emits quoted filenames for interoperability, as the older RFC 2616 grammar specified
 * (see https://www.rfc-editor.org/rfc/rfc2616.html#section-19.5.1). Extended parameter values such as `filename*` use the unquoted
 * `ext-value` syntax described in https://www.rfc-editor.org/rfc/rfc8187.html#section-3.2.1.
 *
 * Note: Pekko HTTP uses "filename" key to store filename and handles encoding/decoding automatically.
 * To output customized ASCII fallback version of filename provide "filename*" for unicode and "filename" for ASCII.
 */
object `Content-Disposition` extends ModeledCompanion[`Content-Disposition`]
final case class `Content-Disposition`(dispositionType: ContentDispositionType, params: Map[String, String] = Map.empty)
    extends jm.headers.ContentDisposition with RequestResponseHeader {
  def renderValue[R <: Rendering](r: R): r.type = {
    import Rendering.{ contentDispositionFilenameSafeChars => safeChars }
    r ~~ dispositionType
    val renderExtFilename =
      params.get("filename").exists(!safeChars.matchesAll(_))
    val withExtParams =
      if (renderExtFilename && !params.contains("filename*"))
        params + ("filename*" -> params("filename"))
      else params
    // it is advised that "filename" should occur first - https://tools.ietf.org/html/rfc6266#appendix-D
    val withExtParamsSorted =
      if (withExtParams.contains("filename") && withExtParams.contains("filename*"))
        TreeMap[String, String]() ++ withExtParams
      else withExtParams
    withExtParamsSorted.foreach {
      case (k, v) if k == "filename" =>
        r ~~ "; " ~~ k ~~ '=' ~~ '"'
        r.putReplaced(v, keep = safeChars, placeholder = '?') ~~ '"'
      case (k, v) if k.endsWith('*') =>
        r ~~ "; " ~~ k ~~ '=' ~~ "UTF-8''"
        UriRendering.encode(r, v, UTF8, keep = `attr-char`, replaceSpaces = false)
      case (k, v) => r ~~ "; " ~~ k ~~ '=' ~~#! v
    }
    r
  }
  protected def companion = `Content-Disposition`

  /** Java API */
  def getParams: util.Map[String, String] = params.asJava
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-8.4
object `Content-Encoding` extends ModeledCompanion[`Content-Encoding`] {
  def apply(first: HttpEncoding, more: HttpEncoding*): `Content-Encoding` = apply(Seq(first +: more: _*))

  override def parseFromValueString(value: String): Either[List[ErrorInfo], `Content-Encoding`] =
    super.parseFromValueString(value) match {
      // The generic parser accepts a zero-coding field as raw, not as a modeled Content-Encoding.
      case Left(Nil) => Left(ErrorInfo("Content-Encoding requires at least one coding") :: Nil)
      case result    => result
    }

  implicit val encodingsRenderer: Renderer[immutable.Iterable[HttpEncoding]] = Renderer.defaultSeqRenderer[HttpEncoding] // cache
}
final case class `Content-Encoding`(encodings: Seq[HttpEncoding]) extends jm.headers.ContentEncoding
    with RequestResponseHeader {
  require(encodings.nonEmpty, "encodings must not be empty")
  import `Content-Encoding`.encodingsRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ encodings
  protected def companion = `Content-Encoding`

  /** Java API */
  def getEncodings: Iterable[jm.headers.HttpEncoding] = encodings.asJava
}

object `Content-Language` extends ModeledCompanion[`Content-Language`] {
  def apply(languages: Seq[Language]): `Content-Language` = {
    require(languages.forall(LanguageTagSyntax.isWellFormed), "Expected RFC 5646 language tags")
    new `Content-Language`(languages)
  }

  def apply(first: Language, more: Language*): `Content-Language` = apply(first +: more)

  def unapply(header: `Content-Language`): Option[Seq[Language]] =
    if (header eq null) None else Some(header.languages)

  private val languagesRenderer = Renderer.defaultSeqRenderer[Language]
}

/**
 * The language tags of the intended audience for the representation, as defined by RFC 9110 section 8.5.
 *
 * @since 2.1.0
 */
final class `Content-Language` private (val languages: Seq[Language]) extends jm.headers.ContentLanguage
    with RequestResponseHeader {
  def renderValue[R <: Rendering](r: R): r.type = `Content-Language`.languagesRenderer.render(r, languages)
  protected def companion = `Content-Language`

  override def equals(other: Any): Boolean = other match {
    case that: `Content-Language` => languages == that.languages
    case _                        => false
  }

  override def hashCode(): Int = languages.hashCode()

  /** Java API */
  def getLanguages: Iterable[jm.headers.Language] = languages.asJava
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-14.4
object `Content-Range` extends ModeledCompanion[`Content-Range`] {
  def apply(byteContentRange: ByteContentRange): `Content-Range` = apply(RangeUnits.Bytes, byteContentRange)
}
final case class `Content-Range`(rangeUnit: RangeUnit, contentRange: ContentRange) extends jm.headers.ContentRange
    with RequestResponseHeader {
  def renderValue[R <: Rendering](r: R): r.type = r ~~ rangeUnit ~~ ' ' ~~ contentRange
  protected def companion = `Content-Range`
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-8.3
object `Content-Type` extends ModeledCompanion[`Content-Type`]

/**
 * Instances of this class will only be created transiently during header parsing and will never appear
 * in HttpMessage.header. To access the Content-Type, see subclasses of HttpEntity.
 */
final case class `Content-Type` private[pekko] (contentType: ContentType) extends jm.headers.ContentType
    with RequestResponseHeader {
  def renderValue[R <: Rendering](r: R): r.type = r ~~ contentType
  protected def companion = `Content-Type`
}

// https://tools.ietf.org/html/rfc6265#section-4.2
object Cookie extends ModeledCompanion[Cookie] {
  def apply(first: HttpCookiePair, more: HttpCookiePair*): Cookie = apply(Seq(first +: more: _*))
  def apply(name: String, value: String): Cookie = apply(HttpCookiePair(name, value))
  def apply(first: (String, String), more: (String, String)*): Cookie = apply((first +: more).map(HttpCookiePair(_)))
  implicit val cookiePairsRenderer: Renderer[immutable.Iterable[HttpCookiePair]] =
    Renderer.seqRenderer[HttpCookiePair](separator = "; ") // cache
}
final case class Cookie(cookies: Seq[HttpCookiePair]) extends jm.headers.Cookie with RequestHeader
    with SensitiveHttpHeader {
  require(cookies.nonEmpty, "cookies must not be empty")
  import Cookie.cookiePairsRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ cookies
  protected def companion = Cookie

  /** Java API */
  def getCookies: Iterable[jm.headers.HttpCookiePair] = cookies.asJava
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-6.6.1
object Date extends ModeledCompanion[Date]
final case class Date(date: DateTime) extends jm.headers.Date with RequestResponseHeader {
  def renderValue[R <: Rendering](r: R): r.type = date.renderRfc1123DateTimeString(r)
  protected def companion = Date
}

// https://www.rfc-editor.org/rfc/rfc9842#section-2.3
object `Dictionary-ID` extends ModeledCompanion[`Dictionary-ID`] {
  private[headers] val MaxLength = 1024

  // the characters of a string in a structured field, which are the printable ASCII characters
  private[headers] val StringChars = CharPredicate('\u0020' to '\u007E')
}
final case class `Dictionary-ID`(id: String) extends jm.headers.DictionaryID with RequestHeader {
  import `Dictionary-ID`._
  require(id.length <= MaxLength, s"id must have at most $MaxLength characters, was ${id.length}")
  require(StringChars.matchesAll(id), "id must only contain printable ASCII characters")
  def renderValue[R <: Rendering](r: R): r.type = r ~~#! id
  protected def companion = `Dictionary-ID`

  /** Java API */
  def getId: String = id
}

/**
 * INTERNAL API
 */
@InternalApi
private[headers] object EmptyCompanion extends ModeledCompanion[EmptyHeader.type]

/**
 * INTERNAL API
 */
@InternalApi
private[http] object EmptyHeader extends SyntheticHeader {
  def renderValue[R <: Rendering](r: R): r.type = r
  protected def companion: ModeledCompanion[EmptyHeader.type] = EmptyCompanion
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-8.8.3
object ETag extends ModeledCompanion[ETag] {
  def apply(tag: String, weak: Boolean = false): ETag = ETag(EntityTag(tag, weak))

}
final case class ETag(etag: EntityTag) extends jm.headers.ETag with ResponseHeader {
  def renderValue[R <: Rendering](r: R): r.type = r ~~ etag
  protected def companion = ETag
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-10.1.1
object Expect extends ModeledCompanion[Expect] {
  val `100-continue` = new Expect() {}

  /** INTERNAL API: `100-continue` under a name that Java code can refer to. */
  @InternalApi private[http] def continue100: Expect = `100-continue`
}
sealed abstract case class Expect private () extends jm.headers.Expect with RequestHeader {
  final def renderValue[R <: Rendering](r: R): r.type = r ~~ "100-continue"
  protected def companion = Expect
}

// https://www.rfc-editor.org/rfc/rfc9111.html#section-5.3
object Expires extends ModeledCompanion[Expires]
final case class Expires(date: DateTime) extends jm.headers.Expires with ResponseHeader {
  def renderValue[R <: Rendering](r: R): r.type = date.renderRfc1123DateTimeString(r)
  protected def companion = Expires
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-7.2
object Host extends ModeledCompanion[Host] {
  def apply(authority: Uri.Authority): Host = apply(authority.host, authority.port)
  def apply(address: InetSocketAddress): Host = apply(address.getHostString, address.getPort)
  def apply(host: String): Host = apply(host, 0)
  def apply(host: String, port: Int): Host = apply(Uri.Host(host), port)
  val empty = Host("")
}
final case class Host(host: Uri.Host, port: Int = 0) extends jm.headers.Host with RequestHeader
    with SensitiveHttpHeader {
  import UriRendering.HostRenderer
  require((port >> 16) == 0, "Illegal port: " + port)
  def isEmpty = host.isEmpty
  def renderValue[R <: Rendering](r: R): r.type = if (port > 0) r ~~ host ~~ ':' ~~ port else r ~~ host
  protected def companion = Host
  def equalsIgnoreCase(other: Host): Boolean = host.equalsIgnoreCase(other.host) && port == other.port
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.1
object `If-Match` extends ModeledCompanion[`If-Match`] {
  val `*` = `If-Match`(EntityTagRange.`*`)
  def apply(first: EntityTag, more: EntityTag*): `If-Match` =
    `If-Match`(EntityTagRange(first +: more: _*))
}
final case class `If-Match`(m: EntityTagRange) extends jm.headers.IfMatch with RequestHeader {
  def renderValue[R <: Rendering](r: R): r.type = r ~~ m
  protected def companion = `If-Match`
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.3
object `If-Modified-Since` extends ModeledCompanion[`If-Modified-Since`]
final case class `If-Modified-Since`(date: DateTime) extends jm.headers.IfModifiedSince with RequestHeader {
  def renderValue[R <: Rendering](r: R): r.type = date.renderRfc1123DateTimeString(r)
  protected def companion = `If-Modified-Since`
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.2
object `If-None-Match` extends ModeledCompanion[`If-None-Match`] {
  val `*` = `If-None-Match`(EntityTagRange.`*`)
  def apply(first: EntityTag, more: EntityTag*): `If-None-Match` =
    `If-None-Match`(EntityTagRange(first +: more: _*))
}
final case class `If-None-Match`(m: EntityTagRange) extends jm.headers.IfNoneMatch with RequestHeader {
  def renderValue[R <: Rendering](r: R): r.type = r ~~ m
  protected def companion = `If-None-Match`
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.5
object `If-Range` extends ModeledCompanion[`If-Range`] {
  def apply(tag: EntityTag): `If-Range` = apply(Left(tag))
  def apply(timestamp: DateTime): `If-Range` = apply(Right(timestamp))
}
final case class `If-Range`(entityTagOrDateTime: Either[EntityTag, DateTime]) extends jm.headers.IfRange
    with RequestHeader {
  def renderValue[R <: Rendering](r: R): r.type =
    entityTagOrDateTime match {
      case Left(tag)       => r ~~ tag
      case Right(dateTime) => dateTime.renderRfc1123DateTimeString(r)
    }
  protected def companion = `If-Range`

  /** Java API */
  def getEntityTag: util.Optional[jm.headers.EntityTag] =
    (entityTagOrDateTime.left.toOption: Option[jm.headers.EntityTag]).toJava

  /** Java API */
  def getDateTime: util.Optional[jm.DateTime] = (entityTagOrDateTime.toOption: Option[jm.DateTime]).toJava
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.4
object `If-Unmodified-Since` extends ModeledCompanion[`If-Unmodified-Since`]
final case class `If-Unmodified-Since`(date: DateTime) extends jm.headers.IfUnmodifiedSince with RequestHeader {
  def renderValue[R <: Rendering](r: R): r.type = date.renderRfc1123DateTimeString(r)
  protected def companion = `If-Unmodified-Since`
}

// https://www.w3.org/TR/eventsource/#last-event-id
object `Last-Event-ID` extends ModeledCompanion[`Last-Event-ID`]
final case class `Last-Event-ID`(id: String) extends jm.headers.LastEventId with RequestHeader {
  override protected[http] def renderValue[R <: Rendering](r: R): r.type = r ~~ id
  override protected def companion = `Last-Event-ID`
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-8.8.2
object `Last-Modified` extends ModeledCompanion[`Last-Modified`]
final case class `Last-Modified`(date: DateTime) extends jm.headers.LastModified with ResponseHeader {
  def renderValue[R <: Rendering](r: R): r.type = date.renderRfc1123DateTimeString(r)
  protected def companion = `Last-Modified`
}

// https://www.rfc-editor.org/rfc/rfc8288.html#section-3
object Link extends ModeledCompanion[Link] {
  def apply(uri: Uri, first: LinkParam, more: LinkParam*): Link =
    apply(Seq(LinkValue(uri, first +: more.toList)))
  def apply(firstValue: LinkValue, otherValues: LinkValue*): Link = apply(firstValue +: otherValues)

  implicit val valuesRenderer: Renderer[immutable.Iterable[LinkValue]] = Renderer.defaultSeqRenderer[LinkValue] // cache
}
final case class Link(values: Seq[LinkValue]) extends jm.headers.Link with RequestResponseHeader {
  import Link.valuesRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ values
  protected def companion = Link

  /** Java API */
  def getValues: Iterable[jm.headers.LinkValue] = values.asJava
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-10.2.2
object Location extends ModeledCompanion[Location]
final case class Location(uri: Uri) extends jm.headers.Location with ResponseHeader {
  def renderValue[R <: Rendering](r: R): r.type = { import UriRendering.UriRenderer; r ~~ uri }
  protected def companion = Location

  /** Java API */
  def getUri: pekko.http.javadsl.model.Uri = uri.asJava
}

// https://tools.ietf.org/html/rfc6454#section-7
object Origin extends ModeledCompanion[Origin] {
  def apply(firstOrigin: HttpOrigin, otherOrigins: HttpOrigin*): Origin = apply(firstOrigin +: otherOrigins)
}
final case class Origin(origins: Seq[HttpOrigin]) extends jm.headers.Origin with RequestHeader
    with SensitiveHttpHeader {

  def renderValue[R <: Rendering](r: R): r.type = if (origins.isEmpty) r ~~ "null" else r ~~ origins
  protected def companion = Origin

  /** Java API */
  def getOrigins: Iterable[jm.headers.HttpOrigin] = origins.asJava
}

/**
 * Typed access to the HTTP Priority field without changing how received headers are stored.
 *
 * @since 2.1.0
 */
object Priority {
  val name: String = "Priority"
  val lowercaseName: String = "priority"
  private val nameAndColonSpaceBytes = (name + ": ").asciiBytes

  /** Creates a Priority header with only the urgency parameter specified. */
  def apply(urgency: Int): Priority = apply(Some(urgency), None)

  /**
   * Creates a Priority header with at least one explicitly specified parameter. Urgency is in the
   * range 0 to 7. An omitted parameter is different from explicitly sending its default value.
   */
  def apply(urgency: Option[Int], incremental: Option[Boolean]): Priority = {
    require(urgency.isDefined || incremental.isDefined, "at least one Priority parameter must be specified")
    require(urgency.forall(n => n >= 0 && n <= 7), "Priority urgency must be between 0 and 7")
    val value =
      (urgency.map(n => s"u=$n").iterator ++
      incremental.map(flag => if (flag) "i" else "i=?0").iterator).mkString(", ")
    new Priority(urgency, incremental, value)
  }

  /**
   * Interprets all Priority fields together, in the supplied model header order. Returns `None`
   * if there is no readable non-empty dictionary. The header collection is unchanged, and the
   * result retains the text of unrecognized dictionary members from those model values.
   */
  def fromHeaders(headers: Seq[HttpHeader]): Option[Priority] =
    fromFields(headers.iterator)

  def parseFromValueString(value: String): Either[List[ErrorInfo], Priority] =
    parseValue(value).toRight(List(ErrorInfo("Expected a non-empty Priority dictionary")))

  /** INTERNAL API: Java bridge. */
  @InternalApi
  private[http] def createJava(
      urgency: util.OptionalInt, incremental: util.Optional[java.lang.Boolean]): Priority =
    apply(
      if (urgency.isPresent) Some(urgency.getAsInt) else None,
      if (incremental.isPresent) Some(incremental.get().booleanValue()) else None)

  /** INTERNAL API: Java bridge. */
  @InternalApi
  private[http] def fromJavaHeaders(headers: Iterable[? <: jm.HttpHeader]): util.Optional[jm.headers.Priority] =
    pekko.util.OptionalUtil.convertOption[jm.headers.Priority, Priority](
      fromFields(scala.jdk.javaapi.CollectionConverters.asScala(headers.iterator())))

  private def fromFields(headers: Iterator[jm.HttpHeader]): Option[Priority] = {
    val values = headers.filter(_.is(lowercaseName)).map(_.value)
    if (values.hasNext) {
      val first = values.next()
      val value = if (values.hasNext) values.mkString(first + ", ", ", ", "") else first
      parseValue(value)
    } else None
  }

  private def parseValue(value: String): Option[Priority] = {
    import StructuredFieldDictionary.{ BooleanMember, IntegerMember }
    StructuredFieldDictionary.parse(value).filter(_.nonEmpty).map { members =>
      val urgency = members.get("u").collect { case IntegerMember(n) if n >= 0 && n <= 7 => n.toInt }
      val incremental = members.get("i").collect { case BooleanMember(flag) => flag }
      // Only outer HTTP whitespace is removed. Keep the dictionary's original member spellings and order.
      new Priority(urgency, incremental, value.trim)
    }
  }
}

/**
 * The end-to-end Priority header (RFC 9218, section 5). The options distinguish an absent hint from
 * an explicitly specified one. This header alone does not configure scheduling.
 *
 * @since 2.1.0
 */
final class Priority private (
    val urgency: Option[Int],
    val incremental: Option[Boolean],
    override val value: String)
    extends jm.headers.Priority with Serializable {

  override def name: String = Priority.name
  override def lowercaseName: String = Priority.lowercaseName
  override def renderInRequests: Boolean = true
  override def renderInResponses: Boolean = true
  override def render[R <: Rendering](r: R): r.type = r ~~ Priority.nameAndColonSpaceBytes ~~ value

  override def getUrgency(): util.OptionalInt = urgency.fold(util.OptionalInt.empty())(util.OptionalInt.of)
  override def getIncremental(): util.Optional[java.lang.Boolean] =
    pekko.util.OptionalUtil.convertOption(incremental.map(flag => java.lang.Boolean.valueOf(flag)))

  override def equals(other: Any): Boolean = other match {
    case that: Priority => value == that.value
    case _              => false
  }
  override def hashCode(): Int = value.hashCode
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-11.7.1
object `Proxy-Authenticate` extends ModeledCompanion[`Proxy-Authenticate`] {
  def apply(first: HttpChallenge, more: HttpChallenge*): `Proxy-Authenticate` = apply(Seq(first +: more: _*))
  implicit val challengesRenderer: Renderer[immutable.Iterable[HttpChallenge]] =
    Renderer.defaultSeqRenderer[HttpChallenge] // cache
}
final case class `Proxy-Authenticate`(challenges: Seq[HttpChallenge]) extends jm.headers.ProxyAuthenticate
    with ResponseHeader {
  require(challenges.nonEmpty, "challenges must not be empty")
  import `Proxy-Authenticate`.challengesRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ challenges
  protected def companion = `Proxy-Authenticate`

  /** Java API */
  def getChallenges: Iterable[jm.headers.HttpChallenge] = challenges.asJava
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-11.7.2
object `Proxy-Authorization` extends ModeledCompanion[`Proxy-Authorization`]
final case class `Proxy-Authorization`(credentials: HttpCredentials) extends jm.headers.ProxyAuthorization
    with RequestHeader with SensitiveHttpHeader {
  def renderValue[R <: Rendering](r: R): r.type = r ~~ credentials
  protected def companion = `Proxy-Authorization`
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-14.2
object Range extends ModeledCompanion[Range] {
  def apply(first: ByteRange, more: ByteRange*): Range = apply(Seq(first +: more: _*))
  def apply(ranges: Seq[ByteRange]): Range = Range(RangeUnits.Bytes, ranges)
  implicit val rangesRenderer: Renderer[immutable.Iterable[ByteRange]] = Renderer.defaultSeqRenderer[ByteRange] // cache
}
final case class Range(rangeUnit: RangeUnit, ranges: Seq[ByteRange]) extends jm.headers.Range
    with RequestHeader {
  require(ranges.nonEmpty, "ranges must not be empty")
  import Range.rangesRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ rangeUnit ~~ '=' ~~ ranges
  protected def companion = Range

  /** Java API */
  def getRanges: Iterable[jm.headers.ByteRange] = ranges.asJava
}

final case class RawHeader(name: String, value: String) extends jm.headers.RawHeader {
  if (name == null) throw new IllegalArgumentException("name must not be null")
  if (value == null) throw new IllegalArgumentException("value must not be null")
  def renderInRequests = true
  def renderInResponses = true
  val lowercaseName = name.toRootLowerCase
  def render[R <: Rendering](r: R): r.type = r ~~ name ~~ ':' ~~ ' ' ~~ value
}
object RawHeader {
  def unapply[H <: HttpHeader](customHeader: H): Option[(String, String)] =
    Some(customHeader.name -> customHeader.value)
}

object `Raw-Request-URI` extends ModeledCompanion[`Raw-Request-URI`] {
  // A request target goes to the wire exactly as given: into the HTTP/1.1 request line, where a space, CR or LF ends
  // the target early and lets whatever follows be read as the protocol, a header or a second request; and character
  // by character truncated to a byte, so that a character outside ASCII lands as its low byte -- '\u010d' is sent
  // as CR. Only visible ASCII (RFC 9112 section 3.2) can be rendered faithfully, so only visible ASCII is accepted.
  private[http] def firstIllegalCharIndex(uri: String): Int = {
    var ix = 0
    while (ix < uri.length && { val c = uri.charAt(ix); c > ' ' && c < '\u007f' }) ix += 1
    if (ix < uri.length) ix else -1
  }
}

/**
 * Carries a request target to send verbatim, in place of the one rendered from the request's `Uri`.
 *
 * The value is written to the wire as given, so it must be a request target that can be sent as it is: non-empty,
 * and consisting of visible ASCII characters only (0x21-0x7E). Anything else -- a space, CR, LF, a control
 * character, a character outside ASCII -- is rejected on construction rather than rendered into the request line.
 * Percent-encode what the target has to carry; the encoded form is sent untouched.
 */
final case class `Raw-Request-URI`(uri: String) extends jm.headers.RawRequestURI with SyntheticHeader {
  require(uri.nonEmpty, "Raw-Request-URI must not be empty")
  require(
    `Raw-Request-URI`.firstIllegalCharIndex(uri) < 0, {
      val ix = `Raw-Request-URI`.firstIllegalCharIndex(uri)
      "Raw-Request-URI may only contain visible ASCII characters (0x21-0x7E), the request target is sent to the " +
      s"wire as given: found U+${"%04X".format(uri.charAt(ix).toInt)} at index $ix"
    })

  def renderValue[R <: Rendering](r: R): r.type = r ~~ uri
  protected def companion = `Raw-Request-URI`
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-10.1.3
object Referer extends ModeledCompanion[Referer]
final case class Referer(uri: Uri) extends jm.headers.Referer with RequestHeader with SensitiveHttpHeader {
  require(uri.fragment.isEmpty, "Referer header URI must not contain a fragment")
  require(uri.authority.userinfo.isEmpty, "Referer header URI must not contain a userinfo component")

  def renderValue[R <: Rendering](r: R): r.type = { import UriRendering.UriRenderer; r ~~ uri }
  protected def companion = Referer

  /** Java API */
  def getUri: pekko.http.javadsl.model.Uri = uri.asJava
}

object `Retry-After` extends ModeledCompanion[`Retry-After`] {
  def apply(delaySeconds: Long): `Retry-After` = apply(RetryAfterDuration(delaySeconds))
  def apply(timestamp: DateTime): `Retry-After` = apply(RetryAfterDateTime(timestamp))
}

final case class `Retry-After`(delaySecondsOrDateTime: RetryAfterParameter) extends jm.headers.RetryAfter
    with ResponseHeader {
  def renderValue[R <: Rendering](r: R): r.type = delaySecondsOrDateTime match {
    case RetryAfterDuration(delay)    => r ~~ delay
    case RetryAfterDateTime(dateTime) => dateTime.renderRfc1123DateTimeString(r)
  }

  protected def companion = `Retry-After`

  /** Java API suppport */
  override protected def delaySeconds(): Option[java.lang.Long] = PartialFunction.condOpt(delaySecondsOrDateTime) {
    case RetryAfterDuration(delay) => Long.box(delay)
  }
  override protected def dateTime(): Option[DateTime] = PartialFunction.condOpt(delaySecondsOrDateTime) {
    case RetryAfterDateTime(dateTime) => dateTime
  }
}

/**
 * INTERNAL API
 */
// https://www.rfc-editor.org/rfc/rfc6455.html#section-4.3
@InternalApi
private[http] object `Sec-WebSocket-Accept` extends ModeledCompanion[`Sec-WebSocket-Accept`] {
  // Defined at https://www.rfc-editor.org/rfc/rfc6455.html#section-4.2.2
  val MagicGuid = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
  private val magicGuidBytes = MagicGuid.asciiBytes

  /** Generates the matching accept header for this key */
  def forKey(key: `Sec-WebSocket-Key`): `Sec-WebSocket-Accept` = {
    val sha1 = MessageDigest.getInstance("sha1")
    sha1.update(key.key.asciiBytes)
    val hash = sha1.digest(magicGuidBytes)
    val acceptKey = Base64.rfc2045().encodeToString(hash, false)
    `Sec-WebSocket-Accept`(acceptKey)
  }
}

/**
 * INTERNAL API
 */
@InternalApi
private[http] final case class `Sec-WebSocket-Accept`(key: String) extends ResponseHeader {
  protected[http] def renderValue[R <: Rendering](r: R): r.type = r ~~ key

  protected def companion = `Sec-WebSocket-Accept`
}

/**
 * INTERNAL API
 */
// https://www.rfc-editor.org/rfc/rfc6455.html#section-4.3
@InternalApi
private[http] object `Sec-WebSocket-Extensions` extends ModeledCompanion[`Sec-WebSocket-Extensions`] {
  private[http] def fromParser(
      extensions: Seq[WebSocketExtension],
      invalidPerMessageDeflateParameterSyntax: Boolean): `Sec-WebSocket-Extensions` = {
    val header = `Sec-WebSocket-Extensions`(extensions)
    header.parserFoundInvalidPerMessageDeflateParameterSyntax = invalidPerMessageDeflateParameterSyntax
    header
  }

  implicit val extensionsRenderer: Renderer[immutable.Iterable[WebSocketExtension]] =
    Renderer.defaultSeqRenderer[WebSocketExtension]
}

/**
 * INTERNAL API
 */
@InternalApi
private[http] final case class `Sec-WebSocket-Extensions`(extensions: Seq[WebSocketExtension])
    extends RequestResponseHeader {
  // Wire provenance belongs to this parsed header, not to its modeled extension values.
  // It is assigned only at construction, before the new header is published.
  private var parserFoundInvalidPerMessageDeflateParameterSyntax = false

  private[http] def invalidPerMessageDeflateParameterSyntax: Boolean =
    parserFoundInvalidPerMessageDeflateParameterSyntax

  def copy(extensions: Seq[WebSocketExtension] = this.extensions): `Sec-WebSocket-Extensions` =
    `Sec-WebSocket-Extensions`.fromParser(
      extensions, (extensions eq this.extensions) && parserFoundInvalidPerMessageDeflateParameterSyntax)

  require(extensions.nonEmpty, "Sec-WebSocket-Extensions.extensions must not be empty")
  import `Sec-WebSocket-Extensions`.extensionsRenderer
  protected[http] def renderValue[R <: Rendering](r: R): r.type = r ~~ extensions
  protected def companion = `Sec-WebSocket-Extensions`
}

// https://www.rfc-editor.org/rfc/rfc6455.html#section-4.3
/**
 * INTERNAL API
 */
@InternalApi
private[http] object `Sec-WebSocket-Key` extends ModeledCompanion[`Sec-WebSocket-Key`] {
  def apply(keyBytes: Array[Byte]): `Sec-WebSocket-Key` = {
    require(keyBytes.length == 16, s"Sec-WebSocket-Key keyBytes must have length 16 but had ${keyBytes.length}")
    `Sec-WebSocket-Key`(Base64.rfc2045().encodeToString(keyBytes, false))
  }
}

/**
 * INTERNAL API
 */
@InternalApi
private[http] final case class `Sec-WebSocket-Key`(key: String) extends RequestHeader {
  protected[http] def renderValue[R <: Rendering](r: R): r.type = r ~~ key

  protected def companion = `Sec-WebSocket-Key`

  /**
   * Checks if the key value is valid according to the WebSocket specification, i.e.
   * if the String is a Base64 representation of 16 bytes.
   */
  def isValid: Boolean =
    // 16 bytes are 22 Base64 characters and two padding characters (RFC 4648 section 4).
    // The strict JDK decoder fails for a character outside the alphabet instead of skipping it.
    key.length == 24 &&
    (try java.util.Base64.getDecoder.decode(key).length == 16
    catch { case _: IllegalArgumentException => false })
}

// https://www.rfc-editor.org/rfc/rfc6455.html#section-4.3
/**
 * INTERNAL API
 */
@InternalApi
private[http] object `Sec-WebSocket-Protocol` extends ModeledCompanion[`Sec-WebSocket-Protocol`] {
  implicit val protocolsRenderer: Renderer[immutable.Iterable[String]] = Renderer.defaultSeqRenderer[String]
}

/**
 * INTERNAL API
 */
@InternalApi
private[http] final case class `Sec-WebSocket-Protocol`(protocols: Seq[String])
    extends jm.headers.SecWebSocketProtocol with RequestResponseHeader {
  require(protocols.nonEmpty, "Sec-WebSocket-Protocol.protocols must not be empty")
  import `Sec-WebSocket-Protocol`.protocolsRenderer
  protected[http] def renderValue[R <: Rendering](r: R): r.type = r ~~ protocols
  protected def companion = `Sec-WebSocket-Protocol`

  /** Java API */
  override def getProtocols: Iterable[String] = protocols.asJava
}

// https://www.rfc-editor.org/rfc/rfc6455.html#section-4.3
/**
 * INTERNAL API
 */
@InternalApi
private[http] object `Sec-WebSocket-Version` extends ModeledCompanion[`Sec-WebSocket-Version`] {
  implicit val versionsRenderer: Renderer[immutable.Iterable[Int]] = Renderer.defaultSeqRenderer[Int]
}

/**
 * INTERNAL API
 */
@InternalApi
private[http] final case class `Sec-WebSocket-Version`(versions: Seq[Int])
    extends RequestResponseHeader {
  require(versions.nonEmpty, "Sec-WebSocket-Version.versions must not be empty")
  require(versions.forall(v => v >= 0 && v <= 255),
    s"Sec-WebSocket-Version.versions must be in the range 0 <= version <= 255 but were $versions")
  import `Sec-WebSocket-Version`.versionsRenderer
  protected[http] def renderValue[R <: Rendering](r: R): r.type = r ~~ versions
  def hasVersion(versionNumber: Int): Boolean = versions contains versionNumber
  protected def companion = `Sec-WebSocket-Version`
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-10.2.4
object Server extends ModeledCompanion[Server] {
  def apply(products: String): Server = apply(ProductVersion.parseMultiple(products))
  def apply(first: ProductVersion, more: ProductVersion*): Server = apply(Seq(first +: more: _*))
  implicit val productsRenderer: Renderer[immutable.Iterable[ProductVersion]] =
    Renderer.seqRenderer[ProductVersion](separator = " ") // cache
}
final case class Server(products: Seq[ProductVersion]) extends jm.headers.Server with ResponseHeader {
  require(products.nonEmpty, "products must not be empty")
  import Server.productsRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ products
  protected def companion = Server

  /** Java API */
  def getProducts: Iterable[jm.headers.ProductVersion] = products.asJava
}

// https://tools.ietf.org/html/rfc6797
object `Strict-Transport-Security` extends ModeledCompanion[`Strict-Transport-Security`] {
  def apply(maxAge: Long, includeSubDomains: Option[Boolean]) =
    new `Strict-Transport-Security`(maxAge, includeSubDomains.getOrElse(false))

  private val maxAges: PartialFunction[StrictTransportSecurityDirective, MaxAge] = { case m: MaxAge => m }
  private val isIncludeSubDomains: StrictTransportSecurityDirective => Boolean = { _ eq IncludeSubDomains }
  def fromDirectives(directives: StrictTransportSecurityDirective*) = {
    val maxAgeDirectives = directives.collect(maxAges)
    if (maxAgeDirectives.size != 1) throw new IllegalArgumentException("exactly one 'max-age' directive required")

    val includeSubDomainsDirectivesCount = directives.count(isIncludeSubDomains)
    if (includeSubDomainsDirectivesCount > 1)
      throw new IllegalArgumentException("at most one 'includeSubDomains' directive allowed")

    new `Strict-Transport-Security`(maxAgeDirectives.head.value, includeSubDomainsDirectivesCount == 1)
  }
}
final case class `Strict-Transport-Security`(
    maxAge: Long, includeSubDomains: Boolean = false) extends jm.headers.StrictTransportSecurity with ResponseHeader {
  def renderValue[R <: Rendering](r: R): r.type = {
    r ~~ "max-age=" ~~ maxAge
    if (includeSubDomains) r ~~ "; includeSubDomains"
    r
  }
  protected def companion = `Strict-Transport-Security`
}

// https://tools.ietf.org/html/rfc6265
object `Set-Cookie` extends ModeledCompanion[`Set-Cookie`]
final case class `Set-Cookie`(cookie: HttpCookie) extends jm.headers.SetCookie with ResponseHeader {
  def renderValue[R <: Rendering](r: R): r.type = r ~~ cookie
  protected def companion = `Set-Cookie`
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-10.1.4
object TE extends ModeledCompanion[TE] {
  def apply(first: TransferEncoding, more: TransferEncoding*): TE = apply(Seq(first +: more: _*))
}
final case class TE(acceptableEncodings: Seq[TransferEncoding]) extends jm.headers.TE with RequestHeader {
  def append(encodings: Seq[TransferEncoding]) = TE(this.acceptableEncodings ++ encodings)
  def renderValue[R <: Rendering](r: R): r.type = r.~~(acceptableEncodings)(`Transfer-Encoding`.encodingsRenderer)
  protected def companion = TE

  /** Java API */
  def getAcceptableEncodings: Iterable[jm.TransferEncoding] = acceptableEncodings.asJava
}

object `Timeout-Access` extends ModeledCompanion[`Timeout-Access`]
final case class `Timeout-Access`(timeoutAccess: pekko.http.scaladsl.TimeoutAccess)
    extends jm.headers.TimeoutAccess with SyntheticHeader {
  def renderValue[R <: Rendering](r: R): r.type = r ~~ timeoutAccess.toString
  protected def companion = `Timeout-Access`
}

/**
 * Model for the synthetic `Tls-Session-Info` header which carries the SSLSession of the connection
 * the message carrying this header was received with.
 *
 * This header will only be added if it enabled in the configuration by setting
 *
 * ```
 * pekko.http.[client|server].parsing.tls-session-info-header = on
 * ```
 */
object `Tls-Session-Info` extends ModeledCompanion[`Tls-Session-Info`]
final case class `Tls-Session-Info`(session: SSLSession) extends jm.headers.TlsSessionInfo with SyntheticHeader
    with ScalaSessionAPI {
  def renderValue[R <: Rendering](r: R): r.type = r ~~ session.toString
  protected def companion = `Tls-Session-Info`

  /** Java API */
  def getSession: SSLSession = session
}

// https://www.rfc-editor.org/rfc/rfc9112.html#section-6.1
object `Transfer-Encoding` extends ModeledCompanion[`Transfer-Encoding`] {
  def apply(first: TransferEncoding, more: TransferEncoding*): `Transfer-Encoding` =
    apply(Seq(first +: more: _*))
  implicit val encodingsRenderer: Renderer[immutable.Iterable[TransferEncoding]] =
    Renderer.defaultSeqRenderer[TransferEncoding] // cache
}
final case class `Transfer-Encoding`(encodings: Seq[TransferEncoding]) extends jm.headers.TransferEncoding
    with RequestResponseHeader {
  require(encodings.nonEmpty, "encodings must not be empty")
  import `Transfer-Encoding`.encodingsRenderer
  def isChunked: Boolean = encodings.last == TransferEncodings.chunked
  def withChunked: `Transfer-Encoding` =
    if (isChunked) this else `Transfer-Encoding`(encodings :+ TransferEncodings.chunked)
  def withChunkedPeeled: Option[`Transfer-Encoding`] =
    if (isChunked) {
      encodings.init match {
        case Nil       => None
        case remaining => Some(`Transfer-Encoding`(remaining))
      }
    } else Some(this)
  def append(encodings: Seq[TransferEncoding]) = `Transfer-Encoding`(this.encodings ++ encodings)
  def renderValue[R <: Rendering](r: R): r.type = r ~~ encodings
  protected def companion = `Transfer-Encoding`

  /** Java API */
  def getEncodings: Iterable[jm.TransferEncoding] = encodings.asJava
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-7.8
object Upgrade extends ModeledCompanion[Upgrade] {
  implicit val protocolsRenderer: Renderer[immutable.Iterable[UpgradeProtocol]] =
    Renderer.defaultSeqRenderer[UpgradeProtocol]
}
final case class Upgrade(protocols: Seq[UpgradeProtocol]) extends jm.headers.Upgrade with RequestResponseHeader {
  import Upgrade.protocolsRenderer
  protected[http] def renderValue[R <: Rendering](r: R): r.type = r ~~ protocols

  protected def companion = Upgrade

  def hasWebSocket: Boolean = protocols.exists(_.name.equalsIgnoreCase("websocket"))

  /** Java API */
  def getProtocols: Iterable[jm.headers.UpgradeProtocol] = protocols.asJava
}

// https://www.rfc-editor.org/rfc/rfc9842#section-2.1
object `Use-As-Dictionary` extends ModeledCompanion[`Use-As-Dictionary`] {
  private[http] val RawType = "raw"
  private val TokenStart = CharPredicate.Alpha ++ '*'
  private val TokenChars = CharacterClasses.tchar ++ ":/"

  private def isToken(value: String): Boolean =
    value.nonEmpty && TokenStart(value.charAt(0)) && TokenChars.matchesAll(value)
}

/**
 * @param matchPattern   the URL pattern of the requests that the dictionary can be used for
 * @param matchDest      the Fetch request destinations that the dictionary can be used for, empty for all of them
 * @param id             an identifier that clients send back in the `Dictionary-ID` header, empty for none
 * @param dictionaryType the format of the dictionary
 */
final case class `Use-As-Dictionary`(
    matchPattern: String,
    matchDest: Seq[String] = Nil,
    id: String = "",
    dictionaryType: String = `Use-As-Dictionary`.RawType) extends jm.headers.UseAsDictionary with ResponseHeader {
  import `Use-As-Dictionary`._
  import `Dictionary-ID`.{ MaxLength, StringChars }
  require(StringChars.matchesAll(matchPattern), "matchPattern must only contain printable ASCII characters")
  require(matchDest.forall(StringChars.matchesAll(_)), "matchDest must only contain printable ASCII characters")
  require(id.length <= MaxLength, s"id must have at most $MaxLength characters, was ${id.length}")
  require(StringChars.matchesAll(id), "id must only contain printable ASCII characters")
  require(isToken(dictionaryType), s"dictionaryType must be a token, was [$dictionaryType]")

  def renderValue[R <: Rendering](r: R): r.type = {
    r ~~ "match=" ~~#! matchPattern
    if (matchDest.nonEmpty) {
      r ~~ ", match-dest=("
      r ~~#! matchDest.head
      matchDest.tail.foreach(dest => r ~~ ' ' ~~#! dest)
      r ~~ ')'
    }
    if (id.nonEmpty) r ~~ ", id=" ~~#! id
    if (dictionaryType != RawType) r ~~ ", type=" ~~ dictionaryType
    r
  }
  protected def companion = `Use-As-Dictionary`

  /** Java API */
  def getMatchPattern: String = matchPattern

  /** Java API */
  def getMatchDest: Iterable[String] = matchDest.asJava

  /** Java API */
  def getId: String = id

  /** Java API */
  def getDictionaryType: String = dictionaryType
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-10.1.5
object `User-Agent` extends ModeledCompanion[`User-Agent`] {
  def apply(products: String): `User-Agent` = apply(ProductVersion.parseMultiple(products))
  def apply(first: ProductVersion, more: ProductVersion*): `User-Agent` = apply(Seq(first +: more: _*))
  implicit val productsRenderer: Renderer[immutable.Iterable[ProductVersion]] =
    Renderer.seqRenderer[ProductVersion](separator = " ") // cache
}
final case class `User-Agent`(products: Seq[ProductVersion]) extends jm.headers.UserAgent with RequestHeader {
  require(products.nonEmpty, "products must not be empty")
  import `User-Agent`.productsRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ products
  protected def companion = `User-Agent`

  /** Java API */
  def getProducts: Iterable[jm.headers.ProductVersion] = products.asJava
}

// https://www.rfc-editor.org/rfc/rfc9110.html#section-11.6.1
object `WWW-Authenticate` extends ModeledCompanion[`WWW-Authenticate`] {
  def apply(first: HttpChallenge, more: HttpChallenge*): `WWW-Authenticate` = apply(Seq(first +: more: _*))
  implicit val challengesRenderer: Renderer[immutable.Iterable[HttpChallenge]] =
    Renderer.defaultSeqRenderer[HttpChallenge] // cache
}
final case class `WWW-Authenticate`(challenges: Seq[HttpChallenge]) extends jm.headers.WWWAuthenticate
    with ResponseHeader {
  require(challenges.nonEmpty, "challenges must not be empty")
  import `WWW-Authenticate`.challengesRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ challenges
  protected def companion = `WWW-Authenticate`

  /** Java API */
  def getChallenges: Iterable[jm.headers.HttpChallenge] = challenges.asJava
}

// https://en.wikipedia.org/wiki/X-Forwarded-For
object `X-Forwarded-For` extends ModeledCompanion[`X-Forwarded-For`] {
  def apply(first: RemoteAddress, more: RemoteAddress*): `X-Forwarded-For` = apply(Seq(first +: more: _*))
  implicit val addressesRenderer: Renderer[immutable.Iterable[RemoteAddress]] = {
    implicit val singleAddressRenderer = RemoteAddress.renderWithoutPort
    Renderer.defaultSeqRenderer[RemoteAddress] // cache
  }
}
final case class `X-Forwarded-For`(addresses: Seq[RemoteAddress]) extends jm.headers.XForwardedFor
    with RequestHeader with SensitiveHttpHeader {
  require(addresses.nonEmpty, "addresses must not be empty")
  import `X-Forwarded-For`.addressesRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ addresses
  protected def companion = `X-Forwarded-For`

  /** Java API */
  def getAddresses: Iterable[jm.RemoteAddress] = addresses.asJava
}

object `X-Forwarded-Host` extends ModeledCompanion[`X-Forwarded-Host`] {
  // keep overly accurate return type for bin compat
  implicit val hostRenderer: UriRendering.HostRenderer.type = UriRendering.HostRenderer // cache
}

/**
 * De-facto standard as per https://developer.mozilla.org/en-US/docs/Web/HTTP/Headers/X-Forwarded-Host
 */
@ApiMayChange
final case class `X-Forwarded-Host`(host: Uri.Host) extends jm.headers.XForwardedHost
    with RequestHeader with SensitiveHttpHeader {
  import `X-Forwarded-Host`.hostRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ host
  protected def companion = `X-Forwarded-Host`

  /** Java API */
  def getHost: jm.Host = host.asJava
}

object `X-Forwarded-Proto` extends ModeledCompanion[`X-Forwarded-Proto`]

/**
 * de-facto standard as per https://developer.mozilla.org/en-US/docs/Web/HTTP/Headers/X-Forwarded-Proto
 */
@ApiMayChange
final case class `X-Forwarded-Proto`(protocol: String) extends jm.headers.XForwardedProto
    with RequestHeader {
  require(protocol.nonEmpty, "protocol must not be empty")
  def renderValue[R <: Rendering](r: R): r.type = r ~~ protocol

  protected def companion = `X-Forwarded-Proto`

  /** Java API */
  def getProtocol: String = protocol
}

object `X-Real-Ip` extends ModeledCompanion[`X-Real-Ip`] {
  implicit val addressRenderer: Renderer[RemoteAddress] = RemoteAddress.renderWithoutPort // cache
}
final case class `X-Real-Ip`(address: RemoteAddress) extends jm.headers.XRealIp
    with RequestHeader with SensitiveHttpHeader {
  import `X-Real-Ip`.addressRenderer
  def renderValue[R <: Rendering](r: R): r.type = r ~~ address
  protected def companion = `X-Real-Ip`
}

@ApiMayChange
object Trailer extends ModeledCompanion[Trailer] {
  private implicit val trailersRenderer: Renderer[immutable.Iterable[String]] =
    Renderer.defaultSeqRenderer[String]

  def apply(values: Seq[String]): Trailer = {
    val clean = values.map(_.trim).filter(_.nonEmpty)
    val (forbidden, allowed) = clean.partition(name => isForbidden(name.toRootLowerCase))
    if (clean.isEmpty)
      throw IllegalHeaderException(
        "Trailer values must not be empty",
        "No valid header names specified")
    else if (forbidden.nonEmpty) {
      val forbiddenInput = forbidden.mkString("[", ", ", "]")
      throw IllegalHeaderException(
        "Trailer values must not contain forbidden header names",
        s"Trailer contained $forbiddenInput")
    } else new Trailer(allowed)
  }

  /**
   * Non-exhaustive set of field names that Pekko HTTP disallows in the `Trailer` header.
   * See <a href="https://www.rfc-editor.org/rfc/rfc9110.html#section-6.5.1">RFC 9110, Section 6.5.1</a> for the general limitations on trailers.
   */
  private val isForbidden: Set[String] =
    Set(
      Trailer,
      // Framing
      `Transfer-Encoding`,
      `Content-Length`,
      // Routing
      Host,
      // Modifiers
      Expect,
      Range,
      `If-Match`,
      `If-None-Match`,
      `If-Modified-Since`,
      `If-Unmodified-Since`,
      `Cache-Control`,
      TE,
      // Auth and cookies
      Authorization,
      `Proxy-Authorization`,
      `Cookie`,
      `Set-Cookie`,
      // Response control
      `WWW-Authenticate`,
      Age,
      // Payload processing
      `Content-Encoding`,
      `Content-Type`,
      `Content-Range`).map(_.lowercaseName)
}

/**
 * The `Trailer` header lists fields that the sender expects to include in the trailer section.
 * See <a href="https://www.rfc-editor.org/rfc/rfc9110.html#section-6.6.2">RFC 9110, Section 6.6.2</a>.
 *
 * @since 1.3.0
 */
@ApiMayChange
final case class Trailer private (values: Seq[String]) extends jm.headers.Trailer with RequestResponseHeader {
  require(values.nonEmpty, "Trailer values must not be empty")
  import Trailer.trailersRenderer
  def getTrailers: Iterable[String] = values.asJava
  protected[http] def renderValue[R <: Rendering](r: R): r.type = r ~~ values
  protected def companion: ModeledCompanion[Trailer] = Trailer
}
