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

import java.util.Optional
import java.util.function.Supplier

import org.apache.pekko
import pekko.http.javadsl.model.DateTime
import pekko.http.javadsl.model.headers.EntityTag
import pekko.http.scaladsl.server.{ Directives => D }

abstract class CacheConditionDirectives extends BasicDirectives {
  import pekko.http.impl.util.JavaMapping.Implicits._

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
   */
  def conditional(eTag: EntityTag, inner: Supplier[Route]): Route = RouteAdapter {
    D.conditional(eTag.asScala) { inner.get.delegate }
  }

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
   */
  def conditional(lastModified: DateTime, inner: Supplier[Route]): Route = RouteAdapter {
    D.conditional(lastModified.asScala) { inner.get.delegate }
  }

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
   */
  def conditional(eTag: EntityTag, lastModified: DateTime, inner: Supplier[Route]): Route = RouteAdapter {
    D.conditional(eTag.asScala, lastModified.asScala) { inner.get.delegate }
  }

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
   */
  def conditional(eTag: Optional[EntityTag], lastModified: Optional[DateTime], inner: Supplier[Route]): Route =
    RouteAdapter {
      D.conditional(eTag.asScala, lastModified.asScala) { inner.get.delegate }
    }

  /**
   * Wraps its inner route with support for Conditional Requests for a representation that is known to have
   * no `ETag` validator, only a `Last-Modified` timestamp.
   *
   * Unlike `conditional(lastModified, inner)`, which skips a concrete `If-Match` tag list so that inner
   * directives or response headers can supply an entity tag, this directive evaluates `If-Match` assuming the
   * selected representation has no entity tag: a modeled concrete `If-Match` tag list returns
   * `412 Precondition Failed` without evaluating `If-Unmodified-Since` or invoking the inner route. As in
   * `conditional(lastModified, inner)`, `If-Match: *` matches the current representation and takes precedence
   * over `If-Unmodified-Since` (RFC 9110 §§13.1.1 and 13.2.2).
   *
   * @since 2.1.0
   */
  def conditionalWithoutEntityTag(lastModified: DateTime, inner: Supplier[Route]): Route = {
    java.util.Objects.requireNonNull(lastModified, "lastModified must not be null")
    java.util.Objects.requireNonNull(inner, "inner must not be null")
    RouteAdapter {
      D.conditionalWithoutEntityTag(lastModified.asScala) { inner.get.delegate }
    }
  }

}
