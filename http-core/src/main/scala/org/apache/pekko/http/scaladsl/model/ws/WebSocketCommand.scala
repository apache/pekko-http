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

import org.apache.pekko
import pekko.annotation.InternalApi

/**
 * An outbound WebSocket data message or a command to initiate the Close handshake.
 * Commands are processed in the order supplied by the application's outbound stream.
 *
 * @since 2.1.0
 */
sealed trait WebSocketCommand extends pekko.http.javadsl.model.ws.WebSocketCommand {
  override final def asScala: WebSocketCommand = this
}

object WebSocketCommand {
  private val CloseWithoutStatus = new SendClose(None, "")

  /** Sends a data message without changing its contents or streaming behavior. */
  def message(message: Message): WebSocketCommand = new SendMessage(message)

  /** Initiates the Close handshake with an empty payload (no status code or reason). */
  def close(): WebSocketCommand = CloseWithoutStatus

  /**
   * Initiates the Close handshake with the supplied status code and reason.
   * The code and reason are validated when rendering the command for the connection's role.
   */
  def close(code: Int, reason: String): WebSocketCommand = new SendClose(Some(code), reason)

  /** INTERNAL API */
  @InternalApi
  private[http] final class SendMessage(val message: Message) extends WebSocketCommand

  /** INTERNAL API */
  @InternalApi
  private[http] final class SendClose(val code: Option[Int], val reason: String) extends WebSocketCommand
}
