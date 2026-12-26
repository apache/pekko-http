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

import org.apache.pekko.annotation.DoNotInherit;

/**
 * Model for the `Max-Forwards` header: the remaining number of times a `TRACE` or `OPTIONS` request
 * may be forwarded. Specification: <a
 * href="https://www.rfc-editor.org/rfc/rfc9110.html#section-7.6.2">RFC 9110, Section 7.6.2</a>.
 *
 * @since 2.1.0
 */
@DoNotInherit
public abstract class MaxForwards extends org.apache.pekko.http.scaladsl.model.HttpHeader {
  public abstract long count();

  /** Creates a Max-Forwards header. The count must not be negative. */
  public static MaxForwards create(long count) {
    return new org.apache.pekko.http.scaladsl.model.headers.Max$minusForwards(count);
  }
}
