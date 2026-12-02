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

import java.net.InetSocketAddress
import java.util.Optional
import java.util.concurrent.ConcurrentLinkedQueue

import scala.concurrent.Future
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.jdk.FutureConverters._
import scala.util.{ Failure, Success }

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.ActorSystem
import pekko.event.{ BusLogging, DefaultLoggingFilter, Logging, LoggingAdapter }
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.javadsl.{ Http => JHttp }
import pekko.http.javadsl.model.{ HttpRequest => JHttpRequest, StatusCode => JStatusCode }
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ HttpMethods, HttpProtocols, HttpRequest, HttpResponse, StatusCodes }
import pekko.japi.Pair
import pekko.stream.javadsl.{ Sink => JSink, Source => JSource }
import pekko.stream.scaladsl.{ BidiFlow, Flow, Sink, Source, Tcp }
import pekko.testkit.TestProbe

import org.scalatest.concurrent.ScalaFutures

import Http2ClientResultTelemetry.{ RequestMetadata, ResponseMetadata }

class Http2ClientResultTelemetrySpec extends PekkoSpecWithMaterializer(
      "pekko.http.http2-telemetry-class = org.apache.pekko.http.impl.engine.http2.ResultRecordingTelemetry")
    with ScalaFutures {
  "HTTP/2 result telemetry" should {
    "observe a real direct Scala result without changing it" in {
      withServer { binding =>
        val provider = Http2(system).telemetry.asInstanceOf[ResultRecordingTelemetry]
        val client = Http().connectionTo("127.0.0.1").toPort(binding.localAddress.getPort)
        val context = new Object

        val (status, body, foundContext) = Source.single(HttpRequest(uri = "/direct") -> context)
          .via(client.http2WithPriorKnowledgeAndResult[AnyRef]())
          .mapAsync(1) {
            case (result, original) =>
              val response = result.get
              response.entity.toStrict(3.seconds).map(strict =>
                (response.status, strict.data.utf8String, original))(system.dispatcher)
          }
          .runWith(Sink.head).futureValue

        (foundContext should be).theSameInstanceAs(context)
        status shouldBe StatusCodes.TooManyRequests
        body shouldBe "slow down"
        assertObservation(provider, binding, "/direct")
      }
    }

    "observe a real managed Java result without changing it" in {
      withServer { binding =>
        val provider = Http2(system).telemetry.asInstanceOf[ResultRecordingTelemetry]
        val client = JHttp.get(system).connectionTo("127.0.0.1").toPort(binding.localAddress.getPort)
        val context: AnyRef = new Object

        val (status, body, foundContext) = JSource.single(Pair.create(JHttpRequest.GET("/managed"), context))
          .via(client.managedPersistentHttp2WithPriorKnowledgeAndResult[AnyRef]())
          .mapAsync[(JStatusCode, String, AnyRef)](1,
            result => {
              val response = result.first.getResponse
              response.entity().toStrict(3000, materializer).thenApply(strict =>
                (response.status(), strict.getData.utf8String, result.second))
            })
          .runWith(JSink.head[(JStatusCode, String, AnyRef)](), materializer).asScala.futureValue

        (foundContext should be).theSameInstanceAs(context)
        status shouldBe StatusCodes.TooManyRequests
        body shouldBe "slow down"
        assertObservation(provider, binding, "/managed")
      }
    }

    "isolate provider and diagnostic exceptions from successful correlated results" in {
      val probe = TestProbe()
      val response = HttpResponse(StatusCodes.OK, protocol = HttpProtocols.`HTTP/2.0`, entity = "ordinary result")
      val localResult = Flow[HttpRequest].map[Http2Blueprint.ClientResult] { request =>
        Right(response.withAttributes(request.attributes))
      }

      def check(failOnRequest: Boolean, log: LoggingAdapter): Throwable = {
        val cause = new IllegalStateException("ordinary provider exception")
        val observer = new Http2ClientResultTelemetry {
          override def onRequest(request: RequestMetadata): Optional[AnyRef] =
            if (failOnRequest) throw cause else Optional.of[AnyRef]("ordinary token")
          override def onResponse(token: Optional[AnyRef], response: ResponseMetadata): Unit =
            if (!failOnRequest) throw cause
          override def onFailure(token: Optional[AnyRef], failure: Throwable): Unit = ()
        }

        val flow = OutgoingConnectionBuilderImpl.observeResult[AnyRef, NotUsed](
          localResult, observer, InetSocketAddress.createUnresolved("example.org", 80), false, log)
        val context = new Object
        val (result, emittedContext) = Source.single(HttpRequest(uri = "/ordinary") -> context)
          .via(flow).runWith(Sink.head).futureValue

        (emittedContext should be).theSameInstanceAs(context)
        result.map(_.status) shouldBe Success(StatusCodes.OK)
        result.map(_.protocol) shouldBe Success(HttpProtocols.`HTTP/2.0`)
        result.map(_.entity) shouldBe Success(response.entity)
        cause
      }

      def checkEvent(failOnRequest: Boolean, phase: String): Unit = {
        val cause = check(failOnRequest, system.log)
        val _ = probe.fishForMessage(3.seconds) {
          case error: Logging.Error =>
            (error.cause eq cause) && error.message == s"HTTP/2 client result telemetry failed while observing $phase"
          case _ => false
        }
      }

      val _ = system.eventStream.subscribe(probe.ref, classOf[Logging.Error])
      try {
        checkEvent(failOnRequest = true, phase = "a request")
        checkEvent(failOnRequest = false, phase = "a result")
      } finally system.eventStream.unsubscribe(probe.ref)

      val attempted = new ConcurrentLinkedQueue[Throwable]
      val throwingLog = new BusLogging(system.eventStream, "http2-result-telemetry-test", getClass,
        new DefaultLoggingFilter(() => Logging.ErrorLevel)) {
        override protected def notifyError(cause: Throwable, message: String): Unit = {
          val _ = attempted.add(cause)
          throw new IllegalStateException("ordinary log adapter exception")
        }
      }
      val requestCause = check(failOnRequest = true, log = throwingLog)
      val resultCause = check(failOnRequest = false, log = throwingLog)
      attempted.asScala.toList shouldBe List(requestCause, resultCause)
    }

    "pass through correlated component failures when a hook throws or the token is absent" in {
      val cause = new IllegalStateException("ordinary local failure")
      val responses = new ConcurrentLinkedQueue[(Optional[AnyRef], ResponseMetadata)]
      val failures = new ConcurrentLinkedQueue[(Optional[AnyRef], Throwable)]
      val observer = new Http2ClientResultTelemetry {
        override def onRequest(request: Http2ClientResultTelemetry.RequestMetadata): Optional[AnyRef] =
          request.getUri.toString match {
            case "/no-token"                  => Optional.empty[AnyRef]()
            case "/throwing-request-observer" => throw new IllegalStateException("ordinary request observer failure")
            case path                         => Optional.of[AnyRef](path)
          }
        override def onResponse(token: Optional[AnyRef], response: ResponseMetadata): Unit = {
          val _ = responses.add(token -> response)
        }
        override def onFailure(token: Optional[AnyRef], failure: Throwable): Unit = {
          val _ = failures.add(token -> failure)
          throw new IllegalStateException("ordinary observer failure")
        }
      }
      val localResult = Flow[HttpRequest].map[Http2Blueprint.ClientResult] { request =>
        Left(Http2Blueprint.ClientFailure(cause, request.attributes))
      }
      val flow = OutgoingConnectionBuilderImpl.observeResult[AnyRef, NotUsed](
        localResult,
        observer,
        InetSocketAddress.createUnresolved("example.org", 80),
        false,
        system.log)
      val context: AnyRef = new Object
      val paths = List("/component", "/no-token", "/throwing-request-observer")
      val results = Source(paths.map(path => HttpRequest(uri = path) -> context))
        .via(flow).runWith(Sink.seq).futureValue

      results.size shouldBe 3
      results.foreach {
        case (result, foundContext) =>
          (foundContext should be).theSameInstanceAs(context)
          result shouldBe Failure(cause)
      }
      val observedFailures = failures.asScala.toList
      observedFailures.map(_._1) shouldBe List(Optional.of[AnyRef]("/component"), Optional.empty[AnyRef]())
      observedFailures.foreach(_._2 should be theSameInstanceAs cause)
      responses.isEmpty shouldBe true
    }
  }

  private def withServer(check: Http.ServerBinding => Unit): Unit = {
    val binding = Http().newServerAt("127.0.0.1", 0).bind { _ =>
      Future.successful(HttpResponse(status = StatusCodes.TooManyRequests, entity = "slow down"))
    }.futureValue
    try check(binding)
    finally binding.terminate(3.seconds).futureValue
  }

  private def assertObservation(provider: ResultRecordingTelemetry, binding: Http.ServerBinding, path: String): Unit = {
    val request = provider.requests.remove()
    request.getMethod shouldBe HttpMethods.GET
    request.getUri.toString shouldBe path
    request.getTarget.getHostString shouldBe "127.0.0.1"
    request.getTarget.getPort shouldBe binding.localAddress.getPort
    request.isSecure shouldBe false

    val (token, response) = provider.responses.remove()
    token.get shouldBe path
    response.getStatus shouldBe StatusCodes.TooManyRequests
    response.getProtocol shouldBe HttpProtocols.`HTTP/2.0`
    provider.requests.isEmpty shouldBe true
    provider.responses.isEmpty shouldBe true
    provider.failures.isEmpty shouldBe true
  }
}

// Loaded by the real telemetry extension, once per actor system.
class ResultRecordingTelemetry(system: ActorSystem) extends TelemetrySpi with Http2ClientResultTelemetry {
  val requests = new ConcurrentLinkedQueue[RequestMetadata]
  val responses = new ConcurrentLinkedQueue[(Optional[AnyRef], ResponseMetadata)]
  val failures = new ConcurrentLinkedQueue[Throwable]

  override def onRequest(request: RequestMetadata): Optional[AnyRef] = {
    requests.add(request)
    Optional.of[AnyRef](request.getUri.toString)
  }

  override def onResponse(token: Optional[AnyRef], response: ResponseMetadata): Unit = {
    responses.add(token -> response)
    ()
  }

  override def onFailure(token: Optional[AnyRef], cause: Throwable): Unit = {
    failures.add(cause)
    ()
  }

  override def client: BidiFlow[HttpRequest, HttpRequest, HttpResponse, HttpResponse, NotUsed] =
    throw new AssertionError("the legacy client telemetry flow must not be used for results")

  override def serverBinding: Flow[Tcp.IncomingConnection, Tcp.IncomingConnection, NotUsed] =
    NoOpTelemetry.serverBinding
  override def serverConnection: BidiFlow[HttpResponse, HttpResponse, HttpRequest, HttpRequest, NotUsed] =
    NoOpTelemetry.serverConnection
}
