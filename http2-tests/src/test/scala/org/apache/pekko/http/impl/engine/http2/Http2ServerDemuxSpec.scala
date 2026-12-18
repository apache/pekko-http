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

import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.engine.http2.FrameEvent.{
  DataFrame,
  ParsedHeadersFrame,
  PingFrame,
  RstStreamFrame,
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
  EntityStreamException,
  ErrorInfo,
  HttpEntity,
  HttpMethods,
  HttpRequest,
  HttpResponse,
  Uri
}
import pekko.http.scaladsl.model.headers.Expect
import pekko.http.scaladsl.settings.{ Http2ServerSettings, ServerSettings }
import pekko.stream.scaladsl.{ BidiFlow, Flow, Keep }
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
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

    for (minCollect <- Seq(0, 32)) {
      s"close only the affected stream for preclassified request trailer errors at threshold $minCollect" in {
        val settings = Http2ServerSettings("")
          .withMinCollectStrictEntitySize(minCollect)
          .withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize)
          .withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize)
        val bidi = BidiFlow.fromGraph(new Http2ServerDemux(settings, Nil, upgraded = false))
        val ((responseProducer, (frameConsumer, frameProducer)), requestConsumer) = TestSource[Http2SubStream]()
          .viaMat(bidi.joinMat(Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(
            Keep.both))(Keep.right))(Keep.both)
          .toMat(TestSink[Http2SubStream]())(Keep.both)
          .run()

        try {
          frameConsumer.request(8)
          requestConsumer.request(1)
          responseProducer.ensureSubscription()
          frameProducer.ensureSubscription()
          val serverSettings = frameConsumer.expectNext().asInstanceOf[SettingsFrame]
          frameProducer.sendNext(SettingsFrame(Nil))
          frameProducer.sendNext(SettingsAckFrame(serverSettings.settings))
          frameConsumer.expectNext() shouldBe SettingsAckFrame(Nil)

          val body = ByteString("ok")
          val initial = ParsedHeadersFrame(1, endStream = false,
            Seq(":method" -> "POST", ":scheme" -> "https", ":authority" -> "example.test", ":path" -> "/upload",
              "content-length" -> "2"),
            None, None)
          frameProducer.sendNext(initial)
          val streamedChunks =
            if (minCollect == 0) {
              val request = requestConsumer.expectNext()
              request.initialHeaders shouldBe initial
              val chunks = request.createEntity(body.length.toLong, OptionVal.None) match {
                case HttpEntity.Chunked(_, source) => source.runWith(TestSink[HttpEntity.ChunkStreamPart]())
                case other                         => fail(s"Expected a streamed request entity, got $other")
              }
              chunks.request(2)
              requestConsumer.request(1)
              Some(chunks)
            } else None

          try {
            frameProducer.sendNext(DataFrame(1, endStream = false, body))
            streamedChunks.foreach(_.expectNext(HttpEntity.Chunk(body)))
            // Inject classification metadata after decoding, not malformed wire bytes.
            frameProducer.sendNext(ParsedHeadersFrame(1, endStream = true, Nil, None,
              Some(ErrorInfo("Preclassified request trailer error"))))
            frameConsumer.expectNext() shouldBe RstStreamFrame(1, ErrorCode.PROTOCOL_ERROR)
            streamedChunks.foreach { chunks =>
              chunks.expectError() shouldBe an[EntityStreamException]
            }

            val followUp = ParsedHeadersFrame(3, endStream = true,
              Seq(":method" -> "GET", ":scheme" -> "https", ":authority" -> "example.test", ":path" -> "/next"),
              None, None)
            frameProducer.sendNext(followUp)
            requestConsumer.expectNext().initialHeaders shouldBe followUp
            val response = ParsedHeadersFrame(3, endStream = true, Seq(":status" -> "200"), None, None)
            responseProducer.sendNext(
              Http2SubStream(response, OptionVal.None, Left(ByteString.empty), Map.empty, OptionVal.None))
            frameConsumer.expectNext() shouldBe response
          } finally streamedChunks.foreach(_.cancel())
        } finally {
          requestConsumer.cancel()
          frameConsumer.cancel()
        }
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
        Map.empty,
        OptionVal.None))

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
        responseProducer.sendNext(
          Http2SubStream(response, OptionVal.None, Left(ByteString.empty), Map.empty, OptionVal.None))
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

    "return only connection receive credit when the application cancels a buffered request entity" in {
      val windowSize = Http2Protocol.InitialWindowSize
      val settings = Http2ServerSettings("")
        .withIncomingConnectionLevelBufferSize(windowSize)
        .withMinCollectStrictEntitySize(0)
      val bidi = BidiFlow.fromGraph(new Http2ServerDemux(settings, Nil, upgraded = false))

      val ((_, (outgoingFrames, incomingFrames)), requests) = TestSource[Http2SubStream]()
        .viaMat(bidi.joinMat(Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(
          Keep.both))(Keep.right))(Keep.both)
        .toMat(TestSink[Http2SubStream]())(Keep.both)
        .run()

      try {
        outgoingFrames.request(8)
        val serverSettings = outgoingFrames.expectNext().asInstanceOf[SettingsFrame]
        incomingFrames.sendNext(SettingsFrame(Nil))
        incomingFrames.sendNext(SettingsAckFrame(serverSettings.settings))
        outgoingFrames.expectNext() shouldBe SettingsAckFrame(Nil)

        val streamId = 1
        val requestHeaders = ParsedHeadersFrame(streamId, endStream = false,
          Seq(":method" -> "POST", ":scheme" -> "https", ":authority" -> "example.test", ":path" -> "/upload"),
          None, None)
        incomingFrames.sendNext(requestHeaders)
        val request = requests.requestNext()

        // Once released, the outstanding credit will be strictly below the existing half-window threshold.
        val body = ByteString(new Array[Byte](windowSize - windowSize / 2 + 1))
        body.grouped(Http2Protocol.InitialMaxFrameSize).foreach { chunk =>
          incomingFrames.sendNext(DataFrame(streamId, endStream = false, chunk))
        }

        // Ordered markers check for unexpected updates without sleeps or demand for the request body.
        val beforeCancel = ByteString("before!!")
        incomingFrames.sendNext(PingFrame(ack = false, beforeCancel))
        outgoingFrames.expectNext() shouldBe PingFrame(ack = true, beforeCancel)

        val entity = request.data.toOption.getOrElse(fail("Expected a streamed request entity"))
        entity.runWith(TestSink[Any]()).cancel()
        // the stream is kept for the response, so it is not reset here
        outgoingFrames.expectNext() shouldBe WindowUpdateFrame(Http2Protocol.NoStreamId, body.size)

        val afterCancel = ByteString("after!!!")
        incomingFrames.sendNext(PingFrame(ack = false, afterCancel))
        outgoingFrames.expectNext() shouldBe PingFrame(ack = true, afterCancel)
      } finally {
        outgoingFrames.cancel()
        requests.cancel()
      }
    }

    Seq("streamed" -> 0, "still collecting" -> 2).foreach { case (description, minCollectSize) =>
      s"restore only shared receive credit for a $description request cancelled by the peer" in {
        val initialWindow = Http2Protocol.InitialWindowSize
        // One byte is enough to cross the stock controller's low-water mark when it is released.
        // The peer still has initialWindow - 1 bytes available throughout this request.
        val settings = Http2ServerSettings("")
          .withIncomingConnectionLevelBufferSize(2 * initialWindow)
          .withMinCollectStrictEntitySize(minCollectSize)
        val bidi = BidiFlow.fromGraph(new Http2ServerDemux(settings, Nil, upgraded = false))
        val ((_, (outgoing, incoming)), requests) = TestSource[Http2SubStream]()
          .viaMat(bidi.joinMat(Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(
            Keep.both))(Keep.right))(Keep.both)
          .toMat(TestSink[Http2SubStream]())(Keep.both)
          .run()

        try {
          outgoing.request(8)
          requests.request(1)
          val serverSettings = outgoing.expectNext().asInstanceOf[SettingsFrame]
          incoming.sendNext(SettingsFrame(Nil))
          incoming.sendNext(SettingsAckFrame(serverSettings.settings))
          outgoing.expectNext() shouldBe SettingsAckFrame(Nil)

          val streamId = 1
          val headers = ParsedHeadersFrame(streamId, endStream = false,
            Seq(":method" -> "POST", ":scheme" -> "https", ":authority" -> "example.test", ":path" -> "/upload"),
            None, None)
          incoming.sendNext(headers)
          if (minCollectSize == 0) requests.expectNext().initialHeaders shouldBe headers
          incoming.sendNext(DataFrame(streamId, endStream = false, ByteString("x")))
          val before = ByteString("before!!")
          incoming.sendNext(PingFrame(ack = false, before))
          outgoing.expectNext() shouldBe PingFrame(ack = true, before)

          incoming.sendNext(RstStreamFrame(streamId, ErrorCode.CANCEL))
          outgoing.expectNext() shouldBe WindowUpdateFrame(Http2Protocol.NoStreamId, initialWindow + 1)
          val after = ByteString("after!!!")
          incoming.sendNext(PingFrame(ack = false, after))
          outgoing.expectNext() shouldBe PingFrame(ack = true, after)
        } finally {
          outgoing.cancel()
          requests.cancel()
        }
      }
    }

    "restore shared receive credit when trailers end a request short of its content-length" in {
      val initialWindow = Http2Protocol.InitialWindowSize
      // One byte is enough to cross the stock controller's low-water mark when it is released.
      val settings = Http2ServerSettings("")
        .withIncomingConnectionLevelBufferSize(2 * initialWindow)
        .withMinCollectStrictEntitySize(0)
      val bidi = BidiFlow.fromGraph(new Http2ServerDemux(settings, Nil, upgraded = false))
      val ((_, (outgoing, incoming)), requests) = TestSource[Http2SubStream]()
        .viaMat(bidi.joinMat(Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(
          Keep.both))(Keep.right))(Keep.both)
        .toMat(TestSink[Http2SubStream]())(Keep.both)
        .run()

      try {
        outgoing.request(8)
        requests.request(1)
        val serverSettings = outgoing.expectNext().asInstanceOf[SettingsFrame]
        incoming.sendNext(SettingsFrame(Nil))
        incoming.sendNext(SettingsAckFrame(serverSettings.settings))
        outgoing.expectNext() shouldBe SettingsAckFrame(Nil)

        val streamId = 1
        val headers = ParsedHeadersFrame(streamId, endStream = false,
          Seq(":method" -> "POST", ":scheme" -> "https", ":authority" -> "example.test", ":path" -> "/upload",
            "content-length" -> "2"),
          None, None)
        incoming.sendNext(headers)
        requests.expectNext().initialHeaders shouldBe headers
        // one byte short of the declared content-length, left unread by the application
        incoming.sendNext(DataFrame(streamId, endStream = false, ByteString("x")))
        val before = ByteString("before!!")
        incoming.sendNext(PingFrame(ack = false, before))
        outgoing.expectNext() shouldBe PingFrame(ack = true, before)

        incoming.sendNext(ParsedHeadersFrame(streamId, endStream = true, Seq("x-trailer" -> "value"), None, None))
        outgoing.expectNext() shouldBe RstStreamFrame(streamId, ErrorCode.PROTOCOL_ERROR)
        outgoing.expectNext() shouldBe WindowUpdateFrame(Http2Protocol.NoStreamId, initialWindow + 1)
        val after = ByteString("after!!!")
        incoming.sendNext(PingFrame(ack = false, after))
        outgoing.expectNext() shouldBe PingFrame(ack = true, after)
      } finally {
        outgoing.cancel()
        requests.cancel()
      }
    }

    for {
      (bodyDescription, responseData) <- Seq("without a body" -> ByteString.empty,
        "with a body" -> ByteString("bad request"))
      (peerDescription, peerEnded) <- Seq("has ended" -> true, "is still sending" -> false)
    } {
      s"release the buffered data of a malformed request the peer $peerDescription and restore its connection " +
      s"credit once, after a 400 $bodyDescription" in {
        val initialWindow = Http2Protocol.InitialWindowSize
        // With this limit the connection-level window is only topped up once less than `initialWindow` bytes are
        // outstanding or buffered, and the size of the update shows how many bytes are still counted as buffered.
        val settings = Http2ServerSettings("")
          .withIncomingConnectionLevelBufferSize(2 * initialWindow)
          .withMinCollectStrictEntitySize(0)
        val bidi = BidiFlow.fromGraph(new Http2ServerDemux(settings, Nil, upgraded = false))
        val ((responses, (outgoing, incoming)), requests) = TestSource[Http2SubStream]()
          .viaMat(bidi.joinMat(Flow.fromSinkAndSourceMat(TestSink[FrameEvent](), TestSource[FrameEvent]())(
            Keep.both))(Keep.right))(Keep.both)
          .toMat(TestSink[Http2SubStream]())(Keep.both)
          .run()

        def expectNothingBeforePingAck(marker: String): Unit = {
          incoming.sendNext(PingFrame(ack = false, ByteString(marker)))
          outgoing.expectNext() shouldBe PingFrame(ack = true, ByteString(marker))
        }
        def requestHeaders(streamId: Int): ParsedHeadersFrame =
          ParsedHeadersFrame(streamId, endStream = false,
            Seq(":method" -> "POST", ":scheme" -> "https", ":authority" -> "example.test", ":path" -> "/upload"),
            None, None)

        try {
          outgoing.request(20)
          requests.request(2)
          val serverSettings = outgoing.expectNext().asInstanceOf[SettingsFrame]
          incoming.sendNext(SettingsFrame(Nil))
          incoming.sendNext(SettingsAckFrame(serverSettings.settings))
          outgoing.expectNext() shouldBe SettingsAckFrame(Nil)

          // the entity of the request is never read, as for a request that is rejected as malformed
          val requestData = ByteString("0123456789")
          incoming.sendNext(requestHeaders(1))
          requests.expectNext().initialHeaders shouldBe requestHeaders(1)
          incoming.sendNext(DataFrame(1, endStream = peerEnded, requestData))
          // all of the limit is outstanding or buffered, so the buffered data does not get any credit yet
          expectNothingBeforePingAck("buffered")

          // the 400 that `RequestErrorFlow` generates for a malformed request
          val response = ParsedHeadersFrame(1, endStream = responseData.isEmpty, Seq(":status" -> "400"), None, None)
          responses.sendNext(Http2SubStream(response, OptionVal.None, Left(responseData),
            Map(RequestErrorFlow.MalformedRequestKey -> RequestErrorFlow.MalformedRequest), OptionVal.None))
          outgoing.expectNext() shouldBe response
          if (responseData.nonEmpty) outgoing.expectNext() shouldBe DataFrame(1, endStream = true, responseData)
          // the stream is reset only if the peer has not ended the request, and only after the response
          if (!peerEnded) outgoing.expectNext() shouldBe RstStreamFrame(1, ErrorCode.PROTOCOL_ERROR)
          // Retiring the stream releases its 10 bytes, which leaves less than `initialWindow` bytes outstanding or
          // buffered. The connection-level window is reconciled as part of that, without waiting for other
          // traffic: the update gives back those 10 bytes on top of the other half of the limit. It follows the
          // response and the reset, and there is no update for the window of the closed stream.
          outgoing.expectNext() shouldBe
          WindowUpdateFrame(Http2Protocol.NoStreamId, initialWindow + requestData.length)
          expectNothingBeforePingAck("released")

          // The credit was given back once: data on another stream is counted against the restored window and
          // does not produce a second update.
          incoming.sendNext(requestHeaders(3))
          requests.expectNext().initialHeaders shouldBe requestHeaders(3)
          incoming.sendNext(DataFrame(3, endStream = false, ByteString("x")))
          expectNothingBeforePingAck("onlyonce")
        } finally {
          outgoing.cancel()
          requests.cancel()
        }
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
          responses.sendNext(Http2SubStream(response, OptionVal.None, Left(data), Map.empty, OptionVal.None))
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
          responses.sendNext(Http2SubStream(response, OptionVal.None, Left(body), Map.empty, OptionVal.None))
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
}
