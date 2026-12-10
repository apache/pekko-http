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

package org.apache.pekko.http.scaladsl.model.headers

import java.util.{ Locale, Optional }

import scala.annotation.tailrec
import scala.jdk.OptionConverters._

import org.parboiled2.CharPredicate

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.impl.model.parser.CharacterClasses
import pekko.http.impl.util.JavaMapping.Implicits._
import pekko.http.impl.util._
import pekko.http.javadsl.{ model => jm }
import pekko.http.scaladsl.model.UriRendering.UriRenderer
import pekko.http.scaladsl.model._

final case class LinkValue(uri: Uri, params: Seq[LinkParam]) extends jm.headers.LinkValue
    with ValueRenderable {
  def render[R <: Rendering](r: R): r.type = {
    r ~~ '<' ~~ uri ~~ '>'
    renderParams(r, params)
  }

  @tailrec
  private def renderParams[R <: Rendering](r: R, values: Seq[LinkParam]): r.type = values match {
    case head :: tail =>
      renderParam(r, head, tail.nonEmpty)
      renderParams(r, tail)
    case Nil                            => r
    case indexed: IndexedSeq[LinkParam] =>
      val last = indexed.length - 1
      var i = 0
      while (i <= last) {
        renderParam(r, indexed(i), i < last)
        i += 1
      }
      r
    case _ =>
      val remaining = values.iterator
      while (remaining.hasNext) {
        val param = remaining.next()
        renderParam(r, param, param.isInstanceOf[LinkParams.`type`] && remaining.hasNext)
      }
      r
  }

  private def renderParam[R <: Rendering](r: R, param: LinkParam, hasFollowingParam: Boolean): r.type = {
    r ~~ "; "
    if (hasFollowingParam) {
      // The legacy unquoted media-type grammar can consume the next parameter's semicolon.
      param match {
        case p: LinkParams.`type` => r ~~ "type=\"" ~~ p.mediaType.value ~~ '"'
        case _                    => param.render(r)
      }
    } else param.render(r)
  }

  def getUri: jm.Uri = uri.asJava
  def getParams: java.lang.Iterable[jm.headers.LinkParam] = params.asJava
}

object LinkValue {
  def apply(uri: Uri, firstParam: LinkParam, otherParams: LinkParam*): LinkValue = apply(uri, firstParam +: otherParams)
}

sealed abstract class LinkParam extends jm.headers.LinkParam with ToStringRenderable {
  val key: String = getClass.getSimpleName
  def value: AnyRef
}
object LinkParam {
  implicit val paramsRenderer: Renderer[Seq[LinkParam]] = Renderer.seqRenderer(separator = "; ")
}

object LinkParams {

  /**
   * The Scala type of an extension target attribute.
   *
   * @since 2.1.0
   */
  type Extension = LinkExtensionParam

  // Include ':' so URI-valued relations are quoted (see https://www.rfc-editor.org/rfc/rfc8288.html#section-3.3).
  // The earlier RFC 5988 quoted-form guidance did not list ':'; see https://www.rfc-editor.org/rfc/rfc9110.html#section-5.6.2 for tokens.
  private val reserved = CharPredicate(" ,;:")
  private val standardNames = Set("rel", "anchor", "rev", "hreflang", "media", "title", "title*", "type")
  // RFC 9110 §5.6.4: obs-text is opaque octets; quoted-pair can represent ASCII quote and backslash.
  private val extensionValueChars = CharPredicate(CharacterClasses.HTAB, ' ' to '~', '\u0080' to '\u00ff')

  // A few convenience rels
  val next = rel("next")
  val prev = rel("prev")
  val first = rel("first")
  val last = rel("last")
  val blockedBy = rel("blocked-by")

  /**
   * Creates an extension attribute without a value.
   * @since 2.1.0
   */
  def extension(name: String): Extension = LinkExtensionParamImpl(validateExtensionName(name), None)

  /**
   * Creates an extension attribute with the given unquoted value.
   * The value must be representable in an HTTP quoted string, without charset conversion.
   * This factory does not encode or decode RFC 8187 extended values.
   * @since 2.1.0
   */
  def extension(name: String, value: String): Extension = {
    require(isExtensionValue(value), "Link extension value must be representable in an HTTP quoted string")
    LinkExtensionParamImpl(validateExtensionName(name), Some(value))
  }

  /** INTERNAL API: the name has matched a token. Return None to retain the parser's raw-header fallback. */
  @InternalApi private[http] def parseExtension(name: String, value: Option[String]): Option[LinkParam] = {
    val normalized = name.toLowerCase(Locale.ROOT)
    if (!standardNames.contains(normalized) && value.forall(isExtensionValue))
      Some(LinkExtensionParamImpl(normalized, value))
    else None
  }

  private def isExtensionValue(value: String): Boolean =
    value != null && extensionValueChars.matchesAll(value)

  private def validateExtensionName(name: String): String = {
    require(name != null && name.nonEmpty && CharacterClasses.tchar.matchesAll(name),
      "Link extension name must be a token")
    val normalized = name.toLowerCase(Locale.ROOT)
    require(!standardNames.contains(normalized), "Use the typed factory for a standard Link parameter")
    normalized
  }

  /**
   * This can be either a bare word, an absolute URI, or a quoted, space-separated string of zero-or-more of either
   * in the model.
   *
   * The wire format requires one or more relation types, with non-token values quoted.
   * See https://www.rfc-editor.org/rfc/rfc8288.html#section-3.3.
   */
  final case class rel(value: String) extends LinkParam {
    def render[R <: Rendering](r: R): r.type = {
      r ~~ "rel="
      if (reserved.matchesAny(value)) r ~~ '"' ~~ value ~~ '"' else r ~~ value
    }
  }

  /**
   * For a more detailed breakdown of the anchor link parameter, see
   * https://www.rfc-editor.org/rfc/rfc8288.html#section-3.2
   */
  final case class anchor(uri: Uri) extends LinkParam {
    def value: AnyRef = uri

    def render[R <: Rendering](r: R): r.type = r ~~ "anchor=\"" ~~ uri ~~ '"'
  }

  /**
   * The legacy reverse relation parameter from https://www.rfc-editor.org/rfc/rfc5988.html#section-5.3.
   * Its use is deprecated; see https://www.rfc-editor.org/rfc/rfc8288.html#section-3.3.
   */
  final case class rev(value: String) extends LinkParam {
    def render[R <: Rendering](r: R): r.type = {
      r ~~ "rev="
      if (reserved.matchesAny(value)) r ~~ '"' ~~ value ~~ '"' else r ~~ value
    }
  }

  /**
   * A language hint for the link target. See https://www.rfc-editor.org/rfc/rfc8288.html#section-3.4.1.
   */
  final case class hreflang(lang: Language) extends LinkParam {
    def value: AnyRef = lang

    def render[R <: Rendering](r: R): r.type = r ~~ "hreflang=" ~~ lang
  }

  /**
   * The intended medium or media for the link target. See https://www.rfc-editor.org/rfc/rfc8288.html#section-3.4.1.
   * Values that are not HTTP tokens are rendered as quoted strings.
   */
  final case class media(desc: String) extends LinkParam {
    def value: AnyRef = desc

    def render[R <: Rendering](r: R): r.type = r ~~ "media=" ~~# desc
  }

  /**
   * A human-readable title for the link target. See https://www.rfc-editor.org/rfc/rfc8288.html#section-3.4.1.
   */
  final case class title(title: String) extends LinkParam {
    def value: AnyRef = title

    def render[R <: Rendering](r: R): r.type = r ~~ "title=" ~~#! title
  }

  /**
   * An extended title for the link target. See https://www.rfc-editor.org/rfc/rfc8288.html#section-3.4.1.
   */
  final case class `title*`(title: String) extends LinkParam {
    def value: AnyRef = title

    def render[R <: Rendering](r: R): r.type = {
      r ~~ "title*="
      if (reserved.matchesAny(title)) r ~~ '"' ~~ title ~~ '"' else r ~~ title
    }
  }

  /**
   * A media type hint for the link target. See https://www.rfc-editor.org/rfc/rfc8288.html#section-3.4.1.
   */
  final case class `type`(mediaType: MediaType) extends LinkParam {
    def value: AnyRef = mediaType

    def render[R <: Rendering](r: R): r.type = {
      r ~~ "type="
      if (reserved.matchesAny(mediaType.value)) r ~~ '"' ~~ mediaType.value ~~ '"' else r ~~ mediaType.value
    }
  }
}

// Keep these types at the same nesting level as their sealed parents for Scala 3 child discovery.
/**
 * An extension target attribute of a `Link` header.
 *
 * A parameter without a value has `valueOption == None`, while an explicitly empty value is `Some("")`.
 * The `key` is normalized to lowercase; the value is not case-folded.
 * The untyped `LinkParam.value` accessor returns an empty string for a valueless attribute.
 *
 * @since 2.1.0
 */
sealed abstract class LinkExtensionParam extends LinkParam with jm.headers.LinkParam.Extension {
  def valueOption: Option[String]

  final override def value: AnyRef = valueOption.getOrElse("")

  /** Java API: an absent value is distinct from an explicitly empty value. */
  final override def getExtensionValueOption(): Optional[String] = valueOption.toJava
}

private final case class LinkExtensionParamImpl(override val key: String, valueOption: Option[String])
    extends LinkExtensionParam {
  override def render[R <: Rendering](r: R): r.type = {
    r ~~ key
    valueOption match {
      case Some(s) => r ~~ '=' ~~# s
      case None    => r
    }
  }
}
