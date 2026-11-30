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

import com.typesafe.config.ConfigFactory
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import org.apache.pekko
import pekko.event.NoLogging
import pekko.http.scaladsl.model.{ HttpMethod, HttpMethods, HttpProtocols, HttpRequest, Uri }
import pekko.http.scaladsl.settings.ClientConnectionSettings

class Http2AsteriskOptionsSettingsSpec extends AnyFreeSpec with Matchers {
  "render server-wide OPTIONS only for the connection opting in" in {
    val defaults = ClientConnectionSettings(ConfigFactory.defaultReference())
    val optedIn = defaults.withHttp2Settings(defaults.http2Settings.withSendAsteriskOptions(true))
    defaults.http2Settings.sendAsteriskOptions shouldBe false
    optedIn.http2Settings.sendAsteriskOptions shouldBe true

    val defaultRenderer = new RequestRendering(defaults, NoLogging)
    val optedInRenderer = new RequestRendering(optedIn, NoLogging)
    val authority = Uri.Authority(Uri.Host("example.test"))
    val root = Uri(scheme = "https", authority = authority)

    def targets(renderer: RequestRendering, method: HttpMethod, uri: Uri): Seq[String] = {
      val request = HttpRequest(method = method, uri = uri, protocol = HttpProtocols.`HTTP/2.0`)
      renderer(request).initialHeaders.keyValuePairs.collect { case (":path", value: String) => value }
    }

    targets(defaultRenderer, HttpMethods.OPTIONS, root) shouldBe Seq("/")
    targets(optedInRenderer, HttpMethods.OPTIONS, root) shouldBe Seq("*")

    val unchangedTargets = Seq(
      (HttpMethods.GET, root, "/"),
      (HttpMethods.OPTIONS, root.withPath(Uri.Path("/")), "/"),
      (HttpMethods.OPTIONS, root.withPath(Uri.Path("/status")), "/status"),
      (HttpMethods.OPTIONS, Uri(scheme = "https", authority = authority, queryString = Some("mode=full")),
        "/?mode=full"),
      (HttpMethods.OPTIONS, Uri(scheme = "https", authority = authority, queryString = Some("")), "/?"))

    unchangedTargets.foreach {
      case (method, uri, expected) =>
        withClue(s"$method $uri: ") {
          targets(defaultRenderer, method, uri) shouldBe Seq(expected)
          targets(optedInRenderer, method, uri) shouldBe Seq(expected)
        }
    }
  }
}
