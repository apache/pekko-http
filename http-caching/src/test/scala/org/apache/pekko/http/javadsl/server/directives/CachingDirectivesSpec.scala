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

package org.apache.pekko.http.javadsl.server.directives

import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko
import pekko.http.caching.javadsl.{ Cache, CachingSettings }
import pekko.http.javadsl.model.{ HttpMethods => JHttpMethods, Uri => JUri }
import pekko.http.javadsl.server.{ Directives, RequestContext, Route, RouteResult }
import pekko.http.scaladsl.testkit.ScalatestRouteTest
import pekko.japi.pf.PFBuilder

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class CachingDirectivesSpec extends AnyWordSpec with Matchers with ScalatestRouteTest {

  private val getKeyer: PartialFunction[RequestContext, JUri] =
    new PFBuilder[RequestContext, JUri]()
      .`match`(classOf[RequestContext],
        (ctx: RequestContext) => ctx.getRequest.method == JHttpMethods.GET,
        (ctx: RequestContext) => ctx.getRequest.getUri)
      .build()

  private def countingRoute(wrap: (Cache[JUri, RouteResult], Route) => Route) = {
    val counter = new AtomicInteger
    val inner = Directives.extract[String](_ => counter.incrementAndGet().toString, s => Directives.complete(s))
    wrap(CachingDirectives.routeCache[JUri](CachingSettings.create(system)), inner).asScala
  }

  private def bypassTheCache(route: pekko.http.scaladsl.server.Route) = {
    Get("/") ~> route ~> check { responseAs[String] shouldEqual "1" }
    Get("/") ~> route ~> check { responseAs[String] shouldEqual "1" }
    // the keyer is not defined for this method
    Post("/") ~> route ~> check { responseAs[String] shouldEqual "2" }
    Post("/") ~> route ~> check { responseAs[String] shouldEqual "3" }
  }

  "the cache directive of the Java DSL" should {
    "bypass the cache for a request the keyer is not defined for" in {
      bypassTheCache(countingRoute((cache, inner) => CachingDirectives.cache(cache, getKeyer, () => inner)))
    }
  }
  "the alwaysCache directive of the Java DSL" should {
    "bypass the cache for a request the keyer is not defined for" in {
      bypassTheCache(countingRoute((cache, inner) => CachingDirectives.alwaysCache(cache, getKeyer, () => inner)))
    }
  }
}
