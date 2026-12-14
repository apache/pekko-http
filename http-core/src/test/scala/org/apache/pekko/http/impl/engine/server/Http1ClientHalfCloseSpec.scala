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

package org.apache.pekko.http.impl.engine.server

import java.io.{ BufferedReader, InputStreamReader }
import java.net.Socket
import java.nio.charset.StandardCharsets.US_ASCII

import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration._
import scala.util.Using

import org.apache.pekko
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ HttpMethods, HttpProtocols, HttpRequest, HttpResponse }
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.scaladsl.{ Flow, Keep }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.testkit._

class Http1ClientHalfCloseSpec extends PekkoSpecWithMaterializer {
  "An HTTP/1.1 server binding" should {
    "deliver a pending response after the client half-closes its TCP write side" in assertAllStagesStopped {
      val timeout = 5.seconds.dilated
      val host = "127.0.0.1"
      val probes = Promise[(TestSubscriber.Probe[HttpRequest], TestPublisher.Probe[HttpResponse])]()
      val handler =
        Flow.fromSinkAndSourceMat(TestSink[HttpRequest](), TestSource[HttpResponse]())(Keep.both)
          .mapMaterializedValue { pair =>
            probes.success(pair)
          }
      // Keep pulling the request side while one response is still pending.
      val settings = ServerSettings(system).withEnableHttp2(false).withPipeliningLimit(2)
      val binding = Await.result(Http().newServerAt(host, 0).withSettings(settings).bindFlow(handler), timeout)

      try {
        Using.resource(new Socket()) { socket =>
          socket.connect(binding.localAddress, timeout.toMillis.toInt)
          socket.setSoTimeout(timeout.toMillis.toInt)
          val authority = s"$host:${binding.localAddress.getPort}"
          val output = socket.getOutputStream
          output.write(s"GET /half-close HTTP/1.1\r\nHost: $authority\r\n\r\n".getBytes(US_ASCII))
          output.flush()

          val (requests, responses) = Await.result(probes.future, timeout)
          requests.request(2)
          val request = requests.expectNext()
          request.method shouldBe HttpMethods.GET
          request.protocol shouldBe HttpProtocols.`HTTP/1.1`
          request.uri.path.toString shouldBe "/half-close"
          request.entity.isKnownEmpty shouldBe true

          socket.shutdownOutput()
          // The HTTP request outlet has observed the peer's EOF; the response outlet is still open.
          requests.expectComplete()
          responses.sendNext(HttpResponse(entity = "done"))

          val input = new BufferedReader(new InputStreamReader(socket.getInputStream, US_ASCII))
          input.readLine() shouldBe "HTTP/1.1 200 OK"
          val fields = Iterator.continually(input.readLine()).takeWhile(line => line != null && line.nonEmpty).toList
          fields.exists(_.equalsIgnoreCase("Connection: close")) shouldBe true
          Iterator.fill(4)(input.read().toChar).mkString shouldBe "done"
          input.read() shouldBe -1
          responses.expectCancellation()
        }
      } finally Await.result(binding.terminate(1.second.dilated), timeout)
    }
  }
}
