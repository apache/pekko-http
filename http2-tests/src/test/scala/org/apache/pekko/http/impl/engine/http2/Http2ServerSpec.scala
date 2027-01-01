/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2018-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.engine.http2

import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLContext

import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.NotUsed
import pekko.http.impl.engine.http2.FrameEvent._
import pekko.http.impl.engine.http2.Http2Protocol.{ ErrorCode, Flags, FrameType, SettingIdentifier }
import pekko.http.impl.engine.http2.framing.FrameRenderer
import pekko.http.impl.engine.server.{ HttpAttributes, ServerTerminator }
import pekko.http.impl.engine.ws.ByteStringSinkProbe
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.client.RequestBuilding.Get
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.{ CacheDirectives, ETag, Host, RawHeader }
import pekko.http.scaladsl.model.http2.{ LocallyResetStreamException, PeerClosedStreamException }
import pekko.http.scaladsl.settings.{ Http2ServerSettings, ServerSettings }
import pekko.stream.{
  ActorAttributes,
  Attributes,
  OverflowStrategy,
  StreamSubscriptionTimeoutTerminationMode,
  SubscriptionWithCancelException
}
import pekko.stream.impl.SubscriptionTimeoutException
import pekko.stream.scaladsl.{ BidiFlow, Flow, Keep, Sink, Source, SourceQueueWithComplete, Tcp }
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.TestPublisher.ManualProbe
import pekko.stream.testkit.scaladsl.{ StreamTestKit, TestSink }
import pekko.testkit._
import pekko.util.ByteString

import org.scalatest.concurrent.Eventually
import org.scalatest.concurrent.PatienceConfiguration.Timeout

/**
 * This tests the http2 server protocol logic.
 *
 * Tests typically:
 * * provide incoming data frames
 * * if applicable: validate the constructed incoming application-level request
 * * if applicable: provide application-level response
 * * validate the produced response frames
 */
class Http2ServerSpec extends Http2SpecWithMaterializer("""
    pekko.http.server.http2.log-frames = on
  """)
    with Eventually {
  override def failOnSevereMessages: Boolean = true

  "The Http/2 server implementation" should {
    "answer with a 500 instead of ending the stream with an informational response from the handler"
      .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        network.sendRequest(1, HttpRequest(uri = "https://www.example.com/index"))
        user.expectRequest()
        EventFilter.error(start = "HTTP/2 request handler completed a request with the informational response",
          occurrences = 1).intercept {
          user.emitResponse(1,
            HttpResponse(StatusCodes.EarlyHints, headers = List(RawHeader("link", "</style.css>; rel=preload"))))
          // a HEADERS frame with END_STREAM is the final response of the stream, so it must not carry a 1xx status
          val pairs = network.expectDecodedResponseHEADERSPairs(1, endStream = true)
          pairs.head shouldBe (":status" -> "500")
          pairs.map(_._1) should not contain "link"
        }

        // the connection is still usable
        network.sendRequest(3, HttpRequest(uri = "https://www.example.com/next"))
        user.expectRequest().uri.path.toString shouldBe "/next"
        user.emitResponse(3, HttpResponse(entity = "ok"))
        network.expectDecodedResponseHEADERSPairs(3, endStream = false).head shouldBe (":status" -> "200")
        network.expectDATA(3, endStream = true, ByteString("ok"))
      })

    "carry application tunnel bytes in both directions for regular CONNECT".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withAcceptConnectRequests(true)
            .withMinCollectStrictEntitySize(8)
            .withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

        val streamId = 1
        val greeting = ByteString("hello")
        val payload = ByteString("echo")
        val headerPairs = Seq(":method" -> "CONNECT", ":authority" -> "example.com:443")
        network.sendHEADERS(streamId, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))

        val request = user.expectRequest()
        request.method shouldBe HttpMethods.CONNECT
        request.uri.authority shouldBe Uri.Authority(Uri.Host("example.com"), 443)
        request.uri.scheme shouldBe empty
        request.uri.path shouldBe Uri.Path.Empty
        request.entity shouldBe HttpEntity.Empty
        val tunnel = request.attribute(AttributeKeys.http2ConnectData).get
        request.getAttribute(pekko.http.javadsl.model.AttributeKeys.http2ConnectData).get shouldBe tunnel

        // Do not send any tunnel bytes until the application's response proves the server accepted CONNECT.
        val outgoing = Source.single(greeting).concat(tunnel.data)
        user.emitResponse(streamId,
          tunnel.accept(HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, outgoing)))
        val responseHeaders = network.expectDecodedResponseHEADERSPairs(streamId, endStream = false).toMap
        responseHeaders should contain(":status" -> "200")
        responseHeaders should not contain key("content-length")
        responseHeaders should not contain key("content-type")
        network.expectDATA(streamId, endStream = false, greeting)

        val sibling = 3
        network.sendRequest(sibling, Get("https://example.com/sibling"))
        user.expectRequest().attribute(AttributeKeys.http2ConnectData) shouldBe None
        user.emitResponse(sibling, HttpResponse())
        network.expectDecodedResponseHEADERSPairs(sibling).toMap should contain(":status" -> "200")

        network.sendDATA(streamId, endStream = true, payload)
        val (endStream, echoed) = network.expectDATAFrame(streamId)
        echoed shouldBe payload
        if (!endStream)
          network.expectDATA(streamId, endStream = true, ByteString.empty)
      })
    "preserve an IPv6 authority and accept regular CONNECT with the Java source API".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        import pekko.http.impl.util.JavaMapping.Implicits._

        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withAcceptConnectRequests(true)
          .withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

        val streamId = 1
        val headers = Seq(":method" -> "CONNECT", ":authority" -> "[2001:db8::1]:8443")
        network.sendHEADERS(streamId, endStream = false, endHeaders = true, network.encodeHeaderPairs(headers))

        val request: pekko.http.javadsl.model.HttpRequest = user.expectRequest()
        request.getUri.asScala.authority shouldBe Uri.Authority(Uri.Host("[2001:db8::1]"), 8443)
        request.getUri.scheme shouldBe empty
        request.getUri.path shouldBe empty
        request.getUri.rawQueryString.isPresent shouldBe false

        val tunnel = request.getAttribute(pekko.http.javadsl.model.AttributeKeys.http2ConnectData).get
        val response = tunnel.accept(tunnel.getData().map(bytes => ByteString("local:") ++ bytes))
        user.emitResponse(streamId, response.asScala)

        network.expectDecodedResponseHEADERSPairs(streamId, endStream = false).toMap should contain(":status" -> "200")
        network.sendDATA(streamId, endStream = true, ByteString("hello"))
        network.expectDATA(streamId, endStream = true, ByteString("local:hello"))
      })

    "omit HTTP entity metadata from a successful CONNECT with a finite outgoing entity".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withAcceptConnectRequests(true))

        val streamId = 1
        val headerPairs = Seq(":method" -> "CONNECT", ":authority" -> "example.com:443")
        network.sendHEADERS(streamId, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
        val request = user.expectRequest()
        // Generic request middleware may discard or strictify the ordinary entity before the handler accepts.
        request.discardEntityBytes().future.futureValue shouldBe pekko.Done
        val strictRequest = request.toStrict(3.seconds, maxBytes = 1).futureValue
        strictRequest.entity shouldBe HttpEntity.Empty
        val tunnel = strictRequest.attribute(AttributeKeys.http2ConnectData).get
        val received = tunnel.getData().asScala.runFold(ByteString.empty)(_ ++ _)
        user.emitResponse(streamId, tunnel.accept(HttpEntity("hello")))

        val responseHeaders = network.expectDecodedResponseHEADERSPairs(streamId, endStream = false).toMap
        responseHeaders should contain(":status" -> "200")
        responseHeaders should not contain key("content-length")
        responseHeaders should not contain key("content-type")
        network.expectDATA(streamId, endStream = true, ByteString("hello"))
        network.sendDATA(streamId, endStream = true, ByteString("peer"))
        received.futureValue shouldBe ByteString("peer")
      })

    "cancel a tunnel after the application finishes sending".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withAcceptConnectRequests(true).withMaxConcurrentStreams(1))

        val streamId = 1
        val headerPairs = Seq(":method" -> "CONNECT", ":authority" -> "example.com:443")
        network.sendHEADERS(streamId, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
        val tunnel = user.expectRequest().attribute(AttributeKeys.http2ConnectData).get
        user.emitResponse(streamId, tunnel.accept(HttpEntity("hello")))

        network.expectDecodedResponseHEADERSPairs(streamId, endStream = false).toMap should contain(":status" -> "200")
        network.expectDATA(streamId, endStream = true, ByteString("hello"))

        // The peer's send direction is still open. The application now abandons the tunnel.
        val _ = tunnel.data.runWith(Sink.cancelled)
        network.expectRST_STREAM(streamId, ErrorCode.CANCEL)

        // Only one stream can be active. A distinct response proves the slot and connection are reusable.
        val siblingStreamId = 3
        val siblingHeaderPairs = Seq(
          ":method" -> "GET", ":scheme" -> "http", ":authority" -> "example.com", ":path" -> "/sibling")
        network.sendHEADERS(siblingStreamId, endStream = true, endHeaders = true,
          network.encodeHeaderPairs(siblingHeaderPairs))
        user.expectRequest().uri.path.toString shouldBe "/sibling"
        user.emitResponse(siblingStreamId, HttpResponse(entity = HttpEntity("sibling")))
        val siblingHeaders = network.expectDecodedResponseHEADERSPairs(siblingStreamId, endStream = false).toMap
        siblingHeaders should contain(":status" -> "200")
        network.expectDATA(siblingStreamId, endStream = true, ByteString("sibling"))
      })

    "cancel a tunnel while the application is still sending".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withAcceptConnectRequests(true).withMaxConcurrentStreams(1))

        val streamId = 1
        val headerPairs = Seq(":method" -> "CONNECT", ":authority" -> "example.com:443")
        network.sendHEADERS(streamId, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
        val tunnel = user.expectRequest().attribute(AttributeKeys.http2ConnectData).get
        val outgoing = TestPublisher.probe[ByteString]()
        user.emitResponse(streamId,
          tunnel.accept(HttpEntity.Chunked.fromData(
            ContentTypes.`application/octet-stream`, Source.fromPublisher(outgoing))))

        network.expectDecodedResponseHEADERSPairs(streamId, endStream = false).toMap should contain(":status" -> "200")
        outgoing.sendNext(ByteString("hello"))
        network.expectDATA(streamId, endStream = false, ByteString("hello"))

        // Abort from the application before either endpoint sends END_STREAM.
        val _ = tunnel.data.runWith(Sink.cancelled)
        outgoing.expectCancellation()
        network.expectRST_STREAM(streamId, ErrorCode.CANCEL)

        val siblingStreamId = 3
        val siblingRequest = Seq(":method" -> "GET", ":scheme" -> "http", ":authority" -> "example.com",
          ":path" -> "/after-abort")
        network.sendHEADERS(siblingStreamId, endStream = true, endHeaders = true,
          network.encodeHeaderPairs(siblingRequest))
        user.expectRequest().uri.path.toString shouldBe "/after-abort"
        user.emitResponse(siblingStreamId, HttpResponse(entity = "sibling"))
        network.expectDecodedResponseHEADERSPairs(siblingStreamId, endStream = false).toMap should contain(
          ":status" -> "200")
        network.expectDATA(siblingStreamId, endStream = true, ByteString("sibling"))
      })

    "emit a tunnel FIN as DATA when the outgoing CONNECT entity is empty".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withAcceptConnectRequests(true))
        val streamId = 1
        val headerPairs = Seq(":method" -> "CONNECT", ":authority" -> "example.com:443")
        network.sendHEADERS(streamId, endStream = true, endHeaders = true, network.encodeHeaderPairs(headerPairs))
        val tunnel = user.expectRequest().attribute(AttributeKeys.http2ConnectData).get
        user.emitResponse(streamId, tunnel.accept(HttpEntity.Empty))

        network.expectDecodedResponseHEADERSPairs(streamId, endStream = false).toMap should contain(":status" -> "200")
        network.expectDATA(streamId, endStream = true, ByteString.empty)
      })

    "preserve the entity and its type on a rejected CONNECT even when accept was called".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withAcceptConnectRequests(true))

        val headers = Seq(":method" -> "CONNECT", ":authority" -> "example.com:443")
        for ((explicitAccept, streamId) <- Seq(false -> 1, true -> 3)) {
          network.sendHEADERS(streamId, endStream = false, endHeaders = true, network.encodeHeaderPairs(headers))
          val tunnel = user.expectRequest().attribute(AttributeKeys.http2ConnectData).get
          val entity = HttpEntity("denied")
          val response = if (explicitAccept) tunnel.accept(entity) else HttpResponse(entity = entity)
          user.emitResponse(streamId, response.withStatus(StatusCodes.Forbidden))

          val responseHeaders = network.expectDecodedResponseHEADERSPairs(streamId, endStream = false).toMap
          responseHeaders should contain(":status" -> "403")
          responseHeaders should contain("content-type" -> entity.contentType.toString)
          network.expectDATA(streamId, endStream = true, ByteString("denied"))
          network.expectRST_STREAM(streamId, ErrorCode.NO_ERROR)
        }
      })

    "report a handler's unaccepted CONNECT success as 500 and warn once per connection".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withAcceptConnectRequests(true))

        val headerPairs = Seq(":method" -> "CONNECT", ":authority" -> "example.com:443")
        EventFilter.warning(
          message = "HTTP/2 CONNECT handler returned success without explicitly accepting the tunnel",
          occurrences = 1).intercept {
          for (streamId <- Seq(1, 3)) {
            network.sendHEADERS(streamId, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
            user.expectRequest().attribute(AttributeKeys.http2ConnectData) should not be empty
            user.emitResponse(streamId, HttpResponse())

            network.expectDecodedResponseHEADERSPairs(streamId).toMap should contain(":status" -> "500")
            network.expectRST_STREAM(streamId, ErrorCode.NO_ERROR)
          }
        }

        val sibling = 5
        network.sendRequest(sibling, Get("https://example.com/ordinary"))
        user.expectRequest().uri.path.toString shouldBe "/ordinary"
        user.emitResponse(sibling, HttpResponse())
        network.expectDecodedResponseHEADERSPairs(sibling).toMap should contain(":status" -> "200")
      })

    "answer malformed regular CONNECT requests with a stream-local 400 and RST_STREAM(PROTOCOL_ERROR) while keeping the connection"
      .inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withAcceptConnectRequests(true))

          val malformedCases = Seq(
            1 -> Seq(":method" -> "CONNECT", ":scheme" -> "https", ":path" -> "/", ":authority" -> "example.com:443"),
            3 -> Seq(":method" -> "CONNECT"),
            5 -> Seq(":method" -> "CONNECT", ":authority" -> "example.com"),
            7 -> Seq(":method" -> "CONNECT", ":authority" -> "example.com:0"),
            9 -> Seq(":method" -> "CONNECT", ":authority" -> "user@example.com:443"))

          for ((streamId, headerPairs) <- malformedCases) {
            user.requestIn.request(1)
            network.sendHEADERS(streamId, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
            network.expectDecodedResponseHEADERSPairs(streamId, endStream = false).toMap should contain(
              ":status" -> "400")
            network.expectDATAFrame(streamId)
            network.expectRST_STREAM(streamId, ErrorCode.PROTOCOL_ERROR)
          }

          val sibling = 11
          network.sendRequest(sibling, Get("https://example.com/still-open"))
          user.expectRequest().uri.path.toString shouldBe "/still-open"
          user.emitResponse(sibling, HttpResponse())
          network.expectDecodedResponseHEADERSPairs(sibling).toMap should contain(":status" -> "200")
        })

    "ignore content-length on regular CONNECT requests and stream tunnel bytes".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(
            _.withAcceptConnectRequests(true).withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

        val streamId = 1
        val headerPairs = Seq(":method" -> "CONNECT", ":authority" -> "example.com:443", "content-length" -> "0")
        network.sendHEADERS(streamId, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
        val tunnel = user.expectRequest().attribute(AttributeKeys.http2ConnectData).get
        user.emitResponse(streamId,
          tunnel.accept(HttpEntity.Chunked.fromData(
            ContentTypes.`application/octet-stream`, tunnel.data.map(ByteString("echo:") ++ _))))

        network.expectDecodedResponseHEADERSPairs(streamId, endStream = false).toMap should contain(":status" -> "200")
        network.sendDATA(streamId, endStream = true, ByteString("tunnel-bytes"))
        network.expectDATA(streamId, endStream = true, ByteString("echo:tunnel-bytes"))
      })

    "reconcile connection receive credit when rejecting a CONNECT with buffered peer data".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(
            _.withAcceptConnectRequests(true).withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

        val streamId = 1
        val headerPairs = Seq(":method" -> "CONNECT", ":authority" -> "example.com:443")
        network.sendHEADERS(streamId, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
        user.expectRequest().attribute(AttributeKeys.http2ConnectData) should not be empty

        // Peer sends 49152 optimistic tunnel bytes before seeing the rejection, pushing the remaining
        // 65535-byte connection window below the half-window replenishment threshold.
        val chunk = ByteString(Array.fill[Byte](16384)('x'))
        network.sendDATA(streamId, endStream = false, chunk)
        network.sendDATA(streamId, endStream = false, chunk)
        network.sendDATA(streamId, endStream = false, chunk)

        user.emitResponse(streamId, HttpResponse(StatusCodes.Forbidden))
        network.expectFrame(FrameType.WINDOW_UPDATE, Flags.NO_FLAGS, 0, ByteString(0, 0, 0xC0, 0))
        network.expectDecodedResponseHEADERSPairs(streamId, endStream = true).toMap should contain(":status" -> "403")
        network.expectRST_STREAM(streamId, ErrorCode.NO_ERROR)
      })

    "send the rejection of a CONNECT whose incoming bytes the application has cancelled".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(
            _.withAcceptConnectRequests(true).withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

        val chunk = ByteString(Array.fill[Byte](16384)('x'))
        // The credit for these bytes comes back only once they are dropped because of the cancellation.
        def cancelIncomingBytes(streamId: Int): Http2ConnectData = {
          network.sendHEADERS(streamId, endStream = false, endHeaders = true,
            network.encodeHeaderPairs(Seq(":method" -> "CONNECT", ":authority" -> "example.com:443")))
          val tunnel = user.expectRequest().attribute(AttributeKeys.http2ConnectData).get
          val _ = tunnel.data.runWith(Sink.cancelled)
          for (_ <- 1 to 3) network.sendDATA(streamId, endStream = false, chunk)
          while (network.remainingWindowForIncomingDataOnConnection < Http2Protocol.InitialWindowSize)
            network.expectWindowUpdate()
          tunnel
        }

        val _ = cancelIncomingBytes(1)
        user.emitResponse(1, HttpResponse(StatusCodes.ProxyAuthenticationRequired))
        network.expectDecodedResponseHEADERSPairs(1, endStream = true).toMap should contain(":status" -> "407")
        network.expectRST_STREAM(1, ErrorCode.NO_ERROR)

        // Accepting the tunnel instead aborts it, as cancelling the incoming bytes of an accepted tunnel does.
        val tunnel = cancelIncomingBytes(3)
        val outgoing = TestPublisher.probe[ByteString]()
        user.emitResponse(3,
          tunnel.accept(
            HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(outgoing))))
        network.expectRST_STREAM(3, ErrorCode.CANCEL)
        outgoing.expectCancellation()
      })

    "fail the incoming bytes of a CONNECT request that the application rejects".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(
            _.withAcceptConnectRequests(true).withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

        network.sendHEADERS(1, endStream = false, endHeaders = true,
          network.encodeHeaderPairs(Seq(":method" -> "CONNECT", ":authority" -> "example.com:443")))
        val incoming =
          user.expectRequest().attribute(AttributeKeys.http2ConnectData).get.data.runWith(TestSink[ByteString]())
        network.sendDATA(1, endStream = false, ByteString("early"))
        incoming.requestNext(ByteString("early"))
        network.expectWindowUpdate()

        val responseBody = TestPublisher.probe[ByteString]()
        user.emitResponse(1,
          HttpResponse(StatusCodes.Forbidden,
            entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(responseBody))))
        network.expectDecodedResponseHEADERSPairs(1, endStream = false).toMap should contain(":status" -> "403")
        // The reader is told at once, and what the peer sends from now on is dropped.
        incoming.expectError().getMessage should include("was rejected")
        network.sendDATA(1, endStream = false, ByteString("dropped"))

        responseBody.sendNext(ByteString("denied"))
        network.expectDATA(1, endStream = false, ByteString("denied"))
        responseBody.sendComplete()
        network.expectDATA(1, endStream = true, ByteString.empty)
        network.expectRST_STREAM(1, ErrorCode.NO_ERROR)
      })

    "fail the incoming bytes of a CONNECT tunnel when its outgoing bytes fail".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(
            _.withAcceptConnectRequests(true).withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

        network.sendHEADERS(1, endStream = false, endHeaders = true,
          network.encodeHeaderPairs(Seq(":method" -> "CONNECT", ":authority" -> "example.com:443")))
        val tunnel = user.expectRequest().attribute(AttributeKeys.http2ConnectData).get
        val incoming = tunnel.data.runWith(TestSink[ByteString]())
        val outgoing = TestPublisher.probe[ByteString]()
        user.emitResponse(1,
          tunnel.accept(
            HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(outgoing))))
        network.expectDecodedResponseHEADERSPairs(1, endStream = false).toMap should contain(":status" -> "200")

        val chunk = ByteString(Array.fill[Byte](16384)('y'))
        network.sendDATA(1, endStream = false, chunk)
        incoming.requestNext(chunk)
        network.expectWindowUpdate()
        // Nobody asks for the next two chunks, so that the credit of the connection-level window is not given back.
        for (_ <- 1 to 2) network.sendDATA(1, endStream = false, chunk)
        network.sendFrame(PingFrame(ack = false, ByteString("abcdefgh")))
        network.expectFrame(FrameType.PING, Flags.ACK, 0, ByteString("abcdefgh"))

        val cause = new RuntimeException("connection to the target failed")
        EventFilter[RuntimeException](pattern = "Substream 1 failed with .*", occurrences = 1).intercept {
          outgoing.sendError(cause)
          network.expectRST_STREAM(1, ErrorCode.INTERNAL_ERROR)
        }
        network.expectFrame(FrameType.WINDOW_UPDATE, Flags.NO_FLAGS, 0, ByteString(0, 0, 0xC0, 0))
        incoming.expectError() shouldBe cause

        network.sendRequest(3, Get("https://example.com/after-failed-tunnel"))
        user.expectRequest().uri.path.toString shouldBe "/after-failed-tunnel"
        user.emitResponse(3, HttpResponse())
        network.expectDecodedResponseHEADERSPairs(3).toMap should contain(":status" -> "200")
      })

    "fail an accepted CONNECT tunnel with a stream-local protocol error and reconcile credit on peer trailers"
      .inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(
              _.withAcceptConnectRequests(true).withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

          val streamId = 1
          val headerPairs = Seq(":method" -> "CONNECT", ":authority" -> "example.com:443")
          network.sendHEADERS(streamId, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
          val tunnel = user.expectRequest().attribute(AttributeKeys.http2ConnectData).get
          val incoming = pekko.stream.testkit.TestSubscriber.manualProbe[ByteString]()
          tunnel.data.runWith(Sink.fromSubscriber(incoming))
          val outgoing = TestPublisher.probe[ByteString]()
          user.emitResponse(streamId,
            tunnel.accept(HttpEntity.Chunked.fromData(
              ContentTypes.`application/octet-stream`, Source.fromPublisher(outgoing))))

          network.expectDecodedResponseHEADERSPairs(streamId, endStream = false).toMap should contain(
            ":status" -> "200")
          val sub = incoming.expectSubscription()
          // Drain one 16384-byte chunk, then leave two 16384-byte chunks buffered with no downstream demand
          // before sending illegal trailing HEADERS on the CONNECT tunnel.
          val chunk = ByteString(Array.fill[Byte](16384)('y'))
          sub.request(1)
          network.sendDATA(streamId, endStream = false, chunk)
          incoming.expectNext(chunk)
          network.expectWindowUpdate()
          network.sendDATA(streamId, endStream = false, chunk)
          network.sendDATA(streamId, endStream = false, chunk)
          network.sendHEADERS(streamId, endStream = true, endHeaders = true,
            network.encodeHeaderPairs(Seq("x-trailer" -> "illegal")))

          val error = incoming.expectError()
          error shouldBe a[Http2Compliance.Http2ProtocolException]
          error.getMessage should include("trailing headers on CONNECT")
          outgoing.expectCancellation()
          network.expectFrame(FrameType.WINDOW_UPDATE, Flags.NO_FLAGS, 0, ByteString(0, 0, 0xC0, 0))
          network.expectRST_STREAM(streamId, ErrorCode.PROTOCOL_ERROR)

          val sibling = 3
          network.sendRequest(sibling, Get("https://example.com/after-connect-trailer"))
          user.expectRequest().uri.path.toString shouldBe "/after-connect-trailer"
          user.emitResponse(sibling, HttpResponse())
          network.expectDecodedResponseHEADERSPairs(sibling).toMap should contain(":status" -> "200")
        })

    "answer a malformed header field with a 400 on its stream and keep the connection" should {
      abstract class MalformedHeaderSetup extends TestSetup with RequestResponseProbes {
        def badRequestThenStillUsable(streamId: Int, headerPairs: Seq[(String, String)]): Unit = {
          // the 400 is produced where the parsed request would otherwise be handed to the handler, so the handler
          // has to be asking for one
          user.requestIn.request(1)
          network.sendHEADERS(streamId, endStream = true, endHeaders = true, network.encodeHeaderPairs(headerPairs))
          network.expectDecodedResponseHEADERSPairs(streamId, endStream = false).toMap should contain(
            ":status" -> "400")
          network.expectDATAFrame(streamId)

          // the connection is still open and serving: the next stream gets through to the handler
          val nextStreamId = streamId + 2
          network.sendRequest(nextStreamId,
            HttpRequest(HttpMethods.GET, "https://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`))
          user.expectRequest()
          user.emitResponse(nextStreamId, HttpResponse())
          network.expectDecodedResponseHEADERSPairs(nextStreamId).toMap should contain(":status" -> "200")
        }
        def request(extra: (String, String)*): Seq[(String, String)] =
          Seq(":method" -> "GET", ":scheme" -> "https", ":path" -> "/", ":authority" -> "www.example.com") ++ extra
      }

      "for a value containing CR LF".inAssertAllStagesStopped(new MalformedHeaderSetup {
        badRequestThenStillUsable(1, request("x-a" -> "foo\r\nx-b: bar"))
      })
      for (field <- Seq("keep-alive" -> "timeout=5", "proxy-connection" -> "keep-alive", "upgrade" -> "websocket"))
        s"for the connection-specific field ${field._1}".inAssertAllStagesStopped(new MalformedHeaderSetup {
          badRequestThenStillUsable(1, request(field))
        })
      "for a value containing NUL".inAssertAllStagesStopped(new MalformedHeaderSetup {
        // before the fix this failed the decompression stage and took the whole connection down
        badRequestThenStillUsable(1, request("x-a" -> "foo\u0000bar"))
      })
      "for a value longer than max-header-value-length".inAssertAllStagesStopped(new MalformedHeaderSetup {
        override def settings: ServerSettings = {
          val s = super.settings
          s.withParserSettings(s.parserSettings.withMaxHeaderValueLength(16))
        }
        badRequestThenStillUsable(1, request("x-a" -> ("v" * 17)))
      })
    }

    "answer a request whose ':path' is longer than max-uri-length with a 414 on its stream" should {
      "and keep the connection".inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = super.settings.mapParserSettings(_.withMaxUriLength(16))

        // the 414 is produced where the parsed request would otherwise be handed to the handler, so the handler has
        // to be asking for one
        user.requestIn.request(1)
        network.sendHEADERS(1, endStream = true, endHeaders = true,
          network.encodeHeaderPairs(Seq(":method" -> "GET", ":scheme" -> "https", ":path" -> ("/" + "a" * 16),
            ":authority" -> "www.example.com")))
        network.expectDecodedResponseHEADERSPairs(1, endStream = false).toMap should contain(":status" -> "414")
        network.expectDATA(1, endStream = true, ByteString("URI length exceeds the configured limit of 16 characters"))

        // the connection is still open and serving: the next stream gets through to the handler
        network.sendRequest(3,
          HttpRequest(HttpMethods.GET, "https://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`))
        user.expectRequest()
        user.emitResponse(3, HttpResponse())
        network.expectDecodedResponseHEADERSPairs(3).toMap should contain(":status" -> "200")
      })
      "again when the ':path' is referenced from the HPACK dynamic table".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = super.settings.mapParserSettings(_.withMaxUriLength(16))

          val headerPairs = Seq(":method" -> "GET", ":scheme" -> "https", ":path" -> ("/" + "a" * 16),
            ":authority" -> "www.example.com")
          // the test encoder adds the ':path' to the dynamic table with the first block and sends only its index
          // with the second, which is therefore shorter than the path itself
          val first = network.encodeHeaderPairs(headerPairs)
          val second = network.encodeHeaderPairs(headerPairs)
          second.length should be < 17

          user.requestIn.request(1)
          network.sendHEADERS(1, endStream = true, endHeaders = true, first)
          network.expectDecodedResponseHEADERSPairs(1, endStream = false).toMap should contain(":status" -> "414")
          network.expectDATAFrame(1)._1 shouldBe true
          network.sendHEADERS(3, endStream = true, endHeaders = true, second)
          network.expectDecodedResponseHEADERSPairs(3, endStream = false).toMap should contain(":status" -> "414")
          network.expectDATAFrame(3)._1 shouldBe true
        })
      "and then end the request with NO_ERROR if it is still open"
        .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings =
            super.settings.mapParserSettings(_.withMaxUriLength(16))
              .mapHttp2Settings(_.withMinCollectStrictEntitySize(0))

          user.requestIn.request(1)
          // the request has a body that the peer has not sent yet
          network.sendHEADERS(1, endStream = false, endHeaders = true,
            network.encodeHeaderPairs(Seq(":method" -> "POST", ":scheme" -> "https", ":path" -> ("/" + "a" * 16),
              ":authority" -> "www.example.com")))
          network.expectDecodedResponseHEADERSPairs(1, endStream = false).toMap should contain(":status" -> "414")
          network.expectDATA(1, endStream = true,
            ByteString("URI length exceeds the configured limit of 16 characters"))

          // The request is well-formed, so the code is not PROTOCOL_ERROR as after the 400 for a malformed one. The
          // peer is asked to stop sending a body that nobody is going to read.
          network.expectRST_STREAM(1, ErrorCode.NO_ERROR)

          // what the peer sent before it saw that is discarded, so its connection-level credit comes back, and the
          // connection keeps serving
          network.sendDATA(1, endStream = true, ByteString("late"))
          network.expect[WindowUpdateFrame]() shouldBe WindowUpdateFrame(0,
            settings.http2Settings.incomingConnectionLevelBufferSize - Http2Protocol.InitialWindowSize + 4)
          network.sendRequest(3,
            HttpRequest(HttpMethods.GET, "https://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`))
          user.expectRequest()
          user.emitResponse(3, HttpResponse())
          network.expectDecodedResponseHEADERSPairs(3).toMap should contain(":status" -> "200")
        })
    }

    "answer a CONNECT request with a 400 on its stream and keep the other requests".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        network.sendRequest(1,
          HttpRequest(HttpMethods.GET, "https://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`))
        user.expectRequest()

        user.requestIn.request(1)
        network.sendHEADERS(3, endStream = false, endHeaders = true,
          network.encodeHeaderPairs(Seq(":method" -> "CONNECT", ":authority" -> "www.example.com:443")))
        network.expectDecodedResponseHEADERSPairs(3, endStream = false).toMap should contain(":status" -> "400")
        network.expectDATA(3, endStream = true, ByteString("CONNECT requests are not supported"))
        // The request is well-formed, so the code is not PROTOCOL_ERROR.
        network.expectRST_STREAM(3, ErrorCode.NO_ERROR)

        user.emitResponse(1, HttpResponse())
        network.expectDecodedResponseHEADERSPairs(1).toMap should contain(":status" -> "200")
      })

    "reset a malformed request stream with PROTOCOL_ERROR after the 400 if the request is still open" should {
      // RFC 9113 section 8.1.1: a malformed request is a stream error of type PROTOCOL_ERROR, and a server may send
      // a response before resetting the stream
      abstract class OpenMalformedRequestSetup extends TestSetup with RequestResponseProbes {
        def request(extra: (String, String)*): Seq[(String, String)] =
          Seq(":method" -> "POST", ":scheme" -> "https", ":path" -> "/", ":authority" -> "www.example.com") ++ extra

        def badRequestThenResetThenStillUsable(headerPairs: Seq[(String, String)]): Unit = {
          user.requestIn.request(1)
          // the request has a body that the peer has not sent yet
          network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
          network.expectDecodedResponseHEADERSPairs(1, endStream = false).toMap should contain(":status" -> "400")
          network.expectDATAFrame(1)._1 shouldBe true
          network.expectRST_STREAM(1, ErrorCode.PROTOCOL_ERROR)

          // DATA the peer sent before it saw the RST_STREAM is discarded, but still counted toward the connection
          // window, so the connection-level credit comes back. The connection keeps serving.
          network.sendDATA(1, endStream = true, ByteString("late"))
          network.expect[WindowUpdateFrame]() shouldBe WindowUpdateFrame(0,
            settings.http2Settings.incomingConnectionLevelBufferSize - Http2Protocol.InitialWindowSize + 4)
          network.sendRequest(3,
            HttpRequest(HttpMethods.GET, "https://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`))
          user.expectRequest()
          user.emitResponse(3, HttpResponse())
          network.expectDecodedResponseHEADERSPairs(3).toMap should contain(":status" -> "200")
        }
      }

      "for a header field found malformed while decoding the header block".inAssertAllStagesStopped(
        new OpenMalformedRequestSetup {
          badRequestThenResetThenStillUsable(request("x-a" -> "foo\u0000bar"))
        })
      "for a request found malformed while parsing it".inAssertAllStagesStopped(new OpenMalformedRequestSetup {
        badRequestThenResetThenStillUsable(request("content-length" -> "4", "content-length" -> "4"))
      })
      // RFC 9113 section 8.3.1: a request whose host header differs from :authority is treated as malformed
      "for a request whose host header differs from :authority".inAssertAllStagesStopped(
        new OpenMalformedRequestSetup {
          badRequestThenResetThenStillUsable(request("host" -> "other.example.com"))
        })
    }

    "dispatch a request without ':authority' with the authority of its host header".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        network.sendHEADERS(1, endStream = true, endHeaders = true,
          network.encodeHeaderPairs(Seq(
            ":method" -> "GET",
            ":scheme" -> "https",
            ":path" -> "/no-authority?q=1",
            "host" -> "www.example.com:8443")))
        val request = user.expectRequest()
        request.uri shouldBe Uri("https://www.example.com:8443/no-authority?q=1")
        request.header[headers.Host] shouldBe Some(headers.Host("www.example.com", 8443))
        user.emitResponse(1, HttpResponse())
        network.expectDecodedResponseHEADERSPairs(1).toMap should contain(":status" -> "200")
      })

    "dispatch a request whose host header has an empty port and otherwise matches :authority".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        // the modeled `Host` parser reads the empty port as no port, so nothing is logged
        network.sendHEADERS(1, endStream = true, endHeaders = true,
          network.encodeHeaderPairs(Seq(
            ":method" -> "GET",
            ":scheme" -> "https",
            ":path" -> "/empty-port",
            ":authority" -> "www.example.com",
            "user-agent" -> "test",
            "host" -> "www.example.com:",
            "accept" -> "*/*")))

        val request = user.expectRequest()
        request.uri shouldBe Uri("https://www.example.com/empty-port")
        // the header is passed on at its position
        request.headers.map(_.lowercaseName) shouldBe Seq("user-agent", "host", "accept")
        request.headers should contain(Host("www.example.com"))

        user.emitResponse(1, HttpResponse())
        network.expectDecodedResponseHEADERSPairs(1).toMap should contain(":status" -> "200")
      })

    "not reset a request stream with PROTOCOL_ERROR after a 400" should {
      // a PING is answered ahead of other frames, so its ACK directly after the response shows that no RST_STREAM
      // was sent for the stream
      def expectNothingBeforePingAck(network: NetworkSide): Unit = {
        val pingData = ByteString("12345678")
        network.sendFrame(PingFrame(ack = false, pingData))
        network.expectFrame(FrameType.PING, Flags.ACK, 0, pingData)
      }

      "if the peer ended a malformed request while its data is still buffered".inAssertAllStagesStopped(
        // a stream window of 0 holds back the DATA frame of the 400 until the request has been ended
        new TestSetup(Setting(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, 0)) with RequestResponseProbes {
          user.requestIn.request(1)
          network.sendHEADERS(1, endStream = false, endHeaders = true,
            network.encodeHeaderPairs(Seq(":method" -> "POST", ":scheme" -> "https", ":path" -> "/",
              ":authority" -> "www.example.com", "content-length" -> "4", "content-length" -> "4")))
          network.expectDecodedResponseHEADERSPairs(1, endStream = false).toMap should contain(":status" -> "400")

          // nobody reads the entity of a malformed request, so this stays buffered and the stream state is kept
          network.sendDATA(1, endStream = true, ByteString("body"))
          network.expectWindowUpdate() // the first DATA on the connection tops up the connection-level window
          network.sendWINDOW_UPDATE(1, 1000)
          network.expectDATAFrame(1)._1 shouldBe true
          expectNothingBeforePingAck(network)
        })

      "if the 400 is the application's response to a well-formed request that is still open".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendHEADERS(1, endStream = false, endHeaders = true,
            network.encodeHeaderPairs(Seq(":method" -> "POST", ":scheme" -> "https", ":path" -> "/",
              ":authority" -> "www.example.com")))
          user.expectRequest().method shouldBe HttpMethods.POST
          user.emitResponse(1, HttpResponse(StatusCodes.BadRequest, entity = "rejected by the application"))
          network.expectDecodedResponseHEADERSPairs(1, endStream = false).toMap should contain(":status" -> "400")
          network.expectDATAFrame(1)._1 shouldBe true
          expectNothingBeforePingAck(network)

          // the request is still open for the peer
          network.sendDATA(1, endStream = true, ByteString("late"))
          network.expectWindowUpdate() // the first DATA on the connection tops up the connection-level window
          expectNothingBeforePingAck(network)
        })
    }

    "send 100 Continue before waiting for an HTTP/2 request body" should {
      for (strictSize <- Seq(0, 16)) {
        s"allow a waiting client to upload with a strict collection limit of $strictSize"
          .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
            override def settings: ServerSettings =
              super.settings.mapHttp2Settings(
                _.withMinCollectStrictEntitySize(strictSize)
                  .withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

            private val upload = Seq(
              ":method" -> "POST",
              ":scheme" -> "https",
              ":authority" -> "www.example.com",
              ":path" -> "/upload",
              "content-length" -> "5",
              "expect" -> "100-continue")
            network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(upload))
            val interim = network.expectDecodedResponseHEADERSPairs(1, endStream = false).toMap
            interim shouldBe Map(":status" -> "100")

            network.sendDATA(1, endStream = true, ByteString("hello"))
            val request = user.expectRequest()
            request.entity.isStrict shouldBe (strictSize > 0)
            Await.result(request.entity.toStrict(3.seconds), 3.seconds).data shouldBe ByteString("hello")
            user.emitResponse(1, HttpResponse())
            network.expectDecodedResponseHEADERSPairs(1, endStream = true).toMap should contain(":status" -> "200")

            network.sendRequest(3,
              HttpRequest(HttpMethods.GET, "https://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`))
            user.expectRequest()
            user.emitResponse(3, HttpResponse())
            network.expectDecodedResponseHEADERSPairs(3, endStream = true).toMap should contain(":status" -> "200")

            network.sendHEADERS(
              5,
              endStream = false,
              endHeaders = true,
              network.encodeHeaderPairs(upload.filterNot(_._1 == "expect")))
            network.sendDATA(5, endStream = true, ByteString("hello"))
            val ordinary = user.expectRequest()
            Await.result(ordinary.entity.toStrict(3.seconds), 3.seconds).data shouldBe ByteString("hello")
            user.emitResponse(5, HttpResponse())
            network.expectDecodedResponseHEADERSPairs(5, endStream = true).toMap should contain(":status" -> "200")
          })
      }

      for (endOnHeaders <- Seq(true, false)) {
        s"send only the final response for an empty request (END_STREAM on headers: $endOnHeaders)"
          .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
            override def settings: ServerSettings =
              super.settings.mapHttp2Settings(
                _.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

            val headers = Seq(
              ":method" -> "POST",
              ":scheme" -> "https",
              ":authority" -> "www.example.com",
              ":path" -> "/upload",
              "expect" -> "100-continue")
            val requestHeaders = if (endOnHeaders) headers else headers :+ ("content-length" -> "0")
            network.sendHEADERS(1,
              endStream = endOnHeaders,
              endHeaders = true,
              network.encodeHeaderPairs(requestHeaders))
            if (!endOnHeaders) network.sendDATA(1, endStream = true, ByteString.empty)

            user.expectRequest().entity.isKnownEmpty shouldBe true
            user.emitResponse(1, HttpResponse())
            network.expectDecodedResponseHEADERSPairs(1, endStream = true).toMap should contain(":status" -> "200")
          })
      }

      "send the interim response before an application response that does not consume the body"
        .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
          val upload = Seq(
            ":method" -> "POST",
            ":scheme" -> "https",
            ":authority" -> "www.example.com",
            ":path" -> "/upload",
            "content-length" -> "5",
            "expect" -> "100-continue")
          network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(upload))
          user.expectRequest()
          user.emitResponse(1, HttpResponse(StatusCodes.Forbidden))

          network.expectDecodedResponseHEADERSPairs(1, endStream = false).toMap shouldBe Map(":status" -> "100")
          network.expectDecodedResponseHEADERSPairs(1, endStream = true).toMap should contain(":status" -> "403")
        })
    }
    "distinguish server-wide OPTIONS from OPTIONS on the root resource in an application handler"
      .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          ServerSettings("pekko.http.server.http2.accept-asterisk-options = on").withServerHeader(None)

        def rootHandler(request: HttpRequest): HttpResponse = {
          request.method shouldBe HttpMethods.OPTIONS
          val target = request.attribute(AttributeKeys.asteriskRequestTarget) match {
            case Some("*") =>
              request.uri shouldBe Uri("https://www.example.com")
              "server-wide"
            case None =>
              request.uri shouldBe Uri("https://www.example.com/")
              "root-resource"
            case other => fail(s"Unexpected raw request target: $other")
          }
          HttpResponse(headers = List(RawHeader("x-options-target", target)))
        }

        def exchange(streamId: Int, path: String, expectedTarget: String): Unit = {
          val headers = Seq(":method" -> "OPTIONS", ":scheme" -> "https", ":authority" -> "www.example.com",
            ":path" -> path)
          network.sendHEADERS(streamId, endStream = true, endHeaders = true, network.encodeHeaderPairs(headers))
          user.emitResponse(streamId, rootHandler(user.expectRequest()))
          val response = network.expectDecodedResponseHEADERSPairs(streamId).toMap
          response should contain(":status" -> "200")
          response should contain("x-options-target" -> expectedTarget)
        }

        exchange(1, "*", "server-wide")
        exchange(3, "/", "root-resource")
      })

    "support simple round-trips" should {
      abstract class SimpleRequestResponseRoundtripSetup extends TestSetup with RequestResponseProbes {
        def requestResponseRoundtrip(
            streamId: Int,
            requestHeaderBlock: ByteString,
            expectedRequest: HttpRequest,
            response: HttpResponse,
            expectedResponseHeaderBlock: ByteString): Unit = {
          network.sendHEADERS(streamId, endStream = true, endHeaders = true, requestHeaderBlock)
          user.expectRequest() shouldBe expectedRequest

          user.emitResponse(streamId, response)
          val headerPayload = network.expectHeaderBlock(streamId)
          headerPayload shouldBe expectedResponseHeaderBlock
        }
      }

      "split a large response header block into HEADERS and CONTINUATION frames".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val streamId = 1
          val request = HttpRequest(uri = "https://www.example.com/")
          network.sendRequest(streamId, request)
          user.expectRequest()

          // Tildes do not give HPACK a shorter Huffman representation. The distinct fields make
          // the encoded block larger than two default frames without exceeding the per-field limit.
          val metadata = (1 to 6).map(i => RawHeader(s"x-metadata-$i", "~" * 6000 + s"-end-$i"))
          user.emitResponse(streamId, HttpResponse(headers = metadata))

          val maxFrameSize = Http2Protocol.InitialMaxFrameSize
          val first = network.expectFramePayload(FrameType.HEADERS, Flags.END_STREAM, streamId)
          first.size should be <= maxFrameSize
          val middle = network.expectFramePayload(FrameType.CONTINUATION, ByteFlag.Zero, streamId)
          middle.size should be <= maxFrameSize
          val last = network.expectFramePayload(FrameType.CONTINUATION, Flags.END_HEADERS, streamId)
          last.size should be <= maxFrameSize

          val fields = network.decodeHeaders(first ++ middle ++ last)
          fields should contain(":status" -> "200")
          fields.filter(_._1.startsWith("x-metadata-")) shouldBe metadata.map(h => h.name -> h.value)

          network.sendRequest(3, request)
          user.expectRequest()
          user.emitResponse(3, HttpResponse())
          network.expectDecodedHEADERS(3).status shouldBe StatusCodes.OK
        })

      "deliver a request after an advisory PRIORITY frame on its idle stream".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val streamId = 1
          network.sendFrame(PriorityFrame(streamId, exclusiveFlag = false, streamDependency = 0, weight = 16))
          val requestHeaders = network.encodeHeaderPairs(Seq(
            ":method" -> "GET",
            ":scheme" -> "https",
            ":authority" -> "example.com",
            ":path" -> "/after-priority"))
          network.sendHEADERS(streamId, endStream = true, endHeaders = true, requestHeaders)

          val request = user.expectRequest()
          request.method shouldBe HttpMethods.GET
          request.uri shouldBe Uri("https://example.com/after-priority")
          user.emitResponse(streamId, HttpResponse())
          network.expectDecodedHEADERS(streamId).status shouldBe StatusCodes.OK
        })

      for (programmatic <- List(false, true))
        s"apply the ${if (programmatic) "programmatic" else "configured"} outbound HPACK insertion policy on the connection"
          .inAssertAllStagesStopped(
            new TestSetup with RequestResponseProbes {
              override def settings: ServerSettings =
                super.settings.withHttp2Settings(
                  if (programmatic)
                    super.settings.http2Settings.withHpackIndexingPolicy((name, value) =>
                      name == "x-synthetic-trace" && value == "trace-value")
                  else Http2ServerSettings(
                    """pekko.http.server.http2.hpack-no-index-headers = ["X-Synthetic-Trace"]"""))

              val selected = "x-synthetic-trace"
              val normal = "x-label"
              val request = HttpRequest(uri = "https://www.example.com/")
              val response = HttpResponse(headers = List(
                RawHeader("X-Synthetic-Trace", "trace-value"),
                RawHeader(normal, "stable-label")))
              val fields = new Http2FrameProbe.IndexedHeaderProbe(Set(selected, normal))

              for (streamId <- List(1, 3)) {
                network.sendRequest(streamId, request)
                user.expectRequest()
                user.emitResponse(streamId, response)
                val seen = fields.read(network.expectHeaderBlock(streamId))
                seen(selected) shouldBe ("trace-value" -> false)
                seen(normal) shouldBe ("stable-label" -> (streamId == 3))
              }
            })

      "GET request in one HEADERS frame".inAssertAllStagesStopped(new SimpleRequestResponseRoundtripSetup {
        requestResponseRoundtrip(
          streamId = 1,
          requestHeaderBlock = HPackSpecExamples.C41FirstRequestWithHuffman,
          expectedRequest =
            HttpRequest(HttpMethods.GET, "http://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`),
          response = HPackSpecExamples.FirstResponse,
          expectedResponseHeaderBlock = HPackSpecExamples.C61FirstResponseWithHuffman)
      })
      "GOAWAY when invalid headers frame".inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        override def handlerFlow: Flow[HttpRequest, HttpResponse, NotUsed] =
          Flow[HttpRequest].map { req =>
            HttpResponse(entity = req.entity).addAttribute(Http2.streamId, req.attribute(Http2.streamId).get)
          }

        val headerBlock = hex"00 00 01 01 05 00 00 00 01 40"
        network.sendHEADERS(1, endStream = false, endHeaders = true, headerBlockFragment = headerBlock)

        val (_, errorCode) = network.expectGOAWAY(0) // since we have not processed any stream
        errorCode should ===(ErrorCode.COMPRESSION_ERROR)
        network.expectComplete()
      })
      "GOAWAY when second request on different stream has invalid headers frame".inAssertAllStagesStopped(
        new SimpleRequestResponseRoundtripSetup {
          requestResponseRoundtrip(
            streamId = 1,
            requestHeaderBlock = HPackSpecExamples.C41FirstRequestWithHuffman,
            expectedRequest =
              HttpRequest(HttpMethods.GET, "http://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`),
            response = HPackSpecExamples.FirstResponse,
            expectedResponseHeaderBlock = HPackSpecExamples.C61FirstResponseWithHuffman)

          // example from: https://github.com/summerwind/h2spec/blob/master/4_3.go#L18
          val incorrectHeaderBlock = hex"00 00 01 01 05 00 00 00 01 40"
          network.sendHEADERS(3, endStream = false, endHeaders = true, headerBlockFragment = incorrectHeaderBlock)

          val (_, errorCode) = network.expectGOAWAY(1) // since we have successfully started processing stream `1`
          errorCode should ===(ErrorCode.COMPRESSION_ERROR)
          network.expectComplete()
        })
      "Three consecutive GET requests".inAssertAllStagesStopped(new SimpleRequestResponseRoundtripSetup {
        import CacheDirectives._
        import headers.`Cache-Control`
        requestResponseRoundtrip(
          streamId = 1,
          requestHeaderBlock = HPackSpecExamples.C41FirstRequestWithHuffman,
          expectedRequest =
            HttpRequest(HttpMethods.GET, "http://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`),
          response = HPackSpecExamples.FirstResponse,
          expectedResponseHeaderBlock = HPackSpecExamples.C61FirstResponseWithHuffman)
        requestResponseRoundtrip(
          streamId = 3,
          requestHeaderBlock = HPackSpecExamples.C42SecondRequestWithHuffman,
          expectedRequest = HttpRequest(
            method = HttpMethods.GET,
            uri = "http://www.example.com/",
            headers = Vector(`Cache-Control`(`no-cache`)),
            protocol = HttpProtocols.`HTTP/2.0`),
          response = HPackSpecExamples.SecondResponse,
          // our hpack compressor chooses the non-huffman form probably because it seems to have same length
          expectedResponseHeaderBlock = HPackSpecExamples.C52SecondResponseWithoutHuffman)
        requestResponseRoundtrip(
          streamId = 5,
          requestHeaderBlock = HPackSpecExamples.C43ThirdRequestWithHuffman,
          expectedRequest = HttpRequest(
            method = HttpMethods.GET,
            uri = "https://www.example.com/index.html",
            headers = RawHeader("custom-key", "custom-value") :: Nil,
            protocol = HttpProtocols.`HTTP/2.0`),
          response = HPackSpecExamples.ThirdResponse,
          expectedResponseHeaderBlock = HPackSpecExamples.C63ThirdResponseWithHuffman)
      })
      "keep outbound HPACK tables separate when reusing a server graph" in StreamTestKit.assertAllStagesStopped {
        import HPackSpecExamples._
        val settings = ServerSettings(system).withServerHeader(None)
        val sharedServer = Http2Blueprint.serverStack(settings, system.log, telemetry = NoOpTelemetry,
          dateHeaderRendering = Http().dateHeaderRendering)

        def withPeer(run: SimpleRequestResponseRoundtripSetup => Unit): Unit = {
          val peer = new SimpleRequestResponseRoundtripSetup {
            override def modifyServer(
                _server: BidiFlow[HttpResponse, ByteString, ByteString, HttpRequest, ServerTerminator]) =
              sharedServer
          }
          try run(peer)
          finally {
            try peer.network.fromNet.sendComplete()
            finally peer.network.toNet.cancel()
          }
        }

        val request = HttpRequest(HttpMethods.GET, "http://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`)
        val otherResponse = FirstResponse.withHeaders(FirstResponse.headers :+ RawHeader("k", "x"))
        // The golden octets pin Pekko's default encoder choices, not the RFC's only valid encoding.
        // A literal with incremental indexing for k: x, following the RFC example's fields.
        val otherFirstBlock = C61FirstResponseWithHuffman ++ hex"40 01 6b 01 78"

        withPeer { first =>
          first.requestResponseRoundtrip(1, C41FirstRequestWithHuffman, request, FirstResponse,
            C61FirstResponseWithHuffman)

          // Keep both materializations live. The second needs a fresh table and learns a distinct entry.
          withPeer { second =>
            second.requestResponseRoundtrip(1, C41FirstRequestWithHuffman, request, otherResponse, otherFirstBlock)

            val nextRequest = request.withHeaders(headers.`Cache-Control`(CacheDirectives.`no-cache`))
            first.requestResponseRoundtrip(3, C42SecondRequestWithHuffman, nextRequest, SecondResponse,
              C52SecondResponseWithoutHuffman)
          }
        }
      }

      "GET request in one HEADERS and one CONTINUATION frame".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val headerBlock = HPackSpecExamples.C41FirstRequestWithHuffman
          val fragment1 = headerBlock.take(8) // must be grouped by octets
          val fragment2 = headerBlock.drop(8)

          network.sendHEADERS(1, endStream = true, endHeaders = false, fragment1)
          user.requestIn.ensureSubscription()
          user.requestIn.expectNoMessage(100.millis)
          network.sendCONTINUATION(1, endHeaders = true, fragment2)

          val request = user.expectRequestRaw()

          request.method shouldBe HttpMethods.GET
          request.uri shouldBe Uri("http://www.example.com/")

          val streamId = request.attribute(Http2.streamId).getOrElse(Http2Compliance.missingHttpIdHeaderException)
          user.emitResponse(streamId, HPackSpecExamples.FirstResponse)
          val headerPayload = network.expectHeaderBlock(1)
          headerPayload shouldBe HPackSpecExamples.C61FirstResponseWithHuffman
        })

      "reject an unknown extension frame in the middle of a field block (5.5)".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val headerBlock = HPackSpecExamples.C41FirstRequestWithHuffman
          user.requestIn.request(1)

          network.sendHEADERS(1, endStream = true, endHeaders = false, headerBlock.take(8))
          // a frame of the unknown type 0xf0 on stream 1, with one octet of payload
          network.sendBytes(ByteString(0, 0, 1, 0xF0, 0, 0, 0, 0, 1, 0))
          network.sendCONTINUATION(1, endHeaders = true, headerBlock.drop(8))

          val (_, errorCode) = network.expectGOAWAY(0) // the request was not processed
          errorCode should ===(ErrorCode.PROTOCOL_ERROR)
          network.expectComplete()
          // the request is not handed to the application: the connection fails without delivering it
          user.requestIn.expectError()
        })

      "ignore an unknown extension frame between requests (5.5)".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val headerBlock = HPackSpecExamples.C41FirstRequestWithHuffman

          network.sendBytes(ByteString(0, 0, 1, 0xF0, 0, 0, 0, 0, 1, 0))
          network.sendHEADERS(1, endStream = true, endHeaders = false, headerBlock.take(8))
          network.sendCONTINUATION(1, endHeaders = true, headerBlock.drop(8))
          network.sendBytes(ByteString(0, 0, 1, 0xF0, 0, 0, 0, 0, 1, 0))

          user.expectRequest().uri shouldBe Uri("http://www.example.com/")
          user.emitResponse(1, HttpResponse())
          network.expectDecodedHEADERS(1).status shouldBe StatusCodes.OK
        })

      "assemble a GET request from a padded HEADERS frame and its CONTINUATION".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val streamId = 1
          val uri = Uri("https://www.example.com/padded")
          val note = RawHeader("x-note", "continued")
          val headerBlock = network.encodeHeaderPairs(Seq(
            ":method" -> "GET",
            ":scheme" -> uri.scheme,
            ":authority" -> uri.authority.toString,
            ":path" -> uri.path.toString,
            note.name -> note.value))
          val (first, rest) = headerBlock.splitAt(headerBlock.length / 2)
          val padding = ByteString(0, 0, 0)
          val paddedFirst = ByteString(padding.length.toByte) ++ first ++ padding

          // Keep demand open so a request emitted before END_HEADERS, or emitted twice, is observable.
          user.requestIn.request(2)
          network.sendFrame(FrameType.HEADERS, Flags.END_STREAM | Flags.PADDED, streamId, paddedFirst)
          user.requestIn.expectNoMessage(100.millis)
          network.sendCONTINUATION(streamId, endHeaders = true, rest)

          val request = user.requestIn.expectNext()
          request.method shouldBe HttpMethods.GET
          request.uri shouldBe uri
          request.headers should contain(note)
          request.entity.isKnownEmpty shouldBe true
          request.attribute(Http2.streamId) shouldBe Some(streamId)

          user.emitResponse(streamId, HttpResponse())
          network.expectDecodedResponseHEADERSPairs(streamId).toMap should contain(":status" -> "200")
          user.requestIn.expectNoMessage(100.millis)
        })

      "GET request in one HEADERS and two CONTINUATION frames".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val headerBlock = HPackSpecExamples.C41FirstRequestWithHuffman
          val fragment1 = headerBlock.take(8) // must be grouped by octets
          val fragment2 = headerBlock.drop(8).take(8)
          val fragment3 = headerBlock.drop(16)

          network.sendHEADERS(1, endStream = true, endHeaders = false, fragment1)
          user.requestIn.ensureSubscription()
          user.requestIn.expectNoMessage(100.millis)
          network.sendCONTINUATION(1, endHeaders = false, fragment2)
          network.sendCONTINUATION(1, endHeaders = true, fragment3)

          val request = user.expectRequestRaw()

          request.method shouldBe HttpMethods.GET
          request.uri shouldBe Uri("http://www.example.com/")

          val streamId = request.attribute(Http2.streamId).getOrElse(Http2Compliance.missingHttpIdHeaderException)
          user.emitResponse(streamId, HPackSpecExamples.FirstResponse)
          val headerPayload = network.expectHeaderBlock(1)
          headerPayload shouldBe HPackSpecExamples.C61FirstResponseWithHuffman
        })

      "reject an unfinished header block that grows beyond max-header-list-size".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxHeaderListSize(4096))

          val headerBlock = HPackSpecExamples.C41FirstRequestWithHuffman
          network.sendHEADERS(1, endStream = true, endHeaders = false, headerBlock)

          // the peer never sets END_HEADERS, so neither the HPACK decoder nor request dispatch ever run
          val fragment = ByteString(new Array[Byte](1024))
          (1 to 5).foreach(_ => network.sendCONTINUATION(1, endHeaders = false, fragment))

          val (_, errorCode) = network.expectGOAWAY()
          errorCode should ===(ErrorCode.ENHANCE_YOUR_CALM)
          network.expectComplete()

          // the connection is closed without ever dispatching the request
          user.requestIn.expectSubscriptionAndError() shouldBe a[Http2Compliance.Http2ProtocolException]
        })
      "reject an unfinished header block made up of empty CONTINUATION frames".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxHeaderListSize(256))

          val headerBlock = HPackSpecExamples.C41FirstRequestWithHuffman
          network.sendHEADERS(1, endStream = true, endHeaders = false, headerBlock)

          // empty fragments don't grow the header block but are accounted with their frame header size, so their
          // number is bounded as well (sent in one go because the connection is failed in between)
          network.sendBytes((1 to 64).map(_ =>
            FrameRenderer.render(ContinuationFrame(1, endHeaders = false, ByteString.empty))).reduce(_ ++ _))

          val (_, errorCode) = network.expectGOAWAY()
          errorCode should ===(ErrorCode.ENHANCE_YOUR_CALM)
          network.expectComplete()

          // the connection is closed without ever dispatching the request
          user.requestIn.expectSubscriptionAndError() shouldBe a[Http2Compliance.Http2ProtocolException]
        })
      "reject a header block that decodes to more than max-header-list-size".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxHeaderListSize(1024))

          val request = HttpRequest(
            uri = "http://www.example.com/",
            headers = RawHeader("big-header", "x" * 2000) :: Nil)
          network.sendHEADERS(1, endStream = true, endHeaders = true, network.encodeRequestHeaders(request))

          val (_, errorCode) = network.expectGOAWAY()
          errorCode should ===(ErrorCode.ENHANCE_YOUR_CALM)
          network.expectComplete()

          // the connection is closed without ever dispatching the request
          user.requestIn.expectSubscriptionAndError() shouldBe a[Http2Compliance.Http2ProtocolException]
        })
      "accept a header block that stays within max-header-list-size".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxHeaderListSize(1024))

          val request =
            HttpRequest(uri = "http://www.example.com/", headers = RawHeader("small-header", "x" * 100) :: Nil)
          network.sendHEADERS(1, endStream = true, endHeaders = true, network.encodeRequestHeaders(request))

          user.expectRequest().headers should contain(RawHeader("small-header", "x" * 100))
        })

      "reject a frame larger than max-frame-size".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxFrameSize(16384))

          // the length field allows up to 16 MiB, so an oversized frame has to be rejected on the frame header
          // rather than accepted and buffered
          network.sendDATA(1, endStream = true, ByteString(new Array[Byte](16385)))

          val (_, errorCode) = network.expectGOAWAY()
          errorCode should ===(ErrorCode.FRAME_SIZE_ERROR)
          network.expectComplete()
        })

      "reject a padded DATA frame that is too short to hold its Pad Length field".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val headers = Seq(
            ":method" -> "POST", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/upload")
          network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(headers))
          network.sendFrame(FrameType.DATA, Flags.PADDED, 1, ByteString.empty)

          val (_, errorCode) = network.expectGOAWAY()
          errorCode should ===(ErrorCode.FRAME_SIZE_ERROR)
        })

      "advertise SETTINGS_MAX_HEADER_LIST_SIZE to the peer" in
      new TestSetupWithoutHandshake with RequestResponseProbes {
        network.sendBytes(Http2Protocol.ClientConnectionPreface)
        network.expectSETTINGS().settings should contain(
          Setting(SettingIdentifier.SETTINGS_MAX_HEADER_LIST_SIZE, settings.http2Settings.maxHeaderListSize))
      }

      "fail if Http2StreamIdHeader missing" in pending
      "add a canonical Date header and preserve an explicitly supplied Date".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          import headers.Date

          def responseDates(streamId: Int, response: HttpResponse): Seq[String] = {
            network.sendRequest(streamId,
              HttpRequest(uri = "https://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`))
            user.expectRequest()
            user.emitResponse(streamId, response)
            // The usual decoded response helper omits Date.
            val pairs = network.decodeHeaders(network.expectHeaderBlock(streamId))
            pairs should contain(":status" -> "200")
            pairs.collect { case ("date", value) => value }
          }

          val generatedDates = responseDates(1, HttpResponse())
          generatedDates should have size 1
          val generated = generatedDates.head
          val imfFixdate = """[A-Z][a-z]{2}, \d{2} [A-Z][a-z]{2} \d{4} \d{2}:\d{2}:\d{2} GMT"""
          (generated should fullyMatch).regex(imfFixdate)
          HttpHeader.parse("Date", generated) match {
            case HttpHeader.ParsingResult.Ok(Date(date), Nil) => date.toRfc1123DateTimeString shouldBe generated
            case other                                        => fail(s"Expected a valid generated Date header, got $other")
          }

          val supplied = Date(DateTime(1994, 11, 6, 8, 49, 37))
          responseDates(3, HttpResponse(headers = List(supplied))) shouldBe Seq("Sun, 06 Nov 1994 08:49:37 GMT")
        })

      "support custom methods".inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        lazy val customMethod = HttpMethod.custom("BANANA")
        override def settings = {
          val default = super.settings
          default.withParserSettings(default.parserSettings.withCustomMethods(customMethod))
        }

        val request = HttpRequest(
          method = customMethod,
          uri = "http://www.example.com/",
          headers = Vector(),
          protocol = HttpProtocols.`HTTP/2.0`)
        val streamId = 1
        val requestHeaderBlock = network.encodeRequestHeaders(request)
        network.sendHEADERS(streamId, endStream = true, endHeaders = true, requestHeaderBlock)
        user.expectRequest().method shouldBe customMethod
      })

      "parse headers to modeled headers".inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        import CacheDirectives._
        import headers._
        val expectedRequest = HttpRequest(
          method = HttpMethods.GET,
          uri = "http://www.example.com/",
          headers =
            Vector(`Cache-Control`(`no-cache`), `Cache-Control`(`max-age`(1000)), `Access-Control-Allow-Origin`.`*`),
          protocol = HttpProtocols.`HTTP/2.0`)
        val streamId = 1
        val requestHeaderBlock = network.encodeRequestHeaders(HttpRequest(
          method = HttpMethods.GET,
          uri = "http://www.example.com/",
          headers = Vector(
            RawHeader("cache-control", "no-cache"),
            RawHeader("cache-control", "max-age=1000"),
            RawHeader("access-control-allow-origin", "*")),
          protocol = HttpProtocols.`HTTP/2.0`))
        network.sendHEADERS(streamId, endStream = true, endHeaders = true, requestHeaderBlock)
        user.expectRequest().headers shouldBe expectedRequest.headers
      })

      "allow trailing headers on strict responses".inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        val streamId = 1
        val etag = ETag("saved")
        network.sendHEADERS(streamId, endStream = true, network.headersForRequest(Get("/")))
        user.expectRequest()
        val response =
          HttpResponse(StatusCodes.OK,
            headers = Seq(pekko.http.scaladsl.model.headers.Trailer(Seq("etag", "x-result"))),
            entity = HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString("Hello")))
            .addAttribute(AttributeKeys.trailer, Trailer(Seq(etag, RawHeader("X-Result", "Complete"))))
        user.emitResponse(streamId, response)

        val initialResponseHeaders = network.expectDecodedResponseHEADERSPairs(streamId, endStream = false)
        initialResponseHeaders.filter { case (name, _) =>
          name == "trailer" || name == "etag" || name == "x-result"
        } shouldEqual Seq("trailer" -> "etag, x-result")
        val (endStream, body) = network.expectDATAFrame(streamId)
        endStream shouldBe false
        body shouldBe ByteString("Hello")
        val trailingResponseHeaders = network.expectDecodedResponseHEADERSPairs(streamId, endStream = true)
        trailingResponseHeaders shouldEqual Seq("etag" -> etag.value, "x-result" -> "Complete")
      })

      "send trailing headers directly after the initial headers of an empty response".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val streamId = 1
          val etag = ETag("saved")
          network.sendRequest(streamId, Get("/"))
          user.expectRequest()
          user.emitResponse(streamId, HttpResponse().addAttribute(AttributeKeys.trailer, Trailer(etag)))

          network.expectDecodedResponseHEADERSPairs(streamId, endStream = false) should contain(":status" -> "200")
          network.expectDecodedResponseHEADERSPairs(streamId, endStream = true) shouldEqual Seq("etag" -> etag.value)
        })

      "ignore the reserved bit of a stream identifier".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          // RFC 9113 5.1.1: the high bit of the stream identifier is reserved and must be ignored when receiving,
          // so this is a frame for stream 1 rather than one for an unusable negative stream id
          network.sendHEADERS(1 | 0x80000000, endStream = true, network.headersForRequest(Get("/")))

          user.expectRequest()
        })
      "drop a response header whose value contains CRLF".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val streamId = 1
          network.sendHEADERS(streamId, endStream = true, network.headersForRequest(Get("/")))
          user.expectRequest()
          user.emitResponse(streamId,
            HttpResponse(StatusCodes.OK, headers = RawHeader("x-trace", "ok\r\nset-cookie: injected=1") :: Nil))

          val responseHeaders = network.expectDecodedResponseHEADERSPairs(streamId)
          responseHeaders.map(_._1) should not contain "x-trace"
          responseHeaders.exists { case (_, v) => v.contains("injected") } should be(false)
        })
      "drop a response trailer header whose value contains CRLF".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val streamId = 1
          network.sendHEADERS(streamId, endStream = true, network.headersForRequest(Get("/")))
          user.expectRequest()
          val response =
            HttpResponse(StatusCodes.OK,
              entity = HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString("Hello")))
              .addAttribute(AttributeKeys.trailer,
                Trailer(Vector(RawHeader("x-evil", "ok\r\nset-cookie: injected=1"), RawHeader("x-good", "fine"))))
          user.emitResponse(streamId, response)

          network.expectHeaderBlock(streamId, endStream = false)
          network.expectDATA(streamId, endStream = false, ByteString("Hello"))
          val trailingResponseHeaders = network.expectDecodedResponseHEADERSPairs(streamId)
          trailingResponseHeaders should contain(("x-good", "fine"))
          trailingResponseHeaders.map(_._1) should not contain "x-evil"
        })
      "release connection-level flow control accounting when a stream with buffered data is reset"
        .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

          // Each round buffers request data that the handler never reads and then resets the stream. Those bytes must
          // be released from the connection-level accounting: otherwise the flow controller keeps counting them as
          // buffered forever, stops replenishing the connection window, and the peer runs out of window entirely.
          (0 until 6).foreach { i =>
            val streamId = 1 + i * 2
            network.sendHEADERS(streamId, endStream = false,
              network.headersForRequest(HttpRequest(HttpMethods.POST, "/")))
            user.expectRequest() // the entity is deliberately never read, so the data stays buffered
            network.sendDATA(streamId, endStream = false, ByteString(new Array[Byte](20000)))
            network.sendRST_STREAM(streamId, ErrorCode.CANCEL)
            network.pollForWindowUpdates(100.millis)
          }

          // the connection is still usable because the window was replenished along the way
          network.sendHEADERS(13, endStream = true, network.headersForRequest(Get("/")))
          user.expectRequest()
        })
      "consider stream as closed after sending out strict response > WINDOW_SIZE".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings =
            // allow only single stream to be able to probe whether main stream is closed
            super.settings.mapHttp2Settings(_.withMaxConcurrentStreams(1))

          network.sendSETTING(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, 1000)
          network.expectSettingsAck()

          val streamId = 1
          network.sendHEADERS(streamId, endStream = true, network.headersForRequest(Get("/")))
          user.expectRequest()
          val response =
            HttpResponse(StatusCodes.OK,
              entity = HttpEntity.Strict(
                ContentTypes.`application/octet-stream`,
                ByteString("a" * 2000))) // > default INITIAL_WINDOW_SIZE
              .addAttribute(AttributeKeys.trailer, Trailer(RawHeader("Status", "grpc-status 10")))

          // single configured stream is ongoing, so extra streams will be refused
          network.sendRequest(3, HttpRequest())
          network.expectRST_STREAM(3, ErrorCode.REFUSED_STREAM)

          user.emitResponse(streamId, response)

          network.expectHeaderBlock(streamId, endStream = false)
          network.expectDATA(streamId, endStream = false, ByteString("a" * 1000))
          network.toNet.request(5)
          network.sendWINDOW_UPDATE(streamId, 1000)
          network.expectDATA(streamId, endStream = false, ByteString("a" * 1000))
          val trailingResponseHeaders = network.expectDecodedResponseHEADERSPairs(streamId)
          trailingResponseHeaders.size should be(1)
          trailingResponseHeaders.head should be(("status", "grpc-status 10"))

          network.sendRequest(5, HttpRequest())
          user.expectRequest()
        })

      "acknowledge change to SETTINGS_HEADER_TABLE_SIZE in next HEADER frame".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendSETTING(SettingIdentifier.SETTINGS_HEADER_TABLE_SIZE, 2048)
          network.expectSettingsAck()

          val headerBlock = HPackSpecExamples.C41FirstRequestWithHuffman

          network.sendHEADERS(1, endStream = true, endHeaders = true, headerBlock)
          user.requestIn.ensureSubscription()
          user.requestIn.expectNoMessage(100.millis)

          val request = user.expectRequestRaw()

          request.method shouldBe HttpMethods.GET
          request.uri shouldBe Uri("http://www.example.com/")

          val streamId = request.attribute(Http2.streamId).getOrElse(Http2Compliance.missingHttpIdHeaderException)
          user.emitResponse(streamId, HPackSpecExamples.FirstResponse)
          val headerPayload = network.expectHeaderBlock(1)

          // Dynamic Table Size Update (https://www.rfc-editor.org/rfc/rfc7541.html#section-6.3) is
          //
          // 0   1   2   3   4   5   6   7
          // +---+---+---+---+---+---+---+---+
          // | 0 | 0 | 1 |   Max size (5+)   |
          // +---+---------------------------+
          //
          // 2048 is 100000000000 = 12 bits, i.e. needs more than 5 bits
          // 2048 - 31 = 2017 = 1111 1100001
          // 001 11111 = 63
          // 1 1100001 = 225
          // 0 0001111 = 15

          val dynamicTableUpdateTo2048 = ByteString(63, 225, 15)
          headerPayload shouldBe dynamicTableUpdateTo2048 ++ HPackSpecExamples.C61FirstResponseWithHuffman
        })
    }

    "support HEAD requests" should {
      abstract class HeadRequestSetup extends TestSetup with RequestResponseProbes {
        val TheStreamId = 1
        def sendHeadRequest(): HttpRequest = {
          network.sendRequest(TheStreamId,
            HttpRequest(HttpMethods.HEAD, "https://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`))
          user.expectRequest()
        }
      }

      "deliver the request to the handler with an empty entity".inAssertAllStagesStopped(new HeadRequestSetup {
        val request = sendHeadRequest()
        request.method shouldBe HttpMethods.HEAD
        request.entity shouldBe HttpEntity.Empty

        user.emitResponse(TheStreamId, HttpResponse())
        val pairs = network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = true).toMap
        pairs should contain(":status" -> "200")
        pairs.keySet should not contain "content-length"
      })

      "suppress trailing headers for a HEAD response without advertising a zero length".inAssertAllStagesStopped(
        new HeadRequestSetup {
          sendHeadRequest()
          user.emitResponse(TheStreamId, HttpResponse().addAttribute(AttributeKeys.trailer, Trailer(ETag("saved"))))
          val pairs = network.expectDecodedResponseHEADERSPairs(TheStreamId, endStream = true).toMap
          pairs should contain(":status" -> "200")
          pairs.keySet should not contain "content-length"
        })

      "omit a zero content-length for a typed empty entity".inAssertAllStagesStopped(new HeadRequestSetup {
        sendHeadRequest()
        user.emitResponse(TheStreamId,
          HttpResponse(entity = HttpEntity.empty(ContentTypes.`application/octet-stream`)))

        val pairs = network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = true).toMap
        pairs should contain("content-type" -> "application/octet-stream")
        pairs.keySet should not contain "content-length"
      })

      // RFC 9110 section 9.3.2: the server MUST NOT send content in a response to a HEAD request. The headers are
      // still rendered as they would be for a GET, so that the peer learns the size of the resource.
      "not send the response entity as DATA frames".inAssertAllStagesStopped(new HeadRequestSetup {
        sendHeadRequest()
        user.emitResponse(TheStreamId,
          HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, ByteString("abcde"))))

        val pairs = network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = true).toMap
        pairs should contain("content-length" -> "5")
        pairs should contain("content-type" -> "application/octet-stream")
        network.expectNoBytes(100.millis)
      })

      "end only the HEAD response without DATA on a shared TCP connection" in StreamTestKit.assertAllStagesStopped {
        val representation = ByteString.fromInts(0x43, 0x61, 0x66, 0xC3, 0xA9) // UTF-8 "Café", five octets
        val response = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, representation))
        val requests = TestProbe()
        val head = Promise[HttpResponse]()
        val get = Promise[HttpResponse]()
        val binding = Http().newServerAt("127.0.0.1", 0).bind { request =>
          requests.ref ! request
          if (request.method == HttpMethods.HEAD) head.future else get.future
        }.futureValue

        val host = binding.localAddress.getHostString
        val port = binding.localAddress.getPort
        val authority = s"$host:$port"
        val toServer = TestPublisher.probe[ByteString]()
        val frames = Http2FrameProbe()
        val network = new NetworkSide(toServer, frames.plainDataProbe, frames) with Http2FrameHpackSupport

        def sendRequest(streamId: Int, method: String): Unit = {
          val fields = network.encodeHeaderPairs(Seq(
            ":method" -> method, ":scheme" -> "http", ":authority" -> authority, ":path" -> "/resource"))
          network.sendHEADERS(streamId, endStream = true, endHeaders = true, fields)
        }

        try {
          val connection = Source.fromPublisher(toServer)
            .viaMat(Tcp(system).outgoingConnection(host, port))(Keep.right)
            .toMat(network.sink)(Keep.left)
            .run()
          connection.futureValue.remoteAddress.getPort shouldBe port
          network.sendBytes(Http2Protocol.ClientConnectionPreface ++ FrameRenderer.render(SettingsFrame(Nil)))
          network.expectSETTINGS()
          network.sendFrame(SettingsAckFrame(Nil))
          network.expectSettingsAck()

          sendRequest(1, "HEAD")
          sendRequest(3, "GET")
          val received = Vector.fill(2)(requests.expectMsgType[HttpRequest])
          received.map(_.method).toSet shouldBe Set(HttpMethods.HEAD, HttpMethods.GET)
          received.foreach { request =>
            request.uri shouldBe Uri(s"http://$authority/resource")
            request.protocol shouldBe HttpProtocols.`HTTP/2.0`
          }

          // RFC 9110 sections 8.6 and 9.3.2 and RFC 9113 section 8.1.1:
          // HEAD advertises the length of the GET representation without sending its content.
          head.success(response)
          val headFields = network.expectDecodedResponseHEADERSPairs(1, endStream = true).toMap
          headFields should contain(":status" -> "200")
          headFields should contain("content-length" -> "5")

          get.success(response)
          val getFields = network.expectDecodedResponseHEADERSPairs(3, endStream = false).toMap
          getFields should contain(":status" -> "200")
          getFields should contain("content-length" -> "5")
          network.expectDATA(3, endStream = true, representation)

          // Any HEAD DATA buffered in the wire probe must not pass unnoticed after the GET.
          val marker = ByteString("head-get")
          network.expectNoBytes(100.millis)
          network.sendFrame(PingFrame(ack = false, marker))
          network.expectFrame(FrameType.PING, Flags.ACK, 0, marker)
          toServer.sendComplete()
          network.plainDataProbe.expectComplete()
        } finally {
          try network.plainDataProbe.cancel()
          finally binding.terminate(1.second).futureValue
        }
      }

      "not send DATA frames for a streamed response entity and cancel it".inAssertAllStagesStopped(
        new HeadRequestSetup {
          sendHeadRequest()
          val entityDataOut = TestPublisher.probe[ByteString]()
          user.emitResponse(TheStreamId,
            HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
              Source.fromPublisher(entityDataOut))))

          network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = true)
          entityDataOut.expectCancellation()
          network.expectNoBytes(100.millis)
        })

      // the HTTP/1.1 equivalent is "to a HEAD request setting a custom Content-Type and Content-Length
      // (default response entity)" in ResponseRendererSpec: it lets a handler answer a HEAD request with the
      // size of the hypothetical GET response without producing the bytes
      "render content-length for a response entity with a known length but no bytes".inAssertAllStagesStopped(
        new HeadRequestSetup {
          sendHeadRequest()
          user.emitResponse(TheStreamId,
            HttpResponse(entity = HttpEntity.Default(ContentTypes.`application/octet-stream`, 100, Source.empty)))

          network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = true).toMap should contain(
            "content-length" -> "100")
          network.expectNoBytes(100.millis)
        })

      "translate HEAD to GET when transparent-head-requests is enabled and still strip the body".inAssertAllStagesStopped(
        new HeadRequestSetup {
          override def settings: ServerSettings = super.settings.withTransparentHeadRequests(true)

          sendHeadRequest().method shouldBe HttpMethods.GET

          user.emitResponse(TheStreamId,
            HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, ByteString("abcde"))))
          network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = true).toMap should contain(
            "content-length" -> "5")
          network.expectNoBytes(100.millis)
        })

      "keep HEAD when transparent-head-requests is disabled".inAssertAllStagesStopped(new HeadRequestSetup {
        sendHeadRequest().method shouldBe HttpMethods.HEAD

        user.emitResponse(TheStreamId, HttpResponse())
        network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId).toMap should contain(":status" -> "200")
      })
    }

    // The status based rules are the ones PR #962 introduced for HTTP/1.1 in HttpMethod.contentLengthAllowed. They
    // do not depend on the request method, so they are exercised here with a plain GET.
    "render content-length according to the response status" should {
      abstract class GetRequestSetup extends TestSetup with RequestResponseProbes {
        val TheStreamId = 1
        def responsePairs(response: HttpResponse): Map[String, String] = {
          network.sendRequest(TheStreamId,
            HttpRequest(HttpMethods.GET, "https://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`))
          user.expectRequest()
          user.emitResponse(TheStreamId, response)
          network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId).toMap
        }
      }

      "render it for a 200 with an empty entity".inAssertAllStagesStopped(new GetRequestSetup {
        responsePairs(HttpResponse()) should contain("content-length" -> "0")
      })

      "not render it for a 204".inAssertAllStagesStopped(new GetRequestSetup {
        val pairs = responsePairs(HttpResponse(StatusCodes.NoContent))
        pairs should contain(":status" -> "204")
        pairs.keySet should not contain "content-length"
      })

      "suppress trailing headers for a 204 response".inAssertAllStagesStopped(new GetRequestSetup {
        val response = HttpResponse(StatusCodes.NoContent).addAttribute(AttributeKeys.trailer, Trailer(ETag("saved")))
        responsePairs(response) should contain(":status" -> "204")
      })

      // 205 is deliberately not exempt: RFC 9112 section 6.3 only lets 1xx, 204 and 304 be self delimiting, so a 205
      // has to be framed. This is the case PR #962 fixed for HTTP/1.1 and the one http4s/http4s#7919 reports.
      "render it for a 205".inAssertAllStagesStopped(new GetRequestSetup {
        val pairs = responsePairs(HttpResponse(StatusCodes.ResetContent))
        pairs should contain(":status" -> "205")
        pairs should contain("content-length" -> "0")
      })

      // RFC 9110 section 15.4.5: a 304 is supposed to carry the content-length a 200 would have had, so rendering a
      // zero here would be actively misleading.
      "not render it for a 304".inAssertAllStagesStopped(new GetRequestSetup {
        val pairs = responsePairs(HttpResponse(StatusCodes.NotModified))
        pairs should contain(":status" -> "304")
        pairs.keySet should not contain "content-length"
      })
    }

    "preserve conditional GET 304 metadata in the terminal header block".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        val streamId = 1
        val etag = ETag("cached")
        val condition = headers.`If-None-Match`(headers.EntityTagRange(etag.etag))
        network.sendHEADERS(streamId, endStream = true,
          headers = Seq(
            RawHeader(":method", "GET"),
            RawHeader(":scheme", "https"),
            RawHeader(":authority", "www.example.com"),
            RawHeader(":path", "/cached"),
            condition))

        val request = user.expectRequest()
        request.method shouldEqual HttpMethods.GET
        request.header[headers.`If-None-Match`] shouldEqual Some(condition)
        val cacheControl = headers.`Cache-Control`(CacheDirectives.`max-age`(60))
        val vary = RawHeader("Vary", "Accept-Encoding")
        user.emitResponse(streamId, HttpResponse(StatusCodes.NotModified, headers = Seq(etag, vary, cacheControl)))

        val responseHeaders = network.expectDecodedResponseHEADERSPairs(streamId, endStream = true)
        val expectedFields = Seq(
          ":status" -> "304",
          "etag" -> "\"cached\"",
          "vary" -> "Accept-Encoding",
          "cache-control" -> "max-age=60")
        expectedFields.foreach { case (name, value) =>
          responseHeaders.filter(_._1 == name) shouldEqual Seq(name -> value)
        }
      })

    "send a single-range 206 with distinct representation and content lengths".inAssertAllStagesStopped(
      new TestSetup with HandlerFunctionSupport {
        import scala.concurrent.Future

        import pekko.http.scaladsl.server.Directives.{ complete, withRangeSupport }
        import pekko.http.scaladsl.server.Route

        override def handler: HttpRequest => Future[HttpResponse] =
          Route.toFunction(withRangeSupport {
            complete(HttpEntity(ContentTypes.`application/octet-stream`, ByteString("abcdefghij")))
          })(system)

        val streamId = 1
        val request = Get("https://www.example.com/document").addHeader(RawHeader("range", "bytes=3-5"))
        network.sendRequestHEADERS(streamId, request, endStream = true)

        val responseHeaders = network.expectDecodedResponseHEADERSPairs(streamId, endStream = false)
        val expectedFields = Seq(
          ":status" -> "206",
          "content-range" -> "bytes 3-5/10",
          "content-length" -> "3",
          "content-type" -> "application/octet-stream")
        expectedFields.foreach { case (name, value) =>
          responseHeaders.filter(_._1 == name) shouldEqual Seq(name -> value)
        }
        network.expectDATA(streamId, endStream = true, ByteString("def"))
      })

    for (strictSize <- Seq(0, 8)) {
      s"restore flow credit for discarded DATA padding before consuming an entity (strict limit $strictSize)"
        .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
          // Set a target just above twice the initial window so the existing batch policy runs on the first frame.
          private val initialWindow = Http2Protocol.InitialWindowSize
          private val targetWindow = 2 * initialWindow + 32
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(strictSize)
              .withIncomingConnectionLevelBufferSize(2 * Http2Protocol.InitialWindowSize + 32)
              .withIncomingStreamLevelBufferSize(2 * Http2Protocol.InitialWindowSize + 32))

          val body = ByteString("data")
          val headers = Seq(
            ":method" -> "POST", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/upload")
          network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(headers))
          if (strictSize == 0) user.expectRequest().entity.isStrict shouldBe false

          // One legal, small padded frame; its four body bytes are still retained in either receive path.
          network.sendFrame(FrameType.DATA, Flags.PADDED, 1, ByteString(2) ++ body ++ ByteString(0, 0))

          val updates = Seq(network.expect[WindowUpdateFrame](), network.expect[WindowUpdateFrame]())
          val returnedCredit = targetWindow - initialWindow + 3 // Pad Length field and the two padding bytes.
          updates should contain theSameElementsAs Seq(WindowUpdateFrame(0, returnedCredit),
            WindowUpdateFrame(1, returnedCredit))
        })

      s"deliver only entity bytes from final padded DATA with Content-Length (strict limit $strictSize)"
        .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(strictSize))

          val body = ByteString("data")
          val headers = Seq(
            ":method" -> "POST", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/upload",
            "content-length" -> body.length.toString)
          network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(headers))
          network.sendFrame(FrameType.DATA, Flags.PADDED | Flags.END_STREAM, 1,
            ByteString(2) ++ body ++ ByteString(0, 0))

          val received = user.expectRequest()
          received.entity.isStrict shouldBe (strictSize > 0)
          Await.result(received.entity.toStrict(3.seconds.dilated), 3.seconds.dilated).data shouldBe body
        })
    }

    "preserve received DATA credit across the strict-to-streamed entity handoff".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        private def initialWindow = Http2Protocol.InitialWindowSize
        // Buffered content keeps both windows above the batching threshold. Consuming it crosses the threshold.
        private def targetWindow = 2 * (initialWindow - 4)
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(4)
            .withIncomingConnectionLevelBufferSize(targetWindow)
            .withIncomingStreamLevelBufferSize(targetWindow))

        val headers = Seq(
          ":method" -> "POST", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/upload",
          "content-length" -> "4")
        network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(headers))
        network.sendFrame(FrameType.DATA, Flags.PADDED, 1, ByteString(2) ++ ByteString("ab") ++ ByteString(0, 0))
        network.sendDATA(1, endStream = false, ByteString("cd"))

        val request = user.expectRequest()
        request.entity.isStrict shouldBe false
        val entity = ByteStringSinkProbe()
        request.entity.dataBytes.runWith(entity.sink)
        entity.expectBytes(ByteString("abcd"))

        val restored = targetWindow - initialWindow + 7 // Four content bytes, plus three bytes of padding overhead.
        val updates = Seq(network.expect[WindowUpdateFrame](), network.expect[WindowUpdateFrame]())
        updates should contain theSameElementsAs Seq(WindowUpdateFrame(0, restored), WindowUpdateFrame(1, restored))

        network.sendDATA(1, endStream = true, ByteString.empty)
        entity.expectComplete()
      })

    "fail the connection with PROTOCOL_ERROR when DATA padding exceeds the frame payload".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        val headers = Seq(
          ":method" -> "POST", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/upload")
        network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(headers))
        // Pad Length 3 with only two octets left in the frame (RFC 9113, section 6.1)
        network.sendFrame(FrameType.DATA, Flags.PADDED, 1, ByteString(3, 0, 0))

        val (_, errorCode) = network.expectGOAWAY()
        errorCode shouldBe ErrorCode.PROTOCOL_ERROR
        network.expectComplete()
      })

    "reset a stream whose collected DATA exceeds the stream window only through its padding".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        private def initialWindow = Http2Protocol.InitialWindowSize
        // keep the entity in the collecting state for the whole stream window, and let the padded frame through
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withMaxConcurrentStreams(1)
            .withMinCollectStrictEntitySize(2 * initialWindow)
            .withMaxFrameSize(1024 * 1024))

        val headers = Seq(
          ":method" -> "POST", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/upload")
        network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(headers))

        // raise the connection window so that only the stream window can be exceeded below
        network.sendDATA(1, endStream = false, ByteString("0000"))
        network.expectWindowUpdate()

        // The entity bytes alone still fit the stream window (4 + initialWindow - 5 = initialWindow - 1), the
        // Pad Length field and one octet of padding do not.
        val body = ByteString(new Array[Byte](initialWindow - 5))
        network.sendFrame(FrameType.DATA, Flags.PADDED, 1, ByteString(1) ++ body ++ ByteString(0))
        network.expectRST_STREAM(1, ErrorCode.FLOW_CONTROL_ERROR)
      })

    "restore connection credit, padding included, for padded DATA received after the stream was cancelled"
      .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        // Set a target just above twice the initial window so the existing batch policy runs on the first frame.
        private def initialWindow = Http2Protocol.InitialWindowSize
        private def targetWindow = 2 * initialWindow + 32
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(0)
            .withIncomingConnectionLevelBufferSize(targetWindow)
            .withIncomingStreamLevelBufferSize(targetWindow))

        val headers = Seq(
          ":method" -> "POST", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/upload")
        network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(headers))
        val entity = ByteStringSinkProbe()
        user.expectRequest().entity.dataBytes.runWith(entity.sink)
        entity.cancel()
        // the stream is kept for the response, and closed once that has been sent
        user.emitResponse(1, HttpResponse(StatusCodes.NoContent))
        network.expectDecodedResponseHEADERSPairs(streamId = 1, endStream = true) should contain(":status" -> "204")
        network.expectRST_STREAM(1, ErrorCode.NO_ERROR)

        // DATA the client sent before it saw the RST_STREAM: discarded, but still charged to the connection window.
        network.sendFrame(FrameType.DATA, Flags.PADDED, 1, ByteString(2) ++ ByteString("data") ++ ByteString(0, 0))

        // Only connection-level credit comes back, covering the Pad Length field, the payload and the padding.
        val returnedCredit = targetWindow - initialWindow + 7
        network.expect[WindowUpdateFrame]() shouldBe WindowUpdateFrame(0, returnedCredit)
        network.expectNoBytes(100.millis)
      })

    "fail the connection with FLOW_CONTROL_ERROR when DATA on a cancelled stream exceeds the connection window"
      .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(0).withMaxFrameSize(1024 * 1024))

        val headers = Seq(
          ":method" -> "POST", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/upload")
        network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(headers))
        val entity = ByteStringSinkProbe()
        user.expectRequest().entity.dataBytes.runWith(entity.sink)
        entity.cancel()
        // the stream is kept for the response, and closed once that has been sent
        user.emitResponse(1, HttpResponse(StatusCodes.NoContent))
        network.expectDecodedResponseHEADERSPairs(streamId = 1, endStream = true) should contain(":status" -> "204")
        network.expectRST_STREAM(1, ErrorCode.NO_ERROR)

        // No connection credit has been granted beyond the initial window yet.
        // Sent as a raw frame, since the test side's window tracking would reject it.
        network.sendFrame(FrameType.DATA, ByteFlag.Zero, 1,
          ByteString(new Array[Byte](Http2Protocol.InitialWindowSize + 1)))
        network.expectGOAWAY(1)._2 shouldBe ErrorCode.FLOW_CONTROL_ERROR
      })

    "complete an empty request entity after consecutive empty DATA frames".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        val streamId = 1
        val request = HttpRequest(
          method = HttpMethods.POST,
          uri = "https://example.com/upload",
          protocol = HttpProtocols.`HTTP/2.0`)
        network.sendRequestHEADERS(streamId, request, endStream = false)
        val body = user.expectRequest().entity.dataBytes.runFold(ByteString.empty)(_ ++ _)

        network.sendDATA(streamId, endStream = false, ByteString.empty)
        network.sendDATA(streamId, endStream = false, ByteString.empty)
        network.sendDATA(streamId, endStream = true, ByteString.empty)

        Await.result(body, 3.seconds.dilated) shouldBe ByteString.empty
      })

    "deliver a request whose HEADERS and final DATA arrive in one chunk".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        val streamId = 1
        val request = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload")
        val body = ByteString("request body")
        val headerBlock = network.encodeHeaderPairs(Seq(
          ":method" -> "POST",
          ":scheme" -> "https",
          ":authority" -> "example.com",
          ":path" -> "/upload"))
        network.sendBytes(
          FrameRenderer.render(HeadersFrame(streamId, endStream = false, endHeaders = true, headerBlock, None)) ++
          FrameRenderer.renderFrame(FrameType.DATA, Flags.END_STREAM, streamId, body))

        val received = user.expectRequest()
        received.method shouldBe request.method
        received.uri shouldBe request.uri
        Await.result(received.entity.dataBytes.runFold(ByteString.empty)(_ ++ _), 3.seconds.dilated) shouldBe body
      })

    "drain an unregistered method's request body independently of its 501 response" in StreamTestKit.assertAllStagesStopped {
      val setup = new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(0)
            .withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))
      }
      import setup._

      try {
        user.requestIn.request(1)
        val extension = HttpRequest(HttpMethod.custom("SYNC"), "https://example.com/catalog", entity = "book")
        network.sendRequestHEADERS(1, extension, endStream = false)
        network.expectDecodedResponseHEADERSPairs(1, endStream = false) should contain(":status" -> "501")
        network.expectDATA(1, endStream = true, ByteString("Unsupported HTTP method"))
        network.sendDATA(1, endStream = true, ByteString("book"))

        // Only the ordinary request reaches the application, which still owns its entity.
        network.sendRequest(3, HttpRequest(HttpMethods.POST, "https://example.com/orders", entity = "order"))
        val request = user.requestIn.expectNext()
        request.attribute(Http2.streamId) shouldBe Some(3)
        request.method shouldBe HttpMethods.POST
        request.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe ByteString("order")
        user.emitResponse(3, HttpResponse())
        network.expectDecodedResponseHEADERSPairs(3) should contain(":status" -> "200")

        // The 501 alone does not show that the first request stream has retired.
        val terminated = serverTerminator.terminate(1.minute)
        network.expectGOAWAY(3)._2 shouldBe ErrorCode.NO_ERROR
        network.expectComplete()
        terminated.futureValue
      } finally {
        network.fromNet.sendComplete()
        network.toNet.cancel()
      }
    }

    "answer a registered method with an unsupported URI scheme with a 400 on its stream and keep the connection"
      .inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          user.requestIn.request(1)
          network.sendHEADERS(1, endStream = true, endHeaders = true,
            network.encodeHeaderPairs(Seq(
              ":method" -> "GET",
              ":scheme" -> "ftp",
              ":authority" -> "example.com",
              ":path" -> "/")))
          network.expectDecodedResponseHEADERSPairs(1, endStream = false).toMap should contain(":status" -> "400")
          network.expectDATAFrame(1)._1 shouldBe true

          network.sendRequest(3,
            HttpRequest(HttpMethods.GET, "https://example.com/", protocol = HttpProtocols.`HTTP/2.0`))
          user.requestIn.expectNext().attribute(Http2.streamId) shouldBe Some(3)
          user.emitResponse(3, HttpResponse())
          network.expectDecodedResponseHEADERSPairs(3).toMap should contain(":status" -> "200")
        })

    "deliver a streamed request body in order after sending a complete response".inAssertAllStagesStopped(
      new TestSetup with RequestResponseProbes {
        // Keep the small upload within the initial window without issuing connection credit.
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

        def requestHeaders(method: String, path: String, headers: (String, String)*): ByteString =
          network.encodeHeaderPairs(Seq(
            ":method" -> method, ":scheme" -> "https", ":authority" -> "example.com", ":path" -> path) ++ headers)

        val streamId = 1
        val first = ByteString("first-")
        val second = ByteString("second-")
        val last = ByteString("last")
        val expectedBody = first ++ second ++ last
        val postHeaders = requestHeaders("POST", "/upload",
          "content-type" -> "application/octet-stream", "content-length" -> expectedBody.length.toString)
        network.sendHEADERS(streamId, endStream = false, endHeaders = true, postHeaders)
        val received = user.expectRequest()
        received.method shouldBe HttpMethods.POST
        received.uri shouldBe Uri("https://example.com/upload")
        received.entity.isStrict shouldBe false

        user.emitResponse(streamId, HttpResponse())
        network.expectDecodedResponseHEADERSPairs(streamId, endStream = true) should contain(":status" -> "200")

        network.sendDATA(streamId, endStream = false, first)
        network.sendDATA(streamId, endStream = false, second)
        network.sendDATA(streamId, endStream = true, last)

        // A later stream must reach the server before the app subscribes to the POST body.
        // This ensures all DATA above has arrived without relying on a scheduling delay.
        network.sendHEADERS(3, endStream = true, endHeaders = true, requestHeaders("GET", "/next"))
        user.expectRequest().uri shouldBe Uri("https://example.com/next")
        user.emitResponse(3, HttpResponse())
        network.expectDecodedResponseHEADERSPairs(3, endStream = true) should contain(":status" -> "200")

        val body = received.entity.dataBytes.runFold(ByteString.empty)(_ ++ _)
        Await.result(body, 3.seconds.dilated) shouldBe expectedBody
      })

    // The real TLS/TCP stages must stop before this test ends: otherwise the next test's
    // assertAllStagesStopped kills them and their "Unexpected termination" warnings fail that test.
    "complete a collected request on trailing HEADERS and replenish connection credit over TLS" in StreamTestKit
      .assertAllStagesStopped {
        import javax.net.ssl.SSLEngine

        import pekko.http.impl.util.ExampleHttpContexts
        import pekko.stream.TLSClosing
        import pekko.stream.scaladsl.{ Tcp, TLS }

        val host = "127.0.0.1"
        val tlsHost = "pekko.example.org"
        val receiveCapacity = 64 * 1024
        val requests = TestProbe()
        val finalResponse = Promise[HttpResponse]()
        val binding = Http().newServerAt(host, 0)
          .enableHttps(ExampleHttpContexts.exampleServerContext)
          .adaptSettings(_.withEnableHttp2(true).mapHttp2Settings(_.withMaxConcurrentStreams(1)
            .withIncomingConnectionLevelBufferSize(receiveCapacity)
            .withMinCollectStrictEntitySize(receiveCapacity)))
          .bind { request =>
            requests.ref ! request
            finalResponse.future
          }.futureValue

        try {
          val port = binding.localAddress.getPort
          val negotiated = Promise[SSLEngine]()
          val tls = TLS(
            () => {
              val engine = ExampleHttpContexts.exampleClientContext.engineCreator(Some((tlsHost, port)))
              val parameters = engine.getSSLParameters
              parameters.setApplicationProtocols(Array("h2"))
              engine.setSSLParameters(parameters)
              val _ = negotiated.trySuccess(engine)
              engine
            },
            closing = TLSClosing.eagerClose)
          val frames = Http2FrameProbe()
          val fromPeer = TestPublisher.probe[ByteString]()
          val network = new NetworkSide(fromPeer, frames.plainDataProbe, frames) with Http2FrameHpackSupport
          val connection = Http2Blueprint.unwrapTls.atop(tls).join(Tcp().outgoingConnection(host, port))
          val _ = Source.fromPublisher(fromPeer).via(connection).runWith(frames.sink)

          try {
            network.sendBytes(Http2Protocol.ClientConnectionPreface)
            network.sendFrame(SettingsFrame(Nil))
            network.expectSETTINGS()
            network.sendFrame(SettingsAckFrame(Nil))
            network.expectSettingsAck()
            negotiated.future.futureValue.getApplicationProtocol shouldBe "h2"

            val streamId = 1
            val contentType = ContentTypes.`application/octet-stream`
            // Spend the initial receive credit without reaching the strict-to-streamed threshold.
            val body = ByteString(Array.tabulate[Byte](receiveCapacity - 1)(i => (i % 251).toByte))
            val trailer = RawHeader("x-upload-result", "complete")
            val requestFields = Seq(
              ":method" -> "POST",
              ":scheme" -> "https",
              ":authority" -> s"$tlsHost:$port",
              ":path" -> "/upload",
              "content-type" -> "application/octet-stream",
              "content-length" -> body.length.toString,
              "trailer" -> trailer.name)
            network.sendHEADERS(streamId, endStream = false, endHeaders = true,
              network.encodeHeaderPairs(requestFields))
            body.grouped(Http2Protocol.InitialMaxFrameSize).foreach { part =>
              network.sendDATA(streamId, endStream = false, part)
            }

            // A peer ACK after the DATA establishes that the server reached this point before END_STREAM.
            val pingData = ByteString("received")
            network.sendFrame(PingFrame(ack = false, pingData))
            network.expectFrame(FrameType.PING, Flags.ACK, 0, pingData)
            requests.expectNoMessage(100.millis)
            network.remainingWindowForIncomingDataOnConnection shouldBe 0

            // RFC 9113 section 8.1 allows the trailing field block to finish the normal request.
            network.sendHEADERS(streamId, endStream = true, headers = List(trailer))
            val received = requests.expectMsgType[HttpRequest]
            received.protocol shouldBe HttpProtocols.`HTTP/2.0`
            received.method shouldBe HttpMethods.POST
            received.uri shouldBe Uri(s"https://$tlsHost:$port/upload")
            received.entity shouldBe HttpEntity.Strict(contentType, body)
            received.headers.exists(_.is(trailer.lowercaseName)) shouldBe false
            network.expect[WindowUpdateFrame]() shouldBe WindowUpdateFrame(0, receiveCapacity)

            finalResponse.success(HttpResponse())
            network.expectDecodedResponseHEADERSPairs(streamId, endStream = true) should contain(":status" -> "200")
          } finally {
            try fromPeer.sendComplete()
            finally frames.plainDataProbe.cancel()
          }
        } finally {
          val _ = finalResponse.trySuccess(HttpResponse())
          binding.terminate(1.second).futureValue
        }
      }

    "reset a collecting request with PROTOCOL_ERROR on a malformed END_STREAM trailer and release its slot and receive credit"
      .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        private def receiveCapacity: Int = 64 * 1024
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withMaxConcurrentStreams(1)
            .withIncomingConnectionLevelBufferSize(receiveCapacity)
            .withMinCollectStrictEntitySize(receiveCapacity))

        val body = ByteString(Array.fill[Byte](receiveCapacity - 1)(0x61.toByte))
        def requestHeaders: ByteString = network.encodeHeaderPairs(Seq(
          ":method" -> "POST",
          ":scheme" -> "https",
          ":authority" -> "example.com",
          ":path" -> "/upload"))
        network.sendHEADERS(1, endStream = false, endHeaders = true, requestHeaders)
        body.grouped(Http2Protocol.InitialMaxFrameSize).foreach { part =>
          network.sendDATA(1, endStream = false, part)
        }
        network.remainingWindowForIncomingDataOnConnection shouldBe 0

        // RFC 9113 sections 8.1.1 and 8.3: pseudo-headers in a trailer section are malformed.
        network.sendHEADERS(1, endStream = true, endHeaders = true,
          network.encodeHeaderPairs(Seq(":path" -> "/bad-trailer")))
        network.expectRST_STREAM(1, ErrorCode.PROTOCOL_ERROR)
        network.expectWindowUpdate()
        network.remainingWindowForIncomingDataOnConnection shouldBe receiveCapacity
        user.requestIn.ensureSubscription()
        user.requestIn.expectNoMessage(100.millis)

        // Connection-specific fields in a trailer section also reset the stream and free the single stream slot.
        network.sendHEADERS(3, endStream = false, endHeaders = true, requestHeaders)
        network.sendDATA(3, endStream = false, ByteString("chunk"))
        network.sendHEADERS(3, endStream = true, endHeaders = true,
          network.encodeHeaderPairs(Seq("keep-alive" -> "timeout=5")))
        network.expectRST_STREAM(3, ErrorCode.PROTOCOL_ERROR)

        // Subsequent requests succeed, proving max-concurrent-streams slots and receive credit were released.
        network.sendHEADERS(5, endStream = true, endHeaders = true,
          network.encodeHeaderPairs(Seq(
            ":method" -> "GET",
            ":scheme" -> "https",
            ":authority" -> "example.com",
            ":path" -> "/ok")))
        user.expectRequest().uri shouldBe Uri("https://example.com/ok")
        user.emitResponse(5, HttpResponse())
        network.expectDecodedResponseHEADERSPairs(5).toMap should contain(":status" -> "200")
      })

    // RFC 9113 section 8.2.2: TE is the one connection-specific field a request may contain, if its value is "trailers".
    for (minCollectStrictEntityBytes <- Seq(0, 64))
      s"accept `te: trailers` in the trailer section of a request (min-collect-strict-entity-bytes = $minCollectStrictEntityBytes)"
        .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(minCollectStrictEntityBytes)
              // no WINDOW_UPDATE is due for the few bytes sent here
              .withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize)
              .withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

          network.sendHEADERS(1, endStream = false, endHeaders = true,
            network.encodeHeaderPairs(Seq(
              ":method" -> "POST",
              ":scheme" -> "https",
              ":authority" -> "example.com",
              ":path" -> "/upload")))
          network.sendDATA(1, endStream = false, ByteString("abc"))
          network.sendHEADERS(1, endStream = true, endHeaders = true,
            network.encodeHeaderPairs(Seq("te" -> "trailers", "x-upload-result" -> "complete")))

          val request = user.expectRequest()
          request.entity.toStrict(3.seconds.dilated).futureValue.data shouldBe ByteString("abc")
          user.emitResponse(1, HttpResponse())
          network.expectDecodedResponseHEADERSPairs(1, endStream = true) should contain(":status" -> "200")
        })

    "reject mid-stream HEADERS without END_STREAM with GOAWAY while collecting a strict request"
      .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(64)
            .withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

        val requestHeaders = network.encodeHeaderPairs(Seq(
          ":method" -> "POST",
          ":scheme" -> "https",
          ":authority" -> "example.com",
          ":path" -> "/upload"))
        network.sendHEADERS(1, endStream = false, endHeaders = true, requestHeaders)
        network.sendDATA(1, endStream = false, ByteString("abc"))
        network.sendHEADERS(1, endStream = false, endHeaders = true,
          network.encodeHeaderPairs(Seq("x-mid" -> "1")))
        network.expectGOAWAY(1)._2 shouldBe ErrorCode.PROTOCOL_ERROR
      })

    def requestTests(minCollectStrictEntityBytes: Int) = {
      abstract class RequestEntityTestSetup extends TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(minCollectStrictEntityBytes))

        val TheStreamId = 1
        protected def sendRequest(): Unit

        sendRequest()

        lazy val (receivedRequest, entityDataIn) = {
          val receivedRequest = user.expectRequest()
          val entityDataIn = ByteStringSinkProbe()
          receivedRequest.entity.dataBytes.runWith(entityDataIn.sink)
          entityDataIn.ensureSubscription()
          (receivedRequest, entityDataIn)
        }
      }

      abstract class WaitingForRequest(request: HttpRequest) extends RequestEntityTestSetup {
        protected def sendRequest(): Unit = network.sendRequest(TheStreamId, request)
      }
      abstract class WaitingForRequestData extends RequestEntityTestSetup {
        lazy val request = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload",
          protocol = HttpProtocols.`HTTP/2.0`)

        protected def sendRequest(): Unit =
          network.sendRequestHEADERS(TheStreamId, request, endStream = false)

        /**
         * The first DATA frame raises the connection-level and the stream-level window from the initial to the
         * configured size, once its data has been read. Waiting for exactly these two frames does not depend on timing.
         */
        def expectInitialWindowUpdates(): Unit = {
          network.expectWindowUpdate()
          network.expectWindowUpdate()
        }
      }
      s"support stream for request entity data (min-collect-strict-entity-bytes = $minCollectStrictEntityBytes)" should {
        "send data frames to entity stream".inAssertAllStagesStopped(new WaitingForRequestData {
          val data1 = ByteString("abcdef")
          network.sendDATA(TheStreamId, endStream = false, data1)
          entityDataIn.expectBytes(data1)

          val data2 = ByteString("zyxwvu")
          network.sendDATA(TheStreamId, endStream = false, data2)
          entityDataIn.expectBytes(data2)

          val data3 = ByteString("mnopq")
          network.sendDATA(TheStreamId, endStream = true, data3)
          entityDataIn.expectBytes(data3)
          entityDataIn.expectComplete()
        })
        "handle content-length and content-type of incoming request".inAssertAllStagesStopped(new WaitingForRequest(
          HttpRequest(
            method = HttpMethods.POST,
            uri = "https://example.com/upload",
            entity =
              HttpEntity(ContentTypes.`application/json`, 1337, Source.repeat("x").take(1337).map(ByteString(_))),
            protocol = HttpProtocols.`HTTP/2.0`)) {

          receivedRequest.entity.contentType should ===(ContentTypes.`application/json`)
          // FIXME: contentLength is not reported in all cases with HTTP/2
          // see https://github.com/akka/akka-http/issues/3843
          // receivedRequest.entity.isIndefiniteLength should ===(false)
          // receivedRequest.entity.contentLengthOption should ===(Some(1337L))
          entityDataIn.expectBytes(ByteString("x" * 1337))
          entityDataIn.expectComplete()
        })
        "fail entity stream because of the connection error if the peer sends data after the end of the stream"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
            entityDataIn.expectBytes(ByteString("abcdef"))
            expectInitialWindowUpdates()
            user.emitResponse(TheStreamId, HttpResponse())
            network.expectDecodedResponseHEADERSPairs(TheStreamId)

            // the application does not read this data, so the last of it is still buffered when more data arrives
            network.sendDATA(TheStreamId, endStream = false, ByteString("ghijkl"))
            network.sendDATA(TheStreamId, endStream = true, ByteString("mnopqr"))
            network.sendDATA(TheStreamId, endStream = false, ByteString("stuvwx"))

            network.expectGOAWAY(TheStreamId)._2 shouldBe ErrorCode.PROTOCOL_ERROR
            entityDataIn.expectError().getCause shouldBe a[Http2Compliance.Http2ConnectionErrorException]
          })
        "fail entity stream if the connection ends before the request is complete"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            val data1 = ByteString("abcdef")
            network.sendDATA(TheStreamId, endStream = false, data1)
            entityDataIn.expectBytes(data1)

            network.fromNet.sendComplete()
            entityDataIn.expectError() shouldBe Http2StreamHandling.ConnectionWasAbortedException
          })
        "fail entity stream if the connection ends before the application has read the complete request"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            // small chunks, so that most of the request stays buffered as long as nobody reads it
            override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withRequestEntityChunkSize(6))

            network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef" * 10))
            entityDataIn.expectUtf8EncodedString("abcdef")
            network.sendDATA(TheStreamId, endStream = true, ByteString("ghijkl"))

            network.fromNet.sendComplete()
            entityDataIn.expectError() shouldBe Http2StreamHandling.ConnectionWasAbortedException
          })
        "fail entity stream if peer sends RST_STREAM frame".inAssertAllStagesStopped(new WaitingForRequestData {
          val data1 = ByteString("abcdef")
          network.sendDATA(TheStreamId, endStream = false, data1)
          entityDataIn.expectBytes(data1)

          network.sendRST_STREAM(TheStreamId, ErrorCode.INTERNAL_ERROR)
          val error = entityDataIn.expectError()
          error.getMessage shouldBe "Stream with ID [1] was closed by peer with code INTERNAL_ERROR(0x02)"
        })
        if (minCollectStrictEntityBytes != 0)
          "not dispatch request at all if RST is received before any data".inAssertAllStagesStopped(
            new WaitingForRequestData {
              network.sendRST_STREAM(TheStreamId, ErrorCode.INTERNAL_ERROR)
              user.requestIn.ensureSubscription()
              user.requestIn.expectNoMessage(100.millis)

              // error is not surfaced anywhere
            })

        // Reproducing https://github.com/akka/akka-http/issues/2957
        "close the stream when we receive a RST after we have half-closed ourselves as well".inAssertAllStagesStopped(
          new WaitingForRequestData {
            // Client sends the request, but doesn't close the stream yet. This is a bit weird, but it's what grpcurl does ;)
            network.sendDATA(streamId = TheStreamId, endStream = false,
              ByteString(0, 0, 0, 0, 0x10, 0x22, 0x0E) ++ ByteString.fromString("GreeterService"))

            // We emit a 404 response, half-closing the stream.
            user.emitResponse(streamId = TheStreamId, HttpResponse(StatusCodes.NotFound))

            // The client closes the stream with a protocol error. This is somewhat questionable but it's what grpc-go does
            network.sendRST_STREAM(streamId = TheStreamId, ErrorCode.PROTOCOL_ERROR)
            entityDataIn.expectError()
            // Wait to give the warning (that we hope not to see) time to pop up.
            Thread.sleep(100)
          })
        if (minCollectStrictEntityBytes == 0)
          "not fail the whole connection when one stream is RST twice".inAssertAllStagesStopped(
            new WaitingForRequestData {
              network.sendRST_STREAM(TheStreamId, ErrorCode.STREAM_CLOSED)
              val error = entityDataIn.expectError()
              error.getMessage shouldBe "Stream with ID [1] was closed by peer with code STREAM_CLOSED(0x05)"
              network.expectNoBytes(100.millis)

              // https://http2.github.io/http2-spec/#StreamStates
              // Endpoints MUST ignore WINDOW_UPDATE or RST_STREAM frames received in this state,
              network.sendRST_STREAM(TheStreamId, ErrorCode.STREAM_CLOSED)
              network.expectNoBytes(100.millis)
            })

        "not fail the whole connection when data frames are received after stream was cancelled".inAssertAllStagesStopped(
          new WaitingForRequestData {
            // send some initial data
            val data1 = ByteString("abcdef")
            network.sendDATA(TheStreamId, endStream = false, data1)
            entityDataIn.expectBytes(data1)
            // Consume the initial connection and stream credit before checking the cancellation frames.
            expectInitialWindowUpdates()
            network.remainingWindowForIncomingData(TheStreamId) should be > Http2Protocol.InitialWindowSize

            // cancel the entity, the stream is closed once the response has been sent
            entityDataIn.cancel()
            user.emitResponse(TheStreamId, HttpResponse(StatusCodes.NoContent))
            network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = true) should contain(
              ":status" -> "204")
            network.expectRST_STREAM(TheStreamId)

            network.sendDATA(TheStreamId, endStream = false, ByteString("test"))
            // The earlier window update left enough connection credit, so no control frame is needed here.
            network.expectNoBytes(100.millis)
          })
        "keep the stream for the response if entity stream is canceled, and then end the request with NO_ERROR"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            val data1 = ByteString("abcdef")
            network.sendDATA(TheStreamId, endStream = false, data1)
            entityDataIn.expectBytes(data1)

            expectInitialWindowUpdates()

            // e.g. an entity that turned out to be larger than the application accepts
            entityDataIn.cancel()
            // what the client sends until it learns about that is dropped
            network.sendDATA(TheStreamId, endStream = false, ByteString("more"))

            user.emitResponse(TheStreamId, HttpResponse(StatusCodes.ContentTooLarge, entity = "too large"))
            network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = false) should contain(
              ":status" -> "413")
            network.expectDATA(TheStreamId, endStream = true, ByteString("too large"))
            // RFC 9113, section 8.1: sent after the complete response
            network.expectRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)
          })
        "end the request with NO_ERROR after a response without content if entity stream was canceled"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            val data1 = ByteString("abcdef")
            network.sendDATA(TheStreamId, endStream = false, data1)
            entityDataIn.expectBytes(data1)

            expectInitialWindowUpdates()

            entityDataIn.cancel()
            // the cancellation arrives before the response, and sends nothing by itself
            network.expectNoBytes(100.millis)
            user.emitResponse(TheStreamId, HttpResponse(StatusCodes.NoContent))
            network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = true) should contain(
              ":status" -> "204")
            network.expectRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)
          })
        "end the request with NO_ERROR after the trailer of the response if entity stream was canceled"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            val data1 = ByteString("abcdef")
            network.sendDATA(TheStreamId, endStream = false, data1)
            entityDataIn.expectBytes(data1)

            expectInitialWindowUpdates()

            entityDataIn.cancel()
            user.emitResponse(TheStreamId,
              HttpResponse(entity = HttpEntity.Chunked(
                ContentTypes.`application/octet-stream`,
                Source(List(
                  HttpEntity.Chunk("foo"),
                  HttpEntity.LastChunk(trailer = Seq[HttpHeader](RawHeader("grpc-status", "8"))))))))
            network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false)
            network.expectDATA(TheStreamId, endStream = false, ByteString("foo"))
            network.expectDecodedHEADERS(streamId = TheStreamId).headers should be(Seq(RawHeader("grpc-status", "8")))
            network.expectRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)
          })
        "end the request with NO_ERROR when a response that was being sent ends after entity stream was canceled"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            val data1 = ByteString("abcdef")
            network.sendDATA(TheStreamId, endStream = false, data1)
            entityDataIn.expectBytes(data1)

            expectInitialWindowUpdates()

            val entityDataOut = TestPublisher.probe[ByteString]()
            user.emitResponse(TheStreamId,
              HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
                Source.fromPublisher(entityDataOut))))
            network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = false) should contain(
              ":status" -> "200")

            entityDataIn.cancel()
            // the response goes on
            entityDataOut.sendNext(ByteString("abc"))
            network.expectDATA(TheStreamId, endStream = false, ByteString("abc"))
            entityDataOut.sendComplete()
            network.expectDATA(TheStreamId, endStream = true, ByteString.empty)
            network.expectRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)
          })
        "send the response without a reset if entity stream is canceled after the client ended its request"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            val data1 = ByteString("abcdef")
            network.sendDATA(TheStreamId, endStream = false, data1)
            entityDataIn.expectBytes(data1)

            expectInitialWindowUpdates()

            // The request ends on the wire while data of it is still buffered: these are more frames than the stages
            // between the buffer and the entity's subscriber take without demand.
            (1 to 200).foreach(_ => network.sendDATA(TheStreamId, endStream = false, ByteString("x")))
            network.sendDATA(TheStreamId, endStream = true, ByteString("y"))
            // the answer shows that all of that has been processed
            val pingData = ByteString("12345678")
            network.sendFrame(PingFrame(ack = false, pingData))
            network.expectFrame(FrameType.PING, Flags.ACK, 0, pingData)

            entityDataIn.cancel()
            // the cancellation arrives before the response, and sends nothing by itself
            network.expectNoBytes(100.millis)

            user.emitResponse(TheStreamId, HttpResponse(StatusCodes.NoContent))
            network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = true) should contain(
              ":status" -> "204")

            // the stream is closed on both sides, so the next frames belong to the next request
            val nextRequest = HttpRequest(uri = "https://example.com/next", protocol = HttpProtocols.`HTTP/2.0`)
            network.sendRequest(3, nextRequest)
            user.expectRequest() shouldBe nextRequest
            user.emitResponse(3, HttpResponse(StatusCodes.NoContent))
            network.expectDecodedResponseHEADERSPairs(streamId = 3, endStream = true) should contain(":status" -> "204")
          })
        abstract class WithCanceledEntity extends WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          entityDataIn.expectUtf8EncodedString("abcdef")
          expectInitialWindowUpdates()

          entityDataIn.cancel()
          // the stream is kept for the response: canceling the entity sends nothing by itself
          network.expectNoBytes(100.millis)

          /** Any frame still sent for the first stream would be found here instead of the response. */
          def nextFramesShouldBelongToNextRequest(): Unit = {
            val nextRequest = HttpRequest(uri = "https://example.com/next", protocol = HttpProtocols.`HTTP/2.0`)
            network.sendRequest(3, nextRequest)
            user.expectRequest() shouldBe nextRequest
            user.emitResponse(3, HttpResponse(StatusCodes.NoContent))
            network.expectDecodedResponseHEADERSPairs(streamId = 3, endStream = true) should contain(":status" -> "204")
          }
        }
        "reset the stream and drop the response if a client exceeds the stream-level window after entity stream was canceled"
          .inAssertAllStagesStopped(new WithCanceledEntity {
            // let the oversized frame reach the flow-control check
            override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxFrameSize(1024 * 1024))

            network.sendFrame(DataFrame(TheStreamId, endStream = false, ByteString("0" * 512001)))
            network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)
            network.pollForWindowUpdates(500.millis)

            user.emitResponse(TheStreamId, HttpResponse(entity = "too late"))
            nextFramesShouldBelongToNextRequest()
          })
        "stop a response that is being sent if a client exceeds the stream-level window after entity stream was canceled"
          .inAssertAllStagesStopped(new WithCanceledEntity {
            override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxFrameSize(1024 * 1024))

            val entityDataOut = TestPublisher.probe[ByteString]()
            user.emitResponse(TheStreamId,
              HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
                Source.fromPublisher(entityDataOut))))
            network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = false) should contain(
              ":status" -> "200")

            network.sendFrame(DataFrame(TheStreamId, endStream = false, ByteString("0" * 512001)))
            network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)
            entityDataOut.expectCancellation()
          })
        for (endedBy <- Seq("DATA", "trailing HEADERS"))
          s"send the response without a reset if a client ends its request with $endedBy after entity stream was canceled"
            .inAssertAllStagesStopped(new WithCanceledEntity {
              if (endedBy == "DATA") network.sendDATA(TheStreamId, endStream = true, ByteString("ghijkl"))
              else network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader("grpc-status", "0")))
              network.expectNoBytes(100.millis)

              user.emitResponse(TheStreamId, HttpResponse(StatusCodes.NoContent))
              network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = true) should contain(
                ":status" -> "204")
              nextFramesShouldBelongToNextRequest()
            })
        "drop the response if a client resets the stream after entity stream was canceled"
          .inAssertAllStagesStopped(new WithCanceledEntity {
            network.sendRST_STREAM(TheStreamId, ErrorCode.CANCEL)
            network.expectNoBytes(100.millis)

            user.emitResponse(TheStreamId, HttpResponse(entity = "too late"))
            nextFramesShouldBelongToNextRequest()
          })
        "end the request with NO_ERROR if its entity is not subscribed to in time after the response was sent"
          .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
            // a `def`: it is read while the setup is being constructed
            private def subscriptionTimeout = 200.millis.dilated
            override def settings: ServerSettings =
              super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(minCollectStrictEntityBytes))
            override def modifyServer(
                server: BidiFlow[HttpResponse, ByteString, ByteString, HttpRequest, ServerTerminator]) =
              server.addAttributes(Attributes(ActorAttributes.StreamSubscriptionTimeout(
                subscriptionTimeout, StreamSubscriptionTimeoutTerminationMode.cancel)))

            val request = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload",
              protocol = HttpProtocols.`HTTP/2.0`)
            network.sendRequestHEADERS(1, request, endStream = false)
            network.sendDATA(1, endStream = false, ByteString("abcdef"))
            network.expectWindowUpdate() // connection-level only, the entity is not read

            // the application answers without reading or discarding the request entity
            val entity = user.expectRequest().entity
            user.emitResponse(1, HttpResponse(StatusCodes.NoContent))
            network.expectDecodedResponseHEADERSPairs(streamId = 1, endStream = true) should contain(":status" -> "204")

            // RFC 9113, section 8.1: nobody is going to read the rest of the request
            network.expectRST_STREAM(1, ErrorCode.NO_ERROR)

            // too late: the entity is gone
            entity.dataBytes.runWith(Sink.ignore).failed.futureValue shouldBe a[SubscriptionTimeoutException]
          })
        "keep a request whose entity is being read after the response was sent"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            // a `def`: it is read while the setup is being constructed
            private def subscriptionTimeout = 200.millis.dilated
            override def modifyServer(
                server: BidiFlow[HttpResponse, ByteString, ByteString, HttpRequest, ServerTerminator]) =
              server.addAttributes(Attributes(ActorAttributes.StreamSubscriptionTimeout(
                subscriptionTimeout, StreamSubscriptionTimeoutTerminationMode.cancel)))

            val data1 = ByteString("abcdef")
            network.sendDATA(TheStreamId, endStream = false, data1)
            entityDataIn.expectBytes(data1)
            expectInitialWindowUpdates()

            user.emitResponse(TheStreamId, HttpResponse(StatusCodes.NoContent))
            network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = true) should contain(
              ":status" -> "204")

            // the timeout passes without a reset, and the rest of the request still reaches the application
            network.expectNoBytes(subscriptionTimeout * 2)
            network.sendDATA(TheStreamId, endStream = true, ByteString("ghijkl"))
            entityDataIn.expectBytes(ByteString("ghijkl"))
            entityDataIn.expectComplete()
          })
        "release a request that the client has ended if its unread entity is not subscribed to in time"
          .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
            // a `def`: it is read while the setup is being constructed
            private def subscriptionTimeout = 200.millis.dilated
            override def settings: ServerSettings =
              // a single stream, so that a second request shows whether the first one still counts
              super.settings.mapHttp2Settings(
                _.withMinCollectStrictEntitySize(minCollectStrictEntityBytes).withMaxConcurrentStreams(1))
            override def modifyServer(
                server: BidiFlow[HttpResponse, ByteString, ByteString, HttpRequest, ServerTerminator]) =
              server.addAttributes(Attributes(ActorAttributes.StreamSubscriptionTimeout(
                subscriptionTimeout, StreamSubscriptionTimeoutTerminationMode.cancel)))

            val request = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload",
              protocol = HttpProtocols.`HTTP/2.0`)
            network.sendRequestHEADERS(1, request, endStream = false)
            network.sendDATA(1, endStream = false, ByteString("abcdef"))
            val entity = user.expectRequest().entity
            // the client ends its request, and what it sent stays buffered and unread
            network.sendDATA(1, endStream = true, ByteString("ghijkl"))
            network.expectWindowUpdate() // connection-level only, the entity is not read

            user.emitResponse(1, HttpResponse(StatusCodes.NoContent))
            network.expectDecodedResponseHEADERSPairs(streamId = 1, endStream = true) should contain(":status" -> "204")

            // both sides have ended the stream, so it is closed without a reset (RFC 9113, section 5.1)
            network.expectNoBytes(subscriptionTimeout * 2)
            entity.dataBytes.runWith(Sink.ignore).failed.futureValue shouldBe a[SubscriptionTimeoutException]

            // the stream no longer counts against max-concurrent-streams
            network.sendRequest(3, HttpRequest(protocol = HttpProtocols.`HTTP/2.0`))
            user.expectRequest()
            user.emitResponse(3, HttpResponse(StatusCodes.NoContent))
            network.expectDecodedResponseHEADERSPairs(streamId = 3, endStream = true) should contain(":status" -> "204")
          })
        "end the request with NO_ERROR if its entity is not subscribed to in time after a streamed response was sent"
          .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
            // a `def`: it is read while the setup is being constructed
            private def subscriptionTimeout = 200.millis.dilated
            override def settings: ServerSettings =
              super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(minCollectStrictEntityBytes))
            override def modifyServer(
                server: BidiFlow[HttpResponse, ByteString, ByteString, HttpRequest, ServerTerminator]) =
              server.addAttributes(Attributes(ActorAttributes.StreamSubscriptionTimeout(
                subscriptionTimeout, StreamSubscriptionTimeoutTerminationMode.cancel)))

            val request = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload",
              protocol = HttpProtocols.`HTTP/2.0`)
            network.sendRequestHEADERS(1, request, endStream = false)
            network.sendDATA(1, endStream = false, ByteString("abcdef"))
            network.expectWindowUpdate() // connection-level only, the entity is not read
            user.expectRequest()

            val entityDataOut = TestPublisher.probe[ByteString]()
            user.emitResponse(1,
              HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
                Source.fromPublisher(entityDataOut))))
            network.expectDecodedResponseHEADERSPairs(streamId = 1, endStream = false) should contain(
              ":status" -> "200")
            // the timeout only starts once the response has ended
            network.expectNoBytes(subscriptionTimeout * 2)
            entityDataOut.sendNext(ByteString("abc"))
            network.expectDATA(1, endStream = false, ByteString("abc"))
            entityDataOut.sendComplete()
            network.expectDATA(1, endStream = true, ByteString.empty)

            network.expectRST_STREAM(1, ErrorCode.NO_ERROR)
          })
        "keep an unread request entity open after the response if the subscription timeout mode is noop"
          .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
            // a `def`: it is read while the setup is being constructed
            private def subscriptionTimeout = 200.millis.dilated
            override def settings: ServerSettings =
              super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(minCollectStrictEntityBytes))
            override def modifyServer(
                server: BidiFlow[HttpResponse, ByteString, ByteString, HttpRequest, ServerTerminator]) =
              server.addAttributes(Attributes(ActorAttributes.StreamSubscriptionTimeout(
                subscriptionTimeout, StreamSubscriptionTimeoutTerminationMode.noop)))

            val request = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload",
              protocol = HttpProtocols.`HTTP/2.0`)
            network.sendRequestHEADERS(1, request, endStream = false)
            network.sendDATA(1, endStream = false, ByteString("abcdef"))
            network.expectWindowUpdate() // connection-level only, the entity is not read

            val entity = user.expectRequest().entity
            user.emitResponse(1, HttpResponse(StatusCodes.NoContent))
            network.expectDecodedResponseHEADERSPairs(streamId = 1, endStream = true) should contain(":status" -> "204")

            // no reset, and the entity can still be read late
            network.expectNoBytes(subscriptionTimeout * 2)
            val entityDataIn = ByteStringSinkProbe()
            entity.dataBytes.runWith(entityDataIn.sink)
            entityDataIn.expectBytes(ByteString("abcdef"))
            network.sendDATA(1, endStream = true, ByteString("ghijkl"))
            entityDataIn.expectBytes(ByteString("ghijkl"))
            entityDataIn.expectComplete()
          })
        "send RST_STREAM with NO_ERROR if entity stream is canceled after the complete response was sent"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            val data1 = ByteString("abcdef")
            network.sendDATA(TheStreamId, endStream = false, data1)
            entityDataIn.expectBytes(data1)

            expectInitialWindowUpdates()

            user.emitResponse(TheStreamId, HttpResponse(StatusCodes.NoContent))
            network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = true) should contain(
              ":status" -> "204")

            // RFC 9113, section 8.1: the request is not needed any more, but the response stands
            entityDataIn.cancel()
            network.expectRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)
          })
        "send RST_STREAM with NO_ERROR if entity stream is canceled after a response with content was sent"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            val data1 = ByteString("abcdef")
            network.sendDATA(TheStreamId, endStream = false, data1)
            entityDataIn.expectBytes(data1)

            expectInitialWindowUpdates()

            user.emitResponse(TheStreamId, HttpResponse(entity = "done"))
            network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = false) should contain(
              ":status" -> "200")
            network.expectDATA(TheStreamId, endStream = true, ByteString("done"))

            entityDataIn.cancel()
            network.expectRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)
          })
        "not send RST_STREAM if entity stream is canceled after both the request and the response have ended"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            val data1 = ByteString("abcdef")
            network.sendDATA(TheStreamId, endStream = false, data1)
            entityDataIn.expectBytes(data1)
            expectInitialWindowUpdates()

            // The request ends on the wire while data is still unread in the buffer: nothing reads the entity any
            // more, and these are more frames than the stages between the buffer and the entity's subscriber take
            // without demand.
            (1 to 200).foreach(_ => network.sendDATA(TheStreamId, endStream = false, ByteString("x")))
            network.sendDATA(TheStreamId, endStream = true, ByteString("y"))
            // Ensure the server demux has processed DATA(endStream = true) before emitting the response and cancelling.
            val pingData = ByteString("12345678")
            network.sendFrame(PingFrame(ack = false, pingData))
            network.expectFrame(FrameType.PING, Flags.ACK, 0, pingData)

            user.emitResponse(TheStreamId, HttpResponse(StatusCodes.NoContent))
            network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = true) should contain(
              ":status" -> "204")

            // RFC 9113, section 5.1: the stream is closed in both directions, nothing but PRIORITY may be sent on it
            // The cancellation reaches the connection asynchronously, so a PING sent now could be answered before
            // it: wait for what the cancellation would send instead.
            entityDataIn.cancel()
            network.expectNoBytes(100.millis)
          })
        "fail only the entity stream if a WINDOW_UPDATE overflow resets the stream while the response is being sent"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
            entityDataIn.expectUtf8EncodedString("abcdef")
            expectInitialWindowUpdates()

            val entityDataOut = TestPublisher.probe[ByteString]()
            user.emitResponse(TheStreamId,
              HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
                Source.fromPublisher(entityDataOut))))
            network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = false) should contain(
              ":status" -> "200")

            network.sendFrame(WindowUpdateFrame(TheStreamId, Int.MaxValue))
            network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)
            entityDataOut.expectCancellation()

            // the application still reads the request
            entityDataIn.request(1)
            val failure = entityDataIn.expectError().asInstanceOf[LocallyResetStreamException]
            failure.streamId shouldBe TheStreamId
            failure.numericErrorCode shouldBe ErrorCode.FLOW_CONTROL_ERROR.id

            // the connection carries on
            val nextRequest = HttpRequest(uri = "https://example.com/next", protocol = HttpProtocols.`HTTP/2.0`)
            network.sendRequest(3, nextRequest)
            user.expectRequest() shouldBe nextRequest
            user.emitResponse(3, HttpResponse(StatusCodes.NoContent))
            network.expectDecodedResponseHEADERSPairs(streamId = 3, endStream = true) should contain(":status" -> "204")
          })
        "fail the entity stream if that happens after the request has been received completely but not been read"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
            network.sendDATA(TheStreamId, endStream = true, ByteString("ghi"))
            val requestEntity = user.expectRequest().entity
            // the stream-level window is only raised once data has been read
            network.expectWindowUpdate()

            val entityDataOut = TestPublisher.probe[ByteString]()
            user.emitResponse(TheStreamId,
              HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
                Source.fromPublisher(entityDataOut))))
            network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = false) should contain(
              ":status" -> "200")

            network.sendFrame(WindowUpdateFrame(TheStreamId, Int.MaxValue))
            network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)
            entityDataOut.expectCancellation()

            // the application only starts reading the request now
            ByteStringSinkProbe(requestEntity.dataBytes).expectError() shouldBe a[LocallyResetStreamException]
          })
        "give back the connection-level credit of unread request data if that happens"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            // The data sent below takes up more than half of this buffer, so the server only grants connection-level
            // credit again once that data has stopped counting as buffered.
            override def settings: ServerSettings =
              super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(100000))

            // the entity is not read, so the data stays buffered
            (1 to 4).foreach(_ => network.sendDATA(TheStreamId, endStream = false, ByteString("0" * 15000)))
            user.expectRequest()

            val entityDataOut = TestPublisher.probe[ByteString]()
            user.emitResponse(TheStreamId,
              HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
                Source.fromPublisher(entityDataOut))))
            network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = false) should contain(
              ":status" -> "200")

            network.sendFrame(WindowUpdateFrame(TheStreamId, Int.MaxValue))
            network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)
            entityDataOut.expectCancellation()

            network.expectWindowUpdate()
            network.remainingWindowForIncomingDataOnConnection shouldEqual 100000
          })
        "send out WINDOW_UPDATE frames when request data is read so that the stream doesn't stall".inAssertAllStagesStopped(
          new WaitingForRequestData {
            (1 to 10).foreach { _ =>
              val bytesSent = network.sendWindowFullOfData(TheStreamId)
              bytesSent should be > 0
              entityDataIn.expectBytes(bytesSent)
              network.pollForWindowUpdates(10.millis)
              network.remainingWindowForIncomingData(TheStreamId) should be > 0
            }
          })
        "backpressure until request entity stream is read (don't send out unlimited WINDOW_UPDATE before)".inAssertAllStagesStopped(
          new WaitingForRequestData {
            var totallySentBytes = 0
            // send data until we don't receive any window updates from the implementation any more
            eventually(Timeout(1.second.dilated)) {
              totallySentBytes += network.sendWindowFullOfData(TheStreamId)
              // the implementation may choose to send a few window update until internal buffers are filled
              network.pollForWindowUpdates(10.millis)
              network.remainingWindowForIncomingData(TheStreamId) shouldBe 0
            }

            // now drain entity source
            entityDataIn.expectBytes(totallySentBytes)

            eventually(Timeout(1.second.dilated)) {
              network.pollForWindowUpdates(10.millis)
              network.remainingWindowForIncomingData(TheStreamId) should be > 0
            }
          })
        "send data frames to entity stream and ignore trailing headers".inAssertAllStagesStopped(
          new WaitingForRequestData {
            val data1 = ByteString("abcdef")
            network.sendDATA(TheStreamId, endStream = false, data1)
            entityDataIn.expectBytes(data1)

            network.sendHEADERS(TheStreamId, endStream = true, Seq(headers.`Cache-Control`(CacheDirectives.`no-cache`)))
            entityDataIn.expectComplete()
          })

        "fail if more data is received than connection window allows".inAssertAllStagesStopped(
          new WaitingForRequestData {
            network.sendFrame(DataFrame(TheStreamId, endStream = false, ByteString("0" * 100000)))
            val (_, errorCode) = network.expectGOAWAY()
            errorCode shouldEqual ErrorCode.FLOW_CONTROL_ERROR
            network.expectComplete()
          })
        "fail if more data is received than stream-level window allows".inAssertAllStagesStopped(
          new WaitingForRequestData {
            // the single frame below is deliberately bigger than the stream-level buffer, and so also bigger than the
            // default max-frame-size; raise that limit so the frame reaches the flow-control check this test is about
            override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxFrameSize(1024 * 1024))

            // trigger a connection-level WINDOW_UPDATE
            network.sendDATA(TheStreamId, endStream = false, ByteString("0000"))
            entityDataIn.expectUtf8EncodedString("0000")
            expectInitialWindowUpdates()

            network.sendFrame(DataFrame(TheStreamId, endStream = false, ByteString("0" * 512001))) // more than default `incoming-stream-level-buffer-size = 512kB`
            network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)
          })
        "reset the stream if WINDOW_UPDATE frames received before the response overflow its flow-control window"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            // without collecting, the request has been dispatched with a streamed entity
            if (minCollectStrictEntityBytes == 0) entityDataIn.ensureSubscription()

            // Sent as raw frames, since the test side's window tracking would reject them. The first increment takes
            // the window to its maximum of 2^31-1, which is allowed.
            network.sendFrame(WindowUpdateFrame(TheStreamId, Int.MaxValue - Http2Protocol.InitialWindowSize))
            network.expectNoBytes(100.millis)
            // RFC 9113, section 6.9.1: an increment that takes the window above 2^31-1 is a stream error of type
            // FLOW_CONTROL_ERROR. The sum of the two increments does not fit into an Int.
            network.sendFrame(WindowUpdateFrame(TheStreamId, Int.MaxValue - Http2Protocol.InitialWindowSize))
            network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)
            if (minCollectStrictEntityBytes == 0) entityDataIn.expectError() shouldBe a[LocallyResetStreamException]

            // the reset closed the stream, the connection carries on
            val nextRequest = HttpRequest(uri = "https://example.com/next", protocol = HttpProtocols.`HTTP/2.0`)
            network.sendRequest(3, nextRequest)
            user.expectRequest() shouldBe nextRequest
            user.emitResponse(3, HttpResponse(StatusCodes.NoContent))
            network.expectDecodedResponseHEADERSPairs(streamId = 3, endStream = true) should contain(":status" -> "204")
          })
        "give back the connection-level credit of request data dropped when early WINDOW_UPDATE frames overflow"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            // The data sent below takes up more than half of this connection-level buffer, so the server only grants
            // connection-level credit again once that data has stopped counting as buffered. With one concurrent
            // stream, `min-collect-strict-entity-size` may be larger than that data, which keeps it collected.
            override def settings: ServerSettings =
              super.settings.mapHttp2Settings(
                _.withIncomingConnectionLevelBufferSize(100000).withMaxConcurrentStreams(1)
                  .withMinCollectStrictEntitySize(if (minCollectStrictEntityBytes == 0) 0 else 80000))

            // without collecting, the request is dispatched, but its entity is not read: the data stays buffered
            if (minCollectStrictEntityBytes == 0) user.expectRequest()
            (1 to 4).foreach(_ => network.sendDATA(TheStreamId, endStream = false, ByteString("0" * 15000)))

            // one increment that is too much on top of the initial window; the RST_STREAM is the next frame
            network.sendFrame(WindowUpdateFrame(TheStreamId, Int.MaxValue))
            network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)

            // the dropped data does not stay reserved, so the peer gets its whole connection window back
            network.expectWindowUpdate()
            network.remainingWindowForIncomingDataOnConnection shouldEqual 100000
          })
        "not send a response on a stream that was reset for exceeding its stream-level window"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxFrameSize(1024 * 1024))

            network.sendDATA(TheStreamId, endStream = false, ByteString("0000"))
            entityDataIn.expectUtf8EncodedString("0000")
            expectInitialWindowUpdates()

            network.sendFrame(DataFrame(TheStreamId, endStream = false, ByteString("0" * 512001)))
            network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)
            entityDataIn.expectError()
            network.pollForWindowUpdates(500.millis)

            // RFC 9113, section 5.1: the reset closed the stream, so the response the application comes up with
            // afterwards is dropped. The next frames on the connection belong to the next request.
            user.emitResponse(TheStreamId, HttpResponse(entity = "too late"))

            val nextRequest = HttpRequest(uri = "https://example.com/next", protocol = HttpProtocols.`HTTP/2.0`)
            network.sendRequest(3, nextRequest)
            user.expectRequest() shouldBe nextRequest
            user.emitResponse(3, HttpResponse(StatusCodes.NoContent))
            network.expectDecodedResponseHEADERSPairs(streamId = 3, endStream = true) should contain(":status" -> "204")
          })
        "stop a response that is being sent when its stream is reset for exceeding its stream-level window"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxFrameSize(1024 * 1024))

            network.sendDATA(TheStreamId, endStream = false, ByteString("0000"))
            entityDataIn.expectUtf8EncodedString("0000")
            expectInitialWindowUpdates()

            val entityDataOut = TestPublisher.probe[ByteString]()
            user.emitResponse(TheStreamId,
              HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
                Source.fromPublisher(entityDataOut))))
            network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = false) should contain(
              ":status" -> "200")

            network.sendFrame(DataFrame(TheStreamId, endStream = false, ByteString("0" * 512001)))
            network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)
            entityDataIn.expectError()
            // the stream is closed, so nobody is left to send the rest of the response to
            entityDataOut.expectCancellation()
          })
        // The connection-level window is only replenished while `outstanding + buffered` stays below half of the
        // buffer size, so a buffer of a bit more than twice the discarded frame makes the release observable: the
        // WINDOW_UPDATE below can only arrive when the frame the server dropped stopped counting as buffered.
        // These have to live outside of the setup below because `settings` is read while it is being constructed.
        val OversizedFrameSize = 512001 // more than default `incoming-stream-level-buffer-size = 512kB`
        val ConnectionBufferSize = 700000
        "release connection-level flow control accounting when a stream-level window is exceeded"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            // the oversized frame also exceeds the default max-frame-size; raise that limit so it reaches flow control
            override def settings: ServerSettings =
              super.settings.mapHttp2Settings(
                _.withIncomingConnectionLevelBufferSize(ConnectionBufferSize).withMaxFrameSize(1024 * 1024))

            // get the request dispatched and both windows replenished to their configured sizes
            network.sendDATA(TheStreamId, endStream = false, ByteString("0000"))
            entityDataIn.expectUtf8EncodedString("0000")
            expectInitialWindowUpdates()

            // a peer ignoring the stream-level window: the stream is reset but the connection keeps running
            network.sendFrame(DataFrame(TheStreamId, endStream = false, ByteString("0" * OversizedFrameSize)))
            network.updateWindowForIncomingDataOnConnection(_ - OversizedFrameSize) // sendFrame bypasses the tracking
            network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)

            // the dropped data does not stay reserved, so the peer gets its whole connection window back
            network.expectWindowUpdate()
            network.remainingWindowForIncomingDataOnConnection shouldEqual ConnectionBufferSize
          })
        "fail stream if request entity is not fully pulled when connection dies".inAssertAllStagesStopped(
          new WaitingForRequestData {
            network.sendDATA(TheStreamId, endStream = false, ByteString("0000"))
            entityDataIn.expectUtf8EncodedString("0000")
            expectInitialWindowUpdates()

            val bigData = ByteString("1" * 100000) // more than configured request-entity-chunk-size, so that something is left in buffer
            network.sendDATA(TheStreamId, endStream = false, bigData)
            network.sendDATA(TheStreamId, endStream = true, ByteString.empty)

            // DATA is left in IncomingStreamBuffer because we never pulled
            network.toNet.cancel()
            network.fromNet.sendError(new RuntimeException("connection crashed"))

            // we have received all data for the stream, but the substream cannot push it any more because the owning stage is gone
            entityDataIn.expectError().getMessage shouldBe
            "The HTTP/2 connection was shut down while the request was still ongoing"
          })
        "fail if DATA frame arrives after incoming stream has already been closed (before response was sent)".inAssertAllStagesStopped(
          new WaitingForRequestData {
            network.sendDATA(TheStreamId, endStream = false, ByteString("0000"))
            entityDataIn.expectUtf8EncodedString("0000")
            expectInitialWindowUpdates()

            val bigData = ByteString("1" * 100000) // more than configured request-entity-chunk-size, so that something is left in buffer
            network.sendDATA(TheStreamId, endStream = false, bigData)
            network.sendDATA(TheStreamId, endStream = true, ByteString.empty) // close stream

            // now send more DATA: checks that we have moved into a state where DATA is not expected any more
            network.sendDATA(TheStreamId, endStream = false, ByteString("more data"))
            val (_, errorCode) = network.expectGOAWAY()
            errorCode shouldEqual ErrorCode.PROTOCOL_ERROR
            network.expectComplete()

            // we have received all data for the stream, but the substream cannot push it any more because the owning stage is gone
            entityDataIn.expectError().getMessage shouldBe
            "The HTTP/2 connection was shut down while the request was still ongoing"
          })
        // RFC 9113 section 8.1.1: a request whose DATA does not add up to its content-length is malformed
        abstract class WaitingForRequestDataWithContentLength extends WaitingForRequestData {
          override lazy val request = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload",
            entity = HttpEntity(ContentTypes.`application/octet-stream`, 6, Source.single(ByteString("abcdef"))),
            protocol = HttpProtocols.`HTTP/2.0`)
        }
        "fail entity stream and reset the stream if more DATA arrives than the content-length announces"
          .inAssertAllStagesStopped(new WaitingForRequestDataWithContentLength {
            network.sendDATA(TheStreamId, endStream = false, ByteString("abc"))
            entityDataIn.expectBytes(ByteString("abc"))
            expectInitialWindowUpdates()

            network.sendDATA(TheStreamId, endStream = false, ByteString("defg"))
            network.expectRST_STREAM(TheStreamId, ErrorCode.PROTOCOL_ERROR)
            entityDataIn.expectError().getMessage should include("does not match its content-length")
          })
        "fail entity stream and reset the stream if it ends before the content-length is reached"
          .inAssertAllStagesStopped(new WaitingForRequestDataWithContentLength {
            network.sendDATA(TheStreamId, endStream = false, ByteString("abc"))
            entityDataIn.expectBytes(ByteString("abc"))
            expectInitialWindowUpdates()

            network.sendDATA(TheStreamId, endStream = true, ByteString("de"))
            network.expectRST_STREAM(TheStreamId, ErrorCode.PROTOCOL_ERROR)
            entityDataIn.expectError().getMessage should include("does not match its content-length")
          })
        // `max-content-length` is attached to a request entity with a declared content-length, as it is for HTTP/1.1
        abstract class WaitingForRequestDataWithSizeLimit(declaredLength: Option[Long]) extends WaitingForRequestData {
          override def settings: ServerSettings = super.settings.mapParserSettings(_.withMaxContentLength(4))
          override lazy val request = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload",
            entity = declaredLength match {
              case Some(length) => HttpEntity(ContentTypes.`application/octet-stream`, length, Source.empty)
              case None         => HttpEntity.Empty
            },
            protocol = HttpProtocols.`HTTP/2.0`)
        }
        "fail the entity stream of a request whose declared content-length exceeds max-content-length"
          .inAssertAllStagesStopped(new WaitingForRequestDataWithSizeLimit(Some(6L)) {
            network.sendDATA(TheStreamId, endStream = true, ByteString("abcdef"))
            entityDataIn.expectError() match {
              case EntityStreamSizeException(limit, _) => limit shouldBe 4
              case other                               => fail(s"Expected an EntityStreamSizeException but got $other")
            }
            network.expectWindowUpdate() // the first DATA on the connection tops up the connection-level window

            user.emitResponse(TheStreamId, HttpResponse(StatusCodes.ContentTooLarge))
            network.expectDecodedResponseHEADERSPairs(TheStreamId, endStream = true) should contain(":status" -> "413")
          })
        // The realistic upload: the entity fails while the peer is still sending the request. The stream must stay
        // usable for the response, which is what tells the peer that the request was too large.
        abstract class OpenRequestOverSizeLimit(declaredLength: Long = 6L)
            extends WaitingForRequestDataWithSizeLimit(Some(declaredLength)) {
          network.sendDATA(TheStreamId, endStream = false, ByteString("abc"))
          // the declared length is checked against the limit before any of the data is passed on
          entityDataIn.expectError() shouldBe EntityStreamSizeException(4, Some(declaredLength))
          // the buffered data was released, so its connection-level credit comes back (and the first DATA on the
          // connection tops up the connection-level window)
          network.expectWindowUpdate()

          def expectPingAck(): Unit = {
            val pingData = ByteString("12345678")
            network.sendFrame(PingFrame(ack = false, pingData))
            network.expectFrame(FrameType.PING, Flags.ACK, 0, pingData)
          }
        }
        "send the response to an open request whose declared content-length exceeds max-content-length, then reset the stream with NO_ERROR"
          .inAssertAllStagesStopped(new OpenRequestOverSizeLimit {
            user.emitResponse(TheStreamId, HttpResponse(StatusCodes.ContentTooLarge))
            network.expectDecodedResponseHEADERSPairs(TheStreamId, endStream = true) should contain(":status" -> "413")
            network.expectRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)

            // DATA the peer sent before it saw the RST_STREAM does not fail the connection
            network.sendDATA(TheStreamId, endStream = true, ByteString("def"))
            expectPingAck()
          })
        "send a response with content to an open request whose declared content-length exceeds max-content-length, then reset the stream with NO_ERROR"
          .inAssertAllStagesStopped(new OpenRequestOverSizeLimit {
            user.emitResponse(TheStreamId, HttpResponse(StatusCodes.ContentTooLarge, entity = "too large"))
            network.expectDecodedResponseHEADERSPairs(TheStreamId, endStream = false) should contain(":status" -> "413")
            network.expectDATA(TheStreamId, endStream = true, ByteString("too large"))
            network.expectRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)
          })
        "drop the rest of a request over max-content-length and not reset the stream if the peer ends the request before the response"
          .inAssertAllStagesStopped(new OpenRequestOverSizeLimit {
            network.sendDATA(TheStreamId, endStream = true, ByteString("def"))
            user.emitResponse(TheStreamId, HttpResponse(StatusCodes.ContentTooLarge))
            network.expectDecodedResponseHEADERSPairs(TheStreamId, endStream = true) should contain(":status" -> "413")
            // a PING is answered ahead of other frames, so its ACK directly after the response shows that no
            // RST_STREAM was sent for the stream
            expectPingAck()
          })
        "send the response to an open request that goes over a limit set by the application while its data is read, then reset the stream with NO_ERROR"
          .inAssertAllStagesStopped(new WaitingForRequestDataWithSizeLimit(Some(6L)) {
            network.sendDATA(TheStreamId, endStream = false, ByteString("abc"))

            // `entityDataIn` would read the entity with the configured limit, so it is not used here
            val limited = ByteStringSinkProbe()
            user.expectRequest().entity.withSizeLimit(5).dataBytes.runWith(limited.sink)
            limited.expectBytes(ByteString("abc"))
            expectInitialWindowUpdates()

            // the limit is crossed by a frame that does not end the request
            network.sendDATA(TheStreamId, endStream = false, ByteString("def"))
            limited.expectError() shouldBe EntityStreamSizeException(5, None)

            user.emitResponse(TheStreamId, HttpResponse(StatusCodes.ContentTooLarge))
            network.expectDecodedResponseHEADERSPairs(TheStreamId, endStream = true) should contain(":status" -> "413")
            network.expectRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)
          })
        "reset an open request over max-content-length with FLOW_CONTROL_ERROR if the peer overruns the stream window"
          // declares more than the stream window, so that the window is overrun before the content-length is
          .inAssertAllStagesStopped(new OpenRequestOverSizeLimit(declaredLength = 1000000L) {
            // dropped data of an abandoned entity does not replenish the stream-level window
            network.sendWindowFullOfData(TheStreamId)
            // sent as a raw frame: the test's window tracking does not let it overrun the window
            network.sendFrame(DataFrame(TheStreamId, endStream = false, ByteString("x")))
            network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)

            // the stream is closed in both directions (RFC 9113, section 5.1): the response is not sent on it
            user.emitResponse(TheStreamId, HttpResponse(StatusCodes.ContentTooLarge))
            // and DATA the peer sent before it saw the RST_STREAM does not fail the connection
            network.sendFrame(DataFrame(TheStreamId, endStream = true, ByteString("def")))
            network.pollForWindowUpdates(100.millis)
            expectPingAck()
          })
        "let the application lift the limit of a request entity with a declared content-length"
          .inAssertAllStagesStopped(new WaitingForRequestDataWithSizeLimit(Some(6L)) {
            network.sendDATA(TheStreamId, endStream = true, ByteString("abcdef"))

            // `entityDataIn` would read the entity with the configured limit, so it is not used here
            val unlimited = ByteStringSinkProbe()
            user.expectRequest().entity.withoutSizeLimit.dataBytes.runWith(unlimited.sink)
            unlimited.expectBytes(ByteString("abcdef"))
            unlimited.expectComplete()
          })
        "pass on a request entity whose declared content-length is within max-content-length"
          .inAssertAllStagesStopped(new WaitingForRequestDataWithSizeLimit(Some(4L)) {
            network.sendDATA(TheStreamId, endStream = true, ByteString("abcd"))
            entityDataIn.expectBytes(ByteString("abcd"))
            entityDataIn.expectComplete()
          })
        "let the application raise the limit of a request entity with a declared content-length"
          .inAssertAllStagesStopped(new WaitingForRequestDataWithSizeLimit(Some(6L)) {
            network.sendDATA(TheStreamId, endStream = true, ByteString("abcdef"))

            // `entityDataIn` would read the entity with the configured limit, so it is not used here
            val raised = ByteStringSinkProbe()
            user.expectRequest().entity.withSizeLimit(6).dataBytes.runWith(raised.sink)
            raised.expectBytes(ByteString("abcdef"))
            raised.expectComplete()
          })
        "not apply max-content-length to a request entity without a declared content-length"
          .inAssertAllStagesStopped(new WaitingForRequestDataWithSizeLimit(None) {
            network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
            entityDataIn.expectBytes(ByteString("abcdef"))
            network.sendDATA(TheStreamId, endStream = true, ByteString("ghijkl"))
            entityDataIn.expectBytes(ByteString("ghijkl"))
            entityDataIn.expectComplete()
          })
        "reset the stream if it ends before a content-length of Long.MaxValue is reached"
          .inAssertAllStagesStopped(new WaitingForRequestData {
            // the declared length is far over the default max-content-length, which would fail the entity at once
            override def settings: ServerSettings =
              super.settings.mapParserSettings(_.withMaxContentLength(Long.MaxValue))
            override lazy val request = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload",
              entity = HttpEntity(ContentTypes.`application/octet-stream`, Long.MaxValue, Source.empty),
              protocol = HttpProtocols.`HTTP/2.0`)

            network.sendDATA(TheStreamId, endStream = false, ByteString("abc"))
            entityDataIn.expectBytes(ByteString("abc"))
            expectInitialWindowUpdates()

            network.sendDATA(TheStreamId, endStream = true, ByteString("de"))
            network.expectRST_STREAM(TheStreamId, ErrorCode.PROTOCOL_ERROR)
            entityDataIn.expectError().getMessage should include("does not match its content-length")
          })
        "reset a stream whose HEADERS end it although its content-length announces content".inAssertAllStagesStopped(
          new TestSetup with RequestResponseProbes {
            override def settings: ServerSettings =
              super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(minCollectStrictEntityBytes))
            network.sendRequestHEADERS(1,
              HttpRequest(HttpMethods.POST, entity = HttpEntity("abcdef"), protocol = HttpProtocols.`HTTP/2.0`),
              endStream = true)
            network.expectRST_STREAM(1, ErrorCode.PROTOCOL_ERROR)
            user.requestIn.ensureSubscription()
            user.requestIn.expectNoMessage(100.millis)

            // only that stream is affected, the connection carries on
            network.sendRequest(3, HttpRequest(protocol = HttpProtocols.`HTTP/2.0`))
            user.expectRequest().method shouldEqual HttpMethods.GET
          })

        "collect Strict entity for single DATA frame".inAssertAllStagesStopped(new TestSetup
          with RequestResponseProbes {
          override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(1))
          network.sendRequestHEADERS(1, HttpRequest(HttpMethods.POST, entity = HttpEntity("abcde")), endStream = false)
          user.requestIn.ensureSubscription()
          user.requestIn.expectNoMessage(100.millis) // don't expect request yet
          network.sendDATA(1, endStream = true, ByteString("abcde")) // send final frame
          val receivedRequest = user.expectRequest()

          receivedRequest.entity shouldBe Symbol("strict")
          receivedRequest.entity.asInstanceOf[HttpEntity.Strict].data.utf8String shouldBe "abcde"
        })
        "collect Strict entity for multiple DATA frames if min-collect-strict-entity-size is set accordingly".inAssertAllStagesStopped(
          new TestSetup with RequestResponseProbes {
            override def settings: ServerSettings =
              super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(10))
            network.sendRequestHEADERS(1, HttpRequest(HttpMethods.POST, entity = HttpEntity("abcdefghij")),
              endStream = false)
            user.requestIn.ensureSubscription()
            user.requestIn.expectNoMessage(100.millis) // don't expect request yet
            network.sendDATA(1, endStream = false, ByteString("abcde")) // send final frame
            user.requestIn.expectNoMessage(100.millis) // don't expect request yet
            network.sendDATA(1, endStream = true, ByteString("fghij")) // send fi
            val receivedRequest = user.expectRequest()

            receivedRequest.entity shouldBe Symbol("strict")
            receivedRequest.entity.asInstanceOf[HttpEntity.Strict].data.utf8String shouldBe "abcdefghij"
          })
        "create streamed entity for multiple DATA frames if min-collect-strict-entity-size is too low".inAssertAllStagesStopped(
          new TestSetup with RequestResponseProbes {
            override def settings: ServerSettings =
              super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(10))
            network.sendRequestHEADERS(1, HttpRequest(HttpMethods.POST, entity = HttpEntity("abcdefghijklmnop")),
              endStream = false)
            user.requestIn.ensureSubscription()
            user.requestIn.expectNoMessage(100.millis) // don't expect request yet
            network.sendDATA(1, endStream = false, ByteString("abcde")) // send final frame
            user.requestIn.expectNoMessage(100.millis) // don't expect request yet
            network.sendDATA(1, endStream = false, ByteString("fghij")) // send fi
            val receivedRequest = user.expectRequest()

            receivedRequest.entity shouldNot be(Symbol("strict"))
            val entityDataIn = ByteStringSinkProbe()
            receivedRequest.entity.dataBytes.runWith(entityDataIn.sink)
            entityDataIn.ensureSubscription()
            entityDataIn.expectUtf8EncodedString("abcdefghij")

            network.sendDATA(1, endStream = false, ByteString("klmnop")) // send fi
            entityDataIn.expectUtf8EncodedString("klmnop")
            network.sendDATA(1, endStream = true, ByteString.empty) // send fi
            entityDataIn.expectComplete()
          })
        def sendOutConnectionLevelWindowUpdate(singleDataFrame: Boolean) =
          s"eventually send out WINDOW_UPDATE for dispatched data (singleDataFrame = $singleDataFrame)".inAssertAllStagesStopped(
            new WaitingForRequestData {
              override def settings: ServerSettings =
                super.settings.mapHttp2Settings(
                  _.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize)) // set to initial size

              val data = ByteString("x" * Http2Protocol.InitialWindowSize) // exactly fills window
              network.sendDATA(TheStreamId, endStream = singleDataFrame, data)
              if (!singleDataFrame) network.sendDATA(TheStreamId, endStream = true, ByteString.empty)

              entityDataIn.expectBytes(data)
              network.remainingWindowForIncomingDataOnConnection shouldEqual 0
              network.expectWindowUpdate()
              network.remainingWindowForIncomingDataOnConnection shouldEqual Http2Protocol.InitialWindowSize
            })
        sendOutConnectionLevelWindowUpdate(singleDataFrame = true) // to examine strict entity handling when minCollectStrictEntityBytes != 0
        sendOutConnectionLevelWindowUpdate(singleDataFrame = false) // to examine what happens when entity is collected but then converted to stream

        /* These cases are different when minCollectStrictEntityBytes = 1 because either a strict or a streamed request entity are then created  */
        def handleEarlyWindowUpdateCorrectly(endStreamSeen: Boolean) =
          s"handle WINDOW_UPDATE correctly when received before started sending out response and while receiving request data (seen endStream = $endStreamSeen)".inAssertAllStagesStopped(
            new WaitingForRequestData {
              val bytesToSend = 70000 // > Http2Protocol.InitialWindowSize
              val missingWindow = bytesToSend - Http2Protocol.InitialWindowSize
              require(missingWindow >= 0)
              // add missing window space immediately to both connection- and stream-level window
              network.sendWINDOW_UPDATE(0, missingWindow)
              network.sendWINDOW_UPDATE(TheStreamId, missingWindow)

              // this will create a streaming entity even when `minCollectStrictEntityBytes = 1` because endStream = false
              val data1 = ByteString("abcdef")
              network.sendDATA(TheStreamId, endStream = endStreamSeen, data1)
              entityDataIn.expectBytes(data1)
              if (endStreamSeen) entityDataIn.expectComplete()
              network.expectWindowUpdate()
              if (!endStreamSeen) network.expectWindowUpdate() // stream-level, not sent for a stream that has ended

              val entityDataOut = TestPublisher.probe[ByteString]()

              val response = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
                Source.fromPublisher(entityDataOut)))
              user.emitResponse(TheStreamId, response)
              network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false) shouldBe response.withEntity(
                HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))
              entityDataOut.sendNext(bytes(bytesToSend, 0x23))

              network.expectDATA(TheStreamId, false, bytesToSend)

              entityDataOut.sendComplete()
              network.expectDATA(TheStreamId, true, 0)
            })

        handleEarlyWindowUpdateCorrectly(endStreamSeen = false)
        handleEarlyWindowUpdateCorrectly(endStreamSeen = true)
      }
    }

    requestTests(minCollectStrictEntityBytes = 0)
    requestTests(minCollectStrictEntityBytes = 1)

    "support streaming for sending response entity data" should {
      abstract class WaitingForResponseSetup extends TestSetup with RequestResponseProbes {
        val TheStreamId = 1
        val theRequest = HttpRequest(protocol = HttpProtocols.`HTTP/2.0`)
        network.sendRequest(TheStreamId, theRequest)
        user.expectRequest() shouldBe theRequest
      }
      abstract class WaitingForResponseDataSetup extends WaitingForResponseSetup {
        val entityDataOut = TestPublisher.probe[ByteString]()

        val response = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
          Source.fromPublisher(entityDataOut)))
        user.emitResponse(TheStreamId, response)
        network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false) shouldBe response.withEntity(
          HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))
      }

      "encode Content-Length and Content-Type headers".inAssertAllStagesStopped(new WaitingForResponseSetup {
        val response = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, ByteString("abcde")))
        user.emitResponse(TheStreamId, response)
        val pairs = network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = false).toMap
        pairs should contain(":status" -> "200")
        pairs should contain("content-length" -> "5")
        pairs should contain("content-type" -> "application/octet-stream")
      })

      "send entity data as data frames".inAssertAllStagesStopped(new WaitingForResponseDataSetup {
        val data1 = ByteString("abcd")
        entityDataOut.sendNext(data1)
        network.expectDATA(TheStreamId, endStream = false, data1)

        val data2 = ByteString("efghij")
        entityDataOut.sendNext(data2)
        network.expectDATA(TheStreamId, endStream = false, data2)

        entityDataOut.sendComplete()
        network.expectDATA(TheStreamId, endStream = true, ByteString.empty)
      })
      "keep sending entity data when WINDOW_UPDATE is received intermediately".inAssertAllStagesStopped(
        new WaitingForResponseDataSetup {
          val data1 = ByteString("abcd")
          entityDataOut.sendNext(data1)

          network.sendWINDOW_UPDATE(TheStreamId, 100)

          val data2 = ByteString("efghij")
          entityDataOut.sendNext(data2)

          val (false, data) = network.expectDATAFrame(TheStreamId)
          data shouldEqual data1 ++ data2

          // now don't fail if there's demand on the line
          network.plainDataProbe.request(1)
          network.expectNoBytes(100.millis)

          entityDataOut.sendComplete()
          network.expectDATA(TheStreamId, endStream = true, ByteString.empty)
        })
      "keep sending entity data when data is chunked into small bits".inAssertAllStagesStopped(
        new WaitingForResponseDataSetup {
          val data1 = ByteString("a")
          val numChunks = 10000 // on my machine it crashed at ~1700
          (1 to numChunks).foreach(_ => entityDataOut.sendNext(data1))

          val (false, data) = network.expectDATAFrame(TheStreamId)
          data shouldEqual ByteString("a" * numChunks)

          // now don't fail if there's demand on the line
          network.plainDataProbe.request(1)
          network.expectNoBytes(100.millis)

          entityDataOut.sendComplete()
          network.expectDATA(TheStreamId, endStream = true, ByteString.empty)
        })

      "parse priority frames".inAssertAllStagesStopped(new WaitingForResponseDataSetup {
        network.sendPRIORITY(TheStreamId, true, 0, 5)
        entityDataOut.sendComplete()
        network.expectDATA(TheStreamId, endStream = true, ByteString.empty)
      })

      "cancel entity data source when peer sends RST_STREAM".inAssertAllStagesStopped(new WaitingForResponseDataSetup {
        val data1 = ByteString("abcd")
        entityDataOut.sendNext(data1)
        network.expectDATA(TheStreamId, endStream = false, data1)

        network.sendRST_STREAM(TheStreamId, ErrorCode.INTERNAL_ERROR)
        val cause = entityDataOut.expectCancellationWithCause[PeerClosedStreamException]()
        cause.streamId shouldBe TheStreamId
        cause.numericErrorCode shouldBe ErrorCode.INTERNAL_ERROR.id
      })

      for (errorCode <- Seq(ErrorCode.NO_ERROR, ErrorCode.CANCEL))
        s"cancel entity data source regularly when peer sends RST_STREAM with $errorCode".inAssertAllStagesStopped(
          new WaitingForResponseDataSetup {
            network.sendRST_STREAM(TheStreamId, errorCode)
            entityDataOut.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
          })

      "cancel entity data source regularly when peer closes the connection without a failure".inAssertAllStagesStopped(
        new WaitingForResponseDataSetup {
          network.fromNet.sendComplete()
          entityDataOut.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
        })

      "cancel entity data source with the failure of the connection".inAssertAllStagesStopped(
        new WaitingForResponseDataSetup {
          val cause = new RuntimeException("Connection broke")
          network.toNet.cancel(cause)
          entityDataOut.expectCancellationWithCause[RuntimeException]() shouldBe theSameInstanceAs(cause)
        })

      "cancel entity data source with the connection error that the peer has caused".inAssertAllStagesStopped(
        new WaitingForResponseDataSetup {
          // the request has ended, so DATA is not allowed on its stream any more
          network.sendDATA(TheStreamId, endStream = false, ByteString("abc"))
          network.expectGOAWAY(TheStreamId)._2 shouldBe ErrorCode.PROTOCOL_ERROR
          entityDataOut.expectCancellationWithCause[Http2Compliance.Http2ConnectionErrorException]()
        })

      "handle RST_STREAM while data is waiting in outgoing stream buffer".inAssertAllStagesStopped(
        new WaitingForResponseDataSetup {
          val data1 = ByteString("abcd")
          entityDataOut.sendNext(data1)

          network.sendRST_STREAM(TheStreamId, ErrorCode.CANCEL)

          entityDataOut.expectCancellation()
          network.toNet.expectNoBytes(100.millis) // the whole stage failed with bug #2236
        })

      "handle WINDOW_UPDATE correctly when received before started sending out response".inAssertAllStagesStopped(
        new WaitingForResponseSetup {
          val bytesToSend = 70000 // > Http2Protocol.InitialWindowSize
          val missingWindow = bytesToSend - Http2Protocol.InitialWindowSize
          require(missingWindow >= 0)
          // add missing window space immediately to both connection- and stream-level window
          network.sendWINDOW_UPDATE(0, missingWindow)
          network.sendWINDOW_UPDATE(TheStreamId, missingWindow)

          val entityDataOut = TestPublisher.probe[ByteString]()

          val response = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
            Source.fromPublisher(entityDataOut)))
          user.emitResponse(TheStreamId, response)
          network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false) shouldBe response.withEntity(
            HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))
          entityDataOut.sendNext(bytes(bytesToSend, 0x23))

          network.expectDATA(TheStreamId, false, bytesToSend)

          entityDataOut.sendComplete()
          network.expectDATA(TheStreamId, true, 0)
        })

      "distribute increases to SETTINGS_INITIAL_WINDOW_SIZE to streams correctly while sending out response".inAssertAllStagesStopped(
        new WaitingForResponseDataSetup {
          // A SETTINGS_INITIAL_WINDOW_SIZE change also adjusts active stream windows (RFC 9113 section 6.9.2).
          val bytesToSend = 70000 // > Http2Protocol.InitialWindowSize
          val missingWindow = bytesToSend - Http2Protocol.InitialWindowSize
          require(missingWindow >= 0)
          // SETTINGS_INITIAL_WINDOW_SIZE only has ab effect on stream-level window, so we give the connection-level
          // window enough room immediately
          network.sendWINDOW_UPDATE(0, missingWindow)

          entityDataOut.sendNext(bytes(bytesToSend, 0x23))
          network.expectDATA(TheStreamId, false, Http2Protocol.InitialWindowSize)
          network.expectNoBytes(100.millis)

          // now increase SETTINGS_INITIAL_WINDOW_SIZE so that all data fits into WINDOW
          network.sendSETTING(Http2Protocol.SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, bytesToSend)
          network.updateFromServerWindows(TheStreamId, _ + missingWindow) // test probe doesn't automatically update window
          network.expectSettingsAck()
          network.expectDATA(TheStreamId, false, missingWindow)

          entityDataOut.sendComplete()
          network.expectDATA(TheStreamId, true, 0)
        })

      "apply SETTINGS_INITIAL_WINDOW_SIZE reductions to active streams".inAssertAllStagesStopped(
        new WaitingForResponseDataSetup {
          entityDataOut.sendNext(ByteString("abcd"))
          network.expectDATA(TheStreamId, false, ByteString("abcd"))
          network.sendSETTING(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, 2)
          network.expectSettingsAck()
          // The test probe only represents non-negative windows; track zero until the debt is repaid.
          network.updateFromServerWindows(TheStreamId, _ => 0)
          entityDataOut.sendNext(ByteString("ef"))
          network.expectNoBytes(100.millis)
          // The window is -2, so repaying that debt does not permit sending yet.
          network.sendFrame(WindowUpdateFrame(TheStreamId, 2))
          network.expectNoBytes(100.millis)
          network.sendWINDOW_UPDATE(TheStreamId, 2)
          network.expectDATA(TheStreamId, false, ByteString("ef"))
          entityDataOut.sendComplete()
          network.expectDATA(TheStreamId, true, 0)
        })

      "fail the connection when SETTINGS_INITIAL_WINDOW_SIZE overflows an active stream window".inAssertAllStagesStopped(
        new WaitingForResponseDataSetup {
          network.sendRequest(3, theRequest)
          user.expectRequest() shouldBe theRequest
          val otherEntityDataOut = TestPublisher.probe[ByteString]()
          user.emitResponse(3,
            HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
              Source.fromPublisher(otherEntityDataOut))))
          network.expectDecodedHEADERS(3, endStream = false)
          network.sendWINDOW_UPDATE(TheStreamId, Int.MaxValue - Http2Protocol.InitialWindowSize)
          network.sendSETTING(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, Http2Protocol.InitialWindowSize + 1)
          // The GOAWAY reports the last processed stream, so the peer doesn't retry streams 1 and 3.
          val (_, errorCode) = network.expectGOAWAY(3)
          errorCode shouldBe ErrorCode.FLOW_CONTROL_ERROR
          network.expectComplete()
          entityDataOut.expectCancellation()
          otherEntityDataOut.expectCancellation()
        })

      "allow empty END_STREAM with a negative SETTINGS_INITIAL_WINDOW_SIZE-adjusted window".inAssertAllStagesStopped(
        new WaitingForResponseDataSetup {
          entityDataOut.sendNext(ByteString("abcd"))
          network.expectDATA(TheStreamId, false, ByteString("abcd"))
          network.sendSETTING(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, 2)
          network.expectSettingsAck()
          network.updateFromServerWindows(TheStreamId, _ => 0)
          entityDataOut.sendComplete()
          network.expectDATA(TheStreamId, true, 0)
        })

      "accept SETTINGS_INITIAL_WINDOW_SIZE reaching the maximum stream window".inAssertAllStagesStopped(
        new WaitingForResponseDataSetup {
          network.sendSETTING(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, Int.MaxValue)
          network.expectSettingsAck()
          network.updateFromServerWindows(TheStreamId, _ => Int.MaxValue)
          entityDataOut.sendNext(ByteString("ok"))
          network.expectDATA(TheStreamId, false, ByteString("ok"))
          entityDataOut.sendComplete()
          network.expectDATA(TheStreamId, true, 0)
        })

      "fail SETTINGS_INITIAL_WINDOW_SIZE overflow before an outgoing stream is created".inAssertAllStagesStopped(
        new WaitingForResponseSetup {
          network.sendWINDOW_UPDATE(TheStreamId, Int.MaxValue - Http2Protocol.InitialWindowSize)
          network.sendSETTING(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, Http2Protocol.InitialWindowSize + 1)
          val (_, errorCode) = network.expectGOAWAY(TheStreamId)
          errorCode shouldBe ErrorCode.FLOW_CONTROL_ERROR
          network.expectComplete()
        })

      "reset a stream whose WINDOW_UPDATE frames overflow its window before an outgoing stream is created"
        .inAssertAllStagesStopped(new WaitingForResponseSetup {
          // Sent as raw frames, since the test side's window tracking would reject them. The first increment takes
          // the window to its maximum of 2^31-1, which is allowed. The sum of the two does not fit into an Int.
          network.sendFrame(WindowUpdateFrame(TheStreamId, Int.MaxValue - Http2Protocol.InitialWindowSize))
          network.expectNoBytes(100.millis)
          network.sendFrame(WindowUpdateFrame(TheStreamId, Int.MaxValue - Http2Protocol.InitialWindowSize))
          network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)

          // the reset closed the stream: the response is dropped, the next frames belong to the next request
          user.emitResponse(TheStreamId, HttpResponse(entity = "too late"))
          val nextRequest = HttpRequest(uri = "https://example.com/next", protocol = HttpProtocols.`HTTP/2.0`)
          network.sendRequest(3, nextRequest)
          user.expectRequest() shouldBe nextRequest
          user.emitResponse(3, HttpResponse(StatusCodes.NoContent))
          network.expectDecodedResponseHEADERSPairs(streamId = 3, endStream = true) should contain(":status" -> "204")
        })

      "reset a stream whose WINDOW_UPDATE overflows its window when the WINDOW_UPDATE arrives, not with the response"
        .inAssertAllStagesStopped(new WaitingForResponseSetup {
          // one increment that is valid by itself, but too much on top of the initial window of 65535
          network.sendFrame(WindowUpdateFrame(TheStreamId, Int.MaxValue))
          network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)
        })

      "accept a WINDOW_UPDATE of 2^31-1 before an outgoing stream is created if the initial window size is 0"
        .inAssertAllStagesStopped(new WaitingForResponseSetup {
          network.sendSETTING(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, 0)
          network.expectSettingsAck()
          network.sendFrame(WindowUpdateFrame(TheStreamId, Int.MaxValue))
          network.updateFromServerWindows(TheStreamId, _ => Int.MaxValue)

          user.emitResponse(TheStreamId,
            HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
              ByteString("ok"))))
          network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = false) should contain(
            ":status" -> "200")
          network.expectDATA(TheStreamId, endStream = true, ByteString("ok"))
        })

      "dequeue a buffered stream when SETTINGS_INITIAL_WINDOW_SIZE makes its window negative".inAssertAllStagesStopped(
        new WaitingForResponseDataSetup {
          entityDataOut.sendNext(bytes(Http2Protocol.InitialWindowSize, 0x23))
          network.expectDATA(TheStreamId, false, Http2Protocol.InitialWindowSize)
          network.sendWINDOW_UPDATE(TheStreamId, 100)
          entityDataOut.sendNext(ByteString("ok"))
          network.sendSETTING(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, 0)
          network.expectSettingsAck()
          network.sendWINDOW_UPDATE(0, 2)
          network.expectNoBytes(100.millis)
          network.sendFrame(WindowUpdateFrame(TheStreamId, Http2Protocol.InitialWindowSize - 100 + 2))
          network.updateFromServerWindows(TheStreamId, _ => 2)
          network.expectDATA(TheStreamId, false, ByteString("ok"))
          entityDataOut.sendComplete()
          network.expectDATA(TheStreamId, true, 0)
        })

      "keep WINDOW_UPDATE overflow scoped to its stream".inAssertAllStagesStopped(
        new WaitingForResponseDataSetup {
          network.sendWINDOW_UPDATE(TheStreamId, Int.MaxValue - Http2Protocol.InitialWindowSize)
          network.sendFrame(WindowUpdateFrame(TheStreamId, 1))
          network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)
          entityDataOut.expectCancellationWithCause[LocallyResetStreamException]()
            .numericErrorCode shouldBe ErrorCode.FLOW_CONTROL_ERROR.id
        })

      "handle RST_STREAM while waiting for a window update".inAssertAllStagesStopped(new WaitingForResponseDataSetup {
        entityDataOut.sendNext(bytes(70000, 0x23)) // 70000 > Http2Protocol.InitialWindowSize
        network.sendWINDOW_UPDATE(TheStreamId, 10000) // enough window for the stream but not for the window

        network.expectDATA(TheStreamId, false, Http2Protocol.InitialWindowSize)

        // enough stream-level WINDOW, but too little connection-level WINDOW
        network.expectNoBytes(100.millis)

        // now the demuxer is in the WaitingForConnectionWindow state, cancel the connection
        network.sendRST_STREAM(TheStreamId, ErrorCode.CANCEL)

        entityDataOut.expectCancellation()
        network.expectNoBytes(100.millis)

        // now increase connection-level window again and see if everything still works
        network.sendWINDOW_UPDATE(0, 10000)
        network.expectNoBytes(100.millis) // don't expect anything, stream has been cancelled in the meantime
      })

      "cancel entity data source when peer sends RST_STREAM before entity is subscribed".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val theRequest = HttpRequest(protocol = HttpProtocols.`HTTP/2.0`)
          network.sendRequest(1, theRequest)
          user.expectRequest() shouldBe theRequest

          network.sendRST_STREAM(1, ErrorCode.CANCEL)

          val entityDataOut = TestPublisher.probe[ByteString]()
          val response = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
            Source.fromPublisher(entityDataOut)))
          user.emitResponse(1, response)
          network.expectNoBytes(100.millis) // don't expect response on closed connection
          entityDataOut.expectCancellation()
        })

      "send RST_STREAM when entity data stream fails".inAssertAllStagesStopped(new WaitingForResponseDataSetup {
        val data1 = ByteString("abcd")
        entityDataOut.sendNext(data1)
        network.expectDATA(TheStreamId, endStream = false, data1)

        class MyProblem extends RuntimeException

        EventFilter[MyProblem](pattern = "Substream 1 failed with .*", occurrences = 1).intercept {
          entityDataOut.sendError(new MyProblem)
          network.expectRST_STREAM(1, ErrorCode.INTERNAL_ERROR)
        }
      })

      abstract class FailedResponseToUnreadRequest(endRequest: Boolean) extends TestSetup with RequestResponseProbes {
        network.sendHEADERS(1, endStream = false, endHeaders = true,
          network.encodeHeaderPairs(Seq(
            ":method" -> "POST", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/upload")))
        val upload = user.expectRequest().entity.dataBytes.runWith(TestSink[ByteString]())
        network.sendDATA(1, endStream = false, ByteString("one"))
        upload.requestNext(ByteString("one"))
        network.expectWindowUpdate()
        network.expectWindowUpdate()
        // the entity fetches one part ahead, so the last one stays in the buffer of the connection
        network.sendDATA(1, endStream = false, ByteString("two"))
        network.sendDATA(1, endStream = endRequest, ByteString("three"))

        val responseData = TestPublisher.probe[ByteString]()
        user.emitResponse(1,
          HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
            Source.fromPublisher(responseData))))
        network.expectDecodedResponseHEADERSPairs(1, endStream = false)
        val problem = new RuntimeException("no more data")
        EventFilter[RuntimeException](pattern = "Substream 1 failed with .*", occurrences = 1).intercept {
          responseData.sendError(problem)
          network.expectRST_STREAM(1, ErrorCode.INTERNAL_ERROR)
        }

        def expectRequestEntityToFail(): Unit =
          Iterator.continually(upload.expectNextOrError()).collectFirst { case Left(cause) => cause } shouldBe
          Some(problem)
      }
      "fail the entity of a request that is still being received when the response entity fails"
        .inAssertAllStagesStopped(new FailedResponseToUnreadRequest(endRequest = false) {
          upload.expectError() shouldBe theSameInstanceAs(problem)
        })
      Seq(false, true).foreach { endRequest =>
        s"keep the connection when the handler goes on reading the request after the response entity has failed (END_STREAM received: $endRequest)"
          .inAssertAllStagesStopped(new FailedResponseToUnreadRequest(endRequest) {
            upload.request(3)
            expectRequestEntityToFail()

            network.sendRequest(3, HttpRequest(uri = "https://example.com/next", protocol = HttpProtocols.`HTTP/2.0`))
            user.expectRequest().uri.path.toString shouldBe "/next"
            user.emitResponse(3, HttpResponse(StatusCodes.NoContent))
            network.expectDecodedResponseHEADERSPairs(3, endStream = true) should contain(":status" -> "204")
          })
      }

      "fail if advertised content-length doesn't match" in pending

      "send data frame with exactly the number of remaining connection-level window bytes even when chunk is bigger than that".inAssertAllStagesStopped(
        new WaitingForResponseDataSetup {
          // otherwise, the stream may stall if the client doesn't send another window update (which it isn't required to do
          // unless a window falls to 0)

          entityDataOut.sendNext(bytes(70000, 0x23)) // 70000 > Http2Protocol.InitialWindowSize
          network.expectDATA(TheStreamId, false, Http2Protocol.InitialWindowSize)

          network.expectNoBytes(100.millis)

          network.sendWINDOW_UPDATE(TheStreamId, 10000) // > than the remaining bytes (70000 - InitialWindowSize)
          network.sendWINDOW_UPDATE(0, 10000)

          network.expectDATA(TheStreamId, false, 70000 - Http2Protocol.InitialWindowSize)
        })

      "backpressure response entity stream until WINDOW_UPDATE was received".inAssertAllStagesStopped(
        new WaitingForResponseDataSetup {
          var totalSentBytes = 0
          var totalReceivedBytes = 0

          entityDataOut.ensureSubscription()

          def receiveData(maxBytes: Int = Int.MaxValue): Unit = {
            val (false, data) = network.expectDATAFrame(TheStreamId)
            totalReceivedBytes += data.size
          }

          def sendAWindow(): Unit = {
            val window = network.remainingFromServerWindowFor(TheStreamId)
            val dataToSend = window max 60000 // send at least 10 bytes
            entityDataOut.sendNext(bytes(dataToSend, 0x42))
            totalSentBytes += dataToSend

            if (window > 0) receiveData(window)
          }

          /**
           * Loop that checks for a while that publisherProbe has outstanding demand and runs body to fulfill it
           * Will fail if there's still demand after the timeout.
           */
          def fulfillDemandWithin(publisherProbe: TestPublisher.Probe[?], timeout: FiniteDuration)(
              body: => Unit): Unit = {
            // HACK to support `expectRequest` with a timeout
            def within[T](publisherProbe: TestPublisher.Probe[?], dur: FiniteDuration)(t: => T): T = {
              val field = classOf[ManualProbe[?]].getDeclaredField("probe")
              field.setAccessible(true)
              field.get(publisherProbe).asInstanceOf[TestProbe].within(dur)(t)
            }
            def expectRequest(timeout: FiniteDuration): Long =
              within(publisherProbe, timeout)(publisherProbe.expectRequest())

            eventually(Timeout(timeout)) {
              while (publisherProbe.pending > 0) body

              try expectRequest(10.millis.dilated)
              catch {
                case ex: Throwable => // ignore error here
              }
              publisherProbe.pending shouldBe 0 // fail here if there's still demand after the timeout
            }
          }

          fulfillDemandWithin(entityDataOut, 3.seconds.dilated)(sendAWindow())

          network.sendWINDOW_UPDATE(TheStreamId, totalSentBytes)
          network.sendWINDOW_UPDATE(0, totalSentBytes)

          while (totalReceivedBytes < totalSentBytes)
            receiveData()

          // we must get at least a bit of demand
          entityDataOut.sendNext(bytes(1000, 0x23))
        })
      "give control frames priority over pending data frames".inAssertAllStagesStopped(new WaitingForResponseDataSetup {
        val responseDataChunk = bytes(1000, 0x42)

        // send data first but expect it to be queued because of missing demand
        entityDataOut.sendNext(responseDataChunk)

        // no receive a PING frame which should be answered with a PING(ack = true) frame
        val pingData = bytes(8, 0x23)
        network.sendFrame(PingFrame(ack = false, pingData))

        // now expect PING ack frame to "overtake" the data frame
        network.expectFrame(FrameType.PING, Flags.ACK, 0, pingData)
        network.expectDATA(TheStreamId, endStream = false, responseDataChunk)
      })
      "ignore a PING ack that does not answer one of its own pings".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendFrame(PingFrame(ack = true, bytes(8, 0x42)))

          // not a connection error (RFC 9113, section 6.7): the next frame on the wire is the answer to a later ping
          val pingData = bytes(8, 0x23)
          network.sendFrame(PingFrame(ack = false, pingData))
          network.expectFrame(FrameType.PING, Flags.ACK, 0, pingData)
        })
      "not treat a mismatched PING ack as acknowledging an outstanding server ping" in StreamTestKit
        .assertAllStagesStopped(
          new TestSetup with RequestResponseProbes {
            override def settings: ServerSettings = {
              val default = super.settings
              default.withHttp2Settings(default.http2Settings.withPingInterval(800.millis).withPingTimeout(400.millis))
            }

            network.sendRequestHEADERS(1, HttpRequest(protocol = HttpProtocols.`HTTP/2.0`), endStream = false)
            user.expectRequest()

            network.expectNoBytes(400.millis)
            network.expectFrame(FrameType.PING, ByteFlag.Zero, 0, ConfigurablePing.Ping.data)
            network.sendFrame(PingFrame(ack = true, bytes(8, 0x42)))
            network.expectNoBytes(200.millis)
            val payload = network.expectFramePayload(FrameType.GOAWAY, ByteFlag.Zero, streamId = 0)
            val reader = new pekko.stream.impl.io.ByteStringParser.ByteReader(payload)
            reader.readIntBE() should ===(1)
            ErrorCode.byId(reader.readIntBE()) should ===(ErrorCode.PROTOCOL_ERROR)
            reader.remainingData.utf8String should ===("Ping ack timeout")
            network.expectComplete()
          })
      "support trailing headers for chunked responses".inAssertAllStagesStopped(new WaitingForResponseSetup {
        val response = HttpResponse(entity = HttpEntity.Chunked(
          ContentTypes.`application/octet-stream`,
          Source(List(
            HttpEntity.Chunk("foo"),
            HttpEntity.Chunk("bar"),
            HttpEntity.LastChunk(trailer = Seq[HttpHeader](RawHeader("Status", "grpc-status 10")))))))
        user.emitResponse(TheStreamId, response)
        network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false)
        network.expectDATA(TheStreamId, endStream = false, ByteString("foobar"))
        network.expectDecodedHEADERS(streamId = TheStreamId).headers should be(Seq(RawHeader("status",
          "grpc-status 10")))
      })
      "include the trailing headers even when the buffer is emptied before sending the last chunk".inAssertAllStagesStopped(
        new WaitingForResponseSetup {
          val queuePromise = Promise[SourceQueueWithComplete[HttpEntity.ChunkStreamPart]]()

          val response = HttpResponse(entity = HttpEntity.Chunked(
            ContentTypes.`application/octet-stream`,
            Source.queue[HttpEntity.ChunkStreamPart](100, OverflowStrategy.fail)
              .mapMaterializedValue(queuePromise.success(_))))
          user.emitResponse(TheStreamId, response)
          val chunkQueue = Await.result(queuePromise.future, 10.seconds)

          chunkQueue.offer(HttpEntity.Chunk("foo"))
          chunkQueue.offer(HttpEntity.Chunk("bar"))

          network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false)
          network.expectDATA(TheStreamId, endStream = false, ByteString("foobar"))

          chunkQueue.offer(HttpEntity.LastChunk(trailer = Seq[HttpHeader](RawHeader("Status",
            "grpc-status 10"))))
          chunkQueue.complete()
          network.expectDecodedHEADERS(streamId = TheStreamId).headers should be(Seq(RawHeader("status",
            "grpc-status 10")))
        })
      "send the trailing headers immediately, even when the stream window is depleted".inAssertAllStagesStopped(
        new WaitingForResponseSetup {
          val queuePromise = Promise[SourceQueueWithComplete[HttpEntity.ChunkStreamPart]]()

          val response = HttpResponse(entity = HttpEntity.Chunked(
            ContentTypes.`application/octet-stream`,
            Source.queue[HttpEntity.ChunkStreamPart](100, OverflowStrategy.fail)
              .mapMaterializedValue(queuePromise.success(_))))
          user.emitResponse(TheStreamId, response)

          val chunkQueue = Await.result(queuePromise.future, 10.seconds)

          def depleteWindow(): Unit = {
            val toSend: Int = network.remainingFromServerWindowFor(TheStreamId) min 1000
            if (toSend != 0) {
              val data = "x" * toSend
              Await.result(chunkQueue.offer(HttpEntity.Chunk(data)), 3.seconds)
              network.expectDATA(TheStreamId, endStream = false, ByteString(data))
              depleteWindow()
            }
          }

          network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false)
          depleteWindow()

          chunkQueue.offer(HttpEntity.LastChunk(trailer = Seq[HttpHeader](RawHeader("grpc-status", "10"))))
          chunkQueue.complete()
          network.expectDecodedHEADERS(streamId = TheStreamId, endStream = true).headers should be(
            Seq(RawHeader("grpc-status", "10")))
        })
      "send the trailing headers even when last data chunk was delayed by window depletion".inAssertAllStagesStopped(
        new WaitingForResponseSetup {
          val queuePromise = Promise[SourceQueueWithComplete[HttpEntity.ChunkStreamPart]]()

          val response = HttpResponse(entity = HttpEntity.Chunked(
            ContentTypes.`application/octet-stream`,
            Source.queue[HttpEntity.ChunkStreamPart](100, OverflowStrategy.fail)
              .mapMaterializedValue(queuePromise.success(_))))
          user.emitResponse(TheStreamId, response)

          val chunkQueue = Await.result(queuePromise.future, 10.seconds)

          def depleteWindow(): Unit = {
            val toSend: Int = network.remainingFromServerWindowFor(TheStreamId) min 1000
            if (toSend != 0) {
              val data = "x" * toSend
              Await.result(chunkQueue.offer(HttpEntity.Chunk(data)), 3.seconds)
              network.expectDATA(TheStreamId, endStream = false, ByteString(data))
              depleteWindow()
            }
          }

          network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false)
          depleteWindow()

          val lastData = ByteString("y" * 500)
          chunkQueue.offer(HttpEntity.Chunk(lastData)) // even out of connection window try to send one last chunk that will be buffered
          chunkQueue.offer(HttpEntity.LastChunk(trailer = Seq[HttpHeader](RawHeader("grpc-status", "10"))))
          chunkQueue.complete()

          network.toNet.request(1)
          // now increase windows somewhat but not over the buffered amount
          network.sendWINDOW_UPDATE(TheStreamId, 100)
          network.sendWINDOW_UPDATE(0, 100)
          network.expectDATA(TheStreamId, endStream = false, lastData.take(100))

          // now send the remaining data
          network.sendWINDOW_UPDATE(TheStreamId, 1000)
          network.sendWINDOW_UPDATE(0, 1000)
          network.expectDATA(TheStreamId, endStream = false, lastData.drop(100))

          network.expectDecodedHEADERS(streamId = TheStreamId, endStream = true).headers should be(
            Seq(RawHeader("grpc-status", "10")))
        })

      "reject stream-level WINDOW_UPDATE that would overflow the flow-control window with FLOW_CONTROL_ERROR"
        .inAssertAllStagesStopped(
          new WaitingForResponseDataSetup {
            // fill the stream-level window up to Int.MaxValue
            network.sendWINDOW_UPDATE(TheStreamId, Int.MaxValue - Http2Protocol.InitialWindowSize)
            // one more increment must trigger RST_STREAM with FLOW_CONTROL_ERROR;
            // use sendFrame directly to bypass the test-side window tracking assertion
            network.sendFrame(WindowUpdateFrame(TheStreamId, 1))
            network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)
          })
    }

    "support multiple concurrent substreams" should {
      "receive two requests concurrently".inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        val request1 =
          HttpRequest(
            protocol = HttpProtocols.`HTTP/2.0`,
            entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, ""))

        network.sendRequestHEADERS(1, request1, endStream = false)

        val gotRequest1 = user.expectRequest()
        gotRequest1.withEntity(HttpEntity.Empty) shouldBe request1.withEntity(HttpEntity.Empty)
        val request1EntityProbe = ByteStringSinkProbe()
        gotRequest1.entity.dataBytes.runWith(request1EntityProbe.sink)

        val request2 =
          HttpRequest(
            protocol = HttpProtocols.`HTTP/2.0`,
            entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, ""))

        network.sendRequestHEADERS(3, request2, endStream = false)

        val gotRequest2 = user.expectRequest()
        gotRequest2.withEntity(HttpEntity.Empty) shouldBe request2.withEntity(HttpEntity.Empty)
        val request2EntityProbe = ByteStringSinkProbe()
        gotRequest2.entity.dataBytes.runWith(request2EntityProbe.sink)

        network.sendDATA(3, endStream = false, ByteString("abc"))
        request2EntityProbe.expectUtf8EncodedString("abc")

        network.sendDATA(1, endStream = false, ByteString("def"))
        request1EntityProbe.expectUtf8EncodedString("def")

        // now fail stream 2
        // sendRST_STREAM(3, ErrorCode.INTERNAL_ERROR)
        // request2EntityProbe.expectError()

        // make sure that other stream is not affected
        network.sendDATA(1, endStream = true, ByteString("ghi"))
        request1EntityProbe.expectUtf8EncodedString("ghi")
        request1EntityProbe.expectComplete()
      })
      "send two responses concurrently".inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        val theRequest = HttpRequest(protocol = HttpProtocols.`HTTP/2.0`)
        network.sendRequest(1, theRequest)
        user.expectRequest() shouldBe theRequest

        val entity1DataOut = TestPublisher.probe[ByteString]()
        val response1 = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
          Source.fromPublisher(entity1DataOut)))
        user.emitResponse(1, response1)
        network.expectDecodedHEADERS(streamId = 1, endStream = false) shouldBe response1.withEntity(
          HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))

        def sendDataAndExpectOnNet(outStream: TestPublisher.Probe[ByteString], streamId: Int, dataString: String,
            endStream: Boolean = false): Unit = {
          val data = ByteString(dataString)
          if (dataString.nonEmpty) outStream.sendNext(data)
          if (endStream) outStream.sendComplete()
          if (data.nonEmpty || endStream) network.expectDATA(streamId, endStream = endStream, data)
        }

        sendDataAndExpectOnNet(entity1DataOut, 1, "abc")

        // send second request
        network.sendRequest(3, theRequest)
        user.expectRequest() shouldBe theRequest

        val entity2DataOut = TestPublisher.probe[ByteString]()
        val response2 = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
          Source.fromPublisher(entity2DataOut)))
        user.emitResponse(3, response2)
        network.expectDecodedHEADERS(streamId = 3, endStream = false) shouldBe response2.withEntity(
          HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))

        // send again on stream 1
        sendDataAndExpectOnNet(entity1DataOut, 1, "zyx")

        // now send on stream 2
        sendDataAndExpectOnNet(entity2DataOut, 3, "mnopq")

        // now again on stream 1
        sendDataAndExpectOnNet(entity1DataOut, 1, "jklm")

        // send two data bits first but only pull and expect later
        entity1DataOut.sendNext(ByteString("hihihi"))
        entity2DataOut.sendNext(ByteString("hohoho"))
        network.expectDATA(1, endStream = false, ByteString("hihihi"))
        network.expectDATA(3, endStream = false, ByteString("hohoho"))

        // last data of stream 2
        sendDataAndExpectOnNet(entity2DataOut, 3, "uvwx", endStream = true)

        // also complete stream 1
        sendDataAndExpectOnNet(entity1DataOut, 1, "", endStream = true)
      })
      "keep a sibling response streaming while another waits to send its trailer" in StreamTestKit.assertAllStagesStopped {
        val window = 4
        val setup =
          new TestSetup(Setting(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, window)) with RequestResponseProbes
        import setup._

        val firstStream = 1
        val secondStream = 3
        val firstPart = ByteString("head")
        val lastPart = ByteString("tail")
        val trailer = RawHeader("x-result", "complete")

        def sendGet(streamId: Int, path: String): Unit = {
          val fields = Seq(":method" -> "GET", ":scheme" -> "http", ":authority" -> "example.test", ":path" -> path)
          network.sendHEADERS(streamId, endStream = true, endHeaders = true, network.encodeHeaderPairs(fields))
        }

        def expectNonterminalData(streamId: Int, expected: ByteString): Unit = {
          // Allow the payload to be split across DATA frames, but bound the check even for empty fragments.
          var received = ByteString.empty
          var framesLeft = expected.size + 1
          while (received.size < expected.size && framesLeft > 0) {
            val (endStream, fragment) = network.expectDATAFrame(streamId)
            endStream shouldBe false
            received ++= fragment
            framesLeft -= 1
          }
          received shouldBe expected
        }

        try {
          network.updateFromServerWindows(firstStream, _ => window)
          network.updateFromServerWindows(secondStream, _ => window)
          sendGet(firstStream, "/with-trailer")
          val firstRequest = user.expectRequestRaw()
          firstRequest.uri shouldBe Uri("http://example.test/with-trailer")
          firstRequest.attribute(Http2.streamId) shouldBe Some(firstStream)
          user.emitResponse(firstStream,
            HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, firstPart ++ lastPart))
              .addHeader(headers.Trailer(Seq(trailer.name)))
              .addAttribute(AttributeKeys.trailer, Trailer(trailer)))
          (network.expectDecodedResponseHEADERSPairs(firstStream, endStream = false) should contain).allOf(
            ":status" -> "200", "trailer" -> "x-result")
          expectNonterminalData(firstStream, firstPart)
          network.remainingFromServerWindowFor(firstStream) shouldBe 0
          network.remainingFromServerWindowForConnection shouldBe Http2Protocol.InitialWindowSize - window

          sendGet(secondStream, "/sibling")
          val secondRequest = user.expectRequestRaw()
          secondRequest.uri shouldBe Uri("http://example.test/sibling")
          secondRequest.attribute(Http2.streamId) shouldBe Some(secondStream)
          val siblingData = TestPublisher.probe[ByteString]()
          user.emitResponse(secondStream,
            HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
              Source.fromPublisher(siblingData))))
          network.expectDecodedResponseHEADERSPairs(secondStream, endStream = false) should contain(":status" -> "200")
          siblingData.sendNext(ByteString("ab"))
          expectNonterminalData(secondStream, ByteString("ab"))

          network.sendWINDOW_UPDATE(firstStream, window)
          expectNonterminalData(firstStream, lastPart)
          val trailingFields = network.decodeHeaders(network.expectHeaderBlock(firstStream, endStream = true))
          trailingFields shouldEqual Seq("x-result" -> "complete")

          siblingData.sendNext(ByteString("c"))
          expectNonterminalData(secondStream, ByteString("c"))
          siblingData.sendComplete()
          network.expectDATAFrame(secondStream) shouldBe ((true, ByteString.empty))
        } finally {
          network.fromNet.sendComplete()
          network.toNet.cancel()
        }
      }
      "receiving RST_STREAM for one of two sendable streams".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val theRequest = HttpRequest(protocol = HttpProtocols.`HTTP/2.0`)
          network.sendRequest(1, theRequest)
          user.expectRequest() shouldBe theRequest

          val entity1DataOut = TestPublisher.probe[ByteString]()
          val response1 = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
            Source.fromPublisher(entity1DataOut)))
          user.emitResponse(1, response1)
          network.expectDecodedHEADERS(streamId = 1, endStream = false) shouldBe response1.withEntity(
            HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))

          def sendDataAndExpectOnNet(outStream: TestPublisher.Probe[ByteString], streamId: Int, dataString: String,
              endStream: Boolean = false): Unit = {
            val data = ByteString(dataString)
            if (dataString.nonEmpty) outStream.sendNext(data)
            if (endStream) outStream.sendComplete()
            if (data.nonEmpty || endStream) network.expectDATA(streamId, endStream = endStream, data)
          }

          sendDataAndExpectOnNet(entity1DataOut, 1, "abc")

          // send second request
          network.sendRequest(3, theRequest)
          user.expectRequest() shouldBe theRequest

          val entity2DataOut = TestPublisher.probe[ByteString]()
          val response2 = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
            Source.fromPublisher(entity2DataOut)))
          user.emitResponse(3, response2)
          network.expectDecodedHEADERS(streamId = 3, endStream = false) shouldBe response2.withEntity(
            HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))

          // send again on stream 1
          sendDataAndExpectOnNet(entity1DataOut, 1, "zyx")

          // now send on stream 2
          sendDataAndExpectOnNet(entity2DataOut, 3, "mnopq")

          // now again on stream 1
          sendDataAndExpectOnNet(entity1DataOut, 1, "jklm")

          // send two data bits first but only pull and expect later
          entity1DataOut.sendNext(ByteString("hihihi"))
          entity2DataOut.sendNext(ByteString("hohoho"))

          network.sendRST_STREAM(1, ErrorCode.CANCEL)

          network.expectDATA(3, endStream = false, ByteString("hohoho"))

          // last data of stream 2
          sendDataAndExpectOnNet(entity2DataOut, 3, "uvwx", endStream = true)
        })
      "close substreams when connection is shutting down".inAssertAllStagesStopped(
        StreamTestKit.assertAllStagesStopped(new TestSetup with RequestResponseProbes {
          val requestEntity = HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`)
          val request = HttpRequest(entity = requestEntity)

          network.sendRequestHEADERS(1, request, false)
          val req = user.expectRequest()
          val reqProbe = ByteStringSinkProbe()
          req.entity.dataBytes.runWith(reqProbe.sink)

          val responseEntityProbe = TestPublisher.probe[ByteString]()
          val responseEntity =
            HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(responseEntityProbe))
          val response = HttpResponse(200, entity = responseEntity)

          user.emitResponse(1, response)
          network.expectDecodedHEADERS(1, false)

          // check data flow for request entity
          network.sendDATA(1, false, ByteString("ping"))
          reqProbe.expectUtf8EncodedString("ping")

          // default settings will schedule a connection and a stream-level window update
          network.expectWindowUpdate()
          network.expectWindowUpdate()

          // check data flow for response entity
          responseEntityProbe.sendNext(ByteString("pong"))
          network.expectDATA(1, false, ByteString("pong"))

          val cause = new RuntimeException("Connection broke")
          network.fromNet.sendError(cause)

          // now all stream stages should be closed
          reqProbe.expectError().getMessage shouldBe
          "The HTTP/2 connection was shut down while the request was still ongoing"
          responseEntityProbe.expectCancellationWithCause[RuntimeException]() shouldBe theSameInstanceAs(cause)
        }))
    }

    "respect flow-control" should {
      "not exceed connection-level window while sending" in pending
      "not exceed stream-level window while sending" in pending

      "reject WINDOW_UPDATE for connection with zero increment with PROTOCOL_ERROR".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendWINDOW_UPDATE(0, 0) // illegal
          val (_, errorCode) = network.expectGOAWAY()

          errorCode should ===(ErrorCode.PROTOCOL_ERROR)
          network.expectComplete()
        })
      "reject WINDOW_UPDATE for stream with zero increment with PROTOCOL_ERROR".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          // making sure we don't handle stream 0 and others differently here
          network.sendHEADERS(1, endStream = false, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
          val entityData = ByteStringSinkProbe(user.expectRequest().entity.dataBytes)
          network.sendWINDOW_UPDATE(1, 0) // illegal

          val (_, errorCode) = network.expectGOAWAY(1)
          errorCode should ===(ErrorCode.PROTOCOL_ERROR)
          network.expectComplete()
          entityData.expectError()
        })

      "ignore the reserved bit of a WINDOW_UPDATE increment (6.9)".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          // reserved bit set, increment 1: on the connection and on a stream
          network.sendFrame(FrameType.WINDOW_UPDATE, ByteFlag.Zero, 0, ByteString(0x80, 0, 0, 1))
          network.sendHEADERS(1, endStream = false, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
          network.sendFrame(FrameType.WINDOW_UPDATE, ByteFlag.Zero, 1, ByteString(0x80, 0, 0, 1))

          // neither frame is an error: the connection and the stream still work
          user.expectRequest()
          user.emitResponse(1, HttpResponse())
          network.expectDecodedHEADERS(1).status shouldBe StatusCodes.OK
        })

      "reject connection-level WINDOW_UPDATE that would overflow the flow-control window with FLOW_CONTROL_ERROR"
        .inAssertAllStagesStopped(
          new TestSetup with RequestResponseProbes {
            // fill the connection-level window up to Int.MaxValue
            network.sendWINDOW_UPDATE(0, Int.MaxValue - Http2Protocol.InitialWindowSize)
            // one more increment must trigger GOAWAY with FLOW_CONTROL_ERROR;
            // use sendFrame directly to bypass the test-side window tracking assertion
            network.sendFrame(WindowUpdateFrame(0, 1))
            val (_, errorCode) = network.expectGOAWAY()
            errorCode should ===(ErrorCode.FLOW_CONTROL_ERROR)
            network.expectComplete()
          })

      "backpressure incoming frames when outgoing control frame buffer fills".inAssertAllStagesStopped(
        new TestSetup with HandlerFunctionSupport {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withOutgoingControlFrameBufferSize(1))

          network.sendFrame(PingFrame(false, ByteString("abcdefgh")))
          // now one PING ack buffered
          // this one fills the input buffer between the probe and the server
          network.sendFrame(PingFrame(false, ByteString("abcdefgh")))

          // now there should be no new demand
          network.fromNet.pending shouldEqual 0
          network.fromNet.expectNoMessage(100.millis)
        })
    }

    "respect settings" should {
      "limit DATA frames to the initial maximum before the peer advertises a larger size".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val streamId = 1
          val maxFramePayload = 16 * 1024 // RFC 9113 Sections 4.1 and 6.5.2
          val body = bytes(maxFramePayload, 'a'.toByte) ++ ByteString("final bytes")

          val request = HttpRequest(uri = "http://www.example.com/frame-size", protocol = HttpProtocols.`HTTP/2.0`)
          network.sendFrame(SettingsAckFrame(Nil))
          network.sendHEADERS(streamId, endStream = true,
            Seq(
              RawHeader(":method", "GET"),
              RawHeader(":scheme", "http"),
              RawHeader(":authority", "www.example.com"),
              RawHeader(":path", "/frame-size")))
          user.expectRequest() shouldBe request
          user.emitResponse(streamId, HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, body)))
          val responseHeaders = network.expectDecodedResponseHEADERSPairs(streamId, endStream = false).toMap
          responseHeaders should contain(":status" -> "200")

          val received = ByteString.newBuilder
          var endStream = false
          while (!endStream) {
            val (last, payload) = network.expectDATAFrame(streamId)
            payload.size should be <= maxFramePayload
            received ++= payload
            endStream = last
          }
          received.result() shouldBe body
        })

      "received non-zero length payload Settings with ACK flag (invalid 6.5)".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          /*
         Receipt of a SETTINGS frame with the ACK flag set and a length field value other than 0
         MUST be treated as a connection error (Section 5.4.1) of type FRAME_SIZE_ERROR.
           */
          // we ACK the settings with an incorrect ACK (it must not have a payload)
          val ackFlag = new ByteFlag(0x1)
          val illegalPayload = hex"cafe babe"
          network.sendFrame(FrameType.SETTINGS, ackFlag, 0, illegalPayload)

          val (_, error) = network.expectGOAWAY()
          error should ===(ErrorCode.FRAME_SIZE_ERROR)
          network.expectComplete()
        })
      "received WINDOW_UPDATE frame with a length other than 4 octets (invalid 6_9)".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          // a valid increment followed by one more octet
          network.sendFrame(FrameType.WINDOW_UPDATE, ByteFlag.Zero, 0, hex"00 00 00 01 00")

          val (_, error) = network.expectGOAWAY()
          error should ===(ErrorCode.FRAME_SIZE_ERROR)
        })
      "received SETTINGS frame with a length other than a multiple of 6 octets (invalid 6_5)".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val data = hex"00 00 02 04 00 00 00 00 00"

          network.sendFrame(FrameType.SETTINGS, ByteFlag.Zero, 0, data)

          val (_, error) = network.expectGOAWAY()
          error should ===(ErrorCode.FRAME_SIZE_ERROR)
          network.expectComplete()
        })

      "received SETTINGS_MAX_FRAME_SIZE should cause outgoing DATA to be chunked up into at-most-that-size parts ".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val maxSize = Math.pow(2, 15).toInt // 32768, valid value (between 2^14 and 2^24 - 1)
          network.sendSETTING(SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, maxSize)

          network.expectSettingsAck()

          network.sendWINDOW_UPDATE(0, maxSize * 10) // make sure we can receive such large response, on connection

          network.sendHEADERS(1, endStream = false, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
          network.sendWINDOW_UPDATE(1, maxSize * 5) // make sure we can receive such large response, on this stream

          val responseBody = bytes(maxSize, 'x'.toByte) ++ bytes(maxSize, 'y'.toByte)
          val response =
            HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.single(responseBody)))
          user.emitResponse(1, response)

          network.expectHeaderBlock(1, endStream = false)
          // Read individual frames: expectDATA can collect the requested size across several smaller frames.
          val (firstEndStream, first) = network.expectDATAFrame(1)
          firstEndStream shouldBe false
          first.size shouldBe maxSize
          val (secondEndStream, second) = network.expectDATAFrame(1)
          second.size shouldBe maxSize
          (first ++ second) shouldBe responseBody

          // Source completion may arrive after the last non-empty DATA frame.
          if (!secondEndStream)
            network.expectFramePayload(FrameType.DATA, Flags.END_STREAM, 1) shouldBe ByteString.empty
        })

      "apply all settings before resuming a flow-controlled response".inAssertAllStagesStopped(
        new TestSetup(
          Setting(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, 1),
          Setting(SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, 32768)) with RequestResponseProbes {
          val streamId = 1
          val frameLimit = 16384
          val payload = ByteString.fromArray(Array.tabulate[Byte](24577)(i => (i % 251).toByte))

          network.sendFrame(SettingsAckFrame(Nil))
          network.sendRequest(streamId,
            HttpRequest(HttpMethods.GET, "https://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`))
          user.expectRequest()
          // Leave network demand outstanding across the response headers, first DATA, and PING ACK.
          // Request before any of those frames so DATA cannot be ordered behind the SETTINGS ACK just by backpressure.
          network.toNet.request(6)
          user.emitResponse(streamId,
            HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, payload)))
          network.expectDecodedResponseHEADERSPairs(streamId, endStream = false).toMap should contain(
            ":status" -> "200")

          // The peer probe tracks WINDOW_UPDATE automatically, but not changes to INITIAL_WINDOW_SIZE.
          network.updateFromServerWindows(streamId, _ => 1)
          val (firstEnd, first) = network.expectDATAFrame(streamId)
          firstEnd shouldBe false
          first shouldBe payload.take(1)

          // A control frame can make progress while the response DATA is still blocked by the stream window.
          val ping = ByteString("settings")
          network.sendFrame(PingFrame(ack = false, ping))
          network.expectFrame(FrameType.PING, Flags.ACK, 0, ping)

          // The first entry releases the pending body; the second reduces the frame size in the same SETTINGS.
          network.sendFrame(SettingsFrame(List(
            Setting(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, payload.length),
            Setting(SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, frameLimit))))
          network.expectSettingsAck()
          network.updateFromServerWindows(streamId, _ + (payload.length - 1))

          network.within(5.seconds) {
            val received = ByteString.newBuilder
            received ++= first
            var endStream = false
            while (!endStream) {
              val (end, data) = network.expectDATAFrame(streamId)
              data.length should be <= frameLimit
              received ++= data
              endStream = end
            }
            received.result() shouldBe payload
          }
        })

      "received SETTINGS_MAX_CONCURRENT_STREAMS should limit the number of streams".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendSETTING(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)
          network.expectSettingsAck()

          // TODO actually apply the limiting and verify it works
          // This test is not required until supporting PUSH_PROMISE.
        })

      "not limit response streams even when the client send a SETTINGS_MAX_CONCURRENT_STREAMS".inAssertAllStagesStopped(
        new TestSetup(
          Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)) with RequestResponseProbes {
          def openStream(streamId: Int) = network.sendHEADERS(streamId, endStream = false, endHeaders = true,
            HPackSpecExamples.C41FirstRequestWithHuffman)
          def closeStream(streamId: Int) = user.emitResponse(streamId, HPackSpecExamples.FirstResponse)

          // client set SETTINGS_MAX_CONCURRENT_STREAMS to 1 so an attempt from the server to open more streams
          // should fail. But as long as the outgoing streams are a result of client-initiated communication
          // they should succeed.
          openStream(1)
          openStream(3)
          openStream(5)
          openStream(7)

          user.expectRequest()
          user.expectRequest()
          user.expectRequest()
          user.expectRequest()
          // there are 4 in-flight requests
          network.expectNoBytes(100.millis)

          closeStream(1)
          closeStream(3)
          closeStream(5)
          closeStream(7)
          network.expect[HeadersFrame]().streamId shouldBe 1
          network.expect[HeadersFrame]().streamId shouldBe 3
          network.expect[HeadersFrame]().streamId shouldBe 5
          network.expect[HeadersFrame]().streamId shouldBe 7
        })

      "received SETTINGS_HEADER_TABLE_SIZE should resize the table across header blocks".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          private val response =
            HttpResponse(StatusCodes.NoContent, headers = List(RawHeader("x-example", "value")))

          private def responseHeaderBlock(streamId: Int): ByteString = {
            network.sendRequest(streamId, HttpRequest(uri = "https://www.example.com/"))
            user.expectRequest()
            user.emitResponse(streamId, response)
            network.expectHeaderBlock(streamId)
          }

          private def expectResponseFields(block: ByteString): Unit = {
            network.decodeHeaders(block).filterNot(_._1 == "date") shouldBe
            Seq(":status" -> "204", "x-example" -> "value")
            // End this block without resetting the connection's dynamic table.
            network.decoder.endHeaderBlock() shouldBe false
          }

          // Populate the connection's dynamic table before its size changes.
          expectResponseFields(responseHeaderBlock(1))

          network.sendSETTING(SettingIdentifier.SETTINGS_HEADER_TABLE_SIZE, 32)
          network.expectSettingsAck()
          network.decoder.setMaxHeaderTableSize(32)
          val shrunkBlock = responseHeaderBlock(3)
          // RFC 7541 section 6.3: the leading size updates use a 5-bit integer prefix.
          shrunkBlock.take(2) shouldBe ByteString(0x3F, 0x01)
          expectResponseFields(shrunkBlock)
          network.decoder.getMaxHeaderTableSize() shouldBe 32

          network.sendSETTING(SettingIdentifier.SETTINGS_HEADER_TABLE_SIZE, 4096)
          network.expectSettingsAck()
          network.decoder.setMaxHeaderTableSize(4096)
          val restoredBlock = responseHeaderBlock(5)
          restoredBlock.take(3) shouldBe ByteString(0x3F, 0xE1, 0x1F)
          expectResponseFields(restoredBlock)
          network.decoder.getMaxHeaderTableSize() shouldBe 4096

          // Keep the next two responses at capacity zero before restoring it again.
          network.sendSETTING(SettingIdentifier.SETTINGS_HEADER_TABLE_SIZE, 0)
          network.expectSettingsAck()
          network.decoder.setMaxHeaderTableSize(0)
          val zeroBlock = responseHeaderBlock(7)
          // Size update to zero, static :status, then an ordinary literal without indexing.
          zeroBlock.take(3) shouldBe ByteString(0x20, 0x89, 0x00)
          expectResponseFields(zeroBlock)
          val stillZeroBlock = responseHeaderBlock(9)
          stillZeroBlock.take(2) shouldBe ByteString(0x89, 0x00)
          expectResponseFields(stillZeroBlock)
          network.decoder.getMaxHeaderTableSize() shouldBe 0

          network.sendSETTING(SettingIdentifier.SETTINGS_HEADER_TABLE_SIZE, 4096)
          network.expectSettingsAck()
          network.decoder.setMaxHeaderTableSize(4096)
          val reenabledBlock = responseHeaderBlock(11)
          // Re-enable the table and insert the ordinary field again instead of reusing its old entry.
          reenabledBlock.take(5) shouldBe ByteString(0x3F, 0xE1, 0x1F, 0x89, 0x40)
          expectResponseFields(reenabledBlock)
          network.decoder.getMaxHeaderTableSize() shouldBe 4096

          val reusedBlock = responseHeaderBlock(13)
          expectResponseFields(reusedBlock)
          // The current dynamic index can depend on the automatically added Date field.
          reusedBlock.head shouldBe 0x89.toByte
          (reusedBlock(1) & 0x80) shouldBe 0x80
        })

      "react on invalid SETTINGS_INITIAL_WINDOW_SIZE with FLOW_CONTROL_ERROR".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          // valid values are below 2^31 - 1 for int, which actually just means positive
          network.sendSETTING(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, -1)

          val (_, code) = network.expectGOAWAY()
          code should ===(ErrorCode.FLOW_CONTROL_ERROR)
          network.expectComplete()
        })

      // RFC 9113, section 6.5.2: values outside of the defined range are a connection error of type PROTOCOL_ERROR
      Seq(
        ("SETTINGS_MAX_FRAME_SIZE below 2^14", SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, 16383),
        ("SETTINGS_MAX_FRAME_SIZE above 2^24-1", SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, 16777216),
        ("SETTINGS_MAX_FRAME_SIZE of 0xffffffff", SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, -1),
        ("SETTINGS_ENABLE_PUSH other than 0 or 1", SettingIdentifier.SETTINGS_ENABLE_PUSH, 2),
        ("SETTINGS_ENABLE_PUSH of 0xffffffff", SettingIdentifier.SETTINGS_ENABLE_PUSH, -1)).foreach {
        case (name, identifier, value) =>
          s"react on invalid $name with PROTOCOL_ERROR".inAssertAllStagesStopped(
            new TestSetup with RequestResponseProbes {
              network.sendSETTING(identifier, value)

              // the GOAWAY is the next frame: the invalid SETTINGS frame is not acknowledged
              val (_, code) = network.expectGOAWAY()
              code should ===(ErrorCode.PROTOCOL_ERROR)
              network.expectComplete()
            })
      }

      "accept the smallest and the largest SETTINGS_MAX_FRAME_SIZE and both values of SETTINGS_ENABLE_PUSH"
        .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
          Seq(
            SettingIdentifier.SETTINGS_MAX_FRAME_SIZE -> 16384,
            SettingIdentifier.SETTINGS_MAX_FRAME_SIZE -> 16777215,
            SettingIdentifier.SETTINGS_ENABLE_PUSH -> 0,
            SettingIdentifier.SETTINGS_ENABLE_PUSH -> 1).foreach {
            case (identifier, value) =>
              network.sendSETTING(identifier, value)
              network.expectSettingsAck()
          }
        })
    }

    "enforce settings" should {

      "reject new substreams when exceeding SETTINGS_MAX_CONCURRENT_STREAMS".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          def maxStreams: Int = 16
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withMaxConcurrentStreams(maxStreams))
          val requestHeaderBlock: ByteString = HPackSpecExamples.C41FirstRequestWithHuffman

          // start as many streams as max concurrent...
          private val streamIds: IndexedSeq[Int] = (0 until maxStreams).map(id => 1 + id * 2)
          streamIds.foreach(streamId =>
            network.sendHEADERS(streamId, endStream = false, endHeaders = true, requestHeaderBlock))

          // while we don't exceed the limit, there's silence on the line
          network.expectNoBytes(100.millis)

          // When we exceed the limit, though...
          val lastValidStreamId = streamIds.max
          val firstInvalidStreamId = lastValidStreamId + 2
          network.sendHEADERS(firstInvalidStreamId, endStream = false, endHeaders = true, requestHeaderBlock)
          network.expectRST_STREAM(firstInvalidStreamId, ErrorCode.REFUSED_STREAM)
        })

      "reject new substreams when exceeding SETTINGS_MAX_CONCURRENT_STREAMS (with closed streams in between)".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          def maxStreams: Int = 32
          val requestHeaderBlock: ByteString = HPackSpecExamples.C41FirstRequestWithHuffman
          override def settings = super.settings.mapHttp2Settings(_.withMaxConcurrentStreams(maxStreams))

          // the Seq of stream ids has gaps
          // the skipped values should be represented as automatically-closed streams
          private val streamIds: IndexedSeq[Int] = (0 until maxStreams).map(id => 1 + id * 4)
          streamIds.foreach { streamId =>
            network.sendHEADERS(streamId, endStream = false, endHeaders = true, requestHeaderBlock)
          }

          // while we don't exceed the limit, there's silence on the line
          network.expectNoBytes(100.millis)

          // When we exceed the limit, though...
          val lastValidStreamId = streamIds.max
          val firstInvalidStreamId = lastValidStreamId + 2
          network.sendHEADERS(firstInvalidStreamId, endStream = false, endHeaders = true, requestHeaderBlock)
          network.expectRST_STREAM(firstInvalidStreamId, ErrorCode.REFUSED_STREAM)
        })

    }

    "support low-level features" should {
      "respond to PING frames (spec 6_7)".inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        network.sendFrame(FrameType.PING, new ByteFlag(0x0), 0, ByteString("data1234")) // ping frame data must be of size 8

        val (flag, payload) = network.expectFrameFlagsAndPayload(FrameType.PING, 0) // must be on stream 0
        flag should ===(new ByteFlag(0x1)) // a PING response
        payload should ===(ByteString("data1234"))
      })
      "NOT respond to PING ACK frames (spec 6_7)".inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        val AckFlag = new ByteFlag(0x1)
        network.sendFrame(FrameType.PING, AckFlag, 0, ConfigurablePing.Ping.data) // other ack payload than this causes GOAWAY

        network.expectNoBytes(100.millis)
      })
      "respond to invalid (not 0x0 streamId) PING with GOAWAY PROTOCOL_ERROR (spec 6_7)".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val invalidIdForPing = 1
          network.sendFrame(FrameType.PING, ByteFlag.Zero, invalidIdForPing, ByteString("abcd1234"))

          val (_, errorCode) = network.expectGOAWAY()
          errorCode should ===(ErrorCode.PROTOCOL_ERROR)
          network.expectComplete()
        })
      "respond to invalid (length smaller than 8) with GOAWAY FRAME_SIZE_ERROR (spec 6_7)".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendFrame(FrameType.PING, ByteFlag.Zero, 0x0, ByteString("abcd123"))

          val (_, errorCode) = network.expectGOAWAY()
          errorCode should ===(ErrorCode.FRAME_SIZE_ERROR)
          network.expectComplete()
        })
      "respond to invalid (length larger than 8) with GOAWAY FRAME_SIZE_ERROR (spec 6_7)".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendFrame(FrameType.PING, ByteFlag.Zero, 0x0, ByteString("abcd12345"))

          val (_, errorCode) = network.expectGOAWAY()
          errorCode should ===(ErrorCode.FRAME_SIZE_ERROR)
          network.expectComplete()
        })
      "respond to PING frames giving precedence over any other kind pending frame" in pending
      "acknowledge SETTINGS frames" in pending
    }

    "respect the substream state machine" should {
      abstract class SimpleRequestResponseRoundtripSetup extends TestSetup with RequestResponseProbes

      "reject other frame than HEADERS/PUSH_PROMISE in idle state with connection-level PROTOCOL_ERROR (5.1)".inAssertAllStagesStopped(
        new SimpleRequestResponseRoundtripSetup {
          network.sendDATA(9, endStream = true, HPackSpecExamples.C41FirstRequestWithHuffman)
          network.expectGOAWAY()
          network.expectComplete()
        })
      "reject DATA on stream 0 with connection-level PROTOCOL_ERROR (6.1)".inAssertAllStagesStopped(
        new SimpleRequestResponseRoundtripSetup {
          network.sendFrame(FrameType.DATA, Flags.END_STREAM, 0, ByteString("hello"))
          val (_, errorCode) = network.expectGOAWAY()
          errorCode should ===(ErrorCode.PROTOCOL_ERROR)
          network.expectComplete()
        })
      "reject PRIORITY on stream 0 with connection-level PROTOCOL_ERROR (6.3)".inAssertAllStagesStopped(
        new SimpleRequestResponseRoundtripSetup {
          // depends on stream 1, so that the frame is not rejected as a stream that depends on itself
          network.sendPRIORITY(0, exclusiveFlag = false, streamDependency = 1, weight = 16)
          val (_, errorCode) = network.expectGOAWAY()
          errorCode should ===(ErrorCode.PROTOCOL_ERROR)
          network.expectComplete()
        })
      "reject incoming frames on already half-closed substream" in pending

      "reject even-numbered client-initiated substreams with connection-level PROTOCOL_ERROR (5.1.1)"
        .inAssertAllStagesStopped(new SimpleRequestResponseRoundtripSetup {
          user.requestIn.request(1)
          network.sendHEADERS(2, endStream = true, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
          val (_, errorCode) = network.expectGOAWAY(0) // the stream was not processed
          errorCode should ===(ErrorCode.PROTOCOL_ERROR)
          network.expectComplete()
          // the request is not handed to the application: the connection fails without delivering it
          user.requestIn.expectError()
        })
      "reject an even-numbered substream that follows a client-initiated one (5.1.1)".inAssertAllStagesStopped(
        new SimpleRequestResponseRoundtripSetup {
          network.sendHEADERS(1, endStream = true, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
          user.expectRequest()
          user.emitResponse(1, HttpResponse())
          network.expectDecodedHEADERS(1).status shouldBe StatusCodes.OK

          network.sendHEADERS(2, endStream = true, endHeaders = true,
            network.encodeHeaderPairs(Seq(
              ":method" -> "GET",
              ":scheme" -> "https",
              ":authority" -> "example.com",
              ":path" -> "/even")))
          val (_, errorCode) = network.expectGOAWAY(1) // stream 2 was not processed
          errorCode should ===(ErrorCode.PROTOCOL_ERROR)
          network.expectComplete()
        })

      "reject all other frames while waiting for CONTINUATION frames" in pending

      "accept trailing request HEADERS".inAssertAllStagesStopped(new SimpleRequestResponseRoundtripSetup {
        network.sendHEADERS(1, endStream = false, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        network.sendHEADERS(1, endStream = true, Seq(RawHeader("grpc-status", "0")))

        // On the server side we read the entity as bytes, so the trailing headers are not available.
        user.expectRequest()
      })

      "reject HEADERS for already closed streams".inAssertAllStagesStopped(new SimpleRequestResponseRoundtripSetup {
        network.sendHEADERS(1, endStream = true, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        network.sendHEADERS(1, endStream = true, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        network.expectGOAWAY()
        network.expectComplete()
      })

      "reject mid-stream HEADERS with endStream = false".inAssertAllStagesStopped(
        new SimpleRequestResponseRoundtripSetup {
          network.sendHEADERS(1, endStream = false, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
          network.sendHEADERS(1, endStream = false, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
          network.expectGOAWAY()
          network.expectComplete()
        })

      "reject substream creation for streams invalidated by skipped substream IDs".inAssertAllStagesStopped(
        new SimpleRequestResponseRoundtripSetup {
          network.sendHEADERS(9, endStream = true, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
          network.sendHEADERS(1, endStream = true, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
          network.expectGOAWAY()
          network.expectComplete()
        })
    }

    "expose synthetic headers" should {
      "expose Tls-Session-Info".inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.withParserSettings(super.settings.parserSettings.withIncludeTlsSessionInfoHeader(true))

        lazy val expectedSession = SSLContext.getDefault.createSSLEngine.getSession
        override def modifyServer(
            server: BidiFlow[HttpResponse, ByteString, ByteString, HttpRequest, ServerTerminator]) =
          BidiFlow.fromGraph(server.withAttributes(
            HttpAttributes.tlsSessionInfo(expectedSession)))

        val target = Uri("http://www.example.com/")
        network.sendRequest(1, HttpRequest(uri = target))
        user.requestIn.ensureSubscription()

        val request = user.expectRequestRaw()
        val tlsSessionInfoHeader = request.header[headers.`Tls-Session-Info`].get
        tlsSessionInfoHeader.session shouldBe expectedSession
      })
    }

    "must not swallow errors / warnings" in pending

    "support for configurable pings" should {
      "send pings when there is an active but slow stream to server" in StreamTestKit.assertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = {
            val default = super.settings
            default.withHttp2Settings(default.http2Settings.withPingInterval(500.millis))
          }

          network.sendRequestHEADERS(1, HttpRequest(protocol = HttpProtocols.`HTTP/2.0`), endStream = false)
          user.expectRequest()

          network.expectNoBytes(250.millis) // no data for 500ms interval should trigger ping (but client counts from emitting last frame, so it's not really 500ms here)
          network.expectFrame(FrameType.PING, ByteFlag.Zero, 0, ConfigurablePing.Ping.data)

          network.toNet.cancel()
        })

      "send pings when there is an active but slow stream from server" in StreamTestKit.assertAllStagesStopped(
        new TestSetup with RequestResponseProbes {

          override def settings: ServerSettings = {
            val default = super.settings
            default.withHttp2Settings(default.http2Settings.withPingInterval(500.millis))
          }

          val theRequest = HttpRequest(protocol = HttpProtocols.`HTTP/2.0`)
          network.sendRequest(1, theRequest)
          user.expectRequest() shouldBe theRequest

          val responseStream = TestPublisher.probe[ByteString]()
          val response1 = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
            Source.fromPublisher(responseStream)))
          user.emitResponse(1, response1)
          network.expectDecodedHEADERS(streamId = 1, endStream = false) shouldBe response1.withEntity(
            HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))
          network.expectNoBytes(250.millis) // no data for 500ms interval should trigger ping (but client counts from emitting last frame, so it's not really 500ms here)
          network.expectFrame(FrameType.PING, ByteFlag.Zero, 0, ConfigurablePing.Ping.data)

          network.toNet.cancel()
        })

      "send GOAWAY when ping times out" in StreamTestKit.assertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = {
            val default = super.settings
            default.withHttp2Settings(default.http2Settings.withPingInterval(800.millis).withPingTimeout(400.millis))
          }

          network.sendRequestHEADERS(1, HttpRequest(protocol = HttpProtocols.`HTTP/2.0`), endStream = false)
          user.expectRequest()

          network.expectNoBytes(400.millis) // no data for 800ms interval should trigger ping (but client counts from emitting last frame, so it's not really 800ms here)
          network.expectFrame(FrameType.PING, ByteFlag.Zero, 0, ConfigurablePing.Ping.data)
          network.expectNoBytes(200.millis) // timeout is 400ms from client emitting ping, (so not really 400ms here)
          val (_, errorCode) = network.expectGOAWAY(1)
          errorCode should ===(ErrorCode.PROTOCOL_ERROR)
          network.expectComplete()
        })

    }
    "support graceful shutdown" should {
      "acknowledge a client GOAWAY and close an idle connection".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          user.requestIn.ensureSubscription()

          network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR, ByteString.empty))
          val (lastStreamId, errorCode) = network.expectGOAWAY(0)
          lastStreamId shouldBe 0
          errorCode shouldBe ErrorCode.NO_ERROR
          expectGracefulCompletion()
        })
      "drain a client request after its GOAWAY and flush the response trailers".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendRequestHEADERS(1, HttpRequest(method = HttpMethods.POST), endStream = false)
          val request = user.expectRequest()
          val body = ByteStringSinkProbe(request.entity.dataBytes)

          // The client has not accepted any server-initiated streams; that does not exclude request 1.
          network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR, ByteString.empty))
          network.expectGOAWAY(1)._2 shouldBe ErrorCode.NO_ERROR
          network.sendDATA(1, endStream = true, ByteString("request"))
          body.expectUtf8EncodedString("request")
          body.expectComplete()
          val credit = network.expect[WindowUpdateFrame]()
          credit.streamId shouldBe 0

          val response = HttpEntity.Chunked(
            ContentTypes.`application/octet-stream`,
            Source(List(HttpEntity.Chunk("response"), HttpEntity.LastChunk(trailer = Seq(RawHeader("x-end", "done"))))))
          user.emitResponse(1, HttpResponse(entity = response))
          network.expectDecodedHEADERS(1, endStream = false)
          network.expectDATA(1, endStream = false, ByteString("response"))
          network.expectDecodedHEADERS(1).headers shouldBe Seq(RawHeader("x-end", "done"))
          expectGracefulCompletion()
        })
      "refuse a new stream opened after a client GOAWAY".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendRequest(1, HttpRequest())
          user.expectRequest()

          network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR, ByteString.empty))
          network.expectGOAWAY(1)._2 shouldBe ErrorCode.NO_ERROR

          network.sendRequest(3, HttpRequest())
          network.expectRST_STREAM(3, ErrorCode.REFUSED_STREAM)

          user.emitResponse(1, HttpResponse())
          network.expectDecodedHEADERS(1)
          expectGracefulCompletion()
        })
      "not apply max-connection-age-grace to requests in flight after a client GOAWAY".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = {
            val default = super.settings
            default.withHttp2Settings(
              default.http2Settings.withMaxConnectionAge(Duration.Inf).withMaxConnectionAgeGrace(100.millis))
          }

          network.sendRequest(1, HttpRequest())
          user.expectRequest()

          network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR, ByteString.empty))
          network.expectGOAWAY(1)._2 shouldBe ErrorCode.NO_ERROR

          // well past the grace period, the request in flight can still be answered
          network.expectNoBytes(400.millis)
          user.emitResponse(1, HttpResponse())
          network.expectDecodedHEADERS(1).status shouldBe StatusCodes.OK
          expectGracefulCompletion()
        })
      "still apply max-connection-age and its grace period after a client GOAWAY".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = {
            val default = super.settings
            default.withHttp2Settings(
              default.http2Settings.withMaxConnectionAge(1.second).withMaxConnectionAgeGrace(100.millis))
          }

          network.sendRequest(1, HttpRequest())
          user.expectRequest()

          network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR, ByteString.empty))
          network.expectGOAWAY(1)._2 shouldBe ErrorCode.NO_ERROR

          // the request is never answered, so the connection is closed without a second GOAWAY
          network.expectComplete()
        })
      "apply the deadline of a termination that follows a client GOAWAY".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendRequest(1, HttpRequest())
          user.expectRequest()

          network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR, ByteString.empty))
          network.expectGOAWAY(1)._2 shouldBe ErrorCode.NO_ERROR

          // the request is never answered, so the connection is closed at the deadline without a second GOAWAY
          val terminated = serverTerminator.terminate(100.millis)
          network.expectComplete()
          terminated.futureValue
        })
      "ignore a repeated client GOAWAY without sending a second GOAWAY".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendRequest(1, HttpRequest())
          user.expectRequest()

          network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR, ByteString.empty))
          network.expectGOAWAY(1)._2 shouldBe ErrorCode.NO_ERROR

          network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR, ByteString.empty))
          network.expectNoBytes(100.millis)

          user.emitResponse(1, HttpResponse())
          network.expectDecodedHEADERS(1).status shouldBe StatusCodes.OK
          expectGracefulCompletion()
        })
      "keep the deadline of a termination in progress when a client GOAWAY arrives".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendRequest(1, HttpRequest())
          user.expectRequest()

          val terminated = serverTerminator.terminate(300.millis)
          network.expectGOAWAY(1)._2 shouldBe ErrorCode.NO_ERROR

          // the request is never answered, so only the deadline of the termination closes the connection
          network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR, ByteString.empty))
          network.expectComplete()
          terminated.futureValue
        })
      "also drain when a client sends a non-NO_ERROR GOAWAY".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendRequest(1, HttpRequest())
          user.expectRequest()

          network.sendFrame(GoAwayFrame(0, ErrorCode.PROTOCOL_ERROR, ByteString.empty))
          network.expectGOAWAY(1)._2 shouldBe ErrorCode.NO_ERROR

          network.sendRequest(3, HttpRequest())
          network.expectRST_STREAM(3, ErrorCode.REFUSED_STREAM)

          user.emitResponse(1, HttpResponse(entity = HttpEntity.Empty))
          network.expectDecodedHEADERS(1).status shouldBe StatusCodes.OK
          expectGracefulCompletion()
        })
      "close when the last request whose entity was cancelled is answered during graceful shutdown".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendRequestHEADERS(1, HttpRequest(), endStream = false)
          val request = user.expectRequest()
          val entityData = ByteStringSinkProbe(request.entity.dataBytes)
          network.sendDATA(1, endStream = false, ByteString("abc"))
          entityData.expectUtf8EncodedString("abc")
          network.expectWindowUpdate()
          network.expectWindowUpdate()

          val terminated = serverTerminator.terminate(1.minute)
          network.expectGOAWAY(1)
          entityData.cancel()
          // the request is still waiting for its response
          terminated.isCompleted shouldBe false
          user.emitResponse(1, HttpResponse())
          network.expectDecodedHEADERS(1)
          network.expectRST_STREAM(1, ErrorCode.NO_ERROR)
          network.expectComplete()
          terminated.futureValue
        })
      "keep draining other requests when a request entity is cancelled".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendRequestHEADERS(1, HttpRequest(), endStream = false)
          val request = user.expectRequest()
          val entityData = ByteStringSinkProbe(request.entity.dataBytes)
          network.sendDATA(1, endStream = false, ByteString("abc"))
          entityData.expectUtf8EncodedString("abc")
          network.expectWindowUpdate()
          network.expectWindowUpdate()
          network.sendRequest(3, HttpRequest())
          user.expectRequest()

          val terminated = serverTerminator.terminate(1.minute)
          network.expectGOAWAY(3)
          entityData.cancel()
          user.emitResponse(1, HttpResponse())
          network.expectDecodedHEADERS(1)
          network.expectRST_STREAM(1, ErrorCode.NO_ERROR)
          terminated.isCompleted shouldBe false

          user.emitResponse(3, HttpResponse())
          network.expectDecodedHEADERS(3)
          network.expectComplete()
          terminated.futureValue
        })
      "restore connection credit, padding included, for padded DATA on a stream refused during graceful shutdown"
        .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
          // Set a target just above twice the initial window so the existing batch policy runs on the first frame.
          private def initialWindow = Http2Protocol.InitialWindowSize
          private def targetWindow = 2 * initialWindow + 32
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(targetWindow)
              .withIncomingStreamLevelBufferSize(targetWindow))

          network.sendRequest(1, HttpRequest())
          user.expectRequest()

          val terminated = serverTerminator.terminate(1.minute)
          network.expectGOAWAY(1)

          // A request the client sent before it saw the GOAWAY: refused, both for its HEADERS and its DATA.
          network.sendRequestHEADERS(3, HttpRequest(method = HttpMethods.POST), endStream = false)
          network.expectRST_STREAM(3, ErrorCode.REFUSED_STREAM)
          network.sendFrame(FrameType.DATA, Flags.PADDED, 3, ByteString(2) ++ ByteString("data") ++ ByteString(0, 0))
          network.expectRST_STREAM(3, ErrorCode.REFUSED_STREAM)

          // Only connection-level credit comes back, covering the Pad Length field, the payload and the padding.
          val returnedCredit = targetWindow - initialWindow + 7
          network.expect[WindowUpdateFrame]() shouldBe WindowUpdateFrame(0, returnedCredit)

          user.emitResponse(1, HttpResponse())
          network.expectDecodedHEADERS(1)
          network.expectComplete()
          terminated.futureValue
        })
      "fail the connection with FLOW_CONTROL_ERROR when DATA on a refused stream exceeds the connection window"
        .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withMaxFrameSize(1024 * 1024))

          network.sendRequest(1, HttpRequest())
          user.expectRequest()

          serverTerminator.terminate(1.minute)
          network.expectGOAWAY(1)

          // No connection credit has been granted beyond the initial window yet.
          // Sent as a raw frame, since the test side's window tracking would reject it.
          network.sendFrame(FrameType.DATA, ByteFlag.Zero, 3,
            ByteString(new Array[Byte](Http2Protocol.InitialWindowSize + 1)))
          // The connection error closes the connection, so the refused stream is not reset on its own.
          network.expectGOAWAY(1)._2 shouldBe ErrorCode.FLOW_CONTROL_ERROR
          network.expectComplete()
        })
      "fail the connection when a connection error closes the last stream during graceful shutdown"
        .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withMaxFrameSize(1024 * 1024))

          network.sendRequestHEADERS(1, HttpRequest(method = HttpMethods.POST), endStream = false)
          user.expectRequest()

          serverTerminator.terminate(1.minute)
          network.expectGOAWAY(1)

          // The error closes the only stream that was left to drain. That must not complete the graceful shutdown:
          // the peer still has to get the GOAWAY that carries the error.
          // Sent as a raw frame, since the test side's window tracking would reject it.
          network.sendFrame(FrameType.DATA, ByteFlag.Zero, 1,
            ByteString(new Array[Byte](Http2Protocol.InitialWindowSize + 1)))
          network.expectGOAWAY(1)._2 shouldBe ErrorCode.FLOW_CONTROL_ERROR
          network.expectComplete()
        })
      "immediately shutdown when no requests are pending".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          val terminated = serverTerminator.terminate(1.minute)
          network.expectGOAWAY()
          network.expectComplete()
          terminated.futureValue
        })
      "close after current requests have been processed (while request data was outstanding)".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendRequestHEADERS(1, HttpRequest(), endStream = false)
          val req = user.expectRequest()
          val p = ByteStringSinkProbe(req.entity.dataBytes)
          network.sendDATA(1, endStream = false, ByteString("abc"))
          p.expectUtf8EncodedString("abc")

          // now terminate
          val terminated = serverTerminator.terminate(1.minute)
          network.expectWindowUpdate()
          network.expectWindowUpdate()
          network.expectGOAWAY(1)
          network.sendDATA(1, endStream = true, ByteString("def"))
          p.expectUtf8EncodedString("def")
          p.expectComplete()

          user.emitResponse(1, HttpResponse())
          network.expectDecodedHEADERS(1)

          network.expectComplete()
          terminated.futureValue
        })
      "close after current requests have been processed (when response was outstanding)".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendRequest(1, HttpRequest())
          user.expectRequest()
          val terminated = serverTerminator.terminate(1.minute)
          network.expectGOAWAY(1)
          user.emitResponse(1, HttpResponse())
          network.expectDecodedHEADERS(1)

          network.expectComplete()
          terminated.futureValue
        })
      "send RST_STREAM for a stream error on the last open stream before closing".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendRequest(1, HttpRequest())
          user.expectRequest()
          val dataStream = TestPublisher.probe[ByteString]()
          user.emitResponse(1,
            HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
              Source.fromPublisher(dataStream))))
          network.expectDecodedHEADERS(1, endStream = false)
          val terminated = serverTerminator.terminate(1.minute)
          network.expectGOAWAY(1)

          // Resetting the last open stream is what allows the connection to close, so the RST_STREAM has to be
          // handed to the multiplexer before the stream is closed. The increment takes the window of the stream above
          // 2^31-1, which is a stream error.
          network.sendFrame(WindowUpdateFrame(1, Int.MaxValue))
          network.expectRST_STREAM(1, ErrorCode.FLOW_CONTROL_ERROR)
          dataStream.expectCancellation()

          network.expectComplete()
          terminated.futureValue
        })
      "close after current requests have been processed (while response data was outstanding)".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendRequest(1, HttpRequest())
          user.expectRequest()

          val dataStream = TestPublisher.probe[ByteString]()
          user.emitResponse(1,
            HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
              Source.fromPublisher(dataStream))))
          network.expectDecodedHEADERS(1, endStream = false)
          dataStream.sendNext(ByteString("abc"))
          network.expectDATA(1, endStream = false, ByteString("abc"))

          val terminated = serverTerminator.terminate(1.minute)
          network.expectGOAWAY(1)
          dataStream.sendNext(ByteString("def"))
          network.expectDATA(1, endStream = false, ByteString("def"))
          dataStream.sendComplete()
          network.expectDATA(1, endStream = true, ByteString.empty)

          network.expectComplete()
          terminated.futureValue
        })
      for (withTrailer <- Seq(false, true)) {
        s"drain a flow-control-blocked response before completing local graceful shutdown (trailer=$withTrailer)".inAssertAllStagesStopped(
          new TestSetup(Setting(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, 8)) with RequestResponseProbes {
            // The probe tracks stream windows from the default initial window size, so tell it about the 8-byte window
            // as well, which lets it detect the server sending past its stream credit.
            network.updateFromServerWindows(1, _ => 8)
            network.sendRequest(1, HttpRequest())
            user.expectRequest()
            network.sendRequest(3, HttpRequest())
            user.expectRequest()

            val body = ByteString("abcdefghijklmnop")
            val response = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, body))
            user.emitResponse(1,
              if (withTrailer)
                response.addAttribute(AttributeKeys.trailer, Trailer(RawHeader("x-result", "complete")))
              else response)
            network.expectDecodedHEADERS(1, endStream = false)

            val first = network.expectDATA(1, endStream = false, numBytes = 8)
            first shouldBe body.take(8)

            val terminated = serverTerminator.terminate(1.minute)
            network.expectGOAWAY(3)
            // Another accepted stream can finish while the first waits for more stream-level credit.
            user.emitResponse(3, HttpResponse())
            network.expectDecodedHEADERS(3, endStream = true)
            // Smoke check only: the positive DATA/trailer and completion assertions below establish the result.
            network.expectNoBytes(100.millis)
            terminated.isCompleted shouldBe false

            network.sendWINDOW_UPDATE(1, 8)
            val rest = network.expectDATA(1, endStream = !withTrailer, numBytes = 8)
            first ++ rest shouldBe body
            if (withTrailer)
              network.expectDecodedResponseHEADERSPairs(1, endStream = true) shouldEqual
              Seq("x-result" -> "complete")
            network.expectComplete()
            terminated.futureValue
          })
      }
      "refuse late incoming requests".inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        network.sendRequest(1, HttpRequest())
        user.expectRequest()

        // now terminate
        val terminated = serverTerminator.terminate(1.minute)
        network.expectGOAWAY(1)

        // send another request
        network.sendRequest(3, HttpRequest())
        network.expectRST_STREAM(3, ErrorCode.REFUSED_STREAM)

        // no complete work on connection
        user.emitResponse(1, HttpResponse())
        network.expectDecodedHEADERS(1)

        network.expectComplete()
        terminated.futureValue
      })
      "finally close after deadline".inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
        network.sendRequest(1, HttpRequest())
        user.expectRequest()

        // now terminate
        val terminated = serverTerminator.terminate(10.millis)
        network.expectGOAWAY(1)

        network.expectComplete()
        terminated.futureValue
      })
      "finally close after deadline (while closing request stream)".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          network.sendRequestHEADERS(1, HttpRequest(), endStream = false)
          val req = user.expectRequest()
          val p = ByteStringSinkProbe(req.entity.dataBytes)
          network.sendDATA(1, endStream = false, ByteString("abc"))
          p.expectUtf8EncodedString("abc")

          // now terminate
          val terminated = serverTerminator.terminate(10.millis)
          network.expectWindowUpdate()
          network.expectWindowUpdate()
          network.expectGOAWAY(1)

          network.expectComplete()
          val error = p.expectError()
          error shouldBe an[IllegalStateException]
          error.getMessage shouldBe Http2StreamHandling.ConnectionWasAbortedException.getMessage
          error.getCause shouldBe a[TimeoutException]
          terminated.futureValue
        })
      for (streamCount <- List(1, 2)) {
        s"cancel all active response streams when the shutdown deadline expires (streams=$streamCount)"
          .inAssertAllStagesStopped(new TestSetup with RequestResponseProbes {
            val responses = List(1 -> ByteString("abc"), 3 -> ByteString("def")).take(streamCount)
            val producers = responses.map { case (streamId, firstChunk) =>
              network.sendRequest(streamId, Get("https://example.test/status"))
              user.expectRequest()

              val producer = TestPublisher.probe[ByteString]()
              user.emitResponse(streamId,
                HttpResponse(
                  entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(producer))))
              network.expectDecodedHEADERS(streamId, endStream = false)
              producer.sendNext(firstChunk)
              network.expectDATA(streamId, endStream = false, firstChunk)
              producer
            }

            // Request GOAWAY before starting the short deadline so it can be sent even if this test thread is delayed.
            network.toNet.request(1)
            val terminated = serverTerminator.terminate(10.millis)
            network.expectGOAWAY(responses.last._1)._2 shouldBe ErrorCode.NO_ERROR
            network.expectComplete()
            producers.foreach(_.expectCancellationWithCause[TimeoutException]())
            terminated.futureValue
          })
      }
    }
    "support max-connection-age" should {
      "send GOAWAY and close the connection when the age expires and no requests are in flight".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = {
            val default = super.settings
            default.withHttp2Settings(
              default.http2Settings.withMaxConnectionAge(1.second).withMaxConnectionAgeJitter(0))
          }

          // with jitter disabled no GOAWAY is sent before the configured age: checked for 700 of the 1000 ms,
          // the rest is left as a margin for timer scheduling
          network.expectNoBytes(700.millis)
          val (_, errorCode) = network.expectGOAWAY()
          errorCode should ===(ErrorCode.NO_ERROR)
          network.expectComplete()
        })
      "let requests in flight complete and refuse new streams when the age expires".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = {
            val default = super.settings
            default.withHttp2Settings(default.http2Settings.withMaxConnectionAge(500.millis))
          }

          network.sendRequest(1, HttpRequest())
          user.expectRequest()

          val (_, errorCode) = network.expectGOAWAY(1)
          errorCode should ===(ErrorCode.NO_ERROR)

          // a stream opened after the GOAWAY was sent is refused, the client is expected
          // to retry it on a new connection
          network.sendRequest(3, HttpRequest())
          network.expectRST_STREAM(3, ErrorCode.REFUSED_STREAM)

          // the request that was in flight when the age expired completes normally
          user.emitResponse(1, HttpResponse())
          network.expectDecodedHEADERS(1)

          network.expectComplete()
        })
      "close the connection when the grace period expires while requests are still in flight".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = {
            val default = super.settings
            default.withHttp2Settings(
              default.http2Settings.withMaxConnectionAge(500.millis).withMaxConnectionAgeGrace(300.millis))
          }

          network.sendRequest(1, HttpRequest())
          user.expectRequest()

          val (_, errorCode) = network.expectGOAWAY(1)
          errorCode should ===(ErrorCode.NO_ERROR)

          // the request in flight is never completed, the connection stays open until the grace period expires
          network.expectNoBytes(100.millis)
          network.expectComplete()
        })
      "close within the deadline of a later server binding termination while draining after the age expired".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = {
            val default = super.settings
            default.withHttp2Settings(
              default.http2Settings.withMaxConnectionAge(500.millis).withMaxConnectionAgeJitter(0))
          }

          network.sendRequest(1, HttpRequest())
          user.expectRequest()

          val (_, errorCode) = network.expectGOAWAY(1)
          errorCode should ===(ErrorCode.NO_ERROR)

          // the default grace period is much longer than the deadline of the termination, which must win
          val terminated = serverTerminator.terminate(10.millis)
          network.expectComplete()
          terminated.futureValue
        })
      "close within the deadline of a later server binding termination while draining with an infinite grace period".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = {
            val default = super.settings
            default.withHttp2Settings(
              default.http2Settings.withMaxConnectionAge(500.millis).withMaxConnectionAgeJitter(0)
                .withMaxConnectionAgeGrace(Duration.Inf))
          }

          network.sendRequest(1, HttpRequest())
          user.expectRequest()

          val (_, errorCode) = network.expectGOAWAY(1)
          errorCode should ===(ErrorCode.NO_ERROR)

          // with an infinite grace period no forced close is scheduled, the connection waits for the request in flight
          network.expectNoBytes(300.millis)

          // so the deadline of a later termination always wins
          val terminated = serverTerminator.terminate(10.millis)
          network.expectComplete()
          terminated.futureValue
        })
      "keep the remaining grace period when a later server binding termination has a later deadline".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = {
            val default = super.settings
            default.withHttp2Settings(
              default.http2Settings.withMaxConnectionAge(500.millis).withMaxConnectionAgeJitter(0)
                .withMaxConnectionAgeGrace(300.millis))
          }

          network.sendRequest(1, HttpRequest())
          user.expectRequest()

          val (_, errorCode) = network.expectGOAWAY(1)
          errorCode should ===(ErrorCode.NO_ERROR)

          val terminated = serverTerminator.terminate(1.minute)
          network.expectNoBytes(100.millis)
          network.expectComplete()
          terminated.futureValue
        })
      "not shorten a server binding termination in progress when the age expires".inAssertAllStagesStopped(
        new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = {
            val default = super.settings
            default.withHttp2Settings(
              default.http2Settings.withMaxConnectionAge(300.millis).withMaxConnectionAgeJitter(0)
                .withMaxConnectionAgeGrace(100.millis))
          }

          network.sendRequest(1, HttpRequest())
          user.expectRequest()

          val terminated = serverTerminator.terminate(2.seconds)
          val (_, errorCode) = network.expectGOAWAY(1)
          errorCode should ===(ErrorCode.NO_ERROR)

          // the age expires while the termination is in progress, its grace period must not apply
          network.expectNoBytes(700.millis)
          network.expectComplete()
          terminated.futureValue
        })
    }
  }

}
