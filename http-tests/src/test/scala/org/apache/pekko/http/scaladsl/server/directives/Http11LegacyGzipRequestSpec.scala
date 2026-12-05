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

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.Using

import org.apache.pekko
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpProtocols, StatusCodes }
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.http.scaladsl.server.RoutingSpec
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.testkit.TestDuration
import pekko.util.ByteString

class Http11LegacyGzipRequestSpec extends RoutingSpec {
  "The default HTTP/1.1 request decoder" should {
    "decode a single mixed-case legacy gzip content coding over TCP" in {
      val expected = ByteString("legacy gzip upload")
      val out = new ByteArrayOutputStream
      Using.resource(new GZIPOutputStream(out))(_.write(expected.toArray))

      val contentType = ContentTypes.`application/octet-stream`
      val route = decodeRequest {
        entity(as[ByteString]) { decoded =>
          complete(HttpEntity(contentType, decoded))
        }
      }
      val request = Post("/legacy", HttpEntity(contentType, ByteString(out.toByteArray)))
        .addHeader(RawHeader("Content-Encoding", "X-GZip"))

      val timeout = 5.seconds.dilated
      val host = "127.0.0.1"
      val settings = ServerSettings(system).withEnableHttp2(false)
      val binding = Await.result(Http().newServerAt(host, 0).withSettings(settings).bind(route), timeout)
      try {
        val received = Source.single(request)
          .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
          .mapAsync(1)(response =>
            response.entity.toStrict(timeout).map(entity => (response.status, response.protocol, entity.data)))
          .runWith(Sink.head)

        Await.result(received, timeout) shouldBe ((StatusCodes.OK, HttpProtocols.`HTTP/1.1`, expected))
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }
  }
}
