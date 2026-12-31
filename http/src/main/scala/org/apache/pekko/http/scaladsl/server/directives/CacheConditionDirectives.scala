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
import pekko.http.scaladsl.model.{ SelectedRepresentationDecision => Decision, _ }
import pekko.http.scaladsl.model.DateTime
import pekko.http.scaladsl.model.HttpMethods._
import pekko.http.scaladsl.model.StatusCodes._
import pekko.http.scaladsl.model.headers._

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
  def conditional(eTag: Option[EntityTag], lastModified: Option[DateTime]): Directive0 = {
    def addDefaultValidators(response: HttpResponse): HttpResponse =
      response.withDefaultHeaders(eTag.map(ETag(_)).toList ++ lastModified.map(`Last-Modified`(_)).toList)

    def addResponseHeaders: Directive0 = mapResponse(addDefaultValidators)

    // TODO: also handle Cache-Control and Vary
    def complete304(): Route = addResponseHeaders(complete(HttpResponse(NotModified)))
    def complete412(): Route = _.complete(PreconditionFailed)

    extractRequest.flatMap { request =>
      mapInnerRoute { route =>
        // Range does not apply to a HEAD request that the server passes on as a GET.
        val method =
          if (request.attribute(ParserOutput.TranslatedHeadRequest).isDefined) HEAD else request.method
        // An `If-Range` that needs a validator which is not given here is left to the inner route.
        SelectedRepresentationConditions.evaluate(method, request.headers, eTag, lastModified,
          System.currentTimeMillis(), ifRangeNeedsValidator = false) match {
          case Decision.NotModified        => complete304()
          case Decision.PreconditionFailed => complete412()
          case Decision.IgnoreRange        =>
            (mapRequest(_.mapHeaders(_.filterNot(_.isInstanceOf[Range]))) &
            addResponseHeaders)(route)
          case Decision.Proceed if method == PUT =>
            mapResponse { response =>
              val code = response.status.intValue
              // On success, only the route can attest to an unchanged saved representation (RFC 9110 section 9.3.4).
              if (code >= 200 && code < 300) response
              else addDefaultValidators(response)
            }(route)
          case Decision.Proceed => addResponseHeaders(route)
        }
      }
    }
  }
}

object CacheConditionDirectives extends CacheConditionDirectives
