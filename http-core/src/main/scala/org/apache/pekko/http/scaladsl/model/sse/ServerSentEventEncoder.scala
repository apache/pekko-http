/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.http.scaladsl.model.sse

import java.nio.charset.StandardCharsets.UTF_8
import java.util.Objects

import org.apache.pekko.annotation.InternalApi
import org.apache.pekko.http.javadsl.model.sse.{ ServerSentEvent => JavaServerSentEvent }
import org.apache.pekko.util.ByteString

/**
 * Encodes comment records and adds comments to server-sent events.
 *
 * @since 2.1.0
 */
object ServerSentEventEncoder {

  /** Encodes a comment-only record, useful for a heartbeat that does not dispatch an EventSource message. */
  def encodeComment(comment: String): ByteString =
    ServerSentEventCommentEncoding.encodeComment(comment)

  /** Encodes a comment and an event in the same record. */
  def encode(event: ServerSentEvent, comment: String): ByteString =
    ServerSentEventCommentEncoding.encode(event, comment)
}

/** INTERNAL API */
@InternalApi
private[http] object ServerSentEventCommentEncoding {
  private val emptyCommentLines = ByteString(":\n")
  private val emptyCommentRecord = ByteString(":\n\n")

  def encodeComment(comment: String): ByteString = {
    Objects.requireNonNull(comment, "comment must not be null")
    if (comment.isEmpty) emptyCommentRecord else commentBytes(comment, endOfRecord = true)
  }

  def encode(event: JavaServerSentEvent, comment: String): ByteString = {
    Objects.requireNonNull(event, "event must not be null")
    Objects.requireNonNull(comment, "comment must not be null")
    val prefix = if (comment.isEmpty) emptyCommentLines else commentBytes(comment, endOfRecord = false)
    // Compose each independently owned ByteString without flattening the already encoded event.
    prefix ++ event.encode()
  }

  private def commentBytes(comment: String, endOfRecord: Boolean): ByteString = {
    val sizeHint = math.min(comment.length.toLong + (if (endOfRecord) 3 else 2), Int.MaxValue.toLong)
    val builder = new java.lang.StringBuilder(sizeHint.toInt)
    // CRLF is one line ending. Prefix every comment line, including a trailing empty one.
    var start = 0
    var i = 0
    while (i < comment.length) {
      val ch = comment.charAt(i)
      if (ch == '\r' || ch == '\n') {
        builder.append(':').append(comment, start, i).append('\n')
        if (ch == '\r' && i + 1 < comment.length && comment.charAt(i + 1) == '\n') i += 1
        start = i + 1
      }
      i += 1
    }
    builder.append(':').append(comment, start, comment.length).append('\n')
    if (endOfRecord) builder.append('\n')
    ByteString(builder.toString, UTF_8)
  }
}
