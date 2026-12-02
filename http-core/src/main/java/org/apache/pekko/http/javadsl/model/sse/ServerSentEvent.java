/*
 * Copyright 2015 Heiko Seeberger
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.http.javadsl.model.sse;

import java.util.Optional;
import java.util.OptionalInt;
import org.apache.pekko.util.ByteString;
import org.apache.pekko.util.OptionalUtil;
import scala.Option;
import scala.jdk.javaapi.OptionConverters;

/**
 * Representation of a server-sent event. By default Pekko HTTP ignores events with empty data on
 * reception. This can be changed with {@code pekko.http.sse.emit-empty-events}.
 */
public abstract class ServerSentEvent {

  private static final Option<String> stringNone = OptionalUtil.scalaNone();

  private static final Option<Object> intNone = OptionalUtil.scalaNone();

  /** Provides a {@link ServerSentEvent} with empty data which can be used as a heartbeat */
  public static ServerSentEvent heartbeat() {
    return org.apache.pekko.http.scaladsl.model.sse.ServerSentEvent.heartbeat();
  }

  /**
   * Creates a {@link ServerSentEvent}.
   *
   * @param data data, may be empty or span multiple lines
   */
  public static ServerSentEvent create(String data) {
    return org.apache.pekko.http.scaladsl.model.sse.ServerSentEvent.apply(
        data, stringNone, stringNone, intNone);
  }

  /**
   * Creates a {@link ServerSentEvent}.
   *
   * @param data data, may span multiple lines
   * @param type type, must not contain \n or \r
   */
  public static ServerSentEvent create(String data, String type) {
    return org.apache.pekko.http.scaladsl.model.sse.ServerSentEvent.apply(data, type);
  }

  /**
   * Creates a {@link ServerSentEvent}.
   *
   * @param data data, may span multiple lines
   * @param type type, must not contain \n or \r
   * @param id id, must not contain \n or \r
   */
  public static ServerSentEvent create(String data, String type, String id) {
    return org.apache.pekko.http.scaladsl.model.sse.ServerSentEvent.apply(data, type, id);
  }

  /**
   * Creates a {@link ServerSentEvent}.
   *
   * @param data data, may span multiple lines
   * @param retry non-negative reconnection delay in milliseconds
   */
  public static ServerSentEvent create(String data, int retry) {
    return org.apache.pekko.http.scaladsl.model.sse.ServerSentEvent.apply(data, retry);
  }

  /**
   * Creates a {@link ServerSentEvent}.
   *
   * @param data data, may span multiple lines
   * @param type optional type, must not contain \n or \r
   * @param id optional id, must not contain \n or \r
   * @param retry optional non-negative reconnection delay in milliseconds
   */
  public static ServerSentEvent create(
      String data, Optional<String> type, Optional<String> id, OptionalInt retry) {
    return org.apache.pekko.http.scaladsl.model.sse.ServerSentEvent.apply(
        data,
        OptionConverters.toScala(type),
        OptionConverters.toScala(id),
        OptionalUtil.convertOptionalToScala(retry));
  }

  /**
   * Encodes this event as one UTF-8 {@code text/event-stream} record, including its terminating
   * blank line. CRLF, CR and LF in the data are encoded as logical line breaks.
   *
   * @since 2.1.0
   */
  public ByteString encode() {
    return create(getData(), getEventType(), getId(), getRetry()).encode();
  }

  /** Data, may span multiple lines. */
  public abstract String getData();

  /** Optional type, must not contain \n or \r. */
  public abstract Optional<String> getEventType();

  /** Optional id, must not contain \n or \r. */
  public abstract Optional<String> getId();

  /** Optional reconnection delay in milliseconds. */
  public abstract OptionalInt getRetry();
}
