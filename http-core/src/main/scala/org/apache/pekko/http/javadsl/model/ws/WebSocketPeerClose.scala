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

package org.apache.pekko.http.javadsl.model.ws

import java.util.OptionalInt

import org.apache.pekko
import pekko.annotation.DoNotInherit
import pekko.http.scaladsl.model.ws.{ WebSocketPeerClose => ScalaWebSocketPeerClose }

/**
 * Status and reason from the first valid Close frame received from the peer.
 *
 * @since 2.1.0
 */
@DoNotInherit
abstract class WebSocketPeerClose private[pekko] () {

  /** Returns the peer's status code, or an empty OptionalInt if none was sent. */
  def getCode: OptionalInt

  /** Returns the reason text, or the empty string if none was sent. */
  def getReason: String

  def asScala: ScalaWebSocketPeerClose
}
