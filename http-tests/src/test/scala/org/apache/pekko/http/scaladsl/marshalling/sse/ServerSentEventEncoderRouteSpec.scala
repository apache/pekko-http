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

package org.apache.pekko.http.scaladsl.marshalling.sse

import scala.concurrent.Await
import scala.concurrent.duration.DurationInt

import org.apache.pekko
import pekko.http.scaladsl.model.HttpEntity
import pekko.http.scaladsl.model.MediaTypes.`text/event-stream`
import pekko.http.scaladsl.model.sse.{ ServerSentEvent, ServerSentEventEncoder }
import pekko.http.scaladsl.server.Directives._
import pekko.http.scaladsl.testkit.{ RouteTest, RouteTestTimeout }
import pekko.http.scaladsl.testkit.TestFrameworkInterface.Scalatest
import pekko.http.scaladsl.unmarshalling.sse.EventStreamParser
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.testkit.TestKitExtension
import pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class ServerSentEventEncoderRouteSpec extends AnyWordSpec with Matchers with RouteTest with Scalatest {
  "A stream of encoded SSE records" should {
    "send comment keepalives without delivering empty messages" in {
      val comment = ServerSentEventEncoder.encodeComment(" proxy\r\n缓存")
      val keepalive = ServerSentEventEncoder.encodeComment("")
      val event = ServerSentEventEncoder.encode(
        ServerSentEvent("café\n报价", Some("update"), Some("order-42"), Some(25)), " behind proxy\rcached")
      val ordinary = ServerSentEvent("ready", "status", "final").encode
      val emptyCommentEvent =
        ServerSentEventEncoder.encode(ServerSentEvent("ready", "status", "final"), "")
      emptyCommentEvent shouldBe ByteString(":\n") ++ ordinary
      val legacy = ServerSentEvent.heartbeat.encode
      val route = complete(HttpEntity(`text/event-stream`, Source(List(comment, keepalive, event, ordinary, legacy))))
      implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(TestKitExtension(system).DefaultTimeout.duration)
      Get() ~!> route ~> check {
        mediaType shouldBe `text/event-stream`
        val body = Await.result(responseEntity.dataBytes.runFold(ByteString.empty)(_ ++ _), 5.seconds)
        body shouldBe ByteString(
          ": proxy\n:缓存\n\n:\n\n: behind proxy\n:cached\n" +
          "data:café\ndata:报价\nevent:update\nid:order-42\nretry:25\n\n" +
          "data:ready\nevent:status\nid:final\n\ndata:\n\n")
        val decoded = Source(body.iterator.map(b => ByteString(b)).toList)
          .via(EventStreamParser(8192, 8192, emitEmptyEvents = true)).runWith(Sink.seq)
        Await.result(decoded, 5.seconds) shouldBe Vector(
          ServerSentEvent("café\n报价", Some("update"), Some("order-42"), Some(25)),
          ServerSentEvent("ready", "status", "final"),
          ServerSentEvent(""))
      }
    }
  }
}
