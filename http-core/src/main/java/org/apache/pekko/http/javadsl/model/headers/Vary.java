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

package org.apache.pekko.http.javadsl.model.headers;

import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;
import org.apache.pekko.annotation.DoNotInherit;
import org.apache.pekko.http.impl.util.Util;
import org.apache.pekko.http.javadsl.model.HttpHeader;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.http.scaladsl.model.headers.Vary$;
import org.apache.pekko.util.OptionalUtil;

/**
 * Request fields used to select a representation (RFC 9110 section 12.5.5).
 *
 * @since 2.1.0
 */
@DoNotInherit
public abstract class Vary extends org.apache.pekko.http.scaladsl.model.HttpHeader {
  /** Returns the field names in order, including any wildcard. */
  public abstract Iterable<String> getFieldNames();

  /** Returns true if the wildcard prevents a cache match. */
  public abstract boolean isWildcard();

  /** Creates a Vary field. Use "*" for a wildcard. */
  public static Vary create(String... fieldNames) {
    return Vary$.MODULE$.apply(Util.<String, String>convertArray(fieldNames));
  }

  /**
   * Combines all Vary lines in response order, parsing raw values on demand. A malformed line
   * returns an empty Optional, so the stored response cannot be matched. An absent field yields a
   * present Vary with no field names.
   */
  public static Optional<Vary> combined(HttpResponse response) {
    return combined(Objects.requireNonNull(response, "response must not be null").getHeaders());
  }

  /** Like {@link #combined(HttpResponse)}, using the complete headers, including raw lines. */
  public static Optional<Vary> combined(Iterable<? extends HttpHeader> headers) {
    Objects.requireNonNull(headers, "headers must not be null");
    return OptionalUtil.convertOption(Vary$.MODULE$.combinedJava(headers));
  }

  /** Combines modeled lines only. Use {@link #combined(HttpResponse)} for cache selection. */
  public static Vary combine(Iterable<? extends Vary> lines) {
    Objects.requireNonNull(lines, "lines must not be null");
    final ArrayList<String> names = new ArrayList<>();
    for (Vary line : lines) {
      line.getFieldNames().forEach(names::add);
    }
    return Vary$.MODULE$.apply(Util.<String, String>convertIterable(names));
  }
}
