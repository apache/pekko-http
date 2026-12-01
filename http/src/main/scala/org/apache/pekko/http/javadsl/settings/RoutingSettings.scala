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

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.annotation.DoNotInherit
import pekko.http.scaladsl

import com.typesafe.config.Config

/**
 * Public API but not intended for subclassing
 */
@DoNotInherit
abstract class RoutingSettings private[pekko] () { self: scaladsl.settings.RoutingSettings =>
  private def scalaSettings: scaladsl.settings.RoutingSettings = self

  def getVerboseErrorMessages: Boolean
  def getFileGetConditional: Boolean
  def getRenderVanityFooter: Boolean
  def getRangeCountLimit: Int
  def getRangeCoalescingThreshold: Long
  def getDecodeMaxBytesPerChunk: Int

  /**
   * @since 2.0.0
   */
  def getUseJarFileCache: Boolean

  /**
   * Whether `getFromResource` rejects a resource name that contains a `..` segment, a backslash or a NUL character
   * instead of passing it to the class loader.
   *
   * @since 2.0.0
   */
  def getRejectUnsafeResourceNames: Boolean

  /**
   * Whether to send surviving multipart byte ranges in request order for strict in-memory entities and regular files
   * served by `getFromFile`. For files, enabling it uses one lazily opened handle for positioned reads only when
   * at least two ranges remain after coalescing. Disabled by default. Other streamed entities still use ascending
   * byte-offset order.
   *
   * @since 2.1.0
   */
  final def getPreserveRangeRequestOrder: Boolean = scalaSettings.preserveRangeRequestOrder

  def withVerboseErrorMessages(verboseErrorMessages: Boolean): RoutingSettings =
    scalaSettings.withVerboseErrorMessages(verboseErrorMessages)
  def withFileGetConditional(fileGetConditional: Boolean): RoutingSettings =
    scalaSettings.withFileGetConditional(fileGetConditional)
  def withRenderVanityFooter(renderVanityFooter: Boolean): RoutingSettings =
    scalaSettings.withRenderVanityFooter(renderVanityFooter)
  def withRangeCountLimit(rangeCountLimit: Int): RoutingSettings =
    scalaSettings.withRangeCountLimit(rangeCountLimit)
  def withRangeCoalescingThreshold(rangeCoalescingThreshold: Long): RoutingSettings =
    scalaSettings.withRangeCoalescingThreshold(rangeCoalescingThreshold)
  def withDecodeMaxBytesPerChunk(decodeMaxBytesPerChunk: Int): RoutingSettings =
    scalaSettings.withDecodeMaxBytesPerChunk(decodeMaxBytesPerChunk)
  def withDecodeMaxSize(decodeMaxSize: Long): RoutingSettings = scalaSettings.withDecodeMaxSize(decodeMaxSize)

  /**
   * @since 2.0.0
   */
  def withUseJarFileCache(useJarFileCache: Boolean): RoutingSettings =
    scalaSettings.withUseJarFileCache(useJarFileCache)

  /**
   * @since 2.0.0
   */
  def withRejectUnsafeResourceNames(rejectUnsafeResourceNames: Boolean): RoutingSettings =
    scalaSettings.withRejectUnsafeResourceNames(rejectUnsafeResourceNames)

  /**
   * @since 2.1.0
   */
  def withPreserveRangeRequestOrder(enabled: Boolean): RoutingSettings =
    scalaSettings.withPreserveRangeRequestOrder(enabled)
}

object RoutingSettings extends SettingsCompanion[RoutingSettings] {
  override def create(config: Config): RoutingSettings = scaladsl.settings.RoutingSettings(config)
  override def create(configOverrides: String): RoutingSettings =
    scaladsl.settings.RoutingSettings(configOverrides)
  override def create(system: ActorSystem): RoutingSettings = create(system.settings.config)
}
