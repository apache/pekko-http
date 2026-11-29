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

package org.apache.pekko.http.javadsl.settings

import java.time.{ Duration => JDuration }
import java.util.Random
import java.util.function.Supplier

import scala.concurrent.duration.{ Duration, FiniteDuration }

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.annotation.DoNotInherit
import pekko.http.impl.settings.WebSocketSettingsImpl
import pekko.http.impl.util.JavaDurationConverter
import pekko.util.ByteString

import com.typesafe.config.Config

/**
 * Public API but not intended for subclassing
 */
@DoNotInherit
trait WebSocketSettings { self: WebSocketSettingsImpl =>
  def getRandomFactory: Supplier[Random]
  def periodicKeepAliveMode: String
  def periodicKeepAliveMaxIdle: Duration

  /**
   * Java API
   * @since 1.3.0
   */
  def getPeriodicKeepAliveMaxIdle: JDuration

  /**
   * The provided supplier will be invoked for each new keep-alive frame that is sent.
   * The ByteString will be included in the Ping or Pong frame sent as heartbeat,
   * so keep in mind to keep it relatively small, in order not to make the frames too bloated.
   */
  def getPeriodicKeepAliveData: Supplier[ByteString]

  /**
   * Maximum allowable time between two consecutive frames being received. If exceeded, the WebSocket flow is
   * failed with a [[pekko.http.scaladsl.model.ws.WebSocketIdleTimeoutException]]. `Duration.Inf` disables the check.
   *
   * @since 2.0.0
   */
  def receiveIdleTimeout: Duration

  /**
   * Java API
   * @since 2.0.0
   */
  def getReceiveIdleTimeout: JDuration

  /**
   * Maximum allowable time between two consecutive frames being sent. If exceeded, the WebSocket flow is
   * failed with a [[pekko.http.scaladsl.model.ws.WebSocketIdleTimeoutException]]. `Duration.Inf` disables the check.
   *
   * @since 2.0.0
   */
  def sendIdleTimeout: Duration

  /**
   * Java API
   * @since 2.0.0
   */
  def getSendIdleTimeout: JDuration

  def withRandomFactoryFactory(newValue: Supplier[Random]): WebSocketSettings =
    copy(randomFactory = () => newValue.get())
  def withPeriodicKeepAliveMode(newValue: String): WebSocketSettings =
    copy(periodicKeepAliveMode = newValue)
  def withPeriodicKeepAliveMaxIdle(newValue: Duration): WebSocketSettings =
    copy(periodicKeepAliveMaxIdle = newValue)

  /**
   * @since 1.3.0
   */
  def withPeriodicKeepAliveMaxIdle(newValue: JDuration): WebSocketSettings =
    copy(periodicKeepAliveMaxIdle = JavaDurationConverter.toScala(newValue))
  def withPeriodicKeepAliveData(newValue: Supplier[ByteString]): WebSocketSettings =
    copy(periodicKeepAliveData = () => newValue.get())

  /**
   * @since 2.0.0
   */
  def withReceiveIdleTimeout(newValue: Duration): WebSocketSettings =
    copy(receiveIdleTimeout = newValue)

  /**
   * @since 2.0.0
   */
  def withReceiveIdleTimeout(newValue: JDuration): WebSocketSettings =
    copy(receiveIdleTimeout = JavaDurationConverter.toScala(newValue))

  /**
   * @since 2.0.0
   */
  def withSendIdleTimeout(newValue: Duration): WebSocketSettings =
    copy(sendIdleTimeout = newValue)

  /**
   * @since 2.0.0
   */
  def withSendIdleTimeout(newValue: JDuration): WebSocketSettings =
    copy(sendIdleTimeout = JavaDurationConverter.toScala(newValue))

  /**
   * Wait for the peer close frame or, on the client, for the underlying transport to close.
   * Must be positive and at most one hour. Scheduler granularity can make the observed wait longer.
   *
   * @since 2.1.0
   */
  // A concrete, non-recursive fallback preserves the existing trait ABI.
  def closeTimeout: FiniteDuration = WebSocketSettingsImpl.DefaultCloseTimeout

  /** Java API. @since 2.1.0 */
  def getCloseTimeout: JDuration = JavaDurationConverter.toJava(self.closeTimeout)

  /** @since 2.1.0 */
  def withCloseTimeout(newValue: FiniteDuration): WebSocketSettings = copy(closeTimeout = newValue)

  /** Java API. @since 2.1.0 */
  def withCloseTimeout(newValue: JDuration): WebSocketSettings =
    JavaDurationConverter.toScala(newValue) match {
      case timeout: FiniteDuration => withCloseTimeout(timeout)
      case _                       => throw new IllegalArgumentException("websocket close-timeout must be finite")
    }

  def logFrames: Boolean
  def withLogFrames(shouldLog: Boolean): WebSocketSettings

  /** Client only: timeout for receiving and validating the opening upgrade response. Infinite disables the deadline. */
  def openingTimeout: Duration = Duration.Inf

  /** Client-only opening upgrade response timeout. */
  def getOpeningTimeout: JDuration = JavaDurationConverter.toJava(self.openingTimeout)

  /**
   * Whether managed client-side permessage-deflate is enabled.
   *
   * @since 2.1.0
   */
  def getClientCompressionEnabled: Boolean = self.compression.clientEnabled

  /**
   * Enable or disable managed client-side permessage-deflate. Does not enable server compression.
   *
   * @since 2.1.0
   */
  def withClientCompressionEnabled(enabled: Boolean): WebSocketSettings =
    copy(compression = self.compression.withClientEnabled(enabled))

  /**
   * Maximum inflated bytes per incoming managed client message. Zero disables the limit.
   * @since 2.1.0
   */
  def getClientCompressionMaxAllocation: Long = self.compression.clientOptions.maxAllocation

  /**
   * Compression level for outgoing managed client messages, from 0 to 9.
   * @since 2.1.0
   */
  def getClientCompressionLevel: Int = self.compression.clientOptions.compressionLevel

  /**
   * Set the incoming limit in bytes and the outgoing compression level without enabling compression.
   * Zero disables the incoming limit; the outgoing level must be between 0 and 9.
   * @since 2.1.0
   */
  def withClientCompressionSettings(maxAllocation: Long, compressionLevel: Int): WebSocketSettings =
    copy(compression = self.compression.withClientTuning(maxAllocation, compressionLevel))

  /** Client-only opening upgrade response timeout; use `Duration.Inf` to disable it. */
  def withOpeningTimeout(newValue: Duration): WebSocketSettings = copy(openingTimeout = newValue)

  /** Client-only opening upgrade response timeout; use `ChronoUnit.FOREVER.getDuration()` to disable it. */
  def withOpeningTimeout(newValue: JDuration): WebSocketSettings =
    copy(openingTimeout = JavaDurationConverter.toScala(newValue))

}

object WebSocketSettings {
  def server(config: Config): WebSocketSettings = WebSocketSettingsImpl.server(config)
  def server(system: ActorSystem): WebSocketSettings = server(system.settings.config)

  def client(config: Config): WebSocketSettings = WebSocketSettingsImpl.client(config)
  def client(system: ActorSystem): WebSocketSettings = client(system.settings.config)
}
