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
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.{
  `Accept-Ranges`,
  ByteRange,
  `Content-Range`,
  ETag,
  EntityTag,
  `If-Range`,
  Range,
  RangeUnits
}
import pekko.http.scaladsl.server.Directives.{ complete, conditional, extractRequest, get, withRangeSupport }
import pekko.http.scaladsl.server.Route
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ServerSettings }
import pekko.stream.scaladsl.Keep
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.testkit._
import pekko.util.ByteString

import org.scalatest.concurrent.PatienceConfiguration.Timeout
import org.scalatest.concurrent.ScalaFutures

class Http2TransparentHeadRangeSpec extends PekkoSpecWithMaterializer with ScalaFutures {
  "A native HTTP/2 listener" should {
    "ignore range semantics for transparent HEAD without removing the request headers" in assertAllStagesStopped {
      val observed = TestProbe()
      val range = Range(ByteRange(2, 4))
      val stale = `If-Range`(EntityTag("previous"))
      val handler = Route.toFunction(get {
        conditional(EntityTag("current")) {
          withRangeSupport {
            extractRequest { request =>
              observed.ref ! ((request.method, request.header[Range], request.header[`If-Range`]))
              complete(HttpEntity(ContentTypes.`application/octet-stream`, ByteString("0123456789")))
            }
          }
        }
      })
      val deadline = 3.seconds.dilated
      val settings = ServerSettings(system).withEnableHttp2(true).withTransparentHeadRequests(true)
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

        def roundTrip(method: HttpMethod, requestHeaders: List[HttpHeader]): HttpResponse = {
          responses.request(1)
          requests.sendNext(HttpRequest(method, uri = "/document", headers = requestHeaders))
          val response = responses.expectNext()
          response.protocol shouldBe HttpProtocols.`HTTP/2.0`
          response.header[ETag] shouldBe Some(ETag(EntityTag("current")))
          response.header[`Accept-Ranges`] shouldBe Some(`Accept-Ranges`(RangeUnits.Bytes))
          response
        }

        def checkHead(ifRange: Option[`If-Range`]): Unit = {
          val response = roundTrip(HttpMethods.HEAD, range :: ifRange.toList)
          response.status shouldBe StatusCodes.OK
          response.headers.exists(_.is("content-range")) shouldBe false
          response.entity.toStrict(deadline).futureValue(Timeout(deadline)).data shouldBe ByteString.empty
          observed.expectMsg((HttpMethods.GET, Some(range), ifRange))
        }

        try {
          val full = roundTrip(HttpMethods.GET, Nil)
          full.status shouldBe StatusCodes.OK
          full.header[`Content-Range`] shouldBe None
          full.entity.toStrict(deadline).futureValue(Timeout(deadline)).data shouldBe ByteString("0123456789")
          observed.expectMsg((HttpMethods.GET, None, None))

          checkHead(None)
          checkHead(Some(stale))

          val partial = roundTrip(HttpMethods.GET, List(range))
          partial.status shouldBe StatusCodes.PartialContent
          partial.header[`Content-Range`] shouldBe Some(`Content-Range`(ContentRange(2, 4, 10)))
          partial.entity.toStrict(deadline).futureValue(Timeout(deadline)).data shouldBe ByteString("234")
          observed.expectMsg((HttpMethods.GET, Some(range), None))
        } finally {
          try requests.sendComplete()
          finally responses.cancel()
        }
      } finally binding.terminate(1.second.dilated).futureValue(Timeout(deadline))
    }
  }
}
