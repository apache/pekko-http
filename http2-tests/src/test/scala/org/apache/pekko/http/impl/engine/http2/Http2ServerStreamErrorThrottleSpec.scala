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

import scala.annotation.tailrec
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.engine.http2.FrameEvent.{ DataFrame, WindowUpdateFrame }
import pekko.http.impl.engine.http2.Http2Protocol.{ ErrorCode, FrameType }
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpRequest, HttpResponse }
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.impl.io.ByteStringParser.ByteReader
import pekko.stream.scaladsl.Source
import pekko.testkit.EventFilter
import pekko.util.ByteString

/**
 * This tests that the streams an http2 server resets because of a stream error of the client are throttled. The
 * throttle allows two of them per minute here, so that the third one is over the limit however slow the test runs.
 */
class Http2ServerStreamErrorThrottleSpec extends Http2SpecWithMaterializer("""
    pekko.http.server.http2 {
      log-frames = on
      incoming-stream-level-buffer-size = 65535 # the initial window size, so that the server does not raise it at once
      frame-type-throttle {
        frame-types = ["reset"]
        cost = 1
        burst = 2
        interval = 1 minute
      }
    }
  """) {
  import Http2ServerEnableFrameTypeThrottleSpec._

  // exceeding the throttle is provoked by the peer, so it must not be logged at ERROR level
  override def failOnSevereMessages: Boolean = true

  "The Http/2 server implementation" should {
    "include the configured rate in the GOAWAY debug data when there are too many stream errors"
      .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        (1 to 3 by 2).foreach { streamId =>
          malformedRequest.send(this, streamId)
          malformedRequest.expectReset(this, streamId)
        }
        malformedRequest.send(this, 5)

        val payload = network.expectFramePayload(FrameType.GOAWAY, ByteFlag.Zero, streamId = 0)
        payload.drop(8).utf8String should (include("rate of 1 per 1 minute (burst 2)") and include("stream error"))
      })

    for (streamError <- streamErrors)
      s"count ${streamError.description} as a stream error".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          streamError.send(this, 1)
          streamError.expectReset(this, 1)
          streamError.send(this, 3)
          streamError.expectReset(this, 3)
          streamError.send(this, 5)
          network.expectGOAWAYSkippingOtherFrames() should ===(ErrorCode.ENHANCE_YOUR_CALM)
        })

    "count a malformed trailer section of a request that is still being collected as a stream error"
      .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(1))

        def sendMalformedTrailer(streamId: Int): Unit = {
          network.sendRequestHEADERS(streamId, request, endStream = false)
          // RFC 9113, section 8.1: a trailer section must not contain pseudo-header fields
          network.sendHEADERS(streamId, endStream = true, endHeaders = true,
            network.encodeHeaderPairs(Seq(":path" -> "/")))
        }

        sendMalformedTrailer(1)
        network.expectRST_STREAM(1, ErrorCode.PROTOCOL_ERROR)
        network.expectWindowUpdate() // of the connection, as for a request with a wrong content-length
        sendMalformedTrailer(3)
        network.expectRST_STREAM(3, ErrorCode.PROTOCOL_ERROR)
        sendMalformedTrailer(5)
        network.expectGOAWAY()._2 should ===(ErrorCode.ENHANCE_YOUR_CALM)
      })

    "not count malformed requests that are answered with an error response as stream errors".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        user.requestIn.request(20)
        (1 to 21 by 2).foreach { streamId =>
          // an unsupported URI scheme
          network.sendHEADERS(streamId, endStream = false, endHeaders = true,
            network.encodeHeaderPairs(Seq(
              ":method" -> "POST", ":scheme" -> "ftp", ":authority" -> "www.example.com", ":path" -> "/")))
          network.expectDecodedResponseHEADERSPairs(streamId, endStream = false) should contain(":status" -> "400")
          network.expectDATAFrame(streamId)
          // the request has not ended
          network.expectRST_STREAM(streamId, ErrorCode.PROTOCOL_ERROR)
        }
        user.requestIn.expectNoMessage(100.millis)
      })

    "not count refused streams as stream errors".inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
      override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxConcurrentStreams(1))

      network.sendRequestHEADERS(1, request, endStream = true)
      user.expectRequest()
      (3 to 21 by 2).foreach { streamId =>
        network.sendRequestHEADERS(streamId, request, endStream = true)
        network.expectRST_STREAM(streamId, ErrorCode.REFUSED_STREAM)
      }
      user.emitResponse(1, HttpResponse())
      network.expectDecodedHEADERS(1)
    })

    "not count streams that are reset because the entity of a response fails as stream errors"
      .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        (1 to 9 by 2).foreach { streamId =>
          network.sendRequestHEADERS(streamId, request, endStream = true)
          user.expectRequest()
          EventFilter[RuntimeException](pattern = s"Substream $streamId failed with .*", occurrences = 1).intercept {
            user.emitResponse(streamId,
              HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
                Source.failed[ByteString](new RuntimeException("not a stream error")))))
            network.expectDecodedHEADERS(streamId, endStream = false)
            network.expectRST_STREAM(streamId, ErrorCode.INTERNAL_ERROR)
          }
        }
      })

    "count the streams that the client resets separately from its stream errors".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        // both budgets are used up but not exceeded
        (1 to 3 by 2).foreach { streamId =>
          network.sendRequestHEADERS(streamId, request, endStream = true)
          user.expectRequest()
          network.sendRST_STREAM(streamId, ErrorCode.CANCEL)
        }
        (5 to 7 by 2).foreach { streamId =>
          malformedRequest.send(this, streamId)
          malformedRequest.expectReset(this, streamId)
        }

        network.sendRequestHEADERS(9, request, endStream = true)
        user.expectRequest()
        user.emitResponse(9, HttpResponse())
        network.expectDecodedHEADERS(9)
      })

    "not limit stream errors if the throttle does not include resets".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withFrameTypeThrottleFrameTypes(Set("ping")))

        (1 to 21 by 2).foreach { streamId =>
          malformedRequest.send(this, streamId)
          malformedRequest.expectReset(this, streamId)
        }
        network.toNet.expectNoBytes(100.millis)
      })
  }

  private type Setup = TestSetup with RequestResponseProbes

  /** Something a client can send on a new stream so that the server resets that stream with `errorCode` */
  private case class StreamError(description: String, errorCode: ErrorCode)(
      val send: (Setup, Int) => Unit) {

    @tailrec final def expectReset(setup: Setup, streamId: Int): Unit = {
      val header = setup.network.expectFrameHeader()
      val payload = setup.network.expectBytes(header.payloadLength)
      // some of the errors need DATA, which can make the server grant more credit
      if (header.frameType == FrameType.WINDOW_UPDATE) expectReset(setup, streamId)
      else {
        header.frameType should ===(FrameType.RST_STREAM)
        header.streamId should ===(streamId)
        ErrorCode.byId(new ByteReader(payload).readIntBE()) should ===(errorCode)
      }
    }
  }

  private lazy val malformedRequest =
    StreamError("a request that ends before its content-length is reached", ErrorCode.PROTOCOL_ERROR) {
      (setup, streamId) =>
        setup.network.sendRequestHEADERS(streamId, upload, endStream = true)
    }

  private lazy val streamErrors = Seq(
    malformedRequest,
    StreamError("a request with more data than its content-length", ErrorCode.PROTOCOL_ERROR) { (setup, streamId) =>
      setup.network.sendRequestHEADERS(streamId, upload, endStream = false)
      setup.network.sendDATA(streamId, endStream = false, ByteString("abcd"))
    },
    StreamError("a malformed trailer section of a request that is being streamed", ErrorCode.PROTOCOL_ERROR) {
      (setup, streamId) =>
        setup.network.sendRequestHEADERS(streamId, request, endStream = false)
        // RFC 9113, section 8.1: a trailer section must not contain pseudo-header fields
        setup.network.sendHEADERS(streamId, endStream = true, endHeaders = true,
          setup.network.encodeHeaderPairs(Seq(":path" -> "/")))
    },
    StreamError("DATA that exceeds the window of the stream", ErrorCode.FLOW_CONTROL_ERROR) { (setup, streamId) =>
      setup.network.sendRequestHEADERS(streamId, request, endStream = false)
      // The first DATA frame makes the server raise the window of the connection, but not yet the one of the stream.
      // Raw frames, since the test side's window tracking would reject the second one.
      setup.network.sendFrame(DataFrame(streamId, endStream = false, ByteString("a")))
      setup.network.sendFrame(
        DataFrame(streamId, endStream = false, ByteString(new Array[Byte](Http2Protocol.InitialWindowSize))))
    },
    StreamError("a WINDOW_UPDATE overflow of a request that has not been answered", ErrorCode.FLOW_CONTROL_ERROR) {
      (setup, streamId) =>
        setup.network.sendRequestHEADERS(streamId, request, endStream = true)
        setup.network.sendFrame(WindowUpdateFrame(streamId, Int.MaxValue))
    },
    StreamError("a WINDOW_UPDATE overflow of a request that is still being sent", ErrorCode.FLOW_CONTROL_ERROR) {
      (setup, streamId) =>
        setup.network.sendRequestHEADERS(streamId, request, endStream = false)
        setup.network.sendFrame(WindowUpdateFrame(streamId, Int.MaxValue))
    },
    StreamError("a WINDOW_UPDATE overflow of a response that is being sent", ErrorCode.FLOW_CONTROL_ERROR) {
      (setup, streamId) =>
        setup.network.sendRequestHEADERS(streamId, request, endStream = true)
        setup.user.expectRequest()
        setup.user.emitResponse(streamId,
          HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.maybe[ByteString])))
        setup.network.expectDecodedHEADERS(streamId, endStream = false)
        setup.network.sendFrame(WindowUpdateFrame(streamId, Int.MaxValue))
    })
}
