/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2020-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.javadsl.settings

import java.time.Duration
import java.util.Optional

import scala.concurrent.duration.DurationLong
import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

import org.apache.pekko
import pekko.http.impl.util.JavaDurationConverter
import pekko.http.scaladsl

trait Http2ClientSettings { self: scaladsl.settings.Http2ClientSettings.Http2ClientSettingsImpl =>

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
  def withHpackNeverIndexedHeaders(names: java.util.Set[String]): Http2ClientSettings =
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
  def withHpackIndexingPolicy(policy: HpackIndexingPolicy): Http2ClientSettings =
    (self: scaladsl.settings.Http2ClientSettings).withHpackIndexingPolicy(policy)

  /**
   * Whether this client sends a server-wide OPTIONS request for an absolute HTTP(S) URI without a path or query.
   * Disabled by default.
   *
   * @since 2.1.0
   */
  def getSendAsteriskOptions: Boolean = self.sendAsteriskOptions

  /**
   * Enable server-wide OPTIONS for peers that support asterisk-form requests.
   *
   * @since 2.1.0
   */
  def withSendAsteriskOptions(enabled: Boolean): Http2ClientSettings = self.withSendAsteriskOptions(enabled)

  def requestEntityChunkSize: Int
  def withRequestEntityChunkSize(newValue: Int): Http2ClientSettings = self.copy(requestEntityChunkSize = newValue)

  def incomingConnectionLevelBufferSize: Int
  def withIncomingConnectionLevelBufferSize(newValue: Int): Http2ClientSettings =
    self.copy(incomingConnectionLevelBufferSize = newValue)

  def incomingStreamLevelBufferSize: Int
  def withIncomingStreamLevelBufferSize(newValue: Int): Http2ClientSettings =
    copy(incomingStreamLevelBufferSize = newValue)

  def maxConcurrentStreams: Int
  def withMaxConcurrentStreams(newValue: Int): Http2ClientSettings = copy(maxConcurrentStreams = newValue)

  /**
   * The maximum size of a decoded header list that this endpoint is prepared to accept, in bytes. The value is
   * advertised to the peer via SETTINGS_MAX_HEADER_LIST_SIZE and the same limit is applied to the accumulated
   * header block fragments of a HEADERS frame and its CONTINUATION frames.
   *
   * @since 1.4.1
   */
  def maxHeaderListSize: Int

  /**
   * @since 1.4.1
   */
  def withMaxHeaderListSize(newValue: Int): Http2ClientSettings = copy(maxHeaderListSize = newValue)

  /**
   * The largest frame payload this endpoint accepts, in bytes. A larger incoming frame is rejected with a
   * FRAME_SIZE_ERROR on its frame header, before the payload is buffered. No larger SETTINGS_MAX_FRAME_SIZE is
   * advertised, so a peer that follows the spec keeps to the 16 KiB default and the extra room is leniency for peers
   * that do not. RFC 9113, section 4.2 constrains it to be between 16 KiB and 16 MiB - 1.
   *
   * @since 1.5.0
   */
  def maxFrameSize: Int

  /**
   * @since 1.5.0
   */
  def withMaxFrameSize(newValue: Int): Http2ClientSettings = copy(maxFrameSize = newValue)

  def outgoingControlFrameBufferSize: Int
  def withOutgoingControlFrameBufferSize(newValue: Int): Http2ClientSettings =
    copy(outgoingControlFrameBufferSize = newValue)

  def logFrames: Boolean
  def withLogFrames(shouldLog: Boolean): Http2ClientSettings = copy(logFrames = shouldLog)

  def getPingInterval: Duration = Duration.ofMillis(pingInterval.toMillis)
  def withPingInterval(interval: Duration): Http2ClientSettings = copy(pingInterval = interval.toMillis.millis)

  def getPingTimeout: Duration = Duration.ofMillis(pingTimeout.toMillis)
  def withPingTimeout(timeout: Duration): Http2ClientSettings = copy(pingTimeout = timeout.toMillis.millis)

  def getMaxPersistentAttempts: Int = maxPersistentAttempts
  def withMaxPersistentAttempts(max: Int): Http2ClientSettings = copy(maxPersistentAttempts = max)

  /**
   * Whether an open response declaring zero content bytes can expose trailing fields through its chunked entity.
   * Off by default to retain the known-empty response entity.
   *
   * @since 2.1.0
   */
  def getExposeZeroLengthResponseTrailers: Boolean = self.exposeZeroLengthResponseTrailers

  /**
   * Controls whether open, content-eligible zero-length responses expose trailers through a chunked entity.
   *
   * @since 2.1.0
   */
  def withExposeZeroLengthResponseTrailers(enabled: Boolean): Http2ClientSettings =
    copy(exposeZeroLengthResponseTrailers = enabled)

  /**
   * The maximum age of a connection created by `managedPersistentHttp2` or
   * `managedPersistentHttp2WithPriorKnowledge`. When the age of a connection exceeds this value, the connection
   * stops accepting new requests, lets requests that are already in flight complete within
   * [[getCompletionTimeout]], and is then closed. Later requests are sent on a new connection. The value
   * `ChronoUnit.FOREVER.getDuration` represents an infinite age, which disables this mechanism and is the
   * default.
   *
   * @since 2.0.0
   */
  def getPersistentConnectionMaxAge: Duration = JavaDurationConverter.toJava(persistentConnectionMaxAge)

  /**
   * Pass `ChronoUnit.FOREVER.getDuration` to disable the maximum connection age.
   *
   * @since 2.0.0
   */
  def withPersistentConnectionMaxAge(maxAge: Duration): Http2ClientSettings =
    self.withPersistentConnectionMaxAge(JavaDurationConverter.toScala(maxAge))

  /**
   * The jitter applied to the persistent connection maximum age per connection, as a fraction of the configured
   * age: with the default of 0.1 each connection is retired after between 90% and 110% of the configured age, so
   * that connections that were opened together are not all retired at the same time. 0 disables jitter.
   *
   * @since 2.0.0
   */
  def getPersistentConnectionMaxAgeJitter: Double = persistentConnectionMaxAgeJitter

  /**
   * @since 2.0.0
   */
  def withPersistentConnectionMaxAgeJitter(jitter: Double): Http2ClientSettings

  def getCompletionTimeout: Duration = Duration.ofMillis(completionTimeout.toMillis)
  def withCompletionTimeout(timeout: Duration): Http2ClientSettings = copy(completionTimeout = timeout.toMillis.millis)

  def getBaseConnectionBackoff: Duration = Duration.ofMillis(baseConnectionBackoff.toMillis)
  def withBaseConnectionBackoff(backoff: Duration): Http2ClientSettings =
    copy(baseConnectionBackoff = backoff.toMillis.millis)

  def getMaxConnectionBackoff: Duration = Duration.ofMillis(maxConnectionBackoff.toMillis)
  def withMaxConnectionBackoff(backoff: Duration): Http2ClientSettings =
    copy(maxConnectionBackoff = backoff.toMillis.millis)

  /**
   * @since 2.0.0
   */
  def getFrameTypeThrottleFrameTypes(): java.util.Set[String] = frameTypeThrottleFrameTypes.asJava

  /**
   * @since 2.0.0
   */
  def withFrameTypeThrottleFrameTypes(frameTypes: java.util.Set[String]): Http2ClientSettings =
    copy(frameTypeThrottleFrameTypes = frameTypes.asScala.toSet)

  /**
   * @since 2.0.0
   */
  def getFrameTypeThrottleCost(): Int = frameTypeThrottleCost

  /**
   * @since 2.0.0
   */
  def withFrameTypeThrottleCost(cost: Int): Http2ClientSettings = copy(frameTypeThrottleCost = cost)

  /**
   * @since 2.0.0
   */
  def getFrameTypeThrottleBurst(): Int = frameTypeThrottleBurst

  /**
   * @since 2.0.0
   */
  def withFrameTypeThrottleBurst(burst: Int): Http2ClientSettings = copy(frameTypeThrottleBurst = burst)

  /**
   * @since 2.0.0
   */
  def getFrameTypeThrottleInterval: Duration = Duration.ofMillis(frameTypeThrottleInterval.toMillis)

  /**
   * @since 2.0.0
   */
  def withFrameTypeThrottleInterval(interval: Duration): Http2ClientSettings =
    copy(frameTypeThrottleInterval = interval.toMillis.millis)

}
