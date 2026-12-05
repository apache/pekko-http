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

import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpMethods, HttpProtocols, HttpRequest, StatusCodes }
import pekko.http.scaladsl.model.headers.{ `Content-Encoding`, HttpEncodings, RawHeader }
import pekko.http.scaladsl.server.Directives._
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.stream.testkit.scaladsl.StreamTestKit
import pekko.testkit.TestDuration
import pekko.util.ByteString

class Http11GzipRequestDecodingSpec extends PekkoSpecWithMaterializer {
  import system.dispatcher

  "The HTTP/1.1 routing stack" should {
    "decode one gzip coding from a chunked request" in StreamTestKit.assertAllStagesStopped {
      val expected = ByteString("first line\nsecond line\n")
      val out = new ByteArrayOutputStream
      val gzip = new GZIPOutputStream(out)
      try gzip.write(expected.toArray)
      finally gzip.close()
      val bytes = ByteString(out.toByteArray)
      val (first, second) = bytes.splitAt(bytes.length / 2)

      val contentType = ContentTypes.`application/octet-stream`
      val requests = Promise[(HttpRequest, HttpRequest)]()
      val route = post {
        extractRequest { received =>
          decodeRequest {
            extractRequest { decoded =>
              val _ = requests.trySuccess(received -> decoded)
              entity(as[ByteString]) { data => complete(HttpEntity(contentType, data)) }
            }
          }
        }
      }

      val timeout = 5.seconds.dilated
      val host = "127.0.0.1"
      val binding = Await.result(Http().newServerAt(host, 0).bind(route), timeout)
      try {
        val request = HttpRequest(
          method = HttpMethods.POST,
          uri = "/upload",
          headers = List(RawHeader("Content-Encoding", "gzip")),
          entity = HttpEntity.Chunked.fromData(contentType, Source(List(first, second))))
        val result = Source.single(request)
          .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
          .mapAsync(1)(response => response.entity.toStrict(timeout).map(entity => response -> entity.data))
          .runWith(Sink.head)
        val (response, data) = Await.result(result, timeout)
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        response.status shouldBe StatusCodes.OK
        data shouldBe expected

        val (received, decoded) = Await.result(requests.future, timeout)
        received.protocol shouldBe HttpProtocols.`HTTP/1.1`
        received.entity.isChunked shouldBe true
        received.header[`Content-Encoding`] shouldBe Some(`Content-Encoding`(HttpEncodings.gzip))
        decoded.headers.exists(_.is("content-encoding")) shouldBe false
        decoded.entity.contentType shouldBe contentType
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }
  }
}
