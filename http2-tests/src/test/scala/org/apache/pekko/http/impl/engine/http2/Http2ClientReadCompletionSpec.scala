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

import scala.concurrent.{ Await, Future }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.http.impl.engine.http2.FrameEvent.{
  DataFrame,
  GoAwayFrame,
  ParsedHeadersFrame,
  Setting,
  SettingsAckFrame,
  SettingsFrame
}
import pekko.http.impl.engine.http2.Http2Protocol.SettingIdentifier
import pekko.http.impl.engine.http2.client.PersistentConnection
import pekko.http.impl.engine.parsing.HttpHeaderParser
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.Http.OutgoingConnection
import pekko.http.scaladsl.model.{
  ContentTypes,
  EarlyHints,
  EarlyHintsObserver,
  HttpEntity,
  HttpMethods,
  HttpRequest,
  HttpResponse,
  StatusCodes,
  Uri
}
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.{ Attributes, Inlet, SinkShape }
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source }
import pekko.stream.stage.{ GraphStageLogic, GraphStageWithMaterializedValue, InHandler }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.testkit.{ EventFilter, ExplicitlyTriggeredScheduler, TestProbe }
import pekko.util.ByteString

class Http2ClientReadCompletionSpec extends PekkoSpecWithMaterializer(
      """
        pekko.scheduler.implementation = "org.apache.pekko.testkit.ExplicitlyTriggeredScheduler"
      """) {
  private val drainTimeout = 1.second

  "An HTTP/2 client at clean transport read completion" should {
    "deliver the completed response body and trailers after the transport has closed" in assertAllStagesStopped {
      val client = new Setup
      val response = client.receiveCompletedResponse()
      val followingId = client.sendRequest("/following")
      client.peer.sendNext(headers(followingId, endStream = true, ":status" -> "204"))
      val following = client.responses.expectNext()
      following.status shouldBe StatusCodes.NoContent
      following.entity.isKnownEmpty shouldBe true
      client.finishReading()

      expectBodyAndTrailer(response)
    }

    "deliver an accepted response before failing a direct connection with an unanswered request" in
    assertAllStagesStopped {
      val client = directClientWithUnansweredRequest()
      client.responses.request(1)
      client.responses.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
    }

    "fail a direct connection by the drain deadline when there is no further response demand" in
    assertAllStagesStopped {
      val client = directClientWithUnansweredRequest()
      advanceToDrainDeadline()
      client.responses.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
    }

    "preserve an already delivered entity when the response stream is cancelled after read completion" in
    assertAllStagesStopped {
      val client = new Setup(initialResponseDemand = 1)
      val response = client.receiveCompletedResponse()
      val acceptedId = client.sendRequest("/accepted")
      client.peer.sendNext(headers(acceptedId, endStream = true, ":status" -> "204"))
      client.finishTransport()
      client.responses.cancel()

      expectBodyAndTrailer(response)
    }

    "release a completed response that was never pushed when the response outlet is cancelled" in
    assertAllStagesStopped {
      val parser = HttpHeaderParser(settings.parserSettings, system.log)
      val transportFlow = Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(Keep.both)
      val connection = Http2Blueprint.clientDemux(settings, parser).joinMat(transportFlow)(Keep.right)
      val ((requests, (wire, peer)), cancelResponseOutlet) = TestSource[Http2SubStream]()
        .viaMat(connection)(Keep.both)
        .toMat(cancellationOnlySink)(Keep.both)
        .run()
      val transport = new Transport(wire, peer)
      transport.start()
      val render = new RequestRendering(settings, system.log, "", Uri.Authority.Empty)
      requests.sendNext(render(request("/queued")))
      transport.sendCompletedBody(transport.expectRequest("/queued"))

      peer.sendComplete()
      requests.expectCancellation()
      wire.expectComplete()
      Await.result(cancelResponseOutlet(), 3.seconds) shouldBe Done
      // Do not advance the drain scheduler: the queued response must be released during cancellation.
    }

    "cancel one retained entity without affecting another after closing the writer" in
    assertAllStagesStopped {
      val client = new Setup
      val cancelledResponse = client.receiveCompletedResponse()
      val retainedResponse = client.receiveCompletedResponse()
      client.finishReading()

      val (cancelled, bytes) = cancelledResponse.entity.dataBytes
        .watchTermination(Keep.right)
        .toMat(TestSink[ByteString]())(Keep.both)
        .run()
      bytes.cancel()
      Await.result(cancelled, 3.seconds) shouldBe Done
      expectBodyAndTrailer(retainedResponse)
    }

    "release an ongoing upload while draining its completed response" in assertAllStagesStopped {
      val client = new Setup
      val upload = TestPublisher.probe[ByteString]()
      val req = request("/upload")
        .withMethod(HttpMethods.POST)
        .withEntity(HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
      val streamId = client.sendRequest(req, endStream = false)
      upload.expectRequest()

      client.sendCompletedBody(streamId)
      val response = client.responses.expectNext()
      response.status shouldBe StatusCodes.OK
      client.finishReading()

      upload.expectCancellation()
      expectBodyAndTrailer(response)
    }

    "cancel an ongoing upload and fail its unanswered request after read completion" in
    assertAllStagesStopped {
      val client = new Setup
      val upload = TestPublisher.probe[ByteString]()
      val req = request("/unanswered-upload")
        .withMethod(HttpMethods.POST)
        .withEntity(HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
      client.sendRequest(req, endStream = false)
      upload.expectRequest()

      client.finishTransport()
      upload.expectCancellation()
      client.responses.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
    }

    "give a managed client the accepted responses before reconnecting for a subsequent request" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val addresses = new InetSocketAddress("127.0.0.1", 0)
      val connection = testConnection().mapMaterializedValue {
        case (_, (wire, peer)) =>
          connections.ref ! new Transport(wire, peer)
          Future.successful(OutgoingConnection(addresses, addresses))
      }
      val (requests, responses) = TestSource[HttpRequest]()
        .via(PersistentConnection.managedConnection(connection, settings.http2Settings))
        .toMat(TestSink[HttpResponse]())(Keep.both)
        .run()

      // Leave demand for one response; the second accepted response must survive request-input cancellation.
      responses.request(1)
      requests.sendNext(request("/complete"))
      val first = connections.expectMsgType[Transport]
      val firstId = first.startForRequest("/complete")
      requests.sendNext(request("/accepted"))
      val acceptedId = first.expectRequest("/accepted")
      first.sendCompletedBody(firstId)
      val response = responses.expectNext()
      response.status shouldBe StatusCodes.OK
      first.peer.sendNext(headers(acceptedId, endStream = true, ":status" -> "204"))
      first.peer.sendComplete()
      first.wire.expectComplete()

      responses.request(1)
      responses.expectNext().status shouldBe StatusCodes.NoContent
      responses.request(1)
      requests.sendNext(request("/after-eof"))
      val second = connections.expectMsgType[Transport]
      val nextId = second.startForRequest("/after-eof")
      second.peer.sendNext(headers(nextId, endStream = true, ":status" -> "204"))
      responses.expectNext().status shouldBe StatusCodes.NoContent
      requests.sendComplete()
      responses.expectComplete()
      second.wire.expectComplete()

      expectBodyAndTrailer(response)
    }

    "retain response data after read completion until the drain deadline" in assertAllStagesStopped {
      val client = new Setup(oneByteEntityChunks = true)
      val response = client.receiveCompletedResponse()
      client.finishReading()

      val chunks = readFirstRetainedByte(response)
      advanceToDrainDeadline()
      chunks.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
    }

    "honor an earlier connection completion deadline while draining after read completion" in
    assertAllStagesStopped {
      val client = new Setup(oneByteEntityChunks = true)
      val response = client.receiveCompletedResponse()
      val earlier = 200.millis
      val terminated = client.terminate(earlier)
      // Observe the termination callback in the connection stage before closing the transport.
      client.wire.expectNext() match {
        case frame: GoAwayFrame => frame.errorCode shouldBe Http2Protocol.ErrorCode.NO_ERROR
        case other              => fail(s"Expected a voluntary GOAWAY, got $other")
      }
      client.finishReading()

      val chunks = readFirstRetainedByte(response)
      advanceTime(earlier)
      chunks.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
      Await.result(terminated, 3.seconds) shouldBe Http.HttpConnectionTerminated
    }

    "honor the deadline armed by request completion while draining after read completion" in
    assertAllStagesStopped {
      val client = new Setup(oneByteEntityChunks = true)
      val response = client.receiveCompletedResponse()
      // Completing the request source arms the completion deadline before the transport closes.
      client.requests.sendComplete()
      val beforeReadCompletion = drainTimeout * 3 / 5
      advanceTime(beforeReadCompletion)
      client.peer.sendComplete()
      client.wire.expectComplete()
      client.responses.expectComplete()

      val chunks = readFirstRetainedByte(response)
      // The read completion deadline is a full drain timeout away; only the earlier one is due now.
      advanceTime(drainTimeout - beforeReadCompletion)
      chunks.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
    }

    "keep a retained entity when the connection is terminated after read completion" in assertAllStagesStopped {
      val client = new Setup
      val response = client.receiveCompletedResponse()
      client.finishReading()
      // The writer is already closed, so the voluntary GOAWAY of this termination cannot be sent.
      val terminated = client.terminate(drainTimeout)

      expectBodyAndTrailer(response)
      Await.result(terminated, 3.seconds) shouldBe Http.HttpConnectionTerminated
    }
  }

  "A managed HTTP/2 Early Hints observer" should {
    "complete when a bodyless request's final response is abandoned at the read-drain deadline" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val received = TestProbe()
      val (requests, gate) = gatedEarlyHintsClient(connections, received, managed = true)
      val hints = TestSubscriber.probe[EarlyHints]()
      val observer = EarlyHintsObserver.source(3).toMat(Sink.fromSubscriber(hints))(Keep.left).run()

      try {
        hints.request(3)
        Await.result(gate.pullOne(), 3.seconds) shouldBe Done
        requests.sendNext(request("/seed"))
        val transport = connections.expectMsgType[Transport]
        val seedId = transport.startForRequest("/seed")
        transport.peer.sendNext(headers(seedId, endStream = true, ":status" -> "204"))
        received.expectMsgType[HttpResponse].status shouldBe StatusCodes.NoContent

        requests.sendNext(request("/observed").addAttribute(EarlyHintsObserver.attributeKey, observer))
        val observedId = transport.expectRequest("/observed")
        val firstLink = "</first.css>; rel=preload"
        transport.peer.sendNext(headers(observedId, endStream = false, ":status" -> "103", "link" -> firstLink))
        hints.expectNext().headers.map(header => header.lowercaseName -> header.value) shouldBe Seq("link" -> firstLink)

        requests.sendNext(request("/held"))
        val heldId = transport.expectRequest("/held")
        // Without another application pull, the filter holds the first final and stops pulling the parser.
        transport.peer.sendNext(headers(heldId, endStream = true, ":status" -> "204"))
        transport.peer.sendNext(
          headers(observedId, endStream = false, ":status" -> "103", "link" -> "</queued.css>; rel=preload"))
        transport.peer.sendNext(headers(observedId, endStream = true, ":status" -> "204"))
        // The following acknowledgement proves the demux accepted both queued models before clean EOF.
        transport.peer.sendNext(SettingsFrame(Nil))
        transport.wire.expectNext() shouldBe SettingsAckFrame(Nil)
        transport.peer.sendComplete()
        transport.wire.expectComplete() // The demux has started its read-drain timer.
        advanceToDrainDeadline()

        // No second hint was offered by the actual parser. Keep the application open until completion
        // is seen, so cancellation of the managed wrapper cannot complete the observer for the demux.
        hints.expectComplete()
        Await.result(gate.stop(), 3.seconds) shouldBe Done
        requests.expectCancellation()
      } finally {
        observer.complete()
        val _ = gate.stop()
      }
    }

    "complete an unadmitted pending Early Hints observer when the managed connection disconnects with 502" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val received = TestProbe()
      val (requests, gate) = gatedEarlyHintsClient(connections, received, managed = true)
      val hints = TestSubscriber.probe[EarlyHints]()
      val observer = EarlyHintsObserver.source(2).toMat(Sink.fromSubscriber(hints))(Keep.left).run()

      try {
        hints.request(2)
        Await.result(gate.pullOne(), 3.seconds) shouldBe Done
        requests.sendNext(request("/first"))
        val transport = connections.expectMsgType[Transport]
        val firstId = transport.startForRequest("/first")
        // Lower concurrent stream limit to 1 so the second request parks in pendingSubstream before admission.
        transport.peer.sendNext(SettingsFrame(Seq(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1))))
        transport.wire.expectNext() shouldBe a[SettingsAckFrame]

        requests.sendNext(request("/parked").addAttribute(EarlyHintsObserver.attributeKey, observer))
        transport.wire.expectNoMessage(100.millis)

        // Abrupt peer error emits synthetic 502 responses for both requests and must complete the parked observer.
        transport.peer.sendError(new RuntimeException("connection dropped"))
        received.expectMsgType[HttpResponse].status shouldBe StatusCodes.BadGateway
        Await.result(gate.pullOne(), 3.seconds) shouldBe Done
        val secondResponse = received.expectMsgType[HttpResponse]
        secondResponse.status shouldBe StatusCodes.BadGateway
        secondResponse.attribute(EarlyHintsObserver.attributeKey) shouldBe None
        hints.expectComplete()

        Await.result(gate.stop(), 3.seconds) shouldBe Done
        requests.expectCancellation()
      } finally {
        observer.complete()
        val _ = gate.stop()
      }
    }
  }

  "An HTTP/2 client with a locally failed request upload" should {
    for (managed <- Seq(false, true)) {
      val mode = if (managed) "managed" else "direct"
      s"offer accepted 103s before completing the $mode upload observer while a sibling stays alive" in
      assertAllStagesStopped {
        checkEarlyHintsOnUploadFailure(managed, finishWriter = false)
      }
    }

    "offer the last 103 even if the direct writer already completed" in assertAllStagesStopped {
      checkEarlyHintsOnUploadFailure(managed = false, finishWriter = true)
    }

    "complete the managed upload observer if its parser loses demand permanently" in assertAllStagesStopped {
      checkEarlyHintsOnUploadFailure(managed = true, finishWriter = false, cancelResponses = true)
    }
  }

  private def gatedEarlyHintsClient(connections: TestProbe, received: TestProbe, managed: Boolean)
      : (TestPublisher.Probe[HttpRequest], ResponseGate) = {
    val parser = HttpHeaderParser(settings.parserSettings, system.log)
    // Observe only ordinary requests and settings. Other wire actions are not part of these oracles.
    val outbound = Flow[FrameEvent].filter {
      case _: ParsedHeadersFrame | _: SettingsFrame | _: SettingsAckFrame => true
      case _                                                              => false
    }.toMat(TestSink[FrameEvent]())(Keep.right)
    val transportFlow = Flow.fromSinkAndSourceMat(outbound, TestSource[FrameEvent]())(Keep.both)
    val direct = Http2Blueprint.clientHttpAndDemux(parser, settings, system.log, "", Uri.Authority.Empty)
      .joinMat(transportFlow)(Keep.right)
      .mapMaterializedValue {
        case (wire, peer) =>
          connections.ref ! new Transport(wire, peer)
          val address = new InetSocketAddress("127.0.0.1", 0)
          Future.successful(OutgoingConnection(address, address))
      }
    val connection = if (managed) PersistentConnection.managedConnection(direct, settings.http2Settings) else direct
    TestSource[HttpRequest]().via(connection).toMat(responseGate(received))(Keep.both).run()
  }

  private def checkEarlyHintsOnUploadFailure(
      managed: Boolean, finishWriter: Boolean, cancelResponses: Boolean = false): Unit = {
    val connections = TestProbe()
    val received = TestProbe()
    val (requests, gate) = gatedEarlyHintsClient(connections, received, managed)
    val hints = TestSubscriber.probe[EarlyHints]()
    // Leave room and demand for an unexpected third hint, rather than letting a full queue drop it.
    val hintCapacity = 3
    val observer = EarlyHintsObserver.source(hintCapacity).toMat(Sink.fromSubscriber(hints))(Keep.left).run()

    try {
      Await.result(gate.pullOne(), 3.seconds) shouldBe Done
      val (transport, seedId) =
        if (managed) {
          requests.sendNext(request("/seed"))
          val connected = connections.expectMsgType[Transport]
          connected -> connected.startForRequest("/seed")
        } else {
          val connected = connections.expectMsgType[Transport]
          connected.start()
          requests.sendNext(request("/seed"))
          connected -> connected.expectRequest("/seed")
        }

      transport.peer.sendNext(headers(seedId, endStream = true, ":status" -> "204"))
      received.expectMsgType[HttpResponse].status shouldBe StatusCodes.NoContent

      requests.sendNext(request("/held"))
      val heldId = transport.expectRequest("/held")
      // The sole application demand was consumed by the seed. The filter holds this next final.
      transport.peer.sendNext(headers(heldId, endStream = true, ":status" -> "204", "x-check" -> "held"))

      val upload = TestPublisher.probe[ByteString]()
      requests.sendNext(request("/upload").withMethod(HttpMethods.POST)
        .withEntity(HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
        .addAttribute(EarlyHintsObserver.attributeKey, observer))
      val uploadId = transport.expectRequest("/upload", endStream = false)
      upload.expectRequest()

      val sibling = Option.when(!finishWriter) {
        requests.sendNext(request("/sibling"))
        transport.expectRequest("/sibling") -> "sibling"
      }
      // Pick up the outstanding request demand before the peer lowers the admission limit.
      if (!finishWriter && requests.pending == 0) {
        val _ = requests.expectRequest()
      }
      val firstLink = "</held.css>; rel=preload"
      val secondLink = "</later.js>; rel=preload"
      transport.peer.sendNext(headers(uploadId, endStream = false, ":status" -> "103", "link" -> firstLink))
      transport.peer.sendNext(headers(uploadId, endStream = false, ":status" -> "103", "link" -> secondLink))
      // This acknowledgement comes after both hints reached the demux. The new limit keeps the
      // following request parked until the local upload failure releases a slot.
      transport.peer.sendNext(SettingsFrame(Seq(
        Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, if (finishWriter) 1 else 2))))
      transport.wire.expectNext() shouldBe a[SettingsAckFrame]
      if (finishWriter) requests.sendComplete()
      else requests.sendNext(request("/after-local-failure"))

      val following = EventFilter[RuntimeException](pattern = s"Substream $uploadId failed with .*", occurrences = 1)
        .intercept {
          upload.sendError(new RuntimeException("application upload failed"))
          if (finishWriter) {
            transport.wire.expectComplete()
            None
          } else Some(transport.expectRequest("/after-local-failure") -> "after")
        }

      hints.request(hintCapacity.toLong)
      if (cancelResponses) {
        Await.result(gate.stop(), 3.seconds) shouldBe Done
        hints.expectComplete()
      } else {
        Await.result(gate.pullOne(), 3.seconds) shouldBe Done
        received.expectMsgType[HttpResponse].headers.find(_.is("x-check")).map(_.value) shouldBe Some("held")
        hints.expectNext().headers.map(_.value) shouldBe Seq(firstLink)
        hints.expectNext().headers.map(_.value) shouldBe Seq(secondLink)
        hints.expectComplete()

        if (finishWriter) received.expectMsg(Done)
        else {
          for ((id, marker) <- sibling.iterator ++ following.iterator) {
            Await.result(gate.pullOne(), 3.seconds) shouldBe Done
            transport.peer.sendNext(headers(id, endStream = true, ":status" -> "204", "x-check" -> marker))
            val response = received.expectMsgType[HttpResponse]
            response.status shouldBe StatusCodes.NoContent
            response.headers.find(_.is("x-check")).map(_.value) shouldBe Some(marker)
          }

          Await.result(gate.pullOne(), 3.seconds) shouldBe Done
          if (managed) {
            // Local upload failure is not a response. A subsequent real transport close still has
            // the existing managed connection result for the one unanswered request.
            received.expectNoMessage(100.millis)
            transport.peer.sendComplete()
            received.expectMsgType[HttpResponse].status shouldBe StatusCodes.BadGateway
            Await.result(gate.pullOne(), 3.seconds) shouldBe Done
          }
          requests.sendComplete()
          received.expectMsg(Done)
          transport.wire.expectComplete()
        }
      }
    } finally {
      observer.complete()
      val _ = gate.stop()
    }
  }

  private case class ResponseGate(pullOne: () => Future[Done], stop: () => Future[Done])

  // The ordinary subscriber probe may prefetch independently of its demand; this fused sink does not.
  private def responseGate(probe: TestProbe): Sink[HttpResponse, ResponseGate] =
    Sink.fromGraph(new GraphStageWithMaterializedValue[SinkShape[HttpResponse], ResponseGate] {
      private val input = Inlet[HttpResponse]("responseGate.in")
      override val shape: SinkShape[HttpResponse] = SinkShape(input)

      override def createLogicAndMaterializedValue(attributes: Attributes): (GraphStageLogic, ResponseGate) = {
        class Logic extends GraphStageLogic(shape) with InHandler {
          val command = getAsyncCallback[Boolean](request => if (request) pull(input) else completeStage())
          setHandler(input, this)

          override def onPush(): Unit = probe.ref ! grab(input)

          override def onUpstreamFinish(): Unit = {
            probe.ref ! Done
            super.onUpstreamFinish()
          }
        }
        val logic = new Logic
        (logic,
          ResponseGate(() => logic.command.invokeWithFeedback(true), () => logic.command.invokeWithFeedback(false)))
      }
    })

  private def directClientWithUnansweredRequest(): Setup = {
    val client = new Setup(initialResponseDemand = 0)
    val acceptedId = client.sendRequest("/accepted")
    client.sendRequest("/unanswered")
    client.peer.sendNext(headers(acceptedId, endStream = true, ":status" -> "204"))
    client.finishTransport()

    // The first response must still be available even though the transport has already closed.
    client.responses.request(1)
    val accepted = client.responses.expectNext()
    accepted.status shouldBe StatusCodes.NoContent
    accepted.entity.isKnownEmpty shouldBe true
    client
  }

  private def advanceToDrainDeadline(): Unit = advanceTime(drainTimeout)

  private def advanceTime(duration: FiniteDuration): Unit =
    system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(duration)

  private def readFirstRetainedByte(response: HttpResponse): TestSubscriber.Probe[HttpEntity.ChunkStreamPart] = {
    val chunks = response.entity.asInstanceOf[HttpEntity.Chunked].chunks
      .withAttributes(Attributes.inputBuffer(1, 1)).runWith(TestSink[HttpEntity.ChunkStreamPart]())
    chunks.request(1)
    // The ordinary body is four bytes. A one-byte chunk size and bounded prefetch leave part undrained.
    chunks.expectNext(HttpEntity.Chunk(ByteString("b")))
    chunks
  }

  private def headers(streamId: Int, endStream: Boolean, fields: (String, String)*): ParsedHeadersFrame =
    ParsedHeadersFrame(streamId, endStream, fields, None, None)

  private val settings = {
    val defaults = ClientConnectionSettings(system)
    // Keep the standard initial window in this fixture so unrelated flow-credit frames do not enter the probe.
    defaults.withHttp2Settings(defaults.http2Settings
      .withCompletionTimeout(drainTimeout)
      .withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))
  }

  private def request(path: String): HttpRequest = HttpRequest(uri = s"https://example.invalid$path")

  private def testConnection(clientSettings: ClientConnectionSettings = settings) = {
    val parser = HttpHeaderParser(clientSettings.parserSettings, system.log)
    val transport = Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(Keep.both)
    Http2Blueprint
      .httpLayerClient(parser, clientSettings, system.log)
      .atopMat(Http2Blueprint.clientDemux(clientSettings, parser))(Keep.right)
      .joinMat(transport)(Keep.both)
  }

  // A fused sink which never pulls keeps the completed response queued in the demux itself.
  // The public stream probe can buffer pushed elements independently of test-side demand.
  private def cancellationOnlySink: Sink[Http2SubStream, () => Future[Done]] =
    Sink.fromGraph(new GraphStageWithMaterializedValue[SinkShape[Http2SubStream], () => Future[Done]] {
      private val input = Inlet[Http2SubStream]("cancellationOnlySink.in")
      override val shape: SinkShape[Http2SubStream] = SinkShape(input)

      override def createLogicAndMaterializedValue(attributes: Attributes): (GraphStageLogic, () => Future[Done]) = {
        class Logic extends GraphStageLogic(shape) {
          val stop = getAsyncCallback[Unit](_ => completeStage())
          setHandler(input,
            new InHandler {
              override def onPush(): Unit = failStage(new IllegalStateException("The response sink did not pull"))
            })
        }
        val logic = new Logic
        (logic, () => logic.stop.invokeWithFeedback(()))
      }
    })

  private def expectBodyAndTrailer(response: HttpResponse): Unit = {
    val entity = response.entity.asInstanceOf[HttpEntity.Chunked]
    val chunks = entity.chunks.runWith(TestSink[HttpEntity.ChunkStreamPart]())
    chunks.request(2)
    chunks.expectNext(HttpEntity.Chunk(ByteString("body")))
    chunks.expectNext(HttpEntity.LastChunk(trailer = List(RawHeader("x-check", "complete"))))
    chunks.expectComplete()
  }

  private class Transport(val wire: TestSubscriber.Probe[FrameEvent], val peer: TestPublisher.Probe[FrameEvent]) {
    private def sendInitialSettings(): Unit = {
      wire.request(16)
      wire.expectNext() shouldBe a[SettingsFrame]
      peer.sendNext(SettingsFrame(Nil))
    }

    def start(): Unit = {
      sendInitialSettings()
      wire.expectNext() shouldBe SettingsAckFrame(Nil)
    }

    def startForRequest(path: String): Int = {
      sendInitialSettings()
      // A managed connection is materialized by this request; the settings acknowledgement may follow it.
      val first = wire.expectNext()
      val second = wire.expectNext()
      if (first == SettingsAckFrame(Nil)) expectRequest(path, second, endStream = true)
      else {
        second shouldBe SettingsAckFrame(Nil)
        expectRequest(path, first, endStream = true)
      }
    }

    def expectRequest(path: String, endStream: Boolean = true): Int =
      expectRequest(path, wire.expectNext(), endStream)

    private def expectRequest(path: String, frame: FrameEvent, endStream: Boolean): Int = {
      val request = frame.asInstanceOf[ParsedHeadersFrame]
      request.endStream shouldBe endStream
      request.keyValuePairs should contain(":path" -> path)
      request.streamId
    }

    def sendCompletedBody(streamId: Int): Unit = {
      peer.sendNext(headers(streamId, endStream = false, ":status" -> "200"))
      peer.sendNext(DataFrame(streamId, endStream = false, ByteString("body")))
      peer.sendNext(headers(streamId, endStream = true, "x-check" -> "complete"))
    }
  }

  private class Setup(initialResponseDemand: Int = 16, oneByteEntityChunks: Boolean = false) {
    private val clientSettings =
      if (oneByteEntityChunks) settings.mapHttp2Settings(_.withRequestEntityChunkSize(1)) else settings
    val ((requests, (terminator, (wire, peer))), responses) = TestSource[HttpRequest]()
      .viaMat(testConnection(clientSettings))(Keep.both)
      .toMat(TestSink[HttpResponse]())(Keep.both)
      .run()
    private val transport = new Transport(wire, peer)

    if (initialResponseDemand > 0) responses.request(initialResponseDemand)
    transport.start()

    def sendRequest(path: String): Int = sendRequest(request(path), endStream = true)

    def sendRequest(req: HttpRequest, endStream: Boolean): Int = {
      requests.sendNext(req)
      transport.expectRequest(req.uri.path.toString, endStream)
    }

    def sendCompletedBody(streamId: Int): Unit = transport.sendCompletedBody(streamId)

    def receiveCompletedResponse(): HttpResponse = {
      val streamId = sendRequest("/complete")
      sendCompletedBody(streamId)
      val response = responses.expectNext()
      response.status shouldBe StatusCodes.OK
      response
    }

    def terminate(deadline: FiniteDuration): Future[Http.HttpTerminated] =
      terminator.terminate(deadline)(system.dispatcher)

    def finishTransport(): Unit = {
      peer.sendComplete()
      requests.expectCancellation()
      wire.expectComplete()
    }

    def finishReading(): Unit = {
      finishTransport()
      responses.expectComplete()
    }
  }
}
