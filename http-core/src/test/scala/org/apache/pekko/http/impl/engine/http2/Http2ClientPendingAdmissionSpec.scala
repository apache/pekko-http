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
import pekko.{ Done, NotUsed }
import pekko.actor.Cancellable
import pekko.event.{ Logging, LoggingAdapter }
import pekko.http.impl.engine.http2.FrameEvent.{
  DataFrame,
  GoAwayFrame,
  ParsedHeadersFrame,
  PingFrame,
  RstStreamFrame,
  Setting,
  SettingsAckFrame,
  SettingsFrame,
  WindowUpdateFrame
}
import pekko.http.impl.engine.http2.Http2ClientPendingAdmissionSpec.CompletionRegistrationScheduler
import pekko.http.impl.engine.http2.Http2Protocol.{ ErrorCode, SettingIdentifier }
import pekko.http.impl.engine.http2.client.ResponseParsing
import pekko.http.impl.engine.parsing.HttpHeaderParser
import pekko.http.impl.engine.rendering.DateHeaderRendering
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{
  AttributeKey,
  AttributeKeys,
  ContentTypes,
  HttpEntity,
  HttpMethods,
  HttpRequest,
  HttpResponse,
  SimpleRequestResponseAttribute,
  StatusCodes,
  Trailer,
  Uri
}
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.http.scaladsl.model.http2.LocallyResetStreamException
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ServerSettings }
import pekko.stream.{
  AbruptTerminationException,
  ActorAttributes,
  Attributes,
  BidiShape,
  Inlet,
  Materializer,
  Outlet,
  QueueOfferResult,
  SinkShape,
  SourceShape
}
import pekko.stream.scaladsl.{ BidiFlow, Flow, Keep, Sink, Source }
import pekko.stream.stage.{
  AsyncCallback,
  GraphStage,
  GraphStageLogic,
  GraphStageWithMaterializedValue,
  InHandler,
  OutHandler
}
import pekko.stream.testkit.TestPublisher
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

    "resume a parked request after the first response body completes at a fixed peer limit" in
    resumeParkedRequest(sendGoAway = false)

    "send graceful GOAWAY after the last parked request headers" in
    resumeParkedRequest(sendGoAway = true)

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
      val demux = Http2Blueprint.clientDemux(settings, parser)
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

    "report local resets before final headers once per admitted request and keep a sibling usable" in
    assertAllStagesStopped {
      val settings = ClientConnectionSettings(system).mapHttp2Settings(_.withPingInterval(Duration.Zero))
      val demux = localResetDemux(settings)
      val contextKey = AttributeKey[SimpleRequestResponseAttribute[String]]("local-reset-context")
      val sending = SimpleRequestResponseAttribute("sending")
      val waiting = SimpleRequestResponseAttribute("waiting")
      val sibling = SimpleRequestResponseAttribute("sibling")
      val upload = TestPublisher.probe[ByteString]()
      val requests = List(
        HttpRequest(
          method = HttpMethods.POST,
          uri = Uri("https://witness.invalid/upload"),
          entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
          .addAttribute(contextKey, sending),
        HttpRequest(uri = Uri("https://witness.invalid/waiting")).addAttribute(contextKey, waiting),
        HttpRequest(uri = Uri("https://witness.invalid/sibling")).addAttribute(contextKey, sibling))
      val transport = Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(Keep.both)
      val ((reset, (wire, peer)), results) = Source(requests)
        .map(new RequestRendering(settings, system.log))
        .viaMat(demux.joinMat(transport)(Keep.both))(Keep.right)
        .toMat(TestSink[Http2IncomingStreamEvent]())(Keep.both)
        .run()

      try {
        wire.request(10)
        wire.expectNext() shouldBe a[SettingsFrame]
        wire.expectNext() match {
          case request: ParsedHeadersFrame =>
            request.streamId shouldBe 1
            request.endStream shouldBe false
          case other => fail(s"expected upload headers, got $other")
        }
        (upload.expectRequest() > 0L) shouldBe true
        expectRequest(wire.expectNext(), "/waiting") shouldBe 3
        expectRequest(wire.expectNext(), "/sibling") shouldBe 5
        peer.sendNext(SettingsFrame(Nil))
        wire.expectNext() shouldBe SettingsAckFrame(Nil)
        peer.sendNext(SettingsAckFrame(Nil))

        awaitWitness(reset.invokeWithFeedback(3)) shouldBe Done
        wire.expectNext() shouldBe RstStreamFrame(3, ErrorCode.CANCEL)
        awaitWitness(reset.invokeWithFeedback(1)) shouldBe Done
        wire.expectNext() shouldBe RstStreamFrame(1, ErrorCode.CANCEL)
        val render = new ResponseRendering(ServerSettings(system), system.log, DateHeaderRendering())
        val reply = render(HttpResponse(status = StatusCodes.NoContent).addAttribute(Http2.streamId, 5))
        peer.sendNext(reply.initialHeaders)

        results.request(4)
        for ((id, context) <- List(3 -> waiting, 1 -> sending)) {
          results.expectNext() match {
            case failure: Http2ClientStreamFailure =>
              failure.streamId shouldBe id
              failure.cause match {
                case cause: LocallyResetStreamException =>
                  cause.streamId shouldBe id
                  cause.errorCode shouldBe ErrorCode.CANCEL.toString
                  cause.numericErrorCode shouldBe ErrorCode.CANCEL.id
                case other => fail(s"expected a local reset, got $other")
              }
              (failure.correlationAttributes(contextKey).asInstanceOf[AnyRef] eq context) shouldBe true
            case other => fail(s"expected a failure for stream $id, got $other")
          }
        }
        results.expectNext() match {
          case success: Http2SubStream =>
            success.streamId shouldBe 5
            (success.correlationAttributes(contextKey).asInstanceOf[AnyRef] eq sibling) shouldBe true
          case other => fail(s"expected the sibling response, got $other")
        }
        results.expectComplete()
        upload.expectCancellation()
        wire.expectComplete()
      } finally {
        wire.cancel()
        results.cancel()
      }
    }

    "report one failure when a WINDOW_UPDATE overflows the stream window of an admitted upload" in
    assertAllStagesStopped {
      val settings = ClientConnectionSettings(system).mapHttp2Settings(_.withPingInterval(Duration.Zero))
      val demux = localResetDemux(settings)
      val contextKey = AttributeKey[SimpleRequestResponseAttribute[String]]("window-overflow-context")
      val context = SimpleRequestResponseAttribute("overflow")
      val siblingContext = SimpleRequestResponseAttribute("overflow-sibling")
      val upload = TestPublisher.probe[ByteString]()
      val requests = List(
        HttpRequest(
          method = HttpMethods.POST,
          uri = Uri("https://witness.invalid/upload"),
          entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
          .addAttribute(contextKey, context),
        HttpRequest(uri = Uri("https://witness.invalid/sibling")).addAttribute(contextKey, siblingContext))
      val transport = Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(Keep.both)
      val ((_, (wire, peer)), results) = Source(requests)
        .map(new RequestRendering(settings, system.log))
        .viaMat(demux.joinMat(transport)(Keep.both))(Keep.right)
        .toMat(TestSink[Http2IncomingStreamEvent]())(Keep.both)
        .run()

      try {
        wire.request(10)
        wire.expectNext() shouldBe a[SettingsFrame]
        wire.expectNext() match {
          case request: ParsedHeadersFrame =>
            request.streamId shouldBe 1
            request.endStream shouldBe false
          case other => fail(s"expected upload headers, got $other")
        }
        (upload.expectRequest() > 0L) shouldBe true
        expectRequest(wire.expectNext(), "/sibling") shouldBe 3
        peer.sendNext(SettingsFrame(Nil))
        wire.expectNext() shouldBe SettingsAckFrame(Nil)
        peer.sendNext(SettingsAckFrame(Nil))

        // Stream 1 is still waiting for final response headers (OpenSendingData); overflowing its
        // stream window resets it locally and must settle exactly one correlated failure.
        peer.sendNext(WindowUpdateFrame(1, Int.MaxValue))
        wire.expectNext() shouldBe RstStreamFrame(1, ErrorCode.FLOW_CONTROL_ERROR)

        val render = new ResponseRendering(ServerSettings(system), system.log, DateHeaderRendering())
        val reply = render(HttpResponse(status = StatusCodes.NoContent).addAttribute(Http2.streamId, 3))
        peer.sendNext(reply.initialHeaders)

        results.request(4)
        results.expectNext() match {
          case failure: Http2ClientStreamFailure =>
            failure.streamId shouldBe 1
            failure.cause match {
              case cause: LocallyResetStreamException =>
                cause.streamId shouldBe 1
                cause.errorCode shouldBe ErrorCode.FLOW_CONTROL_ERROR.toString
                cause.numericErrorCode shouldBe ErrorCode.FLOW_CONTROL_ERROR.id
              case other => fail(s"expected a local reset, got $other")
            }
            (failure.correlationAttributes(contextKey).asInstanceOf[AnyRef] eq context) shouldBe true
          case other => fail(s"expected a failure for stream 1, got $other")
        }
        results.expectNext() match {
          case success: Http2SubStream =>
            success.streamId shouldBe 3
            (success.correlationAttributes(contextKey).asInstanceOf[AnyRef] eq siblingContext) shouldBe true
          case other => fail(s"expected the sibling response, got $other")
        }
        results.expectComplete()
        upload.expectCancellation()
        wire.expectComplete()
      } finally {
        wire.cancel()
        results.cancel()
      }
    }

    "fail the response entity when an Open stream is reset locally" in assertAllStagesStopped {
      val settings = ClientConnectionSettings(system).mapHttp2Settings(_.withPingInterval(Duration.Zero))
      val demux = localResetDemux(settings)
      val contextKey = AttributeKey[SimpleRequestResponseAttribute[String]]("open-reset-context")
      val context = SimpleRequestResponseAttribute("open-reset")
      val upload = TestPublisher.probe[ByteString]()
      val request = HttpRequest(
        method = HttpMethods.POST,
        uri = Uri("https://witness.invalid/upload"),
        entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
        .addAttribute(contextKey, context)
      val transport = Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(Keep.both)
      val ((reset, (wire, peer)), results) = Source.single(request)
        .map(new RequestRendering(settings, system.log))
        .viaMat(demux.joinMat(transport)(Keep.both))(Keep.right)
        .toMat(TestSink[Http2IncomingStreamEvent]())(Keep.both)
        .run()

      try {
        wire.request(10)
        wire.expectNext() shouldBe a[SettingsFrame]
        wire.expectNext() match {
          case request: ParsedHeadersFrame =>
            request.streamId shouldBe 1
            request.endStream shouldBe false
          case other => fail(s"expected upload headers, got $other")
        }
        (upload.expectRequest() > 0L) shouldBe true
        peer.sendNext(SettingsFrame(Nil))
        wire.expectNext() shouldBe SettingsAckFrame(Nil)
        peer.sendNext(SettingsAckFrame(Nil))

        // Final response headers plus a DATA frame move the stream to Open (both sides streaming).
        val render = new ResponseRendering(ServerSettings(system), system.log, DateHeaderRendering())
        val streamingReply = HttpResponse(
          entity = HttpEntity.Chunked(ContentTypes.`text/plain(UTF-8)`, Source.single(HttpEntity.Chunk("x"))))
          .addAttribute(Http2.streamId, 1)
        peer.sendNext(render(streamingReply).initialHeaders)
        peer.sendNext(DataFrame(1, endStream = false, payload = ByteString("x")))

        results.request(2)
        val response = results.expectNext() match {
          case substream: Http2SubStream => substream
          case other                     => fail(s"expected a response substream, got $other")
        }
        response.streamId shouldBe 1
        val body = response.data match {
          case Right(source) => source.runWith(TestSink[Any]())
          case other         => fail(s"expected a streaming entity, got $other")
        }
        body.requestNext() shouldBe ByteString("x")

        awaitWitness(reset.invokeWithFeedback(1)) shouldBe Done
        // a connection WINDOW_UPDATE replenishing the consumed DATA may precede the reset frame
        var resetFrame: FrameEvent = null
        while (resetFrame == null) wire.expectNext() match {
          case _: WindowUpdateFrame  => // consumed DATA credit, keep looking for the reset
          case frame: RstStreamFrame => resetFrame = frame
          case other                 => fail(s"expected RST_STREAM, got $other")
        }
        resetFrame shouldBe RstStreamFrame(1, ErrorCode.CANCEL)

        body.request(1)
        body.expectError() match {
          case cause: LocallyResetStreamException =>
            cause.streamId shouldBe 1
            cause.errorCode shouldBe ErrorCode.CANCEL.toString
          case other => fail(s"expected a local reset on the entity, got $other")
        }
        results.expectComplete()
        upload.expectCancellation()
        wire.expectComplete()
      } finally {
        wire.cancel()
        results.cancel()
      }
    }

    "retire a locally cancelled upload without a second result after a final response" in assertAllStagesStopped {
      val settings = ClientConnectionSettings(system).mapHttp2Settings(_.withPingInterval(Duration.Zero))
      val upload = TestPublisher.probe[ByteString]()
      val contextKey = AttributeKey[SimpleRequestResponseAttribute[String]]("settled-context")
      val context = SimpleRequestResponseAttribute("settled")
      val request = HttpRequest(
        method = HttpMethods.POST,
        uri = Uri("https://witness.invalid/settled"),
        entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
        .addAttribute(contextKey, context)
      val transport = Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(Keep.both)
      val ((reset, (wire, peer)), results) = Source.single(request)
        .map(new RequestRendering(settings, system.log))
        .viaMat(localResetDemux(settings).joinMat(transport)(Keep.both))(Keep.right)
        .toMat(TestSink[Http2IncomingStreamEvent]())(Keep.both)
        .run()

      try {
        wire.request(5)
        wire.expectNext() shouldBe a[SettingsFrame]
        wire.expectNext() shouldBe a[ParsedHeadersFrame]
        (upload.expectRequest() > 0L) shouldBe true
        peer.sendNext(SettingsFrame(Nil))
        wire.expectNext() shouldBe SettingsAckFrame(Nil)
        peer.sendNext(SettingsAckFrame(Nil))
        val render = new ResponseRendering(ServerSettings(system), system.log, DateHeaderRendering())
        val reply = render(HttpResponse(status = StatusCodes.NoContent).addAttribute(Http2.streamId, 1))
        peer.sendNext(reply.initialHeaders)
        results.request(2)
        results.expectNext() match {
          case success: Http2SubStream =>
            success.streamId shouldBe 1
            success.initialHeaders.keyValuePairs should contain(":status" -> "204")
            (success.correlationAttributes(contextKey).asInstanceOf[AnyRef] eq context) shouldBe true
          case other => fail(s"expected a final response, got $other")
        }

        // The request entity is still open, but the final response has already settled its context.
        awaitWitness(reset.invokeWithFeedback(1)) shouldBe Done
        wire.expectNext() shouldBe RstStreamFrame(1, ErrorCode.CANCEL)
        upload.expectCancellation()
        results.expectComplete()
        wire.expectComplete()
      } finally {
        wire.cancel()
        results.cancel()
      }
    }

    "report one result when an admitted application upload fails before any response" in assertAllStagesStopped {
      val settings = ClientConnectionSettings(system).mapHttp2Settings(_.withPingInterval(Duration.Zero))
      val parser = HttpHeaderParser(settings.parserSettings, system.log)
      val demux = Http2Blueprint.clientResultDemux(settings, parser)
      val renderRequest = new RequestRendering(settings, system.log)
      val upload = TestPublisher.probe[ByteString]()
      val cause = new IllegalStateException("application upload stopped")
      val contextKey = AttributeKey[SimpleRequestResponseAttribute[String]]("upload-result-context")
      val context = SimpleRequestResponseAttribute("local-upload")
      val request = HttpRequest(
        method = HttpMethods.POST,
        uri = Uri("https://witness.invalid/upload"),
        entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
        .addAttribute(contextKey, context)

      // Drain the client's output while keeping its peer-input side open and silent.
      val silentLink = Flow.fromSinkAndSource[FrameEvent, FrameEvent](Sink.ignore, Source.maybe[FrameEvent])
      val results = Source.single(request)
        .map(renderRequest)
        .via(demux.join(silentLink))
        .runWith(TestSink[Http2IncomingStreamEvent]())

      try {
        results.request(2)
        (upload.expectRequest() > 0L) shouldBe true
        val _ = upload.sendError(cause)

        results.expectNext() match {
          case Http2LocalUploadFailure(streamId, failureCause, attributes) =>
            streamId shouldBe 1
            (failureCause eq cause) shouldBe true
            attributes.get(contextKey) match {
              case Some(returned: SimpleRequestResponseAttribute[?]) => (returned eq context) shouldBe true
              case _                                                 => fail("expected the original upload context")
            }
          case other => fail(s"expected a local upload failure, got $other")
        }
        results.expectComplete()
      } finally {
        results.cancel()
      }
    }

    "resume a parked request only after pulling a queued local upload failure" in assertAllStagesStopped {
      val completionMarker = new FiniteDuration(17L, TimeUnit.SECONDS)
      val settings = ClientConnectionSettings(system).mapHttp2Settings(
        _.withPingInterval(Duration.Zero).withCompletionTimeout(completionMarker))
      (settings.http2Settings.completionTimeout eq completionMarker) shouldBe true

      val parser = HttpHeaderParser(settings.parserSettings, system.log)
      val demux = Http2Blueprint.clientResultDemux(settings, parser)
      val silentLink = Flow.fromSinkAndSource[FrameEvent, FrameEvent](Sink.ignore, Source.maybe[FrameEvent])
      val upload = TestPublisher.probe[ByteString]()
      val contextKey = AttributeKey[SimpleRequestResponseAttribute[String]]("queued-upload-context")
      val context = SimpleRequestResponseAttribute("queued-upload")
      val request = HttpRequest(
        method = HttpMethods.POST,
        uri = Uri("https://witness.invalid/upload"),
        entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
        .addAttribute(contextKey, context)
      val siblingAdmitted = Promise[Done]()
      val siblingBody = Source.empty[ByteString].mapMaterializedValue { _ =>
        val _ = siblingAdmitted.trySuccess(Done)
        NotUsed
      }
      val sibling = HttpRequest(
        method = HttpMethods.POST,
        uri = Uri("https://witness.invalid/sibling"),
        entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, siblingBody))
      sibling.entity.isKnownEmpty shouldBe false

      val diagnostics = TestProbe()
      try {
        system.eventStream.subscribe(diagnostics.ref, classOf[Logging.Debug]) shouldBe true
        val (requests, results) = Source.fromGraph(new DemandObservedRequests(settings, system.log))
          .via(demux.join(silentLink))
          .toMat(demandGatedResultSink)(Keep.both)
          .run()

        try {
          requests.expectPull()
          awaitWitness(requests.deliver(request, false))
          (upload.expectRequest() > 0L) shouldBe true
          requests.expectPull()

          val cause = new IllegalStateException("application upload stopped before result demand")
          val _ = upload.sendError(cause)
          awaitClientTransition(diagnostics, 1, "handleOutgoingFailed")

          // Use the outstanding pull; the real completion timer is armed after the demux handles this request.
          val scheduler = system.scheduler.asInstanceOf[CompletionRegistrationScheduler]
          scheduler.observingRegistration(completionMarker) { armed =>
            awaitWitness(requests.deliver(sibling, true))
            awaitWitness(armed)
          }
          results.next.isCompleted shouldBe false
          siblingAdmitted.isCompleted shouldBe false

          awaitWitness(results.request()) shouldBe Done
          awaitWitness(results.next) match {
            case Http2LocalUploadFailure(streamId, failureCause, attributes) =>
              streamId shouldBe 1
              (failureCause eq cause) shouldBe true
              attributes.get(contextKey) match {
                case Some(returned: SimpleRequestResponseAttribute[?]) => (returned eq context) shouldBe true
                case _                                                 => fail("expected the original upload context")
              }
            case other => fail(s"expected the queued local upload failure, got $other")
          }
          awaitWitness(siblingAdmitted.future) shouldBe Done
        } finally {
          results.cancel()
        }
      } finally {
        val _ = system.eventStream.unsubscribe(diagnostics.ref, classOf[Logging.Debug])
        system.stop(diagnostics.ref)
      }
    }

    "fail the unfinished response body when the local upload fails after final headers" in assertAllStagesStopped {
      val clientSettings = ClientConnectionSettings(system).mapHttp2Settings(_.withPingInterval(Duration.Zero))
      val serverSettings = ServerSettings(system)
      val upload = TestPublisher.probe[ByteString]()
      val download = TestPublisher.probe[ByteString]()
      val seenRequest = Promise[HttpRequest]()
      val server = Http2Blueprint.handleWithStreamIdHeader(1) { request =>
        val _ = request.discardEntityBytes()
        val _ = seenRequest.trySuccess(request)
        val entity =
          HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(download))
        Future.successful(HttpResponse(status = StatusCodes.OK, entity = entity))
      }(system.dispatcher).join(Http2Blueprint.serverStack(
        serverSettings, system.log, telemetry = NoOpTelemetry, dateHeaderRendering = DateHeaderRendering()))

      val client = Http2Blueprint.clientResultStack(clientSettings, system.log, "http",
        Uri.Authority(Uri.Host("witness.invalid")))
      val contextKey = AttributeKey[SimpleRequestResponseAttribute[String]]("post-final-upload-context")
      val context = SimpleRequestResponseAttribute("post-final-upload")
      val request = HttpRequest(
        method = HttpMethods.POST,
        uri = Uri("/upload"),
        entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
        .addAttribute(contextKey, context)
      val (requests, results) = TestSource[HttpRequest]()
        .via(client.join(server))
        .toMat(TestSink[Http2Blueprint.ClientResult]())(Keep.both)
        .run()

      try {
        results.request(2)
        requests.sendNext(request)
        (upload.expectRequest() > 0L) shouldBe true
        val received = awaitWitness(seenRequest.future)
        received.method shouldBe HttpMethods.POST
        received.uri.path.toString shouldBe "/upload"

        val response = results.expectNext() match {
          case Right(value) => value
          case Left(other)  => fail(s"expected a final response before the upload failed, got $other")
        }
        response.status shouldBe StatusCodes.OK
        response.attribute(contextKey).exists(_ eq context) shouldBe true
        response.entity.isKnownEmpty shouldBe false

        val body = response.entity.dataBytes.runWith(TestSink[ByteString]())
        try {
          body.request(2)
          (download.expectRequest() > 0L) shouldBe true
          val _ = download.sendNext(ByteString("r"))
          body.expectNext() shouldBe ByteString("r")

          // Both application sources are still open. Fail only the upload, after observing the final response and body.
          val cause = new IllegalStateException("application upload stopped after the response began")
          val _ = upload.sendError(cause)
          (body.expectError() eq cause) shouldBe true

          requests.sendComplete()
          results.expectComplete()
        } finally {
          body.cancel()
        }
      } finally {
        results.cancel()
      }
    }

    "preserve a fully received unread response when the local upload fails" in assertAllStagesStopped {
      val clientSettings = ClientConnectionSettings(system).mapHttp2Settings(_.withPingInterval(Duration.Zero))
      val serverSettings = ServerSettings(system)
      val upload = TestPublisher.probe[ByteString]()
      val download = TestPublisher.probe[HttpEntity.ChunkStreamPart]()
      val seenRequest = Promise[HttpRequest]()
      val connection = inMemoryResultFlow(clientSettings, serverSettings) { request =>
        val _ = request.discardEntityBytes()
        val _ = seenRequest.trySuccess(request)
        val entity = HttpEntity.Chunked(ContentTypes.`application/octet-stream`, Source.fromPublisher(download))
        Future.successful(HttpResponse(status = StatusCodes.OK, entity = entity))
      }
      val contextKey = AttributeKey[SimpleRequestResponseAttribute[String]]("complete-response-context")
      val context = SimpleRequestResponseAttribute("complete-response")
      val request = HttpRequest(
        method = HttpMethods.POST,
        uri = Uri("/upload"),
        entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
        .addAttribute(contextKey, context)

      val diagnostics = TestProbe()

      try {
        system.eventStream.subscribe(diagnostics.ref, classOf[Logging.Debug]) shouldBe true
        val (requests, results) = TestSource[HttpRequest]()
          .via(connection)
          .toMat(TestSink[Http2Blueprint.ClientResult]())(Keep.both)
          .run()

        try {
          results.request(2)
          requests.sendNext(request)
          (upload.expectRequest() > 0L) shouldBe true
          val received = awaitWitness(seenRequest.future)
          received.method shouldBe HttpMethods.POST
          received.uri.path.toString shouldBe "/upload"
          val streamId = received.attribute(Http2.streamId).getOrElse(fail("server request has no stream id"))
          val response = results.expectNext() match {
            case Right(value) => value
            case Left(other)  => fail(s"expected a final response before the upload failed, got $other")
          }
          response.status shouldBe StatusCodes.OK
          response.attribute(contextKey).exists(_ eq context) shouldBe true
          response.entity.isKnownEmpty shouldBe false

          // Observe the initial headers before asking the server application to send its final trailer.
          val receivedHeaders = "handleStreamEvent(ParsedHeadersFrame)"
          awaitClientTransition(diagnostics, streamId, receivedHeaders)
          (download.expectRequest() > 0L) shouldBe true
          val _ = download.sendNext(HttpEntity.Chunk(ByteString("r")))
          val last = HttpEntity.LastChunk(trailer = List(RawHeader("x-completion-marker", "complete")))
          val _ = download.sendNext(last)
          val _ = download.sendComplete()
          awaitClientTransition(diagnostics, streamId, receivedHeaders)

          // Wait for actual client cleanup before creating any demand for the already received response entity.
          val _ = upload.sendError(new IllegalStateException("application upload stopped after the response ended"))
          awaitClientTransition(diagnostics, streamId, "handleOutgoingFailed")

          val body = response.entity.dataBytes.runWith(TestSink[ByteString]())
          try {
            body.request(2)
            body.expectNext() shouldBe ByteString("r")
            body.expectComplete()

            requests.sendComplete()
            results.expectComplete()
          } finally {
            body.cancel()
          }
        } finally {
          results.cancel()
        }
      } finally {
        val _ = system.eventStream.unsubscribe(diagnostics.ref, classOf[Logging.Debug])
        system.stop(diagnostics.ref)
      }
    }

    "admit a sibling after local upload failure with a completed strict response" in assertAllStagesStopped {
      val clientSettings = ClientConnectionSettings(system).mapHttp2Settings(
        _.withPingInterval(Duration.Zero).withExposeZeroLengthResponseTrailers(false))
      val serverSettings = ServerSettings(system).mapHttp2Settings(_.withMaxConcurrentStreams(1))
      val upload = TestPublisher.probe[ByteString]()
      val seenUpload = Promise[HttpRequest]()
      val emptyBody = HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString.empty)
      val reply = HttpResponse(status = StatusCodes.OK, entity = emptyBody)
        .addAttribute(AttributeKeys.trailer, Trailer(RawHeader("x-completion-marker", "complete")))
      val connection = inMemoryResultFlow(clientSettings, serverSettings) { request =>
        (request.method, request.uri.path.toString) match {
          case (HttpMethods.POST, "/upload") =>
            val _ = request.discardEntityBytes()
            val _ = seenUpload.trySuccess(request)
            Future.successful(reply)
          case (HttpMethods.GET, "/sibling") =>
            Future.successful(HttpResponse(status = StatusCodes.NoContent))
          case _ =>
            Future.failed(new IllegalStateException(s"unexpected in-memory request: ${request.uri}"))
        }
      }

      val contextKey = AttributeKey[SimpleRequestResponseAttribute[String]]("hidden-response-context")
      val uploadContext = SimpleRequestResponseAttribute("upload")
      val siblingContext = SimpleRequestResponseAttribute("sibling")
      val request = HttpRequest(
        method = HttpMethods.POST,
        uri = Uri("/upload"),
        entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
        .addAttribute(contextKey, uploadContext)
      val sibling = HttpRequest(uri = Uri("/sibling")).addAttribute(contextKey, siblingContext)

      val diagnostics = TestProbe()
      try {
        system.eventStream.subscribe(diagnostics.ref, classOf[Logging.Debug]) shouldBe true
        val (requests, results) = TestSource[HttpRequest]()
          .via(connection)
          .toMat(TestSink[Http2Blueprint.ClientResult]())(Keep.both)
          .run()

        try {
          results.request(3)
          requests.sendNext(request)
          (upload.expectRequest() > 0L) shouldBe true
          val streamId = awaitWitness(seenUpload.future).attribute(Http2.streamId)
            .getOrElse(fail("server request has no stream id"))
          val first = results.expectNext() match {
            case Right(value) => value
            case Left(other)  => fail(s"expected a final strict response before the upload failed, got $other")
          }
          first.status shouldBe StatusCodes.OK
          first.entity shouldBe HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString.empty)
          first.attribute(contextKey).exists(_ eq uploadContext) shouldBe true

          // The strict 200 still had an ordinary terminal trailer. Apply both parts before failing the upload.
          val receivedHeaders = "handleStreamEvent(ParsedHeadersFrame)"
          awaitClientTransition(diagnostics, streamId, receivedHeaders)
          awaitClientTransition(diagnostics, streamId, receivedHeaders)
          val _ = upload.sendError(new IllegalStateException("local upload stopped after the empty response"))
          awaitClientTransition(diagnostics, streamId, "handleOutgoingFailed")

          // This is a new request after the upload failure, not a previously parked request.
          requests.sendNext(sibling)
          val second = results.expectNext() match {
            case Right(value) => value
            case Left(other)  => fail(s"expected a successful sibling response, got $other")
          }
          second.status shouldBe StatusCodes.NoContent
          second.attribute(contextKey).exists(_ eq siblingContext) shouldBe true

          requests.sendComplete()
          results.expectComplete()
        } finally {
          results.cancel()
        }
      } finally {
        val _ = system.eventStream.unsubscribe(diagnostics.ref, classOf[Logging.Debug])
        system.stop(diagnostics.ref)
      }
    }

    for {
      uploading <- Seq(false, true)
      trailersFirst <- Seq(false, true)
    } {
      val request = if (uploading) "an upload" else "a request without content"
      val order = if (trailersFirst) "before" else "after"
      s"release the stream of $request whose trailers arrive $order the parser drops the response body" in
      assertAllStagesStopped {
        val settings = ClientConnectionSettings(system).mapHttp2Settings(_.withPingInterval(Duration.Zero))
        val demux = Http2Blueprint.clientResultDemux(settings, HttpHeaderParser(settings.parserSettings, system.log))
        val upload = TestPublisher.probe[ByteString]()
        val first =
          if (uploading)
            HttpRequest(HttpMethods.POST, Uri("https://witness.invalid/first"),
              entity = HttpEntity.Chunked.fromData(
                ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
          else HttpRequest(uri = Uri("https://witness.invalid/first"))
        val transport = Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(Keep.both)
        val ((requests, (wire, peer)), results) = TestSource[HttpRequest]()
          .map(new RequestRendering(settings, system.log))
          .viaMat(demux.joinMat(transport)(Keep.right))(Keep.both)
          .toMat(TestSink[Http2IncomingStreamEvent]())(Keep.both)
          .run()

        try {
          wire.request(10)
          results.request(3)
          wire.expectNext() shouldBe a[SettingsFrame]
          peer.sendNext(SettingsFrame(Seq(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1))))
          wire.expectNext() shouldBe a[SettingsAckFrame]
          peer.sendNext(SettingsAckFrame(Nil))

          requests.sendNext(first)
          wire.expectNext() match {
            case headers: ParsedHeadersFrame =>
              headers.streamId shouldBe 1
              headers.endStream shouldBe !uploading
            case other => fail(s"expected request headers, got $other")
          }

          peer.sendNext(ParsedHeadersFrame(
            1, endStream = false, Seq(":status" -> "200", "content-length" -> "0"), None, None))
          val recipient = results.expectNext() match {
            case response: Http2ClientResponseSubStream => response.bodyRecipient
            case other                                  => fail(s"expected a response substream, got $other")
          }
          val trailers = ParsedHeadersFrame(
            1, endStream = true, Seq("x-completion-marker" -> "complete"), None, None)
          // Both reach the stage in the order they are sent from this thread.
          if (trailersFirst) {
            peer.sendNext(trailers)
            recipient.onBodyNotExposed()
          } else {
            recipient.onBodyNotExposed()
            peer.sendNext(trailers)
          }

          if (uploading) {
            // The complete response does not stop the upload, which still owns the stream.
            upload.sendNext(ByteString("x"))
            wire.expectNext() shouldBe DataFrame(1, endStream = false, ByteString("x"))
            upload.sendComplete()
            wire.expectNext() shouldBe DataFrame(1, endStream = true, ByteString.empty)
          }

          // The peer allows a single stream, so this needs the first one to be released.
          requests.sendNext(HttpRequest(uri = Uri("https://witness.invalid/second")))
          expectRequest(wire.expectNext(), "/second") shouldBe 3
          peer.sendNext(ParsedHeadersFrame(3, endStream = true, Seq(":status" -> "204"), None, None))
          results.expectNext().streamId shouldBe 3

          requests.sendComplete()
          results.expectComplete()
          wire.expectComplete()
        } finally {
          wire.cancel()
          results.cancel()
        }
      }
    }

    "release a parked request once while its accepted sibling completes during graceful retirement" in
    releaseParkedRequest(sendGoAway = false)

    "send one GOAWAY at the end of the drain when the server's GOAWAY releases the last parked request" in
    releaseParkedRequest(sendGoAway = true)

    def releaseParkedRequest(sendGoAway: Boolean): Unit = assertAllStagesStopped {
      val completionMarker = new FiniteDuration(17L, TimeUnit.SECONDS)
      val settings = ClientConnectionSettings(system).mapHttp2Settings { h2 =>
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
        val demux = Http2Blueprint.clientDemux(settings, parser)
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

  private def localResetDemux(settings: ClientConnectionSettings)
      : BidiFlow[Http2SubStream, FrameEvent, FrameEvent, Http2IncomingStreamEvent, AsyncCallback[Int]] = {
    val parser = HttpHeaderParser(settings.parserSettings, system.log)
    val client = new Http2ClientResultDemux(settings.http2Settings, parser, settings.parserSettings.customStatusCodes)
    // Drive the real local reset on the stage thread. The transport neither rejects nor resets a request.
    type ClientShape = BidiShape[Http2SubStream, FrameEvent, FrameEvent, Http2IncomingStreamEvent]
    BidiFlow.fromGraph(new GraphStageWithMaterializedValue[ClientShape, AsyncCallback[Int]] {
      override val shape: ClientShape = client.shape
      override def createLogicAndMaterializedValue(attrs: Attributes): (GraphStageLogic, AsyncCallback[Int]) = {
        val (logic, _) = client.createLogicAndMaterializedValue(attrs)
        val streams = logic.asInstanceOf[Http2StreamHandling]
        (logic, logic.getAsyncCallback[Int](id => streams.resetStream(id, ErrorCode.CANCEL)))
      }
    })
  }

  private def inMemoryResultFlow(clientSettings: ClientConnectionSettings, serverSettings: ServerSettings)(
      answer: HttpRequest => Future[HttpResponse]): Flow[HttpRequest, Http2Blueprint.ClientResult, NotUsed] = {
    val server = Http2Blueprint.handleWithStreamIdHeader(1)(answer)(system.dispatcher)
      .join(Http2Blueprint.serverStack(
        serverSettings, system.log, telemetry = NoOpTelemetry, dateHeaderRendering = DateHeaderRendering()))
    val client = Http2Blueprint.clientResultStack(clientSettings, system.log, "http",
      Uri.Authority(Uri.Host("witness.invalid")))
    client.join(server)
  }

  private def awaitClientTransition(diagnostics: TestProbe, streamId: Int, action: String): Unit = {
    val prefix = s"Incoming side of stream [$streamId] "
    val suffix = s" after handling [$action]"
    val _ = diagnostics.fishForSpecificMessage(waitLimit) {
      case event: Logging.Debug
          if event.logClass == classOf[Http2ClientDemux] && event.message.toString.startsWith(prefix) &&
          event.message.toString.endsWith(suffix) =>
        event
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

  private final class ResultDemand(
      val request: () => Future[Done],
      val next: Future[Http2IncomingStreamEvent],
      val cancel: () => Unit)

  // Fuse directly to the real result outlet; a subscriber boundary can prefetch without test-side demand.
  private def demandGatedResultSink: Sink[Http2IncomingStreamEvent, ResultDemand] =
    Sink.fromGraph(new GraphStageWithMaterializedValue[SinkShape[Http2IncomingStreamEvent], ResultDemand] {
      private val in = Inlet[Http2IncomingStreamEvent]("PendingAdmission.results")
      override val shape: SinkShape[Http2IncomingStreamEvent] = SinkShape(in)

      override def createLogicAndMaterializedValue(attributes: Attributes): (GraphStageLogic, ResultDemand) = {
        val next = Promise[Http2IncomingStreamEvent]()
        final class Logic extends GraphStageLogic(shape) with InHandler {
          val release = getAsyncCallback[Unit](_ => pull(in))
          val stop = getAsyncCallback[Unit](_ => completeStage())
          setHandler(in, this)

          override def onPush(): Unit = {
            val _ = next.trySuccess(grab(in))
          }

          override def onUpstreamFinish(): Unit = {
            val _ = next.tryFailure(new IllegalStateException("the demux completed without its queued result"))
            completeStage()
          }

          override def onUpstreamFailure(cause: Throwable): Unit = {
            val _ = next.tryFailure(cause)
            failStage(cause)
          }
        }
        val logic = new Logic
        (logic, new ResultDemand(() => logic.release.invokeWithFeedback(()), next.future, () => logic.stop.invoke(())))
      }
    })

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
