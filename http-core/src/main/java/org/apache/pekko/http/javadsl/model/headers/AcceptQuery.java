/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.http.javadsl.model.headers;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.apache.pekko.http.impl.util.Util;
import org.apache.pekko.http.javadsl.model.HttpHeader;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.http.javadsl.model.MediaRange;

/**
 * Model for the `Accept-Query` header. Specification:
 * https://www.rfc-editor.org/rfc/rfc10008.html#section-3
 */
public abstract class AcceptQuery extends org.apache.pekko.http.scaladsl.model.HttpHeader {
  public abstract Iterable<MediaRange> getMediaRanges();

  public static AcceptQuery create(MediaRange... mediaRanges) {
    return new org.apache.pekko.http.scaladsl.model.headers.Accept$minusQuery(
        Util.<MediaRange, org.apache.pekko.http.scaladsl.model.MediaRange>convertArray(
            mediaRanges));
  }

  /**
   * Reads and combines all {@code Accept-Query} headers from the given response in order.
   *
   * <p>Returns an empty {@link Optional} if the response contains no {@code Accept-Query} headers
   * or if any {@code Accept-Query} header line cannot be parsed into a valid modeled {@code
   * Accept-Query} header.
   *
   * @since 2.1.0
   */
  public static Optional<List<MediaRange>> combinedMediaRanges(HttpResponse response) {
    Objects.requireNonNull(response, "response must not be null");
    return combinedMediaRanges(response.getHeaders());
  }

  /**
   * Reads and combines all {@code Accept-Query} headers from the given headers in order.
   *
   * <p>Returns an empty {@link Optional} if no {@code Accept-Query} headers are present or if any
   * {@code Accept-Query} header line cannot be parsed into a valid modeled {@code Accept-Query}
   * header.
   *
   * @since 2.1.0
   */
  public static Optional<List<MediaRange>> combinedMediaRanges(
      Iterable<? extends HttpHeader> headers) {
    Objects.requireNonNull(headers, "headers must not be null");
    return org.apache.pekko.http.scaladsl.model.headers.Accept$minusQuery$.MODULE$
        .combinedMediaRangesJava(headers);
  }
}
