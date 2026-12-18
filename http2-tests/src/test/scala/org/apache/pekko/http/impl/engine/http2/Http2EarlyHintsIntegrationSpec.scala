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

import scala.concurrent.{ Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util.{ ExampleHttpContexts, PekkoSpecWithMaterializer }
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{
  EarlyHints,
  EarlyHintsObserver,
  EarlyHintsSender,
  HttpMethods,
  HttpProtocols,
  HttpRequest,
  HttpResponse,
  StatusCodes
}
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.scaladsl.{ Keep, Sink, Source }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.scaladsl.StreamTestKit
import pekko.util.ByteString

import org.scalatest.concurrent.ScalaFutures

class Http2EarlyHintsIntegrationSpec extends PekkoSpecWithMaterializer("") with ScalaFutures {
  "HTTP/2 Early Hints" should {
    "notify a managed client over TLS before the same request's final response" in
    StreamTestKit.assertAllStagesStopped {
      import system.dispatcher

      val http = Http()
      val receivedRequest = Promise[HttpRequest]()
      val releaseFinal = Promise[HttpResponse]()
      val finalResponse = HttpResponse(
        headers = List(RawHeader("Link", "</final.css>; rel=preload")),
        entity = "final response body")
      val binding = http.newServerAt("127.0.0.1", 0)
        .enableHttps(ExampleHttpContexts.exampleServerContext)
        .adaptSettings(_.withEnableHttp2(true).mapHttp2Settings(_.withEarlyHintsEnabled(true)))
        .bind { request =>
          val _ = receivedRequest.trySuccess(request)
          EarlyHintsSender.from(request) match {
            case Some(sender) =>
              sender.send(List(RawHeader("Link", "</hint.css>; rel=preload; as=style")))
                .flatMap(_ => releaseFinal.future)
            case None =>
              Future.failed(new IllegalStateException("Expected an Early Hints sender on the opted-in binding"))
          }
        }
        .futureValue(timeout(5.seconds))

      val hints = TestSubscriber.probe[EarlyHints]()
      val requests = TestPublisher.probe[HttpRequest]()
      val responses = TestSubscriber.probe[HttpResponse]()
      try {
        val observer = EarlyHintsObserver.source(2).toMat(Sink.fromSubscriber(hints))(Keep.left).run()
        val settings = ClientConnectionSettings(system)
          .withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress))
        val _ = Source.fromPublisher(requests)
          .via(http.connectionTo("pekko.example.org")
            .toPort(binding.localAddress.getPort)
            .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)
            .withClientConnectionSettings(settings)
            .managedPersistentHttp2())
          .runWith(Sink.fromSubscriber(responses))

        hints.request(2)
        responses.request(2)
        requests.sendNext(HttpRequest(uri = "/article").addAttribute(EarlyHintsObserver.attributeKey, observer))

        val actualRequest = receivedRequest.future.futureValue(timeout(5.seconds))
        actualRequest.method shouldBe HttpMethods.GET
        actualRequest.protocol shouldBe HttpProtocols.`HTTP/2.0`
        actualRequest.uri.path.toString shouldBe "/article"

        // Only actual peer observation releases the final response, not the sender's output-handoff receipt.
        hints.expectNext().headers.map(header => header.lowercaseName -> header.value) shouldBe
        Seq("link" -> "</hint.css>; rel=preload; as=style")
        releaseFinal.success(finalResponse)

        val response = responses.expectNext()
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.status shouldBe StatusCodes.OK
        response.headers.filter(_.is("link")).map(_.value) shouldBe Seq("</final.css>; rel=preload")
        response.attribute(EarlyHintsObserver.attributeKey) shouldBe None
        response.entity.toStrict(5.seconds).futureValue(timeout(5.seconds)).data shouldBe
        ByteString("final response body")
        hints.expectComplete()
        requests.sendComplete()
        responses.expectComplete()
      } finally {
        val _ = releaseFinal.trySuccess(finalResponse)
        try {
          responses.cancel()
          hints.cancel()
        } finally binding.terminate(1.second).futureValue(timeout(5.seconds))
      }
    }
  }
}
