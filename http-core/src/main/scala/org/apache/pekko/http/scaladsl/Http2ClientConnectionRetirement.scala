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

package org.apache.pekko.http.scaladsl

import org.apache.pekko
import pekko.annotation.ApiMayChange

/**
 * Why a direct HTTP/2 client connection stopped admitting requests.
 *
 * @since 2.1.0
 */
@ApiMayChange
sealed abstract class Http2ClientConnectionRetirement

/** @since 2.1.0 */
@ApiMayChange
object Http2ClientConnectionRetirement {

  /** The last local stream identifier was used. Previously admitted requests can still complete. */
  case object StreamIdsExhausted extends Http2ClientConnectionRetirement

  /**
   * The server sent a `GOAWAY`, graceful or with an error code, so it accepts no further stream on this connection.
   * Requests on streams that it has accepted can still complete.
   */
  case object GoAwayReceived extends Http2ClientConnectionRetirement

  /** The connection terminated for another reason. Check the connection and response outcomes. */
  case object NotRetired extends Http2ClientConnectionRetirement
}
