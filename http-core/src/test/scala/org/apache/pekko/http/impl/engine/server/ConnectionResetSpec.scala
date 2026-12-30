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

import java.net.Socket
import java.nio.charset.StandardCharsets.ISO_8859_1

import scala.concurrent.duration._
import scala.concurrent.{ Await, Future }

import org.apache.pekko
import pekko.http.impl.util.{ ExampleHttpContexts, PekkoSpecWithMaterializer }
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.AttributeKeys.webSocketUpgrade
import pekko.http.scaladsl.model.ws.TextMessage
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpRequest, HttpResponse }
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.StreamTcpException
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.testkit.TestDuration
import pekko.util.ByteString

/** What the stream that a server sends is cancelled with when the client resets the TCP connection */
class ConnectionResetSpec extends PekkoSpecWithMaterializer {
  private val timeout = 5.seconds.dilated
  private val http1Request = "GET / HTTP/1.1\r\nHost: example.com\r\n\r\n"
  // the preface, an empty SETTINGS frame and a HEADERS frame for `GET /` with END_STREAM and END_HEADERS
  private val http2Preface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n" +
    "\u0000\u0000\u0000\u0004\u0000\u0000\u0000\u0000\u0000"
  private val http2Request = http2Preface +
    "\u0000\u0000\u0010\u0001\u0005\u0000\u0000\u0000\u0001" + "\u0082\u0086\u0084\u0041\u000bexample.com"

  for (delay <- Seq(ServerSettings(system).streamCancellationDelay, Duration.Zero))
    s"A server with a stream-cancellation-delay of ${delay.toMillis} ms" should {
      def test(request: String, http2: Boolean = true, tls: Boolean = false): Unit =
        expectResetReported(delay, http2, tls, request)(data =>
          _ =>
            HttpResponse(entity =
              HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, data.map(ByteString(_)))))

      "report a reset to the entity of an HTTP/1.1 response" in test(http1Request, http2 = false)
      "report a reset to the entity of an HTTP/1.1 response with HTTP/2 enabled" in test(http1Request)
      // Without a delay the TLS stage of Pekko Streams cancels its input before it passes the failure on.
      if (delay > Duration.Zero) {
        "report a reset to the entity of an HTTP/1.1 response over TLS" in
        test(http1Request, http2 = false, tls = true)
        "report a reset to the entity of an HTTP/1.1 response over TLS with HTTP/2 enabled" in
        test(http1Request, tls = true)
      }
      "report a reset to the entity of the last HTTP/1.1 response" in
      test("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n", http2 = false)
      "report a reset to the entity of an HTTP/2 response" in test(http2Request)
      "report a reset to the entity of an HTTP/2 response after an upgrade" in
      test("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: Upgrade, HTTP2-Settings\r\nUpgrade: h2c\r\n" +
        "HTTP2-Settings: \r\n\r\n" + http2Preface)
      "report a reset to the messages of a WebSocket" in
      expectResetReported(delay, http2 = false, tls = false,
        "GET / HTTP/1.1\r\nHost: example.com\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
        "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")(data =>
        _.attribute(webSocketUpgrade).get.handleMessagesWithSinkSource(Sink.ignore, data.map(TextMessage(_))))
    }

  private def expectResetReported(delay: FiniteDuration, http2: Boolean, tls: Boolean, request: String)(
      respond: Source[String, ?] => HttpRequest => HttpResponse): Unit =
    assertAllStagesStopped {
      val data = TestPublisher.probe[String]()
      val settings = ServerSettings(system).withEnableHttp2(http2).withStreamCancellationDelay(delay)
      val builder = Http().newServerAt("127.0.0.1", 0).withSettings(settings)
      val binding = Await.result(
        (if (tls) builder.enableHttps(ExampleHttpContexts.exampleServerContext) else builder)
          .bind(respond(Source.fromPublisher(data)).andThen(Future.successful)),
        timeout)
      val tcp = new Socket
      try {
        tcp.connect(binding.localAddress, timeout.toMillis.toInt)
        tcp.setSoTimeout(timeout.toMillis.toInt)
        val peer =
          if (tls)
            ExampleHttpContexts.exampleClientSSLContext.getSocketFactory
              .createSocket(tcp, "example.org", binding.localAddress.getPort, false)
          else tcp

        peer.getOutputStream.write(request.getBytes(ISO_8859_1))
        peer.getOutputStream.flush()
        data.sendNext("abc")
        val received = new StringBuilder
        while (received.indexOf("abc") < 0) {
          val byte = peer.getInputStream.read()
          if (byte < 0) fail(s"The connection was closed after [$received]")
          received.append(byte.toChar)
        }

        tcp.setSoLinger(true, 0) // `close` sends a RST
        tcp.close()
        data.expectCancellationWithCause[StreamTcpException]()
      } finally {
        tcp.close()
        Await.result(binding.terminate(1.second), timeout)
      }
    }
}
