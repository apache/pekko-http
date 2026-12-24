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

import java.util.Objects

import org.apache.pekko.annotation.InternalApi
import org.apache.pekko.http.impl.util.ByteStringOutputStream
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
  // A comment is a field line with an empty name. A receiver ignores it, so a leading space needs no other one.
  private val CommentField = new ServerSentEvent.Field(":", keepLeadingSpace = false)

  def encodeComment(comment: String): ByteString = {
    Objects.requireNonNull(comment, "comment must not be null")
    commentBytes(comment, endOfRecord = true)
  }

  def encode(event: JavaServerSentEvent, comment: String): ByteString = {
    Objects.requireNonNull(event, "event must not be null")
    Objects.requireNonNull(comment, "comment must not be null")
    // Compose each independently owned ByteString without flattening the already encoded event.
    commentBytes(comment, endOfRecord = false) ++ event.encode()
  }

  private def commentBytes(comment: String, endOfRecord: Boolean): ByteString = {
    val sizeHint = math.min(comment.length.toLong + 3, Int.MaxValue.toLong)
    val out = new ByteStringOutputStream(sizeHint.toInt)
    CommentField.writeLines(out, comment)
    if (endOfRecord) out.write('\n')
    out.takeByteString()
  }
}
