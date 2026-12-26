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

import scala.annotation.{ tailrec, varargs }

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.http.impl.util._
import pekko.http.javadsl.{ model => jm }

sealed trait CacheDirective extends Renderable with jm.headers.CacheDirective {
  def value: String
}

object CacheDirective {
  sealed trait RequestDirective extends CacheDirective
  sealed trait ResponseDirective extends CacheDirective

  final case class CustomCacheDirective(name: String, content: Option[String])
      extends RequestDirective with ResponseDirective with ValueRenderable {
    def render[R <: Rendering](r: R): r.type = content match {
      case Some(s) => r ~~ name ~~ '=' ~~# s
      case None    => r ~~ name
    }
  }

  def custom(name: String, content: Option[String]): RequestDirective with ResponseDirective =
    CustomCacheDirective(name, content)

  sealed abstract class FieldNamesDirective extends Product with ValueRenderable {
    def fieldNames: Seq[String]
    final def render[R <: Rendering](r: R): r.type =
      if (fieldNames.nonEmpty) {
        r ~~ productPrefix ~~ '=' ~~ '"'
        @tailrec def rec(i: Int = 0): r.type =
          if (i < fieldNames.length) {
            if (i > 0) r ~~ ','
            r.putEscaped(fieldNames(i))
            rec(i + 1)
          } else r ~~ '"'
        rec()
      } else r ~~ productPrefix
  }
}

object CacheDirectives {
  import CacheDirective._

  // RFC 9111 section 1.2.2: delta-seconds is a non-negative integer. A computed value can be negative, for example the
  // remaining lifetime of an entry that has expired. No time is left then, so it is rendered as 0.
  private def renderDeltaSeconds(r: Rendering, name: String, deltaSeconds: Long): r.type =
    r ~~ name ~~ '=' ~~ math.max(0L, deltaSeconds)

  /**
   * For a fuller description of the use case, see
   * https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.1.1 and
   * https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.2.1
   */
  final case class `max-age`(deltaSeconds: Long) extends RequestDirective with ResponseDirective with ValueRenderable {
    def render[R <: Rendering](r: R): r.type = renderDeltaSeconds(r, productPrefix, deltaSeconds)
  }

  /**
   * For a fuller description of the use case, see
   * https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.1.2
   */
  final case class `max-stale`(deltaSeconds: Option[Long]) extends RequestDirective with ValueRenderable {
    def render[R <: Rendering](r: R): r.type = deltaSeconds match {
      case Some(s) => renderDeltaSeconds(r, productPrefix, s)
      case None    => r ~~ productPrefix
    }
  }

  /**
   * For a fuller description of the use case, see
   * https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.1.3
   */
  final case class `min-fresh`(deltaSeconds: Long) extends RequestDirective with ValueRenderable {
    def render[R <: Rendering](r: R): r.type = renderDeltaSeconds(r, productPrefix, deltaSeconds)
  }

  /**
   * For a fuller description of the use case, see
   * https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.1.4
   */
  case object `no-cache` extends SingletonValueRenderable with RequestDirective with ResponseDirective {
    def apply(firstFieldName: String, otherFieldNames: String*): `no-cache` =
      new `no-cache`(firstFieldName +: otherFieldNames.toList)
  }

  /**
   * For a fuller description of the use case, see
   * https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.1.5 and
   * https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.2.5
   */
  case object `no-store` extends SingletonValueRenderable with RequestDirective with ResponseDirective

  /**
   * For a fuller description of the use case, see
   * https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.1.6 and
   * https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.2.6
   */
  case object `no-transform` extends SingletonValueRenderable with RequestDirective with ResponseDirective

  /**
   * For a fuller description of the use case, see
   * https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.1.7
   */
  case object `only-if-cached` extends SingletonValueRenderable with RequestDirective

  /**
   * For a fuller description of the use case, see
   * https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.2.2
   */
  case object `must-revalidate` extends SingletonValueRenderable with ResponseDirective

  /**
   * For a fuller description of the use case, see
   * https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.2.4
   */
  final case class `no-cache`(fieldNames: Seq[String]) extends FieldNamesDirective with ResponseDirective

  /**
   * For a fuller description of the use case, see
   * https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.2.9
   */
  case object `public` extends SingletonValueRenderable with ResponseDirective

  /** Java API */
  def getPublic: ResponseDirective = `public`

  /**
   * For a fuller description of the use case, see
   * https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.2.7
   */
  final case class `private`(fieldNames: Seq[String]) extends FieldNamesDirective with ResponseDirective
  object `private` {
    def apply(): `private` = new `private`(Seq.empty)
    def apply(firstFieldName: String, otherFieldNames: String*): `private` =
      new `private`(firstFieldName +: otherFieldNames)
  }

  /** Java API */
  @varargs def createPrivate(fieldNames: String*): ResponseDirective = new `private`(Seq(fieldNames: _*))

  /**
   * For a fuller description of the use case, see
   * https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.2.8
   */
  case object `proxy-revalidate` extends SingletonValueRenderable with ResponseDirective

  /**
   * For a fuller description of the use case, see
   * https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.2.10
   */
  final case class `s-maxage`(deltaSeconds: Long) extends ResponseDirective with ValueRenderable {
    def render[R <: Rendering](r: R): r.type = renderDeltaSeconds(r, productPrefix, deltaSeconds)
  }

  /** https://tools.ietf.org/html/rfc8246 */
  @ApiMayChange
  case object immutableDirective extends SingletonValueRenderable with ResponseDirective {
    private val valueBytes = "immutable".asciiBytes
    override def render[R <: Rendering](r: R): r.type = r ~~ valueBytes
  }

  /** Java API */
  def getImmutable: ResponseDirective = immutableDirective
}
