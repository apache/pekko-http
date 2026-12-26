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

import scala.concurrent.Future

/**
 * Materialized results of a command-based WebSocket client session.
 *
 * `upgradeResponse` reports the existing HTTP upgrade result. `peerClose` reports the first valid Close
 * received from the peer, or `None` if the session ends without observing one. A received Close without a
 * status code is still an observed Close. Continue consuming incoming messages so the connection can progress.
 * The peer result is not confirmation that a local Close was sent or that the transport is closed.
 * No peer Close is reported from the protocol-failure shutdown path.
 *
 * @since 2.1.0
 */
final class WebSocketClientSession private[http] (
    val upgradeResponse: Future[WebSocketUpgradeResponse],
    val peerClose: Future[Option[WebSocketPeerClose]])
