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

import org.parboiled2.util.Base64

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.impl.util.JavaMapping.Implicits._
import pekko.http.impl.util.{ Rendering, ValueRenderable }
import pekko.http.javadsl.{ model => jm }
import pekko.http.scaladsl.model.HttpCharsets._

abstract class HttpCredentials extends jm.headers.HttpCredentials with ValueRenderable {
  def scheme: String
  def token: String
  def params: Map[String, String]

  /** Java API */
  def getParams: java.util.Map[String, String] = params.asJava
}

final case class BasicHttpCredentials(username: String, password: String) extends jm.headers.BasicHttpCredentials {
  val cookie = {
    val userPass = username + ':' + password
    val bytes = userPass.getBytes(`UTF-8`.nioCharset)
    Base64.rfc2045().encodeToChar(bytes, false)
  }
  def render[R <: Rendering](r: R): r.type = r ~~ "Basic " ~~ cookie

  override def scheme: String = "Basic"
  override def token: String = String.valueOf(cookie)
  override def params: Map[String, String] = Map.empty
}

object BasicHttpCredentials {
  def apply(credentials: String): BasicHttpCredentials = {
    val userPass = decodeUserPass(credentials)
    split(userPass).getOrElse(apply(userPass, ""))
  }

  /**
   * INTERNAL API
   *
   * Decodes the value of received `Basic` credentials. RFC 7617 section 2 builds the user-pass from the user-id, a
   * colon and the password, so the result is `None` if there is no colon (`user:` is the form with an empty
   * password).
   */
  @InternalApi
  private[http] def fromUserPass(credentials: String): Option[BasicHttpCredentials] =
    split(decodeUserPass(credentials))

  private def decodeUserPass(credentials: String): String =
    new String(Base64.rfc2045().decodeFast(credentials.toCharArray), `UTF-8`.nioCharset)

  private def split(userPass: String): Option[BasicHttpCredentials] =
    userPass.indexOf(':') match {
      case -1 => None
      case ix => Some(apply(userPass.substring(0, ix), userPass.substring(ix + 1)))
    }
}

final case class OAuth2BearerToken(token: String) extends jm.headers.OAuth2BearerToken {
  def render[R <: Rendering](r: R): r.type = r ~~ "Bearer " ~~ token

  override def scheme: String = "Bearer"
  override def params: Map[String, String] = Map.empty
}

final case class GenericHttpCredentials(scheme: String, token: String,
    params: Map[String, String] = Map.empty) extends HttpCredentials {
  def render[R <: Rendering](r: R): r.type = {
    r ~~ scheme
    if (!token.isEmpty) r ~~ ' ' ~~ token
    if (params.nonEmpty)
      params.foreach(new (((String, String)) => Unit) {
        var first = true
        def apply(kvp: (String, String)): Unit = {
          val (k, v) = kvp
          if (first) { r ~~ ' '; first = false }
          else r ~~ ','
          if (!k.isEmpty) r ~~ k ~~ '='
          r ~~# v
        }
      })
    r
  }
}

object GenericHttpCredentials {
  def apply(scheme: String, params: Map[String, String]): GenericHttpCredentials = apply(scheme, "", params)
}
