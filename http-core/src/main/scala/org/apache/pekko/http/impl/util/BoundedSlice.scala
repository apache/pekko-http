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

package org.apache.pekko.http.impl.util

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.util.ByteString

/**
 * INTERNAL API
 *
 * Cuts the data of an entity or of a frame out of the network read that it arrived in.
 */
@InternalApi
private[http] object BoundedSlice {

  /**
   * Returns the bytes of `input` from `start` until `end`.
   *
   * The result is handed to the user, who may keep it for as long as they like. A plain slice would keep the array of
   * the whole read alive with it, including the headers and the other messages in there. So the bytes are copied out of
   * it, unless they make up at least half of it: the array that is kept alive is never larger than twice the result.
   *
   * The size of the array behind `input` is only known if `input` is compact, which is how the TCP and TLS stages hand
   * out each read. If it is not, for example because a read was appended to the rest of an earlier one, `input` may keep
   * more alive than its own size, so the bytes are compacted whatever their share of it is.
   */
  def apply(input: ByteString, start: Int, end: Int): ByteString = {
    val data = input.slice(start, end)
    if (input.isCompact && data.length >= input.length - data.length) data else data.compact
  }
}
