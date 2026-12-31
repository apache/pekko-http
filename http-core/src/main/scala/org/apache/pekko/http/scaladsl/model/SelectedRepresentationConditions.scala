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

package org.apache.pekko.http.scaladsl.model

import scala.collection.immutable
import scala.reflect.ClassTag

import org.apache.pekko
import pekko.annotation.{ ApiMayChange, InternalApi }
import pekko.http.scaladsl.model.HttpMethods._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.model.headers.EntityTag._
import pekko.util.OptionVal

/**
 * What to do with a request according to its preconditions, see [[SelectedRepresentationConditions]].
 *
 * @since 2.1.0
 */
@ApiMayChange
sealed trait SelectedRepresentationDecision

/**
 * @since 2.1.0
 */
@ApiMayChange
object SelectedRepresentationDecision {

  /** Handle the request as usual, including a `Range` header. */
  case object Proceed extends SelectedRepresentationDecision

  /**
   * Handle the request as if it had no `Range` header, because its `If-Range` does not match or cannot be compared
   * without the validator.
   */
  case object IgnoreRange extends SelectedRepresentationDecision

  /** Respond with `304 Not Modified`. */
  case object NotModified extends SelectedRepresentationDecision

  /** Respond with `412 Precondition Failed`. */
  case object PreconditionFailed extends SelectedRepresentationDecision
}

/**
 * The preconditions of https://www.rfc-editor.org/rfc/rfc9110.html#section-13, for servers that do not use the
 * routing DSL.
 *
 * @since 2.1.0
 */
@ApiMayChange
object SelectedRepresentationConditions {
  import SelectedRepresentationDecision._

  /**
   * Evaluates the preconditions of a request against the validators of the selected representation and the current
   * time, in the order of https://www.rfc-editor.org/rfc/rfc9110.html#section-13.2.2. The `conditional` directive
   * evaluates them in the same way, except for an `If-Range` without the validator that it needs, see below.
   *
   * Call it only if the response would be successful without the preconditions, and with the validators of the
   * representation that this response would contain or change. As with `conditional`, headers that are not modeled are
   * ignored. Without an entity tag, `If-Match` is evaluated only if it is `*` and a modification date is given. The
   * caller creates the response.
   *
   * A `Range` header with an `If-Range` that cannot be compared, because the entity tag or the modification date that
   * it needs is not given, has to be ignored (https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.5). The
   * `conditional` directive leaves such a `Range` to its inner route instead.
   *
   * @since 2.1.0
   */
  def evaluate(
      method: HttpMethod,
      requestHeaders: immutable.Seq[HttpHeader],
      eTag: Option[EntityTag],
      lastModified: Option[DateTime]): SelectedRepresentationDecision =
    evaluate(method, requestHeaders, eTag, lastModified, System.currentTimeMillis(), ifRangeNeedsValidator = true)

  /**
   * INTERNAL API
   *
   * @param now the time in milliseconds that `If-Modified-Since` and `If-Range` dates are checked against
   * @param ifRangeNeedsValidator whether an `If-Range` without the validator that it needs is a mismatch. It is not for
   *                              the `conditional` directive, whose inner route may know that validator.
   */
  @InternalApi
  private[http] def evaluate(
      method: HttpMethod,
      requestHeaders: immutable.Seq[HttpHeader],
      eTag: Option[EntityTag],
      lastModified: Option[DateTime],
      now: Long,
      ifRangeNeedsValidator: Boolean): SelectedRepresentationDecision = {
    // Methods that only retrieve the selected representation: a cache can revalidate their responses with a 304.
    // For QUERY that representation is the query result (RFC 10008 section 2.6).
    def isGetHeadOrQuery = method == HEAD || method == GET || method == QUERY
    def unmodified(ifModifiedSince: DateTime) =
      lastModified.get <= ifModifiedSince && ifModifiedSince.clicks < now

    def header[T >: Null <: HttpHeader](implicit ct: ClassTag[T]): Option[T] =
      HttpHeader.fastFind(ct.runtimeClass.asInstanceOf[Class[T]], requestHeaders) match {
        case OptionVal.Some(h) => Some(h)
        case _                 => None
      }

    // The first modeled field was already compared. Only combine additional concrete tag lists.
    def matchesAdditionalTagRanges(name: String, tag: EntityTag, weakComparison: Boolean): Boolean = {
      val fields = requestHeaders.iterator
      var seenFirst = false
      var matched = false
      while (fields.hasNext) {
        val field = fields.next()
        if (field.is(name)) {
          val range = field match {
            case `If-Match`(range: EntityTagRange.Default)      => range
            case `If-None-Match`(range: EntityTagRange.Default) => range
            case _                                              => return false
          }
          if (!seenFirst) seenFirst = true
          else if (!matched) matched = matchesRange(tag, range, weakComparison)
        }
      }
      matched
    }

    // Repeated field lines form a list (RFC 9110 section 5.2), which is not a single date.
    def isRepeated(lowercaseName: String): Boolean = {
      val fields = requestHeaders.iterator
      var seen = false
      while (fields.hasNext)
        if (fields.next().is(lowercaseName)) {
          if (seen) return true
          seen = true
        }
      false
    }

    def step1(): SelectedRepresentationDecision =
      header[`If-Match`] match {
        case Some(`If-Match`(im)) if eTag.isDefined =>
          val tag = eTag.get
          val matched = matchesRange(tag, im, weakComparison = false) ||
            matchesAdditionalTagRanges("if-match", tag, weakComparison = false)
          if (matched) step3() else PreconditionFailed
        case Some(`If-Match`(EntityTagRange.`*`)) if lastModified.isDefined =>
          // The wildcard matches any current representation, which the modification date shows to exist,
          // and If-Match takes precedence over If-Unmodified-Since.
          step3()
        case _ => step2()
      }
    def step2(): SelectedRepresentationDecision =
      header[`If-Unmodified-Since`] match {
        case Some(`If-Unmodified-Since`(ius))
            if lastModified.isDefined && lastModified.get > ius && !isRepeated("if-unmodified-since") =>
          PreconditionFailed
        case _ => step3()
      }
    def step3(): SelectedRepresentationDecision =
      header[`If-None-Match`] match {
        case Some(`If-None-Match`(inm)) if eTag.isDefined =>
          val tag = eTag.get
          val matched = matchesRange(tag, inm, weakComparison = true) ||
            matchesAdditionalTagRanges("if-none-match", tag, weakComparison = true)
          if (!matched) step5()
          else if (isGetHeadOrQuery) NotModified
          else PreconditionFailed
        case Some(`If-None-Match`(_: EntityTagRange.Default)) if isGetHeadOrQuery =>
          // A concrete tag list cannot match without an ETag, but still takes precedence over the date.
          step5()
        case Some(`If-None-Match`(EntityTagRange.`*`)) if lastModified.isDefined =>
          // The wildcard matches any current representation, which the modification date shows to exist,
          // and If-None-Match takes precedence over If-Modified-Since.
          if (isGetHeadOrQuery) NotModified else PreconditionFailed
        case _ => step4()
      }
    def step4(): SelectedRepresentationDecision =
      if (isGetHeadOrQuery) {
        header[`If-Modified-Since`] match {
          case Some(`If-Modified-Since`(ims))
              if lastModified.isDefined && unmodified(ims) && !isRepeated("if-modified-since") =>
            NotModified
          case _ => step5()
        }
      } else step5()
    def step5(): SelectedRepresentationDecision =
      if (method == GET && header[Range].isDefined)
        header[`If-Range`] match {
          case Some(`If-Range`(Left(tag))) if eTag.isDefined =>
            if (matches(eTag.get, tag, weakComparison = false)) Proceed
            else IgnoreRange
          case Some(`If-Range`(Right(date))) if lastModified.isDefined =>
            // RFC 9110 section 13.1.5 requires exact equality, unlike If-Unmodified-Since.
            if (lastModified.contains(date) && date.clicks < now) Proceed
            else IgnoreRange
          case Some(_) if ifRangeNeedsValidator => IgnoreRange
          case _                                => Proceed
        }
      else Proceed

    if (method == OPTIONS || method == TRACE) Proceed
    else step1()
  }
}
