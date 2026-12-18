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

package org.apache.pekko.http.scaladsl.settings

import scala.concurrent.duration.Duration
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters._

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.annotation.DoNotInherit
import pekko.annotation.InternalApi
import pekko.http.impl.engine.http2.Http2Protocol
import pekko.http.impl.model.parser.CharacterClasses
import pekko.http.impl.util._
import pekko.http.javadsl
import pekko.http.javadsl.settings.HpackIndexingPolicy

import com.typesafe.config.Config

/**
 * INTERNAL API
 *
 * Settings which are common for server and client side.
 */
@InternalApi
@DoNotInherit
private[http] trait Http2CommonSettings {
  def requestEntityChunkSize: Int
  def incomingConnectionLevelBufferSize: Int
  def incomingStreamLevelBufferSize: Int
  private[http] def incomingFlowControlIsolatedStreams: Int = 0

  def minCollectStrictEntitySize: Int

  def logFrames: Boolean
  def maxConcurrentStreams: Int
  def maxHeaderListSize: Int
  def maxFrameSize: Int
  def outgoingControlFrameBufferSize: Int

  def pingInterval: FiniteDuration
  def pingTimeout: FiniteDuration
}

/**
 * INTERNAL API
 */
@InternalApi
private[http] object Http2CommonSettings {
  private[http] final case class HpackPolicyOptions(
      names: Set[String] = Set.empty,
      private val explicit: Option[HpackIndexingPolicy] = None) {

    val policy: HpackIndexingPolicy = explicit.getOrElse((name, _) => matchesNoIndexHeader(names, name))

    override def toString: String = "HpackPolicyOptions(<configured>)"
  }

  def explicitHpackPolicy(policy: HpackIndexingPolicy): HpackPolicyOptions =
    HpackPolicyOptions(explicit = Some(java.util.Objects.requireNonNull(policy)))

  private val standardPseudoHeaders = Set(":method", ":scheme", ":authority", ":path", ":status")

  // Match case insensitively without ever changing the encoded field name.
  def matchesNoIndexHeader(names: Set[String], name: String): Boolean =
    names.contains(name) || (name.forall(_ <= '\u007f') && names.contains(name.toRootLowerCase))

  def readHpackPolicyOptions(config: Config): Option[HpackPolicyOptions] = {
    val namesPath = "hpack-no-index-headers"
    val rawNames = if (config.hasPath(namesPath)) config.getStringList(namesPath).asScala.toList else Nil
    require(
      rawNames.forall(name =>
        standardPseudoHeaders.contains(name.toRootLowerCase) ||
        (name.nonEmpty && name.forall(c => CharacterClasses.tchar(c)))),
      s"$namesPath must contain valid HTTP field names or standard HTTP/2 pseudo-header names")
    val names = rawNames.iterator.map(_.toRootLowerCase).toSet
    Option.when(names.nonEmpty)(HpackPolicyOptions(names))
  }

  private val IsolatedStreamsPath = "incoming-flow-control-isolated-streams"

  def readIsolatedStreams(config: Config): Int =
    if (config.hasPath(IsolatedStreamsPath)) config.getInt(IsolatedStreamsPath) else 0

  def validate(settings: Http2CommonSettings): Unit = {
    import settings._
    if (pingInterval > Duration.Zero && pingTimeout > Duration.Zero) {
      require(
        pingTimeout <= pingInterval && pingInterval.toMillis % pingTimeout.toMillis == 0,
        s"ping-timeout must be less than and evenly divisible by the ping-interval ($pingInterval)")
    }
    require(incomingFlowControlIsolatedStreams >= 0, s"$IsolatedStreamsPath must be >= 0")
    if (incomingFlowControlIsolatedStreams > 0) {
      require(
        isolatedReceiveStreamBudget(settings) >= Http2Protocol.InitialWindowSize,
        "incoming-flow-control-isolated-streams requires enough connection and stream buffer space for " +
        "the protocol's initial 65535-byte stream window")
      require(minCollectStrictEntitySize <= Http2Protocol.InitialWindowSize,
        "incoming-flow-control-isolated-streams requires min-collect-strict-entity-size <= 65535")
    }
  }

  /** Retain a share for one more stream in addition to the configured number of paused streams. */
  def isolatedReceiveStreamBudget(settings: Http2CommonSettings): Int = {
    val shares = settings.incomingFlowControlIsolatedStreams.toLong + 1
    math.min(settings.incomingStreamLevelBufferSize.toLong, settings.incomingConnectionLevelBufferSize / shares).toInt
  }
}

/**
 * Placeholder for any kind of internal settings that might be interesting for HTTP/2 (like custom strategies)
 */
@InternalApi
@DoNotInherit
private[http] trait Http2InternalServerSettings

@ApiMayChange
@DoNotInherit
trait Http2ServerSettings extends javadsl.settings.Http2ServerSettings with Http2CommonSettings {
  self: Http2ServerSettings.Http2ServerSettingsImpl =>
  def requestEntityChunkSize: Int
  def withRequestEntityChunkSize(newValue: Int): Http2ServerSettings = copy(requestEntityChunkSize = newValue)

  def incomingConnectionLevelBufferSize: Int
  def withIncomingConnectionLevelBufferSize(newValue: Int): Http2ServerSettings =
    copy(incomingConnectionLevelBufferSize = newValue)

  def incomingStreamLevelBufferSize: Int
  def withIncomingStreamLevelBufferSize(newValue: Int): Http2ServerSettings =
    copy(incomingStreamLevelBufferSize = newValue)

  def minCollectStrictEntitySize: Int
  def withMinCollectStrictEntitySize(newValue: Int): Http2ServerSettings = copy(minCollectStrictEntitySize = newValue)

  def maxConcurrentStreams: Int
  override def withMaxConcurrentStreams(newValue: Int): Http2ServerSettings = copy(maxConcurrentStreams = newValue)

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
  override def withMaxHeaderListSize(newValue: Int): Http2ServerSettings = copy(maxHeaderListSize = newValue)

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
  override def withMaxFrameSize(newValue: Int): Http2ServerSettings = copy(maxFrameSize = newValue)

  def outgoingControlFrameBufferSize: Int
  override def withOutgoingControlFrameBufferSize(newValue: Int): Http2ServerSettings =
    copy(outgoingControlFrameBufferSize = newValue)

  def logFrames: Boolean
  override def withLogFrames(shouldLog: Boolean): Http2ServerSettings = copy(logFrames = shouldLog)

  def pingInterval: FiniteDuration
  def withPingInterval(time: FiniteDuration): Http2ServerSettings = copy(pingInterval = time)

  def pingTimeout: FiniteDuration
  def withPingTimeout(timeout: FiniteDuration): Http2ServerSettings = copy(pingTimeout = timeout)

  /**
   * The maximum time a connection is kept open before the server closes it gracefully. When the age of a
   * connection exceeds this value, the server sends a GOAWAY frame, lets requests that are already in flight
   * complete within [[maxConnectionAgeGrace]], and then closes the connection. If the connection is already
   * being terminated when its age expires, for example because the server binding is being terminated, the
   * expiry has no effect and the termination in progress keeps its own deadline. The value `Duration.Inf`
   * disables this mechanism and is the default.
   *
   * @since 2.0.0
   */
  def maxConnectionAge: Duration

  /**
   * @since 2.0.0
   */
  def withMaxConnectionAge(age: Duration): Http2ServerSettings = copy(maxConnectionAge = age)

  /**
   * The time that requests in flight are given to complete after a connection reached [[maxConnectionAge]]
   * and the GOAWAY frame was sent. When the grace period expires, the connection is closed even if requests
   * are still in flight. The value `Duration.Inf` disables the limit, so that the connection is closed only
   * once all requests in flight have completed.
   *
   * @since 2.0.0
   */
  def maxConnectionAgeGrace: Duration

  /**
   * @since 2.0.0
   */
  def withMaxConnectionAgeGrace(grace: Duration): Http2ServerSettings = copy(maxConnectionAgeGrace = grace)

  /**
   * The jitter applied to [[maxConnectionAge]] per connection, as a fraction of the configured age: with
   * the default of 0.1 each connection is closed after between 90% and 110% of the configured age, so that
   * connections that were opened together are not all closed at the same time. 0 disables jitter.
   *
   * @since 2.0.0
   */
  def maxConnectionAgeJitter: Double

  /**
   * @since 2.0.0
   */
  override def withMaxConnectionAgeJitter(jitter: Double): Http2ServerSettings =
    copy(maxConnectionAgeJitter = jitter)

  def frameTypeThrottleFrameTypes: Set[String]
  def withFrameTypeThrottleFrameTypes(frameTypes: Set[String]) = copy(frameTypeThrottleFrameTypes = frameTypes)

  def frameTypeThrottleCost: Int
  override def withFrameTypeThrottleCost(cost: Int) = copy(frameTypeThrottleCost = cost)

  def frameTypeThrottleBurst: Int
  override def withFrameTypeThrottleBurst(burst: Int) = copy(frameTypeThrottleBurst = burst)

  def frameTypeThrottleInterval: FiniteDuration
  def withFrameTypeThrottleInterval(interval: FiniteDuration) = copy(frameTypeThrottleInterval = interval)

  /**
   * Whether the HTTP/2 server exposes server-wide OPTIONS requests to the application.
   *
   * @since 2.1.0
   */
  def acceptAsteriskOptions: Boolean = self.asteriskOptionsEnabled

  /**
   * Configure whether the HTTP/2 server exposes server-wide OPTIONS requests. Disabled by default.
   *
   * @since 2.1.0
   */
  override def withAcceptAsteriskOptions(enabled: Boolean): Http2ServerSettings =
    if (enabled == acceptAsteriskOptions) this
    else copy(asteriskOptionsEnabled = enabled)

  /**
   * The receive-credit isolation count, or zero to keep the default flow-control policy.
   *
   * @since 2.1.0
   */
  override def incomingFlowControlIsolatedStreams: Int = self.isolatedReceiveStreams

  /**
   * Set the receive-credit isolation count. Zero keeps the default flow-control policy.
   *
   * @since 2.1.0
   */
  override def withIncomingFlowControlIsolatedStreams(count: Int): Http2ServerSettings =
    if (count == incomingFlowControlIsolatedStreams) this
    else copy(isolatedReceiveStreams = count)

  @InternalApi
  private[http] def internalSettings: Option[Http2InternalServerSettings]

  @InternalApi
  private[http] final def hpackPolicyOptions: Option[Http2CommonSettings.HpackPolicyOptions] =
    self.outboundHpackPolicy

  /**
   * Sets the outbound HPACK indexing policy, replacing the configured header-name list or a previously supplied policy.
   *
   * @since 2.1.0
   */
  override def withHpackIndexingPolicy(policy: HpackIndexingPolicy): Http2ServerSettings =
    copy(outboundHpackPolicy = Some(Http2CommonSettings.explicitHpackPolicy(policy)))

  @InternalApi
  private[http] def withInternalSettings(newValue: Http2InternalServerSettings): Http2ServerSettings =
    copy(internalSettings = Some(newValue))
}

@ApiMayChange
object Http2ServerSettings extends SettingsCompanion[Http2ServerSettings] {
  def apply(config: Config): Http2ServerSettings = Http2ServerSettingsImpl(config)
  def apply(configOverrides: String): Http2ServerSettings = Http2ServerSettingsImpl(configOverrides)

  private[http] case class Http2ServerSettingsImpl(
      maxConcurrentStreams: Int,
      maxHeaderListSize: Int,
      maxFrameSize: Int,
      requestEntityChunkSize: Int,
      incomingConnectionLevelBufferSize: Int,
      incomingStreamLevelBufferSize: Int,
      minCollectStrictEntitySize: Int,
      outgoingControlFrameBufferSize: Int,
      logFrames: Boolean,
      pingInterval: FiniteDuration,
      pingTimeout: FiniteDuration,
      maxConnectionAge: Duration,
      maxConnectionAgeGrace: Duration,
      maxConnectionAgeJitter: Double,
      frameTypeThrottleFrameTypes: Set[String],
      frameTypeThrottleCost: Int,
      frameTypeThrottleBurst: Int,
      frameTypeThrottleInterval: FiniteDuration,
      internalSettings: Option[Http2InternalServerSettings],
      asteriskOptionsEnabled: Boolean,
      outboundHpackPolicy: Option[Http2CommonSettings.HpackPolicyOptions],
      isolatedReceiveStreams: Int)
      extends Http2ServerSettings {
    require(maxConcurrentStreams > 0, "max-concurrent-streams must be > 0")
    require(maxHeaderListSize > 0, "max-header-list-size must be > 0")
    // RFC 9113, section 4.2: SETTINGS_MAX_FRAME_SIZE must be within these bounds
    require(maxFrameSize >= Http2Protocol.MinFrameSize && maxFrameSize <= Http2Protocol.MaxFrameSize,
      s"max-frame-size must be between ${Http2Protocol.MinFrameSize} and ${Http2Protocol.MaxFrameSize}")
    require(requestEntityChunkSize > 0, "request-entity-chunk-size must be > 0")
    require(incomingConnectionLevelBufferSize > 0, "incoming-connection-level-buffer-size must be > 0")
    require(incomingStreamLevelBufferSize > 0, "incoming-stream-level-buffer-size must be > 0")
    require(minCollectStrictEntitySize >= 0, "min-collect-strict-entity-size must be >= 0")
    require(minCollectStrictEntitySize <= incomingStreamLevelBufferSize,
      "min-collect-strict-entity-size <= incoming-stream-level-buffer-size")
    require(minCollectStrictEntitySize <= (incomingConnectionLevelBufferSize / maxConcurrentStreams),
      "min-collect-strict-entity-size <= incoming-connection-level-buffer-size / max-concurrent-streams")
    require(outgoingControlFrameBufferSize > 0, "outgoing-control-frame-buffer-size must be > 0")
    require(frameTypeThrottleFrameTypes.isEmpty || frameTypeThrottleCost > 0, "frame-type-throttle.cost must be > 0")
    require(frameTypeThrottleFrameTypes.isEmpty || frameTypeThrottleBurst >= 0,
      "frame-type-throttle.burst must be >= 0")
    require(frameTypeThrottleInterval.toMillis > 0, "frame-type-throttle.interval must be a positive duration")
    require(maxConnectionAge > Duration.Zero, "max-connection-age must be > 0 or 'infinite' to disable")
    require(maxConnectionAgeGrace >= Duration.Zero, "max-connection-age-grace must be >= 0 or 'infinite'")
    require(maxConnectionAgeJitter >= 0 && maxConnectionAgeJitter < 1,
      "max-connection-age-jitter must be >= 0 and < 1")
    Http2CommonSettings.validate(this)

    // Some public Scala withers infer this implementation as their result. Keep the published constructor
    // and copy descriptors; a copy compiled before these settings must preserve them on the receiver.
    def this(
        maxConcurrentStreams: Int,
        maxHeaderListSize: Int,
        maxFrameSize: Int,
        requestEntityChunkSize: Int,
        incomingConnectionLevelBufferSize: Int,
        incomingStreamLevelBufferSize: Int,
        minCollectStrictEntitySize: Int,
        outgoingControlFrameBufferSize: Int,
        logFrames: Boolean,
        pingInterval: FiniteDuration,
        pingTimeout: FiniteDuration,
        maxConnectionAge: Duration,
        maxConnectionAgeGrace: Duration,
        maxConnectionAgeJitter: Double,
        frameTypeThrottleFrameTypes: Set[String],
        frameTypeThrottleCost: Int,
        frameTypeThrottleBurst: Int,
        frameTypeThrottleInterval: FiniteDuration,
        internalSettings: Option[Http2InternalServerSettings]) =
      this(
        maxConcurrentStreams, maxHeaderListSize, maxFrameSize, requestEntityChunkSize,
        incomingConnectionLevelBufferSize, incomingStreamLevelBufferSize, minCollectStrictEntitySize,
        outgoingControlFrameBufferSize, logFrames, pingInterval, pingTimeout, maxConnectionAge,
        maxConnectionAgeGrace, maxConnectionAgeJitter, frameTypeThrottleFrameTypes, frameTypeThrottleCost,
        frameTypeThrottleBurst, frameTypeThrottleInterval, internalSettings, false, None, 0)

    def copy(
        maxConcurrentStreams: Int,
        maxHeaderListSize: Int,
        maxFrameSize: Int,
        requestEntityChunkSize: Int,
        incomingConnectionLevelBufferSize: Int,
        incomingStreamLevelBufferSize: Int,
        minCollectStrictEntitySize: Int,
        outgoingControlFrameBufferSize: Int,
        logFrames: Boolean,
        pingInterval: FiniteDuration,
        pingTimeout: FiniteDuration,
        maxConnectionAge: Duration,
        maxConnectionAgeGrace: Duration,
        maxConnectionAgeJitter: Double,
        frameTypeThrottleFrameTypes: Set[String],
        frameTypeThrottleCost: Int,
        frameTypeThrottleBurst: Int,
        frameTypeThrottleInterval: FiniteDuration,
        internalSettings: Option[Http2InternalServerSettings]): Http2ServerSettingsImpl =
      copy(
        maxConcurrentStreams, maxHeaderListSize, maxFrameSize, requestEntityChunkSize,
        incomingConnectionLevelBufferSize, incomingStreamLevelBufferSize, minCollectStrictEntitySize,
        outgoingControlFrameBufferSize, logFrames, pingInterval, pingTimeout, maxConnectionAge,
        maxConnectionAgeGrace, maxConnectionAgeJitter, frameTypeThrottleFrameTypes, frameTypeThrottleCost,
        frameTypeThrottleBurst, frameTypeThrottleInterval, internalSettings,
        asteriskOptionsEnabled = this.asteriskOptionsEnabled,
        outboundHpackPolicy = this.outboundHpackPolicy,
        isolatedReceiveStreams = this.isolatedReceiveStreams)

    def copy(
        maxConcurrentStreams: Int = this.maxConcurrentStreams,
        maxHeaderListSize: Int = this.maxHeaderListSize,
        maxFrameSize: Int = this.maxFrameSize,
        requestEntityChunkSize: Int = this.requestEntityChunkSize,
        incomingConnectionLevelBufferSize: Int = this.incomingConnectionLevelBufferSize,
        incomingStreamLevelBufferSize: Int = this.incomingStreamLevelBufferSize,
        minCollectStrictEntitySize: Int = this.minCollectStrictEntitySize,
        outgoingControlFrameBufferSize: Int = this.outgoingControlFrameBufferSize,
        logFrames: Boolean = this.logFrames,
        pingInterval: FiniteDuration = this.pingInterval,
        pingTimeout: FiniteDuration = this.pingTimeout,
        maxConnectionAge: Duration = this.maxConnectionAge,
        maxConnectionAgeGrace: Duration = this.maxConnectionAgeGrace,
        maxConnectionAgeJitter: Double = this.maxConnectionAgeJitter,
        frameTypeThrottleFrameTypes: Set[String] = this.frameTypeThrottleFrameTypes,
        frameTypeThrottleCost: Int = this.frameTypeThrottleCost,
        frameTypeThrottleBurst: Int = this.frameTypeThrottleBurst,
        frameTypeThrottleInterval: FiniteDuration = this.frameTypeThrottleInterval,
        internalSettings: Option[Http2InternalServerSettings] = this.internalSettings,
        asteriskOptionsEnabled: Boolean = this.asteriskOptionsEnabled,
        outboundHpackPolicy: Option[Http2CommonSettings.HpackPolicyOptions] =
          this.outboundHpackPolicy,
        isolatedReceiveStreams: Int = this.isolatedReceiveStreams): Http2ServerSettingsImpl =
      new Http2ServerSettingsImpl(
        maxConcurrentStreams, maxHeaderListSize, maxFrameSize, requestEntityChunkSize,
        incomingConnectionLevelBufferSize, incomingStreamLevelBufferSize, minCollectStrictEntitySize,
        outgoingControlFrameBufferSize, logFrames, pingInterval, pingTimeout, maxConnectionAge,
        maxConnectionAgeGrace, maxConnectionAgeJitter, frameTypeThrottleFrameTypes, frameTypeThrottleCost,
        frameTypeThrottleBurst, frameTypeThrottleInterval, internalSettings, asteriskOptionsEnabled,
        outboundHpackPolicy, isolatedReceiveStreams)
  }

  private[http] object Http2ServerSettingsImpl
      extends pekko.http.impl.util.SettingsCompanionImpl[Http2ServerSettingsImpl]("pekko.http.server.http2") {
    // Preserve the released factory descriptor as well as the constructor and copy descriptors.
    def apply(
        maxConcurrentStreams: Int,
        maxHeaderListSize: Int,
        maxFrameSize: Int,
        requestEntityChunkSize: Int,
        incomingConnectionLevelBufferSize: Int,
        incomingStreamLevelBufferSize: Int,
        minCollectStrictEntitySize: Int,
        outgoingControlFrameBufferSize: Int,
        logFrames: Boolean,
        pingInterval: FiniteDuration,
        pingTimeout: FiniteDuration,
        maxConnectionAge: Duration,
        maxConnectionAgeGrace: Duration,
        maxConnectionAgeJitter: Double,
        frameTypeThrottleFrameTypes: Set[String],
        frameTypeThrottleCost: Int,
        frameTypeThrottleBurst: Int,
        frameTypeThrottleInterval: FiniteDuration,
        internalSettings: Option[Http2InternalServerSettings]): Http2ServerSettingsImpl =
      new Http2ServerSettingsImpl(
        maxConcurrentStreams, maxHeaderListSize, maxFrameSize, requestEntityChunkSize,
        incomingConnectionLevelBufferSize, incomingStreamLevelBufferSize, minCollectStrictEntitySize,
        outgoingControlFrameBufferSize, logFrames, pingInterval, pingTimeout, maxConnectionAge,
        maxConnectionAgeGrace, maxConnectionAgeJitter, frameTypeThrottleFrameTypes, frameTypeThrottleCost,
        frameTypeThrottleBurst, frameTypeThrottleInterval, internalSettings)

    def fromSubConfig(root: Config, c: Config): Http2ServerSettingsImpl = Http2ServerSettingsImpl(
      maxConcurrentStreams = c.getInt("max-concurrent-streams"),
      maxHeaderListSize = c.getIntBytes("max-header-list-size"),
      maxFrameSize = c.getIntBytes("max-frame-size"),
      requestEntityChunkSize = c.getIntBytes("request-entity-chunk-size"),
      incomingConnectionLevelBufferSize = c.getIntBytes("incoming-connection-level-buffer-size"),
      incomingStreamLevelBufferSize = c.getIntBytes("incoming-stream-level-buffer-size"),
      minCollectStrictEntitySize = c.getIntBytes("min-collect-strict-entity-size"),
      outgoingControlFrameBufferSize = c.getIntBytes("outgoing-control-frame-buffer-size"),
      logFrames = c.getBoolean("log-frames"),
      pingInterval = c.getFiniteDuration("ping-interval"),
      pingTimeout = c.getFiniteDuration("ping-timeout"),
      maxConnectionAge = c.getPotentiallyInfiniteDuration("max-connection-age"),
      maxConnectionAgeGrace = c.getPotentiallyInfiniteDuration("max-connection-age-grace"),
      maxConnectionAgeJitter = c.getDouble("max-connection-age-jitter"),
      frameTypeThrottleFrameTypes = c.getStringList("frame-type-throttle.frame-types").asScala.toSet,
      frameTypeThrottleCost = c.getInt("frame-type-throttle.cost"),
      frameTypeThrottleBurst = c.getInt("frame-type-throttle.burst"),
      frameTypeThrottleInterval = c.getFiniteDuration("frame-type-throttle.interval"),
      internalSettings = None,
      asteriskOptionsEnabled = c.hasPath("accept-asterisk-options") && c.getBoolean("accept-asterisk-options"),
      outboundHpackPolicy = Http2CommonSettings.readHpackPolicyOptions(c),
      isolatedReceiveStreams = Http2CommonSettings.readIsolatedStreams(c)
    )
  }
}

/**
 * Placeholder for any kind of internal settings that might be interesting for HTTP/2 (like custom strategies)
 */
@InternalApi
@DoNotInherit
private[http] trait Http2InternalClientSettings

@ApiMayChange
@DoNotInherit
trait Http2ClientSettings extends javadsl.settings.Http2ClientSettings with Http2CommonSettings {
  self: Http2ClientSettings.Http2ClientSettingsImpl =>
  def requestEntityChunkSize: Int
  override def withRequestEntityChunkSize(newValue: Int): Http2ClientSettings = copy(requestEntityChunkSize = newValue)

  def incomingConnectionLevelBufferSize: Int
  override def withIncomingConnectionLevelBufferSize(newValue: Int): Http2ClientSettings =
    copy(incomingConnectionLevelBufferSize = newValue)

  def incomingStreamLevelBufferSize: Int
  override def withIncomingStreamLevelBufferSize(newValue: Int): Http2ClientSettings =
    copy(incomingStreamLevelBufferSize = newValue)

  def minCollectStrictEntitySize: Int = 0 // not yet supported on client side

  def maxConcurrentStreams: Int
  override def withMaxConcurrentStreams(newValue: Int): Http2ClientSettings = copy(maxConcurrentStreams = newValue)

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
  override def withMaxHeaderListSize(newValue: Int): Http2ClientSettings = copy(maxHeaderListSize = newValue)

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
  override def withMaxFrameSize(newValue: Int): Http2ClientSettings = copy(maxFrameSize = newValue)

  def outgoingControlFrameBufferSize: Int
  override def withOutgoingControlFrameBufferSize(newValue: Int): Http2ClientSettings =
    copy(outgoingControlFrameBufferSize = newValue)

  def logFrames: Boolean
  override def withLogFrames(shouldLog: Boolean): Http2ClientSettings = copy(logFrames = shouldLog)

  def pingInterval: FiniteDuration
  def withPingInterval(time: FiniteDuration): Http2ClientSettings = copy(pingInterval = time)

  def pingTimeout: FiniteDuration
  def withPingTimeout(timeout: FiniteDuration): Http2ClientSettings = copy(pingTimeout = timeout)

  def maxPersistentAttempts: Int
  override def withMaxPersistentAttempts(max: Int): Http2ClientSettings = copy(maxPersistentAttempts = max)

  /**
   * Whether to expose trailers through a chunked entity for an open, content-eligible response declaring zero
   * content bytes. Off by default to retain the known-empty response entity.
   *
   * @since 2.1.0
   */
  def exposeZeroLengthResponseTrailers: Boolean = false

  /**
   * Controls whether open, content-eligible zero-length responses expose trailers through a chunked entity.
   *
   * @since 2.1.0
   */
  override def withExposeZeroLengthResponseTrailers(enabled: Boolean): Http2ClientSettings =
    copy(exposeZeroLengthResponseTrailers = enabled)

  /**
   * The maximum age of a connection created by `managedPersistentHttp2` or
   * `managedPersistentHttp2WithPriorKnowledge`. When the age of a connection exceeds this value, the connection
   * stops accepting new requests, lets requests that are already in flight complete within [[completionTimeout]],
   * and is then closed. Later requests are sent on a new connection. The value `Duration.Inf` disables this
   * mechanism and is the default.
   *
   * @since 2.0.0
   */
  def persistentConnectionMaxAge: Duration

  /**
   * @since 2.0.0
   */
  def withPersistentConnectionMaxAge(maxAge: Duration): Http2ClientSettings =
    copy(persistentConnectionMaxAge = maxAge)

  /**
   * The jitter applied to [[persistentConnectionMaxAge]] per connection, as a fraction of the configured age:
   * with the default of 0.1 each connection is retired after between 90% and 110% of the configured age, so
   * that connections that were opened together are not all retired at the same time. 0 disables jitter.
   *
   * @since 2.0.0
   */
  def persistentConnectionMaxAgeJitter: Double

  /**
   * @since 2.0.0
   */
  override def withPersistentConnectionMaxAgeJitter(jitter: Double): Http2ClientSettings =
    copy(persistentConnectionMaxAgeJitter = jitter)

  def completionTimeout: FiniteDuration
  def withCompletionTimeout(timeout: FiniteDuration): Http2ClientSettings = copy(completionTimeout = timeout)

  def baseConnectionBackoff: FiniteDuration
  def withBaseConnectionBackoff(backoff: FiniteDuration): Http2ClientSettings = copy(baseConnectionBackoff = backoff)

  def maxConnectionBackoff: FiniteDuration
  def withMaxConnectionBackoff(backoff: FiniteDuration): Http2ClientSettings = copy(maxConnectionBackoff = backoff)

  /**
   * The frame types to rate-limit on incoming frames, using the same aliases as the server-side
   * `frame-type-throttle.frame-types`. An empty set disables the throttle.
   *
   * @since 2.0.0
   */
  def frameTypeThrottleFrameTypes: Set[String]

  /**
   * @since 2.0.0
   */
  def withFrameTypeThrottleFrameTypes(frameTypes: Set[String]): Http2ClientSettings =
    copy(frameTypeThrottleFrameTypes = frameTypes)

  /**
   * @since 2.0.0
   */
  def frameTypeThrottleCost: Int

  /**
   * @since 2.0.0
   */
  override def withFrameTypeThrottleCost(cost: Int): Http2ClientSettings = copy(frameTypeThrottleCost = cost)

  /**
   * @since 2.0.0
   */
  def frameTypeThrottleBurst: Int

  /**
   * @since 2.0.0
   */
  override def withFrameTypeThrottleBurst(burst: Int): Http2ClientSettings = copy(frameTypeThrottleBurst = burst)

  /**
   * @since 2.0.0
   */
  def frameTypeThrottleInterval: FiniteDuration

  /**
   * @since 2.0.0
   */
  def withFrameTypeThrottleInterval(interval: FiniteDuration): Http2ClientSettings =
    copy(frameTypeThrottleInterval = interval)

  /**
   * Whether this client sends a server-wide OPTIONS request for an absolute HTTP(S) URI without a path or query.
   * Disabled by default.
   *
   * @since 2.1.0
   */
  def sendAsteriskOptions: Boolean = self.sendAsteriskOptionsEnabled

  /**
   * Enable server-wide OPTIONS for peers that support asterisk-form requests.
   *
   * @since 2.1.0
   */
  override def withSendAsteriskOptions(enabled: Boolean): Http2ClientSettings =
    if (enabled == sendAsteriskOptions) this
    else copy(sendAsteriskOptionsEnabled = enabled)

  /**
   * The receive-credit isolation count, or zero to keep the default flow-control policy.
   *
   * @since 2.1.0
   */
  override def incomingFlowControlIsolatedStreams: Int = self.isolatedReceiveStreams

  /**
   * Set the receive-credit isolation count. Zero keeps the default flow-control policy.
   *
   * @since 2.1.0
   */
  override def withIncomingFlowControlIsolatedStreams(count: Int): Http2ClientSettings =
    if (count == incomingFlowControlIsolatedStreams) this
    else copy(isolatedReceiveStreams = count)

  @InternalApi
  private[http] def internalSettings: Option[Http2InternalClientSettings]

  @InternalApi
  private[http] final def hpackPolicyOptions: Option[Http2CommonSettings.HpackPolicyOptions] =
    self.outboundHpackPolicy

  /**
   * Sets the outbound HPACK indexing policy, replacing the configured header-name list or a previously supplied policy.
   *
   * @since 2.1.0
   */
  override def withHpackIndexingPolicy(policy: HpackIndexingPolicy): Http2ClientSettings =
    copy(outboundHpackPolicy = Some(Http2CommonSettings.explicitHpackPolicy(policy)))

  @InternalApi
  private[http] def withInternalSettings(newValue: Http2InternalClientSettings): Http2ClientSettings =
    copy(internalSettings = Some(newValue))
}

@ApiMayChange
object Http2ClientSettings extends SettingsCompanion[Http2ClientSettings] {
  def apply(config: Config): Http2ClientSettings = Http2ClientSettingsImpl(config)
  def apply(configOverrides: String): Http2ClientSettings = Http2ClientSettingsImpl(configOverrides)

  private[http] case class Http2ClientSettingsImpl(
      maxConcurrentStreams: Int,
      maxHeaderListSize: Int,
      maxFrameSize: Int,
      requestEntityChunkSize: Int,
      incomingConnectionLevelBufferSize: Int,
      incomingStreamLevelBufferSize: Int,
      outgoingControlFrameBufferSize: Int,
      logFrames: Boolean,
      pingInterval: FiniteDuration,
      pingTimeout: FiniteDuration,
      maxPersistentAttempts: Int,
      persistentConnectionMaxAge: Duration,
      persistentConnectionMaxAgeJitter: Double,
      completionTimeout: FiniteDuration,
      baseConnectionBackoff: FiniteDuration,
      maxConnectionBackoff: FiniteDuration,
      frameTypeThrottleFrameTypes: Set[String],
      frameTypeThrottleCost: Int,
      frameTypeThrottleBurst: Int,
      frameTypeThrottleInterval: FiniteDuration,
      internalSettings: Option[Http2InternalClientSettings],
      outboundHpackPolicy: Option[Http2CommonSettings.HpackPolicyOptions],
      override val exposeZeroLengthResponseTrailers: Boolean,
      sendAsteriskOptionsEnabled: Boolean,
      isolatedReceiveStreams: Int)
      extends Http2ClientSettings with javadsl.settings.Http2ClientSettings {
    require(maxConcurrentStreams >= 0, "max-concurrent-streams must be >= 0")
    require(maxHeaderListSize > 0, "max-header-list-size must be > 0")
    // RFC 9113, section 4.2: SETTINGS_MAX_FRAME_SIZE must be within these bounds
    require(maxFrameSize >= Http2Protocol.MinFrameSize && maxFrameSize <= Http2Protocol.MaxFrameSize,
      s"max-frame-size must be between ${Http2Protocol.MinFrameSize} and ${Http2Protocol.MaxFrameSize}")
    require(requestEntityChunkSize > 0, "request-entity-chunk-size must be > 0")
    require(incomingConnectionLevelBufferSize > 0, "incoming-connection-level-buffer-size must be > 0")
    require(incomingStreamLevelBufferSize > 0, "incoming-stream-level-buffer-size must be > 0")
    require(outgoingControlFrameBufferSize > 0, "outgoing-control-frame-buffer-size must be > 0")
    require(maxPersistentAttempts >= 0, "max-persistent-attempts must be >= 0")
    require(persistentConnectionMaxAge > Duration.Zero,
      "persistent-connection-max-age must be > 0 or 'infinite' to disable")
    require(persistentConnectionMaxAgeJitter >= 0 && persistentConnectionMaxAgeJitter < 1,
      "persistent-connection-max-age-jitter must be >= 0 and < 1")
    require(completionTimeout > Duration.Zero, "completion-timeout must be > 0")
    require(baseConnectionBackoff <= maxConnectionBackoff, "base-connection-backoff must be <= max-connection-backoff")
    require(frameTypeThrottleFrameTypes.isEmpty || frameTypeThrottleCost > 0, "frame-type-throttle.cost must be > 0")
    require(frameTypeThrottleFrameTypes.isEmpty || frameTypeThrottleBurst >= 0,
      "frame-type-throttle.burst must be >= 0")
    require(frameTypeThrottleInterval.toMillis > 0, "frame-type-throttle.interval must be a positive duration")
    Http2CommonSettings.validate(this)

    // Public setters can infer this implementation as their return type. Retain the released JVM
    // constructor and copy descriptors, preserving all current options when an existing caller copies settings.
    def this(
        maxConcurrentStreams: Int,
        maxHeaderListSize: Int,
        maxFrameSize: Int,
        requestEntityChunkSize: Int,
        incomingConnectionLevelBufferSize: Int,
        incomingStreamLevelBufferSize: Int,
        outgoingControlFrameBufferSize: Int,
        logFrames: Boolean,
        pingInterval: FiniteDuration,
        pingTimeout: FiniteDuration,
        maxPersistentAttempts: Int,
        persistentConnectionMaxAge: Duration,
        persistentConnectionMaxAgeJitter: Double,
        completionTimeout: FiniteDuration,
        baseConnectionBackoff: FiniteDuration,
        maxConnectionBackoff: FiniteDuration,
        frameTypeThrottleFrameTypes: Set[String],
        frameTypeThrottleCost: Int,
        frameTypeThrottleBurst: Int,
        frameTypeThrottleInterval: FiniteDuration,
        internalSettings: Option[Http2InternalClientSettings]) =
      this(maxConcurrentStreams, maxHeaderListSize, maxFrameSize, requestEntityChunkSize,
        incomingConnectionLevelBufferSize, incomingStreamLevelBufferSize, outgoingControlFrameBufferSize,
        logFrames, pingInterval, pingTimeout, maxPersistentAttempts, persistentConnectionMaxAge,
        persistentConnectionMaxAgeJitter, completionTimeout, baseConnectionBackoff, maxConnectionBackoff,
        frameTypeThrottleFrameTypes, frameTypeThrottleCost, frameTypeThrottleBurst, frameTypeThrottleInterval,
        internalSettings, None, false, false, 0)

    def copy(
        maxConcurrentStreams: Int,
        maxHeaderListSize: Int,
        maxFrameSize: Int,
        requestEntityChunkSize: Int,
        incomingConnectionLevelBufferSize: Int,
        incomingStreamLevelBufferSize: Int,
        outgoingControlFrameBufferSize: Int,
        logFrames: Boolean,
        pingInterval: FiniteDuration,
        pingTimeout: FiniteDuration,
        maxPersistentAttempts: Int,
        persistentConnectionMaxAge: Duration,
        persistentConnectionMaxAgeJitter: Double,
        completionTimeout: FiniteDuration,
        baseConnectionBackoff: FiniteDuration,
        maxConnectionBackoff: FiniteDuration,
        frameTypeThrottleFrameTypes: Set[String],
        frameTypeThrottleCost: Int,
        frameTypeThrottleBurst: Int,
        frameTypeThrottleInterval: FiniteDuration,
        internalSettings: Option[Http2InternalClientSettings]): Http2ClientSettingsImpl =
      copy(maxConcurrentStreams, maxHeaderListSize, maxFrameSize, requestEntityChunkSize,
        incomingConnectionLevelBufferSize, incomingStreamLevelBufferSize, outgoingControlFrameBufferSize,
        logFrames, pingInterval, pingTimeout, maxPersistentAttempts, persistentConnectionMaxAge,
        persistentConnectionMaxAgeJitter, completionTimeout, baseConnectionBackoff, maxConnectionBackoff,
        frameTypeThrottleFrameTypes, frameTypeThrottleCost, frameTypeThrottleBurst, frameTypeThrottleInterval,
        internalSettings, outboundHpackPolicy = this.outboundHpackPolicy,
        exposeZeroLengthResponseTrailers = this.exposeZeroLengthResponseTrailers,
        sendAsteriskOptionsEnabled = this.sendAsteriskOptionsEnabled,
        isolatedReceiveStreams = this.isolatedReceiveStreams)

    def copy(
        maxConcurrentStreams: Int = this.maxConcurrentStreams,
        maxHeaderListSize: Int = this.maxHeaderListSize,
        maxFrameSize: Int = this.maxFrameSize,
        requestEntityChunkSize: Int = this.requestEntityChunkSize,
        incomingConnectionLevelBufferSize: Int = this.incomingConnectionLevelBufferSize,
        incomingStreamLevelBufferSize: Int = this.incomingStreamLevelBufferSize,
        outgoingControlFrameBufferSize: Int = this.outgoingControlFrameBufferSize,
        logFrames: Boolean = this.logFrames,
        pingInterval: FiniteDuration = this.pingInterval,
        pingTimeout: FiniteDuration = this.pingTimeout,
        maxPersistentAttempts: Int = this.maxPersistentAttempts,
        persistentConnectionMaxAge: Duration = this.persistentConnectionMaxAge,
        persistentConnectionMaxAgeJitter: Double = this.persistentConnectionMaxAgeJitter,
        completionTimeout: FiniteDuration = this.completionTimeout,
        baseConnectionBackoff: FiniteDuration = this.baseConnectionBackoff,
        maxConnectionBackoff: FiniteDuration = this.maxConnectionBackoff,
        frameTypeThrottleFrameTypes: Set[String] = this.frameTypeThrottleFrameTypes,
        frameTypeThrottleCost: Int = this.frameTypeThrottleCost,
        frameTypeThrottleBurst: Int = this.frameTypeThrottleBurst,
        frameTypeThrottleInterval: FiniteDuration = this.frameTypeThrottleInterval,
        internalSettings: Option[Http2InternalClientSettings] = this.internalSettings,
        outboundHpackPolicy: Option[Http2CommonSettings.HpackPolicyOptions] =
          this.outboundHpackPolicy,
        exposeZeroLengthResponseTrailers: Boolean = this.exposeZeroLengthResponseTrailers,
        sendAsteriskOptionsEnabled: Boolean = this.sendAsteriskOptionsEnabled,
        isolatedReceiveStreams: Int = this.isolatedReceiveStreams): Http2ClientSettingsImpl =
      new Http2ClientSettingsImpl(maxConcurrentStreams, maxHeaderListSize, maxFrameSize,
        requestEntityChunkSize, incomingConnectionLevelBufferSize, incomingStreamLevelBufferSize,
        outgoingControlFrameBufferSize, logFrames, pingInterval, pingTimeout, maxPersistentAttempts,
        persistentConnectionMaxAge, persistentConnectionMaxAgeJitter, completionTimeout,
        baseConnectionBackoff, maxConnectionBackoff, frameTypeThrottleFrameTypes, frameTypeThrottleCost,
        frameTypeThrottleBurst, frameTypeThrottleInterval, internalSettings, outboundHpackPolicy,
        exposeZeroLengthResponseTrailers, sendAsteriskOptionsEnabled, isolatedReceiveStreams)
  }

  private[http] object Http2ClientSettingsImpl
      extends pekko.http.impl.util.SettingsCompanionImpl[Http2ClientSettingsImpl]("pekko.http.client.http2") {
    // Preserve the released factory signatures; the legacy factory leaves the option disabled.
    def apply(
        maxConcurrentStreams: Int,
        maxHeaderListSize: Int,
        maxFrameSize: Int,
        requestEntityChunkSize: Int,
        incomingConnectionLevelBufferSize: Int,
        incomingStreamLevelBufferSize: Int,
        outgoingControlFrameBufferSize: Int,
        logFrames: Boolean,
        pingInterval: FiniteDuration,
        pingTimeout: FiniteDuration,
        maxPersistentAttempts: Int,
        persistentConnectionMaxAge: Duration,
        persistentConnectionMaxAgeJitter: Double,
        completionTimeout: FiniteDuration,
        baseConnectionBackoff: FiniteDuration,
        maxConnectionBackoff: FiniteDuration,
        frameTypeThrottleFrameTypes: Set[String],
        frameTypeThrottleCost: Int,
        frameTypeThrottleBurst: Int,
        frameTypeThrottleInterval: FiniteDuration,
        internalSettings: Option[Http2InternalClientSettings]): Http2ClientSettingsImpl =
      new Http2ClientSettingsImpl(
        maxConcurrentStreams, maxHeaderListSize, maxFrameSize, requestEntityChunkSize,
        incomingConnectionLevelBufferSize, incomingStreamLevelBufferSize, outgoingControlFrameBufferSize,
        logFrames, pingInterval, pingTimeout, maxPersistentAttempts, persistentConnectionMaxAge,
        persistentConnectionMaxAgeJitter, completionTimeout, baseConnectionBackoff, maxConnectionBackoff,
        frameTypeThrottleFrameTypes, frameTypeThrottleCost, frameTypeThrottleBurst, frameTypeThrottleInterval,
        internalSettings)

    def fromSubConfig(root: Config, c: Config): Http2ClientSettingsImpl = Http2ClientSettingsImpl(
      maxConcurrentStreams = c.getInt("max-concurrent-streams"),
      maxHeaderListSize = c.getIntBytes("max-header-list-size"),
      maxFrameSize = c.getIntBytes("max-frame-size"),
      requestEntityChunkSize = c.getIntBytes("request-entity-chunk-size"),
      incomingConnectionLevelBufferSize = c.getIntBytes("incoming-connection-level-buffer-size"),
      incomingStreamLevelBufferSize = c.getIntBytes("incoming-stream-level-buffer-size"),
      outgoingControlFrameBufferSize = c.getIntBytes("outgoing-control-frame-buffer-size"),
      logFrames = c.getBoolean("log-frames"),
      pingInterval = c.getFiniteDuration("ping-interval"),
      pingTimeout = c.getFiniteDuration("ping-timeout"),
      maxPersistentAttempts = c.getInt("max-persistent-attempts"),
      // A directly supplied Config may omit this setting or mask it with null.
      exposeZeroLengthResponseTrailers = c.hasPath("expose-zero-length-response-trailers") &&
        c.getBoolean("expose-zero-length-response-trailers"),
      persistentConnectionMaxAge = c.getPotentiallyInfiniteDuration("persistent-connection-max-age"),
      persistentConnectionMaxAgeJitter = c.getDouble("persistent-connection-max-age-jitter"),
      completionTimeout = c.getFiniteDuration("completion-timeout"),
      baseConnectionBackoff = c.getFiniteDuration("base-connection-backoff"),
      maxConnectionBackoff = c.getFiniteDuration("max-connection-backoff"),
      frameTypeThrottleFrameTypes = c.getStringList("frame-type-throttle.frame-types").asScala.toSet,
      frameTypeThrottleCost = c.getInt("frame-type-throttle.cost"),
      frameTypeThrottleBurst = c.getInt("frame-type-throttle.burst"),
      frameTypeThrottleInterval = c.getFiniteDuration("frame-type-throttle.interval"),
      internalSettings = None,
      outboundHpackPolicy = Http2CommonSettings.readHpackPolicyOptions(c),
      sendAsteriskOptionsEnabled = c.hasPath("send-asterisk-options") && c.getBoolean("send-asterisk-options"),
      isolatedReceiveStreams = Http2CommonSettings.readIsolatedStreams(c)
    )
  }
}
