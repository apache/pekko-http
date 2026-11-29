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

import org.parboiled2._

import org.apache.pekko
import pekko.http.scaladsl.model.headers._

// WebSocket handshake field grammar: https://www.rfc-editor.org/rfc/rfc6455.html#section-4.3
private[parser] trait WebSocketHeaders { this: Parser with CommonRules with CommonActions with StringBuilding =>
  import CharacterClasses._
  import Base64Parsing.rfc2045Alphabet

  def `sec-websocket-accept` = rule {
    `base64-value-non-empty` ~ EOI ~> (`Sec-WebSocket-Accept`(_))
  }

  def `sec-websocket-extensions` = rule {
    listStart ~ oneOrMore(extension).separatedBy(listSep) ~ listEnd ~ EOI ~>
    ((parsed: Seq[(WebSocketExtension, Boolean)]) =>
      `Sec-WebSocket-Extensions`.fromParser(parsed.map(_._1), parsed.exists(_._2)))
  }

  def `sec-websocket-key` = rule {
    `base64-value-non-empty` ~ EOI ~> (`Sec-WebSocket-Key`(_))
  }

  def `sec-websocket-protocol` = rule {
    listStart ~ oneOrMore(token).separatedBy(listSep) ~ listEnd ~ EOI ~> (`Sec-WebSocket-Protocol`(_))
  }

  def `sec-websocket-version` = rule {
    listStart ~ oneOrMore(version).separatedBy(listSep) ~ listEnd ~ EOI ~> (`Sec-WebSocket-Version`(_))
  }

  private def `base64-value-non-empty` = rule {
    capture(oneOrMore(`base64-data`) ~ optional(`base64-padding`) | `base64-padding`)
  }
  private def `base64-data` = rule { 4.times(`base64-character`) }
  private def `base64-padding` = rule {
    2.times(`base64-character`) ~ "==" |
    3.times(`base64-character`) ~ "="
  }
  private def `base64-character` = rfc2045Alphabet

  private def extension = rule {
    `extension-token` ~ zeroOrMore(ws(";") ~ `extension-param`) ~>
    ((name, params) => {
      val normalized = params.iterator.map { case (key, value) => (key, value.getOrElse("")) }.toMap
      // The public model normalizes parameters into a Map. Preserve the facts needed to validate
      // a managed client response without changing the behavior of caller-supplied extensions.
      val invalidPerMessageDeflateSyntax = name.equalsIgnoreCase("permessage-deflate") &&
        (normalized.size != params.size || params.exists {
          case ("server_no_context_takeover" | "client_no_context_takeover", value) => value.isDefined
          case _                                                                    => false
        })
      (WebSocketExtension(name, normalized), invalidPerMessageDeflateSyntax)
    })
  }
  private def `extension-token`: Rule1[String] = token
  private def `extension-param`: Rule1[(String, Option[String])] =
    rule {
      token ~ optional(ws("=") ~ word) ~> ((name: String, value: Option[String]) => (name, value))
    }

  private def version = rule {
    capture(
      NZDIGIT ~ optional(DIGIT ~ optional(DIGIT)) |
      DIGIT) ~> (_.toInt)
  }
  private def NZDIGIT = DIGIT19
}
