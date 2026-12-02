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

package org.apache.pekko.http.scaladsl.settings

import org.apache.pekko
import pekko.annotation.DoNotInherit
import pekko.http.impl.settings.RoutingSettingsImpl
import pekko.http.impl.util.SettingsCompanionImpl

import com.typesafe.config.Config

/**
 * Public API but not intended for subclassing
 */
@DoNotInherit
abstract class RoutingSettings private[pekko] () extends pekko.http.javadsl.settings.RoutingSettings {
  // The released implementation is its own payload; the opted-in facade supplies its delegate.
  private[settings] def underlying: RoutingSettingsImpl = this.asInstanceOf[RoutingSettingsImpl]

  private def keepRangeOrder(updated: RoutingSettingsImpl): RoutingSettings =
    if (preserveRangeRequestOrder) new RoutingSettings.RequestOrdered(updated)
    else updated

  def verboseErrorMessages: Boolean
  def fileGetConditional: Boolean
  def renderVanityFooter: Boolean
  def rangeCountLimit: Int
  def rangeCoalescingThreshold: Long
  def decodeMaxBytesPerChunk: Int
  def decodeMaxSize: Long

  /**
   * Whether resources that live in a jar file are served through the JDK's jar file cache, the same cache the class
   * loader uses, instead of opening and parsing the jar file for every request.
   *
   * @since 2.0.0
   */
  def useJarFileCache: Boolean

  /**
   * Whether `getFromResource` rejects a resource name that contains a `..` segment, a backslash or a NUL character
   * instead of passing it to the class loader.
   *
   * @since 2.0.0
   */
  def rejectUnsafeResourceNames: Boolean

  /**
   * Whether to send surviving multipart byte ranges in request order for strict in-memory entities and regular files
   * served by `getFromFile`. For files, enabling it uses one lazily opened handle for positioned reads only when
   * at least two ranges remain after coalescing. Disabled by default. Other streamed entities still use ascending
   * byte-offset order.
   *
   * @since 2.1.0
   */
  final def preserveRangeRequestOrder: Boolean = this.isInstanceOf[RoutingSettings.RequestOrdered]

  /* Java APIs */
  def getVerboseErrorMessages: Boolean = this.verboseErrorMessages
  def getFileGetConditional: Boolean = this.fileGetConditional
  def getRenderVanityFooter: Boolean = this.renderVanityFooter
  def getRangeCountLimit: Int = this.rangeCountLimit
  def getRangeCoalescingThreshold: Long = this.rangeCoalescingThreshold
  def getDecodeMaxBytesPerChunk: Int = this.decodeMaxBytesPerChunk
  def getDecodeMaxSize: Long = this.decodeMaxSize

  /**
   * @since 2.0.0
   */
  def getUseJarFileCache: Boolean = this.useJarFileCache

  /**
   * @since 2.0.0
   */
  def getRejectUnsafeResourceNames: Boolean = this.rejectUnsafeResourceNames

  override def withVerboseErrorMessages(verboseErrorMessages: Boolean): RoutingSettings =
    keepRangeOrder(underlying.copy(verboseErrorMessages = verboseErrorMessages))
  override def withFileGetConditional(fileGetConditional: Boolean): RoutingSettings =
    keepRangeOrder(underlying.copy(fileGetConditional = fileGetConditional))
  override def withRenderVanityFooter(renderVanityFooter: Boolean): RoutingSettings =
    keepRangeOrder(underlying.copy(renderVanityFooter = renderVanityFooter))
  override def withRangeCountLimit(rangeCountLimit: Int): RoutingSettings =
    keepRangeOrder(underlying.copy(rangeCountLimit = rangeCountLimit))
  override def withRangeCoalescingThreshold(rangeCoalescingThreshold: Long): RoutingSettings =
    keepRangeOrder(underlying.copy(rangeCoalescingThreshold = rangeCoalescingThreshold))
  override def withDecodeMaxBytesPerChunk(decodeMaxBytesPerChunk: Int): RoutingSettings =
    keepRangeOrder(underlying.copy(decodeMaxBytesPerChunk = decodeMaxBytesPerChunk))
  override def withDecodeMaxSize(decodeMaxSize: Long): RoutingSettings =
    keepRangeOrder(underlying.copy(decodeMaxSize = decodeMaxSize))

  /**
   * @since 2.0.0
   */
  override def withUseJarFileCache(useJarFileCache: Boolean): RoutingSettings =
    keepRangeOrder(underlying.copy(useJarFileCache = useJarFileCache))

  /**
   * @since 2.0.0
   */
  override def withRejectUnsafeResourceNames(rejectUnsafeResourceNames: Boolean): RoutingSettings =
    keepRangeOrder(underlying.copy(rejectUnsafeResourceNames = rejectUnsafeResourceNames))

  /**
   * @since 2.1.0
   */
  override def withPreserveRangeRequestOrder(enabled: Boolean): RoutingSettings =
    if (enabled == preserveRangeRequestOrder) this
    else if (enabled) new RoutingSettings.RequestOrdered(underlying)
    else underlying
}

object RoutingSettings extends SettingsCompanion[RoutingSettings] {
  // Keep the released case class and its generated constructor, factory, copy and extractor intact.
  // Only settings that opt in carry this separate immutable representation.
  private final class RequestOrdered(override private[settings] val underlying: RoutingSettingsImpl)
      extends RoutingSettings with Serializable {
    override def verboseErrorMessages: Boolean = underlying.verboseErrorMessages
    override def fileGetConditional: Boolean = underlying.fileGetConditional
    override def renderVanityFooter: Boolean = underlying.renderVanityFooter
    override def rangeCountLimit: Int = underlying.rangeCountLimit
    override def rangeCoalescingThreshold: Long = underlying.rangeCoalescingThreshold
    override def decodeMaxBytesPerChunk: Int = underlying.decodeMaxBytesPerChunk
    override def decodeMaxSize: Long = underlying.decodeMaxSize
    override def useJarFileCache: Boolean = underlying.useJarFileCache
    override def rejectUnsafeResourceNames: Boolean = underlying.rejectUnsafeResourceNames

    override def equals(other: Any): Boolean = other match {
      case that: RequestOrdered => underlying == that.underlying
      case _                    => false
    }

    override def hashCode(): Int = 31 * underlying.hashCode() + 1

    override def toString: String = s"RequestOrderedRoutingSettings($underlying)"
  }

  private object Configured extends SettingsCompanionImpl[RoutingSettings]("pekko.http.routing") {
    private val RangeOrderPath = "preserve-range-request-order"

    override def fromSubConfig(root: Config, config: Config): RoutingSettings = {
      val settings = RoutingSettingsImpl.fromSubConfig(root, config)
      if (config.hasPath(RangeOrderPath) && config.getBoolean(RangeOrderPath))
        new RequestOrdered(settings)
      else settings
    }
  }

  override def apply(config: Config): RoutingSettings = Configured(config)
  override def apply(configOverrides: String): RoutingSettings = Configured(configOverrides)
}
