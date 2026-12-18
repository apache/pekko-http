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

package org.apache.pekko.http.javadsl.server
package directives

import java.util.function.Supplier

import org.apache.pekko.http.scaladsl.server.{ Directives => D }

abstract class RangeDirectives extends PathDirectives {

  /**
   * Answers GET requests with an `Accept-Ranges: bytes` header and converts HttpResponses coming back from its inner
   * route into partial responses if the initial request contained a valid `Range` request header. The requested
   * byte-ranges may be coalesced.
   * This directive is transparent to non-GET requests
   * Rejects requests with unsatisfiable ranges `UnsatisfiableRangeRejection`.
   * Rejects requests with too many expected ranges.
   *
   * Note: if you want to combine this directive with `conditional(...)` you need to put
   * it on the *inside* of the `conditional(...)` directive, i.e. `conditional(...)` must be
   * on a higher level in your route structure in order to function correctly.
   *
   * For more information, see: https://www.rfc-editor.org/rfc/rfc9110.html#section-14
   */
  def withRangeSupport(inner: Supplier[Route]): Route = RouteAdapter {
    D.withRangeSupport { inner.get.delegate }
  }

  /**
   * Applies byte ranges to a QUERY response. Place conditional outside the range directive to evaluate
   * preconditions first and pass the selected result's validator to range selection. If-Range uses a response
   * validator when present, otherwise it uses the outer conditional's validator. An unverifiable If-Range
   * leaves an otherwise successful 200 response intact.
   *
   * @since 2.1.0
   */
  final def withQueryRangeSupport(inner: Supplier[? <: Route]): Route = RouteAdapter {
    D.withQueryRangeSupport() { inner.get.delegate }
  }

  /**
   * Applies byte ranges to a QUERY response with the same conditional ordering as the other overload.
   * Set lastModifiedIsStrong only if the resource guarantees that its Last-Modified timestamp is strong.
   *
   * @since 2.1.0
   */
  final def withQueryRangeSupport(lastModifiedIsStrong: Boolean, inner: Supplier[? <: Route]): Route = RouteAdapter {
    D.withQueryRangeSupport(lastModifiedIsStrong) { inner.get.delegate }
  }
}
