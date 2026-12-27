/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.settings

import java.net.InetSocketAddress
import java.util.Random

import scala.concurrent.duration._
import scala.jdk.DurationConverters._
import scala.util.Try

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.impl.util._
import pekko.http.scaladsl.ClientTransport
import pekko.http.scaladsl.model.headers.`User-Agent`
import pekko.http.scaladsl.settings.ClientConnectionSettings.LogUnencryptedNetworkBytes
import pekko.http.scaladsl.settings.Http2ClientSettings.Http2ClientSettingsImpl
import pekko.http.scaladsl.settings.{ Http2ClientSettings, ParserSettings, WebSocketSettings }
import pekko.io.Inet.SocketOption

import com.typesafe.config.Config

/** INTERNAL API */
@InternalApi
private[pekko] final case class ClientConnectionSettingsImpl(
    userAgentHeader: Option[`User-Agent`],
    connectingTimeout: FiniteDuration,
    idleTimeout: Duration,
    requestHeaderSizeHint: Int,
    logUnencryptedNetworkBytes: Option[Int],
    websocketSettings: WebSocketSettings,
    socketOptions: Seq[SocketOption],
    parserSettings: ParserSettings,
    streamCancellationDelay: FiniteDuration,
    localAddress: Option[InetSocketAddress],
    http2Settings: Http2ClientSettings,
    transport: ClientTransport,
    override val cancelledResponseEntityDrainTimeout: FiniteDuration,
    override val cancelledResponseEntityDrainMaxBytes: Long)
    extends pekko.http.scaladsl.settings.ClientConnectionSettings {

  // The settings for draining a cancelled response entity were added in 2.2.0, as the last parameters. The constructor,
  // `copy` and (in the companion) `apply` without them preserve the descriptors that code compiled against earlier
  // versions uses.
  def this(
      userAgentHeader: Option[`User-Agent`],
      connectingTimeout: FiniteDuration,
      idleTimeout: Duration,
      requestHeaderSizeHint: Int,
      logUnencryptedNetworkBytes: Option[Int],
      websocketSettings: WebSocketSettings,
      socketOptions: Seq[SocketOption],
      parserSettings: ParserSettings,
      streamCancellationDelay: FiniteDuration,
      localAddress: Option[InetSocketAddress],
      http2Settings: Http2ClientSettings,
      transport: ClientTransport) =
    this(userAgentHeader, connectingTimeout, idleTimeout, requestHeaderSizeHint, logUnencryptedNetworkBytes,
      websocketSettings, socketOptions, parserSettings, streamCancellationDelay, localAddress, http2Settings, transport,
      ClientConnectionSettingsImpl.DefaultCancelledResponseEntityDrainTimeout,
      ClientConnectionSettingsImpl.DefaultCancelledResponseEntityDrainMaxBytes)

  def copy(
      userAgentHeader: Option[`User-Agent`],
      connectingTimeout: FiniteDuration,
      idleTimeout: Duration,
      requestHeaderSizeHint: Int,
      logUnencryptedNetworkBytes: Option[Int],
      websocketSettings: WebSocketSettings,
      socketOptions: Seq[SocketOption],
      parserSettings: ParserSettings,
      streamCancellationDelay: FiniteDuration,
      localAddress: Option[InetSocketAddress],
      http2Settings: Http2ClientSettings,
      transport: ClientTransport): ClientConnectionSettingsImpl =
    new ClientConnectionSettingsImpl(userAgentHeader, connectingTimeout, idleTimeout, requestHeaderSizeHint,
      logUnencryptedNetworkBytes, websocketSettings, socketOptions, parserSettings, streamCancellationDelay,
      localAddress, http2Settings, transport, cancelledResponseEntityDrainTimeout, cancelledResponseEntityDrainMaxBytes)

  def copy(
      userAgentHeader: Option[`User-Agent`] = this.userAgentHeader,
      connectingTimeout: FiniteDuration = this.connectingTimeout,
      idleTimeout: Duration = this.idleTimeout,
      requestHeaderSizeHint: Int = this.requestHeaderSizeHint,
      logUnencryptedNetworkBytes: Option[Int] = this.logUnencryptedNetworkBytes,
      websocketSettings: WebSocketSettings = this.websocketSettings,
      socketOptions: Seq[SocketOption] = this.socketOptions,
      parserSettings: ParserSettings = this.parserSettings,
      streamCancellationDelay: FiniteDuration = this.streamCancellationDelay,
      localAddress: Option[InetSocketAddress] = this.localAddress,
      http2Settings: Http2ClientSettings = this.http2Settings,
      transport: ClientTransport = this.transport,
      cancelledResponseEntityDrainTimeout: FiniteDuration = this.cancelledResponseEntityDrainTimeout,
      cancelledResponseEntityDrainMaxBytes: Long = this.cancelledResponseEntityDrainMaxBytes)
      : ClientConnectionSettingsImpl =
    new ClientConnectionSettingsImpl(userAgentHeader, connectingTimeout, idleTimeout, requestHeaderSizeHint,
      logUnencryptedNetworkBytes, websocketSettings, socketOptions, parserSettings, streamCancellationDelay,
      localAddress, http2Settings, transport, cancelledResponseEntityDrainTimeout, cancelledResponseEntityDrainMaxBytes)

  require(connectingTimeout >= Duration.Zero, "connectingTimeout must be >= 0")
  require(requestHeaderSizeHint > 0, "request-size-hint must be > 0")
  require(
    Try { parserSettings.maxContentLength }.isSuccess,
    "The provided ParserSettings is a generic object that does not contain the client-specific settings.")
  require(
    cancelledResponseEntityDrainTimeout >= Duration.Zero && cancelledResponseEntityDrainTimeout <= 1.hour,
    "cancelled-response-entity-drain-timeout must be >= 0 and at most 1 hour")
  require(cancelledResponseEntityDrainMaxBytes >= 0, "cancelled-response-entity-drain-max-bytes must be >= 0")
  override def productPrefix = "ClientConnectionSettings"

  override def withConnectingTimeout(
      newValue: java.time.Duration): pekko.http.scaladsl.settings.ClientConnectionSettings =
    withConnectingTimeout(newValue.toScala)

  override def withIdleTimeout(newValue: java.time.Duration): pekko.http.scaladsl.settings.ClientConnectionSettings =
    withIdleTimeout(JavaDurationConverter.toScala(newValue))

  override def withStreamCancellationDelay(
      newValue: java.time.Duration): pekko.http.scaladsl.settings.ClientConnectionSettings =
    withStreamCancellationDelay(newValue.toScala)

  override def websocketRandomFactory: () => Random = websocketSettings.randomFactory
}

/** INTERNAL API */
@InternalApi
private[pekko] object ClientConnectionSettingsImpl
    extends SettingsCompanionImpl[ClientConnectionSettingsImpl]("pekko.http.client") {

  // The same values as in reference.conf, only used where these settings are not given.
  private[http] val DefaultCancelledResponseEntityDrainTimeout: FiniteDuration = 50.millis
  private[http] val DefaultCancelledResponseEntityDrainMaxBytes: Long = 256L * 1024

  // Preserve the descriptor of `apply` as well, see the class.
  def apply(
      userAgentHeader: Option[`User-Agent`],
      connectingTimeout: FiniteDuration,
      idleTimeout: Duration,
      requestHeaderSizeHint: Int,
      logUnencryptedNetworkBytes: Option[Int],
      websocketSettings: WebSocketSettings,
      socketOptions: Seq[SocketOption],
      parserSettings: ParserSettings,
      streamCancellationDelay: FiniteDuration,
      localAddress: Option[InetSocketAddress],
      http2Settings: Http2ClientSettings,
      transport: ClientTransport): ClientConnectionSettingsImpl =
    new ClientConnectionSettingsImpl(userAgentHeader, connectingTimeout, idleTimeout, requestHeaderSizeHint,
      logUnencryptedNetworkBytes, websocketSettings, socketOptions, parserSettings, streamCancellationDelay,
      localAddress, http2Settings, transport)

  def fromSubConfig(root: Config, inner: Config): ClientConnectionSettingsImpl = {
    val c = inner.withFallback(root.getConfig(prefix))
    new ClientConnectionSettingsImpl(
      userAgentHeader = c.getString("user-agent-header").toOption.map(`User-Agent`(_)),
      connectingTimeout = c.getFiniteDuration("connecting-timeout"),
      idleTimeout = c.getPotentiallyInfiniteDuration("idle-timeout"),
      requestHeaderSizeHint = c.getIntBytes("request-header-size-hint"),
      logUnencryptedNetworkBytes = LogUnencryptedNetworkBytes(c.getString("log-unencrypted-network-bytes")),
      websocketSettings = WebSocketSettingsImpl.client(c.getConfig("websocket")),
      socketOptions = SocketOptionSettings.fromSubConfig(root, c.getConfig("socket-options")),
      parserSettings = ParserSettingsImpl.fromSubConfig(root, c.getConfig("parsing")),
      streamCancellationDelay = c.getFiniteDuration("stream-cancellation-delay"),
      localAddress = None,
      http2Settings = Http2ClientSettingsImpl.fromSubConfig(root, c.getConfig("http2")),
      transport = ClientTransport.TCP,
      cancelledResponseEntityDrainTimeout = c.getDuration("cancelled-response-entity-drain-timeout").toScala,
      cancelledResponseEntityDrainMaxBytes = c.getBytes("cancelled-response-entity-drain-max-bytes"))
  }
}
