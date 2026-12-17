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

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.impl.util._

import com.typesafe.config.Config

/** INTERNAL API */
@InternalApi
private[http] final case class RoutingSettingsImpl(
    verboseErrorMessages: Boolean,
    fileGetConditional: Boolean,
    renderVanityFooter: Boolean,
    rangeCountLimit: Int,
    rangeCoalescingThreshold: Long,
    decodeMaxBytesPerChunk: Int,
    decodeMaxSize: Long,
    useJarFileCache: Boolean,
    rejectUnsafeResourceNames: Boolean,
    override val preserveRangeRequestOrder: Boolean) extends pekko.http.scaladsl.settings.RoutingSettings {

  // Preserve the 2.0 constructor and copy descriptors for binary compatibility.
  def this(
      verboseErrorMessages: Boolean,
      fileGetConditional: Boolean,
      renderVanityFooter: Boolean,
      rangeCountLimit: Int,
      rangeCoalescingThreshold: Long,
      decodeMaxBytesPerChunk: Int,
      decodeMaxSize: Long,
      useJarFileCache: Boolean,
      rejectUnsafeResourceNames: Boolean) =
    this(verboseErrorMessages, fileGetConditional, renderVanityFooter, rangeCountLimit, rangeCoalescingThreshold,
      decodeMaxBytesPerChunk, decodeMaxSize, useJarFileCache, rejectUnsafeResourceNames,
      preserveRangeRequestOrder = false)

  def copy(
      verboseErrorMessages: Boolean,
      fileGetConditional: Boolean,
      renderVanityFooter: Boolean,
      rangeCountLimit: Int,
      rangeCoalescingThreshold: Long,
      decodeMaxBytesPerChunk: Int,
      decodeMaxSize: Long,
      useJarFileCache: Boolean,
      rejectUnsafeResourceNames: Boolean): RoutingSettingsImpl =
    new RoutingSettingsImpl(verboseErrorMessages, fileGetConditional, renderVanityFooter, rangeCountLimit,
      rangeCoalescingThreshold, decodeMaxBytesPerChunk, decodeMaxSize, useJarFileCache, rejectUnsafeResourceNames,
      preserveRangeRequestOrder)

  def copy(
      verboseErrorMessages: Boolean = this.verboseErrorMessages,
      fileGetConditional: Boolean = this.fileGetConditional,
      renderVanityFooter: Boolean = this.renderVanityFooter,
      rangeCountLimit: Int = this.rangeCountLimit,
      rangeCoalescingThreshold: Long = this.rangeCoalescingThreshold,
      decodeMaxBytesPerChunk: Int = this.decodeMaxBytesPerChunk,
      decodeMaxSize: Long = this.decodeMaxSize,
      useJarFileCache: Boolean = this.useJarFileCache,
      rejectUnsafeResourceNames: Boolean = this.rejectUnsafeResourceNames,
      preserveRangeRequestOrder: Boolean = this.preserveRangeRequestOrder): RoutingSettingsImpl =
    new RoutingSettingsImpl(verboseErrorMessages, fileGetConditional, renderVanityFooter, rangeCountLimit,
      rangeCoalescingThreshold, decodeMaxBytesPerChunk, decodeMaxSize, useJarFileCache, rejectUnsafeResourceNames,
      preserveRangeRequestOrder)

  override def productPrefix = "RoutingSettings"
}

/** INTERNAL API */
@InternalApi
object RoutingSettingsImpl extends SettingsCompanionImpl[RoutingSettingsImpl]("pekko.http.routing") {
  def apply(
      verboseErrorMessages: Boolean,
      fileGetConditional: Boolean,
      renderVanityFooter: Boolean,
      rangeCountLimit: Int,
      rangeCoalescingThreshold: Long,
      decodeMaxBytesPerChunk: Int,
      decodeMaxSize: Long,
      useJarFileCache: Boolean,
      rejectUnsafeResourceNames: Boolean): RoutingSettingsImpl =
    new RoutingSettingsImpl(verboseErrorMessages, fileGetConditional, renderVanityFooter, rangeCountLimit,
      rangeCoalescingThreshold, decodeMaxBytesPerChunk, decodeMaxSize, useJarFileCache, rejectUnsafeResourceNames)

  def fromSubConfig(root: Config, c: Config) = new RoutingSettingsImpl(
    c.getBoolean("verbose-error-messages"),
    c.getBoolean("file-get-conditional"),
    c.getBoolean("render-vanity-footer"),
    c.getInt("range-count-limit"),
    c.getBytes("range-coalescing-threshold"),
    c.getIntBytes("decode-max-bytes-per-chunk"),
    c.getPossiblyInfiniteBytes("decode-max-size"),
    c.getBoolean("use-jar-file-cache"),
    c.getBoolean("reject-unsafe-resource-names"),
    if (c.hasPath("preserve-range-request-order")) c.getBoolean("preserve-range-request-order") else false)
}
