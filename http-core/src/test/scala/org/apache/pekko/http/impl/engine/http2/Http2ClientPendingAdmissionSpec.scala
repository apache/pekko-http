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

import java.util.concurrent.{ LinkedBlockingQueue, ThreadFactory, TimeUnit }
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }

import scala.concurrent.{ Await, ExecutionContext, Future, Promise }
import scala.concurrent.duration._

import com.typesafe.config.Config

import org.apache.pekko
import pekko.Done
import pekko.actor.Cancellable
import pekko.event.{ Logging, LoggingAdapter }
import pekko.http.impl.engine.http2.FrameEvent.{
  DataFrame,
  GoAwayFrame,
  ParsedHeadersFrame,
  PingFrame,
  Setting,
  SettingsAckFrame,
  SettingsFrame
}
import pekko.http.impl.engine.http2.Http2ClientPendingAdmissionSpec.CompletionRegistrationScheduler
import pekko.http.impl.engine.http2.Http2Protocol.SettingIdentifier
import pekko.http.impl.engine.http2.client.ResponseParsing
import pekko.http.impl.engine.parsing.HttpHeaderParser
import pekko.http.impl.engine.rendering.DateHeaderRendering
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpMethods, HttpRequest, HttpResponse, StatusCodes, Uri }
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ServerSettings }
import pekko.stream.{ AbruptTerminationException, Attributes, Materializer, Outlet, SourceShape }
import pekko.stream.scaladsl.{ Flow, Keep, Source }
import pekko.stream.stage.{ GraphStage, GraphStageLogic, GraphStageWithMaterializedValue, OutHandler }
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.testkit.{ ExplicitlyTriggeredScheduler, TestProbe }
import pekko.util.ByteString

object Http2ClientPendingAdmissionSpec {
  final class CompletionRegistrationScheduler(config: Config, log: LoggingAdapter, threadFactory: ThreadFactory)
      extends ExplicitlyTriggeredScheduler(config, log, threadFactory) {
    private val observer = new AtomicReference[Option[(FiniteDuration, Promise[Unit])]](None)

    def observingRegistration(marker: FiniteDuration)(use: Future[Unit] => Unit): Unit = {
      val registered = Promise[Unit]()
      val watch = Some((marker, registered))
      require(observer.compareAndSet(None, watch), "a timer registration is already being observed")
      try use(registered.future)
      finally {
        val _ = observer.compareAndSet(watch, None)
      }
    }

    override def scheduleOnce(delay: FiniteDuration, runnable: Runnable)(
        implicit executor: ExecutionContext): Cancellable = {
      val watch = observer.get()
      val scheduled = super.scheduleOnce(delay, runnable)
      watch match {
        case Some((marker, registered)) if (marker eq delay) && observer.compareAndSet(watch, None) =>
          val _ = registered.trySuccess(())
        case _ => ()
      }
      scheduled
    }
  }
}

class Http2ClientPendingAdmissionSpec extends PekkoSpecWithMaterializer(
      s"""
      pekko.actor.provider = local
      pekko.daemonic = on
      pekko.scheduler.implementation = "${classOf[CompletionRegistrationScheduler].getName}"
      # Use direct termination because this suite intentionally never advances scheduler time.
      pekko.coordinated-shutdown.run-by-actor-system-terminate = off
      pekko.coordinated-shutdown.run-by-jvm-shutdown-hook = off
      """) {

  private val waitLimit = 5.seconds

  "An HTTP/2 client" should {
    "resume a parked request after the first response body completes at a fixed peer limit" in assertAllStagesStopped {
      val completionMarker = new FiniteDuration(17L, TimeUnit.SECONDS)
      val settings = ClientConnectionSettings(system).mapHttp2Settings { h2 =>
        // Keep standard windows so the one-byte response does not emit window updates.
        h2.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize)
          .withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize)
          .withPingInterval(Duration.Zero)
          .withCompletionTimeout(completionMarker)
      }
      (settings.http2Settings.completionTimeout eq completionMarker) shouldBe true

      val parser = HttpHeaderParser(settings.parserSettings, system.log)
      val parseResponse = ResponseParsing.parseResponse(parser.createShallowCopy(), settings.parserSettings,
        Attributes.none)
      val demux = Http2Blueprint.clientDemux(settings.http2Settings, parser)
      val renderResponse = new ResponseRendering(ServerSettings(system), system.log, DateHeaderRendering())
      val peerTransport = Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(Keep.both)
      val ((app, (wire, peer)), responses) = Source.fromGraph(new DemandObservedRequests(settings, system.log))
        .viaMat(demux.joinMat(peerTransport)(Keep.right))(Keep.both)
        .map(parseResponse)
        .toMat(TestSink[HttpResponse]())(Keep.both)
        .run()

      try {
        wire.request(8)
        responses.request(2)
        wire.expectNext() shouldBe a[SettingsFrame]

        app.expectPull()
        awaitWitness(app.deliver(HttpRequest(uri = Uri("https://witness.invalid/first")), false))
        val firstId = expectRequest(wire.expectNext(), "/first")
        app.expectPull()

        // An existing request occupies the peer's first advertised slot. The limit never changes again.
        val cap = Vector(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1))
        peer.sendNext(SettingsFrame(cap))
        wire.expectNext() shouldBe SettingsAckFrame(cap)
        peer.sendNext(SettingsAckFrame(Nil))

        val firstBytes = ByteString("a")
        val first = renderResponse(
          HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, firstBytes))
            .addAttribute(Http2.streamId, firstId))
        first.initialHeaders.endStream shouldBe false
        peer.sendNext(first.initialHeaders)
        val firstResponse = responses.expectNext()
        firstResponse.status shouldBe StatusCodes.OK
        val firstBody = firstResponse.entity.dataBytes.runFold(ByteString.empty)(_ ++ _)

        // The demux arms this timer only after processing the preceding request from the same inlet.
        val scheduler = system.scheduler.asInstanceOf[CompletionRegistrationScheduler]
        scheduler.observingRegistration(completionMarker) { armed =>
          awaitWitness(app.deliver(HttpRequest(uri = Uri("https://witness.invalid/second")), true))
          awaitWitness(armed)
        }

        // The ACK shares the same FIFO control output as request headers; no timed absence assertion is needed.
        val marker = ByteString("capacity")
        peer.sendNext(PingFrame(ack = false, data = marker))
        wire.expectNext() shouldBe PingFrame(ack = true, data = marker)

        val terminalBytes = first.data match {
          case Left(bytes) => bytes
          case Right(_)    => fail("the modeled one-byte response must be strict")
        }
        terminalBytes shouldBe firstBytes
        peer.sendNext(DataFrame(firstId, endStream = true, payload = terminalBytes))
        awaitWitness(firstBody) shouldBe firstBytes

        val secondId = expectRequest(wire.expectNext(), "/second")
        (secondId > firstId) shouldBe true
        val second = renderResponse(HttpResponse(status = StatusCodes.NoContent).addAttribute(Http2.streamId, secondId))
        second.initialHeaders.endStream shouldBe true
        peer.sendNext(second.initialHeaders)
        val response = responses.expectNext()
        response.status shouldBe StatusCodes.NoContent
        response.entity.isKnownEmpty shouldBe true
        responses.expectComplete()
        wire.expectComplete()
      } finally {
        wire.cancel()
        responses.cancel()
      }
    }

    "release a parked request once while its accepted sibling completes during graceful retirement" in
    assertAllStagesStopped {
      val completionMarker = new FiniteDuration(17L, TimeUnit.SECONDS)
      val settings = ClientConnectionSettings(system).mapHttp2Settings { h2 =>
        h2.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize)
          .withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize)
          .withPingInterval(Duration.Zero)
          .withCompletionTimeout(completionMarker)
      }
      (settings.http2Settings.completionTimeout eq completionMarker) shouldBe true

      val parser = HttpHeaderParser(settings.parserSettings, system.log)
      val parseResponse = ResponseParsing.parseResponse(parser.createShallowCopy(), settings.parserSettings,
        Attributes.none)
      val demux = Http2Blueprint.clientDemux(settings.http2Settings, parser)
      val renderResponse = new ResponseRendering(ServerSettings(system), system.log, DateHeaderRendering())
      val peerTransport = Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(Keep.both)
      val ((app, (terminator, (wire, peer))), responses) =
        Source.fromGraph(new DemandObservedRequests(settings, system.log))
          .viaMat(demux.joinMat(peerTransport)(Keep.both))(Keep.both)
          .map(parseResponse)
          .toMat(TestSink[HttpResponse]())(Keep.both)
          .run()

      val upload = TestPublisher.probe[ByteString]()
      val bodyMaterializations = new AtomicInteger()
      val body = Source.fromPublisher(upload).mapMaterializedValue { materialized =>
        val _ = bodyMaterializations.incrementAndGet()
        materialized
      }
      val waiting = HttpRequest(method = HttpMethods.POST, uri = Uri("https://witness.invalid/waiting"),
        entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, body))

      try {
        wire.request(8)
        responses.request(1)
        wire.expectNext() shouldBe a[SettingsFrame]

        app.expectPull()
        awaitWitness(app.deliver(HttpRequest(uri = Uri("https://witness.invalid/first")), false))
        val acceptedId = expectRequest(wire.expectNext(), "/first")
        app.expectPull()

        val cap = Vector(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1))
        peer.sendNext(SettingsFrame(cap))
        wire.expectNext() shouldBe SettingsAckFrame(cap)
        peer.sendNext(SettingsAckFrame(Nil))

        val scheduler = system.scheduler.asInstanceOf[CompletionRegistrationScheduler]
        scheduler.observingRegistration(completionMarker) { armed =>
          awaitWitness(app.deliver(waiting, true))
          awaitWitness(armed)
        }
        bodyMaterializations.get shouldBe 0

        peer.sendNext(GoAwayFrame(acceptedId, Http2Protocol.ErrorCode.NO_ERROR, ByteString.empty))
        // Releasing the waiting body must not depend on finishing the already accepted request.
        upload.expectSubscription().expectCancellation()

        val response = renderResponse(HttpResponse(status = StatusCodes.NoContent)
          .addAttribute(Http2.streamId, acceptedId))
        peer.sendNext(response.initialHeaders)
        responses.expectNext().status shouldBe StatusCodes.NoContent
        responses.expectComplete()
        wire.expectNext() shouldBe GoAwayFrame(0, Http2Protocol.ErrorCode.NO_ERROR, ByteString.empty)
        wire.expectComplete()
        awaitWitness(terminator.terminate(1.second)(ExecutionContext.parasitic)) shouldBe Http.HttpConnectionTerminated
        bodyMaterializations.get shouldBe 1
      } finally {
        wire.cancel()
        responses.cancel()
      }
    }

    "retire a parked entity after its connection materializer has stopped" in {
      val completionMarker = new FiniteDuration(17L, TimeUnit.SECONDS)
      val settings = ClientConnectionSettings(system).mapHttp2Settings { h2 =>
        h2.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize)
          .withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize)
          .withPingInterval(Duration.Zero)
          .withCompletionTimeout(completionMarker)
      }
      (settings.http2Settings.completionTimeout eq completionMarker) shouldBe true

      val connectionMaterializer = Materializer(system)
      val diagnostics = TestProbe()
      val bodyMaterializations = new AtomicInteger()
      try {
        system.eventStream.subscribe(diagnostics.ref, classOf[Logging.Debug]) shouldBe true
        val parser = HttpHeaderParser(settings.parserSettings, system.log)
        val demux = Http2Blueprint.clientDemux(settings.http2Settings, parser)
        val peerTransport = Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(Keep.both)
        val ((app, (terminator, (wire, peer))), responses) =
          Source.fromGraph(new DemandObservedRequests(settings, system.log))
            .viaMat(demux.joinMat(peerTransport)(Keep.both))(Keep.both)
            .toMat(TestSink[Http2SubStream]())(Keep.both)
            .run()(connectionMaterializer)

        wire.request(8)
        responses.request(1)
        wire.expectNext() shouldBe a[SettingsFrame]

        app.expectPull()
        awaitWitness(app.deliver(HttpRequest(uri = Uri("https://witness.invalid/first")), false))
        expectRequest(wire.expectNext(), "/first") shouldBe 1
        app.expectPull()

        val cap = Vector(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1))
        peer.sendNext(SettingsFrame(cap))
        wire.expectNext() shouldBe SettingsAckFrame(cap)
        peer.sendNext(SettingsAckFrame(Nil))

        val pending = HttpRequest(method = HttpMethods.POST, uri = Uri("https://witness.invalid/pending"),
          entity = trackedEmptyEntity(bodyMaterializations))
        pending.entity.isKnownEmpty shouldBe false
        val scheduler = system.scheduler.asInstanceOf[CompletionRegistrationScheduler]
        scheduler.observingRegistration(completionMarker) { armed =>
          awaitWitness(app.deliver(pending, true))
          awaitWitness(armed)
        }
        bodyMaterializations.get shouldBe 0

        // Leave the first stream open. Shut down only the demux's materializer, not the test harness.
        connectionMaterializer.shutdown()
        connectionMaterializer.isShutdown shouldBe true
        val message =
          "Could not cancel the pending HTTP/2 request entity during connection shutdown: IllegalStateException"
        val _ = diagnostics.fishForSpecificMessage(waitLimit) {
          case event: Logging.Debug if event.logClass == classOf[Http2ClientDemux] && event.message == message => event
        }
        wire.expectError() shouldBe a[AbruptTerminationException]
        responses.expectError() shouldBe a[AbruptTerminationException]
        val termination = terminator.terminate(1.second)(ExecutionContext.parasitic)
        awaitWitness(termination) shouldBe Http.HttpConnectionTerminated
        bodyMaterializations.get shouldBe 0
        materializer.isShutdown shouldBe false
      } finally {
        connectionMaterializer.shutdown()
        val _ = system.eventStream.unsubscribe(diagnostics.ref, classOf[Logging.Debug])
        system.stop(diagnostics.ref)
      }
    }
  }

  private def expectRequest(event: FrameEvent, path: String): Int = event match {
    case request: ParsedHeadersFrame =>
      request.endStream shouldBe true
      request.keyValuePairs should contain(":method" -> "GET")
      request.keyValuePairs should contain(":path" -> path)
      request.streamId
    case other => fail(s"expected request for $path, got $other")
  }

  private final class Driver(
      demand: LinkedBlockingQueue[Done],
      val deliver: (HttpRequest, Boolean) => Future[Done]) {
    def expectPull(): Unit =
      assert(demand.poll(waitLimit.length, waitLimit.unit) ne null, "the demux did not pull the request source")
  }

  // Fuse directly to the demux so these pull receipts cannot come from a publisher-boundary input buffer.
  private final class DemandObservedRequests(settings: ClientConnectionSettings, log: LoggingAdapter)
      extends GraphStageWithMaterializedValue[SourceShape[Http2SubStream], Driver] {
    private val out = Outlet[Http2SubStream]("PendingAdmission.requests")
    override val shape: SourceShape[Http2SubStream] = SourceShape(out)

    override def createLogicAndMaterializedValue(attributes: Attributes): (GraphStageLogic, Driver) = {
      val demand = new LinkedBlockingQueue[Done](2)
      final class Logic extends GraphStageLogic(shape) with OutHandler {
        private val render = new RequestRendering(settings, log)
        val deliver = getAsyncCallback[(HttpRequest, Boolean)] { case (request, finish) =>
          assert(isAvailable(out), "a request requires a downstream pull")
          push(out, render(request))
          if (finish) completeStage()
        }

        setHandler(out, this)

        override def onPull(): Unit =
          assert(demand.offer(Done), "unexpected surplus request demand")
      }

      val logic = new Logic
      (logic, new Driver(demand, (request, finish) => logic.deliver.invokeWithFeedback((request, finish))))
    }
  }

  private def trackedEmptyEntity(materializations: AtomicInteger): HttpEntity.Chunked = {
    val emptyBody = new GraphStage[SourceShape[ByteString]] {
      private val out = Outlet[ByteString]("PendingAdmission.emptyBody")
      override val shape: SourceShape[ByteString] = SourceShape(out)

      override def createLogic(attributes: Attributes): GraphStageLogic = {
        val _ = materializations.incrementAndGet()
        new GraphStageLogic(shape) with OutHandler {
          setHandler(out, this)
          override def onPull(): Unit = completeStage()
        }
      }
    }
    HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromGraph(emptyBody))
  }

  private def awaitWitness[A](future: Future[A]): A = Await.result(future, waitLimit)
}
