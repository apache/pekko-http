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

import java.util.{ Optional, OptionalLong }

import scala.jdk.OptionConverters._

import org.parboiled2.CharPredicate

import org.apache.pekko
import pekko.http.impl.model.parser.CharacterClasses
import pekko.http.impl.util.JavaMapping.Implicits._
import pekko.http.impl.util._
import pekko.http.javadsl.{ model => jm }
import pekko.http.scaladsl.model.DateTime

/**
 * for a full definition of the http cookie header fields, see
 * http://tools.ietf.org/html/rfc6265
 * This class is sealed abstract to prevent generation of default apply method in companion
 */
sealed abstract case class HttpCookiePair private (
    name: String,
    value: String) extends jm.headers.HttpCookiePair with ToStringRenderable {

  def render[R <: Rendering](r: R): r.type = r ~~ name ~~ '=' ~~ value
  def toCookie: HttpCookie = HttpCookie(this.name, this.value)
}
object HttpCookiePair {
  def apply(pair: (String, String)): HttpCookiePair = apply(pair._1, pair._2)
  def apply(name: String, value: String): HttpCookiePair = {
    HttpCookiePair.validate(name, value)
    new HttpCookiePair(name, value) {}
  }

  def raw(pair: (String, String)): HttpCookiePair = raw(pair._1, pair._2)
  def raw(name: String, value: String): HttpCookiePair = {
    HttpCookiePair.validateRaw(name, value)
    new HttpCookiePair(name, value) {}
  }

  // cookie-name is a token (RFC 6265 section 4.1.1), so it needs at least one character
  private def validateName(name: String): Unit = {
    import HttpCookie._
    require(name.nonEmpty, "cookie name must not be empty")
    require(nameChars.matchesAll(name), s"'${nameChars.firstMismatch(name).get}' not allowed in cookie name ('$name')")
  }

  private[http] def validate(name: String, value: String): Unit = {
    import HttpCookie._
    validateName(name)
    require(valueChars.matchesAll(value),
      s"'${valueChars.firstMismatch(value).get}' not allowed in cookie content ('$value')")
  }
  private[http] def validateRaw(name: String, value: String): Unit = {
    import HttpCookie._
    validateName(name)
    require(rawValueChars.matchesAll(value),
      s"'${rawValueChars.firstMismatch(value).get}' not allowed in cookie content ('$value')")
  }
}

/**
 * for a full definition of the http cookie header fields, see
 * http://tools.ietf.org/html/rfc6265
 */
final class HttpCookie private (
    val name: String,
    val value: String,
    val expires: Option[DateTime],
    val maxAge: Option[Long],
    val domain: Option[String],
    val path: Option[String],
    val secure: Boolean,
    val httpOnly: Boolean,
    val extension: Option[String],
    val sameSite: Option[SameSite],
    override val partitioned: Boolean) extends jm.headers.HttpCookie with ToStringRenderable with Product
    with Serializable
    with Equals {

  private[http] def this(
      name: String,
      value: String,
      expires: Option[DateTime],
      maxAge: Option[Long],
      domain: Option[String],
      path: Option[String],
      secure: Boolean,
      httpOnly: Boolean,
      extension: Option[String],
      sameSite: Option[SameSite]) =
    this(name, value, expires, maxAge, domain, path, secure, httpOnly, extension, sameSite, false)

  private[http] def copy(
      name: String = this.name,
      value: String = this.value,
      expires: Option[DateTime] = this.expires,
      maxAge: Option[Long] = this.maxAge,
      domain: Option[String] = this.domain,
      path: Option[String] = this.path,
      secure: Boolean = this.secure,
      httpOnly: Boolean = this.httpOnly,
      extension: Option[String] = this.extension,
      sameSite: Option[SameSite] = this.sameSite): HttpCookie =
    new HttpCookie(name, value, expires, maxAge, domain, path, secure, httpOnly, extension, sameSite, partitioned)

  override def productArity: Int = 9

  override def productElement(n: Int): Any = n match {
    case 0 => name
    case 1 => value
    case 2 => expires
    case 3 => maxAge
    case 4 => domain
    case 5 => path
    case 6 => secure
    case 7 => httpOnly
    case 8 => extension
  }

  override def canEqual(that: Any): Boolean = that.isInstanceOf[HttpCookie]

  override def equals(obj: Any): Boolean = obj match {
    case that: HttpCookie =>
      this.canEqual(that) &&
      this.name == that.name &&
      this.value == that.value &&
      this.expires == that.expires &&
      this.maxAge == that.maxAge &&
      this.domain == that.domain &&
      this.path == that.path &&
      this.secure == that.secure &&
      this.httpOnly == that.httpOnly &&
      this.extension == that.extension &&
      this.sameSite == that.sameSite &&
      this.partitioned == that.partitioned
    case _ => false
  }

  override def hashCode(): Int = {
    var result = name.hashCode
    result = 31 * result + value.hashCode
    result = 31 * result + expires.hashCode
    result = 31 * result + maxAge.hashCode
    result = 31 * result + domain.hashCode
    result = 31 * result + path.hashCode
    result = 31 * result + secure.hashCode
    result = 31 * result + httpOnly.hashCode
    result = 31 * result + extension.hashCode
    result = 31 * result + sameSite.hashCode
    31 * result + partitioned.hashCode
  }

  /** Returns the name/value pair for this cookie, to be used in [[Cookie]] headers. */
  def pair: HttpCookiePair = HttpCookiePair(name, value)

  // TODO: suppress running these requires for cookies created from our header parser

  import HttpCookie._

  HttpCookiePair.validate(name, value)
  require(domain.forall(domainChars.matchesAll),
    s"'${domainChars.firstMismatch(domain.get).get}' not allowed in cookie domain ('${domain.get}')")
  require(path.forall(pathOrExtChars.matchesAll),
    s"'${pathOrExtChars.firstMismatch(path.get).get}' not allowed in cookie path ('${path.get}')")
  require(extension.forall(pathOrExtChars.matchesAll),
    s"'${pathOrExtChars.firstMismatch(extension.get).get}' not allowed in cookie extension ('${extension.get}')")

  def render[R <: Rendering](r: R): r.type = {
    r ~~ name ~~ '=' ~~ value
    if (expires.isDefined) expires.get.renderRfc1123DateTimeString(r ~~ "; Expires=")
    if (maxAge.isDefined) r ~~ "; Max-Age=" ~~ maxAge.get
    if (domain.isDefined) r ~~ "; Domain=" ~~ domain.get
    if (path.isDefined) r ~~ "; Path=" ~~ path.get
    if (secure) r ~~ "; Secure"
    if (httpOnly) r ~~ "; HttpOnly"
    if (extension.isDefined) r ~~ ';' ~~ ' ' ~~ extension.get
    if (sameSite.isDefined) r ~~ "; SameSite=" ~~ sameSite.get
    if (partitioned && !extension.exists("Partitioned".equalsIgnoreCase)) r ~~ "; Partitioned"
    r
  }

  /** Java API */
  def getSameSite: Optional[jm.headers.SameSite] = sameSite.map(_.asJava).toJava

  /** Java API */
  def getExtension: Optional[String] = extension.toJava

  /** Java API */
  def getPath: Optional[String] = path.toJava

  /** Java API */
  def getDomain: Optional[String] = domain.toJava

  /** Java API */
  def getMaxAge: OptionalLong = maxAge.toJavaPrimitive

  /** Java API */
  def getExpires: Optional[jm.DateTime] = expires.map(_.asJava).toJava

  def withName(name: String): HttpCookie = copy(name = name)
  def withValue(value: String): HttpCookie = copy(value = value)

  /** Scala API */
  def withExpires(dateTime: DateTime): HttpCookie = copy(expires = Some(dateTime))

  /** Java API */
  def withExpires(dateTime: jm.DateTime): HttpCookie = copy(expires = Some(dateTime.asScala))

  def withDomain(domain: String): HttpCookie = copy(domain = Some(domain))
  def withPath(path: String): HttpCookie = copy(path = Some(path))

  /** A value of zero or less means that the cookie has already expired (RFC 6265 section 5.2.2). */
  def withMaxAge(maxAge: Long): HttpCookie = copy(maxAge = Some(maxAge))

  def withSecure(secure: Boolean): HttpCookie = copy(secure = secure)
  def withHttpOnly(httpOnly: Boolean): HttpCookie = copy(httpOnly = httpOnly)

  /**
   * Returns a copy with the typed Partitioned attribute enabled or disabled.
   * Browsers require Secure for partitioned cookies; this method does not change Secure or the raw extension.
   */
  override def withPartitioned(partitioned: Boolean): HttpCookie =
    new HttpCookie(name, value, expires, maxAge, domain, path, secure, httpOnly, extension, sameSite, partitioned)

  /** Scala API */
  def withSameSite(sameSite: SameSite) = copy(sameSite = Some(sameSite))
  def withSameSite(sameSite: Option[SameSite]) = copy(sameSite = sameSite)

  /** Java API */
  def withSameSite(sameSite: jm.headers.SameSite): HttpCookie = copy(sameSite = Option(sameSite.asScala()))
  def withSameSite(sameSite: Optional[jm.headers.SameSite]): HttpCookie =
    copy(sameSite = sameSite.toScala.map(_.asScala()))

  def withExtension(extension: String): HttpCookie = copy(extension = Some(extension))
}

object HttpCookie {

  /**
   * You are encouraged to provide only 'name' and 'value' here, and use
   * 'withXxx' methods to populate other fields.
   */
  def apply(
      name: String,
      value: String,
      expires: Option[DateTime] = None,
      maxAge: Option[Long] = None,
      domain: Option[String] = None,
      path: Option[String] = None,
      secure: Boolean = false,
      httpOnly: Boolean = false,
      extension: Option[String] = None) =
    new HttpCookie(name, value, expires, maxAge, domain, path, secure, httpOnly, extension, None)

  import pekko.http.impl.model.parser.CharacterClasses._

  private[http] def nameChars = tchar

  /**
   * http://tools.ietf.org/html/rfc6265#section-4.1.1
   * US-ASCII characters excluding CTLs, whitespace DQUOTE, comma, semicolon, and backslash
   */
  private[http] val valueChars =
    CharPredicate('\u0021', '\u0023' to '\u002B', '\u002D' to '\u003A', '\u003C' to '\u005B', '\u005D' to '\u007E')
  private[http] val rawValueChars = CharacterClasses.`cookie-octet-raw`
  private[http] val domainChars = ALPHANUM ++ ".-"
  private[http] val pathOrExtChars = VCHAR ++ ' ' -- ';'
}

/**
 * Values of the cookie `SameSite` attribute. See
 * <a href="https://datatracker.ietf.org/doc/html/draft-ietf-httpbis-rfc6265bis-22#section-4.1.2.7">the RFC 6265bis draft</a>.
 *
 * Historical proposal:
 * <a href="https://datatracker.ietf.org/doc/html/draft-west-cookie-incrementalism-00">Incrementally Better Cookies</a>.
 */
sealed trait SameSite extends Renderable {
  def asJava: jm.headers.SameSite = this match {
    case SameSite.Strict => jm.headers.SameSite.Strict
    case SameSite.Lax    => jm.headers.SameSite.Lax
    case SameSite.None   => jm.headers.SameSite.None
  }

  override private[http] def render[R <: Rendering](r: R): r.type = r ~~
    (this match {
      case SameSite.Strict => "Strict"
      case SameSite.Lax    => "Lax"
      case SameSite.None   => "None"
    })
}

object SameSite {

  def apply(s: String): Option[SameSite] = {
    if ("Lax".equalsIgnoreCase(s)) Some(Lax)
    else if ("Strict".equalsIgnoreCase(s)) Some(Strict)
    else if ("None".equalsIgnoreCase(s)) Some(None)
    else Option.empty
  }

  case object Strict extends SameSite
  case object Lax extends SameSite

  // SameSite.None is different from not adding the SameSite attribute in a cookie.
  // - Cookies without a SameSite attribute will be treated as SameSite=Lax.
  // - Cookies for cross-site usage must specify `SameSite=None; Secure` to enable inclusion in third party
  //   context. We are not enforcing `; Secure` when `SameSite=None`, but users should.
  case object None extends SameSite
}
