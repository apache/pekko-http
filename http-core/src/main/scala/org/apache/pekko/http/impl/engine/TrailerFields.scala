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

package org.apache.pekko.http.impl.engine

import org.apache.pekko
import pekko.annotation.InternalApi

/**
 * INTERNAL API
 */
@InternalApi
private[http] object TrailerFields {

  /**
   * Whether a field must not be sent in a trailer section.
   *
   * RFC 9110 section 6.5.1: fields that are needed before the content is received, such as those for message framing,
   * routing or the content format, cannot be processed outside the header section, and a sender must not generate a
   * trailer field unless the definition of the field permits it. The fields here are the ones the message framing,
   * the request target, the connection handling and the entity model of the header section are built from. A value
   * for one of them in a trailer section would contradict what the header section said, or what was sent before.
   *
   * @param lowercaseName the field name in lower case
   */
  def isForbidden(lowercaseName: String): Boolean =
    lowercaseName match {
      // message framing
      case "content-length" | "transfer-encoding" => true
      // routing
      case "host" => true
      // connection handling
      case "connection" | "keep-alive" | "proxy-connection" | "te" | "upgrade" => true
      // content format, and the announcement of the trailer section itself
      case "content-encoding" | "content-range" | "content-type" | "trailer" => true
      case _                                                                 => false
    }
}
