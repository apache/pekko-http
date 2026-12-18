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
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.{ Await, ExecutionContext, Future, Promise }
import scala.concurrent.duration._
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.Done
import pekko.actor.ActorSystem
import pekko.http.impl.engine.http2.FrameEvent.{
  DataFrame,
  GoAwayFrame,
  ParsedHeadersFrame,
  PingFrame,
  Setting,
  SettingsAckFrame,
  SettingsFrame,
  WindowUpdateFrame
}
import pekko.http.impl.engine.http2.Http2Protocol.{ ErrorCode, SettingIdentifier }
import pekko.http.impl.engine.http2.client.PersistentConnection
import pekko.http.impl.engine.parsing.HttpHeaderParser
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.{ ClientTransport, Http }
import pekko.http.scaladsl.Http.OutgoingConnection
import pekko.http.scaladsl.model.{
  AttributeKey,
  AttributeKeys,
  ContentTypes,
  EarlyHints,
  EarlyHintsObserver,
  HttpEntity,
  HttpMethods,
  HttpProtocols,
  HttpRequest,
  HttpResponse,
  SimpleRequestResponseAttribute,
  StatusCodes,
  Trailer,
  Uri
}
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.http.scaladsl.model.http2.{ GoAwayExcludedStreamException, GoAwayUncertainStreamException }
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.{ Attributes, FlowShape, Inlet, Outlet, SinkShape }
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source, Tcp }
import pekko.stream.stage.{ GraphStageLogic, GraphStageWithMaterializedValue, InHandler, OutHandler }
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
      expectDrainDeadlineFailure(chunks)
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
      expectDrainDeadlineFailure(chunks)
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
      expectDrainDeadlineFailure(chunks)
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

    "keep a retained entity when the request source completes during a delayed cancellation" in
    assertAllStagesStopped {
      val ((requests, (_, (wire, peer))), responses) = TestSource[HttpRequest]()
        .viaMat(testConnection().addAttributes(Http.cancellationStrategyAttributeForDelay(1.minute)))(Keep.both)
        .toMat(TestSink[HttpResponse]())(Keep.both).run()
      val transport = new Transport(wire, peer)
      responses.request(2)
      transport.start()
      requests.sendNext(request("/complete"))
      transport.sendCompletedBody(transport.expectRequest("/complete"))
      val response = responses.expectNext()
      peer.sendComplete()
      wire.expectComplete()
      responses.expectComplete()
      requests.sendComplete()
      expectBodyAndTrailer(response)
    }

    // Without a cancellation delay the request source is closed when the peer closes, and the responses end at once.
    for ((how, endRequests) <- Seq[(String, TestPublisher.Probe[Http2SubStream] => Unit)](
        "completes" -> (_.sendComplete()),
        "fails" -> (_.sendError(new RuntimeException("request source failed"))))) {
      s"end the responses when the request source $how during a delayed cancellation and a response waits for demand" in
      assertAllStagesStopped {
        val parser = HttpHeaderParser(settings.parserSettings, system.log)
        val transportFlow = Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(Keep.both)
        val connection = Http2Blueprint.clientDemux(settings, parser).joinMat(transportFlow)(Keep.right)
          .addAttributes(Http.cancellationStrategyAttributeForDelay(1.minute))
        val ((requests, (wire, peer)), responses) = TestSource[Http2SubStream]()
          .viaMat(connection)(Keep.both)
          .toMat(TestSink[Http2SubStream]())(Keep.both)
          .run()
        val transport = new Transport(wire, peer)
        transport.start()
        val render = new RequestRendering(settings, system.log, "", Uri.Authority.Empty)
        requests.sendNext(render(request("/answered")))
        peer.sendNext(headers(transport.expectRequest("/answered"), endStream = true, ":status" -> "204"))
        // demand for the one response only: it is delivered, and no further pull follows that could end the responses
        responses.request(1)
        responses.expectNext()

        peer.sendComplete()
        wire.expectComplete()
        // the request source is still open, so an application that is coupled to the responses is not cut off yet
        responses.expectNoMessage(100.millis)
        endRequests(requests)
        // neither the cancellation delay nor the drain deadline has passed: the scheduler of this spec does not advance
        responses.expectComplete()
      }
    }

    "keep buffered responses when the peer closes during a delayed cancellation" in assertAllStagesStopped {
      val ((requests, (_, (wire, peer))), responses) = TestSource[HttpRequest]()
        .viaMat(testConnection().addAttributes(Http.cancellationStrategyAttributeForDelay(1.minute)))(Keep.both)
        .toMat(TestSink[HttpResponse]())(Keep.both).run()
      val transport = new Transport(wire, peer)
      transport.start()
      val ids = (1 to 3).map { i =>
        requests.sendNext(request("/r" + i))
        transport.expectRequest("/r" + i)
      }
      requests.sendComplete()
      ids.foreach(id => peer.sendNext(headers(id, endStream = true, ":status" -> "204")))
      wire.expectComplete()
      peer.sendComplete()
      responses.request(4)
      (1 to 3).foreach(_ => responses.expectNext().status shouldBe StatusCodes.NoContent)
      responses.expectComplete()
    }

    "keep a retained entity of a managed connection during a delayed cancellation" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val addresses = new InetSocketAddress("127.0.0.1", 0)
      val connection = testConnection().addAttributes(Http.cancellationStrategyAttributeForDelay(1.minute))
        .mapMaterializedValue {
          case (_, (wire, peer)) =>
            connections.ref ! new Transport(wire, peer)
            Future.successful(OutgoingConnection(addresses, addresses))
        }
      val (requests, responses) = TestSource[HttpRequest]()
        .via(PersistentConnection.managedConnection(connection, settings.http2Settings))
        .toMat(TestSink[HttpResponse]())(Keep.both)
        .run()
      responses.request(2)
      requests.sendNext(request("/complete"))
      val first = connections.expectMsgType[Transport]
      first.sendCompletedBody(first.startForRequest("/complete"))
      val response = responses.expectNext()
      first.peer.sendComplete()
      first.wire.expectComplete()
      expectBodyAndTrailer(response)
      requests.sendComplete()
      responses.expectComplete()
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
      subscription.expectCancellation()
      client.wire.request(1)
      expectReciprocalGoAwayBeforeClose(client.wire)
      client.responses.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
      client.requests.expectCancellation()
    }

    "complete a reset admitted GET with a generated 503 response and finish draining an accepted sibling" in
    assertAllStagesStopped {
      val client = new Setup
      val accepted = client.sendRequest("/accepted")
      val refused = client.sendRequest("/refused")
      client.peer.sendNext(retire(refused))
      client.peer.sendNext(headers(accepted, endStream = true, ":status" -> "200"))
      client.peer.sendNext(FrameEvent.RstStreamFrame(refused, Http2Protocol.ErrorCode.REFUSED_STREAM))

      client.responses.expectNext().status shouldBe StatusCodes.OK
      val resetResponse = client.responses.expectNext()
      resetResponse.status shouldBe StatusCodes.ServiceUnavailable
      resetResponse.entity.dataBytes.runWith(TestSink[ByteString]()).request(1).expectError() match {
        case ex: pekko.http.scaladsl.model.http2.PeerClosedStreamException =>
          ex.streamId shouldBe refused
          ex.numericErrorCode shouldBe Http2Protocol.ErrorCode.REFUSED_STREAM.id
        case other => fail(s"Unexpected entity failure: $other")
      }
      client.responses.expectComplete()
      expectReciprocalGoAwayBeforeClose(client.wire)
      client.requests.expectCancellation()
    }

    "fail a direct connection after draining an accepted sibling when an admitted upload fails before headers during retirement" in
    assertAllStagesStopped {
      val client = new Setup
      val accepted = client.sendRequest("/accepted")
      val upload = TestPublisher.probe[ByteString]()
      val uploadFailure = new RuntimeException("boom during retiring upload") with scala.util.control.NoStackTrace
      client.requests.sendNext(request("/upload").withMethod(HttpMethods.POST).withEntity(
        HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
      val failingId = client.wire.expectNext().asInstanceOf[ParsedHeadersFrame].streamId
      val subscription = upload.expectSubscription()

      client.peer.sendNext(retire(failingId))
      client.peer.sendNext(headers(accepted, endStream = true, ":status" -> "200"))
      pekko.testkit.EventFilter.error(pattern = s"Substream $failingId failed with.*", occurrences = 1).intercept {
        subscription.sendError(uploadFailure)
        client.wire.expectNext() shouldBe FrameEvent.RstStreamFrame(failingId, Http2Protocol.ErrorCode.INTERNAL_ERROR)
      }

      client.responses.expectNext().status shouldBe StatusCodes.OK
      expectReciprocalGoAwayBeforeClose(client.wire)
      client.responses.expectError() shouldBe theSameInstanceAs(uploadFailure)
      client.requests.expectCancellation()
    }

    "isolate pre-header peer resets and upload failures per request on a retiring result-aware connection" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val (requests, results) = TestSource[(HttpRequest, String)]()
        .via(publicHttp2Connection(connections).http2WithPriorKnowledgeAndResult[String]())
        .toMat(TestSink[(scala.util.Try[HttpResponse], String)]())(Keep.both)
        .run()
      val upload = TestPublisher.probe[ByteString]()
      val uploadFailure = new RuntimeException("result-aware retiring upload boom") with scala.util.control.NoStackTrace

      try {
        results.request(4)
        requests.sendNext(HttpRequest(uri = "http://example.invalid/accepted") -> "accepted")
        val transport = connections.expectMsgType[Transport]
        val acceptedId = transport.startForRequest("/accepted")

        requests.sendNext(HttpRequest(uri = "http://example.invalid/refused") -> "refused")
        val refusedId = transport.expectRequest("/refused")

        requests.sendNext(HttpRequest(
          method = HttpMethods.POST,
          uri = "http://example.invalid/upload",
          entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))) -> "upload")
        val uploadFrame = transport.wire.expectNext().asInstanceOf[ParsedHeadersFrame]
        val uploadId = uploadFrame.streamId
        val subscription = upload.expectSubscription()

        transport.peer.sendNext(retire(uploadId))
        transport.peer.sendNext(headers(acceptedId, endStream = true, ":status" -> "200"))
        transport.peer.sendNext(FrameEvent.RstStreamFrame(refusedId, Http2Protocol.ErrorCode.REFUSED_STREAM))
        pekko.testkit.EventFilter.error(pattern = s"Substream $uploadId failed with.*", occurrences = 1).intercept {
          subscription.sendError(uploadFailure)
          transport.wire.expectNext() shouldBe
          FrameEvent.RstStreamFrame(uploadId, Http2Protocol.ErrorCode.INTERNAL_ERROR)
        }

        val outcomes = (1 to 3).map(_ => results.expectNext()).toMap.map { case (outcome, ctx) => ctx -> outcome }
        outcomes("accepted").get.status shouldBe StatusCodes.OK
        outcomes("refused").failed.get match {
          case ex: pekko.http.scaladsl.model.http2.PeerClosedStreamException =>
            ex.streamId shouldBe refusedId
            ex.numericErrorCode shouldBe Http2Protocol.ErrorCode.REFUSED_STREAM.id
          case other => fail(s"Unexpected reset outcome: $other")
        }
        outcomes("upload").failed.get shouldBe theSameInstanceAs(uploadFailure)

        expectReciprocalGoAwayBeforeClose(transport.wire)
        results.expectComplete()
        requests.expectCancellation()
      } finally {
        requests.sendComplete()
        results.cancel()
      }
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
      client.peer.sendNext(headers(opening.streamId, endStream = false, ":status" -> "200"))
      val entity = client.responses.expectNext().entity
      val body = entity.dataBytes.runWith(TestSink[ByteString]())
      body.cancel()
      client.wire.expectNext() shouldBe FrameEvent.RstStreamFrame(opening.streamId, Http2Protocol.ErrorCode.CANCEL)
      subscription.expectCancellation()

      client.peer.sendNext(headers(sibling, endStream = true, ":status" -> "204"))
      client.responses.expectNext().status shouldBe StatusCodes.NoContent
      client.responses.expectComplete()
      expectReciprocalGoAwayBeforeClose(client.wire)
      client.requests.expectCancellation()
    }

    "release a partially consumed response without a second reset during peer retirement" in assertAllStagesStopped {
      val client = new Setup(oneByteEntityChunks = true)
      val upload = TestPublisher.probe[ByteString]()
      val req = request("/upload").withMethod(HttpMethods.POST).withEntity(
        HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
      val id = client.sendRequest(req, endStream = false)
      upload.expectRequest()
      val sibling = client.sendRequest("/sibling")
      client.peer.sendNext(retire(sibling))
      client.peer.sendNext(headers(id, endStream = false, ":status" -> "200"))
      val response = client.responses.expectNext()
      response.status shouldBe StatusCodes.OK

      // Finish the response and stop the upload (RFC 9113, section 8.1) before the caller reads the body.
      val part = ByteString(Array.fill(12 * 1024)('b'.toByte))
      client.peer.sendNext(DataFrame(id, endStream = false, part))
      client.peer.sendNext(DataFrame(id, endStream = false, part))
      client.peer.sendNext(DataFrame(id, endStream = true, part))
      client.peer.sendNext(FrameEvent.RstStreamFrame(id, Http2Protocol.ErrorCode.NO_ERROR))
      upload.expectCancellation()

      // Keep a sibling open so a redundant CANCEL cannot be hidden by the writer closing.
      readFirstRetainedByte(response).cancel()
      client.wire.expectNext() shouldBe WindowUpdateFrame(0, 3 * part.size)
      client.peer.sendNext(headers(sibling, endStream = true, ":status" -> "204"))
      client.responses.expectNext().status shouldBe StatusCodes.NoContent
      client.responses.expectComplete()
      expectReciprocalGoAwayBeforeClose(client.wire)
      client.requests.expectCancellation()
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
      expectReciprocalGoAwayBeforeClose(client.wire)
      client.requests.expectCancellation()
    }

    "finish a flow-controlled upload after the response stream completes during peer retirement" in
    assertAllStagesStopped {
      val client = new Setup
      val window = List(Setting(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, 4))
      client.peer.sendNext(SettingsFrame(window))
      client.wire.expectNext() shouldBe SettingsAckFrame(window)

      val upload = request("/credit").withMethod(HttpMethods.POST)
        .withEntity(HttpEntity(ContentTypes.`application/octet-stream`, ByteString("part-two")))
        .addAttribute(AttributeKeys.trailer, Trailer(RawHeader("x-upload", "complete")))
      val id = client.sendRequest(upload, endStream = false)
      client.wire.expectNext() shouldBe DataFrame(id, endStream = false, ByteString("part"))

      client.peer.sendNext(retire(id))
      client.peer.sendNext(headers(id, endStream = true, ":status" -> "204"))
      client.responses.expectNext().status shouldBe StatusCodes.NoContent
      client.responses.expectComplete()

      // The response is complete, but the request still needs credit for its remaining DATA before the trailer.
      client.peer.sendNext(WindowUpdateFrame(id, 4))
      client.wire.expectNext() shouldBe DataFrame(id, endStream = false, ByteString("-two"))
      val trailers = client.wire.expectNext().asInstanceOf[ParsedHeadersFrame]
      trailers.streamId shouldBe id
      trailers.endStream shouldBe true
      trailers.keyValuePairs should contain("x-upload" -> "complete")
      expectReciprocalGoAwayBeforeClose(client.wire)
      client.requests.expectCancellation()
    }

    "deliver an accepted response and send reciprocal GOAWAY before TCP EOF" in assertAllStagesStopped {
      val host = "127.0.0.1"
      val peer = Promise[Transport]()
      val binding = Await.result(Tcp().bind(host, 0, halfClose = true).to(Sink.foreach { connection =>
          val _ = peer.trySuccess(connection.handleWith(decodedPeer(settings)))
        }).run(), 3.seconds)
      val clientSettings =
        settings.mapHttp2Settings(_.withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))
      val client = Http().connectionTo(host).toPort(binding.localAddress.getPort)
        .withClientConnectionSettings(clientSettings).http2WithPriorKnowledge()
      val (requests, responses) = TestSource[HttpRequest]().via(client).toMat(TestSink[HttpResponse]())(Keep.both).run()
      try {
        responses.request(1)
        requests.sendNext(HttpRequest(uri = "/tcp-drain"))
        val transport = Await.result(peer.future, 3.seconds)
        try {
          val id = transport.startForRequest("/tcp-drain")
          transport.peer.sendNext(retire(id))
          transport.peer.sendNext(headers(id, endStream = false, ":status" -> "200"))
          val response = responses.expectNext()
          response.status shouldBe StatusCodes.OK
          val body = response.entity.dataBytes.runWith(TestSink[ByteString]())
          body.request(1)
          val payload = ByteString("accepted")
          transport.peer.sendNext(DataFrame(id, endStream = true, payload))
          body.expectNext(payload)
          body.expectComplete()
          // The body and the frame are observed independently; only GOAWAY-before-EOF is a wire ordering.
          // Keep the peer writable so EOF comes from the client rather than the fixture.
          expectReciprocalGoAwayBeforeClose(transport.wire)
          responses.expectComplete()
        } finally transport.peer.sendComplete()
      } finally {
        requests.sendComplete()
        responses.cancel()
        val _ = Await.result(binding.unbind(), 3.seconds)
      }
    }

    "drain a coupled direct response during graceful retirement without an unanswered request" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val association = SimpleRequestResponseAttribute("coupled-headers")
      val requestId = AttributeKey[SimpleRequestResponseAttribute[String]]("coupled-request-id")
      val request = HttpRequest(uri = "http://example.invalid/coupled").addAttribute(requestId, association)
      val finalHeaders = Promise[HttpResponse]()
      val consumeBody = Promise[Unit]()
      val responseSink = Flow[HttpResponse].flatMapConcat { response =>
        finalHeaders.trySuccess(response) shouldBe true
        Source.futureSource(consumeBody.future.map(_ => response.entity.dataBytes)(ExecutionContext.parasitic))
      }.toMat(TestSink[ByteString]())(Keep.right)
      // Keep the request side open. Cancelling it prematurely would also terminate this real coupled consumer.
      val application = Flow.fromSinkAndSourceCoupledMat(responseSink, TestSource[HttpRequest]())(Keep.both)
      val (body, requests) =
        publicHttp2Connection(connections).http2WithPriorKnowledge().joinMat(application)(Keep.right).run()
      body.request(1)
      requests.sendNext(request)
      val transport = connections.expectMsgType[Transport]
      val streamId = transport.startForRequest("/coupled")
      transport.peer.sendNext(retire(streamId))
      transport.peer.sendNext(headers(streamId, endStream = false, ":status" -> "200"))

      // The adapter gets a request-correlated final response, not a connection retirement notification.
      val response = Await.result(finalHeaders.future, 3.seconds)
      response.attribute(requestId) shouldBe Some(association)
      response.status shouldBe StatusCodes.OK
      response.protocol shouldBe HttpProtocols.`HTTP/2.0`

      val lateEntityMaterializations = new AtomicInteger()
      // One request may already have been pulled when the connection stopped admitting streams.
      val unadmittedEntity = TestPublisher.probe[ByteString]()
      val entity = Source.fromPublisher(unadmittedEntity).mapMaterializedValue { materialized =>
        val _ = lateEntityMaterializations.incrementAndGet()
        materialized
      }
      requests.sendNext(HttpRequest(
        method = HttpMethods.POST,
        uri = "http://example.invalid/not-admitted",
        entity = HttpEntity(ContentTypes.`application/octet-stream`, entity)))
      unadmittedEntity.expectSubscription().expectCancellation()

      transport.peer.sendNext(DataFrame(streamId, endStream = true, ByteString("accepted body")))
      expectReciprocalGoAwayBeforeClose(transport.wire)

      // The wire has drained, but this entity has not even been materialized yet.
      val _ = consumeBody.success(())
      body.expectNext(ByteString("accepted body"))
      body.request(1)
      body.expectComplete()
      lateEntityMaterializations.get() shouldBe 1
    }

    "let a coupled application read the last response after the wire has drained" in assertAllStagesStopped {
      val connections = TestProbe()
      // Cancelling the requests would also stop the consumer of the responses.
      val application =
        Flow.fromSinkAndSourceCoupledMat(TestSink[HttpResponse](), TestSource[HttpRequest]())(Keep.both)
      val (responses, requests) =
        publicHttp2Connection(connections).http2WithPriorKnowledge().joinMat(application)(Keep.right).run()
      requests.sendNext(HttpRequest(uri = "http://example.invalid/coupled"))
      val transport = connections.expectMsgType[Transport]
      val streamId = transport.startForRequest("/coupled")
      transport.peer.sendNext(retire(streamId))
      transport.peer.sendNext(headers(streamId, endStream = true, ":status" -> "204"))
      expectReciprocalGoAwayBeforeClose(transport.wire)

      responses.requestNext().status shouldBe StatusCodes.NoContent
      responses.expectComplete()
      requests.expectCancellation()
    }

    for (inTime <- Seq(true, false)) {
      val when = if (inTime) "at once" else "after the drain deadline"
      s"complete normally when the last response is read $when" in assertAllStagesStopped {
        val client = new Setup(initialResponseDemand = 1)
        val firstId = client.sendRequest("/first")
        val lastId = client.sendRequest("/last")
        client.peer.sendNext(retire(lastId))
        client.peer.sendNext(headers(firstId, endStream = true, ":status" -> "204"))
        client.responses.expectNext().status shouldBe StatusCodes.NoContent
        client.peer.sendNext(headers(lastId, endStream = true, ":status" -> "202"))
        expectReciprocalGoAwayBeforeClose(client.wire)

        if (!inTime) {
          advanceToDrainDeadline()
          client.requests.expectCancellation()
        }
        client.responses.requestNext().status shouldBe StatusCodes.Accepted
        client.responses.expectComplete()
        if (inTime) client.requests.expectCancellation()
      }
    }

    for (excluded <- Seq(true, false)) {
      val boundary = if (excluded) "beyond the processing boundary" else "within the boundary at clean EOF"
      s"keep the streamed response and report only its unanswered sibling $boundary" in assertAllStagesStopped {
        type Result = (Try[HttpResponse], AnyRef)
        val connections = TestProbe()
        val accepted = new Object
        val unanswered = new Object
        val anotherUnanswered = new Object
        val finalHeaders = Promise[(HttpResponse, AnyRef)]()
        val consumeBody = Promise[Unit]()
        val bodyDone = Promise[Done]()
        val failures = TestProbe()
        val consume = Flow[Result].flatMapConcat {
          case (Success(response), context) =>
            finalHeaders.trySuccess((response, context)) shouldBe true
            Source.futureSource(consumeBody.future.map { _ =>
              response.entity.dataBytes.watchTermination { (_, ended) =>
                val _ = bodyDone.completeWith(ended)
              }
            }(ExecutionContext.parasitic))
          case (Failure(cause), context) =>
            failures.ref ! ((cause, context))
            Source.empty[ByteString]
        }.toMat(TestSink[ByteString]())(Keep.right)
        // An input cancellation would also cut off this real coupled response consumer.
        val resultSink = oneResultAtATime[Result].toMat(consume)(Keep.both)
        val application = Flow.fromSinkAndSourceCoupledMat(resultSink, TestSource[(HttpRequest, AnyRef)]())(Keep.both)
        val ((allowNext, body), requests) =
          publicHttp2Connection(connections).http2WithPriorKnowledgeAndResult[AnyRef]()
            .joinMat(application)(Keep.right).run()

        body.request(2)
        allowNext()
        requests.sendNext((HttpRequest(uri = "http://example.invalid/accepted"), accepted))
        val transport = connections.expectMsgType[Transport]
        val first = transport.startForRequest("/accepted")
        requests.sendNext((HttpRequest(uri = "http://example.invalid/unanswered"), unanswered))
        val second = transport.expectRequest("/unanswered")
        second should be > first
        requests.sendNext((HttpRequest(uri = "http://example.invalid/also-unanswered"), anotherUnanswered))
        val third = transport.expectRequest("/also-unanswered")
        third should be > second

        // A genuine upstream 502 has headers and an entity, unlike an unanswered request.
        transport.peer.sendNext(headers(first, endStream = false, ":status" -> "502", "x-origin" -> "upstream"))
        val (response, context) = Await.result(finalHeaders.future, 3.seconds)
        context shouldBe theSameInstanceAs(accepted)
        response.status shouldBe StatusCodes.BadGateway
        response.headers should contain(RawHeader("x-origin", "upstream"))
        response.entity.isStrict shouldBe false
        transport.peer.sendNext(retire(if (excluded) first else third))
        transport.peer.sendNext(DataFrame(first, endStream = true, ByteString("accepted body")))
        if (excluded) expectReciprocalGoAwayBeforeClose(transport.wire)
        else {
          transport.peer.sendComplete()
          transport.wire.expectComplete()
        }

        // No second result has been requested, and the application did not materialize the first entity before close.
        val _ = consumeBody.success(())
        body.expectNext(ByteString("accepted body"))
        Await.result(bodyDone.future, 3.seconds) shouldBe Done
        failures.expectNoMessage(50.millis)
        val outcomes = Vector.tabulate(2) { index =>
          allowNext()
          withClue(s"unanswered request result ${index + 1} $boundary: ") {
            failures.expectMsgType[(Throwable, AnyRef)](3.seconds)
          }
        }
        outcomes.map(_._2).toSet shouldBe Set(unanswered, anotherUnanswered)
        val byContext = outcomes.map { case (cause, context) => context -> cause }.toMap
        def streamIdOf(cause: Throwable): Int = cause match {
          case excludedCause: GoAwayExcludedStreamException   => excludedCause.streamId
          case uncertainCause: GoAwayUncertainStreamException => uncertainCause.streamId
          case other                                          => fail(s"expected a typed retirement cause, got $other")
        }
        if (excluded) {
          byContext(unanswered) shouldBe a[GoAwayExcludedStreamException]
          byContext(anotherUnanswered) shouldBe a[GoAwayExcludedStreamException]
        } else {
          byContext(unanswered) shouldBe a[GoAwayUncertainStreamException]
          byContext(anotherUnanswered) shouldBe a[GoAwayUncertainStreamException]
        }
        streamIdOf(byContext(unanswered)) shouldBe second
        streamIdOf(byContext(anotherUnanswered)) shouldBe third
        (outcomes.head._1 eq outcomes.last._1) shouldBe false
        body.expectComplete()
      }
    }

    for (parked <- Seq(true, false)) {
      val request = if (parked) "a request waiting for a free stream" else "a request arriving after the GOAWAY"
      s"report $request as excluded without waiting for the accepted response" in assertAllStagesStopped {
        val connections = TestProbe()
        val (requests, results) = TestSource[(HttpRequest, String)]()
          .via(publicHttp2Connection(connections).http2WithPriorKnowledgeAndResult[String]())
          .toMat(TestSink[(Try[HttpResponse], String)]())(Keep.both)
          .run()
        results.request(3)
        requests.sendNext(HttpRequest(uri = "http://example.invalid/accepted") -> "accepted")
        val transport = connections.expectMsgType[Transport]
        val accepted = transport.startForRequest("/accepted")
        transport.peer.sendNext(
          SettingsFrame(Vector(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1))))
        transport.wire.expectNext() shouldBe SettingsAckFrame(Nil)

        // The connection pulled this request before the limit applied, so it has to account for it.
        val unopened = HttpRequest(uri = "http://example.invalid/unopened") -> "unopened"
        if (parked) requests.sendNext(unopened)
        transport.peer.sendNext(retire(accepted))
        val ping = ByteString("retired!")
        transport.peer.sendNext(PingFrame(ack = false, ping))
        transport.wire.expectNext() shouldBe PingFrame(ack = true, ping)
        if (!parked) requests.sendNext(unopened)

        val (outcome, context) = results.expectNext()
        context shouldBe "unopened"
        outcome.failed.get shouldBe a[GoAwayExcludedStreamException]

        transport.peer.sendNext(headers(accepted, endStream = true, ":status" -> "200"))
        val (response, acceptedContext) = results.expectNext()
        acceptedContext shouldBe "accepted"
        response.get.status shouldBe StatusCodes.OK
        results.expectComplete()
        expectReciprocalGoAwayBeforeClose(transport.wire)
        requests.sendComplete()
      }
    }

    "release an independent request input once its failure is delivered" in assertAllStagesStopped {
      val connections = TestProbe()
      val context = new Object
      val (requests, responses) = TestSource[(HttpRequest, AnyRef)]()
        .via(publicHttp2Connection(connections).http2WithPriorKnowledgeAndResult[AnyRef]())
        .toMat(TestSink[(Try[HttpResponse], AnyRef)]())(Keep.both)
        .run()

      responses.request(1)
      requests.sendNext((HttpRequest(uri = "http://example.invalid/unanswered"), context))
      val transport = connections.expectMsgType[Transport]
      transport.startForRequest("/unanswered")
      transport.peer.sendNext(retire(0))
      val (outcome, returnedContext) = responses.expectNext()
      outcome.failed.get shouldBe a[GoAwayExcludedStreamException]
      returnedContext shouldBe theSameInstanceAs(context)
      responses.expectComplete()
      expectReciprocalGoAwayBeforeClose(transport.wire)
      // No time has passed on the explicitly triggered scheduler: the source does not wait for the drain deadline.
      requests.expectCancellation()
    }

    "keep response identity when a consumer cancels an admitted entity during retirement" in assertAllStagesStopped {
      val connections = TestProbe()
      val association = SimpleRequestResponseAttribute("streaming-headers")
      val requestId = AttributeKey[SimpleRequestResponseAttribute[String]]("streaming-request-id")
      val request = HttpRequest(uri = "http://example.invalid/streaming").addAttribute(requestId, association)
      val (requests, responses) = TestSource[HttpRequest]()
        .via(publicHttp2Connection(connections).managedPersistentHttp2WithPriorKnowledge())
        .toMat(TestSink[HttpResponse]())(Keep.both)
        .run()
      responses.request(2)
      requests.sendNext(request)
      val transport = connections.expectMsgType[Transport]
      val streamId = transport.startForRequest("/streaming")
      transport.peer.sendNext(retire(streamId))
      transport.peer.sendNext(headers(streamId, endStream = false, ":status" -> "200"))
      val response = responses.expectNext()
      response.attribute(requestId) shouldBe Some(association)
      response.status shouldBe StatusCodes.OK
      response.protocol shouldBe HttpProtocols.`HTTP/2.0`

      // The caller owns this publisher after the final headers. Cancelling it is not draining it or sending new headers.
      val body = response.entity.dataBytes.runWith(TestSink[ByteString]())
      body.request(1)
      transport.peer.sendNext(DataFrame(streamId, endStream = false, ByteString("part")))
      body.expectNext(ByteString("part"))
      body.cancel()
      transport.wire.expectNext() shouldBe FrameEvent.RstStreamFrame(streamId, Http2Protocol.ErrorCode.CANCEL)

      expectReciprocalGoAwayBeforeClose(transport.wire)
      requests.sendComplete()
      responses.expectComplete()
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
      expectReciprocalGoAwayBeforeClose(first.wire)
    }

    "not count a retirement during connection setup as a failed attempt" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val firstConnected = Promise[OutgoingConnection]()
      val initial = new java.util.concurrent.atomic.AtomicBoolean(true)
      // A single attempt: counting the retired one as failed would answer the request with 503 and fail the flow.
      val oneAttempt =
        settings.mapHttp2Settings(_.withBaseConnectionBackoff(Duration.Zero).withMaxPersistentAttempts(1))
      val (requests, responses) = managedClient(connections,
        established =>
          if (initial.getAndSet(false)) firstConnected.future else Future.successful(established),
        oneAttempt)

      responses.request(1)
      requests.sendNext(request("/first"))
      val first = connections.expectMsgType[Transport]
      first.start()
      first.peer.sendNext(retire(0))

      val replacement = connections.expectMsgType[Transport]
      val firstId = replacement.startForRequest("/first")
      replacement.peer.sendNext(headers(firstId, endStream = true, ":status" -> "204"))
      responses.expectNext().status shouldBe StatusCodes.NoContent

      val address = new InetSocketAddress("127.0.0.1", 0)
      firstConnected.success(OutgoingConnection(address, address))
      requests.sendComplete()
      responses.expectComplete()
      replacement.wire.expectComplete()
      expectReciprocalGoAwayBeforeClose(first.wire)
    }

    "back off and exhaust attempts when a peer retires every connection during setup" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val requestId = AttributeKey[SimpleRequestResponseAttribute[String]]("setup-retire-loop-id")
      val marker = SimpleRequestResponseAttribute("stuck")
      val twoAttempts =
        settings.mapHttp2Settings(_.withBaseConnectionBackoff(40.millis).withMaxPersistentAttempts(2))
      // Keep every attempt in setup: once connected, the buffered request would be dispatched ahead of the GOAWAY.
      val neverConnected = Promise[OutgoingConnection]()
      val (requests, responses) = managedClient(connections, _ => neverConnected.future, twoAttempts)

      responses.request(2)
      requests.sendNext(request("/stuck").addAttribute(requestId, marker))

      val scheduler = system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler]

      // 1st setup GOAWAY is treated as a free rolling-restart hop without scheduling backoff.
      val first = connections.expectMsgType[Transport]
      first.start()
      first.peer.sendNext(retire(0))

      // Arrives immediately without advancing ExplicitlyTriggeredScheduler.
      val second = connections.expectMsgType[Transport]
      second.start()
      second.peer.sendNext(retire(0))
      // 2nd consecutive setup GOAWAY counts as attempt 1 of 2 and waits on backoff in [40ms, 80ms).
      connections.expectNoMessage(30.millis)

      // 3rd consecutive setup GOAWAY exhausts max-persistent-attempts (2), answering 503 and failing the flow.
      // The backoff timer may not be registered yet, so keep passing time until it fires.
      val third = connections.awaitAssert {
        scheduler.timePasses(100.millis)
        connections.expectMsgType[Transport](100.millis)
      }
      third.start()
      third.peer.sendNext(retire(0))

      val unavailable = responses.expectNext()
      unavailable.status shouldBe StatusCodes.ServiceUnavailable
      unavailable.attribute(requestId) shouldBe Some(marker)
      responses.expectError().getMessage should include("Connection failed after Some(2) attempts")
      requests.expectCancellation()

      List(first, second, third).foreach { t =>
        t.peer.sendComplete()
        t.wire.cancel()
      }
    }

    "keep the responses of a managed connection whose read completion arrives only as the cancellation cause" in
    assertAllStagesStopped {
      // A transport stub in place of the demux: the retirement signal attribute does not reach it, as it would not
      // through a nested materialization that does not inherit attributes.
      val toServer = TestSubscriber.probe[HttpRequest]()
      val fromServer = TestPublisher.probe[HttpResponse]()
      val address = new InetSocketAddress("127.0.0.1", 0)
      val connection = Flow
        .fromSinkAndSourceMat(Sink.fromSubscriber(toServer), Source.fromPublisher(fromServer))(Keep.none)
        .mapMaterializedValue(_ => Future.successful(OutgoingConnection(address, address)))
      val (requests, responses) = TestSource[HttpRequest]()
        .via(PersistentConnection.managedConnection(connection, settings.http2Settings))
        .toMat(TestSink[HttpResponse]())(Keep.both)
        .run()

      responses.request(1)
      requests.sendNext(request("/first"))
      toServer.request(1)
      val dispatched = toServer.expectNext()
      // the demux's fallback on a clean read EOF
      toServer.cancel(Http2Demux.IncomingReadComplete)

      // the response that was already on its way is delivered, not replaced by a 502
      fromServer.sendNext(HttpResponse(StatusCodes.NoContent).withAttributes(dispatched.attributes))
      responses.expectNext().status shouldBe StatusCodes.NoContent
      fromServer.sendComplete()
      requests.sendComplete()
      responses.expectComplete()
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
      expectReciprocalGoAwayBeforeClose(first.wire)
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
      val requestId = AttributeKey[SimpleRequestResponseAttribute[String]]("retirement-request-id")
      val admitted = SimpleRequestResponseAttribute("accepted")
      val unanswered = SimpleRequestResponseAttribute("not-processed")
      val replacement = SimpleRequestResponseAttribute("fresh")

      responses.request(3)
      requests.sendNext(request("/accepted").addAttribute(requestId, admitted))
      val first = connections.expectMsgType[Transport]
      val accepted = first.startForRequest("/accepted")
      requests.sendNext(request("/not-processed").addAttribute(requestId, unanswered))
      first.expectRequest("/not-processed") should be > accepted
      first.peer.sendNext(retire(Int.MaxValue))
      first.peer.sendNext(retire(accepted))
      first.peer.sendNext(headers(accepted, endStream = false, ":status" -> "200"))
      val response = responses.expectNext()
      response.status shouldBe StatusCodes.OK
      response.attribute(requestId) shouldBe Some(admitted)
      // The accepted response is still in flight. A fresh request must wait for a replacement connection.
      requests.sendNext(request("/fresh").addAttribute(requestId, replacement))
      first.peer.sendNext(DataFrame(accepted, endStream = false, ByteString("body")))
      first.peer.sendNext(headers(accepted, endStream = true, "x-check" -> "complete"))
      // The synthetic response belongs to the dispatched sibling, not the buffered request.
      val rejected = responses.expectNext()
      rejected.status shouldBe StatusCodes.BadGateway
      rejected.attribute(requestId) shouldBe Some(unanswered)
      expectReciprocalGoAwayBeforeClose(first.wire)

      val second = connections.expectMsgType[Transport]
      val fresh = second.startForRequest("/fresh")
      second.peer.sendNext(headers(fresh, endStream = true, ":status" -> "204"))
      val next = responses.expectNext()
      next.status shouldBe StatusCodes.NoContent
      next.attribute(requestId) shouldBe Some(replacement)
      requests.sendComplete()
      responses.expectComplete()
      second.wire.expectComplete()
      expectBodyAndTrailer(response)
    }

    "let an accepted response outlast the completion timeout on a direct connection" in assertAllStagesStopped {
      val client = new Setup
      val id = client.sendRequest("/slow")
      client.peer.sendNext(retire(id))
      client.peer.sendNext(headers(id, endStream = false, ":status" -> "200"))
      val body = client.responses.expectNext().entity.dataBytes.runWith(TestSink[ByteString]())
      body.request(2)
      client.peer.sendNext(DataFrame(id, endStream = false, ByteString("first")))
      body.expectNext(ByteString("first"))
      client.wire.expectNext() shouldBe a[WindowUpdateFrame]

      advanceTime(drainTimeout * 2)

      client.peer.sendNext(DataFrame(id, endStream = true, ByteString("last")))
      body.expectNext(ByteString("last"))
      body.expectComplete()
      client.responses.expectComplete()
      expectReciprocalGoAwayBeforeClose(client.wire)
      client.requests.expectCancellation()
    }

    "let an accepted response outlast the completion timeout on a managed connection" in assertAllStagesStopped {
      val connections = TestProbe()
      val (requests, responses) = managedClient(connections)

      responses.request(2)
      requests.sendNext(request("/slow"))
      val first = connections.expectMsgType[Transport]
      val id = first.startForRequest("/slow")
      first.peer.sendNext(retire(id))
      first.peer.sendNext(headers(id, endStream = false, ":status" -> "200"))
      val body = responses.expectNext().entity.dataBytes.runWith(TestSink[ByteString]())
      body.request(2)
      first.peer.sendNext(DataFrame(id, endStream = false, ByteString("first")))
      body.expectNext(ByteString("first"))
      first.wire.expectNext() shouldBe a[WindowUpdateFrame]
      requests.sendNext(request("/fresh"))

      advanceTime(drainTimeout * 2)

      first.peer.sendNext(DataFrame(id, endStream = true, ByteString("last")))
      body.expectNext(ByteString("last"))
      body.expectComplete()
      expectReciprocalGoAwayBeforeClose(first.wire)

      val second = connections.expectMsgType[Transport]
      val fresh = second.startForRequest("/fresh")
      second.peer.sendNext(headers(fresh, endStream = true, ":status" -> "204"))
      responses.expectNext().status shouldBe StatusCodes.NoContent
      requests.sendComplete()
      responses.expectComplete()
      second.wire.expectComplete()
    }

    "bound an unread response body by the completion timeout from the end of the last accepted response" in
    assertAllStagesStopped {
      val client = new Setup(oneByteEntityChunks = true)
      val id = client.sendRequest("/unread")
      client.peer.sendNext(retire(id))
      client.peer.sendNext(headers(id, endStream = false, ":status" -> "200"))
      val response = client.responses.expectNext()

      advanceTime(drainTimeout * 2)

      client.peer.sendNext(DataFrame(id, endStream = true, ByteString("body")))
      client.responses.expectComplete()
      expectReciprocalGoAwayBeforeClose(client.wire)
      val chunks = readFirstRetainedByte(response)
      advanceToDrainDeadline()
      expectDrainDeadlineFailure(chunks)
      client.requests.expectCancellation()
    }

    "bound an unfinished upload by the completion timeout from the end of the last accepted response" in
    assertAllStagesStopped {
      val client = new Setup
      val upload = TestPublisher.probe[HttpEntity.ChunkStreamPart]()
      val uploadId = client.sendRequest(
        request("/upload").withMethod(HttpMethods.POST).withEntity(
          HttpEntity.Chunked(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))),
        endStream = false)
      val slowId = client.sendRequest("/slow")
      client.peer.sendNext(retire(slowId))
      client.peer.sendNext(headers(uploadId, endStream = true, ":status" -> "204"))
      client.responses.expectNext().status shouldBe StatusCodes.NoContent

      // The response of the sibling is still to come, so the upload can continue as well.
      advanceTime(drainTimeout * 2)
      upload.sendNext(HttpEntity.Chunk(ByteString("part")))
      client.wire.expectNext() shouldBe DataFrame(uploadId, endStream = false, ByteString("part"))

      client.peer.sendNext(headers(slowId, endStream = true, ":status" -> "204"))
      client.responses.expectNext().status shouldBe StatusCodes.NoContent
      client.responses.expectComplete()
      advanceToDrainDeadline()
      upload.expectCancellation()
      client.wire.expectComplete()
      client.peer.expectCancellation()
      client.requests.expectCancellation()
    }

    "bound a blocked upload when the application cancels the last response that is still arriving" in
    assertAllStagesStopped {
      val client = new Setup
      val window = List(Setting(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, 2 * Http2Protocol.InitialWindowSize))
      client.peer.sendNext(SettingsFrame(window))
      client.wire.expectNext() shouldBe SettingsAckFrame(window)
      // The connection window runs out before the upload does. The writer then waits for the peer and never
      // reports that it has flushed all data.
      val payload = ByteString(Array.fill(Http2Protocol.InitialWindowSize + 1)('u'.toByte))
      val uploadId = client.sendRequest(
        request("/blocked").withMethod(HttpMethods.POST).withEntity(
          HttpEntity(ContentTypes.`application/octet-stream`, payload)),
        endStream = false)
      var sent = 0
      while (sent < Http2Protocol.InitialWindowSize)
        sent += client.wire.expectNext().asInstanceOf[DataFrame].payload.size

      val slowId = client.sendRequest("/slow")
      client.peer.sendNext(retire(slowId))
      client.peer.sendNext(headers(uploadId, endStream = true, ":status" -> "204"))
      client.responses.expectNext().status shouldBe StatusCodes.NoContent
      client.peer.sendNext(headers(slowId, endStream = false, ":status" -> "200"))
      client.responses.expectNext().entity.dataBytes.runWith(TestSink[ByteString]()).cancel()
      client.wire.expectNext() shouldBe FrameEvent.RstStreamFrame(slowId, Http2Protocol.ErrorCode.CANCEL)

      client.responses.expectComplete()
      advanceToDrainDeadline()
      client.wire.expectComplete()
      client.peer.expectCancellation()
      client.requests.expectCancellation()
    }

    "bound a response that is still arriving by the completion timeout once the managed client is closed" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val (requests, responses) = managedClient(connections)

      responses.request(2)
      requests.sendNext(request("/endless"))
      val first = connections.expectMsgType[Transport]
      val id = first.startForRequest("/endless")
      first.peer.sendNext(retire(id))
      first.peer.sendNext(headers(id, endStream = false, ":status" -> "200"))
      val body = responses.expectNext().entity.dataBytes.runWith(Sink.ignore)
      requests.sendComplete()

      // The deadline starts when the connection sees the end of the requests, which cannot be observed from here.
      connections.awaitAssert {
        advanceTime(drainTimeout)
        body.value.map(_.isFailure) shouldBe Some(true)
      }
      responses.expectComplete()
      first.wire.expectComplete()
      first.peer.expectCancellation()
    }

    "apply the maximum connection age to a managed connection that the server is retiring" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val received = TestProbe()
      val aged = settings.mapHttp2Settings(
        _.withPersistentConnectionMaxAge(drainTimeout * 4).withPersistentConnectionMaxAgeJitter(0.0))
      val (requests, responses) = managedClient(connections, clientSettings = aged)

      responses.request(2)
      requests.sendNext(request("/endless"))
      val first = connections.expectMsgType[Transport]
      val id = first.startForRequest("/endless")
      first.peer.sendNext(retire(id))
      first.peer.sendNext(headers(id, endStream = false, ":status" -> "200"))
      val body = responses.expectNext().entity.dataBytes.runForeach(received.ref ! _)
      requests.sendNext(request("/fresh"))

      // Before the maximum age the response may outlast the completion timeout.
      advanceTime(drainTimeout * 2)
      first.peer.sendNext(DataFrame(id, endStream = false, ByteString("part")))
      received.expectMsg(ByteString("part"))
      body.isCompleted shouldBe false

      // The completion timeout starts when the connection sees the end of the requests, which cannot be observed here.
      connections.awaitAssert {
        advanceTime(drainTimeout)
        body.value.map(_.isFailure) shouldBe Some(true)
      }

      val second = connections.expectMsgType[Transport]
      val fresh = second.startForRequest("/fresh")
      second.peer.sendNext(headers(fresh, endStream = true, ":status" -> "204"))
      responses.expectNext().status shouldBe StatusCodes.NoContent
      requests.sendComplete()
      responses.expectComplete()
      second.wire.expectComplete()
    }

    "ignore the reserved highest bit in GOAWAY last-stream-id" in assertAllStagesStopped {
      val connections = TestProbe()
      val (requests, responses) = TestSource[HttpRequest]()
        .via(publicHttp2Connection(connections).http2WithPriorKnowledge())
        .toMat(TestSink[HttpResponse]())(Keep.both)
        .run()
      responses.request(2)
      requests.sendNext(HttpRequest(uri = "http://example.invalid/accepted"))
      val transport = connections.expectMsgType[Transport]
      val accepted = transport.startForRequest("/accepted")
      requests.sendNext(HttpRequest(uri = "http://example.invalid/rejected"))
      transport.expectRequest("/rejected")
      // RFC 9113 section 6.8 reserves the highest bit of Last-Stream-ID; FrameRenderer preserves it on the wire
      // so Http2FrameParsing masks it before Http2ClientDemux processes the retirement boundary.
      transport.peer.sendNext(retire(0x80000000 | accepted))
      transport.peer.sendNext(headers(accepted, endStream = false, ":status" -> "200"))
      val response = responses.expectNext()
      response.status shouldBe StatusCodes.OK
      transport.peer.sendNext(DataFrame(accepted, endStream = false, ByteString("body")))
      transport.peer.sendNext(headers(accepted, endStream = true, "x-check" -> "complete"))
      expectReciprocalGoAwayBeforeClose(transport.wire)
      responses.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
      expectBodyAndTrailer(response)
      requests.expectCancellation()
      transport.peer.sendComplete()
    }

    "drain an accepted response when the request source finishes after peer GOAWAY with default cancellation delay" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val (requests, responses) = TestSource[HttpRequest]()
        .via(publicHttp2Connection(connections, streamCancellationDelay = 100.millis).http2WithPriorKnowledge())
        .toMat(TestSink[HttpResponse]())(Keep.both)
        .run()
      responses.request(2)
      requests.sendNext(HttpRequest(uri = "http://example.invalid/accepted"))
      val transport = connections.expectMsgType[Transport]
      val accepted = transport.startForRequest("/accepted")
      requests.sendNext(HttpRequest(uri = "http://example.invalid/rejected"))
      transport.expectRequest("/rejected")

      transport.peer.sendNext(retire(accepted))
      requests.sendComplete()

      transport.peer.sendNext(headers(accepted, endStream = false, ":status" -> "200"))
      val response = responses.expectNext()
      response.status shouldBe StatusCodes.OK
      val body = response.entity.dataBytes.runWith(TestSink[ByteString]())
      body.request(1)
      transport.peer.sendNext(DataFrame(accepted, endStream = true, ByteString("accepted body")))
      body.expectNext(ByteString("accepted body"))
      body.request(1)
      body.expectComplete()
      expectReciprocalGoAwayBeforeClose(transport.wire)
      responses.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
      transport.peer.sendComplete()
    }

    "park a fresh managed request immediately after GOAWAY under the default stream-cancellation-delay" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val requestId = AttributeKey[SimpleRequestResponseAttribute[String]]("default-delay-request-id")
      val admitted = SimpleRequestResponseAttribute("accepted")
      val unanswered = SimpleRequestResponseAttribute("rejected")
      val fresh = SimpleRequestResponseAttribute("fresh")
      val (requests, responses) = TestSource[HttpRequest]()
        .via(publicHttp2Connection(connections, streamCancellationDelay = 100.millis)
          .managedPersistentHttp2WithPriorKnowledge())
        .toMat(TestSink[HttpResponse]())(Keep.both)
        .run()
      responses.request(3)
      requests.sendNext(HttpRequest(uri = "http://example.invalid/accepted").addAttribute(requestId, admitted))
      val first = connections.expectMsgType[Transport]
      val accepted = first.startForRequest("/accepted")
      requests.sendNext(HttpRequest(uri = "http://example.invalid/rejected").addAttribute(requestId, unanswered))
      first.expectRequest("/rejected") should be > accepted

      // The manual scheduler never advances past the 100ms stream-cancellation-delay. The non-cancelling
      // retirement signal must still stop managed admission immediately so /fresh is not dispatched to first.
      first.peer.sendNext(retire(accepted))
      first.peer.sendNext(headers(accepted, endStream = false, ":status" -> "200"))
      val acceptedResponse = responses.expectNext()
      acceptedResponse.status shouldBe StatusCodes.OK
      acceptedResponse.attribute(requestId) shouldBe Some(admitted)

      requests.sendNext(HttpRequest(uri = "http://example.invalid/fresh").addAttribute(requestId, fresh))
      first.peer.sendNext(DataFrame(accepted, endStream = true, ByteString("accepted body")))

      val rejectedResponse = responses.expectNext()
      rejectedResponse.status shouldBe StatusCodes.BadGateway
      rejectedResponse.attribute(requestId) shouldBe Some(unanswered)
      expectReciprocalGoAwayBeforeClose(first.wire)

      val second = connections.expectMsgType[Transport]
      val freshId = second.startForRequest("/fresh")
      second.peer.sendNext(headers(freshId, endStream = true, ":status" -> "204"))
      val freshResponse = responses.expectNext()
      freshResponse.status shouldBe StatusCodes.NoContent
      freshResponse.attribute(requestId) shouldBe Some(fresh)

      val body = acceptedResponse.entity.dataBytes.runWith(TestSink[ByteString]())
      body.request(1)
      body.expectNext(ByteString("accepted body"))
      body.request(1)
      body.expectComplete()

      requests.sendComplete()
      responses.expectComplete()
      second.wire.expectComplete()
      first.peer.sendComplete()
      second.peer.sendComplete()
    }
  }

  "An HTTP/2 client that has used its last stream ID" should {
    "let accepted responses outlast the completion timeout before it closes the connection" in assertAllStagesStopped {
      val client = new Setup(lastStreamId = 3)
      val firstId = client.sendRequest("/first")
      val lastId = client.sendRequest("/last")
      lastId shouldBe 3
      client.peer.sendNext(headers(firstId, endStream = true, ":status" -> "204"))
      client.responses.expectNext().status shouldBe StatusCodes.NoContent

      advanceTime(drainTimeout * 2)

      client.peer.sendNext(headers(lastId, endStream = true, ":status" -> "202"))
      client.responses.expectNext().status shouldBe StatusCodes.Accepted
      client.responses.expectComplete()
      expectReciprocalGoAwayBeforeClose(client.wire)
      client.requests.expectCancellation()
    }

    "send the next request of a managed client on a new connection once the accepted response has ended" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val (requests, responses) = managedClient(connections, lastStreamId = 1)

      responses.request(2)
      requests.sendNext(request("/last"))
      val first = connections.expectMsgType[Transport]
      val id = first.startForRequest("/last")
      requests.sendNext(request("/fresh"))

      advanceTime(drainTimeout * 2)

      first.peer.sendNext(headers(id, endStream = true, ":status" -> "202"))
      responses.expectNext().status shouldBe StatusCodes.Accepted
      expectReciprocalGoAwayBeforeClose(first.wire)

      val second = connections.expectMsgType[Transport]
      val fresh = second.startForRequest("/fresh")
      second.peer.sendNext(headers(fresh, endStream = true, ":status" -> "204"))
      responses.expectNext().status shouldBe StatusCodes.NoContent
      requests.sendComplete()
      responses.expectComplete()
      expectReciprocalGoAwayBeforeClose(second.wire)
    }

    "apply a GOAWAY that arrives while a direct connection drains" in assertAllStagesStopped {
      val client = new Setup(lastStreamId = 3)
      val acceptedId = client.sendRequest("/accepted")
      client.sendRequest("/excluded")
      client.peer.sendNext(retire(acceptedId))

      advanceTime(drainTimeout * 2)

      client.peer.sendNext(headers(acceptedId, endStream = true, ":status" -> "204"))
      client.responses.expectNext().status shouldBe StatusCodes.NoContent
      client.responses.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
      expectReciprocalGoAwayBeforeClose(client.wire)
      client.requests.expectCancellation()
    }

    "apply a GOAWAY that arrives while a managed connection drains" in assertAllStagesStopped {
      val connections = TestProbe()
      val (requests, responses) = managedClient(connections, lastStreamId = 3)
      val requestId = AttributeKey[SimpleRequestResponseAttribute[String]]("excluded-request-id")
      val excluded = SimpleRequestResponseAttribute("excluded")

      responses.request(3)
      requests.sendNext(request("/accepted"))
      val first = connections.expectMsgType[Transport]
      val acceptedId = first.startForRequest("/accepted")
      requests.sendNext(request("/excluded").addAttribute(requestId, excluded))
      first.expectRequest("/excluded") shouldBe 3
      requests.sendNext(request("/fresh"))
      first.peer.sendNext(retire(Int.MaxValue))
      first.peer.sendNext(retire(acceptedId))

      advanceTime(drainTimeout * 2)

      first.peer.sendNext(headers(acceptedId, endStream = true, ":status" -> "202"))
      responses.expectNext().status shouldBe StatusCodes.Accepted
      val rejected = responses.expectNext()
      rejected.status shouldBe StatusCodes.BadGateway
      rejected.attribute(requestId) shouldBe Some(excluded)
      expectReciprocalGoAwayBeforeClose(first.wire)

      val second = connections.expectMsgType[Transport]
      val fresh = second.startForRequest("/fresh")
      second.peer.sendNext(headers(fresh, endStream = true, ":status" -> "204"))
      responses.expectNext().status shouldBe StatusCodes.NoContent
      requests.sendComplete()
      responses.expectComplete()
      second.wire.expectComplete()
    }

    for (goAwayFirst <- Seq(false, true)) {
      val behavior =
        if (goAwayFirst) "report an unanswered request on its own when the peer sends a GOAWAY and then closes"
        else "fail the result stream as a whole when the peer closes without a GOAWAY"
      behavior in assertAllStagesStopped {
        val connections = TestProbe()
        val (requests, results) = TestSource[(HttpRequest, String)]()
          .via(publicHttp2Connection(connections).http2WithPriorKnowledgeAndResult[String]()
            .addAttributes(Attributes(ClientStreamIds.Limit(3))))
          .toMat(TestSink[(Try[HttpResponse], String)]())(Keep.both)
          .run()
        results.request(3)
        requests.sendNext(request("/answered") -> "answered")
        val transport = connections.expectMsgType[Transport]
        val answered = transport.startForRequest("/answered")
        requests.sendNext(request("/last") -> "last")
        transport.expectRequest("/last") shouldBe 3
        transport.peer.sendNext(headers(answered, endStream = true, ":status" -> "200"))
        val (response, context) = results.expectNext()
        context shouldBe "answered"
        response.get.status shouldBe StatusCodes.OK

        // The maximum stream ID announces a shutdown without excluding a request yet (RFC 9113 section 6.8).
        if (goAwayFirst) transport.peer.sendNext(retire(Int.MaxValue))
        transport.peer.sendComplete()
        if (goAwayFirst) {
          val (outcome, lastContext) = results.expectNext()
          lastContext shouldBe "last"
          outcome.failed.get shouldBe a[GoAwayUncertainStreamException]
          results.expectComplete()
        } else results.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
        transport.wire.expectComplete()
        requests.expectCancellation()
      }
    }

    "bound a response that is still arriving once the managed client is closed" in assertAllStagesStopped {
      val connections = TestProbe()
      val (requests, responses) = managedClient(connections, lastStreamId = 1)

      responses.request(2)
      requests.sendNext(request("/endless"))
      val first = connections.expectMsgType[Transport]
      val id = first.startForRequest("/endless")
      first.peer.sendNext(headers(id, endStream = false, ":status" -> "200"))
      val body = responses.expectNext().entity.dataBytes.runWith(Sink.ignore)
      requests.sendComplete()

      // The deadline starts when the connection sees the end of the requests, which cannot be observed from here.
      connections.awaitAssert {
        advanceTime(drainTimeout)
        body.value.map(_.isFailure) shouldBe Some(true)
      }
      responses.expectComplete()
      first.wire.expectComplete()
      first.peer.expectCancellation()
    }

    "bound a response that is still arriving once the managed connection reaches its maximum age" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val aged = settings.mapHttp2Settings(
        _.withPersistentConnectionMaxAge(drainTimeout * 4).withPersistentConnectionMaxAgeJitter(0.0))
      val (requests, responses) = managedClient(connections, clientSettings = aged, lastStreamId = 1)

      responses.request(2)
      requests.sendNext(request("/endless"))
      val first = connections.expectMsgType[Transport]
      first.startForRequest("/endless")
      requests.sendNext(request("/fresh"))

      // Before the maximum age the response may outlast the completion timeout.
      advanceTime(drainTimeout * 2)
      responses.expectNoMessage(100.millis)

      // The completion timeout starts when the connection sees the end of the requests, which cannot be observed here.
      val second = connections.awaitAssert {
        advanceTime(drainTimeout)
        connections.expectMsgType[Transport](100.millis)
      }
      responses.expectNext().status shouldBe StatusCodes.BadGateway
      val fresh = second.startForRequest("/fresh")
      second.peer.sendNext(headers(fresh, endStream = true, ":status" -> "204"))
      responses.expectNext().status shouldBe StatusCodes.NoContent
      requests.sendComplete()
      responses.expectComplete()
      expectReciprocalGoAwayBeforeClose(second.wire)
    }
  }

  "An HTTP/2 client receiving GOAWAY with an error code" should {
    "open no stream for a later request, reject an excluded one and deliver an accepted response" in
    assertAllStagesStopped {
      val client = new Setup
      val accepted = client.sendRequest("/accepted")
      val excludedUpload = TestPublisher.probe[ByteString]()
      client.sendRequest(uploadRequest("/excluded", excludedUpload), endStream = false)
      val excluded = excludedUpload.expectSubscription()

      // The peer keeps the transport open, so nothing here is the effect of a closed connection.
      client.peer.sendNext(GoAwayFrame(accepted, ErrorCode.ENHANCE_YOUR_CALM))
      excluded.expectCancellation()
      val lateUpload = TestPublisher.probe[ByteString]()
      client.requests.sendNext(uploadRequest("/late", lateUpload))
      lateUpload.expectSubscription().expectCancellation()

      client.sendCompletedBody(accepted)
      val response = client.responses.expectNext()
      response.status shouldBe StatusCodes.OK
      // The next frame is the GOAWAY of the client, so there were no HEADERS for the later request.
      expectReciprocalGoAwayBeforeClose(client.wire)
      client.responses.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
      expectBodyAndTrailer(response)
      client.requests.expectCancellation()
    }

    "close a connection that has no open streams" in assertAllStagesStopped {
      val client = new Setup
      client.peer.sendNext(GoAwayFrame(0, ErrorCode.byId(0xBEEF)))
      expectReciprocalGoAwayBeforeClose(client.wire)
      client.responses.expectComplete()
      client.requests.expectCancellation()
    }

    "lower the bound of an earlier graceful GOAWAY" in assertAllStagesStopped {
      val client = new Setup
      val accepted = client.sendRequest("/accepted")
      val excludedUpload = TestPublisher.probe[ByteString]()
      client.sendRequest(uploadRequest("/excluded", excludedUpload), endStream = false)
      val excluded = excludedUpload.expectSubscription()

      client.peer.sendNext(retire(Int.MaxValue))
      client.peer.sendNext(GoAwayFrame(accepted, ErrorCode.INTERNAL_ERROR))
      excluded.expectCancellation()
      client.peer.sendNext(headers(accepted, endStream = true, ":status" -> "204"))
      client.responses.expectNext().status shouldBe StatusCodes.NoContent
      expectReciprocalGoAwayBeforeClose(client.wire)
      client.responses.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
      client.requests.expectCancellation()
    }

    for (code <- Seq(ErrorCode.NO_ERROR, ErrorCode.PROTOCOL_ERROR))
      s"ignore a late response to an excluded request after $code" in assertAllStagesStopped {
        val client = new Setup
        val accepted = client.sendRequest("/accepted")
        val excluded = client.sendRequest("/excluded")
        client.peer.sendNext(GoAwayFrame(accepted, code))

        client.sendCompletedBody(excluded)
        client.peer.sendNext(FrameEvent.RstStreamFrame(excluded, ErrorCode.NO_ERROR))
        client.sendCompletedBody(accepted)

        val response = client.responses.expectNext()
        response.status shouldBe StatusCodes.OK
        expectReciprocalGoAwayBeforeClose(client.wire)
        client.responses.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
        expectBodyAndTrailer(response)
        client.requests.expectCancellation()
      }

    for (code <- Seq(ErrorCode.NO_ERROR, ErrorCode.INTERNAL_ERROR))
      s"give back the connection window that an excluded response took after $code" in assertAllStagesStopped {
        val client = new Setup
        val accepted = client.sendRequest("/accepted")
        val excluded = client.sendRequest("/excluded")
        client.peer.sendNext(headers(excluded, endStream = false, ":status" -> "200"))
        client.responses.expectNext()
        // the unread and unfinished body takes the whole connection window
        val body = ByteString(new Array[Byte](Http2Protocol.InitialWindowSize))
        client.peer.sendNext(DataFrame(excluded, endStream = false, body))
        client.wire.expectNoMessage(100.millis)

        client.peer.sendNext(GoAwayFrame(accepted, code))
        client.wire.expectNext() shouldBe WindowUpdateFrame(0, body.size)

        client.sendCompletedBody(accepted)
        expectBodyAndTrailer(client.responses.expectNext())
        expectReciprocalGoAwayBeforeClose(client.wire)
        client.responses.expectComplete()
        client.requests.expectCancellation()
      }

    "keep a complete response readable when the failing peer reports no processed stream" in assertAllStagesStopped {
      val client = new Setup
      val response = client.receiveCompletedResponse()
      client.sendRequest("/unanswered")
      // `Http2Blueprint.errorHandling` sends this frame when a server connection fails unexpectedly.
      client.peer.sendNext(GoAwayFrame(0, ErrorCode.INTERNAL_ERROR))
      client.responses.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
      expectReciprocalGoAwayBeforeClose(client.wire)
      expectBodyAndTrailer(response)
      client.requests.expectCancellation()
    }

    for (code <- Seq(ErrorCode.NO_ERROR, ErrorCode.INTERNAL_ERROR))
      s"stop the upload of an excluded request that has a complete response after $code" in assertAllStagesStopped {
        val client = new Setup
        val data = TestPublisher.probe[ByteString]()
        val streamId = client.sendRequest(uploadRequest("/excluded", data), endStream = false)
        val upload = data.expectSubscription()
        client.sendCompletedBody(streamId)
        val response = client.responses.expectNext()

        client.peer.sendNext(GoAwayFrame(0, code))
        upload.expectCancellation()
        client.responses.expectComplete()
        expectReciprocalGoAwayBeforeClose(client.wire)
        expectBodyAndTrailer(response)
        client.requests.expectCancellation()
      }

    for (reportsNothing <- Seq(true, false)) {
      val (bound, result) = if (reportsNothing) ("0", "uncertain") else ("of another request", "excluded")
      s"report an unanswered request as $result when the Last-Stream-ID is $bound" in assertAllStagesStopped {
        val connections = TestProbe()
        val (requests, results) = TestSource[(HttpRequest, String)]()
          .via(publicHttp2Connection(connections).http2WithPriorKnowledgeAndResult[String]())
          .toMat(TestSink[(Try[HttpResponse], String)]())(Keep.both)
          .run()
        results.request(2)
        requests.sendNext(HttpRequest(uri = "http://example.invalid/answered") -> "answered")
        val transport = connections.expectMsgType[Transport]
        val answered = transport.startForRequest("/answered")
        requests.sendNext(HttpRequest(uri = "http://example.invalid/unanswered") -> "unanswered")
        val unanswered = transport.expectRequest("/unanswered")
        transport.peer.sendNext(headers(answered, endStream = true, ":status" -> "200"))
        results.expectNext()._2 shouldBe "answered"

        // The server has processed a request, also when it reports 0, see `Http2Blueprint.errorHandling`.
        transport.peer.sendNext(GoAwayFrame(if (reportsNothing) 0 else answered, ErrorCode.INTERNAL_ERROR))
        val (outcome, context) = results.expectNext()
        context shouldBe "unanswered"
        outcome.failed.get match {
          case ex: GoAwayUncertainStreamException =>
            reportsNothing shouldBe true
            ex.streamId shouldBe unanswered
          case ex: GoAwayExcludedStreamException =>
            reportsNothing shouldBe false
            ex.streamId shouldBe unanswered
          case other => fail(s"expected a typed retirement cause, got $other")
        }
        results.expectComplete()
        expectReciprocalGoAwayBeforeClose(transport.wire)
        requests.expectCancellation()
      }
    }

    "send the next request of a managed client on a new connection while the peer keeps the old one open" in
    assertAllStagesStopped {
      val connections = TestProbe()
      val (requests, responses) = managedClient(connections)

      responses.request(3)
      requests.sendNext(request("/accepted"))
      val first = connections.expectMsgType[Transport]
      val accepted = first.startForRequest("/accepted")
      requests.sendNext(request("/excluded"))
      first.expectRequest("/excluded") should be > accepted
      first.peer.sendNext(GoAwayFrame(accepted, ErrorCode.ENHANCE_YOUR_CALM))
      first.peer.sendNext(headers(accepted, endStream = true, ":status" -> "202"))
      responses.expectNext().status shouldBe StatusCodes.Accepted
      responses.expectNext().status shouldBe StatusCodes.BadGateway
      expectReciprocalGoAwayBeforeClose(first.wire)

      requests.sendNext(request("/fresh"))
      val second = connections.expectMsgType[Transport]
      val fresh = second.startForRequest("/fresh")
      second.peer.sendNext(headers(fresh, endStream = true, ":status" -> "204"))
      responses.expectNext().status shouldBe StatusCodes.NoContent
      requests.sendComplete()
      responses.expectComplete()
      second.wire.expectComplete()
    }

    "hold back the next request of a managed client until the peer closes the connection" in assertAllStagesStopped {
      val connections = TestProbe()
      val (requests, responses) = managedClient(connections)

      responses.request(3)
      requests.sendNext(request("/streaming"))
      val first = connections.expectMsgType[Transport]
      val streaming = first.startForRequest("/streaming")
      requests.sendNext(request("/unanswered"))
      val unanswered = first.expectRequest("/unanswered")
      first.peer.sendNext(headers(streaming, endStream = false, ":status" -> "200"))
      val body = responses.expectNext().entity.dataBytes.runWith(TestSink[ByteString]())
      body.request(2)

      first.peer.sendNext(GoAwayFrame(unanswered, ErrorCode.INTERNAL_ERROR))
      // The body shows that the client has seen the GOAWAY before it gets the next request.
      first.peer.sendNext(DataFrame(streaming, endStream = false, ByteString("part")))
      body.expectNext(ByteString("part"))
      first.wire.expectNext() shouldBe a[WindowUpdateFrame]
      requests.sendNext(request("/fresh"))
      first.wire.expectNoMessage(100.millis)

      first.peer.sendComplete()
      body.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
      responses.expectNext().status shouldBe StatusCodes.BadGateway
      first.wire.expectComplete()

      val second = connections.expectMsgType[Transport]
      val fresh = second.startForRequest("/fresh")
      second.peer.sendNext(headers(fresh, endStream = true, ":status" -> "204"))
      responses.expectNext().status shouldBe StatusCodes.NoContent
      requests.sendComplete()
      responses.expectComplete()
      second.wire.expectComplete()
    }
  }

  "A managed HTTP/2 client that lost its connection" should {
    "deliver every generated 502 when a new request arrives before all of them are taken" in {
      val connections = TestProbe()
      val (requests, responses) = managedClient(connections)
      responses.request(1)
      requests.sendNext(request("/a"))
      val first = connections.expectMsgType[Transport]
      first.startForRequest("/a")
      requests.sendNext(request("/b"))
      first.expectRequest("/b")
      first.peer.sendError(new RuntimeException("connection dropped"))
      responses.expectNext().status shouldBe StatusCodes.BadGateway
      requests.sendNext(request("/c"))
      responses.request(2)
      responses.expectNext().status shouldBe StatusCodes.BadGateway

      val second = connections.expectMsgType[Transport]
      val id = second.startForRequest("/c")
      second.peer.sendNext(headers(id, endStream = true, ":status" -> "204"))
      responses.expectNext().status shouldBe StatusCodes.NoContent
    }
  }

  "A managed HTTP/2 Early Hints observer" should {
    "receive hints and complete while the response of another request waits for demand" in assertAllStagesStopped {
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
        requests.sendNext(request("/held"))
        val heldId = transport.expectRequest("/held")
        // Without another application pull, the filter holds this final and stops pulling the response parser.
        transport.peer.sendNext(headers(heldId, endStream = true, ":status" -> "204"))

        val links = Seq("</first.css>; rel=preload", "</second.css>; rel=preload")
        links.foreach { link =>
          transport.peer.sendNext(headers(observedId, endStream = false, ":status" -> "103", "link" -> link))
          hints.expectNext().headers.map(header => header.lowercaseName -> header.value) shouldBe Seq("link" -> link)
        }
        transport.peer.sendNext(headers(observedId, endStream = true, ":status" -> "204"))
        hints.expectComplete()
        received.expectNoMessage(100.millis)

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

    "follow accepted, refused and waiting requests when the server retires the connection" in assertAllStagesStopped {
      val connections = TestProbe()
      val (requests, responses) = managedClient(connections)
      responses.request(4)

      def observed(path: String): (HttpRequest, TestSubscriber.Probe[EarlyHints]) = {
        val (observer, hints) = EarlyHintsObserver.source(2).toMat(TestSink[EarlyHints]())(Keep.both).run()
        hints.request(2)
        request(path).addAttribute(EarlyHintsObserver.attributeKey, observer) -> hints
      }
      def linksOf(hint: EarlyHints): Seq[String] = hint.headers.map(_.value)

      val (acceptedRequest, acceptedHints) = observed("/accepted")
      requests.sendNext(acceptedRequest)
      val first = connections.expectMsgType[Transport]
      val accepted = first.startForRequest("/accepted")
      val (refusedRequest, refusedHints) = observed("/refused")
      requests.sendNext(refusedRequest)
      first.expectRequest("/refused") should be > accepted
      // The connection has already asked for another request, which now has to wait for a free stream.
      first.peer.sendNext(SettingsFrame(Seq(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 2))))
      first.wire.expectNext() shouldBe a[SettingsAckFrame]
      val (unopenedRequest, unopenedHints) = observed("/unopened")
      requests.sendNext(unopenedRequest)
      first.wire.expectNoMessage(100.millis)

      first.peer.sendNext(retire(accepted))
      refusedHints.expectComplete()
      unopenedHints.expectComplete()

      // The observer of a request that waits for the replacement connection stays open.
      val (freshRequest, freshHints) = observed("/fresh")
      requests.sendNext(freshRequest)
      first.peer.sendNext(headers(accepted, endStream = false, ":status" -> "103", "link" -> "</old.css>; rel=preload"))
      linksOf(acceptedHints.expectNext()) shouldBe Seq("</old.css>; rel=preload")
      first.peer.sendNext(headers(accepted, endStream = true, ":status" -> "204"))
      acceptedHints.expectComplete()
      responses.expectNext().status shouldBe StatusCodes.NoContent
      responses.expectNext().status shouldBe StatusCodes.BadGateway
      responses.expectNext().status shouldBe StatusCodes.BadGateway

      val second = connections.expectMsgType[Transport]
      val fresh = second.startForRequest("/fresh")
      second.peer.sendNext(headers(fresh, endStream = false, ":status" -> "103", "link" -> "</new.css>; rel=preload"))
      linksOf(freshHints.expectNext()) shouldBe Seq("</new.css>; rel=preload")
      second.peer.sendNext(headers(fresh, endStream = true, ":status" -> "204"))
      freshHints.expectComplete()
      responses.expectNext().status shouldBe StatusCodes.NoContent

      requests.sendComplete()
      responses.expectComplete()
      first.peer.sendComplete()
      second.peer.sendComplete()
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

    "offer accepted 103s to the managed upload observer if the application never pulls again" in
    assertAllStagesStopped {
      checkEarlyHintsOnUploadFailure(managed = true, finishWriter = false, cancelResponses = true)
    }
  }

  private def retire(lastStreamId: Int): GoAwayFrame =
    GoAwayFrame(lastStreamId, Http2Protocol.ErrorCode.NO_ERROR, ByteString.empty)

  private def expectReciprocalGoAwayBeforeClose(wire: TestSubscriber.Probe[FrameEvent]): Unit = {
    wire.expectNext() shouldBe GoAwayFrame(0, Http2Protocol.ErrorCode.NO_ERROR, ByteString.empty)
    val _ = wire.expectComplete()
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
    val direct = Http2Blueprint.httpLayerClient(parser, settings, system.log, "", Uri.Authority.Empty)
      .atopMat(Http2Blueprint.clientDemux(settings, parser))(Keep.right)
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

      // The hints do not wait for the application to take the response that is held in front of them.
      hints.request(hintCapacity.toLong)
      hints.expectNext().headers.map(_.value) shouldBe Seq(firstLink)
      hints.expectNext().headers.map(_.value) shouldBe Seq(secondLink)
      hints.expectComplete()
      if (cancelResponses) Await.result(gate.stop(), 3.seconds) shouldBe Done
      else {
        Await.result(gate.pullOne(), 3.seconds) shouldBe Done
        received.expectMsgType[HttpResponse].headers.find(_.is("x-check")).map(_.value) shouldBe Some("held")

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
    // A one-byte chunk size and bounded prefetch leave part of the response undrained.
    chunks.expectNext(HttpEntity.Chunk(ByteString("b")))
    chunks
  }

  private def expectDrainDeadlineFailure(chunks: TestSubscriber.Probe[HttpEntity.ChunkStreamPart]): Unit = {
    val error = chunks.expectError()
    error.getMessage shouldBe Http2StreamHandling.ConnectionWasAbortedException.getMessage
    error.getCause shouldBe a[TimeoutException]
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

  private def uploadRequest(path: String, data: TestPublisher.Probe[ByteString]): HttpRequest =
    request(path).withMethod(HttpMethods.POST)
      .withEntity(HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(data)))

  private def decodedPeer(settings: ClientConnectionSettings): Flow[ByteString, ByteString, Transport] = {
    val parser = HttpHeaderParser(settings.parserSettings, system.log)
    val http2 = settings.http2Settings
    val frames = Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(Keep.both)
    Http2Blueprint.hpackCoding(parser, settings.parserSettings, http2.maxHeaderListSize)
      .atop(Http2Blueprint.framing(system.log, http2.maxFrameSize))
      .reversed
      .joinMat(frames)(Keep.right)
      .mapMaterializedValue { case (wire, peer) => new Transport(wire, peer, decodedRequestPath = true) }
  }

  // Exercise the public connection builder and the full byte stack; only the peer transport is in memory.
  private def publicHttp2Connection(
      connections: TestProbe,
      streamCancellationDelay: FiniteDuration = Duration.Zero) = {
    val transport = new ClientTransport {
      override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
          implicit system: ActorSystem): Flow[ByteString, ByteString, Future[OutgoingConnection]] = {
        decodedPeer(settings).mapMaterializedValue { peer =>
          connections.ref ! peer
          val address = InetSocketAddress.createUnresolved(host, port)
          Future.successful(OutgoingConnection(new InetSocketAddress("127.0.0.1", 0), address))
        }
      }
    }
    val clientSettings = settings.withTransport(transport)
      // The prior-knowledge transport does not have a TLS close sequence to reorder.
      .withStreamCancellationDelay(streamCancellationDelay)
      .mapHttp2Settings(_.withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))
    Http().connectionTo("example.invalid").withClientConnectionSettings(clientSettings)
  }

  private def testConnection(
      clientSettings: ClientConnectionSettings = settings,
      lastStreamId: Int = ClientStreamIds.Last) = {
    val parser = HttpHeaderParser(clientSettings.parserSettings, system.log)
    val transport = Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(Keep.both)
    Http2Blueprint
      .httpLayerClient(parser, clientSettings, system.log)
      .atopMat(Http2Blueprint.clientDemux(clientSettings, parser))(Keep.right)
      .joinMat(transport)(Keep.both)
      .addAttributes(Attributes(ClientStreamIds.Limit(lastStreamId)))
  }

  // The subscriber boundary can prefetch. Gate pulls from the real result outlet so that the second outcome
  // must survive retirement while only the first response's body is being consumed.
  private def oneResultAtATime[T]: Flow[T, T, () => Unit] =
    Flow.fromGraph(new GraphStageWithMaterializedValue[FlowShape[T, T], () => Unit] {
      private val in = Inlet[T]("oneResultAtATime.in")
      private val out = Outlet[T]("oneResultAtATime.out")
      override val shape: FlowShape[T, T] = FlowShape(in, out)

      override def createLogicAndMaterializedValue(attributes: Attributes): (GraphStageLogic, () => Unit) = {
        final class Logic extends GraphStageLogic(shape) with InHandler with OutHandler {
          private var permitted = false
          val allowNext = getAsyncCallback[Unit] { _ =>
            permitted = true
            pullIfPermitted()
          }
          private def pullIfPermitted(): Unit = if (permitted && isAvailable(out) && !hasBeenPulled(in)) {
            permitted = false
            pull(in)
          }
          override def onPull(): Unit = pullIfPermitted()
          override def onPush(): Unit = push(out, grab(in))
          setHandlers(in, out, this)
        }
        val logic = new Logic
        (logic, () => logic.allowNext.invoke(()))
      }
    })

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
      clientSettings: ClientConnectionSettings = settings,
      lastStreamId: Int = ClientStreamIds.Last) = {
    val addresses = new InetSocketAddress("127.0.0.1", 0)
    val connection = testConnection(clientSettings, lastStreamId).mapMaterializedValue {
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

  private class Transport(
      val wire: TestSubscriber.Probe[FrameEvent],
      val peer: TestPublisher.Probe[FrameEvent],
      decodedRequestPath: Boolean = false) {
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
      if (decodedRequestPath) {
        val decodedPath = request.keyValuePairs.collectFirst {
          case (":path", (value: Uri.Path, None)) => value.toString
        }
        decodedPath shouldBe Some(path)
      } else request.keyValuePairs should contain(":path" -> path)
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
      initialWireDemand: Int = 16,
      lastStreamId: Int = ClientStreamIds.Last) {
    private val clientSettings =
      if (oneByteEntityChunks) settings.mapHttp2Settings(_.withRequestEntityChunkSize(1)) else settings
    val ((requests, (terminator, (wire, peer))), responses) = TestSource[HttpRequest]()
      .viaMat(testConnection(clientSettings, lastStreamId))(Keep.both)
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
