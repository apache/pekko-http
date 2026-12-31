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

package org.apache.pekko.http.scaladsl.server

import org.apache.pekko
import pekko.http.impl.util.CharUtils.equalsAsciiCaseInsensitive
import pekko.http.scaladsl.model
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.HttpCharsets.`UTF-8`
import pekko.http.scaladsl.model.headers._

final class MediaTypeNegotiator(requestHeaders: Seq[HttpHeader]) {

  /**
   * The media-ranges accepted by the client according to the given request headers, sorted by
   * 1. increasing generality (i.e. most specific first)
   * 2. decreasing q-value (only for ranges targeting a single MediaType)
   * 3. order of appearance in the `Accept` header(s)
   */
  val acceptedMediaRanges: List[MediaRange] =
    (for {
      case Accept(mediaRanges) <- requestHeaders
      range <- mediaRanges
    } yield range).sortBy { // `sortBy` is stable, i.e. upholds the original order on identical weights
      case x if x.isWildcard   => (2, -x.params.size, -x.qValue)
      case one: MediaRange.One => (0, -one.params.size, -one.qValue) // most specific, needs to come first
      case range               => (1, -range.params.size, -range.qValue) // simple range like `image/*`
    }.toList

  /**
   * Returns the q-value that the client (implicitly or explicitly) attaches to the given media-type.
   * See RFC 9110 sections 5.6.6 and 12.5.1.
   */
  def qValueFor(mediaType: MediaType): Float =
    acceptedMediaRanges match {
      case Nil => 1.0f
      case x   => x.collectFirst { case r if MediaRange.Negotiation.matches(r, mediaType) => r.qValue }.getOrElse(0f)
    }

  /**
   * Determines whether the given [[pekko.http.scaladsl.model.MediaType]] is accepted by the client.
   */
  def isAccepted(mediaType: MediaType): Boolean = qValueFor(mediaType) > 0f
}

final class CharsetNegotiator(requestHeaders: Seq[HttpHeader]) {

  /**
   * The charset-ranges accepted by the client according to given request headers, sorted by
   * 1. increasing generality (i.e. most specific first)
   * 2. decreasing q-value (only for ranges targeting a single HttpCharset)
   * 3. order of appearance in the `Accept-Charset` header(s)
   */
  val acceptedCharsetRanges: List[HttpCharsetRange] =
    (for {
      case `Accept-Charset`(charsetRanges) <- requestHeaders
      range <- charsetRanges
    } yield range).sortBy { // `sortBy` is stable, i.e. upholds the original order on identical keys
      case _: HttpCharsetRange.`*` => 1f // most general, needs to come last
      case x                       => -x.qValue // all others come first
    }.toList

  /**
   * Returns the q-value that the client (implicitly or explicitly) attaches to the given charset.
   * See RFC 9110 sections 12.4.2 and 12.5.2.
   */
  def qValueFor(charset: HttpCharset): Float =
    acceptedCharsetRanges match {
      case Nil => 1.0f
      case x   => x.collectFirst { case r if r.matches(charset) => r.qValue }.getOrElse(0f)
    }

  /**
   * Determines whether the given charset is accepted by the client.
   */
  def isAccepted(charset: HttpCharset): Boolean = qValueFor(charset) > 0f

  /**
   * Picks the highest-ranked acceptable charset. A wildcard applies only to charsets not named
   * by the client; on equal quality a named charset wins. With no preferences or when selecting
   * via a wildcard, prefer UTF-8 and then other standard JVM charsets. Returns `None` if no
   * charset can be selected.
   *
   * See https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.2.
   */
  def pickBest: Option[HttpCharset] =
    acceptedCharsetRanges match {
      case Nil    => Some(`UTF-8`)
      case ranges =>
        val bestNamed = ranges.collectFirst { case named: HttpCharsetRange.One if named.qValue > 0f => named }
        val bestNamedQuality = bestNamed.fold(0f)(_.qValue)
        val wildcardWins = bestNamedQuality < 1f &&
          ranges
            .collectFirst { case HttpCharsetRange.`*`(q) => q }
            .exists(_ > bestNamedQuality)
        if (wildcardWins)
          Iterator(`UTF-8`, HttpCharsets.`UTF-16`, HttpCharsets.`UTF-16BE`, HttpCharsets.`UTF-16LE`,
            HttpCharsets.`ISO-8859-1`, HttpCharsets.`US-ASCII`).find { charset =>
            !ranges.exists {
              case named: HttpCharsetRange.One => named.matches(charset)
              case _                           => false
            }
          }.orElse(bestNamed.map(_.charset))
        else bestNamed.map(_.charset)
    }

  /**
   * Picks a charset from the alternatives supported by the application, in preference order.
   *
   * A named charset uses its own quality, even when it is zero; a wildcard only applies to
   * unmentioned charsets. If qualities are equal, a named charset wins over a wildcard, then the
   * first alternative wins. If there are no charset preferences, the first alternative is used.
   * Returns `None` if there is no acceptable alternative. Matching uses the same modeled names
   * as [[qValueFor]].
   *
   * This method does not affect the default charset selection of Pekko HTTP marshallers.
   *
   * @since 2.1.0
   */
  def pickCharset(alternatives: Seq[HttpCharset]): Option[HttpCharset] =
    if (acceptedCharsetRanges.isEmpty) alternatives.headOption
    else {
      val candidates = alternatives.iterator
      var best = Option.empty[HttpCharset]
      var bestQuality = 0f
      var bestNamed = false
      while ((bestQuality < 1f || !bestNamed) && candidates.hasNext) {
        val candidate = candidates.next()
        acceptedCharsetRanges.find(_.matches(candidate)) match {
          case Some(range) if range.qValue > 0f =>
            val named = range.isInstanceOf[HttpCharsetRange.One]
            val quality = range.qValue
            if (quality > bestQuality || (quality == bestQuality && named && !bestNamed)) {
              best = Some(candidate)
              bestQuality = quality
              bestNamed = named
            }
          case _ =>
        }
      }
      best
    }
}

final class ContentNegotiator(requestHeaders: Seq[HttpHeader]) {
  import ContentNegotiator.Alternative

  val mtn = new MediaTypeNegotiator(requestHeaders)
  val csn = new CharsetNegotiator(requestHeaders)

  def qValueFor(alternative: Alternative): Float =
    alternative match {
      case Alternative.ContentType(ct: ContentType.NonBinary) =>
        math.min(mtn.qValueFor(ct.mediaType), csn.qValueFor(ct.charset))
      case x => mtn.qValueFor(x.mediaType)
    }

  private final class CharsetMediaRange(val range: MediaRange, val charsets: List[String], val quality: Float)

  private def isCharsetParameter(name: String): Boolean =
    equalsAsciiCaseInsensitive(name, "charset")

  private def charsetName(name: String): String =
    HttpCharsets.getForKeyCaseInsensitive(name).fold(name)(_.value)

  private lazy val charsetMediaRanges: Option[List[CharsetMediaRange]] = {
    val ranges = mtn.acceptedMediaRanges
    if (ranges.exists { range =>
        val params = range.params
        params.nonEmpty && params.keysIterator.exists(isCharsetParameter)
      })
      Some(ranges.map { range =>
        val params = range.params
        val charsets = params.iterator.collect { case (name, value) if isCharsetParameter(name) => charsetName(value) }
          .toList
        // Keep the original precedence. For a wildcard, test the non-charset parameters with the existing matcher.
        val mediaRange =
          if (charsets.isEmpty || range.isInstanceOf[MediaRange.One]) range
          else range.withParams(params.filterNot { case (name, _) => isCharsetParameter(name) })
        new CharsetMediaRange(mediaRange, charsets, range.qValue)
      })
    else None
  }

  private def matchingCharsetRange(
      mediaType: MediaType,
      declaredCharset: HttpCharset,
      ranges: List[CharsetMediaRange]): Option[CharsetMediaRange] = {
    // Accept values are normalized via charsetName, so normalize the declared name the same way.
    def matchesCharset(name: String): Boolean =
      equalsAsciiCaseInsensitive(name, declaredCharset.value) ||
      equalsAsciiCaseInsensitive(name, charsetName(declaredCharset.value)) ||
      declaredCharset.aliases.exists(alias => equalsAsciiCaseInsensitive(name, charsetName(alias)))
    ranges.find { entry =>
      MediaRange.Negotiation.matches(entry.range, mediaType) && entry.charsets.forall(matchesCharset)
    }
  }

  /**
   * Picks the best of the given content alternatives given the preferences
   * the client indicated in the request's `Accept` and `Accept-Charset` headers.
   * See RFC 9110 sections 12.5.1 and 12.5.2 for the request header semantics.
   *
   * If there are several best alternatives that the client has equal preference for
   * the order of the given alternatives is used as a tie breaker (first one wins).
   *
   * If none of the given alternatives is acceptable to the client the methods return `None`.
   */
  def pickContentType(alternatives: List[Alternative]): Option[ContentType] = {
    lazy val openCharset = csn.pickBest
    charsetMediaRanges match {
      case None =>
        alternatives
          .map(alt => alt -> qValueFor(alt))
          .sortBy(-_._2)
          .iterator
          .collect { case (alt, q) if q > 0f => alt }
          .flatMap {
            case Alternative.ContentType(ct) => Some(ct)
            case Alternative.MediaType(mt)   => openCharset.map(mt.withCharset)
          }
          .nextOption()
      case Some(ranges) =>
        // Rank by Accept charset-parameter quality first, while preserving compatibility with qValueFor
        // so an otherwise-acceptable fixed-charset alternative is not turned into a 406 unless an
        // applicable Accept range explicitly excludes it with q=0.
        alternatives
          .flatMap { alt =>
            val baseQuality = qValueFor(alt)
            alt match {
              case Alternative.ContentType(ct: ContentType.WithCharset) =>
                matchingCharsetRange(ct.mediaType, ct.charset, ranges) match {
                  case Some(matched) if matched.quality == 0f => None
                  case matchedOpt                             =>
                    val mediaQuality = matchedOpt.fold(0f)(_.quality)
                    val charsetQuality = math.min(mediaQuality, csn.qValueFor(ct.charset))
                    if (charsetQuality > 0f || baseQuality > 0f) Some((alt, charsetQuality, baseQuality))
                    else None
                }
              case _ =>
                if (baseQuality > 0f) Some((alt, baseQuality, baseQuality)) else None
            }
          }
          .sortBy { case (_, charsetQuality, baseQuality) => (-charsetQuality, -baseQuality) }
          .iterator
          .flatMap {
            case (Alternative.ContentType(ct), _, _) => Some(ct)
            case (Alternative.MediaType(mt), _, _)   => openCharset.map(mt.withCharset)
          }
          .nextOption()
    }
  }
}

object ContentNegotiator {
  sealed trait Alternative {
    def mediaType: MediaType
    def format: String
  }
  object Alternative {
    implicit def apply(contentType: model.ContentType): ContentType = ContentType(contentType)
    implicit def apply(mediaType: model.MediaType): Alternative =
      mediaType match {
        case x: model.MediaType.Binary           => ContentType(x)
        case x: model.MediaType.WithFixedCharset => ContentType(x)
        case x: model.MediaType.WithOpenCharset  => MediaType(x)
      }

    final case class ContentType(contentType: model.ContentType) extends Alternative {
      def mediaType = contentType.mediaType
      def format = contentType.toString
    }
    final case class MediaType(mediaType: model.MediaType.WithOpenCharset) extends Alternative {
      def format = mediaType.toString
    }
  }

  def apply(requestHeaders: Seq[HttpHeader]) = new ContentNegotiator(requestHeaders)
}

final class EncodingNegotiator(requestHeaders: Seq[HttpHeader]) {

  /**
   * The encoding-ranges accepted by the client according to given request headers, sorted by
   * 1. increasing generality (i.e. most specific first)
   * 2. decreasing q-value (only for ranges targeting a single HttpEncoding)
   * 3. order of appearance in the `Accept-Encoding` header(s)
   */
  val acceptedEncodingRanges: List[HttpEncodingRange] =
    (for {
      case `Accept-Encoding`(encodingRanges) <- requestHeaders
      range <- encodingRanges
    } yield range).sortBy { // `sortBy` is stable, i.e. upholds the original order on identical keys
      case _: HttpEncodingRange.`*` => 1f // most general, needs to come last
      case x                        => -x.qValue // all others come first
    }.toList

  private lazy val hasAcceptEncoding = requestHeaders.exists(_.isInstanceOf[`Accept-Encoding`])

  /**
   * Returns the q-value that the client (implicitly or explicitly) attaches to the given encoding.
   * See RFC 9110 sections 12.4.2 and 12.5.3.
   */
  def qValueFor(encoding: HttpEncoding): Float =
    acceptedEncodingRanges match {
      case Nil if encoding != HttpEncodings.identity && hasAcceptEncoding =>
        0.0f // An explicitly empty field accepts no content coding (RFC 9110, section 12.5.3).
      case Nil => 1.0f
      case x   => x.collectFirst { case r if r.matches(encoding) => r.qValue }.getOrElse(0f)
    }

  /**
   * Determines whether the given encoding is accepted by the client.
   * Identity is acceptable unless excluded explicitly or through a wildcard (RFC 9110 section 12.5.3).
   * This default does not raise the quality used for ranking encodings.
   */
  def isAccepted(encoding: HttpEncoding): Boolean =
    qValueFor(encoding) > 0f || acceptsImplicitIdentity(encoding)

  private def acceptsImplicitIdentity(encoding: HttpEncoding): Boolean =
    encoding.value.equalsIgnoreCase(HttpEncodings.identity.value) && !hasMatchingFor(encoding)

  /**
   * Determines whether the request has an `Accept-Encoding` clause matching the given encoding.
   */
  def hasMatchingFor(encoding: HttpEncoding): Boolean =
    acceptedEncodingRanges.exists(_.matches(encoding))

  /**
   * Picks the best of the given encoding alternatives given the preferences
   * the client indicated in the request's `Accept-Encoding` headers.
   * See https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.3.
   *
   * If there are several best encoding alternatives that the client has equal preference for
   * the order of the given alternatives is used as a tie breaker (first one wins).
   *
   * If no alternative has positive quality, fall back to an offered `identity` unless excluded
   * by the client. Return `None` when none of the offered alternatives is acceptable.
   */
  def pickEncoding(alternatives: List[HttpEncoding]): Option[HttpEncoding] =
    pickRankedEncoding(alternatives).orElse(alternatives.find(acceptsImplicitIdentity))

  /** INTERNAL API: CodingDirectives passes through implicit identity without invoking an encoder. */
  @pekko.annotation.InternalApi
  private[server] def pickRankedEncoding(alternatives: List[HttpEncoding]): Option[HttpEncoding] =
    alternatives
      .map(alt => alt -> qValueFor(alt))
      .sortBy(-_._2)
      .collectFirst { case (alt, q) if q > 0f => alt }
}

object EncodingNegotiator {
  def apply(requestHeaders: Seq[HttpHeader]) = new EncodingNegotiator(requestHeaders)
}

final class LanguageNegotiator(requestHeaders: Seq[HttpHeader]) {

  /**
   * The language-ranges accepted by the client according to given request headers, sorted by
   * 1. increasing generality (i.e. most specific first)
   * 2. decreasing q-value (only for ranges targeting a single Language)
   * 3. order of appearance in the `Accept-Language` header(s)
   */
  val acceptedLanguageRanges: List[LanguageRange] =
    (for {
      case `Accept-Language`(languageRanges) <- requestHeaders
      range <- languageRanges
    } yield range).sortBy { // `sortBy` is stable, i.e. upholds the original order on identical keys
      case _: LanguageRange.`*` => 1f // most general, needs to come last
      case x                    => -(2 * x.subTags.size + x.qValue) // more subtags -> more specific -> go first
    }.toList

  /**
   * Returns the q-value that the client (implicitly or explicitly) attaches to the given language.
   * See RFC 9110 sections 12.4.2 and 12.5.4.
   */
  def qValueFor(language: Language): Float =
    acceptedLanguageRanges match {
      case Nil => 1.0f
      case x   => x.collectFirst { case r if r.matches(language) => r.qValue }.getOrElse(0f)
    }

  /**
   * Determines whether the given language is accepted by the client.
   */
  def isAccepted(language: Language): Boolean = qValueFor(language) > 0f

  /**
   * Picks the best of the given language alternatives given the preferences
   * the client indicated in the request's `Accept-Language` headers.
   * See https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.4.
   *
   * If there are several best language alternatives that the client has equal preference for
   * the order of the given alternatives is used as a tie breaker (first one wins).
   *
   * If none of the given alternatives is acceptable to the client the methods return `None`.
   */
  def pickLanguage(alternatives: List[Language]): Option[Language] =
    alternatives
      .map(alt => alt -> qValueFor(alt))
      .sortBy(-_._2)
      .collectFirst { case (alt, q) if q > 0f => alt }
}

object LanguageNegotiator {
  def apply(requestHeaders: Seq[HttpHeader]) = new LanguageNegotiator(requestHeaders)
}
