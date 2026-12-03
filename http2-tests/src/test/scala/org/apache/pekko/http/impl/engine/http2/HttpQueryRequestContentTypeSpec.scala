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

import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util.{ ExampleHttpContexts, PekkoSpecWithMaterializer }
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{
  ContentTypes,
  HttpEntity,
  HttpMethods,
  HttpProtocols,
  HttpRequest,
  HttpResponse,
  StatusCodes
}
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ServerSettings }
import pekko.stream.scaladsl.{ Sink, Source }

import org.scalatest.concurrent.ScalaFutures

class HttpQueryRequestContentTypeSpec extends PekkoSpecWithMaterializer with ScalaFutures {
  "QUERY requests" should {
    "preserve declared media types and reject untyped QUERY requests over HTTP/1.1 and HTTP/2 TLS" in {
      import system.dispatcher

      val handledRequests = new AtomicInteger
      val http = Http()
      val binding = http.newServerAt("localhost", 0)
        .enableHttps(ExampleHttpContexts.exampleServerContext)
        .withSettings(ServerSettings(system).withEnableHttp2(true))
        .bind { request =>
          val _ = handledRequests.incrementAndGet()
          request.entity.toStrict(3.seconds).map { entity =>
            val observed =
              s"${request.protocol.value}|${request.method.value}|${entity.contentType}|${entity.data.utf8String}"
            HttpResponse(entity = observed)
          }
        }
        .futureValue(timeout(5.seconds))

      try {
        val settings = ClientConnectionSettings(system)
          .withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress))
        val client = http.connectionTo("pekko.example.org")
          .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)
          .withClientConnectionSettings(settings)
        val mediaType = ContentTypes.`text/plain(UTF-8)`
        val requests = List(
          HttpRequest(HttpMethods.QUERY, "/search", entity = HttpEntity.empty(mediaType)),
          HttpRequest(HttpMethods.QUERY, "/search", entity = HttpEntity(mediaType, "limit=2")))

        for ((protocol, connection) <- List(
            HttpProtocols.`HTTP/1.1` -> client.https(),
            HttpProtocols.`HTTP/2.0` -> client.http2())) {
          val responses = Source(requests)
            .via(connection)
            .mapAsync(1) { response =>
              response.entity.toStrict(3.seconds).map { entity =>
                (response.protocol, response.status, entity.data.utf8String)
              }
            }
            .take(requests.size.toLong)
            .runWith(Sink.seq)
            .futureValue(timeout(8.seconds))

          responses should contain theSameElementsAs List(
            (protocol, StatusCodes.OK, s"${protocol.value}|QUERY|text/plain; charset=UTF-8|"),
            (protocol, StatusCodes.OK, s"${protocol.value}|QUERY|text/plain; charset=UTF-8|limit=2"))

          val handledBeforeUntyped = handledRequests.get()
          val untypedResponse = Source.single(HttpRequest(HttpMethods.QUERY, "/search", entity = HttpEntity.Empty))
            .via(connection)
            .mapAsync(1) { response =>
              response.discardEntityBytes().future.map(_ => (response.protocol, response.status))
            }
            .runWith(Sink.head)
            .futureValue(timeout(8.seconds))

          untypedResponse shouldBe ((protocol, StatusCodes.BadRequest))
          handledRequests.get() shouldBe handledBeforeUntyped
        }
      } finally binding.terminate(1.second).futureValue(timeout(3.seconds))
    }
  }
}
