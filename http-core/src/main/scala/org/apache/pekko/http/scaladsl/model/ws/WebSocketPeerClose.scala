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

package org.apache.pekko.http.scaladsl.model.ws

import java.util.OptionalInt

import org.apache.pekko

/**
 * Status and reason from the first valid Close frame received from the peer.
 *
 * @param code the status code, or `None` if the peer did not send one
 * @param reason the reason text, or the empty string if the peer did not send one
 * @since 2.1.0
 */
final class WebSocketPeerClose private[http] (val code: Option[Int], val reason: String)
    extends pekko.http.javadsl.model.ws.WebSocketPeerClose {
  override def getCode: OptionalInt = code match {
    case Some(value) => OptionalInt.of(value)
    case None        => OptionalInt.empty()
  }

  override def getReason: String = reason

  override def asScala: WebSocketPeerClose = this

  override def equals(other: Any): Boolean = other match {
    case that: WebSocketPeerClose => code == that.code && reason == that.reason
    case _                        => false
  }

  override def hashCode(): Int = 31 * code.hashCode() + reason.hashCode()

  override def toString: String = s"WebSocketPeerClose($code, $reason)"
}
