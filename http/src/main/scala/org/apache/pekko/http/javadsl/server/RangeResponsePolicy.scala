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

package org.apache.pekko.http.javadsl.server

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.http.javadsl.settings.RoutingSettings
import pekko.http.scaladsl.{ server => sd }

/**
 * Fixed range-selection settings for standalone range responses. A provider never chooses the selected parts.
 *
 * @since 2.1.0
 */
@ApiMayChange
final class RangeResponsePolicy private (private[http] val delegate: sd.RangeResponsePolicy) {
  def getRangeCountLimit: Int = delegate.rangeCountLimit
  def getRangeCoalescingThreshold: Long = delegate.rangeCoalescingThreshold
  def getPreserveRequestOrder: Boolean = delegate.preserveRequestOrder

  def withRangeCountLimit(value: Int): RangeResponsePolicy =
    new RangeResponsePolicy(delegate.withRangeCountLimit(value))

  def withRangeCoalescingThreshold(value: Long): RangeResponsePolicy =
    new RangeResponsePolicy(delegate.withRangeCoalescingThreshold(value))

  def withPreserveRequestOrder(value: Boolean): RangeResponsePolicy =
    new RangeResponsePolicy(delegate.withPreserveRequestOrder(value))

  override def equals(other: Any): Boolean = other match {
    case that: RangeResponsePolicy => delegate == that.delegate
    case _                         => false
  }

  override def hashCode(): Int = delegate.hashCode()

  override def toString: String = delegate.toString
}

/**
 * Supplies the default range-selection policy for standalone responses.
 *
 * @since 2.1.0
 */
@ApiMayChange
object RangeResponsePolicy {
  private lazy val defaultPolicy: RangeResponsePolicy =
    new RangeResponsePolicy(sd.RangeResponsePolicy.create())

  def create(): RangeResponsePolicy = defaultPolicy

  def fromRoutingSettings(settings: RoutingSettings): RangeResponsePolicy = {
    require(settings ne null, "routing settings must not be null")
    new RangeResponsePolicy(
      sd.RangeResponsePolicy.create()
        .withRangeCountLimit(settings.getRangeCountLimit)
        .withRangeCoalescingThreshold(settings.getRangeCoalescingThreshold)
        .withPreserveRequestOrder(settings.getPreserveRangeRequestOrder))
  }
}
