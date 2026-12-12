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

package org.apache.pekko.http.impl.engine.http2

import org.apache.pekko
import pekko.http.scaladsl.model.{ HttpMethods, HttpProtocols, HttpRequest, HttpResponse, StatusCodes }

class Http2RequestTargetFixtureSpec extends Http2SpecWithMaterializer("") {
  "The HTTP/2 request fixture" should {
    "deliver the complete explicit web target to the server application".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        network.sendRequest(1, HttpRequest(uri = "https://catalog.example.test:8443/items?type=tea&sort=price"))

        val request = user.expectRequest()
        request.method shouldBe HttpMethods.GET
        request.protocol shouldBe HttpProtocols.`HTTP/2.0`
        request.uri.scheme shouldBe "https"
        request.uri.authority.host.address shouldBe "catalog.example.test"
        request.uri.authority.port shouldBe 8443
        request.uri.path.toString shouldBe "/items"
        request.uri.rawQueryString shouldBe Some("type=tea&sort=price")

        user.emitResponse(1, HttpResponse(StatusCodes.NoContent))
        network.expectDecodedResponseHEADERSPairs(1).toMap should contain(":status" -> "204")
      })
  }
}
