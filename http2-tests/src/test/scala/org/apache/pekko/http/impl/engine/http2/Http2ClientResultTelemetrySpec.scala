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
import java.util.concurrent.{ CancellationException, ConcurrentLinkedQueue, LinkedBlockingQueue, TimeUnit }

import scala.concurrent.{ Future, Promise }
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.jdk.FutureConverters._
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.ActorSystem
import pekko.event.{ BusLogging, DefaultLoggingFilter, Logging, LoggingAdapter }
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.javadsl.{ Http => JHttp }
import pekko.http.javadsl.model.{ HttpRequest => JHttpRequest, StatusCode => JStatusCode }
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{
  ContentTypes,
  HttpEntity,
  HttpMethods,
  HttpProtocols,
  HttpRequest,
  HttpResponse,
  StatusCodes
}
import pekko.http.scaladsl.model.headers
import pekko.http.scaladsl.model.http2.PeerClosedStreamException
import pekko.http.telemetry.Http2ClientResultTelemetry
import pekko.http.telemetry.Http2ClientResultTelemetry.{ RequestMetadata, ResponseMetadata }
import pekko.japi.Pair
import pekko.stream.javadsl.{ Sink => JSink, Source => JSource }
import pekko.stream.scaladsl.{ BidiFlow, Flow, Keep, Sink, Source, Tcp }
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.testkit.TestProbe
import pekko.util.ByteString

import org.scalatest.concurrent.ScalaFutures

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

    "report a real direct failure when the server application stops reading an upload" in {
      val provider = Http2(system).telemetry.asInstanceOf[ResultRecordingTelemetry]
      class WirePeer extends Http2FrameHpackSupport {
        val fromNet = TestPublisher.probe[ByteString]()
        val frameProbeDelegate = Http2FrameProbe()
        def sendBytes(bytes: ByteString): Unit = fromNet.sendNext(bytes)
      }
      val peer = new WirePeer
      val peerFlow = Flow.fromSinkAndSource(peer.sink, Source.fromPublisher(peer.fromNet))
      val binding = Tcp(system).bindAndHandle(peerFlow, "127.0.0.1", 0).futureValue(timeout(3.seconds))

      try {
        val client = Http().connectionTo("127.0.0.1").toPort(binding.localAddress.getPort)
        val requests = TestPublisher.probe[(HttpRequest, AnyRef)]()
        val results = TestSubscriber.probe[(Try[HttpResponse], AnyRef)]()
        Source.fromPublisher(requests).via(client.http2WithPriorKnowledgeAndResult[AnyRef]())
          .runWith(Sink.fromSubscriber(results))

        try {
          results.request(1)
          peer.expectBytes(Http2Protocol.ClientConnectionPreface)
          peer.expectSETTINGS()
          peer.sendFrame(FrameEvent.SettingsFrame(Nil))
          peer.sendFrame(FrameEvent.SettingsAckFrame(Nil))
          peer.expectSettingsAck()

          val context = new Object
          val upload = TestPublisher.probe[ByteString]()
          val chunk = ByteString("first upload chunk")
          val path = "/cancelled-upload"
          val entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))
          requests.sendNext(HttpRequest(method = HttpMethods.POST, uri = path, entity = entity) -> context)

          val reqHeaders = peer.decodeHeaders(peer.expectHeaderBlock(1, endStream = false)).toMap
          reqHeaders(":method") shouldBe "POST"
          reqHeaders(":path") shouldBe path

          upload.sendNext(chunk)
          peer.expectDATA(1, endStream = false, chunk)
          peer.sendRST_STREAM(1, Http2Protocol.ErrorCode.CANCEL)

          val (result, returnedContext) = results.expectNext()
          (returnedContext should be).theSameInstanceAs(context)
          val cause = result.failed.get match {
            case closed: PeerClosedStreamException => closed
            case other                             => fail(s"Expected a peer-closed upload, got ${other.getClass.getSimpleName}")
          }
          cause.numericErrorCode shouldBe 0x8 // CANCEL
          upload.expectCancellation()

          requests.sendComplete()
          results.request(1).expectComplete()
          val (observedRequest, originalToken) = provider.requests.remove()
          observedRequest.getUri.toString shouldBe path
          val (token, observedCause) = provider.failures.remove()
          token shouldBe path
          (token should be).theSameInstanceAs(originalToken)
          (observedCause should be).theSameInstanceAs(cause)
          provider.requests.isEmpty shouldBe true
          provider.responses.isEmpty shouldBe true
          provider.failures.isEmpty shouldBe true
        } finally {
          results.cancel()
          peer.fromNet.sendComplete()
          peer.plainDataProbe.cancel()
        }
      } finally binding.unbind().futureValue(timeout(3.seconds))
    }

    "isolate provider and diagnostic exceptions from successful correlated results" in {
      val probe = TestProbe()
      val response = HttpResponse(StatusCodes.OK, protocol = HttpProtocols.`HTTP/2.0`, entity = "ordinary result")
      val localResult = Flow[HttpRequest].map[Http2Blueprint.ClientResult] { request =>
        Right(response.withAttributes(request.attributes))
      }

      def check(failOnRequest: Boolean, log: LoggingAdapter): Throwable = {
        val cause = new IllegalStateException("ordinary provider exception")
        val observer = new Http2ClientResultTelemetry[String] {
          override def onRequest(request: RequestMetadata): String =
            if (failOnRequest) throw cause else "ordinary token"
          override def onResponse(token: String, response: ResponseMetadata): Unit =
            if (!failOnRequest) throw cause
          override def onFailure(token: String, failure: Throwable): Unit = ()
        }

        val flow = OutgoingConnectionBuilderImpl.observeResult[AnyRef, String, NotUsed](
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

    "release the token with onFailure when the downstream cancels before a result" in {
      val failureRelease = Promise[(String, Throwable)]()
      val observer = new Http2ClientResultTelemetry[String] {
        override def onRequest(request: RequestMetadata): String = "/cancelled"
        override def onResponse(token: String, response: ResponseMetadata): Unit = ()
        override def onFailure(token: String, failure: Throwable): Unit = {
          val _ = failureRelease.trySuccess(token -> failure)
        }
      }
      val neverResult =
        Flow.fromSinkAndSourceMat(Sink.ignore, Source.maybe[Http2Blueprint.ClientResult])(Keep.right)
      val flow =
        OutgoingConnectionBuilderImpl.observeResult[AnyRef, String, Promise[Option[Http2Blueprint.ClientResult]]](
          neverResult, observer, InetSocketAddress.createUnresolved("example.org", 80), false, system.log)
      val context = new Object
      val probe = Source.single(HttpRequest(uri = "/cancelled") -> context)
        .via(flow)
        .runWith(TestSink[(Try[HttpResponse], AnyRef)]())

      probe.request(1)
      probe.cancel()

      val (token, cause) = failureRelease.future.futureValue(timeout(3.seconds))
      token shouldBe "/cancelled"
      cause shouldBe a[CancellationException]
    }

    "release the token with onFailure when the upstream result flow fails" in {
      val failureRelease = Promise[(String, Throwable)]()
      val observer = new Http2ClientResultTelemetry[String] {
        override def onRequest(request: RequestMetadata): String = "/failed"
        override def onResponse(token: String, response: ResponseMetadata): Unit = ()
        override def onFailure(token: String, failure: Throwable): Unit = {
          val _ = failureRelease.trySuccess(token -> failure)
        }
      }
      val upstreamCause = new IllegalStateException("result flow failed")
      val failingResult = Flow[HttpRequest].map[Http2Blueprint.ClientResult](_ => throw upstreamCause)
      val flow = OutgoingConnectionBuilderImpl
        .observeResult[AnyRef, String, NotUsed](failingResult, observer,
          InetSocketAddress.createUnresolved("example.org", 80), false, system.log)
      val context = new Object
      val probe = Source.single(HttpRequest(uri = "/failed") -> context)
        .via(flow)
        .runWith(TestSink[(Try[HttpResponse], AnyRef)]())

      probe.request(1)
      (probe.expectError() should be).theSameInstanceAs(upstreamCause)
      val (token, cause) = failureRelease.future.futureValue(timeout(3.seconds))
      token shouldBe "/failed"
      (cause should be).theSameInstanceAs(upstreamCause)
    }

    "pass the cancellation causes of the observed flow on in both directions" in {
      val observer = new Http2ClientResultTelemetry[String] {
        override def onRequest(request: RequestMetadata): String = null
        override def onResponse(token: String, response: ResponseMetadata): Unit = ()
        override def onFailure(token: String, failure: Throwable): Unit = ()
      }
      def run() = {
        val connection = Flow.fromSinkAndSourceMat(
          TestSink[HttpRequest](), TestSource[Http2Blueprint.ClientResult]())(Keep.both)
        val observed = OutgoingConnectionBuilderImpl.observeResult[
          AnyRef, String, (TestSubscriber.Probe[HttpRequest], TestPublisher.Probe[Http2Blueprint.ClientResult])](
          connection, observer, InetSocketAddress.createUnresolved("example.org", 80), false, system.log)
        TestSource[(HttpRequest, AnyRef)]().viaMat(observed)(Keep.both)
          .toMat(TestSink[(Try[HttpResponse], AnyRef)]())(Keep.both).run()
      }
      val cause = new IllegalStateException("ordinary cancellation cause")

      val ((requests, (connectionIn, _)), _) = run()
      connectionIn.cancel(cause)
      requests.expectCancellationWithCause(cause)

      val ((_, (_, connectionOut)), results) = run()
      results.cancel(cause)
      connectionOut.expectCancellationWithCause(cause)
    }

    "leave the end of the request side to the observed flow when the result side ends" in {
      val cause = new IllegalStateException("ordinary result flow failure")
      type Results = TestSubscriber.Probe[(Try[HttpResponse], AnyRef)]
      type ConnectionOut = TestPublisher.Probe[Http2Blueprint.ClientResult]
      val ends = Seq[(String, (ConnectionOut, Results) => Unit, Throwable => Unit)](
        ("completion",
          (connectionOut, results) => {
            connectionOut.sendComplete()
            val _ = results.expectComplete()
          },
          _ shouldBe a[CancellationException]),
        ("failure",
          (connectionOut, results) => {
            connectionOut.sendError(cause)
            (results.expectError() should be).theSameInstanceAs(cause)
          },
          failure => (failure should be).theSameInstanceAs(cause)),
        ("cancellation",
          (connectionOut, results) => {
            results.cancel(cause)
            connectionOut.expectCancellationWithCause(cause)
          },
          failure => {
            failure shouldBe a[CancellationException]
            (failure.getCause should be).theSameInstanceAs(cause)
          }))

      ends.foreach {
        case (name, end, checkFailure) =>
          withClue(s"$name: ") {
            val released = new LinkedBlockingQueue[(String, Throwable)]
            val observer = new Http2ClientResultTelemetry[String] {
              override def onRequest(request: RequestMetadata): String = request.getUri.toString
              override def onResponse(token: String, response: ResponseMetadata): Unit = ()
              override def onFailure(token: String, failure: Throwable): Unit = {
                val _ = released.add(token -> failure)
              }
            }
            val connection = Flow.fromSinkAndSourceMat(
              TestSink[HttpRequest](), TestSource[Http2Blueprint.ClientResult]())(Keep.both)
            val observed = OutgoingConnectionBuilderImpl.observeResult[
              AnyRef, String, (TestSubscriber.Probe[HttpRequest], ConnectionOut)](
              connection, observer, InetSocketAddress.createUnresolved("example.org", 80), false, system.log)
            val ((requests, (connectionIn, connectionOut)), results) =
              TestSource[(HttpRequest, AnyRef)]().viaMat(observed)(Keep.both)
                .toMat(TestSink[(Try[HttpResponse], AnyRef)]())(Keep.both).run()

            results.request(1)
            connectionIn.request(2)
            requests.sendNext(HttpRequest(uri = "/first") -> new Object)
            connectionIn.expectNext().uri.toString shouldBe "/first"
            end(connectionOut, results)
            val (firstToken, firstFailure) = released.poll(3, TimeUnit.SECONDS)
            firstToken shouldBe "/first"
            checkFailure(firstFailure)

            // Without telemetry, the flow still takes a request here as well.
            requests.sendNext(HttpRequest(uri = "/late") -> new Object)
            connectionIn.expectNext().uri.toString shouldBe "/late"
            connectionIn.cancel()
            requests.expectCancellation()
            val (lateToken, lateFailure) = released.poll(3, TimeUnit.SECONDS)
            lateToken shouldBe "/late"
            lateFailure shouldBe a[CancellationException]
            released.isEmpty shouldBe true
          }
      }
    }

    "observe a successful result for a null token without losing request correlation" in {
      final class TestToken
      val typedToken = new TestToken
      val requests = new ConcurrentLinkedQueue[String]
      val responses = new ConcurrentLinkedQueue[(TestToken, ResponseMetadata)]
      val failures = new ConcurrentLinkedQueue[Throwable]
      val observer = new Http2ClientResultTelemetry[TestToken] {
        override def onRequest(request: RequestMetadata): TestToken = {
          val path = request.getUri.toString
          requests.add(path)
          path match {
            case "/typed-token" => typedToken
            case "/no-token"    => null
            case other          => fail(s"Unexpected request: $other")
          }
        }

        override def onResponse(token: TestToken, response: ResponseMetadata): Unit = {
          responses.add((token, response))
          ()
        }

        override def onFailure(token: TestToken, cause: Throwable): Unit = {
          failures.add(cause)
          ()
        }
      }

      // The test transport echoes request attributes and emits two modeled responses in reverse order.
      val localResult = Flow[HttpRequest].grouped(2).mapConcat[Http2Blueprint.ClientResult] { requests =>
        requests.reverse.map { request =>
          val status = request.uri.toString match {
            case "/typed-token" => StatusCodes.OK
            case "/no-token"    => StatusCodes.Accepted
            case other          => fail(s"Unexpected request: $other")
          }
          Right(HttpResponse(status = status, protocol = HttpProtocols.`HTTP/2.0`).withAttributes(request.attributes))
        }
      }

      val firstContext = new Object
      val secondContext = new Object
      val flow = OutgoingConnectionBuilderImpl.observeResult[AnyRef, TestToken, NotUsed](
        localResult, observer, InetSocketAddress.createUnresolved("example.com", 80), false, system.log)
      val inputs = List(
        HttpRequest(uri = "/typed-token") -> firstContext,
        HttpRequest(uri = "/no-token") -> secondContext)
      val results = Source(inputs)
        .via(flow)
        .runWith(Sink.seq)
        .futureValue

      results.map(_._1.get.status) shouldBe Seq(StatusCodes.Accepted, StatusCodes.OK)
      (results.head._2 should be).theSameInstanceAs(secondContext)
      (results(1)._2 should be).theSameInstanceAs(firstContext)
      requests.asScala.toList shouldBe List("/typed-token", "/no-token")
      val seen = responses.asScala.toList
      seen.map(_._2.getStatus) shouldBe List(StatusCodes.Accepted, StatusCodes.OK)
      seen.head._1 shouldBe null
      (seen(1)._1 should be).theSameInstanceAs(typedToken)
      failures.isEmpty shouldBe true
    }

    "pass through correlated component failures when a hook throws or the token is absent" in {
      val cause = new IllegalStateException("ordinary local failure")
      val responses = new ConcurrentLinkedQueue[(String, ResponseMetadata)]
      val failures = new ConcurrentLinkedQueue[(String, Throwable)]
      val observer = new Http2ClientResultTelemetry[String] {
        override def onRequest(request: RequestMetadata): String =
          request.getUri.toString match {
            case "/no-token"                  => null
            case "/throwing-request-observer" => throw new IllegalStateException("ordinary request observer failure")
            case path                         => path
          }
        override def onResponse(token: String, response: ResponseMetadata): Unit = {
          val _ = responses.add(token -> response)
        }
        override def onFailure(token: String, failure: Throwable): Unit = {
          val _ = failures.add(token -> failure)
          throw new IllegalStateException("ordinary observer failure")
        }
      }
      val localResult = Flow[HttpRequest].map[Http2Blueprint.ClientResult] { request =>
        Left(Http2Blueprint.ClientFailure(cause, request.attributes))
      }
      val flow = OutgoingConnectionBuilderImpl.observeResult[AnyRef, String, NotUsed](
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
      observedFailures.map(_._1) shouldBe List("/component", null)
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
    val (request, _) = provider.requests.remove()
    request.getMethod shouldBe HttpMethods.GET
    request.getUri.toString shouldBe path
    request.getTarget.getHostString shouldBe "127.0.0.1"
    request.getTarget.getPort shouldBe binding.localAddress.getPort
    request.isSecure shouldBe false

    val (token, response) = provider.responses.remove()
    token shouldBe path
    response.getStatus shouldBe StatusCodes.TooManyRequests
    response.getProtocol shouldBe HttpProtocols.`HTTP/2.0`
    provider.requests.isEmpty shouldBe true
    provider.responses.isEmpty shouldBe true
    provider.failures.isEmpty shouldBe true
  }
}

// Loaded by the real telemetry extension, once per actor system.
class ResultRecordingTelemetry(system: ActorSystem) extends TelemetrySpi with Http2ClientResultTelemetry[String] {
  val requests = new ConcurrentLinkedQueue[(RequestMetadata, String)]
  val responses = new ConcurrentLinkedQueue[(String, ResponseMetadata)]
  val failures = new ConcurrentLinkedQueue[(String, Throwable)]

  override def onRequest(request: RequestMetadata): String = {
    val token = request.getUri.toString
    val _ = requests.add(request -> token)
    token
  }

  override def onResponse(token: String, response: ResponseMetadata): Unit = {
    responses.add(token -> response)
    ()
  }

  override def onFailure(token: String, cause: Throwable): Unit = {
    val _ = failures.add(token -> cause)
  }

  override def client: BidiFlow[HttpRequest, HttpRequest, HttpResponse, HttpResponse, NotUsed] =
    throw new AssertionError("the legacy client telemetry flow must not be used for results")

  override def serverBinding: Flow[Tcp.IncomingConnection, Tcp.IncomingConnection, NotUsed] =
    NoOpTelemetry.serverBinding
  override def serverConnection: BidiFlow[HttpResponse, HttpResponse, HttpRequest, HttpRequest, NotUsed] =
    NoOpTelemetry.serverConnection
}
