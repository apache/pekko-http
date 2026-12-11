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
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ HttpProtocols, HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.scaladsl.StreamTestKit

class Http2UnregisteredStatusSpec extends PekkoSpecWithMaterializer {
  "The HTTP/2 client" should {
    for (registerStatus <- Seq(false, true)) {
      s"preserve a nonstandard status on the wire (client registration: $registerStatus)" in
      StreamTestKit.assertAllStagesStopped {
        val serverStatus = StatusCodes.custom(299, "Server reason")
        val clientStatus = StatusCodes.custom(299, "Client reason")
        val settings = ClientConnectionSettings(system)
        val clientSettings =
          if (registerStatus) settings.withParserSettings(settings.parserSettings.withCustomStatusCodes(clientStatus))
          else settings

        val host = "127.0.0.1"
        val http = Http()
        val binding = http.newServerAt(host, 0).bindSync { request =>
          request.uri.path.toString match {
            case "/unregistered" => HttpResponse(status = serverStatus, entity = "unregistered success body")
            case "/known"        => HttpResponse(status = StatusCodes.OK, entity = "known success body")
            case _               => HttpResponse(StatusCodes.NotFound)
          }
        }.futureValue

        try {
          val connection = http.connectionTo(host)
            .toPort(binding.localAddress.getPort)
            .withClientConnectionSettings(clientSettings)
            .http2WithPriorKnowledge()
          val requests = TestPublisher.probe[HttpRequest]()
          val responses = TestSubscriber.probe[HttpResponse]()
          Source.fromPublisher(requests).via(connection).runWith(Sink.fromSubscriber(responses))

          try {
            requests.sendNext(HttpRequest(uri = "/unregistered"))
            val response = responses.requestNext()
            response.protocol shouldBe HttpProtocols.`HTTP/2.0`
            response.status.intValue shouldBe 299
            response.status.isSuccess shouldBe true
            response.status.reason shouldBe (if (registerStatus) "Client reason" else "")
            response.entity.toStrict(3.seconds).futureValue.data.utf8String shouldBe "unregistered success body"

            // A second response must still arrive on the same connection.
            requests.sendNext(HttpRequest(uri = "/known"))
            val known = responses.requestNext()
            known.protocol shouldBe HttpProtocols.`HTTP/2.0`
            known.status shouldBe theSameInstanceAs(StatusCodes.OK)
            known.entity.toStrict(3.seconds).futureValue.data.utf8String shouldBe "known success body"
            requests.sendComplete()
            responses.expectComplete()
          } finally responses.cancel()
        } finally binding.terminate(1.second).futureValue
      }
    }
  }
}
