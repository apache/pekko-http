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

package org.apache.pekko.http.javadsl.model.sse;

import java.util.Objects;
import org.apache.pekko.http.scaladsl.model.sse.ServerSentEventCommentEncoding$;
import org.apache.pekko.util.ByteString;

/**
 * Encodes comment records and adds comments to server-sent events.
 *
 * @since 2.1.0
 */
public final class ServerSentEventEncoder {
  private ServerSentEventEncoder() {}

  /**
   * Encodes a comment-only record, useful for a heartbeat that does not dispatch an EventSource
   * message.
   */
  public static ByteString encodeComment(String comment) {
    Objects.requireNonNull(comment, "comment must not be null");
    return ServerSentEventCommentEncoding$.MODULE$.encodeComment(comment);
  }

  /** Encodes a comment and an event in the same record. */
  public static ByteString encode(ServerSentEvent event, String comment) {
    Objects.requireNonNull(event, "event must not be null");
    Objects.requireNonNull(comment, "comment must not be null");
    return ServerSentEventCommentEncoding$.MODULE$.encode(event, comment);
  }
}
