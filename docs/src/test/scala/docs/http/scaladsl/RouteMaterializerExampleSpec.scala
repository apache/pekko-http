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

package docs.http.scaladsl

import scala.concurrent.Future

import org.apache.pekko
import pekko.actor.ClassicActorSystemProvider
import pekko.http.scaladsl.{ Http, ServerBuilder }
import pekko.http.scaladsl.model.{ HttpRequest, StatusCodes }
import pekko.http.scaladsl.server.{ Directives, Route, RoutingSpec }
import pekko.stream.{ Materializer, SystemMaterializer }

class RouteMaterializerExampleSpec extends RoutingSpec {
  // #bind-with-materializer
  def scopedRoute(route: Route, materializer: Materializer): Route = {
    val sealedRoute: Route = Route.seal(route)
    Directives.withMaterializer(materializer) { sealedRoute }
  }

  def bindRoute(builder: ServerBuilder, route: Route, materializer: Materializer)(
      implicit system: ClassicActorSystemProvider): Future[Http.ServerBinding] =
    builder.withMaterializer(materializer).bind(scopedRoute(route, materializer))
  // #bind-with-materializer

  "A materializer-scoped route" should {
    "use the supplied materializer after Scala route conversion" in {
      val materializer = Materializer.createMaterializer(system)
      try {
        (SystemMaterializer(system).materializer eq materializer) shouldBe false
        val route = extractMaterializer { observed =>
          (observed should be).theSameInstanceAs(materializer)
          complete(StatusCodes.OK)
        }
        val handler = Route.toFunction(scopedRoute(route, materializer))(system)
        val response = handler(HttpRequest()).futureValue
        response.status shouldBe StatusCodes.OK
      } finally materializer.shutdown()
    }
  }
}
