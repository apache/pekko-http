/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2021-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.engine.http2

import scala.concurrent.Promise
import scala.concurrent.duration._

import org.apache.pekko
import pekko.event.Logging
import pekko.http.impl.engine.http2.FrameEvent.{
  DataFrame,
  GoAwayFrame,
  OutboundPushStart,
  ParsedHeadersFrame,
  PingFrame,
  Setting,
  SettingsAckFrame,
  SettingsFrame,
  WindowUpdateFrame
}
import pekko.http.impl.engine.http2.Http2Protocol.{ ErrorCode, SettingIdentifier }
import pekko.http.impl.engine.parsing.HttpHeaderParser
import pekko.http.impl.engine.rendering.DateHeaderRendering
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.model.{
  AttributeKeys,
  ErrorInfo,
  Http2ServerPushPlan,
  HttpMethod,
  HttpMethods,
  HttpRequest,
  HttpResponse,
  Trailer,
  Uri
}
import pekko.http.scaladsl.model.headers.{ Expect, RawHeader }
import pekko.http.scaladsl.settings.{ Http2ServerSettings, ServerSettings }
import pekko.stream.{ Attributes, FlowShape, Inlet, Outlet }
import pekko.stream.scaladsl.{ BidiFlow, Flow, Keep }
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler, StageLogging }
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.testkit.TestProbe
import pekko.util.{ ByteString, OptionVal }

/**
 * low-level tests testing Http2ServerDemux in isolation
 */
class Http2ServerDemuxSpec extends PekkoSpecWithMaterializer("""
    pekko.http.server.http2.log-frames = on
    pekko.stream.materializer.debug.fuzzing-mode = on
  """) {
  "Http2ServerDemux" should {
    "send the final response first when the request head is already rejected" in {
      val settings = ServerSettings(system).mapHttp2Settings(_.withMinCollectStrictEntitySize(0))
      val headerParser = HttpHeaderParser(settings.parserSettings, system.log)
      val server = Http2Blueprint.httpLayer(settings, system.log, DateHeaderRendering()).atop(
        Http2Blueprint.serverDemux(settings.http2Settings, Nil, upgraded = false, Some(settings -> headerParser)))
      val ((responseProducer, (frameConsumer, frameProducer)), requestConsumer) = TestSource[HttpResponse]()
        .viaMat(server.joinMat(Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(
          Keep.both))(Keep.right))(Keep.both)
        .toMat(TestSink[HttpRequest]())(Keep.both)
        .run()

      try {
        frameConsumer.request(10)
        requestConsumer.request(1)
        responseProducer.ensureSubscription()
        frameProducer.ensureSubscription()
        frameConsumer.expectNext() shouldBe a[SettingsFrame]
        frameProducer.sendNext(SettingsFrame(Nil))
        frameConsumer.expectNext() shouldBe SettingsAckFrame(Nil)

        // Start after header decoding with its typed error result, not an invalid wire fixture.
        val fields = Seq[(String, AnyRef)](
          ":method" -> HttpMethods.POST,
          ":scheme" -> "https",
          ":authority" -> Uri.Authority(Uri.Host("example.com")),
          ":path" -> (Uri.Path("/upload"), None),
          "expect" -> Expect.`100-continue`)
        frameProducer.sendNext(
          ParsedHeadersFrame(1, endStream = false, fields, None, Some(ErrorInfo("Rejected request head"))))

        // Do not filter informational HEADERS out: they must not precede the final response.
        frameConsumer.expectNext() match {
          case firstResponse: ParsedHeadersFrame =>
            firstResponse.streamId shouldBe 1
            firstResponse.keyValuePairs.toMap.get(":status") shouldBe Some("400")
          case other => fail(s"Expected final response HEADERS, got $other")
        }
        requestConsumer.expectNoMessage(100.millis)
      } finally {
        requestConsumer.cancel()
        frameConsumer.cancel()
      }
    }

    "carry a parsed native GET offer to the ordinary primary response without opening a child" in {
      val settings = ServerSettings(system).withTransparentHeadRequests(true)
        .mapHttp2Settings(_.withServerPushEnabled(true))
      val parser = HttpHeaderParser(settings.parserSettings, system.log)
      val renderer = new ResponseRendering(settings, system.log, DateHeaderRendering())
      val observed = Promise[Http2SubStream]()
      val tap = BidiFlow.fromFlows(
        Flow[Http2SubStream].map { primary =>
          val _ = observed.trySuccess(primary)
          primary
        },
        Flow[Http2SubStream])
      val demux = Http2Blueprint.serverDemux(settings.http2Settings, Nil, upgraded = false, Some(settings -> parser))
        .addAttributes(Attributes(new Http2ServerPush.Metadata(renderer)))
      val server = Http2Blueprint.httpLayerWithPushMetadata(settings, system.log, renderer).atop(tap).atop(demux)
      val ((responses, (outgoing, incoming)), requests) = TestSource[HttpResponse]()
        .viaMat(server.joinMat(Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(
          Keep.both))(Keep.right))(Keep.both)
        .toMat(TestSink[HttpRequest]())(Keep.both)
        .run()

      val uri = Uri("https://example.org/home")
      def ordinaryRequest(id: Int, method: HttpMethod): ParsedHeadersFrame =
        ParsedHeadersFrame(id, endStream = true,
          Vector(
            ":method" -> method,
            ":scheme" -> "https",
            ":authority" -> uri.authority,
            ":path" -> (uri.path -> uri.rawQueryString)),
          None, None)

      try {
        outgoing.request(6)
        requests.request(2)
        outgoing.expectNext() shouldBe a[SettingsFrame]
        val peerSettings = Seq(Setting(SettingIdentifier.SETTINGS_ENABLE_PUSH, 1))
        incoming.sendNext(SettingsFrame(peerSettings))
        outgoing.expectNext() shouldBe SettingsAckFrame(peerSettings)

        incoming.sendNext(ordinaryRequest(1, HttpMethods.GET))
        val parent = requests.expectNext()
        parent.uri.toString shouldBe "https://example.org/home"
        val main = HttpResponse(entity = "home").addAttribute(Http2.streamId, 1)
        val companion = HttpResponse(entity = "asset")
        val target = Uri("/asset.css")
        val plan = Http2ServerPushPlan(target, companion)
        responses.sendNext(main.withHttp2ServerPush(parent, plan))

        val offer = Http2ServerPush.pendingOffer(observed.future.futureValue).getOrElse(fail("Expected a local offer"))
        offer.parent.streamId shouldBe 1
        offer.origin.toString shouldBe "https://example.org/home"
        offer.target.toString shouldBe "/asset.css"
        (offer.response eq companion) shouldBe true
        val head = outgoing.expectNext().asInstanceOf[ParsedHeadersFrame]
        head.streamId shouldBe 1
        head.keyValuePairs should contain(":status" -> "200")
        outgoing.expectNext() shouldBe DataFrame(1, endStream = true, ByteString("home"))

        // Transparent HEAD appears as GET to the application, but it is not eligible on the wire.
        incoming.sendNext(ordinaryRequest(3, HttpMethods.HEAD))
        val headRequest = requests.expectNext()
        headRequest.method shouldBe HttpMethods.GET
        val headResponse = HttpResponse().addAttribute(Http2.streamId, 3)
        val declined = headResponse.withHttp2ServerPush(headRequest, plan)
        (declined eq headResponse) shouldBe true
        responses.sendNext(declined)
        val next = outgoing.expectNext().asInstanceOf[ParsedHeadersFrame]
        next.streamId shouldBe 3
        next.endStream shouldBe true
        next.keyValuePairs should contain(":status" -> "200")
      } finally {
        requests.cancel()
        outgoing.cancel()
      }
    }

    "not pull twice when started with initial RemoteSettings from HTTP/1.1 Upgrade" in {
      val settings = Http2ServerSettings("")
      val initialRemoteSettings = Seq[Setting](
        (SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 100),
        (SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, 335),
        (SettingIdentifier.SETTINGS_ENABLE_PUSH, 0))
      val bidi = BidiFlow.fromGraph(new Http2ServerDemux(settings, initialRemoteSettings, upgraded = true))

      val ((substreamProducer, (frameConsumer, frameProducer)), substreamConsumer) = TestSource[Http2SubStream]()
        .viaMat(bidi.joinMat(Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(
          Keep.both))(Keep.right))(Keep.both)
        .toMat(TestSink[Http2SubStream]())(Keep.both)
        .run()

      frameConsumer.request(1000)
      substreamProducer.ensureSubscription()
      substreamConsumer.request(1000)
      frameProducer.ensureSubscription()

      // The request is taken from the HTTP/1.1 request that had the Upgrade
      // header and is passed to the handler code 'directly', bypassing the demux stage,
      // so the first thing the demux stage sees of this request is the response:
      val response = ParsedHeadersFrame(streamId = 1, endStream = true, Seq((":status", "200")), None, None)
      substreamProducer.sendNext(new Http2SubStream(
        response,
        OptionVal.None,
        Left(ByteString.empty),
        Map.empty))

      frameConsumer.expectNext() shouldBe an[SettingsFrame]
      // The client could send an 'ack' here, but doesn't need to
      // frameProducer.sendNext(SettingsAckFrame(frame.asInstanceOf[SettingsFrame].settings))

      frameConsumer.expectNext() shouldBe response
    }

    "drain a completed request entity in order when consumption starts after the final DATA" in {
      val settings = Http2ServerSettings("").withMinCollectStrictEntitySize(0).withRequestEntityChunkSize(3)
      val bidi = BidiFlow.fromGraph(new Http2ServerDemux(settings, Nil, upgraded = false))

      val ((responseProducer, (frameConsumer, frameProducer)), requestConsumer) = TestSource[Http2SubStream]()
        .viaMat(bidi.joinMat(Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(
          Keep.both))(Keep.right))(Keep.both)
        .toMat(TestSink[Http2SubStream]())(Keep.both)
        .run()

      try {
        frameConsumer.request(8)
        val serverSettings = frameConsumer.expectNext().asInstanceOf[SettingsFrame]
        frameProducer.sendNext(SettingsFrame(Nil))
        frameProducer.sendNext(FrameEvent.SettingsAckFrame(serverSettings.settings))
        frameConsumer.expectNext() shouldBe FrameEvent.SettingsAckFrame(Nil)

        val requestHeaders = ParsedHeadersFrame(1, endStream = false,
          Seq(":method" -> "POST", ":scheme" -> "https", ":authority" -> "example.test", ":path" -> "/first"),
          None, None)
        frameProducer.sendNext(requestHeaders)
        val request = requestConsumer.requestNext()
        request.initialHeaders shouldBe requestHeaders

        val response = ParsedHeadersFrame(1, endStream = true, Seq(":status" -> "200"), None, None)
        responseProducer.sendNext(Http2SubStream(response, OptionVal.None, Left(ByteString.empty), Map.empty))
        frameConsumer.expectNext() shouldBe response

        frameProducer.sendNext(FrameEvent.DataFrame(1, endStream = false, ByteString("ab")))
        frameProducer.sendNext(FrameEvent.DataFrame(1, endStream = false, ByteString("cde")))
        frameProducer.sendNext(FrameEvent.DataFrame(1, endStream = true, ByteString("fghi")))

        // Observing the later request proves the final DATA was handled before we start consuming the first entity.
        val siblingHeaders = ParsedHeadersFrame(3, endStream = true,
          Seq(":method" -> "GET", ":scheme" -> "https", ":authority" -> "example.test", ":path" -> "/second"),
          None, None)
        frameProducer.sendNext(siblingHeaders)
        requestConsumer.requestNext().initialHeaders shouldBe siblingHeaders

        val body = request.createEntity(-1L, OptionVal.None).dataBytes
          .fold(ByteString.empty)(_ ++ _)
          .runWith(TestSink[ByteString]())
        body.request(1)
        body.expectNext(ByteString("abcdefghi"))
        body.expectComplete()
      } finally {
        frameConsumer.cancel()
        requestConsumer.cancel()
      }
    }

    "release only the response on the stream granted more send credit" in {
      val bidi = BidiFlow.fromGraph(new Http2ServerDemux(Http2ServerSettings(""), Nil, upgraded = false))
      val ((responses, (outgoingFrames, incomingFrames)), requests) = TestSource[Http2SubStream]()
        .viaMat(bidi.joinMat(Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(
          Keep.both))(Keep.right))(Keep.both)
        .toMat(TestSink[Http2SubStream]())(Keep.both)
        .run()

      try {
        outgoingFrames.request(8)
        requests.request(2)
        outgoingFrames.expectNext() shouldBe a[SettingsFrame]
        val initialCredit = 2
        val remoteSettings = Seq(Setting(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, initialCredit))
        incomingFrames.sendNext(SettingsFrame(remoteSettings))
        outgoingFrames.expectNext() shouldBe SettingsAckFrame(remoteSettings)
        incomingFrames.sendNext(SettingsAckFrame(Nil))

        def startResponse(streamId: Int, data: ByteString): Unit = {
          val uri = Uri(s"https://example.test/response-$streamId")
          val request = ParsedHeadersFrame(streamId, endStream = true,
            Seq(
              ":method" -> HttpMethods.GET,
              ":scheme" -> uri.scheme,
              ":authority" -> uri.authority,
              ":path" -> (uri.path, uri.rawQueryString)), None, None)
          incomingFrames.sendNext(request)
          requests.expectNext().initialHeaders shouldBe request

          val response = ParsedHeadersFrame(streamId, endStream = false, Seq(":status" -> "200"), None, None)
          responses.sendNext(Http2SubStream(response, OptionVal.None, Left(data), Map.empty))
          outgoingFrames.expectNext() shouldBe response
          outgoingFrames.expectNext() shouldBe DataFrame(streamId, endStream = false, data.take(initialCredit))
        }

        val firstData = ByteString("alpha")
        val secondData = ByteString("orange")
        startResponse(1, firstData)
        startResponse(3, secondData)

        val firstRemainder = firstData.drop(initialCredit)
        incomingFrames.sendNext(WindowUpdateFrame(1, firstRemainder.length))
        outgoingFrames.expectNext() shouldBe DataFrame(1, endStream = true, firstRemainder)
        // Demand is still pending on the connection; response 3 needs a grant of its own.
        outgoingFrames.expectNoMessage(100.millis)

        val secondRemainder = secondData.drop(initialCredit)
        incomingFrames.sendNext(WindowUpdateFrame(3, secondRemainder.length))
        outgoingFrames.expectNext() shouldBe DataFrame(3, endStream = true, secondRemainder)
      } finally {
        outgoingFrames.cancel()
        requests.cancel()
      }
    }

    "share connection send credit between two response bodies" in {
      val demux = BidiFlow.fromGraph(new Http2ServerDemux(Http2ServerSettings(""), Nil, upgraded = false))
      val ((responses, (outgoingFrames, incomingFrames)), requests) = TestSource[Http2SubStream]()
        .viaMat(demux.joinMat(Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(
          Keep.both))(Keep.right))(Keep.both)
        .toMat(TestSink[Http2SubStream]())(Keep.both)
        .run()

      try {
        requests.request(3)
        val serverSettings = outgoingFrames.requestNext() match {
          case frame: SettingsFrame => frame.settings
          case other                => fail(s"Expected server SETTINGS, got $other")
        }
        incomingFrames.sendNext(SettingsFrame(Nil))
        outgoingFrames.requestNext() shouldBe SettingsAckFrame(Nil)
        incomingFrames.sendNext(SettingsAckFrame(serverSettings))

        def submitResponse(streamId: Int, body: ByteString): ParsedHeadersFrame = {
          val uri = Uri(s"https://example.test/report-$streamId")
          val request = ParsedHeadersFrame(streamId, endStream = true,
            Seq(
              ":method" -> HttpMethods.GET,
              ":scheme" -> uri.scheme,
              ":authority" -> uri.authority,
              ":path" -> (uri.path, uri.rawQueryString)), None, None)
          incomingFrames.sendNext(request)
          requests.expectNext().initialHeaders shouldBe request

          val response = ParsedHeadersFrame(streamId, endStream = false, Seq(":status" -> "200"), None, None)
          responses.sendNext(Http2SubStream(response, OptionVal.None, Left(body), Map.empty))
          response
        }

        def dataFrame(event: FrameEvent): DataFrame = event match {
          case frame: DataFrame => frame
          case other            => fail(s"Expected a DATA frame, got $other")
        }

        // Only sending DATA can reduce the fixed initial connection window (RFC 9113 section 6.9.1).
        val sharedCredit = 8
        val earlierBody = ByteString(Array.fill[Byte](Http2Protocol.InitialWindowSize - sharedCredit)('a'.toByte))
        val earlierHeaders = submitResponse(1, earlierBody)
        outgoingFrames.requestNext() shouldBe earlierHeaders
        within(3.seconds) {
          var offset = 0
          var ended = false
          while (!ended) {
            val frame = dataFrame(outgoingFrames.requestNext())
            frame.streamId shouldBe 1
            val nextOffset = offset + frame.payload.length
            frame.payload shouldBe earlierBody.slice(offset, nextOffset)
            offset = nextOffset
            ended = frame.endStream
          }
          offset shouldBe earlierBody.size
        }

        val bodies = Map(3 -> ByteString("violet"), 5 -> ByteString("orange"))
        val expectedHeaders = Map(3 -> submitResponse(3, bodies(3)), 5 -> submitResponse(5, bodies(5)))
        var received = Map(3 -> ByteString.empty, 5 -> ByteString.empty)
        var receivedHeaders = Set.empty[Int]
        var ended = Set.empty[Int]
        def receiveFrame(): Unit = outgoingFrames.expectNext() match {
          case frame: ParsedHeadersFrame =>
            frame shouldBe expectedHeaders(frame.streamId)
            receivedHeaders should not contain (frame.streamId)
            receivedHeaders += frame.streamId
          case frame: DataFrame =>
            val expected = bodies(frame.streamId)
            receivedHeaders should contain(frame.streamId)
            ended should not contain (frame.streamId)
            val data = received(frame.streamId) ++ frame.payload
            data shouldBe expected.take(data.length)
            received += frame.streamId -> data
            if (frame.endStream) {
              data shouldBe expected
              ended += frame.streamId
            }
          case other => fail(s"Expected response HEADERS or DATA, got $other")
        }

        // Either response can use the shared allowance first. Leave downstream demand pending.
        outgoingFrames.request(16)
        def bytesReceived: Int = received.valuesIterator.map(_.length).sum
        within(3.seconds) {
          while (bytesReceived < sharedCredit) receiveFrame()
          bytesReceived shouldBe sharedCredit
          receivedHeaders shouldBe bodies.keySet
          outgoingFrames.expectNoMessage(100.millis)
        }

        // Replenish exactly the bytes still queued, at connection scope only.
        val queuedBytes = bodies.valuesIterator.map(_.size).sum - sharedCredit
        incomingFrames.sendNext(WindowUpdateFrame(Http2Protocol.NoStreamId, queuedBytes))
        within(3.seconds) {
          while (ended.size < bodies.size) receiveFrame()
        }
        received shouldBe bodies
      } finally {
        outgoingFrames.cancel()
        requests.cancel()
      }
    }
  }

  "The private HTTP/2 push delivery graph" should {
    "retain peer push opt-out until a later SETTINGS update enables it" in {
      val fixture = new PushDeliveryFixture()
      import fixture._
      try {
        handshake(enablePush = false)
        applyPeerSettings(Nil)
        expectPrimaryOnlyForOffer(1, HttpResponse())

        applyPeerSettings(Seq(Setting(SettingIdentifier.SETTINGS_ENABLE_PUSH, 1)))
        val started = open(3, HttpResponse())
        started.childHeaders.streamId shouldBe 2
        started.childHeaders.endStream shouldBe true
        expectPrimary(3)
      } finally fixture.close()
    }

    "finish an empty pushed response with trailers and reuse the one owned child slot" in {
      val fixture = new PushDeliveryFixture()
      import fixture._
      try {
        handshake()
        val companion = HttpResponse().addAttribute(AttributeKeys.trailer, Trailer(RawHeader("x-result", "saved")))
        val first = open(1, companion)
        first.childHeaders.streamId shouldBe 2
        first.childHeaders.endStream shouldBe false
        expectPrimary(1)
        val trailer = outgoing.requestNext().asInstanceOf[ParsedHeadersFrame]
        trailer.streamId shouldBe 2
        trailer.endStream shouldBe true
        trailer.keyValuePairs shouldBe Seq("x-result" -> "saved")

        val second = open(3, HttpResponse())
        second.childHeaders.streamId shouldBe 4
        second.childHeaders.endStream shouldBe true
        expectPrimary(3)
      } finally fixture.close()
    }

    "finish an owned child whose send credit returns after local graceful shutdown begins" in {
      val fixture = new PushDeliveryFixture(Setting(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, 0))
      import fixture._
      try {
        handshake()
        val started = open(1, HttpResponse(entity = "asset"))
        started.childHeaders.streamId shouldBe 2
        started.childHeaders.endStream shouldBe false
        expectPrimary(1)

        val done = terminator.terminate(1.minute)(system.dispatcher)
        val goAway = outgoing.requestNext().asInstanceOf[GoAwayFrame]
        goAway.lastStreamId shouldBe 1
        goAway.errorCode shouldBe ErrorCode.NO_ERROR
        incoming.sendNext(WindowUpdateFrame(2, 5))
        outgoing.requestNext() shouldBe DataFrame(2, endStream = true, ByteString("asset"))
        outgoing.expectComplete()
        done.futureValue
      } finally fixture.close()
    }
  }

  private final class PushDeliveryFixture(initialPeerSettings: Setting*) {
    private val settings = ServerSettings(system).mapHttp2Settings(_.withServerPushEnabled(true))
    private val parser = HttpHeaderParser(settings.parserSettings, system.log)
    private val renderer = new ResponseRendering(settings, system.log, DateHeaderRendering())
    private val demux =
      Http2Blueprint.serverDemux(settings.http2Settings, Nil, upgraded = false, Some(settings -> parser))
        .addAttributes(Attributes(new Http2ServerPush.Metadata(renderer, deliver = true)))
    private val server =
      Http2Blueprint.httpLayerWithPushMetadata(settings, system.log, renderer).atopMat(demux)(Keep.right)
    val ((responses, (terminator, (outgoing, incoming))), requests) = TestSource[HttpResponse]()
      .viaMat(server.joinMat(Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(
        Keep.both))(Keep.both))(Keep.both)
      .toMat(TestSink[HttpRequest]())(Keep.both)
      .run()

    def handshake(enablePush: Boolean = true): Unit = {
      outgoing.requestNext() shouldBe a[SettingsFrame]
      val permission = Setting(SettingIdentifier.SETTINGS_ENABLE_PUSH, if (enablePush) 1 else 0)
      applyPeerSettings(permission +: initialPeerSettings)
    }

    def applyPeerSettings(peerSettings: Seq[Setting]): Unit = {
      incoming.sendNext(SettingsFrame(peerSettings))
      outgoing.requestNext() shouldBe SettingsAckFrame(peerSettings)
    }

    def open(parentId: Int, companion: HttpResponse): OutboundPushStart = {
      val start = nextForOffer(parentId, companion).asInstanceOf[OutboundPushStart]
      start.parentStreamId shouldBe parentId
      start
    }

    def expectPrimaryOnlyForOffer(parentId: Int, companion: HttpResponse): Unit =
      checkPrimary(parentId, nextForOffer(parentId, companion))

    private def nextForOffer(parentId: Int, companion: HttpResponse): FrameEvent = {
      val origin = Uri("https://example.org/home")
      requests.request(1)
      incoming.sendNext(ParsedHeadersFrame(parentId, endStream = true,
        Seq(
          ":method" -> HttpMethods.GET,
          ":scheme" -> "https",
          ":authority" -> origin.authority,
          ":path" -> (origin.path -> origin.rawQueryString)),
        None, None))
      val request = requests.expectNext()
      val primary = HttpResponse().addAttribute(Http2.streamId, parentId)
      val response = primary.withHttp2ServerPush(request, Http2ServerPushPlan(Uri("/asset.css"), companion))

      val demand = TestProbe()
      system.eventStream.subscribe(demand.ref, classOf[Logging.Debug])
      try {
        outgoing.request(1)
        val _ = demand.fishForMessage(3.seconds) {
          case event: Logging.Debug =>
            event.logClass == classOf[Http2ServerDemux] && event.message == "Changing state from Idle to WaitingForData"
          case _ => false
        }
        responses.sendNext(response)
        outgoing.expectNext()
      } finally system.eventStream.unsubscribe(demand.ref)
    }

    def expectPrimary(id: Int): Unit =
      checkPrimary(id, outgoing.requestNext())

    private def checkPrimary(id: Int, frame: FrameEvent): Unit = {
      val primary = frame.asInstanceOf[ParsedHeadersFrame]
      primary.streamId shouldBe id
      primary.endStream shouldBe true
      primary.keyValuePairs should contain(":status" -> "200")
    }

    def close(): Unit = {
      requests.cancel()
      outgoing.cancel()
    }
  }

  "The HTTP/2 multiplexer optional-control handoff" should {
    "prepare an optional item only once when actual downstream demand is available" in {
      val witness = new OptionalControlWitness
      val (commands, frames) = TestSource[Http2Multiplexer => Unit]().via(witness)
        .toMat(TestSink[FrameEvent]())(Keep.both).run()
      val optional = PingFrame(ack = false, ByteString("optional"))

      def attempt(): (Boolean, Int) = {
        val result = Promise[(Boolean, Int)]()
        commands.sendNext { mux =>
          var prepared = 0
          val handedOff = mux.tryPushOptionalControlFrame {
            prepared += 1
            Some(optional)
          }
          result.success((handedOff, prepared))
        }
        result.future.futureValue
      }

      try {
        attempt() shouldBe ((false, 0))

        frames.request(1)
        witness.firstDemand.future.futureValue
        val noItem = Promise[Boolean]()
        commands.sendNext { mux =>
          val _ = noItem.success(mux.tryPushOptionalControlFrame(None))
        }
        noItem.future.futureValue shouldBe false
        attempt() shouldBe ((true, 1))
        frames.expectNext(optional)

        // The successful optional item used the demand. Neither rejected item is saved behind it.
        attempt() shouldBe ((false, 0))
        val settings = Seq(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 2))
        commands.sendNext { mux =>
          val _ = mux.applyAndAcknowledgeSettings(settings)(true)
        }
        frames.requestNext() shouldBe SettingsAckFrame(settings)
      } finally {
        frames.cancel()
      }
    }

    "keep the accepted SETTINGS acknowledgment ahead of any optional item" in {
      val witness = new OptionalControlWitness
      val (commands, frames) = TestSource[Http2Multiplexer => Unit]().via(witness)
        .toMat(TestSink[FrameEvent]())(Keep.both).run()

      try {
        frames.request(1)
        witness.firstDemand.future.futureValue
        val result = Promise[(Boolean, Boolean, Int)]()
        val settings = Seq(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 2))
        commands.sendNext { mux =>
          var handedOff = false
          var prepared = 0
          val accepted = mux.applyAndAcknowledgeSettings(settings) {
            handedOff = mux.tryPushOptionalControlFrame {
              prepared += 1
              Some(PingFrame(ack = false, ByteString("optional")))
            }
            true
          }
          result.success((accepted, handedOff, prepared))
        }
        result.future.futureValue shouldBe ((true, false, 0))
        frames.expectNext(SettingsAckFrame(settings))
      } finally {
        frames.cancel()
      }
    }
  }

  // Supplies demand and observes emitted events; all control and ACK ordering is the production mux.
  private final class OptionalControlWitness extends GraphStage[FlowShape[Http2Multiplexer => Unit, FrameEvent]] {
    val firstDemand: Promise[Unit] = Promise()
    private val commands = Inlet[Http2Multiplexer => Unit]("OptionalControlWitness.commands")
    private val frames = Outlet[FrameEvent]("OptionalControlWitness.frames")
    override val shape: FlowShape[Http2Multiplexer => Unit, FrameEvent] = FlowShape(commands, frames)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with StageLogging with Http2MultiplexerSupport {
        override val isServer: Boolean = true
        override val settings: Http2ServerSettings = Http2ServerSettings("")
        override def allowReadingIncomingFrames(allow: Boolean): Unit = ()
        override def distributeWindowDeltaToAllStreams(delta: Int): Unit = ()
        override def frameOutFinished(): Unit = ()
        override def onAllDataFlushed(): Unit = ()
        override def pushFrameOut(frame: FrameEvent): Unit = push(frames, frame)
        override def pullNextFrame(streamId: Int, maxSize: Int): PullFrameResult =
          throw new IllegalStateException("The control-only witness has no response bodies")

        private val mux = createMultiplexer(StreamPrioritizer.First)
        override def preStart(): Unit = pull(commands)

        setHandler(commands,
          new InHandler {
            override def onPush(): Unit = {
              grab(commands)(mux)
              pull(commands)
            }
          })
        setHandler(frames,
          new OutHandler {
            override def onPull(): Unit = {
              mux.onPull()
              val _ = firstDemand.trySuccess(())
            }
          })
      }
  }
}
