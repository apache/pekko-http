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

import scala.concurrent.{ Await, Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.http.impl.engine.http2.FrameEvent.{
  DataFrame,
  GoAwayFrame,
  ParsedHeadersFrame,
  SettingsAckFrame,
  SettingsFrame
}
import pekko.http.impl.engine.http2.client.PersistentConnection
import pekko.http.impl.engine.parsing.HttpHeaderParser
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.Http.OutgoingConnection
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpMethods, HttpRequest, HttpResponse, StatusCodes, Uri }
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.{ Attributes, Inlet, SinkShape }
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source }
import pekko.stream.stage.{ GraphStageLogic, GraphStageWithMaterializedValue, InHandler }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.testkit.{ ExplicitlyTriggeredScheduler, TestProbe }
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
      val connection = Http2Blueprint.clientDemux(settings.http2Settings, parser).joinMat(transportFlow)(Keep.right)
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
      val (requests, responses) = managedClient(connections)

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

  "An HTTP/2 client receiving graceful GOAWAY" should {
    "not open a queued request after a GOAWAY advertising the maximum last-stream identifier" in
    assertAllStagesStopped {
      // The upload is materialized, but the initial request HEADERS have not been handed to the transport.
      val client = new Setup(initialWireDemand = 2)
      val upload = TestPublisher.probe[ByteString]()
      client.requests.sendNext(request("/queued").withMethod(HttpMethods.POST).withEntity(
        HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
      val subscription = upload.expectSubscription()
      client.peer.sendNext(retire(Int.MaxValue))
      client.requests.expectCancellation()
      subscription.expectCancellation()
      client.wire.request(1)
      client.wire.expectComplete()
      client.responses.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
    }

    "release a cancelled upload without interrupting its accepted sibling" in assertAllStagesStopped {
      val client = new Setup
      val upload = TestPublisher.probe[ByteString]()
      client.requests.sendNext(request("/cancel").withMethod(HttpMethods.POST).withEntity(
        HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
      val opening = client.wire.expectNext().asInstanceOf[ParsedHeadersFrame]
      val subscription = upload.expectSubscription()
      val sibling = client.sendRequest("/sibling")
      client.peer.sendNext(retire(sibling))
      client.requests.expectCancellation()
      client.peer.sendNext(headers(opening.streamId, endStream = false, ":status" -> "200"))
      val entity = client.responses.expectNext().entity
      val body = entity.dataBytes.runWith(TestSink[ByteString]())
      body.cancel()
      client.wire.expectNext() shouldBe FrameEvent.RstStreamFrame(opening.streamId, Http2Protocol.ErrorCode.CANCEL)
      subscription.expectCancellation()

      client.peer.sendNext(headers(sibling, endStream = true, ":status" -> "204"))
      client.responses.expectNext().status shouldBe StatusCodes.NoContent
      client.responses.expectComplete()
      client.wire.expectComplete()
    }

    "finish an accepted upload, including trailers, after delivering its response" in assertAllStagesStopped {
      val client = new Setup
      val upload = TestPublisher.probe[HttpEntity.ChunkStreamPart]()
      client.requests.sendNext(request("/upload").withMethod(HttpMethods.POST).withEntity(
        HttpEntity.Chunked(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
      val opening = client.wire.expectNext().asInstanceOf[ParsedHeadersFrame]
      opening.endStream shouldBe false
      opening.keyValuePairs should contain(":path" -> "/upload")
      client.peer.sendNext(retire(Int.MaxValue))
      client.requests.expectCancellation()

      client.peer.sendNext(headers(opening.streamId, endStream = true, ":status" -> "204"))
      client.responses.expectNext().status shouldBe StatusCodes.NoContent
      client.responses.expectComplete()
      upload.sendNext(HttpEntity.Chunk(ByteString("body")))
      client.wire.expectNext() shouldBe DataFrame(opening.streamId, endStream = false, ByteString("body"))
      upload.sendNext(HttpEntity.LastChunk(trailer = List(RawHeader("x-upload", "complete"))))
      upload.sendComplete()
      val trailers = client.wire.expectNext().asInstanceOf[ParsedHeadersFrame]
      trailers.streamId shouldBe opening.streamId
      trailers.endStream shouldBe true
      trailers.keyValuePairs should contain("x-upload" -> "complete")
      client.wire.expectComplete()
    }

    "send the first buffered request on a replacement when the peer retires during connection setup" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val firstConnected = Promise[OutgoingConnection]()
      val initial = new java.util.concurrent.atomic.AtomicBoolean(true)
      // This spec uses a manual scheduler. Exercise the no-backoff path without advancing unrelated timers.
      val withoutBackoff = settings.mapHttp2Settings(_.withBaseConnectionBackoff(Duration.Zero))
      val (requests, responses) = managedClient(connections,
        established =>
          if (initial.getAndSet(false)) firstConnected.future else Future.successful(established),
        withoutBackoff)

      responses.request(1)
      requests.sendNext(request("/first"))
      val first = connections.expectMsgType[Transport]
      first.start()
      first.peer.sendNext(retire(0))

      val replacement = connections.expectMsgType[Transport]
      val firstId = replacement.startForRequest("/first")
      // Completing the retired attempt late must not replace the live connection.
      val address = new InetSocketAddress("127.0.0.1", 0)
      firstConnected.success(OutgoingConnection(address, address))
      replacement.peer.sendNext(headers(firstId, endStream = true, ":status" -> "204"))
      responses.expectNext().status shouldBe StatusCodes.NoContent

      requests.sendComplete()
      responses.expectComplete()
      replacement.wire.expectComplete()
      first.wire.expectComplete()
    }

    "finish the old accepted upload after the managed replacement has completed its own request" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val (requests, responses) = managedClient(connections)

      responses.request(2)
      val upload = TestPublisher.probe[HttpEntity.ChunkStreamPart]()
      requests.sendNext(request("/old-upload").withMethod(HttpMethods.POST).withEntity(
        HttpEntity.Chunked(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
      val first = connections.expectMsgType[Transport]
      val oldId = first.startForRequest("/old-upload", endStream = false)
      upload.sendNext(HttpEntity.Chunk(ByteString("first")))
      first.wire.expectNext() shouldBe DataFrame(oldId, endStream = false, ByteString("first"))
      first.peer.sendNext(retire(oldId))
      first.peer.sendNext(headers(oldId, endStream = true, ":status" -> "201"))
      responses.expectNext().status shouldBe StatusCodes.Created

      requests.sendNext(request("/replacement"))
      val second = connections.expectMsgType[Transport]
      val fresh = second.startForRequest("/replacement")
      second.peer.sendNext(headers(fresh, endStream = true, ":status" -> "204"))
      responses.expectNext().status shouldBe StatusCodes.NoContent
      requests.sendComplete()
      responses.expectComplete()
      second.wire.expectComplete()

      upload.sendNext(HttpEntity.Chunk(ByteString("tail")))
      first.wire.expectNext() shouldBe DataFrame(oldId, endStream = false, ByteString("tail"))
      upload.sendNext(HttpEntity.LastChunk(trailer = List(RawHeader("x-upload", "complete"))))
      upload.sendComplete()
      val trailers = first.wire.expectNext().asInstanceOf[ParsedHeadersFrame]
      trailers.streamId shouldBe oldId
      trailers.endStream shouldBe true
      trailers.keyValuePairs should contain("x-upload" -> "complete")
      first.wire.expectComplete()
    }

    "close an old connection with an unfinished application upload at the retirement deadline" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val (requests, responses) = managedClient(connections)

      responses.request(3)
      val upload = TestPublisher.probe[HttpEntity.ChunkStreamPart]()
      requests.sendNext(request("/old-upload").withMethod(HttpMethods.POST).withEntity(
        HttpEntity.Chunked(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
      val first = connections.expectMsgType[Transport]
      val oldId = first.startForRequest("/old-upload", endStream = false)
      first.peer.sendNext(retire(oldId))
      first.peer.sendNext(headers(oldId, endStream = true, ":status" -> "201"))
      responses.expectNext().status shouldBe StatusCodes.Created

      requests.sendNext(request("/replacement"))
      val second = connections.expectMsgType[Transport]
      val fresh = second.startForRequest("/replacement")
      second.peer.sendNext(headers(fresh, endStream = true, ":status" -> "204"))
      responses.expectNext().status shouldBe StatusCodes.NoContent

      // The old connection still accepts data from the original application source until its deadline.
      upload.sendNext(HttpEntity.Chunk(ByteString("body")))
      first.wire.expectNext() shouldBe DataFrame(oldId, endStream = false, ByteString("body"))
      advanceToDrainDeadline()
      upload.expectCancellation()
      first.wire.expectComplete()
      first.peer.expectCancellation()

      requests.sendNext(request("/still-open"))
      val next = second.expectRequest("/still-open")
      second.peer.sendNext(headers(next, endStream = true, ":status" -> "204"))
      responses.expectNext().status shouldBe StatusCodes.NoContent
      requests.sendComplete()
      responses.expectComplete()
      second.wire.expectComplete()
    }

    "deliver accepted responses and reconnect for a fresh request without replaying a dispatched sibling" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val (requests, responses) = managedClient(connections)

      responses.request(3)
      requests.sendNext(request("/accepted"))
      val first = connections.expectMsgType[Transport]
      val accepted = first.startForRequest("/accepted")
      requests.sendNext(request("/not-processed"))
      first.expectRequest("/not-processed") should be > accepted
      first.peer.sendNext(retire(Int.MaxValue))
      first.peer.sendNext(retire(accepted))
      first.peer.sendNext(headers(accepted, endStream = false, ":status" -> "200"))
      val response = responses.expectNext()
      response.status shouldBe StatusCodes.OK
      // The accepted response is still in flight. A fresh request must wait for a replacement connection.
      requests.sendNext(request("/fresh"))
      first.peer.sendNext(DataFrame(accepted, endStream = false, ByteString("body")))
      first.peer.sendNext(headers(accepted, endStream = true, "x-check" -> "complete"))
      responses.expectNext().status shouldBe StatusCodes.BadGateway
      first.wire.expectComplete()

      val second = connections.expectMsgType[Transport]
      val fresh = second.startForRequest("/fresh")
      second.peer.sendNext(headers(fresh, endStream = true, ":status" -> "204"))
      responses.expectNext().status shouldBe StatusCodes.NoContent
      requests.sendComplete()
      responses.expectComplete()
      second.wire.expectComplete()
      expectBodyAndTrailer(response)
    }
  }

  private def retire(lastStreamId: Int): GoAwayFrame =
    GoAwayFrame(lastStreamId, Http2Protocol.ErrorCode.NO_ERROR, ByteString.empty)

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
      .atopMat(Http2Blueprint.clientDemux(clientSettings.http2Settings, parser))(Keep.right)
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

  private def managedClient(
      connections: TestProbe,
      connect: OutgoingConnection => Future[OutgoingConnection] = c => Future.successful(c),
      clientSettings: ClientConnectionSettings = settings) = {
    val addresses = new InetSocketAddress("127.0.0.1", 0)
    val connection = testConnection(clientSettings).mapMaterializedValue {
      case (_, (wire, peer)) =>
        connections.ref ! new Transport(wire, peer)
        connect(OutgoingConnection(addresses, addresses))
    }
    TestSource[HttpRequest]()
      .via(PersistentConnection.managedConnection(connection, clientSettings.http2Settings))
      .toMat(TestSink[HttpResponse]())(Keep.both)
      .run()
  }

  private def expectBodyAndTrailer(response: HttpResponse): Unit = {
    val entity = response.entity.asInstanceOf[HttpEntity.Chunked]
    val chunks = entity.chunks.runWith(TestSink[HttpEntity.ChunkStreamPart]())
    chunks.request(2)
    chunks.expectNext(HttpEntity.Chunk(ByteString("body")))
    chunks.expectNext(HttpEntity.LastChunk(trailer = List(RawHeader("x-check", "complete"))))
    chunks.expectComplete()
  }

  private class Transport(val wire: TestSubscriber.Probe[FrameEvent], val peer: TestPublisher.Probe[FrameEvent]) {
    private def sendInitialSettings(demand: Int = 16): Unit = {
      wire.request(demand.toLong)
      wire.expectNext() shouldBe a[SettingsFrame]
      peer.sendNext(SettingsFrame(Nil))
    }

    def start(demand: Int = 16): Unit = {
      sendInitialSettings(demand)
      wire.expectNext() shouldBe SettingsAckFrame(Nil)
    }

    def startForRequest(path: String, endStream: Boolean = true): Int = {
      sendInitialSettings()
      // A managed connection is materialized by this request; the settings acknowledgement may follow it.
      val first = wire.expectNext()
      val second = wire.expectNext()
      if (first == SettingsAckFrame(Nil)) expectRequest(path, second, endStream)
      else {
        second shouldBe SettingsAckFrame(Nil)
        expectRequest(path, first, endStream)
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

  private class Setup(
      initialResponseDemand: Int = 16,
      oneByteEntityChunks: Boolean = false,
      initialWireDemand: Int = 16) {
    private val clientSettings =
      if (oneByteEntityChunks) settings.mapHttp2Settings(_.withRequestEntityChunkSize(1)) else settings
    val ((requests, (terminator, (wire, peer))), responses) = TestSource[HttpRequest]()
      .viaMat(testConnection(clientSettings))(Keep.both)
      .toMat(TestSink[HttpResponse]())(Keep.both)
      .run()
    private val transport = new Transport(wire, peer)

    if (initialResponseDemand > 0) responses.request(initialResponseDemand)
    transport.start(initialWireDemand)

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
