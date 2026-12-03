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

package org.apache.pekko.http.javadsl.model

import org.apache.pekko
import pekko.annotation.{ ApiMayChange, DoNotInherit }
import pekko.stream.javadsl.Source
import pekko.util.ByteString

/**
 * Incoming tunnel bytes for an application-handled regular HTTP/2 CONNECT request.
 *
 * @since 2.1.0
 */
@ApiMayChange
@DoNotInherit
trait Http2ConnectData {

  /** Returns the single-use source of incoming tunnel bytes, separate from the request entity. */
  def getData(): Source[ByteString, ?]

  /**
   * Explicitly accept this CONNECT stream with status 200 and send the supplied source as tunnel bytes.
   * Response headers can be added. Changing the final status to a non-2xx response rejects the tunnel.
   *
   * This only configures outgoing tunnel bytes; it does not by itself consume incoming bytes.
   * For an accepted tunnel, the application owns the single-use incoming source `getData()`.
   * Consume it once in the tunnel flow or with a separate consumer. For a send-only tunnel, drain it
   * once. Discarding or strictifying the ordinary request entity does not consume this source.
   */
  def accept(outgoing: Source[ByteString, ?]): HttpResponse
}
