/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.http.scaladsl.server

import com.typesafe.config.ConfigFactory

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.http.scaladsl.settings.RoutingSettings

/**
 * Fixed range-selection settings for standalone range responses. A provider never chooses the selected parts.
 *
 * @since 2.1.0
 */
@ApiMayChange
final class RangeResponsePolicy private (
    val rangeCountLimit: Int,
    val rangeCoalescingThreshold: Long,
    val preserveRequestOrder: Boolean) {

  def withRangeCountLimit(value: Int): RangeResponsePolicy = {
    require(value > 0, "range count limit must be positive")
    new RangeResponsePolicy(value, rangeCoalescingThreshold, preserveRequestOrder)
  }

  def withRangeCoalescingThreshold(value: Long): RangeResponsePolicy = {
    require(value >= 0L, "range coalescing threshold must be non-negative")
    new RangeResponsePolicy(rangeCountLimit, value, preserveRequestOrder)
  }

  def withPreserveRequestOrder(value: Boolean): RangeResponsePolicy =
    new RangeResponsePolicy(rangeCountLimit, rangeCoalescingThreshold, value)

  override def equals(other: Any): Boolean = other match {
    case that: RangeResponsePolicy =>
      rangeCountLimit == that.rangeCountLimit &&
      rangeCoalescingThreshold == that.rangeCoalescingThreshold &&
      preserveRequestOrder == that.preserveRequestOrder
    case _ => false
  }

  override def hashCode(): Int = {
    var h = rangeCountLimit
    h = 31 * h + java.lang.Long.hashCode(rangeCoalescingThreshold)
    h = 31 * h + java.lang.Boolean.hashCode(preserveRequestOrder)
    h
  }

  override def toString: String =
    s"RangeResponsePolicy($rangeCountLimit,$rangeCoalescingThreshold,$preserveRequestOrder)"
}

/**
 * Supplies the default range-selection policy for standalone responses.
 *
 * @since 2.1.0
 */
@ApiMayChange
object RangeResponsePolicy {
  private lazy val defaultPolicy: RangeResponsePolicy =
    fromRoutingSettings(RoutingSettings(ConfigFactory.defaultReference()))

  def apply(): RangeResponsePolicy = defaultPolicy

  def create(): RangeResponsePolicy = defaultPolicy

  def fromRoutingSettings(settings: RoutingSettings): RangeResponsePolicy = {
    require(settings ne null, "routing settings must not be null")
    new RangeResponsePolicy(settings.rangeCountLimit, settings.rangeCoalescingThreshold,
      settings.preserveRangeRequestOrder)
  }
}
