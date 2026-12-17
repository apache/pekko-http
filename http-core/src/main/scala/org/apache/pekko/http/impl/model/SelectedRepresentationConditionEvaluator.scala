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

package org.apache.pekko.http.impl.model

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.scaladsl.model.{ DateTime, HttpHeader, HttpMethod, HttpMethods }
import pekko.http.scaladsl.model.headers.{
  EntityTag,
  EntityTagRange,
  `If-Modified-Since`,
  `If-None-Match`,
  `If-Range`,
  Range
}

/** INTERNAL API. Shared implementation for the Scala and Java model entry points. */
@InternalApi
private[http] object SelectedRepresentationConditionEvaluator {
  sealed trait Decision
  case object Proceed extends Decision
  case object EvaluateRange extends Decision
  case object NotModified extends Decision
  case object Delegate extends Decision

  def evaluate(
      method: HttpMethod,
      requestHeaders: Iterator[HttpHeader],
      entityTag: Option[EntityTag],
      lastModified: Option[DateTime],
      strongLastModified: Boolean): Decision =
    evaluateWithDatePolicy(method, requestHeaders, entityTag, lastModified, strongLastModified,
      ConditionalCacheValidation.AcceptAnyDate)

  // The caller supplies only the If-Modified-Since cutoff; precedence stays in this evaluator.
  private[http] def evaluateWithDatePolicy(
      method: HttpMethod,
      requestHeaders: Iterator[HttpHeader],
      entityTag: Option[EntityTag],
      lastModified: Option[DateTime],
      strongLastModified: Boolean,
      acceptIfModifiedSince: DateTime => Boolean): Decision = {
    if (method != HttpMethods.GET && method != HttpMethods.HEAD) return Delegate

    var hasIfNoneMatch = false
    var inmSeen = false
    var inmFirstMatches = false
    var inmAdditionalMatches = false
    var inmCombineBlocked = false
    var modifiedSince = Option.empty[`If-Modified-Since`]
    var delegateModifiedSince = false
    var hasRange = false
    var ignoreRange = false
    var ifRange = Option.empty[Either[EntityTag, DateTime]]

    while (requestHeaders.hasNext) {
      requestHeaders.next() match {
        case `If-None-Match`(range) =>
          hasIfNoneMatch = true
          // The representation has already been selected, even when it does not publish a tag.
          val matches = range == EntityTagRange.`*` ||
            entityTag.exists(EntityTag.matchesRange(_, range, weakComparison = true))
          // Mirror the routing directive: only the first modeled line decides unless every
          // If-None-Match line is a concrete tag list, in which case all lines are combined.
          if (!inmSeen) {
            inmSeen = true
            inmFirstMatches = matches
          } else inmAdditionalMatches = inmAdditionalMatches || matches
          if (range == EntityTagRange.`*`) inmCombineBlocked = true
        case header: `If-Modified-Since` if modifiedSince.isEmpty                                              => modifiedSince = Some(header)
        case _: Range if !hasRange                                                                             => hasRange = true
        case `If-Range`(validator) if ifRange.isEmpty                                                          => ifRange = Some(validator)
        case header if header.is("if-match") || header.is("if-unmodified-since") || header.is("if-none-match") =>
          return Delegate
        case header if header.is("if-modified-since")              => delegateModifiedSince = true
        case header if header.is("range") || header.is("if-range") => ignoreRange = true
        case _                                                     =>
      }
    }

    if (inmFirstMatches || (!inmCombineBlocked && inmAdditionalMatches)) NotModified
    else if (!hasIfNoneMatch && delegateModifiedSince) Delegate
    else if (!hasIfNoneMatch &&
      ConditionalCacheValidation.isUnmodifiedSince(modifiedSince, lastModified, acceptIfModifiedSince)) NotModified
    else if (method != HttpMethods.GET || !hasRange || ignoreRange) Proceed
    else if (ifRange.forall {
        case Left(tag)   => entityTag.exists(EntityTag.matches(_, tag, weakComparison = false))
        case Right(date) => strongLastModified && lastModified.contains(date)
      }) EvaluateRange
    else Proceed
  }
}

/**
 * INTERNAL API. Shared If-Modified-Since decision after the caller checks method and tag precedence.
 */
@InternalApi
private[http] object ConditionalCacheValidation {
  val AcceptAnyDate: DateTime => Boolean = _ => true

  def isBeforeOrigin(date: DateTime, originNowEpochMillis: Long): Boolean =
    date.clicks < originNowEpochMillis

  def isUnmodifiedSince(
      modifiedSince: Option[`If-Modified-Since`],
      lastModified: Option[DateTime],
      acceptDate: DateTime => Boolean): Boolean =
    modifiedSince match {
      case Some(`If-Modified-Since`(date)) =>
        lastModified.isDefined && lastModified.get <= date && acceptDate(date)
      case _ => false
    }
}
