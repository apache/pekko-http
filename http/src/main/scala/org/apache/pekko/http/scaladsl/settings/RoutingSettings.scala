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

import com.typesafe.config.Config

/**
 * Public API but not intended for subclassing
 */
@DoNotInherit
abstract class RoutingSettings private[pekko] () extends pekko.http.javadsl.settings.RoutingSettings {
  self: RoutingSettingsImpl =>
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
  def preserveRangeRequestOrder: Boolean = false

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

  /**
   * @since 2.1.0
   */
  override def getPreserveRangeRequestOrder: Boolean = this.preserveRangeRequestOrder

  override def withVerboseErrorMessages(verboseErrorMessages: Boolean): RoutingSettings =
    self.copy(verboseErrorMessages = verboseErrorMessages)
  override def withFileGetConditional(fileGetConditional: Boolean): RoutingSettings =
    self.copy(fileGetConditional = fileGetConditional)
  override def withRenderVanityFooter(renderVanityFooter: Boolean): RoutingSettings =
    self.copy(renderVanityFooter = renderVanityFooter)
  override def withRangeCountLimit(rangeCountLimit: Int): RoutingSettings = self.copy(rangeCountLimit = rangeCountLimit)
  override def withRangeCoalescingThreshold(rangeCoalescingThreshold: Long): RoutingSettings =
    self.copy(rangeCoalescingThreshold = rangeCoalescingThreshold)
  override def withDecodeMaxBytesPerChunk(decodeMaxBytesPerChunk: Int): RoutingSettings =
    self.copy(decodeMaxBytesPerChunk = decodeMaxBytesPerChunk)
  override def withDecodeMaxSize(decodeMaxSize: Long): RoutingSettings = self.copy(decodeMaxSize = decodeMaxSize)

  /**
   * @since 2.0.0
   */
  override def withUseJarFileCache(useJarFileCache: Boolean): RoutingSettings =
    self.copy(useJarFileCache = useJarFileCache)

  /**
   * @since 2.0.0
   */
  override def withRejectUnsafeResourceNames(rejectUnsafeResourceNames: Boolean): RoutingSettings =
    self.copy(rejectUnsafeResourceNames = rejectUnsafeResourceNames)

  /**
   * @since 2.1.0
   */
  override def withPreserveRangeRequestOrder(preserveRangeRequestOrder: Boolean): RoutingSettings =
    self.copy(preserveRangeRequestOrder = preserveRangeRequestOrder)
}

object RoutingSettings extends SettingsCompanion[RoutingSettings] {
  override def apply(config: Config): RoutingSettings = RoutingSettingsImpl(config)
  override def apply(configOverrides: String): RoutingSettings = RoutingSettingsImpl(configOverrides)
}
