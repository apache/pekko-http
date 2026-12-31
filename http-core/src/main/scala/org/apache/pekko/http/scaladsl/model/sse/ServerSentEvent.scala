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
import pekko.http.impl.util.ByteStringOutputStream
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
   * @param retry reconnection delay in milliseconds, must not be negative
   */
  def apply(data: String, retry: Int): ServerSentEvent =
    new ServerSentEvent(data, retry = Some(retry))

  private[sse] final class Field(name: String, keepLeadingSpace: Boolean = true) {
    private val prefix = name.getBytes(UTF_8)

    private def write(out: ByteStringOutputStream, bytes: Array[Byte], start: Int, end: Int): Unit = {
      out.write(prefix)
      // A receiver removes one space after the colon, so a value that starts with a space needs another one.
      if (keepLeadingSpace && start < end && bytes(start) == ' ') out.write(' ')
      out.write(bytes, start, end - start)
      out.write('\n')
    }

    /** Writes one field line for each line of the value, including a trailing empty one. */
    def writeLines(out: ByteStringOutputStream, value: String): Unit = {
      // In UTF-8 the ASCII field delimiters cannot occur inside a multibyte character.
      // Encode the complete value once and reuse its slices without allocating a String per line.
      val bytes = value.getBytes(UTF_8)
      var start = 0
      var i = 0
      while (i < bytes.length) {
        val b = bytes(i)
        // A receiver ends a line at CR LF, LF or CR, so each of them starts a new field line.
        if (b == '\n' || b == '\r') {
          write(out, bytes, start, i)
          if (b == '\r' && i + 1 < bytes.length && bytes(i + 1) == '\n') i += 1
          start = i + 1
        }
        i += 1
      }
      write(out, bytes, start, bytes.length)
    }

    def write(out: ByteStringOutputStream, value: String): Unit = {
      val encoded = value.getBytes(UTF_8)
      write(out, encoded, 0, encoded.length)
    }
  }

  private val DataField = new Field("data:")
  private val EventField = new Field("event:")
  private val IdField = new Field("id:")
  private val RetryField = new Field("retry:")

  private def noNewLine(s: String) = s.forall(c => c != '\n' && c != '\r')
}

/**
 * Representation of a server-sent event. By default Pekko HTTP uses events with an empty data field as a heartbeat that is
 * ignored on reception. Set `pekko.http.sse.emit-empty-events` to change that default behavior.
 *
 * @param data data, may span multiple lines
 * @param eventType optional type, must not contain \n or \r
 * @param id optional id, must not contain \n or \r
 * @param retry optional reconnection delay in milliseconds, must not be negative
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
  require(retry.forall(_ >= 0), "retry must not be negative!")

  /**
   * Returns this event's UTF-8 `text/event-stream` bytes as used by the SSE marshaller,
   * including the terminating blank line.
   *
   * @since 2.1.0
   */
  override def encode: ByteString = {
    // Reuse the JDK's search for the common single-line payload.
    if (eventType.isEmpty && id.isEmpty && retry.isEmpty && !data.startsWith(" ") &&
      data.indexOf('\n') < 0 && data.indexOf('\r') < 0) {
      ByteString(s"data:$data\n\n", UTF_8)
    } else {
      // Estimate one data line and the optional fields without a separate sizing pass.
      // Keep the Int-valued folds: their Scala 2.13 method signatures affect the default serialization UID.
      val fieldFraming = (if (eventType.isDefined) 8 else 0) + (if (id.isDefined) 5 else 0)
      val sizeHint =
        8L + data.length + fieldFraming + eventType.fold(0)(_.length) + id.fold(0)(_.length) + retry.fold(0)(_ => 17)
      val out = new ByteStringOutputStream(math.min(sizeHint, Int.MaxValue.toLong).toInt)

      DataField.writeLines(out, data)
      if (eventType.isDefined && eventType.get.nonEmpty) EventField.write(out, eventType.get)
      if (id.isDefined) IdField.write(out, id.get)
      if (retry.isDefined) RetryField.write(out, retry.get.toString)
      out.write('\n')
      out.takeByteString()
    }
  }

  override def getData = data

  override def getEventType = eventType.toJava

  override def getId = id.toJava

  override def getRetry = retry.toJavaPrimitive
}
