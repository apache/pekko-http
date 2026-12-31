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

import java.util.Optional
import java.util.concurrent.CompletionStage

/**
 * Materialized results of a command-based WebSocket client session.
 *
 * @since 2.1.0
 */
final class WebSocketClientSession private[http] (
    upgradeResponse: CompletionStage[WebSocketUpgradeResponse],
    peerClose: CompletionStage[Optional[WebSocketPeerClose]]) {

  /** The result of the HTTP upgrade, including an HTTP response rejected as a WebSocket upgrade. */
  def getUpgradeResponse(): CompletionStage[WebSocketUpgradeResponse] = upgradeResponse

  /**
   * The first valid Close received from the peer, or empty if the session ends without observing one.
   * A received Close without a status code is still present. Continue consuming incoming messages so the
   * connection can progress. This does not confirm that a local Close was sent or the transport is closed.
   * No peer Close is reported from the protocol-failure shutdown path.
   */
  def getPeerClose(): CompletionStage[Optional[WebSocketPeerClose]] = peerClose
}
