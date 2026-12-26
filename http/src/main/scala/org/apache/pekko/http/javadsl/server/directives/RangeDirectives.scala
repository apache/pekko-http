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

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.http.scaladsl.server.{ Directives => D }

abstract class RangeDirectives extends PathDirectives {

  /**
   * Answers GET requests with an `Accept-Ranges: bytes` header and converts HttpResponses coming back from its inner
   * route into partial responses if the initial request contained a valid `Range` request header. The requested
   * byte-ranges may be coalesced.
   * This directive is transparent to non-GET requests
   * If the response entity has no known length (chunked or close-delimited), the response is passed on without
   * `Accept-Ranges` and the `Range` header is ignored.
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
   * Answers QUERY requests with an `Accept-Ranges: bytes` header and converts HttpResponses coming back from its inner
   * route into partial responses if the initial request contained a valid `Range` request header. The ranges apply to
   * the query result, not to the content of the request, and may be coalesced.
   * This directive is transparent to non-QUERY requests.
   * Rejects requests with unsatisfiable ranges `UnsatisfiableRangeRejection`.
   * Rejects requests with too many expected ranges before it runs the inner route.
   * A result of unknown length is sent completely and without `Accept-Ranges`.
   *
   * Note: a request with `If-Range` gets a partial response only if this directive is on the *inside* of a
   * `conditional(...)` directive whose strong entity tag matches. Otherwise the complete result is sent.
   *
   * For more information, see: https://www.rfc-editor.org/rfc/rfc10008.html#section-2.8
   *
   * @since 2.1.0
   */
  @ApiMayChange
  def withQueryRangeSupport(inner: Supplier[? <: Route]): Route = RouteAdapter {
    D.withQueryRangeSupport { inner.get.delegate }
  }
}
