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

package org.apache.pekko.http.impl.engine.ws

import java.net.URI
import java.net.http.{ HttpClient => JdkHttpClient, WebSocket => JdkWebSocket }
import java.nio.ByteBuffer
import java.util.concurrent.{ CompletableFuture, CompletionStage }

import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.jdk.FutureConverters._

import org.apache.pekko
import pekko.http.impl.util.{ AddFutureAwaitResult, PekkoSpecWithMaterializer }
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.AttributeKeys.webSocketUpgrade
import pekko.http.scaladsl.model.ws.{ Message, TextMessage }
import pekko.stream.scaladsl.{ Flow, Sink, Source }
import pekko.stream.testkit.Utils
import pekko.testkit._
import pekko.util.ByteString

class WebSocketPongDuringStreamSpec extends PekkoSpecWithMaterializer(
      "pekko.http.server.websocket.compression.enabled = off") {
  "A WebSocket server" must {
    "reply to a Ping before an application text stream can finish over TCP" in Utils.assertAllStagesStopped {
      val timeout = 5.seconds.dilated
      val prefix = "hello "
      val suffix = "world"
      val ping = ByteString(0x31, 0x00, 0x7F)
      val tail = Promise[String]()
      val streamedText = TextMessage(Source.single(prefix).concat(Source.future(tail.future)))
      val messages = Source.single[Message](streamedText).concat(Source.maybe[Message])
      val binding = Http().newServerAt("127.0.0.1", 0).bindSync { request =>
        request.attribute(webSocketUpgrade).get.handleMessages(Flow.fromSinkAndSourceCoupled(Sink.ignore, messages),
          None)
      }.awaitResult(timeout)

      try {
        val firstText = Promise[(String, Boolean)]()
        val fullText = Promise[String]()
        val pong = Promise[ByteString]()
        val received = CompletableFuture.completedFuture[Void](null)
        val listener = new JdkWebSocket.Listener {
          private val text = new java.lang.StringBuilder

          override def onOpen(peer: JdkWebSocket): Unit = peer.request(1)

          override def onText(peer: JdkWebSocket, data: CharSequence, last: Boolean): CompletionStage[Void] = {
            val _ = text.append(data)
            if (last || text.length() >= prefix.length) {
              val _ = firstText.trySuccess(text.toString -> last)
            }
            if (last) {
              val _ = fullText.trySuccess(text.toString)
            }
            peer.request(1)
            received
          }

          override def onPong(peer: JdkWebSocket, data: ByteBuffer): CompletionStage[Void] = {
            val _ = pong.trySuccess(ByteString.fromByteBuffer(data))
            peer.request(1)
            received
          }

          override def onError(peer: JdkWebSocket, error: Throwable): Unit = {
            val _ = firstText.tryFailure(error)
            val _ = fullText.tryFailure(error)
            val _ = pong.tryFailure(error)
          }
        }

        val uri = URI.create(s"ws://127.0.0.1:${binding.localAddress.getPort}/")
        val peer = JdkHttpClient.newBuilder().version(JdkHttpClient.Version.HTTP_1_1).build().newWebSocketBuilder()
          .connectTimeout(java.time.Duration.ofNanos(timeout.toNanos))
          .buildAsync(uri, listener).asScala.awaitResult(timeout)
        try {
          firstText.future.awaitResult(timeout) shouldBe (prefix -> false)
          val _ = peer.sendPing(ping.asByteBuffer).asScala.awaitResult(timeout)
          pong.future.awaitResult(timeout) shouldBe ping

          // The data continuation cannot reach the server renderer before the peer has observed the Pong.
          val _ = tail.success(suffix)
          fullText.future.awaitResult(timeout) shouldBe "hello world"
        } finally peer.abort()
      } finally {
        val _ = tail.trySuccess(suffix)
        val _ = binding.terminate(1.second.dilated).awaitResult(timeout)
      }
    }
  }
}
