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
import pekko.http.impl.engine.http2.Http2Protocol.{ ErrorCode, SettingIdentifier }
import pekko.http.impl.engine.http2.client.ResponseParsing
import pekko.http.impl.engine.parsing.HttpHeaderParser
import pekko.http.impl.engine.rendering.DateHeaderRendering
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpMethods, HttpRequest, HttpResponse, StatusCodes, Uri }
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ServerSettings }
import pekko.stream.{
  AbruptTerminationException,
  ActorAttributes,
  Attributes,
  Materializer,
  Outlet,
  QueueOfferResult,
  SourceShape
}
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source }
import pekko.stream.stage.{ GraphStage, GraphStageLogic, GraphStageWithMaterializedValue, OutHandler }
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.testkit.{ CallingThreadDispatcher, EventFilter, ExplicitlyTriggeredScheduler, TestProbe }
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
      # Use direct termination: the scheduler only advances when a test explicitly moves the clock.
      pekko.coordinated-shutdown.run-by-actor-system-terminate = off
      pekko.coordinated-shutdown.run-by-jvm-shutdown-hook = off
      """) {

  private val waitLimit = 5.seconds

  "An HTTP/2 client" should {
    "keep an admitted request alive until its registered graceful-close deadline" in assertAllStagesStopped {
      val timeout = new FiniteDuration(17L, TimeUnit.SECONDS)
      val scheduler = system.scheduler.asInstanceOf[CompletionRegistrationScheduler]
      val settings = ClientConnectionSettings(system).mapHttp2Settings(
        _.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize)
          .withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize)
          .withPingInterval(Duration.Zero).withCompletionTimeout(timeout).withSendGoAwayOnGracefulClose(true))
      val parser = HttpHeaderParser(settings.parserSettings, system.log)
      val demux = Http2Blueprint.clientDemux(settings.http2Settings, parser)
      val parse = ResponseParsing.parseResponse(parser.createShallowCopy(), settings.parserSettings, Attributes.none)
      val render = new ResponseRendering(ServerSettings(system), system.log, DateHeaderRendering())

      val frames = new LinkedBlockingQueue[FrameEvent]()
      val response = Promise[HttpResponse]()
      val wireEnd = Promise[(Long, Thread)]()
      val responseEnd = Promise[(Long, Thread)]()
      def recordEnd(result: Promise[(Long, Thread)])(event: scala.util.Try[Done]): Unit = {
        val _ = result.complete(event.map(_ => (scheduler.currentTimeMs, Thread.currentThread())))
      }
      def nextFrame(): FrameEvent = {
        val frame = frames.poll(waitLimit.toMillis, TimeUnit.MILLISECONDS)
        assert(frame ne null, "no outgoing frame")
        frame
      }

      val testMat = Materializer(system)
      val wire = Flow[FrameEvent].map { frame => frames.put(frame); frame }.to(Sink.onComplete(recordEnd(wireEnd)))
      val transport = Flow.fromSinkAndSourceMat(wire, Source.queue[FrameEvent](8))(Keep.right)
      val (app, peer) = Source.fromGraph(new DemandObservedRequests(settings, system.log))
        .viaMat(demux.joinMat(transport)(Keep.right))(Keep.both)
        .map(parse).map { r =>
          val _ = response.success(r); r
        }
        .to(Sink.onComplete(recordEnd(responseEnd)))
        .withAttributes(ActorAttributes.dispatcher(CallingThreadDispatcher.Id)).run()(testMat)

      try {
        nextFrame() shouldBe a[SettingsFrame]
        peer.offer(SettingsFrame(Nil)) shouldBe QueueOfferResult.Enqueued
        nextFrame() shouldBe SettingsAckFrame(Nil)
        peer.offer(SettingsAckFrame(Nil)) shouldBe QueueOfferResult.Enqueued
        app.expectPull()
        awaitWitness(app.deliver(HttpRequest(uri = Uri("https://witness.invalid/first")), false))
        val firstId = expectRequest(nextFrame(), "/first")
        app.expectPull()
        val start = scheduler.currentTimeMs
        scheduler.observingRegistration(timeout) { armed =>
          awaitWitness(app.deliver(HttpRequest(uri = Uri("https://witness.invalid/remaining")), true))
          awaitWitness(armed)
        }
        expectRequest(nextFrame(), "/remaining") should be > firstId
        nextFrame() shouldBe GoAwayFrame(0, ErrorCode.NO_ERROR)

        // Both streams are admitted. One still finishes normally just before the boundary.
        scheduler.timePasses(timeout - 1.milli)
        val bytes = ByteString("abc")
        val ordinary = render(HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, bytes))
          .addAttribute(Http2.streamId, firstId))
        peer.offer(ordinary.initialHeaders) shouldBe QueueOfferResult.Enqueued
        val body = awaitWitness(response.future).entity.dataBytes.runFold(ByteString.empty)(_ ++ _)(testMat)
        peer.offer(DataFrame(firstId, endStream = true, payload = bytes)) shouldBe QueueOfferResult.Enqueued
        awaitWitness(body) shouldBe bytes
        val marker = ByteString("boundary")
        peer.offer(PingFrame(ack = false, data = marker)) shouldBe QueueOfferResult.Enqueued
        nextFrame() shouldBe PingFrame(ack = true, data = marker)

        // Fused terminal callbacks, not asynchronous subscriber notifications, stamp virtual time.
        // The due timer and both callbacks must run on the thread advancing the clock.
        val expectedEnd = (start + timeout.toMillis, Thread.currentThread())
        EventFilter.info(start = "Timeout: Peer didn't finish in-flight requests.", occurrences = 1).intercept {
          scheduler.timePasses(1.milli)
          awaitWitness(wireEnd.future) shouldBe expectedEnd
          awaitWitness(responseEnd.future) shouldBe expectedEnd
        }
      } finally testMat.shutdown()
    }

    def resumeParkedRequest(sendGoAway: Boolean): Unit = assertAllStagesStopped {
      val completionMarker = new FiniteDuration(17L, TimeUnit.SECONDS)
      val settings = ClientConnectionSettings(system).mapHttp2Settings { h2 =>
        // Keep standard windows so the one-byte response does not emit window updates.
        h2.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize)
          .withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize)
          .withPingInterval(Duration.Zero)
          .withCompletionTimeout(completionMarker)
          .withSendGoAwayOnGracefulClose(sendGoAway)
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
        if (sendGoAway) wire.expectNext() shouldBe GoAwayFrame(0, ErrorCode.NO_ERROR)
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

    "resume a parked request after the first response body completes at a fixed peer limit" in
    resumeParkedRequest(sendGoAway = false)

    "send graceful GOAWAY after the last parked request headers" in
    resumeParkedRequest(sendGoAway = true)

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
