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
import pekko.http.impl.engine.parsing.ParserOutput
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
   * OPTIONS and TRACE ignore request preconditions per https://www.rfc-editor.org/rfc/rfc9110.html#section-13.2.1
   * but still get the response's validator headers from this directive.
   *
   * Note: if you want to combine this directive with `withRangeSupport(...)` you need to put
   * it on the *outside* of the `withRangeSupport(...)` directive, i.e. `withRangeSupport(...)`
   * must be on a deeper level in your route structure in order to function correctly.
   *
   * @group cachecondition
   */
  def conditional(eTag: Option[EntityTag], lastModified: Option[DateTime]): Directive0 =
    conditionalImpl(eTag, lastModified, representationHasNoEntityTag = false)

  /**
   * Wraps its inner route with support for Conditional Requests for a representation that is known to have
   * no `ETag` validator, only a `Last-Modified` timestamp.
   *
   * Unlike `conditional(lastModified)`, which skips a concrete `If-Match` tag list so that inner directives or
   * response headers can supply an entity tag, this directive evaluates `If-Match` assuming the selected
   * representation has no entity tag: a modeled concrete `If-Match` tag list returns `412 Precondition Failed`
   * without evaluating `If-Unmodified-Since` or invoking the inner route. As in `conditional(lastModified)`,
   * `If-Match: *` matches the current representation and takes precedence over `If-Unmodified-Since`
   * (RFC 9110 §§13.1.1 and 13.2.2).
   *
   * Note: if you want to combine this directive with `withRangeSupport(...)` you need to put
   * it on the *outside* of the `withRangeSupport(...)` directive, i.e. `withRangeSupport(...)`
   * must be on a deeper level in your route structure in order to function correctly.
   *
   * @since 2.1.0
   * @group cachecondition
   */
  def conditionalWithoutEntityTag(lastModified: DateTime): Directive0 = {
    java.util.Objects.requireNonNull(lastModified, "lastModified must not be null")
    conditionalImpl(None, Some(lastModified), representationHasNoEntityTag = true)
  }

  private def conditionalImpl(
      eTag: Option[EntityTag],
      lastModified: Option[DateTime],
      representationHasNoEntityTag: Boolean): Directive0 = {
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

        // Methods that only retrieve the selected representation: a cache can revalidate their responses with a 304.
        // For QUERY that representation is the query result (RFC 10008 section 2.6).
        def isGetHeadOrQuery = method == HEAD || method == GET || method == QUERY
        def unmodified(ifModifiedSince: DateTime) =
          lastModified.get <= ifModifiedSince && ifModifiedSince.clicks < System.currentTimeMillis()

        // The first modeled field was already compared. Only combine additional concrete tag lists.
        def matchesAdditionalTagRanges(name: String, tag: EntityTag, weakComparison: Boolean): Boolean = {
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

        // Repeated field lines form a list (RFC 9110 section 5.2), which is not a single date.
        def isRepeated(lowercaseName: String): Boolean = {
          val fields = request.headers.iterator
          var seen = false
          while (fields.hasNext)
            if (fields.next().is(lowercaseName)) {
              if (seen) return true
              seen = true
            }
          false
        }

        def step1(): Route =
          header[`If-Match`] match {
            case Some(`If-Match`(im)) if eTag.isDefined =>
              val tag = eTag.get
              val matched = matchesRange(tag, im, weakComparison = false) ||
                matchesAdditionalTagRanges("if-match", tag, weakComparison = false)
              if (matched) step3() else complete412()
            case Some(`If-Match`(_: EntityTagRange.Default))
                if representationHasNoEntityTag && lastModified.isDefined =>
              // The route explicitly declared that the selected representation has no ETag for a strong match.
              complete412()
            case Some(`If-Match`(EntityTagRange.`*`)) if lastModified.isDefined =>
              // The wildcard matches any current representation, which the modification date shows to exist,
              // and If-Match takes precedence over If-Unmodified-Since.
              step3()
            case _ => step2()
          }
        def step2(): Route =
          header[`If-Unmodified-Since`] match {
            case Some(`If-Unmodified-Since`(ius))
                if lastModified.isDefined && lastModified.get > ius && !isRepeated("if-unmodified-since") =>
              complete412()
            case _ => step3()
          }
        def step3(): Route =
          header[`If-None-Match`] match {
            case Some(`If-None-Match`(inm)) if eTag.isDefined =>
              val tag = eTag.get
              val matched = matchesRange(tag, inm, weakComparison = true) ||
                matchesAdditionalTagRanges("if-none-match", tag, weakComparison = true)
              if (!matched) step5()
              else if (isGetHeadOrQuery) complete304()
              else complete412()
            case Some(`If-None-Match`(_: EntityTagRange.Default)) if isGetHeadOrQuery =>
              // A concrete tag list cannot match without an ETag, but still takes precedence over the date.
              step5()
            case Some(`If-None-Match`(EntityTagRange.`*`)) if lastModified.isDefined =>
              // The wildcard matches any current representation, which the modification date shows to exist,
              // and If-None-Match takes precedence over If-Modified-Since.
              if (isGetHeadOrQuery) complete304() else complete412()
            case _ => step4()
          }
        def step4(): Route =
          if (isGetHeadOrQuery) {
            header[`If-Modified-Since`] match {
              case Some(`If-Modified-Since`(ims))
                  if lastModified.isDefined && unmodified(ims) && !isRepeated("if-modified-since") =>
                complete304()
              case _ => step5()
            }
          } else step5()
        def step5(): Route =
          if (method == GET && attribute(ParserOutput.TranslatedHeadRequest).isEmpty && header[Range].isDefined)
            header[`If-Range`] match {
              case Some(`If-Range`(Left(tag)))
                  if representationHasNoEntityTag ||
                  (eTag.isDefined && !matches(eTag.get, tag, weakComparison = false)) =>
                innerRouteWithRangeHeaderFilteredOut
              case Some(`If-Range`(Right(date))) if lastModified.isDefined =>
                // RFC 9110 section 13.1.5 requires exact equality, unlike If-Unmodified-Since.
                if (lastModified.contains(date) && date.clicks < System.currentTimeMillis()) step6()
                else innerRouteWithRangeHeaderFilteredOut
              case _ => step6()
            }
          else step6()
        def step6(): Route =
          if (method == PUT)
            mapResponse { response =>
              val code = response.status.intValue
              // On success, only the route can attest to an unchanged saved representation (RFC 9110 section 9.3.4).
              if (code >= 200 && code < 300) response
              else addDefaultValidators(response)
            }(route)
          else addResponseHeaders(route)

        if (method == OPTIONS || method == TRACE) step6()
        else step1()
      }
    }
  }
}

object CacheConditionDirectives extends CacheConditionDirectives
