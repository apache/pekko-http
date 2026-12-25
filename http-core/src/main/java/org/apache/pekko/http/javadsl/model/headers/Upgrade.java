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
import org.apache.pekko.http.impl.util.Util;

/**
 * Model for the `Upgrade` header. Specification: <a
 * href="https://www.rfc-editor.org/rfc/rfc9110.html#section-7.8">RFC 9110, Section 7.8</a>.
 *
 * @since 2.1.0
 */
@DoNotInherit
public abstract class Upgrade extends org.apache.pekko.http.scaladsl.model.HttpHeader {
  /** Returns the protocols in field order. */
  public abstract Iterable<UpgradeProtocol> getProtocols();

  /** Returns whether one of the protocols is `websocket`, compared case-insensitively. */
  public abstract boolean hasWebSocket();

  public static Upgrade create(UpgradeProtocol... protocols) {
    return new org.apache.pekko.http.scaladsl.model.headers.Upgrade(Util.convertArray(protocols));
  }
}
