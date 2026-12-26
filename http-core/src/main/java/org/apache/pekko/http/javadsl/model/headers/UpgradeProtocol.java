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

import java.util.Optional;
import org.apache.pekko.annotation.DoNotInherit;

/**
 * A protocol named in an `Upgrade` header: a name and an optional version, rendered as `name` or
 * `name/version`.
 *
 * @since 2.1.0
 */
@DoNotInherit
public abstract class UpgradeProtocol {
  public abstract String name();

  /** Returns the protocol version, if one is given. */
  public abstract Optional<String> getVersion();

  /** Creates a protocol without a version, like `websocket`. */
  public static UpgradeProtocol create(String name) {
    return new org.apache.pekko.http.scaladsl.model.headers.UpgradeProtocol(
        name, scala.Option.empty());
  }

  /**
   * Creates a protocol with a version, like `HTTP/2.0`.
   *
   * @param version the version; {@code null} creates a protocol without a version, as {@link
   *     #create(String)} does
   */
  public static UpgradeProtocol create(String name, String version) {
    return new org.apache.pekko.http.scaladsl.model.headers.UpgradeProtocol(
        name, scala.Option.apply(version));
  }
}
