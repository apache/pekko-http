/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2017-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.javadsl.server.directives

import java.util.function.Supplier

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.http.caching.{ CacheJavaMapping, LfuCache }
import pekko.http.caching.javadsl.{ Cache, CachingSettings }
import pekko.http.impl.util.JavaMapping
import pekko.http.javadsl.server.{ RequestContext, Route, RouteResult }

@ApiMayChange
object CachingDirectives {

  import pekko.http.scaladsl.server.directives.{ CachingDirectives => D }

  private implicit def routeResultCacheMapping[K]: JavaMapping[Cache[K, RouteResult],
    pekko.http.caching.scaladsl.Cache[
      K, pekko.http.scaladsl.server.RouteResult]] =
    CacheJavaMapping.cacheMapping[K, RouteResult, K, pekko.http.scaladsl.server.RouteResult]

  /**
   * Wraps its inner Route with caching support using the given [[pekko.http.caching.scaladsl.Cache]] implementation and
   * keyer function. Requests that forbid caching, see `cachingProhibited`, bypass the cache.
   *
   * The result of the inner route, a response or a rejection, is stored as it is and is replayed for every later
   * request with the same key. The directive memoizes route results, it is not an HTTP cache: the headers of the
   * response are not interpreted. A response with `Cache-Control: no-store`, `no-cache` or `private`, a response
   * with a `Set-Cookie` header and an error response are stored and replayed like any other. Let the keyer skip
   * requests whose responses must not be shared, or keep such routes outside of this directive.
   *
   * The entity of a stored response is read again for each request it is replayed to. Routes producing streaming
   * responses whose entity can be read only once cannot be wrapped with this directive.
   *
   * Use [[pekko.japi.JavaPartialFunction]] to build the `keyer`.
   */
  def cache[K](cache: Cache[K, RouteResult], keyer: PartialFunction[RequestContext, K], inner: Supplier[Route]) =
    RouteAdapter {
      D.cache(
        JavaMapping.toScala(cache),
        toScalaKeyer(keyer)) { inner.get.delegate }
    }

  private def toScalaKeyer[K](
      keyer: PartialFunction[RequestContext, K]): PartialFunction[pekko.http.scaladsl.server.RequestContext, K] =
    Function.unlift { (scalaRequestContext: pekko.http.scaladsl.server.RequestContext) =>
      // a request that the keyer is not defined for bypasses the cache
      keyer.lift(pekko.http.javadsl.server.RoutingJavaMapping.RequestContext.toJava(scalaRequestContext))
    }

  /**
   * Passes only requests to the inner route that explicitly forbid caching with a `Cache-Control` header with either
   * a `no-cache` or `max-age=0` setting.
   */
  def cachingProhibited(inner: Supplier[Route]) = RouteAdapter {
    D.cachingProhibited { inner.get.delegate }
  }

  /**
   * Wraps its inner Route with caching support using the given `Cache` implementation and
   * keyer function.
   *
   * The result of the inner route, a response or a rejection, is stored as it is and is replayed for every later
   * request with the same key. The directive memoizes route results, it is not an HTTP cache: the headers of the
   * response are not interpreted. A response with `Cache-Control: no-store`, `no-cache` or `private`, a response
   * with a `Set-Cookie` header and an error response are stored and replayed like any other. Let the keyer skip
   * requests whose responses must not be shared, or keep such routes outside of this directive.
   *
   * The entity of a stored response is read again for each request it is replayed to. Routes producing streaming
   * responses whose entity can be read only once cannot be wrapped with this directive.
   */
  def alwaysCache[K](cache: Cache[K, RouteResult], keyer: PartialFunction[RequestContext, K], inner: Supplier[Route]) =
    RouteAdapter {
      D.alwaysCache(
        JavaMapping.toScala(cache),
        toScalaKeyer(keyer)) { inner.get.delegate }
    }

  /**
   * Creates an `LfuCache`
   *
   * Default settings are available via `CachingSettings.create`.
   */
  def routeCache[K](settings: CachingSettings): Cache[K, RouteResult] =
    LfuCache.create[K, RouteResult](settings)
}
