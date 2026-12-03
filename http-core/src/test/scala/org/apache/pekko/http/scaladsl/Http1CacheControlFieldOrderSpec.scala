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

package org.apache.pekko.http.scaladsl

import scala.concurrent.Await
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.model.{ HttpProtocols, HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.model.headers.{ `Cache-Control`, CacheDirectives, RawHeader }
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.testkit.TestDuration
import pekko.util.ByteString

class Http1CacheControlFieldOrderSpec extends PekkoSpecWithMaterializer {
  "HTTP/1.1 Cache-Control response fields" should {
    "preserve the order of repeated fields and distinguish bare from qualified no-cache over TCP" in {
      import CacheDirectives._
      import system.dispatcher

      val host = "127.0.0.1"
      val timeout = 5.seconds.dilated
      val binding = Await.result(
        Http()
          .newServerAt(host, 0)
          .withSettings(ServerSettings(system).withEnableHttp2(false))
          .bindSync { request =>
            request.uri.path.toString match {
              case "/qualified" =>
                HttpResponse(
                  headers = List(
                    RawHeader("Cache-Control", "private"),
                    RawHeader("Cache-Control", """no-cache="X-Report-Style, X-Report-View"""")),
                  entity = "qualified response")
              case "/bare" =>
                HttpResponse(
                  headers = List(RawHeader("Cache-Control", "no-cache"), RawHeader("Cache-Control", "private")),
                  entity = "bare response")
              case _ =>
                HttpResponse(status = StatusCodes.NotFound)
            }
          },
        timeout)

      try {
        val observations = Await.result(
          Source(List(HttpRequest(uri = "/qualified"), HttpRequest(uri = "/bare")))
            .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
            .mapAsync(1) { response =>
              response.protocol shouldBe HttpProtocols.`HTTP/1.1`
              response.status shouldBe StatusCodes.OK
              response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map { bytes =>
                response.headers.filter(_.is("cache-control")) -> bytes
              }
            }
            .runWith(Sink.seq),
          timeout)

        observations shouldBe Seq(
          Seq(`Cache-Control`(`private`()), `Cache-Control`(`no-cache`("X-Report-Style", "X-Report-View"))) ->
          ByteString("qualified response"),
          Seq(`Cache-Control`(`no-cache`), `Cache-Control`(`private`())) -> ByteString("bare response"))
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }
  }
}
