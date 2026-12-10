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
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.settings.Http2ServerSettings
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
        outgoingFrames.expectNext() shouldBe RstStreamFrame(streamId, ErrorCode.CANCEL)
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
            Map(RequestErrorFlow.MalformedRequestKey -> RequestErrorFlow.MalformedRequest)))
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
  }
}
