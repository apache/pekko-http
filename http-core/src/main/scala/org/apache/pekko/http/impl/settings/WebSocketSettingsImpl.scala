/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.settings

import java.util.Random

import scala.concurrent.duration._

import org.apache.pekko
import pekko.ConfigurationException
import pekko.annotation.InternalApi
import pekko.http.impl.engine.ws.{ ClientCompletionClose, FrameOutHandler, Randoms }
import pekko.http.impl.util._
import pekko.util.ByteString

import com.typesafe.config.Config

/** INTERNAL API */
@InternalApi
private[pekko] final case class WebSocketSettingsImpl(
    randomFactory: () => Random,
    periodicKeepAliveMode: String,
    periodicKeepAliveMaxIdle: Duration,
    periodicKeepAliveData: () => ByteString,
    logFrames: Boolean,
    compression: WebSocketCompressionSettingsImpl,
    receiveIdleTimeout: Duration,
    sendIdleTimeout: Duration,
    override val closeTimeout: FiniteDuration,
    override val openingTimeout: Duration,
    clientCompletionClose: Option[ClientCompletionClose],
    override val maxInboundFramePayloadLength: Long)
    extends pekko.http.scaladsl.settings.WebSocketSettings {

  // Preserve the existing internal constructor and copy descriptors for compiled callers.
  def this(
      randomFactory: () => Random,
      periodicKeepAliveMode: String,
      periodicKeepAliveMaxIdle: Duration,
      periodicKeepAliveData: () => ByteString,
      logFrames: Boolean,
      compression: WebSocketCompressionSettingsImpl,
      receiveIdleTimeout: Duration,
      sendIdleTimeout: Duration) =
    this(randomFactory, periodicKeepAliveMode, periodicKeepAliveMaxIdle, periodicKeepAliveData, logFrames,
      compression, receiveIdleTimeout, sendIdleTimeout, WebSocketSettingsImpl.DefaultCloseTimeout, Duration.Inf, None,
      Long.MaxValue)

  def this(
      randomFactory: () => Random,
      periodicKeepAliveMode: String,
      periodicKeepAliveMaxIdle: Duration,
      periodicKeepAliveData: () => ByteString,
      logFrames: Boolean,
      compression: WebSocketCompressionSettingsImpl,
      receiveIdleTimeout: Duration,
      sendIdleTimeout: Duration,
      closeTimeout: FiniteDuration) =
    this(randomFactory, periodicKeepAliveMode, periodicKeepAliveMaxIdle, periodicKeepAliveData, logFrames,
      compression, receiveIdleTimeout, sendIdleTimeout, closeTimeout, Duration.Inf, None, Long.MaxValue)

  def this(
      randomFactory: () => Random,
      periodicKeepAliveMode: String,
      periodicKeepAliveMaxIdle: Duration,
      periodicKeepAliveData: () => ByteString,
      logFrames: Boolean,
      compression: WebSocketCompressionSettingsImpl,
      receiveIdleTimeout: Duration,
      sendIdleTimeout: Duration,
      closeTimeout: FiniteDuration,
      openingTimeout: Duration) =
    this(randomFactory, periodicKeepAliveMode, periodicKeepAliveMaxIdle, periodicKeepAliveData, logFrames,
      compression, receiveIdleTimeout, sendIdleTimeout, closeTimeout, openingTimeout, None, Long.MaxValue)

  def this(
      randomFactory: () => Random,
      periodicKeepAliveMode: String,
      periodicKeepAliveMaxIdle: Duration,
      periodicKeepAliveData: () => ByteString,
      logFrames: Boolean,
      compression: WebSocketCompressionSettingsImpl,
      receiveIdleTimeout: Duration,
      sendIdleTimeout: Duration,
      closeTimeout: FiniteDuration,
      openingTimeout: Duration,
      clientCompletionClose: Option[ClientCompletionClose]) =
    this(randomFactory, periodicKeepAliveMode, periodicKeepAliveMaxIdle, periodicKeepAliveData, logFrames,
      compression, receiveIdleTimeout, sendIdleTimeout, closeTimeout, openingTimeout, clientCompletionClose,
      Long.MaxValue)

  def copy(
      randomFactory: () => Random,
      periodicKeepAliveMode: String,
      periodicKeepAliveMaxIdle: Duration,
      periodicKeepAliveData: () => ByteString,
      logFrames: Boolean,
      compression: WebSocketCompressionSettingsImpl,
      receiveIdleTimeout: Duration,
      sendIdleTimeout: Duration): WebSocketSettingsImpl =
    new WebSocketSettingsImpl(randomFactory, periodicKeepAliveMode, periodicKeepAliveMaxIdle, periodicKeepAliveData,
      logFrames,
      compression, receiveIdleTimeout, sendIdleTimeout, closeTimeout, openingTimeout, clientCompletionClose,
      maxInboundFramePayloadLength)

  def copy(
      randomFactory: () => Random,
      periodicKeepAliveMode: String,
      periodicKeepAliveMaxIdle: Duration,
      periodicKeepAliveData: () => ByteString,
      logFrames: Boolean,
      compression: WebSocketCompressionSettingsImpl,
      receiveIdleTimeout: Duration,
      sendIdleTimeout: Duration,
      closeTimeout: FiniteDuration): WebSocketSettingsImpl =
    new WebSocketSettingsImpl(randomFactory, periodicKeepAliveMode, periodicKeepAliveMaxIdle, periodicKeepAliveData,
      logFrames,
      compression, receiveIdleTimeout, sendIdleTimeout, closeTimeout, openingTimeout, clientCompletionClose,
      maxInboundFramePayloadLength)

  def copy(
      randomFactory: () => Random,
      periodicKeepAliveMode: String,
      periodicKeepAliveMaxIdle: Duration,
      periodicKeepAliveData: () => ByteString,
      logFrames: Boolean,
      compression: WebSocketCompressionSettingsImpl,
      receiveIdleTimeout: Duration,
      sendIdleTimeout: Duration,
      closeTimeout: FiniteDuration,
      openingTimeout: Duration): WebSocketSettingsImpl =
    new WebSocketSettingsImpl(randomFactory, periodicKeepAliveMode, periodicKeepAliveMaxIdle, periodicKeepAliveData,
      logFrames, compression, receiveIdleTimeout, sendIdleTimeout, closeTimeout, openingTimeout, clientCompletionClose,
      maxInboundFramePayloadLength)

  def copy(
      randomFactory: () => Random,
      periodicKeepAliveMode: String,
      periodicKeepAliveMaxIdle: Duration,
      periodicKeepAliveData: () => ByteString,
      logFrames: Boolean,
      compression: WebSocketCompressionSettingsImpl,
      receiveIdleTimeout: Duration,
      sendIdleTimeout: Duration,
      closeTimeout: FiniteDuration,
      openingTimeout: Duration,
      clientCompletionClose: Option[ClientCompletionClose]): WebSocketSettingsImpl =
    copy(randomFactory, periodicKeepAliveMode, periodicKeepAliveMaxIdle, periodicKeepAliveData, logFrames,
      compression, receiveIdleTimeout, sendIdleTimeout, closeTimeout, openingTimeout, clientCompletionClose,
      maxInboundFramePayloadLength)

  def copy(
      randomFactory: () => Random = this.randomFactory,
      periodicKeepAliveMode: String = this.periodicKeepAliveMode,
      periodicKeepAliveMaxIdle: Duration = this.periodicKeepAliveMaxIdle,
      periodicKeepAliveData: () => ByteString = this.periodicKeepAliveData,
      logFrames: Boolean = this.logFrames,
      compression: WebSocketCompressionSettingsImpl = this.compression,
      receiveIdleTimeout: Duration = this.receiveIdleTimeout,
      sendIdleTimeout: Duration = this.sendIdleTimeout,
      closeTimeout: FiniteDuration = this.closeTimeout,
      openingTimeout: Duration = this.openingTimeout,
      clientCompletionClose: Option[ClientCompletionClose] = this.clientCompletionClose,
      maxInboundFramePayloadLength: Long = this.maxInboundFramePayloadLength): WebSocketSettingsImpl =
    new WebSocketSettingsImpl(randomFactory, periodicKeepAliveMode, periodicKeepAliveMaxIdle, periodicKeepAliveData,
      logFrames, compression, receiveIdleTimeout, sendIdleTimeout, closeTimeout, openingTimeout, clientCompletionClose,
      maxInboundFramePayloadLength)

  private[http] def withConfiguredClientCompletionClose(code: Int, reason: String): WebSocketSettingsImpl =
    copy(clientCompletionClose = Some(FrameOutHandler.clientCompletionClose(code, reason)))

  private[http] def withoutConfiguredClientCompletionClose(): WebSocketSettingsImpl =
    if (clientCompletionClose.isEmpty) this else copy(clientCompletionClose = None)

  require(WebSocketSettingsImpl.isValidOpeningTimeout(openingTimeout), WebSocketSettingsImpl.OpeningTimeoutValidation)

  require(WebSocketSettingsImpl.isValidCloseTimeout(closeTimeout),
    "websocket close-timeout must be > 0 and at most 1 hour")

  require(
    WebSocketSettingsImpl.KeepAliveModes contains periodicKeepAliveMode,
    s"Unsupported keep-alive mode detected! Was [$periodicKeepAliveMode], yet only: ${WebSocketSettingsImpl.KeepAliveModes} are supported.")

  require(WebSocketSettingsImpl.isValidInboundFramePayloadLength(maxInboundFramePayloadLength),
    WebSocketSettingsImpl.InboundFramePayloadLengthValidation)

  override def getPeriodicKeepAliveMaxIdle: java.time.Duration =
    JavaDurationConverter.toJava(periodicKeepAliveMaxIdle)
  override def getReceiveIdleTimeout: java.time.Duration =
    JavaDurationConverter.toJava(receiveIdleTimeout)
  override def getSendIdleTimeout: java.time.Duration =
    JavaDurationConverter.toJava(sendIdleTimeout)
  override def productPrefix = "WebSocketSettings"

}

/** INTERNAL API */
@InternalApi
private[pekko] object WebSocketSettingsImpl { // on purpose not extending SettingsCompanion since this setting object exists on both server/client side

  val DefaultCloseTimeout: FiniteDuration = 3.seconds
  private val MaxCloseTimeout: FiniteDuration = 1.hour
  private def isValidCloseTimeout(timeout: FiniteDuration): Boolean =
    timeout > Duration.Zero && timeout <= MaxCloseTimeout

  // Preserve the existing internal factory descriptor.
  def apply(
      randomFactory: () => Random,
      periodicKeepAliveMode: String,
      periodicKeepAliveMaxIdle: Duration,
      periodicKeepAliveData: () => ByteString,
      logFrames: Boolean,
      compression: WebSocketCompressionSettingsImpl,
      receiveIdleTimeout: Duration,
      sendIdleTimeout: Duration): WebSocketSettingsImpl =
    new WebSocketSettingsImpl(randomFactory, periodicKeepAliveMode, periodicKeepAliveMaxIdle, periodicKeepAliveData,
      logFrames,
      compression, receiveIdleTimeout, sendIdleTimeout, WebSocketSettingsImpl.DefaultCloseTimeout)

  // Preserve the factory descriptor introduced with closeTimeout.
  def apply(
      randomFactory: () => Random,
      periodicKeepAliveMode: String,
      periodicKeepAliveMaxIdle: Duration,
      periodicKeepAliveData: () => ByteString,
      logFrames: Boolean,
      compression: WebSocketCompressionSettingsImpl,
      receiveIdleTimeout: Duration,
      sendIdleTimeout: Duration,
      closeTimeout: FiniteDuration): WebSocketSettingsImpl =
    new WebSocketSettingsImpl(randomFactory, periodicKeepAliveMode, periodicKeepAliveMaxIdle, periodicKeepAliveData,
      logFrames, compression, receiveIdleTimeout, sendIdleTimeout, closeTimeout)

  // Preserve the factory descriptor introduced with openingTimeout.
  def apply(
      randomFactory: () => Random,
      periodicKeepAliveMode: String,
      periodicKeepAliveMaxIdle: Duration,
      periodicKeepAliveData: () => ByteString,
      logFrames: Boolean,
      compression: WebSocketCompressionSettingsImpl,
      receiveIdleTimeout: Duration,
      sendIdleTimeout: Duration,
      closeTimeout: FiniteDuration,
      openingTimeout: Duration): WebSocketSettingsImpl =
    new WebSocketSettingsImpl(randomFactory, periodicKeepAliveMode, periodicKeepAliveMaxIdle, periodicKeepAliveData,
      logFrames, compression, receiveIdleTimeout, sendIdleTimeout, closeTimeout, openingTimeout)

  // Preserve the factory descriptor introduced with clientCompletionClose.
  def apply(
      randomFactory: () => Random,
      periodicKeepAliveMode: String,
      periodicKeepAliveMaxIdle: Duration,
      periodicKeepAliveData: () => ByteString,
      logFrames: Boolean,
      compression: WebSocketCompressionSettingsImpl,
      receiveIdleTimeout: Duration,
      sendIdleTimeout: Duration,
      closeTimeout: FiniteDuration,
      openingTimeout: Duration,
      clientCompletionClose: Option[ClientCompletionClose]): WebSocketSettingsImpl =
    new WebSocketSettingsImpl(randomFactory, periodicKeepAliveMode, periodicKeepAliveMaxIdle, periodicKeepAliveData,
      logFrames, compression, receiveIdleTimeout, sendIdleTimeout, closeTimeout, openingTimeout, clientCompletionClose)

  private val OpeningTimeoutValidation = "websocket opening-timeout must be infinite or > 0 and at most 1 hour"

  private def isValidOpeningTimeout(timeout: Duration): Boolean =
    timeout == Duration.Inf || (timeout.isFinite && timeout > Duration.Zero && timeout <= 1.hour)

  private val KeepAliveModes = Seq("ping", "pong")

  // constant value used to identity check and avoid invoking the generation function if no data payload needed
  private val NoPeriodicKeepAliveData = () => ByteString.empty
  def hasNoCustomPeriodicKeepAliveData(settings: pekko.http.javadsl.settings.WebSocketSettings): Boolean =
    settings.asInstanceOf[WebSocketSettingsImpl].periodicKeepAliveData eq NoPeriodicKeepAliveData

  def serverFromRoot(root: Config): WebSocketSettingsImpl =
    server(root.getConfig("pekko.http.server.websocket"))
  def server(config: Config): WebSocketSettingsImpl =
    fromConfig(config, WebSocketCompressionSettingsImpl.fromConfig(config.getConfig("compression")))

  def clientFromRoot(root: Config): WebSocketSettingsImpl =
    client(root.getConfig("pekko.http.client.websocket"))
  def client(config: Config): WebSocketSettingsImpl =
    fromConfig(config, WebSocketCompressionSettingsImpl.clientFromConfig(config), readOpeningTimeout(config))

  private def fromConfig(
      inner: Config,
      compression: WebSocketCompressionSettingsImpl,
      openingTimeout: Duration = Duration.Inf): WebSocketSettingsImpl = {
    val c = inner
    WebSocketSettingsImpl(
      Randoms.SecureRandomInstances,
      c.getString("periodic-keep-alive-mode"), // mode could be extended to be a factory of pings, if we'd need control over the data field
      c.getPotentiallyInfiniteDuration("periodic-keep-alive-max-idle"),
      NoPeriodicKeepAliveData,
      c.getBoolean("log-frames"),
      compression,
      c.getPotentiallyInfiniteDuration("receive-idle-timeout"),
      c.getPotentiallyInfiniteDuration("send-idle-timeout"),
      readCloseTimeout(c),
      openingTimeout,
      clientCompletionClose = None,
      maxInboundFramePayloadLength = readInboundFramePayloadLength(c))
  }

  private val InboundFramePayloadLengthPath = "max-inbound-frame-payload-length"
  private val InboundFramePayloadLengthValidation =
    s"websocket ${InboundFramePayloadLengthPath} must be infinite or at least 125 bytes"

  private def isValidInboundFramePayloadLength(length: Long): Boolean = length >= 125

  private def readInboundFramePayloadLength(config: Config): Long = {
    val length = if (config.hasPath(InboundFramePayloadLengthPath)) config.getPossiblyInfiniteBytes(
      InboundFramePayloadLengthPath)
    else Long.MaxValue
    if (!isValidInboundFramePayloadLength(length)) throw new ConfigurationException(InboundFramePayloadLengthValidation)
    length
  }

  private def readOpeningTimeout(config: Config): Duration = {
    val timeout =
      if (config.hasPath("opening-timeout")) config.getPotentiallyInfiniteDuration("opening-timeout")
      else Duration.Inf
    if (!isValidOpeningTimeout(timeout)) throw new ConfigurationException(OpeningTimeoutValidation)
    timeout
  }

  private def readCloseTimeout(config: Config): FiniteDuration =
    if (!config.hasPath("close-timeout")) DefaultCloseTimeout
    else config.getPotentiallyInfiniteDuration("close-timeout") match {
      // Report every invalid configured value the same way, naming the setting, rather than letting the range check
      // fall through to the constructor's `require`.
      case timeout: FiniteDuration if isValidCloseTimeout(timeout) => timeout
      case _: FiniteDuration                                       =>
        throw new ConfigurationException("Config setting 'close-timeout' must be > 0 and at most 1 hour")
      case _ => throw new ConfigurationException("Config setting 'close-timeout' must be a finite duration")
    }

}

/** INTERNAL API */
@InternalApi
private[pekko] final case class WebSocketCompressionSettingsImpl(
    enabled: Boolean,
    maxAllocation: Long,
    compressionLevel: Int,
    preferredClientWindowSize: Int,
    allowServerNoContext: Boolean,
    preferredClientNoContext: Boolean,
    clientOptions: WebSocketCompressionSettingsImpl.ClientOptions) {
  // Preserve the 2.0 constructor, copy and companion apply JVM descriptors.
  // This class is internal to Scala, but those descriptors are public in the released jars.
  def this(
      enabled: Boolean,
      maxAllocation: Long,
      compressionLevel: Int,
      preferredClientWindowSize: Int,
      allowServerNoContext: Boolean,
      preferredClientNoContext: Boolean) =
    this(enabled, maxAllocation, compressionLevel, preferredClientWindowSize, allowServerNoContext,
      preferredClientNoContext, WebSocketCompressionSettingsImpl.DefaultClientOptions)

  def copy(
      enabled: Boolean,
      maxAllocation: Long,
      compressionLevel: Int,
      preferredClientWindowSize: Int,
      allowServerNoContext: Boolean,
      preferredClientNoContext: Boolean): WebSocketCompressionSettingsImpl =
    new WebSocketCompressionSettingsImpl(enabled, maxAllocation, compressionLevel, preferredClientWindowSize,
      allowServerNoContext, preferredClientNoContext, clientOptions)

  def copy(
      enabled: Boolean = this.enabled,
      maxAllocation: Long = this.maxAllocation,
      compressionLevel: Int = this.compressionLevel,
      preferredClientWindowSize: Int = this.preferredClientWindowSize,
      allowServerNoContext: Boolean = this.allowServerNoContext,
      preferredClientNoContext: Boolean = this.preferredClientNoContext,
      clientOptions: WebSocketCompressionSettingsImpl.ClientOptions =
        this.clientOptions): WebSocketCompressionSettingsImpl =
    new WebSocketCompressionSettingsImpl(enabled, maxAllocation, compressionLevel, preferredClientWindowSize,
      allowServerNoContext, preferredClientNoContext, clientOptions)

  def clientEnabled: Boolean = clientOptions.enabled

  def withClientEnabled(value: Boolean): WebSocketCompressionSettingsImpl =
    if (clientEnabled == value) this else copy(clientOptions = clientOptions.copy(enabled = value))

  def withClientTuning(maxAllocation: Long, compressionLevel: Int): WebSocketCompressionSettingsImpl =
    if (clientOptions.maxAllocation == maxAllocation && clientOptions.compressionLevel == compressionLevel) this
    else copy(clientOptions = clientOptions.copy(maxAllocation = maxAllocation, compressionLevel = compressionLevel))

  require(maxAllocation >= 0, "websocket compression max-allocation must be >= 0")
  require(compressionLevel >= 0 && compressionLevel <= 9, "websocket compression level must be between 0 and 9")
  require(
    preferredClientWindowSize >= 8 && preferredClientWindowSize <= 15,
    "websocket compression preferred-client-window-size must be between 8 and 15")
}

/** INTERNAL API */
@InternalApi
private[pekko] object WebSocketCompressionSettingsImpl {
  final case class ClientOptions(enabled: Boolean, maxAllocation: Long, compressionLevel: Int) {
    require(maxAllocation >= 0, "websocket compression max-allocation must be >= 0")
    require(compressionLevel >= 0 && compressionLevel <= 9, "websocket compression level must be between 0 and 9")

    // The existing codec contract uses the common compression settings type. Project client values once.
    lazy val codecSettings: WebSocketCompressionSettingsImpl =
      if (maxAllocation == DefaultClientOptions.maxAllocation &&
        compressionLevel == DefaultClientOptions.compressionLevel)
        Disabled
      else Disabled.copy(maxAllocation = maxAllocation, compressionLevel = compressionLevel)
  }

  val DefaultClientOptions: ClientOptions =
    ClientOptions(enabled = false, maxAllocation = 256 * 1024, compressionLevel = 6)
  def apply(
      enabled: Boolean,
      maxAllocation: Long,
      compressionLevel: Int,
      preferredClientWindowSize: Int,
      allowServerNoContext: Boolean,
      preferredClientNoContext: Boolean): WebSocketCompressionSettingsImpl =
    new WebSocketCompressionSettingsImpl(enabled, maxAllocation, compressionLevel, preferredClientWindowSize,
      allowServerNoContext, preferredClientNoContext)

  val Disabled: WebSocketCompressionSettingsImpl =
    WebSocketCompressionSettingsImpl(
      enabled = false,
      maxAllocation = DefaultClientOptions.maxAllocation,
      compressionLevel = DefaultClientOptions.compressionLevel,
      preferredClientWindowSize = 15,
      allowServerNoContext = false,
      preferredClientNoContext = false)

  def clientFromConfig(c: Config): WebSocketCompressionSettingsImpl = {
    if (!c.hasPath("compression")) Disabled
    else {
      val compression = c.getConfig("compression")
      val levelPath = "permessage-deflate.compression-level"
      val maxAllocation =
        if (compression.hasPath("max-allocation")) compression.getBytes("max-allocation").longValue()
        else DefaultClientOptions.maxAllocation
      val compressionLevel =
        if (compression.hasPath(levelPath)) compression.getInt(levelPath) else DefaultClientOptions.compressionLevel
      val enabled = compression.hasPath("enabled") && compression.getBoolean("enabled")
      if (!enabled && maxAllocation == DefaultClientOptions.maxAllocation &&
        compressionLevel == DefaultClientOptions.compressionLevel) Disabled
      else Disabled.copy(clientOptions = ClientOptions(enabled, maxAllocation, compressionLevel))
    }
  }

  def fromConfig(c: Config): WebSocketCompressionSettingsImpl = {
    val perMessageDeflate = c.getConfig("permessage-deflate")
    WebSocketCompressionSettingsImpl(
      c.getBoolean("enabled"),
      c.getBytes("max-allocation"),
      perMessageDeflate.getInt("compression-level"),
      perMessageDeflate.getInt("preferred-client-window-size"),
      perMessageDeflate.getBoolean("allow-server-no-context"),
      perMessageDeflate.getBoolean("preferred-client-no-context"))
  }
}
