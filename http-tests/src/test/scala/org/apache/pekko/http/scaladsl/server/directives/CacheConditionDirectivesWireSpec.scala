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

package org.apache.pekko.http.scaladsl.server.directives

import java.net.Socket
import java.nio.charset.StandardCharsets.{ ISO_8859_1, US_ASCII }

import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.Using

import org.apache.pekko
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.DateTime
import pekko.http.scaladsl.server.{ Route, RoutingSpec }
import pekko.http.scaladsl.settings.ServerSettings
import pekko.testkit._

class CacheConditionDirectivesWireSpec extends RoutingSpec {
  "An HTTP/1.1 route with conditional" should {
    "honor If-Modified-Since on HEAD without writing a body" in {
      val host = "127.0.0.1"
      val timeout = 5.seconds.dilated
      val lastModified = DateTime(2015, 10, 21, 7, 28, 0)
      val equalDate = "Wed, 21 Oct 2015 07:28:00 GMT"
      val olderDate = "Wed, 21 Oct 2015 07:27:59 GMT"
      val body = "Updated report"
      val route: Route = conditional(lastModified) { complete(body) }

      // Pass HEAD to the directive rather than rewriting it to GET.
      val settings = ServerSettings(system).withEnableHttp2(false).withTransparentHeadRequests(false)
      val binding = Await.result(Http().newServerAt(host, 0).withSettings(settings).bind(route), timeout)

      def expectResponse(method: String, date: String, status: Int, expectedBody: String): Unit =
        withClue(s"$method with If-Modified-Since: $date: ") {
          Using.resource(new Socket()) { socket =>
            socket.connect(binding.localAddress, timeout.toMillis.toInt)
            socket.setSoTimeout(timeout.toMillis.toInt)
            val hostHeader = s"$host:${binding.localAddress.getPort}"
            val request = s"$method /report HTTP/1.1\r\nHost: $hostHeader\r\nIf-Modified-Since: $date\r\n" +
              "Connection: close\r\n\r\n"
            socket.getOutputStream.write(request.getBytes(US_ASCII))

            // Read through EOF so a HEAD-aware response parser cannot hide an incorrectly emitted body.
            val response = new String(socket.getInputStream.readAllBytes(), ISO_8859_1)
            val parts = response.split("\r\n\r\n", 2)
            parts.length shouldBe 2
            parts(0) should startWith(s"HTTP/1.1 $status ")
            parts(1) shouldBe expectedBody
          }
        }

      try {
        expectResponse("HEAD", equalDate, 304, "")
        expectResponse("HEAD", olderDate, 200, "")
        expectResponse("GET", olderDate, 200, body)
      } finally Await.result(binding.terminate(1.second.dilated), timeout)
    }
  }
}
