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

package org.apache.pekko.http.scaladsl.server
package directives

import org.apache.pekko
import pekko.http.impl.model.parser.CharacterClasses
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.DateTime
import pekko.http.scaladsl.model.HttpMethods._
import pekko.http.scaladsl.model.StatusCodes._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.model.headers.EntityTag._

/**
 * @groupname cachecondition Cache condition directives
 * @groupprio cachecondition 20
 */
trait CacheConditionDirectives {
  import BasicDirectives._
  import RouteDirectives._

  /**
   * Wraps its inner route with support for Conditional Requests as defined
   * by https://www.rfc-editor.org/rfc/rfc9110.html#section-13.
   *
   * See https://www.rfc-editor.org/rfc/rfc9110.html#section-13.2.2
   * for the specification's precondition evaluation order.
   *
   * Note: if you want to combine this directive with `withRangeSupport(...)` you need to put
   * it on the *outside* of the `withRangeSupport(...)` directive, i.e. `withRangeSupport(...)`
   * must be on a deeper level in your route structure in order to function correctly.
   *
   * @group cachecondition
   */
  def conditional(eTag: EntityTag): Directive0 = conditional(Some(eTag), None)

  /**
   * Wraps its inner route with support for Conditional Requests as defined
   * by https://www.rfc-editor.org/rfc/rfc9110.html#section-13.
   *
   * See https://www.rfc-editor.org/rfc/rfc9110.html#section-13.2.2
   * for the specification's precondition evaluation order.
   *
   * Note: if you want to combine this directive with `withRangeSupport(...)` you need to put
   * it on the *outside* of the `withRangeSupport(...)` directive, i.e. `withRangeSupport(...)`
   * must be on a deeper level in your route structure in order to function correctly.
   *
   * @group cachecondition
   */
  def conditional(lastModified: DateTime): Directive0 = conditional(None, Some(lastModified))

  /**
   * Wraps its inner route with support for Conditional Requests as defined
   * by https://www.rfc-editor.org/rfc/rfc9110.html#section-13.
   *
   * See https://www.rfc-editor.org/rfc/rfc9110.html#section-13.2.2
   * for the specification's precondition evaluation order.
   *
   * Note: if you want to combine this directive with `withRangeSupport(...)` you need to put
   * it on the *outside* of the `withRangeSupport(...)` directive, i.e. `withRangeSupport(...)`
   * must be on a deeper level in your route structure in order to function correctly.
   *
   * @group cachecondition
   */
  def conditional(eTag: EntityTag, lastModified: DateTime): Directive0 = conditional(Some(eTag), Some(lastModified))

  /**
   * Wraps its inner route with support for Conditional Requests as defined
   * by https://www.rfc-editor.org/rfc/rfc9110.html#section-13.
   *
   * See https://www.rfc-editor.org/rfc/rfc9110.html#section-13.2.2
   * for the specification's precondition evaluation order.
   *
   * Note: if you want to combine this directive with `withRangeSupport(...)` you need to put
   * it on the *outside* of the `withRangeSupport(...)` directive, i.e. `withRangeSupport(...)`
   * must be on a deeper level in your route structure in order to function correctly.
   *
   * @group cachecondition
   */
  def conditional(eTag: Option[EntityTag], lastModified: Option[DateTime]): Directive0 = {
    def addResponseHeaders: Directive0 =
      mapResponse(_.withDefaultHeaders(eTag.map(ETag(_)).toList ++ lastModified.map(`Last-Modified`(_)).toList))

    // TODO: also handle Cache-Control and Vary
    def complete304(): Route = addResponseHeaders(complete(HttpResponse(NotModified)))
    def complete412(): Route = _.complete(PreconditionFailed)

    extractRequest.flatMap { request =>
      import request._
      mapInnerRoute { route =>
        def innerRouteWithRangeHeaderFilteredOut: Route =
          (mapRequest(_.mapHeaders(_.filterNot(_.isInstanceOf[Range]))) &
          addResponseHeaders)(route)

        def isGetOrHead = method == HEAD || method == GET
        def unmodified(ifModifiedSince: DateTime) =
          lastModified.get <= ifModifiedSince && ifModifiedSince.clicks < System.currentTimeMillis()

        def step1(): Route =
          header[`If-Match`] match {
            case Some(`If-Match`(im)) if eTag.isDefined =>
              if (matchesRange(eTag.get, im, weakComparison = false)) step3() else complete412()
            case _ => step2()
          }
        def step2(): Route =
          header[`If-Unmodified-Since`] match {
            case Some(`If-Unmodified-Since`(ius)) if lastModified.isDefined && !unmodified(ius) => complete412()
            case _                                                                              => step3()
          }
        def step3(): Route =
          header[`If-None-Match`] match {
            case Some(`If-None-Match`(inm)) if eTag.isDefined =>
              if (!matchesRange(eTag.get, inm, weakComparison = true)) step5()
              else if (isGetOrHead) complete304()
              else complete412()
            case Some(`If-None-Match`(_: EntityTagRange.Default)) if isGetOrHead =>
              // A concrete tag list cannot match without an ETag, but still takes precedence over the date.
              step5()
            case Some(`If-None-Match`(EntityTagRange.`*`)) if lastModified.isDefined =>
              // The wildcard matches any current representation, which the modification date shows to exist,
              // and If-None-Match takes precedence over If-Modified-Since.
              if (isGetOrHead) complete304() else complete412()
            case _ => step4()
          }
        def step4(): Route =
          if (isGetOrHead) {
            header[`If-Modified-Since`] match {
              case Some(`If-Modified-Since`(ims)) if lastModified.isDefined && unmodified(ims) => complete304()
              case _                                                                           => step5()
            }
          } else step5()
        def step5(): Route =
          if (method == GET && header[Range].isDefined)
            header[`If-Range`] match {
              case Some(`If-Range`(Left(tag))) if eTag.isDefined && !matches(eTag.get, tag, weakComparison = false) =>
                innerRouteWithRangeHeaderFilteredOut
              case Some(`If-Range`(Right(date))) if lastModified.isDefined =>
                // RFC 9110 section 13.1.5 requires exact equality, unlike If-Unmodified-Since.
                if (lastModified.contains(date) && date.clicks < System.currentTimeMillis()) step6()
                else innerRouteWithRangeHeaderFilteredOut
              case _ => step6()
            }
          else step6()
        def step6(): Route = addResponseHeaders(route)

        def evaluateQueryTagLists(selectedTag: EntityTag): Route = {
          // The public EntityTag constructor does not enforce the opaque-tag alphabet.
          val visibleTagChar = CharacterClasses.`etagc-base`
          def supportedTag(tag: EntityTag): Boolean = {
            if ((tag eq null) || (tag.tag eq null)) return false
            val value = tag.tag
            var i = 0
            while (i < value.length) {
              val c = value.charAt(i)
              if (c > 0xFF || (c < 0x80 && !visibleTagChar(c))) return false
              i += 1
            }
            true
          }

          if (!supportedTag(selectedTag)) return step1()

          val Absent = 0
          val NoMatch = 1
          val Match = 2
          val Unsupported = 3

          def collectTags(previous: Int, range: EntityTagRange, weakComparison: Boolean): Int = range match {
            case EntityTagRange.Default(tags) =>
              var result = if (previous == Match) Match else NoMatch
              val candidates = tags.iterator
              while (candidates.hasNext) {
                val tag = candidates.next()
                if (!supportedTag(tag)) return Unsupported
                if (result != Match && matches(selectedTag, tag, weakComparison)) result = Match
              }
              result
            // Standalone wildcards and any other shapes retain the existing evaluator.
            case _ => Unsupported
          }

          // Check both complete fields before making a decision, even after finding a matching tag.
          val fields = request.headers.iterator
          var ifMatch = Absent
          var ifNoneMatch = Absent
          while (fields.hasNext) fields.next() match {
            case `If-Match`(range) =>
              ifMatch = collectTags(ifMatch, range, weakComparison = false)
              if (ifMatch == Unsupported) return step1()
            case `If-None-Match`(range) =>
              ifNoneMatch = collectTags(ifNoneMatch, range, weakComparison = true)
              if (ifNoneMatch == Unsupported) return step1()
            case _: `If-Modified-Since` | _: `If-Unmodified-Since` => return step1()
            case raw: RawHeader                                    =>
              raw.lowercaseName match {
                case "if-match" | "if-none-match" | "if-modified-since" | "if-unmodified-since" => return step1()
                case _                                                                          =>
              }
            case _: ModeledHeader =>
            case _                => return step1()
          }

          if (ifMatch == NoMatch) complete412()
          else if (ifNoneMatch == Match) complete412()
          else step6()
        }

        if (method == QUERY && eTag.isDefined) evaluateQueryTagLists(eTag.get)
        else step1()
      }
    }
  }
}

object CacheConditionDirectives extends CacheConditionDirectives
