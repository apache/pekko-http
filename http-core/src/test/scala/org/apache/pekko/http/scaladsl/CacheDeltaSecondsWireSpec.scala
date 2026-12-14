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
import pekko.http.scaladsl.model.{ HttpMethods, HttpProtocols, HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.model.headers.{ `Cache-Control`, Age, RawHeader }
import pekko.http.scaladsl.model.headers.CacheDirectives.`max-age`
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.testkit._
import pekko.util.ByteString

class CacheDeltaSecondsWireSpec extends PekkoSpecWithMaterializer {
  import system.dispatcher

  "HTTP cache metadata" should {
    "preserve small zero-padded delta-seconds over HTTP/1.1" in assertAllStagesStopped {
      val timeout = 5.seconds.dilated
      val host = "127.0.0.1"
      val cases = List(
        ("/zero", "0", "0", 0L, 0L),
        ("/positive", "42", "120", 42L, 120L),
        ("/padded", "000000000007", "000000000015", 7L, 15L))
      val wireValues = cases.map { case (path, age, maxAge, _, _) => path -> (age, maxAge) }.toMap

      val binding = Await.result(
        Http().newServerAt(host, 0).withSettings(ServerSettings(system).withEnableHttp2(false)).bindSync { request =>
          val path = request.uri.path.toString
          val (age, maxAge) = wireValues(path)
          HttpResponse(headers = List(RawHeader("Age", age), RawHeader("Cache-Control", s"max-age=$maxAge")),
            entity = path)
        }, timeout)

      try {
        val requests = cases.map { case (path, _, _, _, _) => HttpRequest(HttpMethods.GET, path) }
        val responses = Await.result(
          Source(requests)
            .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
            .mapAsync(1) { response =>
              response.entity.toStrict(timeout).map(strict => response -> strict.data)
            }
            .runWith(Sink.seq),
          timeout)
        responses.size shouldBe cases.size
        cases.zip(responses).foreach { case ((path, _, _, expectedAge, expectedMaxAge), (response, body)) =>
          withClue(s"$path: ") {
            response.protocol shouldBe HttpProtocols.`HTTP/1.1`
            response.status shouldBe StatusCodes.OK
            response.header[Age] shouldBe Some(Age(expectedAge))
            response.header[`Cache-Control`].map(_.directives) shouldBe Some(Seq(`max-age`(expectedMaxAge)))
            body shouldBe ByteString(path)
          }
        }
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }
  }
}
