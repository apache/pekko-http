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

import scala.concurrent.Promise
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.http.impl.util.{ ExampleHttpContexts, PekkoSpecWithMaterializer }
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.HttpMethods.GET
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpProtocols, HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ServerSettings }
import pekko.stream.scaladsl.{ Keep, Source }
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.testkit._
import pekko.util.ByteString

import org.scalatest.concurrent.PatienceConfiguration.Timeout
import org.scalatest.concurrent.ScalaFutures

class Http2ResponseEntityBackpressureSpec extends PekkoSpecWithMaterializer with ScalaFutures {
  "A direct TLS HTTP/2 connection" should {
    "complete a sibling response while application demand for another response is paused" in assertAllStagesStopped {
      val deadline = 5.seconds.dilated
      val producer = TestPublisher.probe[ByteString]()
      val tailOffered = Promise[Done]()
      val download = HttpEntity(
        ContentTypes.`application/octet-stream`,
        Source.fromPublisher(producer).map { bytes =>
          if (bytes == ByteString("b")) tailOffered.success(Done)
          bytes
        })
      val received = TestProbe()
      val http = Http()
      val binding = http.newServerAt("127.0.0.1", 0)
        .enableHttps(ExampleHttpContexts.exampleServerContext)
        .withSettings(ServerSettings(system).withEnableHttp2(true))
        .bindSync { request =>
          received.ref ! request
          request.uri.path.toString match {
            case "/download" => HttpResponse(entity = download)
            case "/sibling"  => HttpResponse(entity = "sibling response")
            case _           => HttpResponse(StatusCodes.NotFound)
          }
        }
        .futureValue(Timeout(deadline))

      try {
        val connection = http.connectionTo("pekko.example.org")
          .toPort(binding.localAddress.getPort)
          .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)
          .withClientConnectionSettings(
            ClientConnectionSettings(system).withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress)))
          .http2()
        val (requests, responses) = TestSource[HttpRequest]().via(connection)
          .toMat(TestSink[HttpResponse]())(Keep.both)
          .run()

        def get(path: String, streamId: Int): HttpResponse = {
          responses.request(1)
          requests.sendNext(HttpRequest(uri = path))
          val request = received.expectMsgType[HttpRequest]
          request.method shouldBe GET
          request.uri.path.toString shouldBe path
          request.protocol shouldBe HttpProtocols.`HTTP/2.0`
          request.attribute(Http2.streamId) shouldBe Some(streamId)
          val response = responses.expectNext()
          response.protocol shouldBe HttpProtocols.`HTTP/2.0`
          response.status shouldBe StatusCodes.OK
          response
        }

        try {
          val bytes = get("/download", 1).entity.dataBytes.runWith(TestSink[ByteString]())
          try {
            bytes.request(1)
            producer.sendNext(ByteString("a"))
            bytes.expectNext(ByteString("a"))

            // Offer more data but leave the source open and do not request more bytes from this entity.
            producer.sendNext(ByteString("b"))
            tailOffered.future.futureValue(Timeout(deadline))

            get("/sibling", 3).entity.dataBytes.runFold(ByteString.empty)(_ ++ _)
              .futureValue(Timeout(deadline)) shouldBe ByteString("sibling response")

            bytes.request(2)
            producer.sendComplete()
            bytes.expectNext(ByteString("b"))
            bytes.expectComplete()
          } finally bytes.cancel()

          requests.sendComplete()
          responses.expectComplete()
        } finally responses.cancel()
      } finally binding.terminate(1.second.dilated).futureValue(Timeout(deadline))
    }
  }
}
