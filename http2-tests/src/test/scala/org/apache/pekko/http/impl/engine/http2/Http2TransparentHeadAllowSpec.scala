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

import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util.{ ExampleHttpContexts, PekkoSpecWithMaterializer }
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ HttpMethod, HttpMethods, HttpProtocols, HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.model.headers.Allow
import pekko.http.scaladsl.server.Directives.{ complete, get, path }
import pekko.http.scaladsl.server.Route
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ServerSettings }
import pekko.stream.scaladsl.Keep
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.testkit._
import pekko.util.ByteString

import org.scalatest.concurrent.PatienceConfiguration.Timeout
import org.scalatest.concurrent.ScalaFutures

class Http2TransparentHeadAllowSpec extends PekkoSpecWithMaterializer with ScalaFutures {
  private lazy val handler = Route.toFunction(path("report") {
    get { complete("report") }
  })

  "A native HTTP/2 listener" should {
    val cases = Seq(
      (true, Set[HttpMethod](HttpMethods.GET, HttpMethods.HEAD), StatusCodes.OK),
      (false, Set[HttpMethod](HttpMethods.GET), StatusCodes.MethodNotAllowed))

    for ((transparentHead, expectedMethods, expectedHeadStatus) <- cases) {
      s"advertise the methods the resource can serve (transparent HEAD = $transparentHead)" in assertAllStagesStopped {
        val deadline = 3.seconds.dilated
        val settings = ServerSettings(system).withEnableHttp2(true).withTransparentHeadRequests(transparentHead)
        val binding = Http().newServerAt("127.0.0.1", 0)
          .withSettings(settings)
          .enableHttps(ExampleHttpContexts.exampleServerContext)
          .bind(handler)
          .futureValue(Timeout(deadline))

        try {
          val client = Http().connectionTo("pekko.example.org")
            .toPort(binding.localAddress.getPort)
            .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)
            .withClientConnectionSettings(
              ClientConnectionSettings(system).withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress)))
            .http2()
          val (requests, responses) = TestSource[HttpRequest]().via(client)
            .toMat(TestSink[HttpResponse]())(Keep.both)
            .run()

          def roundTrip(method: HttpMethod): HttpResponse = {
            responses.request(1)
            requests.sendNext(HttpRequest(method, uri = "/report"))
            val response = responses.expectNext()
            response.protocol shouldBe HttpProtocols.`HTTP/2.0`
            response
          }

          try {
            val rejected = roundTrip(HttpMethods.POST)
            rejected.status shouldBe StatusCodes.MethodNotAllowed
            rejected.headers.count(_.is("allow")) shouldBe 1
            val allowed = rejected.header[Allow].getOrElse(fail("Expected a modeled Allow field")).methods
            allowed.size shouldBe expectedMethods.size
            allowed.toSet shouldBe expectedMethods
            rejected.discardEntityBytes().future.futureValue(Timeout(deadline))

            val head = roundTrip(HttpMethods.HEAD)
            head.status shouldBe expectedHeadStatus
            head.entity.toStrict(deadline).futureValue(Timeout(deadline)).data shouldBe ByteString.empty
          } finally {
            try requests.sendComplete()
            finally responses.cancel()
          }
        } finally binding.terminate(1.second.dilated).futureValue(Timeout(deadline))
      }
    }
  }
}
