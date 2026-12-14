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

import scala.concurrent.{ Await, Future, Promise }
import scala.concurrent.duration._
import scala.util.Using

import org.apache.pekko
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ HttpResponse, StatusCodes }
import pekko.http.scaladsl.settings.ServerSettings
import pekko.testkit._

class Http1PipelinedResponseOrderSpec extends PekkoSpecWithMaterializer {
  "An HTTP/1.1 server binding" should {
    "write pipelined responses in request order when the later handler completes first" in {
      val timeout = 5.seconds.dilated
      val host = "127.0.0.1"
      val first = HttpResponse(entity = "first")
      val second = HttpResponse(StatusCodes.Accepted, entity = "second")
      val firstAdmitted = Promise[Unit]()
      val firstResponse = Promise[HttpResponse]()
      val secondReady = Promise[Boolean]()
      val settings = ServerSettings(system).withEnableHttp2(false).withPipeliningLimit(2)
      val binding = Await.result(
        Http().newServerAt(host, 0).withSettings(settings).bind { request =>
          request.uri.path.toString match {
            case "/first" =>
              firstAdmitted.success(())
              firstResponse.future
            case "/second" =>
              // Return an already-completed Future, while the first handler's Future is still held by the test.
              val completed = Future.successful(second)
              secondReady.success(firstAdmitted.isCompleted)
              completed
            case path => Future.failed(new IllegalArgumentException(s"Unexpected path: $path"))
          }
        },
        timeout)

      try {
        Using.resource(new Socket()) { socket =>
          socket.connect(binding.localAddress, timeout.toMillis.toInt)
          socket.setSoTimeout(timeout.toMillis.toInt)
          val authority = s"$host:${binding.localAddress.getPort}"
          val output = socket.getOutputStream
          output.write(
            (s"GET /first HTTP/1.1\r\nHost: $authority\r\n\r\n" +
            s"GET /second HTTP/1.1\r\nHost: $authority\r\n\r\n").getBytes(US_ASCII))
          output.flush()

          Await.result(secondReady.future, timeout) shouldBe true
          firstResponse.isCompleted shouldBe false
          firstResponse.success(first)

          val input = new BufferedReader(new InputStreamReader(socket.getInputStream, US_ASCII))
          def expectResponse(status: Int, body: String): Unit = {
            input.readLine() should startWith(s"HTTP/1.1 $status ")
            var line = input.readLine()
            while (line != null && line.nonEmpty) line = input.readLine()
            line shouldBe ""
            // Use the independently expected ASCII body length, not a value read from the server.
            Iterator.fill(body.length)(input.read().toChar).mkString shouldBe body
          }
          expectResponse(200, "first")
          expectResponse(202, "second")
        }
      } finally {
        firstResponse.trySuccess(first)
        Await.result(binding.terminate(1.second), timeout)
      }
    }
  }
}
