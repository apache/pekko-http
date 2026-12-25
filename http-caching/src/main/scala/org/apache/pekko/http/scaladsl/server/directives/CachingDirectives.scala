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

package org.apache.pekko.http.scaladsl.server.directives

import scala.concurrent.Future

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.annotation.ApiMayChange
import pekko.http.caching.LfuCache
import pekko.http.caching.scaladsl.{ Cache, CachingSettings }
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.model.headers.CacheDirectives._
import pekko.http.scaladsl.server._
import pekko.http.scaladsl.server.Directive0

@ApiMayChange
trait CachingDirectives {
  import pekko.http.scaladsl.server.directives.BasicDirectives._
  import pekko.http.scaladsl.server.directives.RouteDirectives._

  /**
   * Wraps its inner Route with caching support using the given `Cache` implementation and
   * keyer function. Requests that forbid caching, see [[cachingProhibited]], bypass the cache.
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
  def cache[K](cache: Cache[K, RouteResult], keyer: PartialFunction[RequestContext, K]): Directive0 =
    cachingProhibited | alwaysCache(cache, keyer)

  /**
   * Passes only requests to the inner route that explicitly forbid caching with a `Cache-Control` header with either
   * a `no-cache` or `max-age=0` setting.
   */
  def cachingProhibited: Directive0 =
    extract(_.request.headers.exists {
      case x: `Cache-Control` => x.directives.exists {
          case `no-cache`   => true
          case `max-age`(0) => true
          case _            => false
        }
      case _ => false
    }).flatMap(if (_) pass else reject)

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
  def alwaysCache[K](cache: Cache[K, RouteResult], keyer: PartialFunction[RequestContext, K]): Directive0 =
    // Do directive processing asynchronously to avoid locking the cache accidentally (#4092)
    // This will be slightly slower, but the rational here is that caching is used for slower kind of processing
    // anyway so the performance hit should be acceptable.
    Directive { inner => ctx =>
      import ctx.executionContext
      keyer.lift(ctx) match {
        case Some(key) => cache.apply(key, () => Future(inner(())(ctx)).flatten)
        case None      => inner(())(ctx)
      }
    }

  /**
   * Creates an `LfuCache` with default settings obtained from the system's configuration.
   */
  def routeCache[K](implicit s: ActorSystem): Cache[K, RouteResult] =
    LfuCache[K, RouteResult](s)

  /**
   * Creates an `LfuCache`.
   */
  def routeCache[K](settings: CachingSettings): Cache[K, RouteResult] =
    LfuCache[K, RouteResult](settings)
}

object CachingDirectives extends CachingDirectives
