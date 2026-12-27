/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2017-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.javadsl.settings

import java.net.InetSocketAddress
import java.time.{ Duration => JDuration }
import java.util.function.Supplier
import java.util.{ Optional, Random }

import scala.concurrent.duration.{ Duration, FiniteDuration }
import scala.jdk.CollectionConverters._
import scala.jdk.DurationConverters._
import scala.jdk.OptionConverters._

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.annotation.ApiMayChange
import pekko.annotation.DoNotInherit
import pekko.http.impl.settings.ClientConnectionSettingsImpl
import pekko.http.impl.util.JavaDurationConverter
import pekko.http.impl.util.JavaMapping.Implicits._
import pekko.http.javadsl.ClientTransport
import pekko.http.javadsl.model.headers.UserAgent
import pekko.http.scaladsl
import pekko.io.Inet.SocketOption

import com.typesafe.config.Config

/**
 * Public API but not intended for subclassing
 */
@DoNotInherit
abstract class ClientConnectionSettings private[pekko] () { self: ClientConnectionSettingsImpl =>

  /**
   * @since 2.1.0
   */
  final def getHttp2Settings: Http2ClientSettings = self.http2Settings

  /**
   * @since 2.1.0
   */
  final def withHttp2Settings(settings: Http2ClientSettings): ClientConnectionSettings =
    self.copy(http2Settings = settings.asInstanceOf[scaladsl.settings.Http2ClientSettings])

  /* JAVA APIs */
  /**
   * In 2.0.0, the return type of this method changed from `scala.concurrent.duration.Duration`
   * to `java.time.Duration`.
   */
  final def getConnectingTimeout: JDuration = connectingTimeout.toJava
  final def getParserSettings: ParserSettings = parserSettings

  /**
   * In 2.0.0, the return type of this method changed from `scala.concurrent.duration.Duration`
   * to `java.time.Duration`.
   */
  final def getIdleTimeout: JDuration = JavaDurationConverter.toJava(idleTimeout)
  final def getSocketOptions: java.lang.Iterable[SocketOption] = socketOptions.asJava
  final def getUserAgentHeader: Optional[UserAgent] = (userAgentHeader: Option[UserAgent]).toJava
  final def getLogUnencryptedNetworkBytes: Optional[Int] = logUnencryptedNetworkBytes.toJava

  /**
   * In 2.0.0, the return type of this method changed from `scala.concurrent.duration.Duration`
   * to `java.time.Duration`.
   */
  final def getStreamCancellationDelay: JDuration = streamCancellationDelay.toJava
  final def getRequestHeaderSizeHint: Int = requestHeaderSizeHint
  final def getWebsocketSettings: WebSocketSettings = websocketSettings
  final def getWebsocketRandomFactory: Supplier[Random] = () => websocketRandomFactory()
  final def getLocalAddress: Optional[InetSocketAddress] = localAddress.toJava

  /**
   * How long the client reads and discards the rest of an HTTP/1.x response entity that the application has cancelled,
   * so that the connection can be reused. If the end of the entity is not reached in this time, the connection is closed.
   * Zero closes the connection at once. Must be at most 1 hour.
   *
   * @since 2.2.0
   */
  @ApiMayChange
  def getCancelledResponseEntityDrainTimeout: JDuration = self.cancelledResponseEntityDrainTimeout.toJava

  /**
   * How many bytes of an HTTP/1.x response entity the client reads and discards after the application has cancelled the
   * entity, so that the connection can be reused. If more than that is left, the connection is closed. Zero closes the
   * connection at once.
   *
   * @since 2.2.0
   */
  @ApiMayChange
  def getCancelledResponseEntityDrainMaxBytes: Long = self.cancelledResponseEntityDrainMaxBytes

  /** The underlying transport used to connect to hosts. By default [[ClientTransport.TCP]] is used. */
  @ApiMayChange
  def getTransport: ClientTransport = transport.asJava

  // implemented in Scala variant

  def withConnectingTimeout(newValue: FiniteDuration): ClientConnectionSettings
  def withIdleTimeout(newValue: Duration): ClientConnectionSettings
  def withRequestHeaderSizeHint(newValue: Int): ClientConnectionSettings
  def withStreamCancellationDelay(newValue: FiniteDuration): ClientConnectionSettings

  // Java API versions of mutators

  /**
   * Java API
   * @since 1.3.0
   */
  def withConnectingTimeout(newValue: java.time.Duration): ClientConnectionSettings

  /**
   * Java API
   * @since 1.3.0
   */
  def withIdleTimeout(newValue: java.time.Duration): ClientConnectionSettings

  /**
   * Java API
   * @since 1.3.0
   */
  def withStreamCancellationDelay(newValue: java.time.Duration): ClientConnectionSettings

  /**
   * How long the client reads and discards the rest of an HTTP/1.x response entity that the application has cancelled,
   * so that the connection can be reused. Zero closes the connection at once. Must be at most 1 hour.
   *
   * @since 2.2.0
   */
  @ApiMayChange
  def withCancelledResponseEntityDrainTimeout(newValue: FiniteDuration): ClientConnectionSettings =
    self.copy(cancelledResponseEntityDrainTimeout = newValue)

  /**
   * Java API
   *
   * How long the client reads and discards the rest of an HTTP/1.x response entity that the application has cancelled,
   * so that the connection can be reused. Zero closes the connection at once. Must be at most 1 hour.
   *
   * @since 2.2.0
   */
  @ApiMayChange
  def withCancelledResponseEntityDrainTimeout(newValue: java.time.Duration): ClientConnectionSettings =
    withCancelledResponseEntityDrainTimeout(newValue.toScala)

  /**
   * How many bytes of an HTTP/1.x response entity the client reads and discards after the application has cancelled the
   * entity, so that the connection can be reused. Zero closes the connection at once.
   *
   * @since 2.2.0
   */
  @ApiMayChange
  def withCancelledResponseEntityDrainMaxBytes(newValue: Long): ClientConnectionSettings =
    self.copy(cancelledResponseEntityDrainMaxBytes = newValue)

  def withUserAgentHeader(newValue: Optional[UserAgent]): ClientConnectionSettings =
    self.copy(userAgentHeader = newValue.toScala.map(_.asScala))
  def withLogUnencryptedNetworkBytes(newValue: Optional[Int]): ClientConnectionSettings =
    self.copy(logUnencryptedNetworkBytes = newValue.toScala)
  def withWebsocketRandomFactory(newValue: java.util.function.Supplier[Random]): ClientConnectionSettings =
    self.copy(websocketSettings = websocketSettings.withRandomFactoryFactory(() => newValue.get()))
  def withWebsocketSettings(newValue: WebSocketSettings): ClientConnectionSettings =
    self.copy(websocketSettings = newValue.asScala)
  def withSocketOptions(newValue: java.lang.Iterable[? <: SocketOption]): ClientConnectionSettings =
    self.copy(socketOptions = newValue.asScala.toList)
  def withParserSettings(newValue: ParserSettings): ClientConnectionSettings =
    self.copy(parserSettings = newValue.asScala)
  def withLocalAddress(newValue: Optional[InetSocketAddress]): ClientConnectionSettings =
    self.copy(localAddress = newValue.toScala)

  @ApiMayChange
  def withTransport(newValue: ClientTransport): ClientConnectionSettings = self.copy(transport = newValue.asScala)
}

object ClientConnectionSettings extends SettingsCompanion[ClientConnectionSettings] {
  def create(config: Config): ClientConnectionSettings = ClientConnectionSettingsImpl(config)
  def create(configOverrides: String): ClientConnectionSettings = ClientConnectionSettingsImpl(configOverrides)
  override def create(system: ActorSystem): ClientConnectionSettings = create(system.settings.config)
}
