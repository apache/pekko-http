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

package org.apache.pekko.http
package scaladsl
package model
package sse

import java.nio.charset.StandardCharsets.UTF_8

import scala.jdk.OptionConverters._

import org.apache.pekko
import pekko.http.javadsl.model
import pekko.util.ByteString

object ServerSentEvent {

  /**
   * A `ServerSentEvent` with empty data which can be used as a heartbeat.
   */
  val heartbeat: ServerSentEvent =
    ServerSentEvent("")

  /**
   * Creates a `ServerSentEvent`.
   *
   * @param data data, may span multiple lines
   * @param type type, must not contain \n or \r
   */
  def apply(data: String, `type`: String): ServerSentEvent =
    new ServerSentEvent(data, Some(`type`))

  /**
   * Creates a `ServerSentEvent`.
   *
   * @param data data, may span multiple lines
   * @param type type, must not contain \n or \r
   * @param id id, must not contain \n or \r
   */
  def apply(data: String, `type`: String, id: String): ServerSentEvent =
    new ServerSentEvent(data, Some(`type`), Some(id))

  /**
   * Creates a `ServerSentEvent`.
   *
   * @param data data, may span multiple lines
   * @param retry non-negative reconnection delay in milliseconds
   */
  def apply(data: String, retry: Int): ServerSentEvent =
    new ServerSentEvent(data, retry = Some(retry))

  private def noNewLine(s: String) = s.forall(c => c != '\n' && c != '\r')
}

/**
 * Representation of a server-sent event. By default Pekko HTTP uses events with an empty data field as a heartbeat that is
 * ignored on reception. Set `pekko.http.sse.emit-empty-events` to change that default behavior.
 *
 * @param data data, may span multiple lines
 * @param eventType optional type, must not contain \n or \r
 * @param id optional id, must not contain \n or \r
 * @param retry optional non-negative reconnection delay in milliseconds
 */
final case class ServerSentEvent(
    data: String,
    eventType: Option[String] = None,
    id: Option[String] = None,
    retry: Option[Int] = None)
    extends model.sse.ServerSentEvent {
  import ServerSentEvent._

  require(eventType.forall(noNewLine), "eventType must not contain \\n or \\r!")
  require(id.forall(noNewLine), "id must not contain \\n or \\r!")
  require(retry.forall(_ >= 0), "retry must be a non-negative number!")

  /**
   * Encodes this event as one UTF-8 `text/event-stream` record, including its terminating blank line.
   * CRLF, CR and LF in the data are encoded as logical line breaks.
   *
   * @since 2.1.0
   */
  override def encode: ByteString = {
    if (eventType.isEmpty && id.isEmpty && retry.isEmpty &&
      !data.startsWith(" ") && data.indexOf('\n') < 0 && data.indexOf('\r') < 0) {
      ByteString("data:" + data + "\n\n", UTF_8)
    } else {
      // Size for one data line and the optional fields without scanning the payload twice.
      // Keep the Int-valued folds: their Scala 2.13 method signatures affect the default serialization UID.
      val fieldFraming = (if (eventType.isDefined) 8 else 0) + (if (id.isDefined) 5 else 0)
      val sizeHint =
        8L + data.length + fieldFraming + eventType.fold(0)(_.length) + id.fold(0)(_.length) + retry.fold(0)(_ => 17)
      val builder = new java.lang.StringBuilder(math.min(sizeHint, Int.MaxValue.toLong).toInt)
      // EventSource removes one optional ASCII space after a field's colon.
      def appendValue(value: String, start: Int, end: Int): Unit = {
        if (start < end && value.charAt(start) == ' ') builder.append(' ')
        builder.append(value, start, end).append('\n')
      }

      var start = 0
      var i = 0
      while (i < data.length) {
        val c = data.charAt(i)
        if (c == '\r' || c == '\n') {
          builder.append("data:")
          appendValue(data, start, i)
          if (c == '\r' && i + 1 < data.length && data.charAt(i + 1) == '\n') i += 1
          start = i + 1
        }
        i += 1
      }
      builder.append("data:")
      appendValue(data, start, data.length)
      if (eventType.isDefined && eventType.get.nonEmpty) {
        builder.append("event:")
        appendValue(eventType.get, 0, eventType.get.length)
      }
      if (id.isDefined) {
        builder.append("id:")
        appendValue(id.get, 0, id.get.length)
      }
      if (retry.isDefined) builder.append("retry:").append(retry.get).append('\n')
      ByteString(builder.append('\n').toString, UTF_8)
    }
  }

  override def getData = data

  override def getEventType = eventType.toJava

  override def getId = id.toJava

  override def getRetry = retry.toJavaPrimitive
}
