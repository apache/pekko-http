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

package org.apache.pekko.http.scaladsl.server
package directives

import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util._
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ FormData, HttpEntity, HttpProtocols, HttpRequest }
import pekko.http.scaladsl.model.ContentTypes.`application/json`
import pekko.http.scaladsl.model.HttpMethods.POST
import pekko.http.scaladsl.model.MediaTypes.`application/x-www-form-urlencoded`
import pekko.http.scaladsl.model.headers.`Accept-Encoding`
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.testkit._

class UnsupportedMediaTypeWireSpec extends RoutingSpec {

  "The default rejection handler over HTTP/1.1" should {
    "not advertise request codings when the request media type is unsupported" in {
      val route = Route.seal {
        entity(as[FormData]) { form =>
          complete(form.fields.getOrElse("label", ""))
        }
      }

      val timeout = 5.seconds.dilated
      val host = "127.0.0.1"
      val http = Http()
      val binding = http.newServerAt(host, 0).bind(route).awaitResult(timeout)

      try {
        val json = HttpRequest(POST, "/upload", entity = HttpEntity(`application/json`, """{"label":"normal json"}"""))
        val form = HttpRequest(POST, "/upload",
          entity = HttpEntity(`application/x-www-form-urlencoded`, "label=normal+form"))

        val replies = Source(List(json, form))
          .via(http.outgoingConnection(host, binding.localAddress.getPort))
          .mapAsync(1)(response => response.entity.toStrict(timeout).map(entity => response -> entity.data.utf8String))
          .runWith(Sink.seq)
          .awaitResult(timeout)

        replies should have size 2
        val (rejected, _) = replies.head
        rejected.protocol shouldBe HttpProtocols.`HTTP/1.1`
        rejected.status.intValue shouldBe 415
        // RFC 9110, Section 12.5.3: a media-type rejection must not advertise content codings.
        rejected.header[`Accept-Encoding`] shouldBe None
        rejected.headers.exists(_.is("accept-encoding")) shouldBe false

        val (accepted, body) = replies(1)
        accepted.protocol shouldBe HttpProtocols.`HTTP/1.1`
        accepted.status.intValue shouldBe 200
        body shouldBe "normal form"
      } finally binding.terminate(1.second.dilated).awaitResult(timeout)
    }
  }
}
