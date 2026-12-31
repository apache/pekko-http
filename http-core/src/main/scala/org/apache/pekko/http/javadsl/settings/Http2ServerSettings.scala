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

package org.apache.pekko.http.javadsl.settings

import java.time.Duration
import java.util.Optional

import scala.concurrent.duration.DurationLong
import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

import org.apache.pekko
import pekko.annotation.DoNotInherit
import pekko.http.impl.util.JavaDurationConverter
import pekko.http.scaladsl

import com.typesafe.config.Config

@DoNotInherit
trait Http2ServerSettings {
  self: scaladsl.settings.Http2ServerSettings
    with pekko.http.scaladsl.settings.Http2ServerSettings.Http2ServerSettingsImpl =>

  /**
   * Whether the HTTP/2 server exposes server-wide OPTIONS requests to the application.
   *
   * @since 2.1.0
   */
  def getAcceptAsteriskOptions: Boolean = acceptAsteriskOptions

  /**
   * Configure whether the HTTP/2 server exposes server-wide OPTIONS requests. Disabled by default.
   *
   * @since 2.1.0
   */
  def withAcceptAsteriskOptions(enabled: Boolean): Http2ServerSettings =
    (self: scaladsl.settings.Http2ServerSettings).withAcceptAsteriskOptions(enabled)

  /**
   * The names of outbound HTTP/2 fields that are sent as HPACK never-indexed literals, in lower case. None by default.
   *
   * @since 2.1.0
   */
  def getHpackNeverIndexedHeaders: java.util.Set[String] = self.hpackNeverIndexedHeaders.asJava

  /**
   * Sets the names of outbound HTTP/2 fields that are sent as HPACK never-indexed literals, replacing the names
   * that were set before. Names match case-insensitively. This takes precedence over the HPACK indexing policy.
   *
   * @since 2.1.0
   */
  def withHpackNeverIndexedHeaders(names: java.util.Set[String]): Http2ServerSettings =
    self.withHpackNeverIndexedHeaders(names.asScala.toSet)

  /**
   * Returns the effective outbound HPACK indexing policy, including a policy derived from configured header names.
   * If neither a policy nor header names are configured, returns an empty Optional.
   *
   * @since 2.1.0
   */
  def getHpackIndexingPolicy: Optional[HpackIndexingPolicy] =
    self.hpackPolicyOptions.map(_.policy).toJava

  /**
   * Sets the outbound HPACK indexing policy, replacing the configured header-name list or a previously supplied policy.
   *
   * @since 2.1.0
   */
  def withHpackIndexingPolicy(policy: HpackIndexingPolicy): Http2ServerSettings =
    (self: scaladsl.settings.Http2ServerSettings).withHpackIndexingPolicy(policy)

  def getRequestEntityChunkSize: Int = requestEntityChunkSize
  def withRequestEntityChunkSize(newRequestEntityChunkSize: Int): Http2ServerSettings

  def getIncomingConnectionLevelBufferSize: Int = incomingConnectionLevelBufferSize
  def withIncomingConnectionLevelBufferSize(newIncomingConnectionLevelBufferSize: Int): Http2ServerSettings

  def getIncomingStreamLevelBufferSize: Int = incomingStreamLevelBufferSize
  def withIncomingStreamLevelBufferSize(newIncomingStreamLevelBufferSize: Int): Http2ServerSettings

  def minCollectStrictEntitySize: Int
  def withMinCollectStrictEntitySize(newValue: Int): Http2ServerSettings

  def getMaxConcurrentStreams: Int = maxConcurrentStreams
  def withMaxConcurrentStreams(newValue: Int): Http2ServerSettings

  /**
   * The maximum size of a decoded header list that this endpoint is prepared to accept, in bytes. The value is
   * advertised to the peer via SETTINGS_MAX_HEADER_LIST_SIZE and the same limit is applied to the accumulated
   * header block fragments of a HEADERS frame and its CONTINUATION frames.
   *
   * @since 1.4.1
   */
  def getMaxHeaderListSize: Int = maxHeaderListSize

  /**
   * @since 1.4.1
   */
  def withMaxHeaderListSize(newValue: Int): Http2ServerSettings

  /**
   * The largest frame payload this endpoint accepts, in bytes. A larger incoming frame is rejected with a
   * FRAME_SIZE_ERROR on its frame header, before the payload is buffered. No larger SETTINGS_MAX_FRAME_SIZE is
   * advertised, so a peer that follows the spec keeps to the 16 KiB default and the extra room is leniency for peers
   * that do not. RFC 9113, section 4.2 constrains it to be between 16 KiB and 16 MiB - 1.
   *
   * @since 1.5.0
   */
  def getMaxFrameSize: Int = maxFrameSize

  /**
   * @since 1.5.0
   */
  def withMaxFrameSize(newValue: Int): Http2ServerSettings

  def getOutgoingControlFrameBufferSize: Int = outgoingControlFrameBufferSize
  def withOutgoingControlFrameBufferSize(newValue: Int): Http2ServerSettings

  def logFrames: Boolean
  def withLogFrames(shouldLog: Boolean): Http2ServerSettings

  def getPingInterval: Duration = Duration.ofMillis(pingInterval.toMillis)
  def withPingInterval(interval: Duration): Http2ServerSettings = withPingInterval(interval.toMillis.millis)

  def getPingTimeout: Duration = Duration.ofMillis(pingTimeout.toMillis)
  def withPingTimeout(timeout: Duration): Http2ServerSettings = withPingTimeout(timeout.toMillis.millis)

  /**
   * The maximum time a connection is kept open before the server closes it gracefully. When the age of a
   * connection exceeds this value, the server sends a GOAWAY frame, lets requests that are already in flight
   * complete within [[getMaxConnectionAgeGrace]], and then closes the connection. If the connection is
   * already being terminated when its age expires, for example because the server binding is being
   * terminated, the expiry has no effect and the termination in progress keeps its own deadline. The value
   * `ChronoUnit.FOREVER.getDuration` represents an infinite age, which disables this mechanism and is the
   * default.
   *
   * @since 2.0.0
   */
  def getMaxConnectionAge: Duration = JavaDurationConverter.toJava(maxConnectionAge)

  /**
   * Pass `ChronoUnit.FOREVER.getDuration` to disable the maximum connection age.
   *
   * @since 2.0.0
   */
  def withMaxConnectionAge(age: Duration): Http2ServerSettings =
    withMaxConnectionAge(JavaDurationConverter.toScala(age))

  /**
   * The time that requests in flight are given to complete after a connection reached the maximum
   * connection age and the GOAWAY frame was sent. When the grace period expires, the connection is closed
   * even if requests are still in flight. The value `ChronoUnit.FOREVER.getDuration` represents an infinite
   * grace period, which disables the limit, so that the connection is closed only once all requests in
   * flight have completed.
   *
   * @since 2.0.0
   */
  def getMaxConnectionAgeGrace: Duration = JavaDurationConverter.toJava(maxConnectionAgeGrace)

  /**
   * Pass `ChronoUnit.FOREVER.getDuration` for an infinite grace period.
   *
   * @since 2.0.0
   */
  def withMaxConnectionAgeGrace(grace: Duration): Http2ServerSettings =
    withMaxConnectionAgeGrace(JavaDurationConverter.toScala(grace))

  /**
   * The jitter applied to the maximum connection age per connection, as a fraction of the configured age:
   * with the default of 0.1 each connection is closed after between 90% and 110% of the configured age, so
   * that connections that were opened together are not all closed at the same time. 0 disables jitter.
   *
   * @since 2.0.0
   */
  def getMaxConnectionAgeJitter: Double = maxConnectionAgeJitter

  /**
   * @since 2.0.0
   */
  def withMaxConnectionAgeJitter(jitter: Double): Http2ServerSettings

  def getFrameTypeThrottleFrameTypes(): java.util.Set[String] = frameTypeThrottleFrameTypes.asJava

  /**
   * @since 2.0.0
   */
  def withFrameTypeThrottleFrameTypes(frameTypes: java.util.Set[String]): Http2ServerSettings =
    copy(frameTypeThrottleFrameTypes = frameTypes.asScala.toSet)

  def getFrameTypeThrottleCost(): Int = frameTypeThrottleCost

  /**
   * @since 2.0.0
   */
  def withFrameTypeThrottleCost(cost: Int): Http2ServerSettings = copy(frameTypeThrottleCost = cost)

  def getFrameTypeThrottleBurst(): Int = frameTypeThrottleBurst

  /**
   * @since 2.0.0
   */
  def withFrameTypeThrottleBurst(burst: Int): Http2ServerSettings = copy(frameTypeThrottleBurst = burst)

  def getFrameTypeThrottleInterval: Duration = Duration.ofMillis(frameTypeThrottleInterval.toMillis)

  def withFrameTypeThrottleInterval(interval: Duration): Http2ServerSettings =
    withFrameTypeThrottleInterval(interval.toMillis.millis)
}
object Http2ServerSettings extends SettingsCompanion[Http2ServerSettings] {
  def create(config: Config): Http2ServerSettings = scaladsl.settings.Http2ServerSettings(config)
  def create(configOverrides: String): Http2ServerSettings = scaladsl.settings.Http2ServerSettings(configOverrides)
}
