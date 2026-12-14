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

import java.io.BufferedInputStream
import java.net.Socket
import java.nio.charset.StandardCharsets.US_ASCII

import scala.concurrent.Await
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util.{ ExampleHttpContexts, PekkoSpecWithMaterializer }
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpResponse, StatusCodes }
import pekko.http.scaladsl.model.headers.Connection
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.TLSClosing
import pekko.stream.TLSProtocol.{ SendBytes, SessionBytes, SessionTruncated, SslTlsInbound, SslTlsOutbound }
import pekko.stream.scaladsl.{ Source, TLS, Tcp }
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit.TestDuration
import pekko.util.ByteString

class Http1ServerCloseSpec extends PekkoSpecWithMaterializer {
  "The HTTP/1.1 server" should {
    "send a complete closing response after reusing a connection" in assertAllStagesStopped {
      val timeout = 3.seconds.dilated
      val defaults = ServerSettings(system).withEnableHttp2(false)
      val settings = defaults.withTimeouts(defaults.timeouts.withIdleTimeout(Duration.Inf))
      val host = "127.0.0.1"
      val binding = Await.result(
        Http().newServerAt(host, 0).withSettings(settings).bindSync { request =>
          request.uri.path.toString match {
            case "/first" => HttpResponse(entity = "first")
            case "/last"  =>
              HttpResponse(
                headers = List(Connection("close")),
                entity = HttpEntity.Default(ContentTypes.`text/plain(UTF-8)`, 10L,
                  Source(List(ByteString("final "), ByteString("body")))))
            case _ => HttpResponse(StatusCodes.NotFound)
          }
        },
        timeout)

      try {
        val peer = new Socket
        try {
          peer.connect(binding.localAddress, timeout.toMillis.toInt)
          peer.setSoTimeout(timeout.toMillis.toInt)
          val authority = s"$host:${binding.localAddress.getPort}"
          val out = peer.getOutputStream
          val in = new BufferedInputStream(peer.getInputStream)

          def get(path: String): Unit = {
            out.write(s"GET $path HTTP/1.1\r\nHost: $authority\r\n\r\n".getBytes(US_ASCII))
            out.flush()
          }

          def readLine(): String = {
            val line = new StringBuilder
            var ch = in.read()
            while (ch >= 0 && ch != '\r') {
              line.append(ch.toChar)
              ch = in.read()
            }
            ch shouldBe '\r'.toInt
            in.read() shouldBe '\n'.toInt
            line.result()
          }

          def readResponseHeaders(): List[String] = {
            readLine() shouldBe "HTTP/1.1 200 OK"
            val fields = List.newBuilder[String]
            var line = readLine()
            while (line.nonEmpty) {
              fields += line
              line = readLine()
            }
            fields.result()
          }

          def fieldValues(fields: List[String], name: String): List[String] = {
            val prefix = name + ":"
            fields.collect {
              case field if field.regionMatches(true, 0, prefix, 0, prefix.length) =>
                field.drop(prefix.length).trim
            }
          }

          def signalsClose(fields: List[String]): Boolean =
            fieldValues(fields, "Connection").exists(_.split(',').exists(_.trim.equalsIgnoreCase("close")))

          get("/first")
          val first = readResponseHeaders()
          fieldValues(first, "Content-Length") shouldBe List("5")
          fieldValues(first, "Transfer-Encoding") shouldBe empty
          signalsClose(first) shouldBe false
          ByteString(in.readNBytes(5)) shouldBe ByteString("first")

          get("/last")
          val last = readResponseHeaders()
          fieldValues(last, "Content-Length") shouldBe List("10")
          fieldValues(last, "Transfer-Encoding") shouldBe empty
          signalsClose(last) shouldBe true
          ByteString(in.readNBytes(10)) shouldBe ByteString("final body")
          // Do not send another request or close the client write side before observing server EOF.
          in.read() shouldBe -1
        } finally peer.close()
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }

    "close TLS orderly after sending the final response" in assertAllStagesStopped {
      val timeout = 3.seconds.dilated
      val body = ByteString("secure final response")
      val defaults = ServerSettings(system).withEnableHttp2(false)
      val settings = defaults.withTimeouts(defaults.timeouts.withIdleTimeout(Duration.Inf))
      val binding = Await.result(
        Http().newServerAt("127.0.0.1", 0)
          .withSettings(settings)
          .enableHttps(ExampleHttpContexts.exampleServerContext)
          .bindSync(_ =>
            HttpResponse(
              headers = List(Connection("close")),
              entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, body))),
        timeout)

      try {
        val certHost = "pekko.example.org"
        val port = binding.localAddress.getPort
        val clientTls = TLS(
          () => ExampleHttpContexts.exampleClientContext.engineCreator(Some((certHost, port))),
          TLSClosing.eagerClose)
        val request = ByteString(s"GET /close HTTP/1.1\r\nHost: $certHost:$port\r\n\r\n")
        val peer = Source.single[SslTlsOutbound](SendBytes(request))
          // Only the server initiates the close; keep the client plaintext input open.
          .concat(Source.maybe[SslTlsOutbound])
          .via(clientTls.join(Tcp(system).outgoingConnection(binding.localAddress)))
          .runWith(TestSink[SslTlsInbound]())

        try peer.within(timeout) {
            val _ = peer.request(Long.MaxValue)

            def nextTlsData(): Option[ByteString] = peer.expectNextOrComplete() match {
              case Right(SessionBytes(_, data)) => Some(data)
              case Right(SessionTruncated)      => fail("The server closed TCP without a TLS close notification")
              case Left(_)                      => None
            }

            val headerEnd = ByteString("\r\n\r\n")
            val responseEnd = headerEnd ++ body
            var response = ByteString.empty
            while (!response.endsWith(responseEnd))
              response ++= nextTlsData().getOrElse(fail("TLS closed before the complete response was received"))

            response.utf8String should startWith("HTTP/1.1 200 OK\r\n")
            response.drop(response.indexOfSlice(headerEnd) + headerEnd.size) shouldBe body
            nextTlsData() shouldBe None
          }
        finally {
          val _ = peer.cancel()
        }
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }
  }
}
