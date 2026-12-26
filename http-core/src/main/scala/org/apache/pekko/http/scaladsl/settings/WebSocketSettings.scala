/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2017-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.scaladsl.settings
import java.util.Random
import java.util.function.Supplier

import scala.concurrent.duration._

import org.apache.pekko
import pekko.annotation.DoNotInherit
import pekko.http.impl.engine.ws.ClientCompletionClose
import pekko.http.impl.settings.WebSocketSettingsImpl
import pekko.http.scaladsl.model.ws.Message
import pekko.util.ByteString

@DoNotInherit
abstract class WebSocketSettings extends pekko.http.javadsl.settings.WebSocketSettings { self: WebSocketSettingsImpl =>
  def randomFactory: () => Random
  override final val getRandomFactory: Supplier[Random] = () => self.randomFactory()
  override def periodicKeepAliveMode: String
  override def periodicKeepAliveMaxIdle: Duration

  /**
   * The provided function will be invoked for each new keep-alive frame that is sent.
   * The ByteString will be included in the Ping or Pong frame sent as heartbeat,
   * so keep in mind to keep it relatively small, in order not to make the frames too bloated.
   *
   * The data must be at most 125 bytes, the payload limit of WebSocket control frames. If more is returned,
   * the WebSocket stream is failed with an `IllegalArgumentException` instead of sending the frame.
   */
  def periodicKeepAliveData: () => ByteString
  final def getPeriodicKeepAliveData: Supplier[ByteString] = () => self.periodicKeepAliveData()

  /**
   * @since 2.0.0
   */
  override def receiveIdleTimeout: Duration

  /**
   * @since 2.0.0
   */
  override def sendIdleTimeout: Duration

  override def withRandomFactoryFactory(newValue: Supplier[Random]): WebSocketSettings =
    copy(randomFactory = () => newValue.get())
  override def withPeriodicKeepAliveMode(newValue: String): WebSocketSettings =
    copy(periodicKeepAliveMode = newValue)
  override def withPeriodicKeepAliveMaxIdle(newValue: Duration): WebSocketSettings =
    copy(periodicKeepAliveMaxIdle = newValue)
  def withPeriodicKeepAliveData(newValue: () => ByteString): WebSocketSettings =
    copy(periodicKeepAliveData = newValue)

  /**
   * @since 2.0.0
   */
  override def withReceiveIdleTimeout(newValue: Duration): WebSocketSettings =
    copy(receiveIdleTimeout = newValue)

  /**
   * @since 2.0.0
   */
  override def withSendIdleTimeout(newValue: Duration): WebSocketSettings =
    copy(sendIdleTimeout = newValue)

  /** @since 2.1.0 */
  override def withCloseTimeout(newValue: FiniteDuration): WebSocketSettings = copy(closeTimeout = newValue)

  def logFrames: Boolean
  override def withLogFrames(shouldLog: Boolean): WebSocketSettings = copy(logFrames = shouldLog)

  /**
   * Explicit client completion status, or `None` to keep the default normal closure.
   *
   * @since 2.1.0
   */
  def clientCompletionCloseCode: Option[Int] = self.clientCompletionClose.map(_.code)

  /**
   * Explicit client completion reason; `Some("")` is distinct from no override.
   *
   * @since 2.1.0
   */
  def clientCompletionCloseReason: Option[String] = self.clientCompletionClose.map(_.reason)

  /**
   * Use this Close when the client initiates closing after normal outgoing completion.
   *
   * @since 2.1.0
   */
  override def withClientCompletionClose(code: Int, reason: String): WebSocketSettings =
    self.withConfiguredClientCompletionClose(code, reason)

  /**
   * Return to the default client completion Close.
   *
   * @since 2.1.0
   */
  override def withoutClientCompletionClose(): WebSocketSettings =
    self.withoutConfiguredClientCompletionClose()

  private[http] final def configuredClientCompletionClose: Option[ClientCompletionClose] =
    self.clientCompletionClose

  /**
   * Whether managed client-side permessage-deflate is enabled.
   *
   * @since 2.1.0
   */
  def clientCompressionEnabled: Boolean = getClientCompressionEnabled

  /**
   * Enable or disable managed client-side permessage-deflate. Does not enable server compression.
   *
   * @since 2.1.0
   */
  override def withClientCompressionEnabled(enabled: Boolean): WebSocketSettings =
    copy(compression = self.compression.withClientEnabled(enabled))

  /**
   * Maximum inflated bytes per incoming managed client message; zero disables the limit.
   * @since 2.1.0
   */
  def clientCompressionMaxAllocation: Long = getClientCompressionMaxAllocation

  /**
   * Compression level for outgoing managed client messages, from 0 to 9.
   * @since 2.1.0
   */
  def clientCompressionLevel: Int = getClientCompressionLevel

  /**
   * Set both client compression values without enabling compression.
   * @since 2.1.0
   */
  override def withClientCompressionSettings(maxAllocation: Long, compressionLevel: Int): WebSocketSettings =
    copy(compression = self.compression.withClientTuning(maxAllocation, compressionLevel))

  /**
   * Selects the outgoing messages that managed client compression compresses. By default it compresses all of them.
   *
   * @since 2.1.0
   */
  def clientCompressionFilter: Message => Boolean = self.compression.clientOptions.shouldCompress.getOrElse(_ => true)

  /**
   * Client only: select the outgoing messages to compress, without enabling compression.
   *
   * If managed client compression has negotiated `permessage-deflate`, `shouldCompress` is evaluated synchronously once
   * for each outgoing text or binary message. The result applies to every fragment of that message. Returning `true`
   * compresses the message and returning `false` sends it uncompressed. The filter is not invoked for control frames or
   * when compression was not negotiated, and it does not affect incoming messages.
   *
   * The filter should be fast and non-blocking; if it throws, the WebSocket stream fails. For streamed messages, the
   * complete payload and its final size are not available when the filter is evaluated. With managed client
   * compression and a filter, the first message is taken only after the opening handshake.
   *
   * A server ignores this setting. Its filter is the `shouldCompress` parameter of `WebSocketUpgrade.handleMessages`.
   *
   * @since 2.1.0
   */
  def withClientCompressionFilter(shouldCompress: Message => Boolean): WebSocketSettings =
    copy(compression = self.compression.withClientFilter(shouldCompress))

  /** Client-only opening upgrade response timeout; use `Duration.Inf` to disable it. */
  override def withOpeningTimeout(newValue: Duration): WebSocketSettings = copy(openingTimeout = newValue)

}
