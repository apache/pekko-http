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
    def addDefaultValidators(response: HttpResponse): HttpResponse =
      response.withDefaultHeaders(eTag.map(ETag(_)).toList ++ lastModified.map(`Last-Modified`(_)).toList)

    def addResponseHeaders: Directive0 = mapResponse(addDefaultValidators)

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
        val isQuery = method == QUERY
        def hasSelectedRepresentation = eTag.isDefined || lastModified.isDefined
        def unmodified(ifModifiedSince: DateTime) =
          lastModified.get <= ifModifiedSince && ifModifiedSince.clicks < System.currentTimeMillis()

        // The first modeled field was already compared. Only combine additional concrete tag lists.
        def matchesAdditionalQueryTags(name: String, tag: EntityTag, weakComparison: Boolean): Boolean = {
          val fields = request.headers.iterator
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

        def step1(): Route =
          header[`If-Match`] match {
            // A wildcard asks whether a representation exists, not about the strength of its tag.
            // Keep existing tagged-route matching for non-QUERY methods.
            case Some(`If-Match`(EntityTagRange.`*`)) if hasSelectedRepresentation && (isQuery || eTag.isEmpty) =>
              step3()
            case Some(`If-Match`(im)) if eTag.isDefined =>
              val tag = eTag.get
              val matched = matchesRange(tag, im, weakComparison = false) ||
                (isQuery && matchesAdditionalQueryTags("if-match", tag, weakComparison = false))
              if (matched) step3() else complete412()
            case Some(_) if isQuery && lastModified.isDefined => complete412()
            case _                                            => step2()
          }
        def step2(): Route =
          header[`If-Unmodified-Since`] match {
            case Some(`If-Unmodified-Since`(ius)) if lastModified.isDefined =>
              val preconditionFailed =
                if (isQuery)
                  // Step 1 handles modeled If-Match. Raw fields can also reach this route, including
                  // application-supplied fields; retain field-presence precedence without reparsing.
                  lastModified.get > ius && !request.headers.exists(_.is("if-match"))
                else !unmodified(ius)
              if (preconditionFailed) complete412() else step3()
            case _ => step3()
          }
        def step3(): Route =
          header[`If-None-Match`] match {
            case Some(`If-None-Match`(EntityTagRange.`*`)) if isQuery && hasSelectedRepresentation => complete412()
            case Some(`If-None-Match`(inm)) if eTag.isDefined                                      =>
              val tag = eTag.get
              val matched = matchesRange(tag, inm, weakComparison = true) ||
                (isQuery && matchesAdditionalQueryTags("if-none-match", tag, weakComparison = true))
              if (!matched) step5()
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
          if (isGetOrHead || isQuery) {
            header[`If-Modified-Since`] match {
              // RFC 10008 section 2.6 and appendix A.5 extend date revalidation to QUERY.
              case Some(`If-Modified-Since`(ims))
                  if lastModified.isDefined &&
                  (if (isQuery) lastModified.get <= ims && !request.headers.exists(_.is("if-none-match"))
                   else unmodified(ims)) =>
                complete304()
              case _ => step5()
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
        def step6(): Route = {
          val withValidators =
            if (method == PUT)
              mapResponse { response =>
                val code = response.status.intValue
                // On success, only the route can attest to an unchanged saved representation (RFC 9110 section 9.3.4).
                if (code >= 200 && code < 300) response
                else addDefaultValidators(response)
              }(route)
            else addResponseHeaders(route)
          if (isQuery && header[Range].isDefined)
            header[`If-Range`] match {
              case Some(`If-Range`(Left(_))) if eTag.isDefined =>
                mapRequest(_.addAttribute(RangeDirectives.queryIfRangeEntityTag, eTag.get))(withValidators)
              case Some(`If-Range`(Right(_))) if lastModified.isDefined =>
                mapRequest(_.addAttribute(RangeDirectives.queryIfRangeLastModified, lastModified.get))(withValidators)
              case _ => withValidators
            }
          else withValidators
        }

        step1()
      }
    }
  }
}

object CacheConditionDirectives extends CacheConditionDirectives
