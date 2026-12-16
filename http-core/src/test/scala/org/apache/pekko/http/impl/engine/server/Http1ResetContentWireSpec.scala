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

import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.Using

import org.apache.pekko
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpResponse, StatusCodes, TransferEncodings }
import pekko.http.scaladsl.model.headers.`Transfer-Encoding`
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.testkit.TestDuration

class Http1ResetContentWireSpec extends PekkoSpecWithMaterializer {
  "The HTTP/1.1 server" should {
    "delimit a Reset Content response with a known-empty chunked entity and keep the connection open" in {
      verifyReset("GET", List("0"))
    }

    "send no body or zero-length metadata for HEAD on the same reusable connection" in {
      verifyReset("HEAD", Nil)
    }
  }

  private def verifyReset(method: String, expectedLengths: List[String]): Unit =
    assertAllStagesStopped {
      val timeout = 5.seconds.dilated
      val settings = ServerSettings(system).withEnableHttp2(false)
      val binding = Await.result(
        Http().newServerAt("127.0.0.1", 0).withSettings(settings).bindSync { request =>
          request.uri.path.toString match {
            case path @ ("/reset" | "/reset-with-chunking") =>
              val headers =
                if (path == "/reset-with-chunking") List(`Transfer-Encoding`(TransferEncodings.chunked)) else Nil
              HttpResponse(StatusCodes.ResetContent,
                headers = headers,
                entity = HttpEntity.Chunked(ContentTypes.`application/octet-stream`, Source.empty))
            case "/next" => HttpResponse(entity = "ready\n")
            case _       => HttpResponse(StatusCodes.NotFound)
          }
        },
        timeout)

      try {
        Using.resource(new Socket()) { peer =>
          peer.connect(binding.localAddress, timeout.toMillis.toInt)
          peer.setSoTimeout(timeout.toMillis.toInt)
          val authority = s"127.0.0.1:${binding.localAddress.getPort}"
          val in = new BufferedReader(new InputStreamReader(peer.getInputStream, US_ASCII))
          val out = peer.getOutputStream

          def request(requestMethod: String, path: String, expectedStatusLine: String): List[String] = {
            out.write(s"$requestMethod $path HTTP/1.1\r\nHost: $authority\r\n\r\n".getBytes(US_ASCII))
            out.flush()
            in.readLine() shouldBe expectedStatusLine

            val fields = List.newBuilder[String]
            var line = in.readLine()
            while (line != null && line.nonEmpty) {
              fields += line
              line = in.readLine()
            }
            line shouldBe ""
            fields.result()
          }

          def fieldValues(fields: List[String], name: String): List[String] = {
            val prefix = name + ":"
            fields.collect {
              case field if field.regionMatches(true, 0, prefix, 0, prefix.length) =>
                field.drop(prefix.length).trim
            }
          }

          for (path <- List("/reset", "/reset-with-chunking")) {
            withClue(s"$path: ") {
              val resetFields = request(method, path, "HTTP/1.1 205 Reset Content")
              fieldValues(resetFields, "Content-Length") shouldBe expectedLengths
              fieldValues(resetFields, "Content-Type") shouldBe List("application/octet-stream")
              fieldValues(resetFields, "Transfer-Encoding") shouldBe empty

              // On the same socket the next status follows directly, without a 205 body or chunk marker.
              val nextFields = request("GET", "/next", "HTTP/1.1 200 OK")
              fieldValues(nextFields, "Content-Length") shouldBe List("6")
              List.fill(6)(in.read()) shouldBe "ready\n".map(_.toInt).toList
            }
          }
        }
      } finally {
        Await.result(binding.terminate(1.second), timeout)
      }
    }
}
