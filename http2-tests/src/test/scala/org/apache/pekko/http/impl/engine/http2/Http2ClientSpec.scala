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

import java.io.IOException
import java.net.InetSocketAddress
import javax.net.ssl.SSLContext

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.ActorSystem
import pekko.event.Logging
import pekko.http.impl.engine.http2.FrameEvent._
import pekko.http.impl.engine.http2.Http2Protocol.ErrorCode
import pekko.http.impl.engine.http2.Http2Protocol.Flags
import pekko.http.impl.engine.http2.Http2Protocol.FrameType
import pekko.http.impl.engine.http2.Http2Protocol.SettingIdentifier
import pekko.http.impl.engine.http2.framing.FrameRenderer
import pekko.http.impl.engine.parsing.HttpHeaderParser
import pekko.http.impl.engine.rendering.DateHeaderRendering
import pekko.http.impl.engine.server.HttpAttributes
import pekko.http.impl.engine.ws.ByteStringSinkProbe
import pekko.http.impl.util.LogByteStringTools
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.ClientTransport
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.client.RequestBuilding.Get
import pekko.http.scaladsl.client.RequestBuilding.Post
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.HttpEntity.Chunk
import pekko.http.scaladsl.model.HttpEntity.ChunkStreamPart
import pekko.http.scaladsl.model.HttpEntity.Chunked
import pekko.http.scaladsl.model.HttpEntity.LastChunk
import pekko.http.scaladsl.model.HttpMethods.GET
import pekko.http.scaladsl.model.headers.{
  `Access-Control-Allow-Origin`,
  `Cache-Control`,
  `Content-Length`,
  `Content-Type`,
  Expect,
  `Raw-Request-URI`,
  RawHeader
}
import pekko.http.scaladsl.model.headers.CacheDirectives._
import pekko.http.scaladsl.model.http2.{
  GoAwayExcludedStreamException,
  LocallyResetStreamException,
  PeerClosedStreamException
}
import pekko.http.scaladsl.server.Directives.{ complete, conditional, get }
import pekko.http.scaladsl.server.Route
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, Http2ClientSettings, ServerSettings }
import pekko.stream.Attributes
import pekko.stream.Attributes.LogLevels
import pekko.stream.OverflowStrategy
import pekko.stream.SubscriptionWithCancelException
import pekko.stream.scaladsl.BidiFlow
import pekko.stream.scaladsl.Flow
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.stream.scaladsl.Tcp
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.scaladsl.StreamTestKit
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit.EventFilter
import pekko.testkit.TestDuration
import pekko.testkit.TestProbe
import pekko.util.ByteString

import org.scalatest.concurrent.Eventually
import org.scalatest.concurrent.PatienceConfiguration.{ Interval, Timeout }

/**
 * This tests the http2 client protocol logic.
 *
 * Tests typically:
 * * provide outgoing application-level requests
 * * if applicable: validate the constructed outgoing frames
 * * if applicable: provide response frames
 * * validate the produced application-level responses
 */
class Http2ClientSpec extends PekkoSpecWithMaterializer("""
    pekko.http.client.http2.log-frames = on
    pekko.http.client.http2.completion-timeout = 500ms
  """)
    with Eventually {

  override implicit val patience: PatienceConfig = PatienceConfig(5.seconds, 5.seconds)
  override def failOnSevereMessages: Boolean = true

  "The Http/2 client implementation" should {
    "retain the caller association on a bodyless 304 from a real conditional HTTP/2 route" in
    StreamTestKit.assertAllStagesStopped {
      val tag = headers.ETag("asset-v1")
      val route = get {
        conditional(tag.etag) {
          complete(HttpResponse(entity = HttpEntity("ordinary representation")))
        }
      }
      val server = Http2Blueprint.handleWithStreamIdHeader(1)(Route.toFunction(route)(system))(system.dispatcher)
        .join(Http2Blueprint.serverStack(ServerSettings(system), system.log,
          telemetry = NoOpTelemetry, dateHeaderRendering = DateHeaderRendering()(system)))
      val client = Http2Blueprint.clientStack(ClientConnectionSettings(system), system.log, NoOpTelemetry)

      val associationKey = AttributeKey[SimpleRequestResponseAttribute[String]]("conditional-route-caller")
      val association = SimpleRequestResponseAttribute("ordinary-304")
      val request = Get("http://cache.example.test/asset")
        .addHeader(headers.`If-None-Match`(headers.EntityTagRange(tag.etag)))
        .addAttribute(associationKey, association)
      // Keep the request source open while awaiting the first response.
      val (requestCompletion, responseFuture) = Source.single(request)
        .concatMat(Source.maybe[HttpRequest])(Keep.right)
        .via(client.join(server))
        .toMat(Sink.head)(Keep.both)
        .run()

      try {
        val response = responseFuture.futureValue
        response.status shouldBe StatusCodes.NotModified
        response.header[headers.ETag] shouldBe Some(headers.ETag("asset-v1"))
        response.entity.isKnownEmpty shouldBe true
        response.entity.contentLengthOption shouldBe Some(0L)
        response.attribute(associationKey) shouldBe Some(association)
      } finally {
        requestCompletion.trySuccess(None)
      }
    }

    for {
      interimStatuses <- Seq(Seq.empty[Int], Seq(103), Seq(102, 103), Seq(103, 103), Seq(103, 199))
      finalBody <- Seq(ByteString.empty, ByteString("final response"))
    } {
      s"retain the final response after ordinary interim statuses ${interimStatuses.mkString(",")} with ${finalBody.length} bytes" in
      StreamTestKit.assertAllStagesStopped {
        val setup = new TestSetup with NetProbes
        try {
          setup.user.emitRequest(Get("https://www.example.com/"))
          setup.network.expectDecodedResponseHEADERSPairs(1)
          interimStatuses.foreach { status =>
            setup.network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", status.toString)))
          }
          setup.network.sendHEADERS(1, endStream = finalBody.isEmpty, Seq(RawHeader(":status", "200")))
          if (finalBody.nonEmpty) setup.network.sendDATA(1, endStream = true, finalBody)
          val response = setup.user.expectResponse()
          response.status shouldBe StatusCodes.OK
          response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe finalBody
        } finally {
          setup.network.fromNet.sendError(new RuntimeException("test cleanup"))
          setup.network.toNet.cancel()
        }
      }
    }

    for (observeHints <- Seq(false, true)) {
      val mode = if (observeHints) " with an Early Hints observer" else ""
      s"retain the final response after 100 Continue for a POST with Expect${mode}" in
      StreamTestKit.assertAllStagesStopped {
        val setup = new TestSetup with NetProbes
        val hints = Option.when(observeHints)(TestSubscriber.probe[EarlyHints]())
        val observer = hints.map(probe =>
          EarlyHintsObserver.source(2)
            .toMat(Sink.fromSubscriber(probe))(Keep.left).run())
        try {
          val requestBody = ByteString("request body")
          val request =
            Post("https://www.example.com/", HttpEntity(ContentTypes.`application/octet-stream`, requestBody))
              .withHeaders(Expect.`100-continue`)
          val observedRequest = observer.fold(request)(request.addAttribute(EarlyHintsObserver.attributeKey, _))
          setup.user.emitRequest(observedRequest)
          setup.network.expectDecodedResponseHEADERSPairs(1, endStream = false) should
          contain("expect" -> "100-continue")
          setup.network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "100")))
          setup.network.expectDATA(1, endStream = true, requestBody)
          val finalBody = ByteString("final response")
          setup.network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "200")))
          setup.network.sendDATA(1, endStream = true, finalBody)
          val response = setup.user.expectResponse()
          response.status shouldBe StatusCodes.OK
          response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe finalBody
          observer.foreach(_.complete())
          hints.foreach(_.request(1).expectComplete())
        } finally {
          hints.foreach(_.cancel())
          setup.network.fromNet.sendError(new RuntimeException("test cleanup"))
          setup.network.toNet.cancel()
        }
      }
    }

    "round-trip ordinary initial fields through both HTTP/2 stacks" in
    StreamTestKit.assertAllStagesStopped {
      import pekko.http.scaladsl.settings.ServerSettings

      val requestSeen = Promise[HttpRequest]()
      val handler = Http2Blueprint.handleWithStreamIdHeader(1) { request =>
        requestSeen.success(request)
        Future.successful(HttpResponse().addHeader(RawHeader("x-end-to-end", "from-server")))
      }(system.dispatcher)
      val server = handler.join(Http2Blueprint.serverStack(ServerSettings(system), system.log,
        telemetry = NoOpTelemetry, dateHeaderRendering = DateHeaderRendering()(system)))
      val client = Http2Blueprint.clientStack(ClientConnectionSettings(system), system.log, NoOpTelemetry)

      val request = Get("http://www.example.com/ordinary").addHeader(RawHeader("x-end-to-end", "from-client"))
      // Keep the request source open while awaiting the response.
      val (requestCompletion, responseFuture) = Source.single(request)
        .concatMat(Source.maybe[HttpRequest])(Keep.right)
        .via(client.join(server))
        .toMat(Sink.head)(Keep.both)
        .run()

      try {
        // The stock parsers require the pseudo-header fields to precede these ordinary fields.
        val response = responseFuture.futureValue
        response.status shouldBe StatusCodes.OK
        response.headers.find(_.is("x-end-to-end")).map(_.value) shouldBe Some("from-server")
        val receivedRequest = requestSeen.future.futureValue
        receivedRequest.method shouldBe GET
        receivedRequest.uri shouldBe Uri("http://www.example.com/ordinary")
        receivedRequest.headers.find(_.is("x-end-to-end")).map(_.value) shouldBe Some("from-client")
      } finally {
        requestCompletion.trySuccess(None)
      }
    }

    "retain uploads and sibling responses after ordinary interim statuses" in
    StreamTestKit.assertAllStagesStopped {
      val setup = new TestSetup with NetProbes
      val upload = TestPublisher.probe[ByteString]()
      try {
        setup.user.emitRequest(HttpRequest(method = HttpMethods.POST, uri = "https://www.example.com/",
          entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
        setup.network.expectDecodedResponseHEADERSPairs(1, endStream = false)
        setup.user.emitRequest(Get("https://www.example.com/sibling"))
        setup.network.expectDecodedResponseHEADERSPairs(3)
        setup.network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "103")))
        setup.network.sendHEADERS(3, endStream = false, Seq(RawHeader(":status", "102")))
        upload.sendNext(ByteString("request body"))
        setup.network.expectDATA(1, endStream = false, ByteString("request body"))
        setup.network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "201")))
        setup.user.expectResponse().status shouldBe StatusCodes.Created
        upload.sendComplete()
        setup.network.expectDATA(1, endStream = true, ByteString.empty)
        setup.network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "200")))
        setup.network.sendDATA(1, endStream = true, ByteString("final body"))
        val response = setup.user.expectResponse()
        response.status shouldBe StatusCodes.OK
        response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe ByteString("final body")
      } finally {
        setup.network.fromNet.sendError(new RuntimeException("test cleanup"))
        setup.network.toNet.cancel()
      }
    }

    for (endStream <- Seq(false, true)) {
      s"account for padding-only DATA on a zero-length 200 response (END_STREAM = $endStream)".inAssertAllStagesStopped(
        new TestSetup(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)) with NetProbes {
          private def initialWindow = Http2Protocol.InitialWindowSize
          private def targetWindow = 2 * initialWindow + 32
          override def settings: ClientConnectionSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(targetWindow)
              .withIncomingStreamLevelBufferSize(targetWindow))

          user.emitRequest(Get("https://www.example.com/"))
          network.expect[HeadersFrame]().streamId shouldBe 1
          network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "200"), RawHeader("content-length", "0")))
          val response = user.expectResponse()
          response.status shouldBe StatusCodes.OK
          response.entity shouldBe HttpEntity.Empty

          network.sendFrame(FrameType.DATA, Flags.PADDED | Flags.END_STREAM.ifSet(endStream), 1, ByteString(2, 0, 0))
          val returnedCredit = targetWindow - initialWindow + 3
          if (endStream) network.expect[WindowUpdateFrame]() shouldBe WindowUpdateFrame(0, returnedCredit)
          else {
            val updates = Seq(network.expect[WindowUpdateFrame](), network.expect[WindowUpdateFrame]())
            updates should contain theSameElementsAs Seq(WindowUpdateFrame(0, returnedCredit),
              WindowUpdateFrame(1, returnedCredit))
            network.sendDATA(1, endStream = true, ByteString.empty)
          }

          user.emitRequest(Get("https://www.example.com/next"))
          network.expect[HeadersFrame]().streamId shouldBe 3
          network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "200")))
          user.expectResponse().status shouldBe StatusCodes.OK
        })
    }

    "notify Scala and Java observers before final responses without mixing request streams" in
    StreamTestKit.assertAllStagesStopped {
      val setup = new TestSetup with NetProbes
      val firstHints = TestSubscriber.probe[EarlyHints]()
      val secondHints = TestSubscriber.probe[pekko.http.javadsl.model.EarlyHints]()
      val firstObserver = EarlyHintsObserver.source(4).toMat(Sink.fromSubscriber(firstHints))(Keep.left).run()
      val secondObserver = pekko.http.javadsl.model.EarlyHintsObserver.createSource(4).asScala
        .toMat(Sink.fromSubscriber(secondHints))(Keep.left).run()
      val key = EarlyHintsObserver.attributeKey
      val requestId = AttributeKey[SimpleRequestResponseAttribute[Int]]("early-hints-request-id")
      val firstLink = "</one.css>; rel=preload"
      val secondLink = "</two.js>; rel=preload"
      val thirdLink = "</three.css>; rel=preload"
      val relatedLink = "</related.js>; rel=preload"
      val finalLink = "</final.css>; rel=preload"
      def sendHint(streamId: Int, link: String): Unit =
        setup.network.sendHEADERS(streamId, endStream = false,
          Seq(RawHeader(":status", "103"), RawHeader("link", link)))

      try {
        setup.user.responseIn.request(2)
        setup.user.emitRequest(Get("https://www.example.com/one")
          .addAttribute(requestId, SimpleRequestResponseAttribute(1)).addAttribute(key, firstObserver))
        setup.network.expectDecodedResponseHEADERSPairs(1)
        setup.user.emitRequest(Get("https://www.example.com/two")
          .addAttribute(requestId, SimpleRequestResponseAttribute(2))
          .addAttribute(pekko.http.javadsl.model.EarlyHintsObserver.getAttributeKey, secondObserver))
        setup.network.expectDecodedResponseHEADERSPairs(3)

        setup.network.sendHEADERS(1, endStream = false,
          Seq(RawHeader(":status", "103"),
            RawHeader("link", firstLink), `Content-Type`(ContentTypes.`text/plain(UTF-8)`),
            RawHeader("link", relatedLink)))
        sendHint(3, secondLink)
        sendHint(1, thirdLink)
        sendHint(1, thirdLink)
        firstHints.request(3)
        val firstHint = firstHints.expectNext().headers
        firstHint.map(_.lowercaseName) shouldBe Seq("link", "content-type", "link")
        firstHint.head.value shouldBe firstLink
        firstHint(1) shouldBe `Content-Type`(ContentTypes.`text/plain(UTF-8)`)
        firstHint(2).value shouldBe relatedLink
        firstHints.expectNext().headers.map(_.value) shouldBe Seq(thirdLink)
        firstHints.expectNext().headers.map(_.value) shouldBe Seq(thirdLink)
        secondHints.request(1)
        val javaHeaders = secondHints.expectNext().getHeaders
        javaHeaders.size shouldBe 1
        javaHeaders.get(0).value() shouldBe secondLink

        val body = ByteString("final response")
        setup.network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "201")))
        setup.network.sendHEADERS(1, endStream = false,
          Seq(RawHeader(":status", "200"),
            `Content-Type`(ContentTypes.`application/octet-stream`), RawHeader("link", finalLink)))
        setup.network.sendDATA(1, endStream = true, body)
        val second = setup.user.responseIn.expectNext()
        second.status shouldBe StatusCodes.Created
        second.attribute(requestId) shouldBe Some(SimpleRequestResponseAttribute(2))
        second.attribute(key) shouldBe None
        secondHints.expectComplete()
        val first = setup.user.responseIn.expectNext()
        first.status shouldBe StatusCodes.OK
        first.attribute(requestId) shouldBe Some(SimpleRequestResponseAttribute(1))
        first.attribute(key) shouldBe None
        first.headers.filter(_.is("link")).map(_.value) shouldBe Seq(finalLink)
        first.entity.contentType shouldBe ContentTypes.`application/octet-stream`
        first.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe body
      } finally {
        firstHints.cancel()
        secondHints.cancel()
        setup.network.fromNet.sendError(new RuntimeException("test cleanup"))
        setup.network.toNet.cancel()
      }
    }

    def withEarlyHintsTcp(
        check: (NetworkSide, UserSide, TestSubscriber.Probe[EarlyHints], EarlyHintsObserver) => Unit): Unit =
      StreamTestKit.assertAllStagesStopped {
        val frames = Http2FrameProbe()
        val network = new NetworkSide(TestPublisher.probe[ByteString](), frames.plainDataProbe, frames)
        val peer = Flow.fromSinkAndSource(network.sink, Source.fromPublisher(network.fromNet))
        val binding = Tcp(system).bindAndHandle(peer, "127.0.0.1", 0).futureValue

        val hints = TestSubscriber.probe[EarlyHints]()
        val observer = EarlyHintsObserver.source(2).toMat(Sink.fromSubscriber(hints))(Keep.left).run()
        val requests = TestPublisher.probe[HttpRequest]()
        val responses = TestSubscriber.probe[HttpResponse]()
        val remote = binding.localAddress
        val client = Http().connectionTo(remote.getHostString).toPort(remote.getPort).http2WithPriorKnowledge()
        try {
          val connection = Source.fromPublisher(requests).viaMat(client)(Keep.right)
            .toMat(Sink.fromSubscriber(responses))(Keep.left).run()
          val connected = connection.futureValue.remoteAddress
          connected.getHostString shouldBe remote.getHostString
          connected.getPort shouldBe remote.getPort
          network.expectBytes(Http2Protocol.ClientConnectionPreface)
          network.expectSETTINGS()
          network.sendFrame(SettingsFrame(Nil))
          network.sendFrame(SettingsAckFrame(Nil))
          network.expectSettingsAck()

          check(network, new UserSide(requests, responses), hints, observer)
          network.fromNet.sendComplete()
          network.plainDataProbe.expectComplete()
        } finally {
          try network.fromNet.sendComplete()
          finally {
            try hints.cancel()
            finally {
              try responses.cancel()
              finally {
                try network.plainDataProbe.cancel()
                finally binding.unbind().futureValue
              }
            }
          }
        }
      }

    "deliver two Early Hints before the final response over TCP" in {
      withEarlyHintsTcp { (network, user, hints, observer) =>
        hints.request(3)
        user.responseIn.request(2)
        val streamId = 1
        user.emitRequest(Get("/early-hints").addAttribute(EarlyHintsObserver.attributeKey, observer))
        val requestFields = network.decodeHeaders(network.expectHeaderBlock(streamId)).toMap
        (requestFields should contain).allOf(":method" -> "GET", ":scheme" -> "http", ":path" -> "/early-hints")

        // RFC 9113 section 8.1 allows multiple interim HEADERS before the final response.
        network.sendHEADERS(streamId, endStream = false,
          Seq(RawHeader(":status", "103"), RawHeader("link", "</first.css>; rel=preload")))
        network.sendHEADERS(streamId, endStream = false,
          Seq(RawHeader(":status", "103"), RawHeader("link", "</second.js>; rel=preload")))
        hints.expectNext().headers.map(h => h.lowercaseName -> h.value) shouldBe
        Seq("link" -> "</first.css>; rel=preload")
        hints.expectNext().headers.map(h => h.lowercaseName -> h.value) shouldBe
        Seq("link" -> "</second.js>; rel=preload")

        // The observer has delivered both hints before the peer is allowed to send any final headers.
        network.sendHEADERS(streamId, endStream = false,
          Seq(RawHeader(":status", "200"), RawHeader("link", "</final.css>; rel=stylesheet")))
        val response = user.responseIn.expectNext()
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.status shouldBe StatusCodes.OK
        response.headers.filter(_.is("link")).map(_.value) shouldBe Seq("</final.css>; rel=stylesheet")
        response.attribute(EarlyHintsObserver.attributeKey) shouldBe None
        hints.expectComplete()

        network.sendDATA(streamId, endStream = true, ByteString("final over TCP"))
        response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe ByteString("final over TCP")
        network.expectWindowUpdate()
        user.requestOut.sendComplete()
        user.responseIn.expectComplete()
      }
    }

    "complete the Early Hints observer when the peer cancels a streaming upload over TCP" in {
      withEarlyHintsTcp { (network, user, hints, observer) =>
        val upload = TestPublisher.probe[ByteString]()
        val entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))
        val link = "</upload.css>; rel=preload"
        hints.request(2)
        user.responseIn.request(1)
        user.emitRequest(Post("/upload", entity).addAttribute(EarlyHintsObserver.attributeKey, observer))
        network.expectDecodedResponseHEADERSPairs(1, endStream = false) should contain(":path" -> "/upload")
        network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "103"), RawHeader("link", link)))
        hints.expectNext().headers.map(h => h.lowercaseName -> h.value) shouldBe Seq("link" -> link)

        // The request is still streaming. Only the stream reset should complete this observer.
        val chunk = ByteString("upload")
        upload.sendNext(chunk)
        network.expectDATA(1, endStream = false, chunk)
        network.sendRST_STREAM(1, ErrorCode.CANCEL)
        upload.expectCancellation()
        user.responseIn.expectNext().status shouldBe StatusCodes.BadGateway
        hints.expectComplete()

        user.responseIn.request(1)
        user.emitRequest(Get("/next"))
        network.expectDecodedResponseHEADERSPairs(3) should contain(":path" -> "/next")
        network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "204")))
        user.responseIn.expectNext().status shouldBe StatusCodes.NoContent
        user.requestOut.sendComplete()
        user.responseIn.expectComplete()
      }
    }

    "complete the Early Hints observer when the peer resets a bodyless GET over TCP without sending GOAWAY" in {
      withEarlyHintsTcp { (network, user, hints, observer) =>
        val link = "</get.css>; rel=preload"
        hints.request(2)
        user.responseIn.request(1)
        user.emitRequest(Get("/early-reset").addAttribute(EarlyHintsObserver.attributeKey, observer))
        network.expectDecodedResponseHEADERSPairs(1, endStream = true) should contain(":path" -> "/early-reset")
        network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "103"), RawHeader("link", link)))
        hints.expectNext().headers.map(h => h.lowercaseName -> h.value) shouldBe Seq("link" -> link)

        // RFC 9113 section 5.1: RST_STREAM is legal in half-closed (local) and must close only stream 1.
        network.sendRST_STREAM(1, ErrorCode.CANCEL)
        user.responseIn.expectNext().status shouldBe StatusCodes.BadGateway
        hints.expectComplete()

        user.responseIn.request(1)
        user.emitRequest(Get("/after-get-reset"))
        network.expectDecodedResponseHEADERSPairs(3, endStream = true) should contain(":path" -> "/after-get-reset")
        network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "204")))
        user.responseIn.expectNext().status shouldBe StatusCodes.NoContent
        user.requestOut.sendComplete()
        user.responseIn.expectComplete()
      }
    }

    "deliver consecutive Early Hints and final response when auto-fusing is disabled" in {
      val unfusedConfig =
        com.typesafe.config.ConfigFactory.parseString("pekko.stream.materializer.auto-fusing = off")
          .withFallback(system.settings.config)
      val unfusedSystem = ActorSystem("EarlyHintsAutoFusingOffSpec", unfusedConfig)
      val unfusedMat = pekko.stream.SystemMaterializer(unfusedSystem).materializer
      try {
        val frames = Http2FrameProbe()(unfusedSystem)
        val network = new NetworkSide(TestPublisher.probe[ByteString]()(unfusedSystem), frames.plainDataProbe, frames)
        val peer = Flow.fromSinkAndSource(network.sink, Source.fromPublisher(network.fromNet))
        val binding = Tcp(unfusedSystem).bindAndHandle(peer, "127.0.0.1", 0)(unfusedMat).futureValue

        val hints = TestSubscriber.probe[EarlyHints]()(unfusedSystem)
        val observer = EarlyHintsObserver.source(4).toMat(Sink.fromSubscriber(hints))(Keep.left).run()(unfusedMat)
        val requests = TestPublisher.probe[HttpRequest]()(unfusedSystem)
        val responses = TestSubscriber.probe[HttpResponse]()(unfusedSystem)
        val remote = binding.localAddress
        val client = Http(unfusedSystem).connectionTo(remote.getHostString).toPort(remote.getPort)
          .http2WithPriorKnowledge()
        try {
          val connection = Source.fromPublisher(requests).viaMat(client)(Keep.right)
            .toMat(Sink.fromSubscriber(responses))(Keep.left).run()(unfusedMat)
          connection.futureValue
          network.expectBytes(Http2Protocol.ClientConnectionPreface)
          network.expectSETTINGS()
          network.sendFrame(SettingsFrame(Nil))
          network.sendFrame(SettingsAckFrame(Nil))
          network.expectSettingsAck()

          val user = new UserSide(requests, responses)
          user.responseIn.request(1)
          user.emitRequest(Get("/unfused").addAttribute(EarlyHintsObserver.attributeKey, observer))
          network.expectDecodedResponseHEADERSPairs(1, endStream = true) should contain(":path" -> "/unfused")

          // Push consecutive 103s and final 204 back-to-back across the unfused async boundary.
          network.sendHEADERS(1, endStream = false,
            Seq(RawHeader(":status", "103"), RawHeader("link", "</a.css>; rel=preload")))
          network.sendHEADERS(1, endStream = false,
            Seq(RawHeader(":status", "103"), RawHeader("link", "</b.js>; rel=preload")))
          network.sendHEADERS(1, endStream = true, Seq(RawHeader(":status", "204")))

          user.responseIn.expectNext().status shouldBe StatusCodes.NoContent
          hints.request(3)
          hints.expectNext().headers.map(_.value) shouldBe Seq("</a.css>; rel=preload")
          hints.expectNext().headers.map(_.value) shouldBe Seq("</b.js>; rel=preload")
          hints.expectComplete()

          user.requestOut.sendComplete()
          user.responseIn.expectComplete()
          network.fromNet.sendComplete()
          network.plainDataProbe.expectComplete()
        } finally {
          network.fromNet.sendComplete()
          hints.cancel()
          responses.cancel()
          network.plainDataProbe.cancel()
          binding.unbind().futureValue
        }
      } finally {
        unfusedSystem.terminate().futureValue
      }
    }

    "complete a final response without observer demand and drop excess hints" in
    StreamTestKit.assertAllStagesStopped {
      val setup = new TestSetup with NetProbes
      val hints = TestSubscriber.probe[EarlyHints]()
      val observer = EarlyHintsObserver.source(1).toMat(Sink.fromSubscriber(hints))(Keep.left).run()
      val firstLink = "</first.css>; rel=preload"
      val otherLink = "</other.css>; rel=preload"
      try {
        setup.user.emitRequest(Get("https://www.example.com/slow")
          .addAttribute(EarlyHintsObserver.attributeKey, observer))
        setup.network.expectDecodedResponseHEADERSPairs(1)
        setup.network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "102")))
        setup.network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "103"), RawHeader("link", firstLink)))
        setup.network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "103"), RawHeader("link", otherLink)))
        setup.network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "200")))
        val firstResponse = setup.user.expectResponse()
        firstResponse.status shouldBe StatusCodes.OK

        // No final body bytes have arrived or been requested. The parsed final response alone closes the observer.
        hints.request(2)
        hints.expectNext().headers.map(_.value) shouldBe Seq(firstLink)
        hints.expectComplete()

        setup.network.sendDATA(1, endStream = true, ByteString("normal final body"))
        val firstBody = firstResponse.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue
        firstBody shouldBe ByteString("normal final body")
        // Reading the final entity returns connection flow-control credit before the next request.
        setup.network.expectWindowUpdate()
        observer.complete()

        // Reusing a closed observer remains a nonblocking no-op.
        setup.user.emitRequest(Get("https://www.example.com/closed")
          .addAttribute(EarlyHintsObserver.attributeKey, observer))
        setup.network.expectDecodedResponseHEADERSPairs(3)
        setup.network.sendHEADERS(3, endStream = false, Seq(RawHeader(":status", "103"), RawHeader("link", otherLink)))
        val body = ByteString("not backpressured")
        setup.network.sendHEADERS(3, endStream = false, Seq(RawHeader(":status", "200")))
        setup.network.sendDATA(3, endStream = true, body)
        val response = setup.user.expectResponse()
        response.status shouldBe StatusCodes.OK
        response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe body
      } finally {
        hints.cancel()
        setup.network.fromNet.sendError(new RuntimeException("test cleanup"))
        setup.network.toNet.cancel()
      }
    }

    "fail the connection for a malformed 103 without offering it to the observer" in
    StreamTestKit.assertAllStagesStopped {
      val setup = new TestSetup with NetProbes
      val hints = TestSubscriber.probe[EarlyHints]()
      val observer = EarlyHintsObserver.source(1).toMat(Sink.fromSubscriber(hints))(Keep.left).run()
      try {
        hints.request(1)
        setup.user.emitRequest(Get("https://www.example.com/malformed")
          .addAttribute(EarlyHintsObserver.attributeKey, observer))
        setup.network.expectDecodedResponseHEADERSPairs(1)
        setup.network.sendHEADERS(1, endStream = false,
          Seq(RawHeader(":status", "103"), RawHeader("link", "</a.css>; rel=preload"),
            RawHeader("content-length", "1"), RawHeader("content-length", "1")))
        setup.network.expectGOAWAY()._2 shouldBe ErrorCode.PROTOCOL_ERROR
        hints.expectComplete()
      } finally {
        hints.cancel()
        setup.user.responseIn.cancel()
        setup.network.toNet.cancel()
      }
    }

    for (localFailure <- Seq(true, false)) {
      val ending = if (localFailure) "the upload fails locally" else "the peer resets the stream"
      s"complete the Early Hints observer of a result-aware client when $ending" in
      StreamTestKit.assertAllStagesStopped {
        val frames = Http2FrameProbe()
        val network = new NetworkSide(TestPublisher.probe[ByteString](), frames.plainDataProbe, frames)
        val transport = Flow.fromSinkAndSource(network.toNet.sink, Source.fromPublisher(network.fromNet))
        val requests = TestPublisher.probe[HttpRequest]()
        val results = TestSubscriber.probe[Http2Blueprint.ClientResult]()
        val hints = TestSubscriber.probe[EarlyHints]()
        val observer = EarlyHintsObserver.source(1).toMat(Sink.fromSubscriber(hints))(Keep.left).run()
        Source.fromPublisher(requests)
          .via(Http2Blueprint.clientResultStack(ClientConnectionSettings(system), system.log, "https",
            Uri.Authority(Uri.Host("www.example.com"))).join(transport))
          .runWith(Sink.fromSubscriber(results))
        try {
          network.expectBytes(Http2Protocol.ClientConnectionPreface)
          network.expectSETTINGS()
          network.sendFrame(SettingsFrame(Nil))
          network.expectSettingsAck()

          val upload = TestPublisher.probe[ByteString]()
          requests.sendNext(
            Post("/upload", HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
              .addAttribute(EarlyHintsObserver.attributeKey, observer))
          network.expectDecodedResponseHEADERSPairs(1, endStream = false)
          val link = "</a.css>; rel=preload"
          network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "103"), RawHeader("link", link)))
          hints.requestNext().headers.map(_.value) shouldBe Seq(link)

          if (localFailure) {
            EventFilter[RuntimeException](pattern = "Substream 1 failed with .*", occurrences = 1).intercept {
              upload.sendError(new RuntimeException("upload failed"))
            }
            network.expectRST_STREAM(1)
          } else {
            network.sendRST_STREAM(1, ErrorCode.CANCEL)
            upload.expectCancellation()
          }
          results.requestNext() match {
            case Left(failure)   => failure.correlationAttributes.contains(EarlyHintsObserver.attributeKey) shouldBe false
            case Right(response) => fail(s"expected a failed result, got $response")
          }
          hints.expectComplete()
        } finally {
          hints.cancel()
          results.cancel()
          network.fromNet.sendComplete()
          network.toNet.cancel()
        }
      }
    }

    "complete the Early Hints observer when the direct response outlet is cancelled before a final response" in
    StreamTestKit.assertAllStagesStopped {
      val setup = new TestSetup with NetProbes
      val hints = TestSubscriber.probe[EarlyHints]()
      val observer = EarlyHintsObserver.source(1).toMat(Sink.fromSubscriber(hints))(Keep.left).run()
      val link = "</application.css>; rel=preload"
      try {
        setup.user.responseIn.request(1)
        setup.user.emitRequest(Get("https://www.example.com/")
          .addAttribute(EarlyHintsObserver.attributeKey, observer))
        setup.network.expectDecodedResponseHEADERSPairs(1)
        setup.network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "103"), RawHeader("link", link)))

        val hint = hints.request(1).expectNext()
        hint.headers.map(header => header.lowercaseName -> header.value) shouldBe Seq("link" -> link)
        hints.request(1)
        hints.expectNoMessage(100.millis)

        // Neither a final response nor transport termination was supplied by the peer.
        setup.user.responseIn.cancel()
        setup.user.requestOut.expectCancellation()
        hints.expectComplete()
      } finally {
        setup.user.responseIn.cancel()
        setup.network.toNet.cancel()
        hints.cancel()
      }
    }

    "drain prior Early Hints before failing an unanswered direct response on peer EOF" in
    StreamTestKit.assertAllStagesStopped {
      val setup = new TestSetup with NetProbes {
        override def settings: ClientConnectionSettings = {
          val defaults = super.settings
          defaults.withHttp2Settings(defaults.http2Settings.withCompletionTimeout(5.seconds))
        }
      }
      val completedHints = TestSubscriber.probe[EarlyHints]()
      val hints = TestSubscriber.probe[EarlyHints]()
      val completedObserver = EarlyHintsObserver.source(1).toMat(Sink.fromSubscriber(completedHints))(Keep.left).run()
      val observer = EarlyHintsObserver.source(2).toMat(Sink.fromSubscriber(hints))(Keep.left).run()
      val firstLink = "</first.css>; rel=preload"
      val secondLink = "</second.css>; rel=preload"
      try {
        setup.user.emitRequest(Get("https://www.example.com/completed")
          .addAttribute(EarlyHintsObserver.attributeKey, completedObserver))
        setup.network.expectDecodedResponseHEADERSPairs(1) should contain(":path" -> "/completed")
        setup.user.emitRequest(Get("https://www.example.com/waiting")
          .addAttribute(EarlyHintsObserver.attributeKey, observer))
        setup.network.expectDecodedResponseHEADERSPairs(3) should contain(":path" -> "/waiting")

        // The response filter prefetches one matching model, even without application demand.
        // Wait until the real parser has finished that final response, but leave it in the filter.
        setup.network.sendHEADERS(1, endStream = true, Seq(RawHeader(":status", "204")))
        completedHints.request(1).expectComplete()

        setup.network.sendHEADERS(3, endStream = false, Seq(RawHeader(":status", "103"), RawHeader("link", firstLink)))
        setup.network.sendHEADERS(3, endStream = false, Seq(RawHeader(":status", "103"), RawHeader("link", secondLink)))
        setup.network.fromNet.sendComplete()

        // Observe read EOF before freeing the filter to pull and drain the unanswered request's hints.
        setup.user.requestOut.expectCancellation()
        setup.user.expectResponse().status shouldBe StatusCodes.NoContent
        val failure = setup.user.responseIn.request(1).expectError()
        failure shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)

        hints.request(3)
        val first = hints.expectNext()
        val second = hints.expectNext()
        first.headers.map(header => header.lowercaseName -> header.value) shouldBe Seq("link" -> firstLink)
        second.headers.map(header => header.lowercaseName -> header.value) shouldBe Seq("link" -> secondLink)
        hints.expectComplete()
      } finally {
        setup.user.responseIn.cancel()
        setup.network.toNet.cancel()
        completedHints.cancel()
        hints.cancel()
      }
    }

    "accept content-free status responses" should {
      def conditionalGet(uri: String): HttpRequest =
        Get(uri).withHeaders(RawHeader("if-none-match", "\"cached\""))

      for (status <- Seq(StatusCodes.NoContent, StatusCodes.NotModified); endStream <- Seq(false, true)) {
        s"account for padding-only DATA after ${status.intValue} (END_STREAM = $endStream)".inAssertAllStagesStopped(
          new TestSetup(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)) with NetProbes {
            private def initialWindow = Http2Protocol.InitialWindowSize
            private def targetWindow = 2 * initialWindow + 32
            override def settings: ClientConnectionSettings =
              super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(targetWindow)
                .withIncomingStreamLevelBufferSize(targetWindow))

            user.emitRequest(conditionalGet("https://www.example.com/"))
            network.expect[HeadersFrame]().streamId shouldBe 1
            network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", status.intValue.toString)))
            val response = user.expectResponse()
            response.status shouldBe status
            response.entity shouldBe HttpEntity.Empty

            network.sendFrame(FrameType.DATA, Flags.PADDED | Flags.END_STREAM.ifSet(endStream), 1,
              ByteString(2, 0, 0))
            val returnedCredit = targetWindow - initialWindow + 3
            if (endStream) network.expect[WindowUpdateFrame]() shouldBe WindowUpdateFrame(0, returnedCredit)
            else {
              val updates = Seq(network.expect[WindowUpdateFrame](), network.expect[WindowUpdateFrame]())
              updates should contain theSameElementsAs Seq(WindowUpdateFrame(0, returnedCredit),
                WindowUpdateFrame(1, returnedCredit))
              network.sendDATA(1, endStream = true, ByteString.empty)
            }

            user.emitRequest(conditionalGet("https://www.example.com/next"))
            network.expect[HeadersFrame]().streamId shouldBe 3
            network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "200")))
            user.expectResponse().status shouldBe StatusCodes.OK
          })
      }

      "reset the stream when padding-only DATA after 204 exceeds the stream window".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          private def initialWindow = Http2Protocol.InitialWindowSize
          // A small stream target keeps discarded padding from refilling the stream window before it runs out.
          // The connection target is refilled once, on the first frame, and then stays above its threshold.
          override def settings: ClientConnectionSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(2 * initialWindow + 2)
              .withIncomingStreamLevelBufferSize(64)
              // padding-only DATA frames count as empty DATA for the throttle
              .withFrameTypeThrottleFrameTypes(Set.empty))

          user.emitRequest(Get("https://www.example.com/"))
          network.expect[HeadersFrame]().streamId shouldBe 1
          network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "204")))
          user.expectResponse().status shouldBe StatusCodes.NoContent

          // Each frame is a Pad Length field of 255 plus 255 octets of padding: 256 octets of flow-controlled data.
          val paddingOnly = ByteString(255) ++ ByteString(new Array[Byte](255))
          val framesInStreamWindow = initialWindow / 256
          (1 to framesInStreamWindow).foreach { _ =>
            network.sendFrame(FrameType.DATA, Flags.PADDED, 1, paddingOnly)
          }
          network.expect[WindowUpdateFrame]() shouldBe WindowUpdateFrame(0, initialWindow + 2 + 256)

          // Only initialWindow % 256 octets of stream window are left.
          network.sendFrame(FrameType.DATA, Flags.PADDED, 1, paddingOnly)
          network.expectRST_STREAM(1, ErrorCode.FLOW_CONTROL_ERROR)
        })

      "use the registered status and its content-free semantics before stream end".inAssertAllStagesStopped {
        val custom = StatusCodes.custom(299, "Custom final status", "", isSuccess = false, allowsEntity = false)
        new TestSetup with NetProbes {
          override def settings: ClientConnectionSettings = {
            val base = super.settings
            base.withParserSettings(base.parserSettings.withCustomStatusCodes(custom))
          }
          user.emitRequest(Get("https://www.example.com/"))
          network.expect[HeadersFrame]().streamId shouldBe 1
          network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "299")))
          val response = user.expectResponse()
          response.status shouldBe theSameInstanceAs(custom)
          response.entity shouldBe HttpEntity.Empty
          network.sendDATA(1, endStream = true, ByteString.empty)
        }
      }

      for (status <- Seq(StatusCodes.NoContent, StatusCodes.ResetContent, StatusCodes.NotModified);
        endInHeaders <- Seq(true, false)) {
        s"accept ${status.intValue} with END_STREAM in ${if (endInHeaders) "HEADERS" else "empty DATA"}".inAssertAllStagesStopped(
          new TestSetup with NetProbes {
            user.emitRequest(conditionalGet("https://www.example.com/"))
            network.expect[HeadersFrame]().streamId shouldBe 1
            network.sendHEADERS(1, endStream = endInHeaders, Seq(RawHeader(":status", status.intValue.toString)))
            if (!endInHeaders) network.sendDATA(1, endStream = true, ByteString.empty)
            val response = user.expectResponse()
            response.status shouldBe status
            response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe ByteString.empty
          })
      }
      for (status <- Seq(StatusCodes.NoContent, StatusCodes.ResetContent, StatusCodes.NotModified)) {
        s"deliver ${status.intValue} before its wire end without blocking a sibling response".inAssertAllStagesStopped(
          new TestSetup with NetProbes {
            user.emitRequest(conditionalGet("https://www.example.com/one"))
            user.emitRequest(conditionalGet("https://www.example.com/two"))
            network.expect[HeadersFrame]().streamId shouldBe 1
            network.expect[HeadersFrame]().streamId shouldBe 3
            network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", status.intValue.toString)))
            user.expectResponse().entity shouldBe HttpEntity.Empty
            network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "200")))
            user.expectResponse().status shouldBe StatusCodes.OK
            network.sendDATA(1, endStream = false, ByteString.empty)
            network.expectWindowUpdate()
            network.sendDATA(1, endStream = true, ByteString.empty)
            user.emitRequest(conditionalGet("https://www.example.com/three"))
            network.expect[HeadersFrame]().streamId shouldBe 5
            network.sendHEADERS(5, endStream = true, Seq(RawHeader(":status", "200")))
            user.expectResponse().status shouldBe StatusCodes.OK
          })

        for (remoteEndsFirst <- Seq(true, false) if status == StatusCodes.NoContent) {
          s"finish an active upload around ${status.intValue} wire end (remote first = $remoteEndsFirst)".inAssertAllStagesStopped(
            new TestSetup with NetProbes {
              val upload = TestPublisher.probe[ByteString]()
              user.emitRequest(Post("https://www.example.com/",
                HttpEntity.Chunked.fromData(
                  ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
              network.expect[HeadersFrame]().streamId shouldBe 1
              network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", status.intValue.toString)))
              user.expectResponse().status shouldBe status
              if (remoteEndsFirst) {
                network.sendDATA(1, endStream = true, ByteString.empty)
                network.expectWindowUpdate()
              }
              upload.sendNext(ByteString("tail"))
              network.expectDATA(1, endStream = false, ByteString("tail"))
              upload.sendComplete()
              network.expectDATA(1, endStream = true, ByteString.empty)
              if (!remoteEndsFirst) {
                network.sendDATA(1, endStream = true, ByteString.empty)
                network.expectWindowUpdate()
              }
              user.emitRequest(conditionalGet("https://www.example.com/next"))
              network.expect[HeadersFrame]().streamId shouldBe 3
              network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "200")))
              user.expectResponse().status shouldBe StatusCodes.OK
            })
        }

        s"reject content after ${status.intValue} without failing a sibling".inAssertAllStagesStopped(
          new TestSetup with NetProbes {
            user.emitRequest(conditionalGet("https://www.example.com/"))
            network.expect[HeadersFrame]().streamId shouldBe 1
            network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", status.intValue.toString)))
            user.expectResponse().status shouldBe status
            network.sendDATA(1, endStream = true, ByteString("body"))
            network.expect[RstStreamFrame]() shouldBe RstStreamFrame(1, ErrorCode.PROTOCOL_ERROR)
            network.expectWindowUpdate()
            user.emitRequest(conditionalGet("https://www.example.com/next"))
            network.expect[HeadersFrame]().streamId shouldBe 3
            network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "200")))
            user.expectResponse().status shouldBe StatusCodes.OK
          })
      }

      "reject a trailer section after a content-free response and cancel its active upload".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          val upload = TestPublisher.probe[ByteString]()
          user.emitRequest(Post("https://www.example.com/",
            HttpEntity.Chunked.fromData(
              ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
          network.expect[HeadersFrame]().streamId shouldBe 1
          network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "204")))
          user.expectResponse().status shouldBe StatusCodes.NoContent
          network.sendHEADERS(1, endStream = true, Seq(RawHeader("x-trailer", "value")))
          network.expect[RstStreamFrame]() shouldBe RstStreamFrame(1, ErrorCode.PROTOCOL_ERROR)
          upload.expectCancellationWithCause[LocallyResetStreamException]().streamId shouldBe 1
          user.emitRequest(conditionalGet("https://www.example.com/next"))
          network.expect[HeadersFrame]().streamId shouldBe 3
          network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "200")))
          user.expectResponse().status shouldBe StatusCodes.OK
        })

      "cancel an active upload when the peer resets a content-free response".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          val upload = TestPublisher.probe[ByteString]()
          user.emitRequest(Post("https://www.example.com/",
            HttpEntity.Chunked.fromData(
              ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
          network.expect[HeadersFrame]().streamId shouldBe 1
          network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "204")))
          user.expectResponse().status shouldBe StatusCodes.NoContent
          network.sendFrame(RstStreamFrame(1, ErrorCode.INTERNAL_ERROR))
          upload.expectCancellationWithCause[PeerClosedStreamException]().numericErrorCode shouldBe
          ErrorCode.INTERNAL_ERROR.id
          user.emitRequest(conditionalGet("https://www.example.com/next"))
          network.expect[HeadersFrame]().streamId shouldBe 3
          network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "200")))
          user.expectResponse().status shouldBe StatusCodes.OK
        })

      "treat a 304 representation Content-Length as metadata, not received content".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          user.emitRequest(conditionalGet("https://www.example.com/"))
          network.expect[HeadersFrame]().streamId shouldBe 1
          network.sendHEADERS(1, endStream = false,
            Seq(RawHeader(":status", "304"), RawHeader("content-length", "123")))
          val response = user.expectResponse()
          response.status shouldBe StatusCodes.NotModified
          response.entity shouldBe HttpEntity.Empty
          network.sendDATA(1, endStream = true, ByteString.empty)
        })

      "cancel an unfinished upload when the connection ends before a content-free response wire end".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          val upload = TestPublisher.probe[ByteString]()
          user.emitRequest(Post("https://www.example.com/",
            HttpEntity.Chunked.fromData(
              ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
          network.expect[HeadersFrame]().streamId shouldBe 1
          network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "204")))
          user.expectResponse().status shouldBe StatusCodes.NoContent
          network.fromNet.sendComplete()
          upload.expectCancellation()
        })
    }

    "support simple round-trips" should {
      abstract class SimpleRequestResponseRoundtripSetup extends TestSetup with NetProbes {

        val defaultExpectedHeaders = Seq(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "www.example.com",
          ":path" -> "/",
          "user-agent" -> ClientConnectionSettings(system).userAgentHeader.get.value)

        def requestResponseRoundtrip(
            streamId: Int,
            request: HttpRequest,
            expectedHeaders: Seq[(String, String)],
            response: Seq[FrameEvent],
            expectedResponse: HttpResponse): Unit = {
          user.emitRequest(request)

          network.expectDecodedResponseHEADERSPairs(streamId) should contain theSameElementsAs (
            expectedHeaders.filter(_._1 != "date"))
          response.foreach(network.sendFrame)

          val receivedResponse = user.expectResponse()
          receivedResponse.status shouldBe expectedResponse.status
          receivedResponse.headers shouldBe expectedResponse.headers
          receivedResponse.entity.contentType shouldBe expectedResponse.entity.contentType
          receivedResponse.entity.dataBytes.runFold(ByteString())(
            _ ++ _).futureValue shouldBe expectedResponse.entity.dataBytes.runFold(ByteString())(_ ++ _).futureValue
        }
      }

      "GET request in one HEADERS frame".inAssertAllStagesStopped(new SimpleRequestResponseRoundtripSetup {
        requestResponseRoundtrip(
          streamId = 1,
          request = HttpRequest(uri = "https://www.example.com/"),
          expectedHeaders = defaultExpectedHeaders,
          response = Seq(
            // TODO shouldn't this produce an error since stream '1' is already the outgoing stream?
            HeadersFrame(streamId = 1, endStream = true, endHeaders = true,
              HPackSpecExamples.C61FirstResponseWithHuffman, None)),
          expectedResponse = HPackSpecExamples.FirstResponse)
      })

      List(
        (HttpMethods.HEAD, "HEAD", "omits Content-Length", Seq.empty[String]),
        (HttpMethods.DELETE, "DELETE", "omits Content-Length", Seq.empty[String]),
        (HttpMethods.POST, "POST", "retains zero Content-Length", Seq("0"))).foreach {
        case (method, methodName, expectedBehavior, expectedLengths) =>
          s"$methodName without a body $expectedBehavior in one HEADERS frame".inAssertAllStagesStopped(
            new TestSetup {
              user.emitRequest(HttpRequest(method = method, uri = "https://www.example.com/"))
              val pairs = network.expectDecodedResponseHEADERSPairs(streamId = 1, endStream = true)
              pairs should contain(":method" -> methodName)
              pairs.collect { case ("content-length", value) => value } shouldBe expectedLengths

              network.sendHEADERS(1, endStream = true, Seq(RawHeader(":status", "200")))
              user.expectResponse().status shouldBe StatusCodes.OK
            })
      }

      "send the Raw-Request-URI header verbatim as :path".inAssertAllStagesStopped(
        new SimpleRequestResponseRoundtripSetup {
          requestResponseRoundtrip(
            streamId = 1,
            // the `uri` is deliberately the lossy round-trip of the raw target, to show the header wins
            request = HttpRequest(
              uri = "https://www.example.com/a+b%20c",
              headers = List(`Raw-Request-URI`("/a%2Bb%20c"))),
            expectedHeaders = defaultExpectedHeaders.map {
              case (":path", _) => ":path" -> "/a%2Bb%20c"
              case other        => other
            },
            response = Seq(
              HeadersFrame(streamId = 1, endStream = true, endHeaders = true,
                HPackSpecExamples.C61FirstResponseWithHuffman, None)),
            expectedResponse = HPackSpecExamples.FirstResponse)
        })

      "re-encode the path from the Uri when no Raw-Request-URI header is present".inAssertAllStagesStopped(
        new SimpleRequestResponseRoundtripSetup {
          requestResponseRoundtrip(
            streamId = 1,
            request = HttpRequest(uri = "https://www.example.com/a%2Bb%20c"),
            // `Uri` decodes `%2B` when parsing and renders `+` back, since `+` is kept raw by the pchar keep-set.
            // This is the round-trip loss that makes the `Raw-Request-URI` escape hatch necessary.
            expectedHeaders = defaultExpectedHeaders.map {
              case (":path", _) => ":path" -> "/a+b%20c"
              case other        => other
            },
            response = Seq(
              HeadersFrame(streamId = 1, endStream = true, endHeaders = true,
                HPackSpecExamples.C61FirstResponseWithHuffman, None)),
            expectedResponse = HPackSpecExamples.FirstResponse)
        })

      "GOAWAY when the response has an invalid headers frame".inAssertAllStagesStopped(new TestSetup with NetProbes {
        val streamId = 0x1
        user.emitRequest(HttpRequest(uri = "http://www.example.com/"))
        network.expect[HeadersFrame]()

        val headerBlock = hex"00 00 01 01 05 00 00 00 01 40"
        network.sendFrame(HeadersFrame(streamId, endStream = true, endHeaders = true, headerBlock, None))

        val (_, error) = network.expectGOAWAY(1)
        error should ===(ErrorCode.COMPRESSION_ERROR)
        network.toNet.expectComplete()

        // TODO we'd expect an error response here I think? We don't get any reply though...
      })

      "GOAWAY when the response to a second request on different stream has an invalid headers frame".inAssertAllStagesStopped(
        new SimpleRequestResponseRoundtripSetup {
          requestResponseRoundtrip(
            streamId = 1,
            request = HttpRequest(uri = "https://www.example.com/"),
            expectedHeaders = defaultExpectedHeaders,
            response = Seq(
              HeadersFrame(streamId = 1, endStream = true, endHeaders = true,
                HPackSpecExamples.C61FirstResponseWithHuffman, None)),
            expectedResponse = HPackSpecExamples.FirstResponse)

          user.emitRequest(HttpRequest(uri = "https://www.example.com/"))
          network.expect[HeadersFrame]()

          val incorrectHeaderBlock = hex"00 00 01 01 05 00 00 00 01 40"
          network.sendHEADERS(3, endStream = true, endHeaders = true, headerBlockFragment = incorrectHeaderBlock)

          val (_, errorCode) = network.expectGOAWAY(3)
          errorCode should ===(ErrorCode.COMPRESSION_ERROR)
          network.toNet.expectComplete()
        })

      // RFC 9113, section 5.1.1: a server cannot open a stream with a HEADERS frame. Odd identifiers belong to streams
      // the client opens, and an even one would have to be promised with PUSH_PROMISE first, which the client disables.
      Seq(
        ("an odd stream the client has not opened", 3),
        ("an even stream that was not promised", 2)).foreach {
        case (name, unexpectedStreamId) =>
          s"GOAWAY when the server sends HEADERS on $name".inAssertAllStagesStopped(new TestSetup with NetProbes {
            user.emitRequest(Get("/"))
            network.expectDecodedHEADERS(streamId = 1, endStream = true)

            network.sendHEADERS(unexpectedStreamId, endStream = true, Seq(RawHeader(":status", "200")))

            val goAwayFrame = network.expect[GoAwayFrame]()
            goAwayFrame.errorCode should ===(ErrorCode.PROTOCOL_ERROR)
            goAwayFrame.debug.utf8String should ===(
              s"Received HEADERS frame for stream $unexpectedStreamId, which this client has not opened")
            network.toNet.expectComplete()
            // the unsolicited HEADERS must not be taken for the response to the request on stream 1
            user.responseIn.request(1)
            user.responseIn.expectError()
          })
      }

      "GOAWAY when the server sends HEADERS before the client has opened a stream".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          network.sendHEADERS(1, endStream = true, Seq(RawHeader(":status", "200")))

          val goAwayFrame = network.expect[GoAwayFrame]()
          goAwayFrame.errorCode should ===(ErrorCode.PROTOCOL_ERROR)
          network.toNet.expectComplete()
        })

      "GOAWAY when the response has headers mid stream".inAssertAllStagesStopped(new TestSetup with NetProbes {
        val streamId = 0x1
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(streamId, endStream = true)

        network.sendHEADERS(streamId, endStream = false,
          Seq(
            RawHeader(":status", "200"),
            RawHeader("content-type", "application/octet-stream")))

        val response = user.expectResponse()
        response.entity shouldBe a[Chunked]

        network.sendDATA(streamId, endStream = false, ByteString("asdf"))
        network.expectFrameFlagsStreamIdAndPayload(FrameType.WINDOW_UPDATE)

        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader("X-mid-stream", "badvalue")))

        val goAwayFrame = network.expect[GoAwayFrame]()
        goAwayFrame.errorCode should ===(ErrorCode.PROTOCOL_ERROR)
        goAwayFrame.debug.utf8String should ===("Got unexpected mid-stream HEADERS frame")
        network.toNet.expectComplete()
      })

      "GOAWAY when a connection error closes the last stream after the request source has completed"
        .inAssertAllStagesStopped(new TestSetup with NetProbes {
          val streamId = 0x1
          user.emitRequest(Get("/"))
          network.expectDecodedHEADERS(streamId, endStream = true)
          user.requestOut.sendComplete()

          network.sendHEADERS(streamId, endStream = false,
            Seq(
              RawHeader(":status", "200"),
              RawHeader("content-type", "application/octet-stream")))
          val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)

          // The error closes the only stream, with no more requests to come. That must not complete the connection
          // normally: the peer still has to get the GOAWAY, and the response entity has to fail.
          // No connection credit has been granted beyond the initial window yet.
          // Sent as a raw frame, since the test side's window tracking would reject it.
          network.sendFrame(FrameType.DATA, ByteFlag.Zero, streamId,
            ByteString(new Array[Byte](Http2Protocol.InitialWindowSize + 1)))

          val goAwayFrame = network.expect[GoAwayFrame]()
          goAwayFrame.errorCode should ===(ErrorCode.FLOW_CONTROL_ERROR)
          goAwayFrame.debug.utf8String should ===("Received more data than connection-level window would allow")
          network.toNet.expectComplete()
          entityDataIn.expectError()
        })

      "Three consecutive GET requests".inAssertAllStagesStopped(new SimpleRequestResponseRoundtripSetup {
        import headers.`Cache-Control`

        import pekko.http.scaladsl.model.headers.CacheDirectives._
        val requestHeaders = defaultExpectedHeaders
        requestResponseRoundtrip(
          streamId = 1,
          request = HttpRequest(GET, "https://www.example.com/"),
          expectedHeaders = requestHeaders,
          response = Seq(
            HeadersFrame(streamId = 1, endStream = true, endHeaders = true,
              HPackSpecExamples.C61FirstResponseWithHuffman, None)),
          expectedResponse = HPackSpecExamples.FirstResponse)
        requestResponseRoundtrip(
          streamId = 3,
          request = HttpRequest(GET, uri = "https://www.example.com/", Vector(`Cache-Control`(`no-cache`))),
          expectedHeaders = requestHeaders :+ ("cache-control" -> "no-cache"),
          response = Seq(
            HeadersFrame(streamId = 3, endStream = true, endHeaders = true,
              HPackSpecExamples.C62SecondResponseWithHuffman, None)),
          expectedResponse = HPackSpecExamples.SecondResponse)
        requestResponseRoundtrip(
          streamId = 5,
          request =
            HttpRequest(HttpMethods.GET, "https://www.example.com/", Vector(RawHeader("custom-key", "custom-value"))),
          expectedHeaders = requestHeaders :+ ("custom-key" -> "custom-value"),
          response = Seq(
            HeadersFrame(streamId = 5, endStream = true, endHeaders = true,
              HPackSpecExamples.C63ThirdResponseWithHuffman, None)),
          expectedResponse = HPackSpecExamples.ThirdResponseModeled)
      })

      "retain a dynamic HPACK entry after a never-indexed field over TCP" in
      StreamTestKit.assertAllStagesStopped {
        val frames = Http2FrameProbe()
        val network = new NetworkSide(TestPublisher.probe[ByteString](), frames.plainDataProbe, frames)
        // Unbinding the listener does not wait for either half of the accepted peer.
        val peerInputDone = Promise[pekko.Done]()
        val peerOutputDone = Promise[pekko.Done]()
        val peer = Flow.fromSinkAndSource(
          Flow[ByteString].watchTermination((_, done) => peerInputDone.completeWith(done)).to(network.sink),
          Source.fromPublisher(network.fromNet).watchTermination((_, done) => peerOutputDone.completeWith(done)))
        val requestOut = TestPublisher.probe[HttpRequest]()
        val responseIn = TestSubscriber.probe[HttpResponse]()
        val binding = Tcp(system).bindAndHandle(peer, "127.0.0.1", 0).futureValue

        try {
          val host = binding.localAddress.getHostString
          val port = binding.localAddress.getPort
          val client = Http().connectionTo(host).toPort(port).http2WithPriorKnowledge()
          val connection = Source.fromPublisher(requestOut).viaMat(client)(Keep.right)
            .toMat(Sink.fromSubscriber(responseIn))(Keep.left).run().futureValue
          connection.remoteAddress.getHostString shouldBe host
          connection.remoteAddress.getPort shouldBe port

          network.expectBytes(Http2Protocol.ClientConnectionPreface)
          network.expectSETTINGS()
          network.sendFrame(SettingsFrame(Nil))
          network.sendFrame(SettingsAckFrame(Nil))
          network.expectSettingsAck()

          def label(streamId: Int, block: ByteString): Seq[String] = {
            val path = s"/label-$streamId"
            responseIn.request(1)
            requestOut.sendNext(Get(path))
            val frame = network.within(5.seconds) {
              Iterator.continually(network.expect[FrameEvent]()).dropWhile(_.isInstanceOf[WindowUpdateFrame]).next()
            }
            frame match {
              case HeadersFrame(`streamId`, true, true, request, _) =>
                val pseudo = network.decodeHeaders(request).filter(_._1.startsWith(":"))
                pseudo should contain theSameElementsAs Seq(
                  ":method" -> "GET", ":scheme" -> "http", ":authority" -> s"$host:$port", ":path" -> path)
                network.decoder.endHeaderBlock() shouldBe false
              case other =>
                fail(s"Expected complete request headers on stream $streamId, got $other")
            }

            network.sendHEADERS(streamId, endStream = true, endHeaders = true, block)
            val response = responseIn.expectNext()
            response.protocol shouldBe HttpProtocols.`HTTP/2.0`
            response.status shouldBe StatusCodes.OK
            response.entity.isKnownEmpty shouldBe true
            response.headers.filter(_.is("x-label")).map(_.value)
          }

          // Each block starts with static index 8 (:status 200). The first literal inserts at dynamic index 62.
          val inserted = ByteString(0x88, 0x40, 7) ++ ByteString("x-label") ++ ByteString(4) ++ ByteString("blue")
          label(1, inserted) shouldBe List("blue")
          // RFC 7541 section 6.2.3: 0x1f marks Never Indexed, with name index 15 + 47 = 62 and a new literal value.
          val neverIndexed = ByteString(0x88, 0x1F, 0x2F, 4) ++ ByteString("gold")
          label(3, neverIndexed) shouldBe List("gold")
          // The next block references the existing field, so it must still decode to the original value.
          label(5, ByteString(0x88, 0xBE)) shouldBe List("blue")

          requestOut.sendComplete()
          responseIn.expectComplete()
          network.plainDataProbe.expectComplete()
          // The accepted peer only stops once its output ends too: if it has seen the FIN of the client before
          // the cancellation below, cancelling its completed input does nothing.
          network.fromNet.sendComplete()
        } finally {
          try network.fromNet.sendComplete()
          finally {
            try responseIn.cancel()
            finally {
              try network.plainDataProbe.cancel()
              finally binding.unbind().futureValue
            }
          }
        }
        peerInputDone.future.futureValue shouldBe pekko.Done
        peerOutputDone.future.futureValue shouldBe pekko.Done
      }

      "accept response with one HEADERS and one CONTINUATION frame".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          user.emitRequest(Get("https://www.example.com/"))
          network.expect[HeadersFrame]()

          val headerBlock = HPackSpecExamples.C61FirstResponseWithHuffman
          val fragment1 = headerBlock.take(8) // must be grouped by octets
          val fragment2 = headerBlock.drop(8)
          network.sendHEADERS(0x1, endStream = true, endHeaders = false, fragment1)
          network.sendCONTINUATION(0x1, endHeaders = true, fragment2)
          user.expectResponse().headers should be(HPackSpecExamples.FirstResponse.headers)
        })

      "deliver only the final response after a split Early Hints field block" in StreamTestKit.assertAllStagesStopped {
        val setup = new TestSetup with NetProbes
        val network = setup.network
        val user = setup.user
        try {
          user.emitRequest(Get("https://www.example.com/"))
          network.expectDecodedResponseHEADERSPairs(1)

          val finalLink = "</style.css>; rel=preload"
          val hintOnlyLink = "</extra.js>; rel=preload"
          val hintBlock =
            network.encodeHeaderPairs(Seq(":status" -> "103", "link" -> finalLink, "link" -> hintOnlyLink))
          val split = hintBlock.length / 2
          network.sendHEADERS(1, endStream = false, endHeaders = false, hintBlock.take(split))
          network.sendCONTINUATION(1, endHeaders = true, hintBlock.drop(split))

          network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "200"), RawHeader("link", finalLink)))
          val finalBody = ByteString("final response")
          network.sendDATA(1, endStream = true, finalBody)

          val response = user.expectResponse()
          response.status shouldBe StatusCodes.OK
          response.headers.filter(_.is("link")).map(_.value) shouldBe Seq(finalLink)
          response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe finalBody
          user.requestOut.sendComplete()
          user.responseIn.expectComplete()
        } finally {
          network.fromNet.sendComplete()
          network.toNet.cancel()
        }
      }

      "accept response with one HEADERS and two CONTINUATION frames".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          user.emitRequest(Get("https://www.example.com/"))
          network.expect[HeadersFrame]()

          val headerBlock = HPackSpecExamples.C61FirstResponseWithHuffman
          val fragment1 = headerBlock.take(8) // must be grouped by octets
          val fragment2 = headerBlock.drop(8).take(8)
          val fragment3 = headerBlock.drop(16)
          network.sendHEADERS(0x1, endStream = true, endHeaders = false, fragment1)
          network.sendCONTINUATION(0x1, endHeaders = false, fragment2)
          network.sendCONTINUATION(0x1, endHeaders = true, fragment3)
          user.expectResponse().headers should be(HPackSpecExamples.FirstResponse.headers)
        })

      "automatically add `date` header".inAssertAllStagesStopped(new TestSetup with NetProbes {
        user.emitRequest(Get("https://www.example.com/"))
        network.expectDecodedHEADERS(0x1, endStream = true).headers.exists(_.is("date"))
      })

      "parse headers to modeled headers".inAssertAllStagesStopped(new TestSetup with NetProbes {
        user.emitRequest(Get("https://www.example.com/"))
        network.expect[HeadersFrame]()

        network.sendHEADERS(0x1, true,
          Seq(
            RawHeader(":status", "401"),
            RawHeader("cache-control", "no-cache"),
            RawHeader("cache-control", "max-age=1000"),
            RawHeader("access-control-allow-origin", "*")))

        val response = user.expectResponse()
        response.status should be(StatusCodes.Unauthorized)
        response.headers should contain(`Cache-Control`(`no-cache`))
        response.headers should contain(`Cache-Control`(`max-age`(1000)))
        response.headers should contain(`Access-Control-Allow-Origin`.`*`)
      })

      for (programmatic <- List(false, true))
        s"apply the ${if (programmatic) "programmatic" else "configured"} outbound HPACK insertion policy on the connection"
          .inAssertAllStagesStopped(
            new TestSetup with NetProbes {
              override def settings: ClientConnectionSettings =
                super.settings.withHttp2Settings(
                  if (programmatic)
                    super.settings.http2Settings.withHpackIndexingPolicy((name, value) =>
                      name == "x-synthetic-trace" && value == "trace-value")
                  else Http2ClientSettings(
                    """pekko.http.client.http2.hpack-no-index-headers = ["X-Synthetic-Trace"]"""))

              val selected = "x-synthetic-trace"
              val normal = "x-label"
              val request = HttpRequest(uri = "https://www.example.com/",
                headers = List(
                  RawHeader("X-Synthetic-Trace", "trace-value"),
                  RawHeader(normal, "stable-label")))
              val fields = new Http2FrameProbe.IndexedHeaderProbe(Set(selected, normal))

              for (streamId <- List(1, 3)) {
                user.emitRequest(request)
                val seen = fields.read(network.expectHeaderBlock(streamId))
                seen(selected) shouldBe ("trace-value" -> false)
                seen(normal) shouldBe ("stable-label" -> (streamId == 3))
                network.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "204")))
                user.expectResponse().status shouldBe StatusCodes.NoContent
              }
            })

      "acknowledge change to SETTINGS_HEADER_TABLE_SIZE in next HEADER frame".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          network.sendSETTING(SettingIdentifier.SETTINGS_HEADER_TABLE_SIZE, 2048)
          network.expectSettingsAck()

          user.emitRequest(Get("/"))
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
          headerPayload.take(3) shouldBe dynamicTableUpdateTo2048
        })
    }

    "support stream for response data" should {
      abstract class WaitingForResponse extends TestSetup with NetProbes {
        user.emitRequest(Get("/"))
        val TheStreamId = network.expect[HeadersFrame]().streamId
      }
      abstract class WaitingForResponseData extends WaitingForResponse {
        network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
      }
      "send data frames to entity stream".inAssertAllStagesStopped(new WaitingForResponseData {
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
      // `max-content-length` is attached to a response entity with a declared content-length, as it is for HTTP/1.1
      abstract class WaitingForResponseWithSizeLimit extends WaitingForResponse {
        override def settings: ClientConnectionSettings =
          super.settings.withParserSettings(super.settings.parserSettings.withMaxContentLength(4))
      }
      "fail the entity stream of a response whose declared content-length exceeds max-content-length"
        .inAssertAllStagesStopped(new WaitingForResponseWithSizeLimit {
          network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200"), `Content-Length`(6)))
          val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
          // the stream handling enforces the declared length, so it is checked before any DATA arrives
          entityDataIn.expectError() shouldBe EntityStreamSizeException(4, Some(6))
          network.expectRST_STREAM(TheStreamId, ErrorCode.CANCEL)
          connectionShouldStillBeUsable()
        })
      "not apply max-content-length to the content-length of a response to HEAD"
        .inAssertAllStagesStopped(new TestSetup with NetProbes {
          override def settings: ClientConnectionSettings =
            super.settings.withParserSettings(super.settings.parserSettings.withMaxContentLength(4))
          user.emitRequest(HttpRequest(HttpMethods.HEAD, "https://www.example.com/"))
          network.expect[HeadersFrame]().streamId shouldBe 1
          network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "200"), `Content-Length`(6)))
          val response = user.expectResponse()
          network.sendDATA(1, endStream = true, ByteString.empty)
          // the first DATA frame always raises the connection-level window, and the ended stream gets no update
          network.expectWindowUpdate()
          response.entity.toStrict(3.seconds).futureValue.data shouldBe ByteString.empty
          connectionShouldStillBeUsable()
        })
      "not apply max-content-length to a response entity without a declared content-length"
        .inAssertAllStagesStopped(new WaitingForResponseWithSizeLimit {
          network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200")))
          val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
          network.sendDATA(TheStreamId, endStream = true, ByteString("abcdef"))
          entityDataIn.expectBytes(ByteString("abcdef"))
          entityDataIn.expectComplete()
        })
      "handle content-length and content-type of incoming response".inAssertAllStagesStopped(new WaitingForResponse {
        network.sendHEADERS(TheStreamId, endStream = false,
          Seq(
            RawHeader(":status", "200"),
            `Content-Type`(ContentTypes.`application/json`),
            `Content-Length`(2000)))

        val response = user.expectResponse()
        response.entity.contentType should ===(ContentTypes.`application/json`)

        // FIXME: contentLength is not reported in all cases with HTTP/2
        // see https://github.com/akka/akka-http/issues/3843
        // response.entity.isIndefiniteLength should ===(false)
        // response.entity.contentLengthOption should ===(Some(2000L))

        network.sendDATA(TheStreamId, endStream = false, ByteString("x" * 1000))
        network.sendDATA(TheStreamId, endStream = true, ByteString("x" * 1000))

        val entityDataIn = ByteStringSinkProbe(response.entity.dataBytes)
        entityDataIn.expectBytes(2000)
        entityDataIn.expectComplete()
      })

      "retain typed Content-Range on a single-part 206 response" in StreamTestKit.assertAllStagesStopped {
        val setup = new TestSetup with NetProbes
        val network = setup.network
        val user = setup.user
        try {
          val request = Get("https://www.example.com/document").withHeaders(headers.Range(headers.ByteRange(2, 4)))
          user.emitRequest(request)
          network.expectDecodedResponseHEADERSPairs(1) should contain("range" -> "bytes=2-4")

          network.sendHEADERS(1, endStream = false,
            Seq(
              RawHeader(":status", "206"),
              RawHeader("content-range", "bytes 2-4/12"),
              `Content-Type`(ContentTypes.`application/octet-stream`)))
          val response = user.expectResponse()
          response.status shouldBe StatusCodes.PartialContent
          response.header[headers.`Content-Range`] shouldBe Some(headers.`Content-Range`(ContentRange(2, 4, 12)))
          val javaRange = response.getHeader(classOf[pekko.http.javadsl.model.headers.ContentRange]).get()
          javaRange.contentRange().getInstanceLength() shouldBe java.util.OptionalLong.of(12)

          val data = ByteStringSinkProbe(response.entity.dataBytes)
          network.sendDATA(1, endStream = true, ByteString("cde"))
          data.expectBytes(ByteString("cde"))
          data.expectComplete()
        } finally {
          network.fromNet.sendComplete()
          network.toNet.cancel()
        }
      }

      for (uploading <- Seq(false, true)) {
        val request = if (uploading) "an upload" else "a request without content"
        s"release the stream of $request after a zero-length response with trailers".inAssertAllStagesStopped(
          new TestSetup(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)) with NetProbes {
            val upload = TestPublisher.probe[ByteString]()
            user.emitRequest(
              if (uploading)
                Post("/", HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
              else Get("/"))
            network.expect[HeadersFrame]().streamId shouldBe 1

            network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "200"), `Content-Length`(0)))
            user.expectResponse().entity.isStrict() shouldBe true
            network.sendHEADERS(1, endStream = true, Seq(RawHeader("x-trailer", "value")))

            if (uploading) {
              upload.sendNext(ByteString("abc"))
              network.expectDATA(1, endStream = false, ByteString("abc"))
              upload.sendComplete()
              network.expectDATA(1, endStream = true, ByteString.empty)
            }

            // the peer allows a single stream, so this needs the first one to be released
            connectionShouldStillBeUsable()
          })
      }
      for ((errorCode, status) <- Seq(
          ErrorCode.REFUSED_STREAM -> StatusCodes.ServiceUnavailable,
          ErrorCode.INTERNAL_ERROR -> StatusCodes.BadGateway))
        s"fail only the request if the peer resets its stream with $errorCode before the response".inAssertAllStagesStopped(
          new TestSetup with NetProbes {
            user.emitRequest(Get("/"))
            val streamId = network.expect[HeadersFrame]().streamId

            network.sendRST_STREAM(streamId, errorCode)
            expectResetResponse(streamId, errorCode, status)

            connectionShouldStillBeUsable()
          })
      "fail entity stream if peer sends RST_STREAM frame".inAssertAllStagesStopped(new WaitingForResponseData {
        val data1 = ByteString("abcdef")
        network.sendDATA(TheStreamId, endStream = false, data1)

        entityDataIn.expectBytes(data1)

        network.sendRST_STREAM(TheStreamId, ErrorCode.INTERNAL_ERROR)
        val error = entityDataIn.expectError()
        error.getMessage shouldBe "Stream with ID [1] was closed by peer with code INTERNAL_ERROR(0x02)"
      })
      "not fail the whole connection when one stream is RST twice".inAssertAllStagesStopped(new WaitingForResponseData {
        network.sendRST_STREAM(TheStreamId, ErrorCode.INTERNAL_ERROR)
        val error = entityDataIn.expectError()
        error.getMessage shouldBe "Stream with ID [1] was closed by peer with code INTERNAL_ERROR(0x02)"

        // https://http2.github.io/http2-spec/#StreamStates
        // Endpoints MUST ignore WINDOW_UPDATE or RST_STREAM frames received in this state,
        network.sendRST_STREAM(TheStreamId, ErrorCode.STREAM_CLOSED)

        connectionShouldStillBeUsable()
      })
      "not fail the whole connection when data frames are received after stream was cancelled".inAssertAllStagesStopped(
        new WaitingForResponseData {
          entityDataIn.cancel()
          network.expectRST_STREAM(TheStreamId)

          val data = ByteString("test")
          network.sendDATA(TheStreamId, endStream = false, data)

          // DATA already in flight does not reopen the stream, but still consumes connection credit.
          val returnedCredit =
            settings.http2Settings.incomingConnectionLevelBufferSize - Http2Protocol.InitialWindowSize + data.length
          network.expect[WindowUpdateFrame]() shouldBe WindowUpdateFrame(Http2Protocol.NoStreamId, returnedCredit)

          connectionShouldStillBeUsable()
        })
      "send RST_STREAM if entity stream is canceled".inAssertAllStagesStopped(new WaitingForResponseData {
        val data1 = ByteString("abcdef")
        network.sendDATA(TheStreamId, endStream = false, data1)
        entityDataIn.expectBytes(data1)

        // the first DATA frame raises the connection-level and the stream-level window
        network.expectWindowUpdate()
        network.expectWindowUpdate()

        entityDataIn.cancel()
        network.expectRST_STREAM(TheStreamId, ErrorCode.CANCEL)
      })
      "send out WINDOW_UPDATE frames when request data is read so that the stream doesn't stall".inAssertAllStagesStopped(
        new WaitingForResponseData {
          (1 to 10).foreach { _ =>
            val bytesSent = network.sendWindowFullOfData(TheStreamId)
            bytesSent should be > 0
            entityDataIn.expectBytes(bytesSent)
            network.pollForWindowUpdates(10.millis)
            network.remainingWindowForIncomingData(TheStreamId) should be > 0
          }
        })
      "backpressure until response entity stream is read (don't send out unlimited WINDOW_UPDATE before)".inAssertAllStagesStopped(
        new WaitingForResponseData {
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
        new WaitingForResponseData {
          val data1 = ByteString("abcdef")
          network.sendDATA(TheStreamId, endStream = false, data1)
          entityDataIn.expectBytes(data1)

          network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader("grpc-status", "0")))
          // This '.request(1)' can be removed when we move to Akka 2.6, since that has
          // https://github.com/akka/akka/pull/28467
          entityDataIn.request(1)
          entityDataIn.expectComplete()
        })
      "send data frames to entity stream and consume trailing headers".inAssertAllStagesStopped(new WaitingForResponse {
        network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val chunksIn =
          user.expectResponse()
            .entity.asInstanceOf[Chunked]
            .chunks.runWith(TestSink[ChunkStreamPart]()(system.classicSystem))
        val data1 = ByteString("abcdef")
        network.sendDATA(TheStreamId, endStream = false, data1)
        chunksIn.request(2)
        chunksIn.expectNext() should be(Chunk(data1))

        network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader("grpc-status", "0")))

        val last = chunksIn.expectNext()
        last.asInstanceOf[LastChunk].trailer.head should be(RawHeader("grpc-status", "0"))

        chunksIn.expectComplete()
      })
      abstract class WaitingForResponseDataWithContentLength extends WaitingForResponse {
        network.sendHEADERS(TheStreamId, endStream = false,
          Seq(RawHeader(":status", "200"), RawHeader("content-length", "6")))
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        network.sendDATA(TheStreamId, endStream = false, ByteString("abc"))
        entityDataIn.expectBytes(ByteString("abc"))
        // the first DATA frame raises the connection-level and the stream-level window
        network.expectWindowUpdate()
        network.expectWindowUpdate()

        def expectMismatch(): Unit =
          entityDataIn.expectError().getMessage should include("response content does not match its content-length")
      }
      "fail entity stream and reset the stream if more DATA arrives than the content-length announces"
        .inAssertAllStagesStopped(new WaitingForResponseDataWithContentLength {
          network.sendDATA(TheStreamId, endStream = false, ByteString("defg"))
          network.expectRST_STREAM(TheStreamId, ErrorCode.PROTOCOL_ERROR)
          expectMismatch()
          connectionShouldStillBeUsable()
        })
      "fail entity stream if DATA ends before the content-length is reached"
        .inAssertAllStagesStopped(new WaitingForResponseDataWithContentLength {
          network.sendDATA(TheStreamId, endStream = true, ByteString("de"))
          expectMismatch()
          // the stream is closed on both sides, so the next frame is the next request and not an RST_STREAM
          connectionShouldStillBeUsable()
        })
      "fail entity stream if trailing headers end it before the content-length is reached"
        .inAssertAllStagesStopped(new WaitingForResponseDataWithContentLength {
          network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader("grpc-status", "0")))
          expectMismatch()
          connectionShouldStillBeUsable()
        })
      "fail entity stream if HEADERS end the response although its content-length announces content"
        .inAssertAllStagesStopped(new WaitingForResponse {
          network.sendHEADERS(TheStreamId, endStream = true,
            Seq(RawHeader(":status", "200"), RawHeader("content-length", "6")))
          val response = user.expectResponse()
          response.status shouldBe StatusCodes.OK
          val entityDataIn = ByteStringSinkProbe(response.entity.dataBytes)
          entityDataIn.ensureSubscription()
          entityDataIn.expectError().getMessage should include("response content does not match its content-length")
          connectionShouldStillBeUsable()
        })
      for (status <- Seq("100", "103"))
        s"fail the connection if an informational $status response with a content-length ends the stream"
          .inAssertAllStagesStopped(new WaitingForResponse {
            network.sendHEADERS(TheStreamId, endStream = true,
              Seq(RawHeader(":status", status), RawHeader("content-length", "6")))
            network.expectGOAWAY()._2 shouldBe ErrorCode.PROTOCOL_ERROR
          })
      "reset the stream if DATA follows a response with content-length 0"
        .inAssertAllStagesStopped(new WaitingForResponse {
          network.sendHEADERS(TheStreamId, endStream = false,
            Seq(RawHeader(":status", "200"), RawHeader("content-length", "0")))
          val response = user.expectResponse()
          response.status shouldBe StatusCodes.OK
          // the empty entity is complete as announced, so only the stream is reset
          response.entity shouldBe HttpEntity.Empty
          network.sendDATA(TheStreamId, endStream = false, ByteString("abc"))
          network.expectRST_STREAM(TheStreamId, ErrorCode.PROTOCOL_ERROR)
          network.expectWindowUpdate()
          connectionShouldStillBeUsable()
        })
      "give an empty entity to a 304 response whose HEADERS end the stream with a content-length"
        .inAssertAllStagesStopped(new WaitingForResponse {
          network.sendHEADERS(TheStreamId, endStream = true,
            Seq(RawHeader(":status", "304"), RawHeader("content-length", "6")))
          val response = user.expectResponse()
          response.status shouldBe StatusCodes.NotModified
          response.entity.toStrict(3.seconds).futureValue.data shouldBe ByteString.empty
          connectionShouldStillBeUsable()
        })
      for (endInHeaders <- Seq(true, false))
        s"stop the upload if a response ended by ${if (endInHeaders) "HEADERS" else "DATA"} misses its content-length"
          .inAssertAllStagesStopped(new TestSetup with NetProbes {
            val upload = TestPublisher.probe[ByteString]()
            user.emitRequest(Post("https://www.example.com/",
              HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
            network.expect[HeadersFrame]().streamId shouldBe 1
            network.sendHEADERS(1, endStream = endInHeaders,
              Seq(RawHeader(":status", "200"), RawHeader("content-length", "6")))
            val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
            if (!endInHeaders) network.sendDATA(1, endStream = true, ByteString.empty)
            network.expectRST_STREAM(1, ErrorCode.PROTOCOL_ERROR)
            upload.expectCancellationWithCause[Throwable]().getMessage should include(
              "response content does not match its content-length")
            entityDataIn.ensureSubscription()
            entityDataIn.expectError().getMessage should include("response content does not match its content-length")
          })
      for (endStream <- Seq(true, false))
        s"not expect the content a response to HEAD describes (END_STREAM in HEADERS = $endStream)"
          .inAssertAllStagesStopped(new TestSetup with NetProbes {
            user.emitRequest(HttpRequest(HttpMethods.HEAD, "https://www.example.com/"))
            network.expect[HeadersFrame]().streamId shouldBe 1
            network.sendHEADERS(1, endStream = endStream,
              Seq(RawHeader(":status", "200"), RawHeader("content-length", "6")))
            val response = user.expectResponse()
            response.entity shouldBe HttpEntity.Empty
            if (!endStream) {
              network.sendDATA(1, endStream = true, ByteString.empty)
              network.expectWindowUpdate()
            }
            connectionShouldStillBeUsable()
          })
      for (withEmptyData <- Seq(false, true))
        s"accept trailing HEADERS with END_STREAM on a response to HEAD (empty DATA first = $withEmptyData)"
          .inAssertAllStagesStopped(new TestSetup with NetProbes {
            user.emitRequest(HttpRequest(HttpMethods.HEAD, "https://www.example.com/"))
            network.expect[HeadersFrame]().streamId shouldBe 1
            network.sendHEADERS(1, endStream = false,
              Seq(RawHeader(":status", "200"), RawHeader("content-length", "6")))
            val response = user.expectResponse()
            response.status shouldBe StatusCodes.OK
            response.entity shouldBe HttpEntity.Empty
            if (withEmptyData) {
              network.sendDATA(1, endStream = false, ByteString.empty)
              network.pollForWindowUpdates(10.millis)
            }
            network.sendHEADERS(1, endStream = true, Seq(RawHeader("grpc-status", "0")))
            connectionShouldStillBeUsable()
          })
      for (remoteEndsFirst <- Seq(true, false))
        s"finish an active upload around a HEAD response ended by trailing HEADERS (remote first = $remoteEndsFirst)"
          .inAssertAllStagesStopped(new TestSetup with NetProbes {
            val upload = TestPublisher.probe[ByteString]()
            user.emitRequest(HttpRequest(
              HttpMethod.custom("HEAD"),
              "https://www.example.com/",
              entity = HttpEntity.Chunked.fromData(
                ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
            network.expect[HeadersFrame]().streamId shouldBe 1
            network.sendHEADERS(1, endStream = false,
              Seq(RawHeader(":status", "200"), RawHeader("content-length", "6")))
            val response = user.expectResponse()
            response.status shouldBe StatusCodes.OK
            response.entity shouldBe HttpEntity.Empty
            if (remoteEndsFirst)
              network.sendHEADERS(1, endStream = true, Seq(RawHeader("grpc-status", "0")))
            upload.sendNext(ByteString("tail"))
            network.expectDATA(1, endStream = false, ByteString("tail"))
            upload.sendComplete()
            network.expectDATA(1, endStream = true, ByteString.empty)
            if (!remoteEndsFirst)
              network.sendHEADERS(1, endStream = true, Seq(RawHeader("grpc-status", "0")))
            connectionShouldStillBeUsable()
          })
      "cancel an active upload when a malformed trailer follows a response to HEAD"
        .inAssertAllStagesStopped(new TestSetup with NetProbes {
          val upload = TestPublisher.probe[ByteString]()
          user.emitRequest(HttpRequest(
            HttpMethod.custom("HEAD"),
            "https://www.example.com/",
            entity = HttpEntity.Chunked.fromData(
              ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
          network.expect[HeadersFrame]().streamId shouldBe 1
          network.sendHEADERS(1, endStream = false,
            Seq(RawHeader(":status", "200"), RawHeader("content-length", "6")))
          user.expectResponse().entity shouldBe HttpEntity.Empty
          network.sendHEADERS(1, endStream = true, endHeaders = true,
            network.encodeHeaderPairs(Seq(":status" -> "200")))
          network.expectRST_STREAM(1, ErrorCode.PROTOCOL_ERROR)
          upload.expectCancellation()
          network.pollForWindowUpdates(10.millis)
          connectionShouldStillBeUsable()
        })
      for ((label, badTrailer) <- Seq(
          "pseudo-header" -> (":status" -> "200"),
          "connection-specific field" -> ("keep-alive" -> "timeout=5"),
          "response TE field" -> ("te" -> "trailers"),
          "invalid field value" -> ("x-result" -> " ok")))
        s"reset the stream on a malformed END_STREAM trailer ($label) after a response to HEAD"
          .inAssertAllStagesStopped(new TestSetup with NetProbes {
            user.emitRequest(HttpRequest(HttpMethods.HEAD, "https://www.example.com/"))
            network.expect[HeadersFrame]().streamId shouldBe 1
            network.sendHEADERS(1, endStream = false,
              Seq(RawHeader(":status", "200"), RawHeader("content-length", "6")))
            val response = user.expectResponse()
            response.status shouldBe StatusCodes.OK
            response.entity shouldBe HttpEntity.Empty
            network.sendHEADERS(1, endStream = true, endHeaders = true,
              network.encodeHeaderPairs(Seq(badTrailer)))
            network.expectRST_STREAM(1, ErrorCode.PROTOCOL_ERROR)
            network.pollForWindowUpdates(10.millis)
            connectionShouldStillBeUsable()
          })
      "fail the connection on a mid-stream HEADERS frame without END_STREAM after a response to HEAD"
        .inAssertAllStagesStopped(new TestSetup with NetProbes {
          user.emitRequest(HttpRequest(HttpMethods.HEAD, "https://www.example.com/"))
          network.expect[HeadersFrame]().streamId shouldBe 1
          network.sendHEADERS(1, endStream = false,
            Seq(RawHeader(":status", "200"), RawHeader("content-length", "6")))
          val response = user.expectResponse()
          response.status shouldBe StatusCodes.OK
          response.entity shouldBe HttpEntity.Empty
          network.sendHEADERS(1, endStream = false, Seq(RawHeader("x-mid-stream", "badvalue")))
          val goAway = network.expect[GoAwayFrame]()
          goAway.errorCode should ===(ErrorCode.PROTOCOL_ERROR)
          goAway.debug.utf8String should ===("Got unexpected mid-stream HEADERS frame")
          network.toNet.expectComplete()
        })
      for (endInData <- Seq(false, true))
        s"reset the stream if non-empty DATA follows a response to HEAD (END_STREAM in DATA = $endInData)"
          .inAssertAllStagesStopped(new TestSetup with NetProbes {
            user.emitRequest(HttpRequest(HttpMethods.HEAD, "https://www.example.com/"))
            network.expect[HeadersFrame]().streamId shouldBe 1
            network.sendHEADERS(1, endStream = false,
              Seq(RawHeader(":status", "200"), RawHeader("content-length", "6")))
            val response = user.expectResponse()
            response.status shouldBe StatusCodes.OK
            response.entity shouldBe HttpEntity.Empty
            network.sendDATA(1, endStream = endInData, ByteString("abcdef"))
            network.expectRST_STREAM(1, ErrorCode.PROTOCOL_ERROR)
            network.pollForWindowUpdates(10.millis)
            connectionShouldStillBeUsable()
          })
      for (regularHeader <- Seq(RawHeader("content-length", "0"), RawHeader("content-type", "text/plain")))
        s"fail the connection if :status appears after ${regularHeader.lowercaseName}"
          .inAssertAllStagesStopped(new WaitingForResponse {
            network.sendHEADERS(TheStreamId, endStream = true,
              Seq(regularHeader, RawHeader(":status", "200")))
            network.expectGOAWAY()._2 shouldBe ErrorCode.PROTOCOL_ERROR
          })
      // RFC 9113 section 8.2.2: only a request may have a TE field
      for (teValue <- Seq("trailers", "Trailers"))
        s"fail the connection if a response has the header 'te: $teValue'"
          .inAssertAllStagesStopped(new WaitingForResponse {
            network.sendHEADERS(TheStreamId, endStream = true,
              Seq(RawHeader(":status", "200"), RawHeader("te", teValue)))
            network.expectGOAWAY()._2 shouldBe ErrorCode.PROTOCOL_ERROR
          })
      for (length <- Seq("+6", "-6", "six", "9223372036854775808"))
        s"reject a response with the invalid content-length '$length'"
          .inAssertAllStagesStopped(new WaitingForResponse {
            network.sendHEADERS(TheStreamId, endStream = false,
              Seq(RawHeader(":status", "200"), RawHeader("content-length", length)))
            network.expectGOAWAY()._2 shouldBe ErrorCode.PROTOCOL_ERROR
          })
    }

    "support streaming for sending request entity data" should {
      abstract class WaitingForRequestData extends TestSetup {
        val entityDataOut = TestPublisher.probe[ByteString]()
        user.emitRequest(Post("/",
          HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut))))
        val TheStreamId = network.expect[HeadersFrame]().streamId
      }
      "encode Content-Length and Content-Type headers".inAssertAllStagesStopped(new TestSetup {
        val request = Post("/", HttpEntity(ContentTypes.`application/octet-stream`, ByteString("abcde")))
        user.emitRequest(request)
        val pairs = network.expectDecodedResponseHEADERSPairs(streamId = 0x1, endStream = false).toMap
        pairs should contain(":method" -> "POST")
        pairs should contain("content-length" -> "5")
        pairs should contain("content-type" -> "application/octet-stream")
      })
      "send entity data as data frames".inAssertAllStagesStopped(new WaitingForRequestData {
        val data1 = ByteString("abcd")
        entityDataOut.sendNext(data1)
        network.expectDATA(TheStreamId, endStream = false, data1)

        val data2 = ByteString("efghij")
        entityDataOut.sendNext(data2)
        network.expectDATA(TheStreamId, endStream = false, data2)

        entityDataOut.sendComplete()
        network.expectDATA(TheStreamId, endStream = true, ByteString.empty)
      })
      "parse priority frames".inAssertAllStagesStopped(new WaitingForRequestData {
        network.sendPRIORITY(TheStreamId, exclusiveFlag = true, 0, 5)
        entityDataOut.sendComplete()
        network.expectDATA(TheStreamId, endStream = true, ByteString.empty)
      })
      "cancel entity data source when peer sends RST_STREAM".inAssertAllStagesStopped(new WaitingForRequestData {
        val data1 = ByteString("abcd")
        entityDataOut.sendNext(data1)
        network.expectDATA(TheStreamId, endStream = false, data1)

        network.sendRST_STREAM(TheStreamId, ErrorCode.INTERNAL_ERROR)
        val cause = entityDataOut.expectCancellationWithCause[PeerClosedStreamException]()
        cause.streamId shouldBe TheStreamId
        cause.numericErrorCode shouldBe ErrorCode.INTERNAL_ERROR.id
        expectResetResponse(TheStreamId, ErrorCode.INTERNAL_ERROR, StatusCodes.BadGateway)

        connectionShouldStillBeUsable()
      })
      "cancel entity data source and fail the response entity when peer sends RST_STREAM during the response"
        .inAssertAllStagesStopped(new WaitingForRequestData {
          network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200")))
          val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
          entityDataIn.ensureSubscription()
          network.sendRST_STREAM(TheStreamId, ErrorCode.INTERNAL_ERROR)
          entityDataOut.expectCancellationWithCause[PeerClosedStreamException]().numericErrorCode shouldBe
          ErrorCode.INTERNAL_ERROR.id
          entityDataIn.expectError() shouldBe a[PeerClosedStreamException]

          connectionShouldStillBeUsable()
        })
      "cancel entity data source regularly and fail the request when peer sends RST_STREAM with CANCEL"
        .inAssertAllStagesStopped(new WaitingForRequestData {
          network.sendRST_STREAM(TheStreamId, ErrorCode.CANCEL)
          entityDataOut.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
          expectResetResponse(TheStreamId, ErrorCode.CANCEL, StatusCodes.BadGateway)

          connectionShouldStillBeUsable()
        })
      "cancel entity data source regularly when peer asks to stop sending after a complete response"
        .inAssertAllStagesStopped(new WaitingForRequestData {
          network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200")))
          val response = user.expectResponse()
          network.sendDATA(TheStreamId, endStream = true, ByteString("done"))
          // RFC 9113, section 8.1
          network.sendRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)
          entityDataOut.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
          response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe ByteString("done")
        })
      "cancel entity data source with the failure of the connection".inAssertAllStagesStopped(
        new WaitingForRequestData {
          val cause = new IOException("network side failure marker")
          network.toNet.cancel(cause)
          entityDataOut.expectCancellationWithCause[IOException]() shouldBe theSameInstanceAs(cause)
        })
      "cancel entity data source with the reason when a GOAWAY excludes the request".inAssertAllStagesStopped(
        new WaitingForRequestData {
          network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR))
          entityDataOut.expectCancellationWithCause[GoAwayExcludedStreamException]().streamId shouldBe TheStreamId
        })
      "fail only the request if the peer refuses its stream while the entity is being sent".inAssertAllStagesStopped(
        new WaitingForRequestData {
          network.sendRST_STREAM(TheStreamId, ErrorCode.REFUSED_STREAM)
          entityDataOut.expectCancellation()
          expectResetResponse(TheStreamId, ErrorCode.REFUSED_STREAM, StatusCodes.ServiceUnavailable)

          connectionShouldStillBeUsable()
        })
      "give back the connection-level credit of unread response data if a WINDOW_UPDATE overflow resets the stream"
        .inAssertAllStagesStopped(new WaitingForRequestData {
          // The data sent below takes up more than half of this buffer, so the client only grants connection-level
          // credit again once that data has stopped counting as buffered.
          override def settings: ClientConnectionSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(100000))

          // the response starts while the request is still being sent, and its entity is not read
          network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200")))
          val responseEntity = user.expectResponse().entity
          (1 to 4).foreach(_ => network.sendDATA(TheStreamId, endStream = false, ByteString("0" * 15000)))

          // An increment that takes the window of the stream above 2^31-1 is a stream error (RFC 9113, section 6.9.1).
          // Sent as a raw frame, since the test side's window tracking would reject it.
          network.sendFrame(WindowUpdateFrame(TheStreamId, Int.MaxValue))
          network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)
          entityDataOut.expectCancellation()

          network.expectWindowUpdate()
          network.remainingWindowForIncomingDataOnConnection shouldBe 100000

          ByteStringSinkProbe(responseEntity.dataBytes).expectError() shouldBe a[LocallyResetStreamException]
          connectionShouldStillBeUsable()
        })
      "handle RST_STREAM while waiting for a window update".inAssertAllStagesStopped(new WaitingForRequestData {
        val entitySize = 70000
        entityDataOut.sendNext(ByteString(Array.fill[Byte](entitySize)(0x23))) // 70000 > Http2Protocol.InitialWindowSize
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

        expectResetResponse(TheStreamId, ErrorCode.CANCEL, StatusCodes.BadGateway)
        connectionShouldStillBeUsable()
      })
      "handle unknown frames while waiting for a window update".inAssertAllStagesStopped(new WaitingForRequestData {
        user.emitRequest(Get("/secondRequest"))
        val otherRequestStreamId = network.expect[HeadersFrame]().streamId

        val entitySize = 70000
        entityDataOut.sendNext(ByteString(Array.fill[Byte](entitySize)(0x23))) // 70000 > Http2Protocol.InitialWindowSize
        network.sendWINDOW_UPDATE(TheStreamId, 10000) // enough window for the stream but not for the window

        network.expectDATA(TheStreamId, false, Http2Protocol.InitialWindowSize)

        // enough stream-level WINDOW, but too little connection-level WINDOW
        network.expectNoBytes(100.millis)

        // now the stream handler is in the OpenSendingData state, and waiting for the
        // response headers, unexpectedly send response data:
        network.sendDATA(TheStreamId, endStream = false, ByteString("surprise!"))

        entityDataOut.expectCancellationWithCause[Http2Compliance.Http2ConnectionErrorException]()
        val (_, errorCode) = network.expectGOAWAY(otherRequestStreamId)
        errorCode should ===(ErrorCode.PROTOCOL_ERROR)

        // a connection error closes the connection (RFC 9113, section 5.4.1), so the other request fails as well
        network.toNet.expectComplete()
        user.responseIn.expectSubscriptionAndError() shouldBe a[Http2Compliance.Http2ProtocolException]
      })

      abstract class StreamingRequestSent extends TestSetup {
        val streamId = 0x1
        val requestStream = TestPublisher.probe[ByteString]()
        user.emitRequest(HttpRequest(entity = HttpEntity(ContentTypes.`application/octet-stream`,
          Source.fromPublisher(requestStream))))
        network.expectDecodedHEADERS(streamId, endStream = false)
        requestStream.expectRequest()
      }
      "send RST_STREAM when request entity data stream fails immediately" in new StreamingRequestSent {
        EventFilter[RuntimeException](pattern = "Substream 1 failed with .*", occurrences = 1).intercept {
          requestStream.sendError(new RuntimeException("boom"))
          network.expectRST_STREAM(streamId, ErrorCode.INTERNAL_ERROR)
        }
      }

      "send RST_STREAM when request entity data stream fails" in new StreamingRequestSent {
        requestStream.sendNext(ByteString("abc"))
        network.expectDATA(streamId, false, ByteString("abc"))

        EventFilter[RuntimeException](pattern = "Substream 1 failed with .*", occurrences = 1).intercept {
          requestStream.sendError(new RuntimeException("boom"))
          network.expectRST_STREAM(streamId, ErrorCode.INTERNAL_ERROR)
        }
      }

      abstract class RequestFailsAfterResponseStarted(endResponse: Boolean) extends StreamingRequestSent {
        network.sendHEADERS(streamId, endStream = false, endHeaders = true,
          network.encodeHeaderPairs(Seq(":status" -> "200")))
        val responseData = user.expectResponse().entity.dataBytes.runWith(TestSink[ByteString]())
        network.sendDATA(streamId, endStream = false, ByteString("one"))
        responseData.requestNext(ByteString("one"))
        network.expectWindowUpdate()
        network.expectWindowUpdate()
        // the entity fetches one part ahead, so the last one stays in the buffer of the connection
        network.sendDATA(streamId, endStream = false, ByteString("two"))
        network.sendDATA(streamId, endStream = endResponse, ByteString("three"))

        val problem = new RuntimeException("no more data")
        EventFilter[RuntimeException](pattern = "Substream 1 failed with .*", occurrences = 1).intercept {
          requestStream.sendError(problem)
          network.expectRST_STREAM(streamId, ErrorCode.INTERNAL_ERROR)
        }

        def expectConnectionToBeUsable(): Unit = {
          user.emitRequest(Get("/next"))
          network.expectDecodedHEADERS(3, endStream = true)
          network.sendHEADERS(3, endStream = true, endHeaders = true,
            network.encodeHeaderPairs(Seq(":status" -> "204")))
          user.expectResponse().status shouldBe StatusCodes.NoContent
        }
      }
      "fail the entity of a response that is still being received when the request entity fails" in
      new RequestFailsAfterResponseStarted(endResponse = false) {
        responseData.request(3)
        Iterator.continually(responseData.expectNextOrError()).collectFirst { case Left(cause) => cause } shouldBe
        Some(problem)
        expectConnectionToBeUsable()
      }
      "deliver a response that has been received completely when the request entity fails" in
      new RequestFailsAfterResponseStarted(endResponse = true) {
        responseData.request(2)
        responseData.expectNext(ByteString("two"), ByteString("three"))
        responseData.expectComplete()
        expectConnectionToBeUsable()
      }
    }

    "stop sending the request entity when the application cancels the response entity" should {
      abstract class ResponseDuringUpload(requestEntity: Source[ByteString, ?] => RequestEntity)
          extends TestSetup with NetProbes {
        val entityDataOut = TestPublisher.probe[ByteString]()
        user.emitRequest(Post("/", requestEntity(Source.fromPublisher(entityDataOut))))
        val TheStreamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val responseData = user.expectResponse().entity.dataBytes.runWith(TestSink[ByteString]())

        // the stream-level window allows more than the connection-level window, so the stream waits in the multiplexer
        def fillConnectionWindow(): Unit = {
          network.sendWINDOW_UPDATE(TheStreamId, 10000)
          network.expectDATA(TheStreamId, endStream = false, Http2Protocol.InitialWindowSize)
        }

        def cancelResponse(): Unit = {
          responseData.cancel()
          network.expectRST_STREAM(TheStreamId, ErrorCode.CANCEL)
        }
      }
      val streamed = HttpEntity(ContentTypes.`application/octet-stream`, _: Source[ByteString, ?])
      val moreThanTheWindow = ByteString(new Array[Byte](Http2Protocol.InitialWindowSize + 5000))

      "while it waits for more data".inAssertAllStagesStopped(new ResponseDuringUpload(streamed) {
        entityDataOut.expectRequest()
        cancelResponse()
        entityDataOut.expectCancellation()
        connectionShouldStillBeUsable()
      })
      "with the failure of the application".inAssertAllStagesStopped(new ResponseDuringUpload(streamed) {
        val cause = new RuntimeException("no use for the response")
        responseData.cancel(cause)
        network.expectRST_STREAM(TheStreamId, ErrorCode.CANCEL)
        entityDataOut.expectCancellationWithCause[RuntimeException]() shouldBe theSameInstanceAs(cause)
        connectionShouldStillBeUsable()
      })
      "while data is waiting for the connection window".inAssertAllStagesStopped(new ResponseDuringUpload(streamed) {
        entityDataOut.sendNext(moreThanTheWindow)
        fillConnectionWindow()
        cancelResponse()
        entityDataOut.expectCancellation()

        // the rest of the data must not be sent any more
        network.sendWINDOW_UPDATE(0, 10000)
        connectionShouldStillBeUsable()
      })
      "while a strict entity is waiting for the connection window".inAssertAllStagesStopped(
        new ResponseDuringUpload(_ => HttpEntity(moreThanTheWindow)) {
          fillConnectionWindow()
          cancelResponse()

          network.sendWINDOW_UPDATE(0, 10000)
          connectionShouldStillBeUsable()
        })
    }

    "respect flow-control" should {
      "accept window updates when done sending the request".inAssertAllStagesStopped(new TestSetup {
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(0x1, endStream = true)

        // Server randomly sends a window update even though we're already done sending the request,
        // which may happen since window updating is asynchronous:
        network.sendWINDOW_UPDATE(0x1, 20)
        network.sendHEADERS(0x1, endStream = true, endHeaders = true,
          network.encodeHeaderPairs(Seq((":status", "200"))))
        user.expectResponse()
      })

      for (streamId <- Seq(0, 1))
        s"close the connection after a WINDOW_UPDATE with a zero increment on stream $streamId".inAssertAllStagesStopped(
          new TestSetup {
            user.emitRequest(Get("/"))
            network.expect[HeadersFrame]().streamId shouldBe 1
            network.sendWINDOW_UPDATE(streamId, 0)

            network.expectGOAWAY(1)._2 shouldBe ErrorCode.PROTOCOL_ERROR
            network.toNet.expectComplete()
            user.responseIn.expectSubscriptionAndError() shouldBe a[Http2Compliance.Http2ProtocolException]
          })
    }

    "send settings" should {
      abstract class SettingsSetup extends TestSetupWithoutHandshake with NetProbes {
        def expectSetting(expected: Setting): Unit = {
          network.toNet.expectBytes(Http2Protocol.ClientConnectionPreface)
          network.expectSETTINGS().settings should contain(expected)
        }
      }

      "disable Push via SETTINGS_ENABLE_PUSH" in new SettingsSetup {
        expectSetting(Setting(SettingIdentifier.SETTINGS_ENABLE_PUSH, 0))
      }

      "advertise the configured SETTINGS_MAX_HEADER_LIST_SIZE in the initial SETTINGS" in {
        val configured = 48 * 1024
        StreamTestKit.assertAllStagesStopped {
          val setup = new SettingsSetup {
            override def settings = super.settings.mapHttp2Settings(_.withMaxHeaderListSize(configured))
          }

          try setup.expectSetting(Setting(SettingIdentifier.SETTINGS_MAX_HEADER_LIST_SIZE, configured))
          finally {
            setup.network.fromNet.sendComplete()
            setup.network.toNet.cancel()
          }
        }
      }
    }

    "stop admitting requests only once the final rendered stream is admitted" in
    StreamTestKit.assertAllStagesStopped {
      val settings = ClientConnectionSettings(system).mapHttp2Settings(_.withCompletionTimeout(10.seconds))
      val parser = HttpHeaderParser(settings.parserSettings, system.log)
      val retired = Promise[Unit]()
      val retirement = new Http2Demux.RequestAdmissionRetirement(() => retired.success(()))
      val rendered = Promise[Int]()
      val admit = Promise[Unit]()
      val gate = Flow[Http2SubStream].mapAsync(1) { stream =>
        rendered.success(stream.streamId)
        admit.future.map(_ => stream)(ExecutionContext.parasitic)
      }

      val client = Http2Blueprint.httpLayerClient(parser, settings, system.log)
        .atop(BidiFlow.fromFlows(gate, Flow[Http2SubStream]))
        .atop(BidiFlow.fromGraph(
          new Http2ClientDemux(settings.http2Settings, parser, settings.parserSettings.customStatusCodes)))
        .addAttributes(Attributes(ClientStreamIds.Limit(1)).and(Attributes(retirement)))
      val requests = TestPublisher.probe[HttpRequest]()
      val responses = TestSubscriber.probe[HttpResponse]()
      val framesIn = TestPublisher.probe[FrameEvent]()
      val framesOut = TestSubscriber.probe[FrameEvent]()
      val peer = Flow.fromSinkAndSource(Sink.fromSubscriber(framesOut), Source.fromPublisher(framesIn))
      Source.fromPublisher(requests)
        .via(client.join(peer))
        .to(Sink.fromSubscriber(responses))
        .run()

      try {
        framesOut.requestNext() shouldBe a[SettingsFrame]
        framesIn.sendNext(SettingsFrame(Nil))
        framesIn.sendNext(SettingsAckFrame(Nil))
        framesOut.requestNext() shouldBe SettingsAckFrame(Nil)

        requests.sendNext(Get("https://www.example.com/retire"))
        rendered.future.futureValue shouldBe 1
        // The final substream has been rendered, but cannot have entered the demux yet.
        retirement.isRetired shouldBe false

        admit.success(())
        val sent = framesOut.requestNext() match {
          case headers: ParsedHeadersFrame => headers
          case frame                       => fail(s"Expected request HEADERS, got $frame")
        }
        sent.streamId shouldBe 1
        sent.endStream shouldBe true
        sent.keyValuePairs should contain(":path" -> "/retire")
        retired.future.futureValue

        framesIn.sendNext(ParsedHeadersFrame(1, endStream = true, keyValuePairs = Seq(":status" -> "200"),
          priorityInfo = None, headerParseErrorDetails = None))
        responses.requestNext().status shouldBe StatusCodes.OK
      } finally {
        admit.trySuccess(())
        requests.sendComplete()
        framesIn.sendComplete()
        framesOut.cancel()
        responses.cancel()
      }
    }

    "complete a reset final stream with a generated 502 response and finish draining earlier responses cleanly" in
    StreamTestKit.assertAllStagesStopped {
      val settings = ClientConnectionSettings(system).mapHttp2Settings(_.withCompletionTimeout(10.seconds))
      val parser = HttpHeaderParser(settings.parserSettings, system.log)
      val client = Http2Blueprint.httpLayerClient(parser, settings, system.log)
        .atop(BidiFlow.fromGraph(
          new Http2ClientDemux(settings.http2Settings, parser, settings.parserSettings.customStatusCodes)))
        .addAttributes(Attributes(ClientStreamIds.Limit(3)))
      val requests = TestPublisher.probe[HttpRequest]()
      val responses = TestSubscriber.probe[HttpResponse]()
      val framesIn = TestPublisher.probe[FrameEvent]()
      val framesOut = TestSubscriber.probe[FrameEvent]()
      val peer = Flow.fromSinkAndSource(Sink.fromSubscriber(framesOut), Source.fromPublisher(framesIn))
      Source.fromPublisher(requests).via(client.join(peer)).to(Sink.fromSubscriber(responses)).run()

      try {
        framesOut.requestNext() shouldBe a[SettingsFrame]
        framesIn.sendNext(SettingsFrame(Nil))
        framesIn.sendNext(SettingsAckFrame(Nil))
        framesOut.requestNext() shouldBe SettingsAckFrame(Nil)

        requests.sendNext(Get("https://www.example.com/first"))
        framesOut.requestNext().asInstanceOf[ParsedHeadersFrame].streamId shouldBe 1
        requests.sendNext(Get("https://www.example.com/final"))
        framesOut.requestNext().asInstanceOf[ParsedHeadersFrame].streamId shouldBe 3

        framesIn.sendNext(ParsedHeadersFrame(1, endStream = true, keyValuePairs = Seq(":status" -> "200"),
          priorityInfo = None, headerParseErrorDetails = None))
        framesIn.sendNext(RstStreamFrame(3, ErrorCode.INTERNAL_ERROR))

        responses.requestNext().status shouldBe StatusCodes.OK
        val resetResponse = responses.requestNext()
        resetResponse.status shouldBe StatusCodes.BadGateway
        ByteStringSinkProbe(resetResponse.entity.dataBytes).expectError() match {
          case ex: PeerClosedStreamException =>
            ex.streamId shouldBe 3
            ex.numericErrorCode shouldBe ErrorCode.INTERNAL_ERROR.id
          case other => fail(s"Expected PeerClosedStreamException, got $other")
        }
        responses.request(1)
        responses.expectComplete()
      } finally {
        requests.sendComplete()
        framesIn.sendComplete()
        framesOut.cancel()
        responses.cancel()
      }
    }

    "isolate pre-header peer resets and upload failures per request on a retiring result-aware connection" in
    StreamTestKit.assertAllStagesStopped {
      val settings = ClientConnectionSettings(system).mapHttp2Settings(_.withCompletionTimeout(10.seconds))
      val client = Http2Blueprint.clientResultStack(
        settings, system.log, "https", Uri.Authority(Uri.Host("www.example.com")))
        .addAttributes(Attributes(ClientStreamIds.Limit(5)))
      val requests = TestPublisher.probe[HttpRequest]()
      val results = TestSubscriber.probe[Http2Blueprint.ClientResult]()
      val fromNet = TestPublisher.probe[ByteString]()
      val network = new Http2FrameHpackSupport {
        val frameProbeDelegate = Http2FrameProbe()
        def sendBytes(bytes: ByteString): Unit = fromNet.sendNext(bytes)
      }
      val peer = Flow.fromSinkAndSource(network.sink, Source.fromPublisher(fromNet))
      Source.fromPublisher(requests).via(client.join(peer)).to(Sink.fromSubscriber(results)).run()

      val upload = TestPublisher.probe[ByteString]()
      val uploadFailure = new RuntimeException("result-aware final upload boom") with scala.util.control.NoStackTrace
      try {
        results.request(4)
        network.expectBytes(Http2Protocol.ClientConnectionPreface)
        network.expectSETTINGS()
        network.sendFrame(SettingsFrame(Nil))
        network.expectSettingsAck()

        requests.sendNext(Get("https://www.example.com/first"))
        network.expect[HeadersFrame]().streamId shouldBe 1

        requests.sendNext(Get("https://www.example.com/reset"))
        network.expect[HeadersFrame]().streamId shouldBe 3

        requests.sendNext(Post("https://www.example.com/final",
          HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
        network.expect[HeadersFrame]().streamId shouldBe 5

        network.sendHEADERS(1, endStream = true, Seq(RawHeader(":status", "200")))
        network.sendRST_STREAM(3, ErrorCode.REFUSED_STREAM)
        EventFilter.error(pattern = "Substream 5 failed with.*", occurrences = 1).intercept {
          upload.ensureSubscription()
          upload.sendError(uploadFailure)
          network.expectRST_STREAM(5, ErrorCode.INTERNAL_ERROR)
        }

        val observed = (1 to 3).map(_ => results.expectNext())
        observed.collect { case Right(resp) => resp.status } shouldBe Seq(StatusCodes.OK)
        val failures = observed.collect { case Left(f) => f.cause }
        failures should contain(uploadFailure)
        failures.collect {
          case ex: PeerClosedStreamException => (ex.streamId, ex.numericErrorCode)
        } shouldBe Seq((3, ErrorCode.REFUSED_STREAM.id))

        results.expectComplete()
        network.expect[GoAwayFrame]() shouldBe GoAwayFrame(0, ErrorCode.NO_ERROR)
      } finally {
        requests.sendComplete()
        fromNet.sendComplete()
        results.cancel()
      }
    }

    "fail a retiring direct connection after draining earlier responses when the final upload fails before headers" in
    StreamTestKit.assertAllStagesStopped {
      val settings = ClientConnectionSettings(system).mapHttp2Settings(_.withCompletionTimeout(10.seconds))
      val parser = HttpHeaderParser(settings.parserSettings, system.log)
      val client = Http2Blueprint.httpLayerClient(parser, settings, system.log)
        .atop(BidiFlow.fromGraph(
          new Http2ClientDemux(settings.http2Settings, parser, settings.parserSettings.customStatusCodes)))
        .addAttributes(Attributes(ClientStreamIds.Limit(3)))
      val requests = TestPublisher.probe[HttpRequest]()
      val responses = TestSubscriber.probe[HttpResponse]()
      val framesIn = TestPublisher.probe[FrameEvent]()
      val framesOut = TestSubscriber.probe[FrameEvent]()
      val peer = Flow.fromSinkAndSource(Sink.fromSubscriber(framesOut), Source.fromPublisher(framesIn))
      Source.fromPublisher(requests).via(client.join(peer)).to(Sink.fromSubscriber(responses)).run()

      val upload = TestPublisher.probe[ByteString]()
      val uploadFailure = new RuntimeException("boom during final upload") with scala.util.control.NoStackTrace
      try {
        framesOut.requestNext() shouldBe a[SettingsFrame]
        framesIn.sendNext(SettingsFrame(Nil))
        framesIn.sendNext(SettingsAckFrame(Nil))
        framesOut.requestNext() shouldBe SettingsAckFrame(Nil)

        requests.sendNext(Get("https://www.example.com/first"))
        framesOut.requestNext().asInstanceOf[ParsedHeadersFrame].streamId shouldBe 1
        requests.sendNext(Post("https://www.example.com/final",
          HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
        framesOut.requestNext().asInstanceOf[ParsedHeadersFrame].streamId shouldBe 3

        framesIn.sendNext(ParsedHeadersFrame(1, endStream = true, keyValuePairs = Seq(":status" -> "200"),
          priorityInfo = None, headerParseErrorDetails = None))
        EventFilter.error(pattern = "Substream 3 failed with.*", occurrences = 1).intercept {
          upload.ensureSubscription()
          upload.sendError(uploadFailure)
          framesOut.requestNext() shouldBe RstStreamFrame(3, ErrorCode.INTERNAL_ERROR)
        }

        responses.requestNext().status shouldBe StatusCodes.OK
        responses.request(1)
        responses.expectError() shouldBe theSameInstanceAs(uploadFailure)
      } finally {
        requests.sendComplete()
        framesIn.sendComplete()
        framesOut.cancel()
        responses.cancel()
      }
    }

    Seq(false, true).foreach { failFinalUpload =>
      val last = if (failFinalUpload) "the failure of the final upload" else "the final response"
      s"deliver buffered responses and $last when the peer closes a retiring direct connection during a delayed cancellation" in
      StreamTestKit.assertAllStagesStopped {
        val settings = ClientConnectionSettings(system).mapHttp2Settings(_.withCompletionTimeout(10.seconds))
        val parser = HttpHeaderParser(settings.parserSettings, system.log)
        val client = Http2Blueprint.httpLayerClient(parser, settings, system.log)
          .atop(BidiFlow.fromGraph(
            new Http2ClientDemux(settings.http2Settings, parser, settings.parserSettings.customStatusCodes)))
          .addAttributes(Attributes(ClientStreamIds.Limit(3)))
          // much longer than the test, so the end of the peer's output always arrives first
          .addAttributes(Http.cancellationStrategyAttributeForDelay(1.minute))
        val requests = TestPublisher.probe[HttpRequest]()
        val responses = TestSubscriber.probe[HttpResponse]()
        val framesIn = TestPublisher.probe[FrameEvent]()
        val framesOut = TestSubscriber.probe[FrameEvent]()
        val peer = Flow.fromSinkAndSource(Sink.fromSubscriber(framesOut), Source.fromPublisher(framesIn))
        Source.fromPublisher(requests).via(client.join(peer)).to(Sink.fromSubscriber(responses)).run()

        def sendResponse(streamId: Int, status: String): Unit = {
          val _ =
            framesIn.sendNext(ParsedHeadersFrame(streamId, endStream = true, keyValuePairs = Seq(":status" -> status),
              priorityInfo = None, headerParseErrorDetails = None))
        }

        val upload = TestPublisher.probe[ByteString]()
        val uploadFailure = new RuntimeException("boom during final upload") with scala.util.control.NoStackTrace
        try {
          framesOut.requestNext() shouldBe a[SettingsFrame]
          framesIn.sendNext(SettingsFrame(Nil))
          framesIn.sendNext(SettingsAckFrame(Nil))
          framesOut.requestNext() shouldBe SettingsAckFrame(Nil)

          requests.sendNext(Get("https://www.example.com/first"))
          framesOut.requestNext().asInstanceOf[ParsedHeadersFrame].streamId shouldBe 1
          requests.sendNext(
            if (failFinalUpload)
              Post("https://www.example.com/final",
                HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload)))
            else Get("https://www.example.com/final"))
          framesOut.requestNext().asInstanceOf[ParsedHeadersFrame].streamId shouldBe 3

          sendResponse(1, "200")
          if (failFinalUpload)
            EventFilter.error(pattern = "Substream 3 failed with.*", occurrences = 1).intercept {
              upload.ensureSubscription()
              upload.sendError(uploadFailure)
              framesOut.requestNext() shouldBe RstStreamFrame(3, ErrorCode.INTERNAL_ERROR)
            }
          else sendResponse(3, "204")

          // The peer closes in answer to the end of our output, before the application has asked for any response.
          framesOut.requestNext() shouldBe GoAwayFrame(0, ErrorCode.NO_ERROR, ByteString.empty)
          framesOut.expectComplete()
          framesIn.sendComplete()

          responses.requestNext().status shouldBe StatusCodes.OK
          if (failFinalUpload) {
            responses.request(1)
            responses.expectError() shouldBe theSameInstanceAs(uploadFailure)
          } else {
            responses.requestNext().status shouldBe StatusCodes.NoContent
            responses.expectComplete()
          }
        } finally {
          requests.sendComplete()
          framesIn.sendComplete()
          framesOut.cancel()
          responses.cancel()
        }
      }
    }

    "respect settings" should {
      "apply a table resize beside an unsupported peer setting on a live TCP connection" in
      StreamTestKit.assertAllStagesStopped {
        val inventory = RawHeader("x-inventory", "ready")
        val requests = TestPublisher.probe[HttpRequest]()
        val responses = TestSubscriber.probe[HttpResponse]()
        val toClient = TestPublisher.probe[ByteString]()
        val frames = Http2FrameProbe()
        val peer = new NetworkSide(toClient, frames.plainDataProbe, frames)
        val peerFlow = Flow.fromSinkAndSource(peer.sink, Source.fromPublisher(toClient))
        val binding = Tcp(system).bindAndHandle(peerFlow, "127.0.0.1", 0).futureValue
        val remote = binding.localAddress
        val host = remote.getHostString
        val port = remote.getPort
        val client = Http().connectionTo(host).toPort(port).http2WithPriorKnowledge()

        def requestBlock(streamId: Int, path: String): ByteString = {
          responses.request(1)
          requests.sendNext(HttpRequest(uri = path, headers = List(inventory)))
          peer.expectHeaderBlock(streamId, endStream = true)
        }

        def expectOrdinaryRequest(block: ByteString, path: String): Unit = {
          val fields = peer.decodeHeaders(block)
          fields.filter(_._1.startsWith(":")) should contain theSameElementsAs Seq(
            ":method" -> "GET", ":scheme" -> "http", ":authority" -> s"$host:$port", ":path" -> path)
          fields.filter(_._1 == "x-inventory") shouldBe Seq("x-inventory" -> "ready")
          peer.decoder.endHeaderBlock() shouldBe false
        }

        try {
          val connection = Source.fromPublisher(requests).viaMat(client)(Keep.right)
            .toMat(Sink.fromSubscriber(responses))(Keep.left).run()
          connection.futureValue.remoteAddress.getPort shouldBe port
          peer.expectBytes(Http2Protocol.ClientConnectionPreface)
          peer.expectSETTINGS()
          peer.sendFrame(SettingsFrame(Nil))
          peer.sendFrame(SettingsAckFrame(Nil))
          peer.expectSettingsAck()

          expectOrdinaryRequest(requestBlock(1, "/before"), "/before")
          peer.sendHEADERS(1, endStream = true, List(RawHeader(":status", "200")))
          val before = responses.expectNext()
          before.protocol shouldBe HttpProtocols.`HTTP/2.0`
          before.status shouldBe StatusCodes.OK
          before.entity.isKnownEmpty shouldBe true

          // RFC 9113 sections 6.5 and 6.5.2: ignore only the unsupported setting, not the entire frame.
          // Advertise RFC 8441 SETTINGS_ENABLE_CONNECT_PROTOCOL=1, followed by SETTINGS_HEADER_TABLE_SIZE=0.
          val mixed = ByteString(0, 8, 0, 0, 0, 1, 0, 1, 0, 0, 0, 0)
          peer.sendFrame(FrameType.SETTINGS, Flags.NO_FLAGS, 0, mixed)
          peer.expectSettingsAck()

          // RFC 7541 section 4.2: the first affected field block starts with the table size update.
          val resized = requestBlock(3, "/after")
          resized.take(1) shouldBe ByteString(0x20)
          peer.decoder.setMaxHeaderTableSize(0)
          expectOrdinaryRequest(resized, "/after")

          val finalBody = ByteString("ordinary response")
          peer.sendHEADERS(3, endStream = false, List(RawHeader(":status", "200")))
          peer.sendDATA(3, endStream = true, finalBody)
          val after = responses.expectNext()
          after.protocol shouldBe HttpProtocols.`HTTP/2.0`
          after.status shouldBe StatusCodes.OK
          after.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe finalBody
          requests.sendComplete()
          responses.expectComplete()
          // The accepted peer only stops once its output ends too: if it has seen the FIN of the client before
          // the cancellation below, cancelling its completed input does nothing.
          peer.fromNet.sendComplete()
        } finally {
          try responses.cancel()
          finally {
            try peer.plainDataProbe.cancel()
            finally binding.unbind().futureValue
          }
        }
      }

      "continue an active upload while another request waits for its stream slot" in
      StreamTestKit.assertAllStagesStopped {
        val waitingRequest = Get("https://www.example.com/waiting")
        val waitingAtClientInput = Promise[Unit]()
        val pulledByClient = Promise[Unit]()
        def observeWaitingRequest(observed: Promise[Unit]): Flow[HttpRequest, HttpRequest, NotUsed] =
          Flow[HttpRequest].map { request =>
            if (request eq waitingRequest) observed.success(())
            request
          }

        val setup = new TestSetup(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)) with NetProbes {
          override def modifyClient(client: BidiFlow[HttpRequest, ByteString, ByteString, HttpResponse, NotUsed]) =
            BidiFlow.fromFlows(
              observeWaitingRequest(waitingAtClientInput)
                .buffer(1, OverflowStrategy.backpressure)
                .via(observeWaitingRequest(pulledByClient)),
              Flow[HttpResponse]).atop(client)
        }
        import setup._

        val upload = TestPublisher.probe[ByteString]()
        try {
          user.emitRequest(Post("https://www.example.com/upload",
            HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
          val postHeaders = network.expectDecodedResponseHEADERSPairs(1, endStream = false).toMap
          (postHeaders should contain).allOf(":method" -> "POST", ":path" -> "/upload")
          val firstPart = ByteString("first part")
          upload.sendNext(firstPart)
          network.expectDATA(1, endStream = false, firstPart)

          user.emitRequest(waitingRequest)
          waitingAtClientInput.future.futureValue
          val lastPart = ByteString("last part")
          upload.sendNext(lastPart)
          network.expectDATA(1, endStream = false, lastPart)
          upload.sendComplete()
          network.expectDATA(1, endStream = true, ByteString.empty)

          // The GET has reached the client input buffer, not the demux, which only pulls when it has capacity.
          // Use the ACK as a checkpoint without changing the limit: even now that the upload is half-closed,
          // the client must still not have pulled the GET or opened its stream.
          network.sendFrame(SettingsFrame(Nil))
          network.expectSettingsAck()
          pulledByClient.isCompleted shouldBe false
          network.sendHEADERS(1, endStream = true, Seq(RawHeader(":status", "201")))
          user.expectResponse().status shouldBe StatusCodes.Created

          val getHeaders = network.expectDecodedResponseHEADERSPairs(3, endStream = true).toMap
          (getHeaders should contain).allOf(":method" -> "GET", ":path" -> "/waiting")
          network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "200")))
          user.expectResponse().status shouldBe StatusCodes.OK

          user.requestOut.sendComplete()
          setup.expectGracefulCompletion()
        } finally {
          network.fromNet.sendComplete()
          network.toNet.cancel()
        }
      }

      // RFC 9113, section 6.5.2: values outside of the defined range are a connection error of type PROTOCOL_ERROR. A
      // server cannot push, so a client also treats SETTINGS_ENABLE_PUSH = 1 as such an error.
      Seq(
        ("SETTINGS_MAX_FRAME_SIZE below 2^14", SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, 16383),
        ("SETTINGS_MAX_FRAME_SIZE above 2^24-1", SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, 16777216),
        ("SETTINGS_ENABLE_PUSH other than 0 or 1", SettingIdentifier.SETTINGS_ENABLE_PUSH, 2),
        ("SETTINGS_ENABLE_PUSH of 1", SettingIdentifier.SETTINGS_ENABLE_PUSH, 1)).foreach {
        case (name, identifier, value) =>
          s"react on $name with PROTOCOL_ERROR".inAssertAllStagesStopped(new TestSetup with NetProbes {
            network.sendSETTING(identifier, value)

            // the GOAWAY is the next frame: the invalid SETTINGS frame is not acknowledged
            val goAwayFrame = network.expect[GoAwayFrame]()
            goAwayFrame.errorCode should ===(ErrorCode.PROTOCOL_ERROR)
            network.toNet.expectComplete()
          })
      }

      "accept valid SETTINGS_MAX_FRAME_SIZE and SETTINGS_ENABLE_PUSH values".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          Seq(
            SettingIdentifier.SETTINGS_MAX_FRAME_SIZE -> 16384,
            SettingIdentifier.SETTINGS_MAX_FRAME_SIZE -> 16777215,
            SettingIdentifier.SETTINGS_ENABLE_PUSH -> 0).foreach {
            case (identifier, value) =>
              network.sendSETTING(identifier, value)
              network.expectSettingsAck()
          }
          connectionShouldStillBeUsable()
        })

      "received SETTINGS_MAX_CONCURRENT_STREAMS should limit the number of outgoing streams".inAssertAllStagesStopped(
        new TestSetup(
          Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 3)) with NetProbes {
          val request = HttpRequest(uri = "https://www.example.com/")
          // server set a very small SETTINGS_MAX_CONCURRENT_STREAMS, so an attempt from the
          // client to open more streams should backpressure
          user.emitRequest(request)
          user.emitRequest(request)
          user.emitRequest(request)
          user.emitRequest(request) // this emit succeeds but is buffered

          // expect frames for 1 3 and 5
          network.expect[HeadersFrame]().streamId shouldBe 1
          network.expect[HeadersFrame]().streamId shouldBe 3
          network.expect[HeadersFrame]().streamId shouldBe 5
          // expect silence on the line
          network.expectNoBytes(100.millis)

          // close 1 and 3
          network.sendFrame(HeadersFrame(streamId = 1, endStream = true, endHeaders = true,
            HPackSpecExamples.C61FirstResponseWithHuffman, None))
          network.sendFrame(HeadersFrame(streamId = 3, endStream = true, endHeaders = true,
            HPackSpecExamples.C61FirstResponseWithHuffman, None))
          user.emitRequest(request)
          user.emitRequest(request)
          // expect 7 and 9 on the line
          network.expect[HeadersFrame]().streamId shouldBe 7
          network.expect[HeadersFrame]().streamId shouldBe 9
          network.expectNoBytes(100.millis)

          // close 5 7 9
          network.sendFrame(HeadersFrame(streamId = 5, endStream = true, endHeaders = true,
            HPackSpecExamples.C61FirstResponseWithHuffman, None))
          network.sendFrame(HeadersFrame(streamId = 7, endStream = true, endHeaders = true,
            HPackSpecExamples.C61FirstResponseWithHuffman, None))
          network.sendFrame(HeadersFrame(streamId = 9, endStream = true, endHeaders = true,
            HPackSpecExamples.C61FirstResponseWithHuffman, None))
          user.emitRequest(request)
          // expect 11 the line
          network.expect[HeadersFrame]().streamId shouldBe 11
          network.expect[HeadersFrame]().streamId shouldBe 13
        })
      abstract class RequestsBeforeServerSettings extends TestSetupWithoutHandshake with NetProbes {
        network.toNet.expectBytes(Http2Protocol.ClientConnectionPreface)
        network.expectSETTINGS()

        // one more than the client may send, this emit succeeds but is buffered
        (1 to 101).foreach(_ => user.emitRequest(HttpRequest(uri = "https://www.example.com/")))
        (1 to 100).foreach(n => network.expect[HeadersFrame]().streamId shouldBe 2 * n - 1)
        network.expectNoBytes(100.millis)

        def respondTo(streamId: Int): Unit = {
          network.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "200")))
          user.expectResponse().status shouldBe StatusCodes.OK
        }
      }
      "open at most 100 streams before the SETTINGS of the server, and any number after SETTINGS without a limit"
        .inAssertAllStagesStopped(new RequestsBeforeServerSettings {
          network.sendFrame(SettingsFrame(Nil))
          network.expectSettingsAck()
          network.expect[HeadersFrame]().streamId shouldBe 201
          (102 to 150).foreach { n =>
            user.emitRequest(HttpRequest(uri = "https://www.example.com/"))
            network.expect[HeadersFrame]().streamId shouldBe 2 * n - 1
          }

          // later SETTINGS that do not mention the limit do not change it
          network.sendSETTING(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 151)
          network.expectSettingsAck()
          network.sendFrame(SettingsFrame(Nil))
          network.expectSettingsAck()
          user.emitRequest(HttpRequest(uri = "https://www.example.com/"))
          network.expect[HeadersFrame]().streamId shouldBe 301
          user.emitRequest(HttpRequest(uri = "https://www.example.com/"))
          network.expectNoBytes(100.millis)
        })
      "apply the limit in the SETTINGS of the server to the streams opened before they arrived"
        .inAssertAllStagesStopped(new RequestsBeforeServerSettings {
          network.sendSETTING(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 99)
          network.expectSettingsAck()
          respondTo(1)
          // 99 streams are open
          network.expectNoBytes(100.millis)
          respondTo(3)
          network.expect[HeadersFrame]().streamId shouldBe 201
        })
      def withPendingRequestAtZero(request: HttpRequest)(
          verify: (NetworkSide, TestSubscriber.Probe[HttpResponse]) => Unit): Unit = {
        val frames = Http2FrameProbe()
        val fromPeer = TestPublisher.probe[ByteString]()
        val network = new NetworkSide(fromPeer, frames.plainDataProbe, frames)
        val transport = new ClientTransport {
          override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
              implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] = {
            val local = new InetSocketAddress(0)
            val remote = InetSocketAddress.createUnresolved(host, port)
            Flow.fromSinkAndSource(network.toNet.sink, Source.fromPublisher(fromPeer))
              .mapMaterializedValue(_ => Future.successful(Http.OutgoingConnection(local, remote)))
          }
        }
        val requestSeen = Promise[Unit]()
        val requests = TestPublisher.probe[HttpRequest]()
        val responses = TestSubscriber.probe[HttpResponse]()
        val settings = ClientConnectionSettings(system)
          .mapHttp2Settings(_.withCompletionTimeout(5.seconds))
          .withTransport(transport)
        val client =
          Http().connectionTo("www.example.com").withClientConnectionSettings(settings).http2WithPriorKnowledge()
        Source.fromPublisher(requests).map { request =>
          requestSeen.success(())
          request
        }.via(client).runWith(Sink.fromSubscriber(responses))

        try {
          val limit = SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS
          network.toNet.expectBytes(Http2Protocol.ClientConnectionPreface)
          network.expectSETTINGS()
          network.sendSETTING(limit, 0)
          network.expectSettingsAck()

          requests.sendNext(request)
          requestSeen.future.futureValue(Timeout(remainingOrDefault), Interval(10.millis))
          requests.sendComplete()

          // The request reached the client flow, but only SETTINGS may be acknowledged at zero capacity.
          network.sendFrame(SettingsFrame(Nil))
          network.expectSettingsAck()
          verify(network, responses)
        } finally network.toNet.cancel()
      }

      "keep a request pending while the peer allows zero streams and send it when capacity returns" in
      StreamTestKit.assertAllStagesStopped {
        withPendingRequestAtZero(Get("http://www.example.com/pending")) { (network, responses) =>
          network.sendSETTING(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)
          network.expectSettingsAck()

          val headers = network.expectDecodedResponseHEADERSPairs(1)
          headers should contain(":method" -> "GET")
          headers should contain(":path" -> "/pending")
          network.sendHEADERS(1, endStream = true, Seq(RawHeader(":status", "200")))
          responses.requestNext().status shouldBe StatusCodes.OK
          responses.expectComplete()
          network.toNet.expectComplete()
        }
      }

      "cancel the held request entity if the peer closes normally before capacity returns" in
      StreamTestKit.assertAllStagesStopped {
        val body = TestPublisher.probe[ByteString]()
        val request = Post("http://www.example.com/pending-upload",
          HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(body)))
        withPendingRequestAtZero(request) { (network, responses) =>
          responses.request(1)
          network.fromNet.sendComplete()
          responses.expectComplete()
          network.toNet.expectComplete()
          body.expectCancellation()
        }
      }

      "pull the next request when a cancelled response entity frees a stream slot".inAssertAllStagesStopped(
        new TestSetup(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)) with NetProbes {
          val request = HttpRequest(uri = "https://www.example.com/")
          user.emitRequest(request)
          user.emitRequest(request) // buffered until stream 1 closes
          network.expect[HeadersFrame]().streamId shouldBe 1
          network.expectNoBytes(100.millis)

          network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "200")))
          val entity = user.expectResponse().entity.dataBytes.runWith(TestSink[ByteString]()(system.classicSystem))
          entity.ensureSubscription()
          entity.cancel()
          network.expectRST_STREAM(1, ErrorCode.CANCEL)

          // The cancellation closed stream 1 outside the state machine; the freed slot must be used right away.
          network.expect[HeadersFrame]().streamId shouldBe 3
          network.sendHEADERS(3, endStream = true, Seq(RawHeader(":status", "200")))
          user.expectResponse().status shouldBe StatusCodes.OK
        })
      "increasing SETTINGS_MAX_CONCURRENT_STREAMS should flush backpressured outgoing streams".inAssertAllStagesStopped(
        new TestSetup(
          Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 2)) with NetProbes {
          val request = HttpRequest(uri = "https://www.example.com/")
          user.emitRequest(request)
          user.emitRequest(request)
          user.emitRequest(request) // this emit succeeds but is buffered

          // expect frames for 1 and 3
          network.expect[HeadersFrame]().streamId shouldBe 1
          network.expect[HeadersFrame]().streamId shouldBe 3
          // expect silence on the line
          network.expectNoBytes(100.millis)

          // Increasing the capacity...
          network.sendSETTING(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 4)
          network.expectSettingsAck()

          // ... should let frame 5 pass
          network.expect[HeadersFrame]().streamId shouldBe 5
        })
      "admit one queued request per successive increase of the peer stream limit" in
      StreamTestKit.assertAllStagesStopped {
        val requests = List(
          (1, 1, Get("https://www.example.com/request-1")),
          (2, 3, Get("https://www.example.com/request-2")),
          (3, 5, Get("https://www.example.com/request-3")))
        val allOffered = Promise[Unit]()
        val admitted = requests.map { case (_, _, request) => request -> Promise[Unit]() }.toMap
        val maxConcurrentStreams = SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS
        val setup = new TestSetup(Setting(maxConcurrentStreams, 1)) {
          override def modifyClient(client: BidiFlow[HttpRequest, ByteString, ByteString, HttpResponse, NotUsed]) =
            BidiFlow.fromFlows(
              Flow[HttpRequest]
                .map { request =>
                  if (request == requests.last._3) allOffered.success(())
                  request
                }
                .buffer(requests.size, OverflowStrategy.backpressure)
                .map { request =>
                  admitted(request).success(())
                  request
                },
              Flow[HttpResponse]).atop(client)
        }
        import setup.{ network, user }

        try {
          network.sendFrame(SettingsAckFrame(Nil))
          requests.foreach { case (_, _, request) => user.emitRequest(request) }
          allOffered.future.futureValue(Timeout(remainingOrDefault), Interval(10.millis))

          for ((limit, streamId, _) <- requests) {
            if (limit > 1) {
              network.sendSETTING(maxConcurrentStreams, limit)
              network.expectSettingsAck()
            }
            val headers = network.expectDecodedResponseHEADERSPairs(streamId)
            headers should contain(":method" -> "GET")
            headers should contain(":path" -> s"/request-$limit")

            // In this fused fixture, any further immediate request pull is processed before the
            // reply to this later SETTINGS. The empty update leaves the peer's limit unchanged.
            network.sendFrame(SettingsFrame(Nil))
            network.expectSettingsAck()
            admitted.valuesIterator.count(_.isCompleted) shouldBe limit
          }

          // Leave all earlier streams open until both SETTINGS updates have taken effect.
          for ((_, streamId, _) <- requests.reverse) {
            network.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "200")))
            user.expectResponse().status shouldBe StatusCodes.OK
          }
          user.requestOut.sendComplete()
          setup.expectGracefulCompletion()
        } catch {
          case NonFatal(cause) =>
            // Completion is asserted above; force teardown only when a check fails.
            network.toNet.cancel()
            throw cause
        }
      }
      "admit one queued request per successive increase of the peer stream limit over TCP" in
      StreamTestKit.assertAllStagesStopped {
        val caller = AttributeKey[SimpleRequestResponseAttribute[String]]("peer-stream-limit-caller")
        val requests = List((1, 1, "/request-1"), (2, 3, "/request-2"), (3, 5, "/request-3")).map {
          case (limit, streamId, path) =>
            (limit, streamId, Get(path).addAttribute(caller, SimpleRequestResponseAttribute(path)))
        }
        val allOffered = Promise[Unit]()
        val admitted = requests.map { case (_, _, request) => request -> Promise[Unit]() }.toMap
        val requestOut = TestPublisher.probe[HttpRequest]()
        val responseIn = TestSubscriber.probe[HttpResponse]()
        val frames = Http2FrameProbe()
        val peer = new NetworkSide(TestPublisher.probe[ByteString](), frames.plainDataProbe, frames)
        val peerFlow = Flow.fromSinkAndSource(peer.sink, Source.fromPublisher(peer.fromNet))
        val binding = Tcp(system).bindAndHandle(peerFlow, "127.0.0.1", 0).futureValue

        val maxConcurrentStreams = SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS

        try {
          val address = binding.localAddress
          val client = Http().connectionTo(address.getHostString).toPort(address.getPort).http2WithPriorKnowledge()
          val connection = Source.fromPublisher(requestOut)
            .map { request =>
              if (request == requests.last._3) allOffered.success(())
              request
            }
            .buffer(requests.size, OverflowStrategy.backpressure)
            .map { request =>
              admitted(request).success(())
              request
            }
            .viaMat(client)(Keep.right)
            .toMat(Sink.fromSubscriber(responseIn))(Keep.left)
            .run()
          val remote = connection.futureValue.remoteAddress
          remote.getHostString shouldBe address.getHostString
          remote.getPort shouldBe address.getPort

          peer.expectBytes(Http2Protocol.ClientConnectionPreface)
          peer.expectSETTINGS()
          peer.sendSETTING(maxConcurrentStreams, 1)
          peer.sendFrame(SettingsAckFrame(Nil))
          peer.expectSettingsAck()

          requests.foreach { case (_, _, request) => requestOut.sendNext(request) }
          allOffered.future.futureValue(Timeout(remainingOrDefault), Interval(10.millis))

          for ((limit, streamId, request) <- requests) {
            if (limit > 1) {
              peer.sendSETTING(maxConcurrentStreams, limit)
              // Pekko puts the ACK on the wire before the HEADERS newly enabled by this update.
              peer.expectSettingsAck()
            }
            val fields = peer.expectDecodedResponseHEADERSPairs(streamId, endStream = true)
            (fields should contain).allOf(":method" -> "GET", ":path" -> request.uri.path.toString)

            // This update changes nothing. Its ACK is a checkpoint for the local request-admission probes.
            peer.sendFrame(SettingsFrame(Nil))
            peer.expectSettingsAck()
            requests.foreach { case (requiredLimit, _, candidate) =>
              admitted(candidate).isCompleted shouldBe (requiredLimit <= limit)
            }
          }

          // All three request halves have ended, but no response has closed an occupied slot yet.
          for ((_, streamId, request) <- requests.reverse) {
            peer.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "200")))
            val response = responseIn.requestNext()
            response.protocol shouldBe HttpProtocols.`HTTP/2.0`
            response.status shouldBe StatusCodes.OK
            response.attribute(caller) shouldBe Some(SimpleRequestResponseAttribute(request.uri.path.toString))
            response.entity.isKnownEmpty shouldBe true
          }
          requestOut.sendComplete()
          responseIn.expectComplete()
          peer.fromNet.sendComplete()
          peer.plainDataProbe.expectComplete()
        } finally {
          try responseIn.cancel()
          finally {
            try peer.plainDataProbe.cancel()
            finally binding.unbind().futureValue
          }
        }
      }
      "decreasing SETTINGS_MAX_CONCURRENT_STREAMS should keep backpressure outgoing streams until limit is respected".inAssertAllStagesStopped(
        new TestSetup(
          Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 3)) with NetProbes {
          val request = HttpRequest(uri = "https://www.example.com/")
          user.emitRequest(request)
          user.emitRequest(request)
          user.emitRequest(request)
          user.emitRequest(request) // this emit succeeds but is buffered

          // expect frames for 1 3 and 5
          network.expect[HeadersFrame]().streamId shouldBe 1
          network.expect[HeadersFrame]().streamId shouldBe 3
          network.expect[HeadersFrame]().streamId shouldBe 5
          network.expectNoBytes(100.millis)

          // Decreasing the capacity...
          network.sendSETTING(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 2)
          network.expectSettingsAck()

          network.expectNoBytes(100.millis)

          network.sendFrame(HeadersFrame(streamId = 1, endStream = true, endHeaders = true,
            HPackSpecExamples.C61FirstResponseWithHuffman, None))
          user.expectResponse().status shouldBe HPackSpecExamples.FirstResponse.status
          network.expectNoBytes(100.millis)

          // Once 1 and 3 are closed, there'll be capacity for 7 to go through
          network.sendFrame(HeadersFrame(streamId = 3, endStream = true, endHeaders = true,
            HPackSpecExamples.C61FirstResponseWithHuffman, None))
          user.expectResponse().status shouldBe HPackSpecExamples.FirstResponse.status
          network.expect[HeadersFrame]().streamId shouldBe 7
          // .. but not enough capacity for 9
          user.emitRequest(request)
          network.expectNoBytes(100.millis)

        })
    }

    "support streaming for receiving response entity data" should {
      abstract class WaitingForResponseSetup extends TestSetup with NetProbes {
        val streamId = 0x1
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(streamId, endStream = true)
      }
      for (contentType <- Seq[Option[ContentType]](None, Some(ContentTypes.`text/plain(UTF-8)`))) {
        val description = if (contentType.isDefined) "with a Content-Type" else "without a Content-Type"
        s"preserve a known-empty zero-length response $description by default" in
        StreamTestKit.assertAllStagesStopped {
          val setup = new TestSetup with NetProbes
          try {
            val streamId = 1
            setup.user.emitRequest(Get("https://www.example.com/"))
            setup.network.expectDecodedHEADERS(streamId, endStream = true)
            val initial = Seq(RawHeader(":status", "200"), `Content-Length`(0)) ++
              contentType.map(`Content-Type`(_))
            setup.network.sendHEADERS(streamId, endStream = false, initial)
            val response = setup.user.expectResponse()
            response.status shouldBe StatusCodes.OK
            val expected = contentType.fold(HttpEntity.Empty)(HttpEntity.Strict(_, ByteString.empty))
            response.entity shouldBe expected
            response.entity.isKnownEmpty shouldBe true
            response.entity.contentLengthOption shouldBe Some(0L)
            setup.network.sendDATA(streamId, endStream = true, ByteString.empty)
          } finally {
            setup.network.fromNet.sendError(new RuntimeException("test cleanup"))
            setup.network.toNet.cancel()
          }
        }
      }

      abstract class WithZeroLengthResponseTrailers extends TestSetup {
        override def settings: ClientConnectionSettings =
          super.settings.mapHttp2Settings(_.withExposeZeroLengthResponseTrailers(true))

        val streamId = 1
        user.emitRequest(Get("https://www.example.com/"))
        network.expectDecodedHEADERS(streamId, endStream = true)
      }

      "expose zero-length response trailers when explicitly enabled".inAssertAllStagesStopped(
        new WithZeroLengthResponseTrailers {
          val javaSettings: pekko.http.javadsl.settings.Http2ClientSettings = settings.http2Settings
          javaSettings.getExposeZeroLengthResponseTrailers shouldBe true
          javaSettings.withExposeZeroLengthResponseTrailers(false).getExposeZeroLengthResponseTrailers shouldBe false
          // The application defines this field for use in trailers.
          val result = RawHeader("x-processing-result", "saved")
          network.sendHEADERS(streamId, endStream = false,
            Seq(RawHeader(":status", "200"), `Content-Length`(0)))

          val response = user.expectResponse()
          response.status shouldBe StatusCodes.OK
          response.header("x-processing-result") shouldBe None
          response.entity shouldBe a[Chunked]
          response.entity.contentLengthOption shouldBe None
          val chunks = response.entity.asInstanceOf[Chunked]
            .chunks.runWith(TestSink[ChunkStreamPart]()(system.classicSystem))
          chunks.request(1)
          network.sendHEADERS(streamId, endStream = true, Seq(result))

          chunks.expectNext() shouldBe LastChunk(trailer = Seq(result))
          chunks.expectComplete()
        })

      val cachedTag = headers.ETag("cached")
      val ifNoneMatch = headers.`If-None-Match`(headers.EntityTagRange(cachedTag.etag))
      val get = Get("https://www.example.com/")
      for ((name, request, status, responseHeaders) <- Seq(
          ("HEAD 200", get.withMethod(HttpMethods.HEAD), StatusCodes.OK, Seq.empty[HttpHeader]),
          ("conditional GET 304", get.addHeader(ifNoneMatch), StatusCodes.NotModified, Seq(cachedTag)))) {
        s"remain known-empty and keep only caller attributes for an opted-in $name".inAssertAllStagesStopped(
          new TestSetup {
            override def settings: ClientConnectionSettings =
              super.settings.mapHttp2Settings(_.withExposeZeroLengthResponseTrailers(true))

            val streamId = 1
            val key = AttributeKey[SimpleRequestResponseAttribute[String]]("zero-length-response-caller")
            val association = SimpleRequestResponseAttribute(name)
            user.emitRequest(request.addAttribute(key, association))
            val sent = network.expectDecodedResponseHEADERSPairs(streamId, endStream = true)
            sent.filter(_._1 == ":method") shouldBe Seq(":method" -> request.method.value)
            val expectedCondition = request.header[headers.`If-None-Match`].toList.map(h => "if-none-match" -> h.value)
            sent.filter(_._1 == "if-none-match") shouldBe expectedCondition

            val initial = Seq(RawHeader(":status", status.intValue.toString)) ++ responseHeaders
            network.sendHEADERS(streamId, endStream = true, initial)
            val response = user.expectResponse()
            response.status shouldBe status
            response.entity.isKnownEmpty shouldBe true
            response.entity.contentLengthOption shouldBe Some(0L)
            response.attributes shouldBe Map(key -> association)
          })
      }

      for ((label, headMethod) <- Seq(
          "standard HEAD" -> HttpMethods.HEAD,
          "custom HEAD" -> HttpMethod.custom("HEAD")))
        s"remain known-empty and accept trailing HEADERS for an opted-in $label 200"
          .inAssertAllStagesStopped(new TestSetup with NetProbes {
            override def settings: ClientConnectionSettings =
              super.settings.mapHttp2Settings(_.withExposeZeroLengthResponseTrailers(true))

            val key = AttributeKey[SimpleRequestResponseAttribute[String]]("zero-length-head-caller")
            val association = SimpleRequestResponseAttribute(label)
            user.emitRequest(HttpRequest(headMethod, "https://www.example.com/").addAttribute(key, association))
            network.expect[HeadersFrame]().streamId shouldBe 1

            network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "200"), `Content-Length`(0)))
            val response = user.expectResponse()
            response.status shouldBe StatusCodes.OK
            response.entity shouldBe HttpEntity.Empty
            response.attributes shouldBe Map(key -> association)

            network.sendHEADERS(1, endStream = true, Seq(RawHeader("x-processing-result", "saved")))
            connectionShouldStillBeUsable()
          })

      "complete an opted-in zero-length entity when there are no trailers".inAssertAllStagesStopped(
        new WithZeroLengthResponseTrailers {
          network.sendHEADERS(streamId, endStream = false,
            Seq(RawHeader(":status", "200"), `Content-Length`(0)))
          val response = user.expectResponse()
          response.entity shouldBe a[Chunked]
          val chunks = response.entity.asInstanceOf[Chunked]
            .chunks.runWith(TestSink[ChunkStreamPart]()(system.classicSystem))
          chunks.request(1)
          network.sendDATA(streamId, endStream = true, ByteString.empty)
          chunks.expectComplete()
        })

      "remain known-empty when the initial headers end an opted-in zero-length response".inAssertAllStagesStopped(
        new WithZeroLengthResponseTrailers {
          network.sendHEADERS(streamId, endStream = true,
            Seq(RawHeader(":status", "200"), `Content-Length`(0)))
          val response = user.expectResponse()
          response.entity shouldBe HttpEntity.Empty
          response.entity.contentLengthOption shouldBe Some(0L)
        })

      "support trailing headers for responses".inAssertAllStagesStopped(new WaitingForResponseSetup {
        network.sendHEADERS(streamId, endStream = false,
          Seq(
            RawHeader(":status", "200"),
            RawHeader("content-type", "application/octet-stream")))

        val response = user.expectResponse()
        response.entity shouldBe a[Chunked]

        network.sendDATA(streamId, endStream = false, ByteString("asdf"))
        network.sendHEADERS(streamId, endStream = true, Seq(RawHeader("grpc-status", "0")))

        val chunks = response.entity.asInstanceOf[Chunked].chunks.runWith(Sink.seq).futureValue
        chunks(0) should be(Chunk("asdf"))
        chunks(1) should be(LastChunk(extension = "", List(RawHeader("grpc-status", "0"))))
      })

      case class UploadStopCase(
          action: String,
          cancelUnread: Boolean = false,
          bareEof: Boolean = false,
          peerGoAway: Boolean = false,
          trailer: Option[RawHeader] = None,
          finishUploadFirst: Boolean = false)
      Seq(
        UploadStopCase("read the complete response"),
        UploadStopCase("cancel the unread response", cancelUnread = true),
        UploadStopCase("read the complete response after peer EOF", bareEof = true),
        UploadStopCase("read the complete response after graceful retirement", peerGoAway = true),
        UploadStopCase("read the complete response with trailing fields",
          trailer = Some(RawHeader("x-upload-result", "complete"))),
        UploadStopCase("read the complete response when the upload has already finished", finishUploadFirst = true))
        .foreach { case UploadStopCase(action, cancelUnread, bareEof, peerGoAway, trailer, finishUploadFirst) =>
          s"after an upload stop over TCP, $action" in StreamTestKit.assertAllStagesStopped {
            val frames = Http2FrameProbe()
            val network = new NetworkSide(TestPublisher.probe[ByteString](), frames.plainDataProbe, frames)
            val peer = Flow.fromSinkAndSource(network.sink, Source.fromPublisher(network.fromNet))
            val binding = Tcp(system).bindAndHandle(peer, "127.0.0.1", 0, halfClose = true).futureValue
            val requests = TestPublisher.probe[HttpRequest]()
            val responses = TestSubscriber.probe[HttpResponse]()
            val upload = TestPublisher.probe[ByteString]()
            val window = Http2Protocol.InitialWindowSize
            // Keep more than one chunk in the demux even if the cancelling subscription prefetches a chunk.
            val chunkSize = if (cancelUnread) 1024 else window
            val defaults = ClientConnectionSettings(system)
            val settings = defaults.withHttp2Settings(defaults.http2Settings
              .withIncomingConnectionLevelBufferSize(window)
              .withIncomingStreamLevelBufferSize(window)
              .withRequestEntityChunkSize(chunkSize)
              .withCompletionTimeout(5.seconds))
            val address = binding.localAddress
            val authority = s"${address.getHostString}:${address.getPort}"
            val client = Http().connectionTo(address.getHostString)
              .toPort(address.getPort)
              .withClientConnectionSettings(settings)
              .http2WithPriorKnowledge()
            val connection = Source.fromPublisher(requests)
              .viaMat(client)(Keep.right)
              .toMat(Sink.fromSubscriber(responses))(Keep.left)
              .run()

            var peerStarted = false
            var peerWriteFinished = false
            def finishPeerWrite(): Unit = {
              network.fromNet.sendComplete()
              peerWriteFinished = true
            }

            try {
              val remote = connection.futureValue.remoteAddress
              remote.getHostString shouldBe address.getHostString
              remote.getPort shouldBe address.getPort
              network.expectBytes(Http2Protocol.ClientConnectionPreface)
              network.expectSETTINGS()
              peerStarted = true
              network.sendSETTING(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)
              network.sendFrame(SettingsAckFrame(Nil))
              network.expectSettingsAck()

              val uploadId = 1
              val requestEntity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))
              requests.sendNext(Post("/upload", requestEntity))
              val uploadFields = network.decodeHeaders(network.expectHeaderBlock(uploadId, endStream = false)).toMap
              (uploadFields should contain).allOf(
                ":method" -> "POST", ":scheme" -> "http", ":authority" -> authority, ":path" -> "/upload")
              upload.expectRequest()
              val uploadPrefix = ByteString("upload started")
              upload.sendNext(uploadPrefix)
              var sent = ByteString.empty
              network.within(5.seconds) {
                while (sent.size < uploadPrefix.size) {
                  val (end, bytes) = network.expectDATAFrame(uploadId)
                  end shouldBe false
                  sent ++= bytes
                }
              }
              sent shouldBe uploadPrefix

              // This response does not depend on the remainder of the upload. Keep its entity unmaterialized
              // until we see the peer's RFC 9113 section 8.1 upload stop take effect.
              val initialHeaders = Seq(RawHeader(":status", "200")) ++
                trailer.map(field => RawHeader("trailer", field.name))
              network.sendHEADERS(uploadId, endStream = false, initialHeaders)
              val response = responses.requestNext()
              response.protocol shouldBe HttpProtocols.`HTTP/2.0`
              response.status shouldBe StatusCodes.OK
              val parts = Vector('a', 'b', 'c').map(c => ByteString(Array.fill(12 * 1024)(c.toByte)))
              val expected = parts.foldLeft(ByteString.empty)(_ ++ _)
              parts.init.foreach(part => network.sendDATA(uploadId, endStream = false, part))
              network.sendDATA(uploadId, endStream = trailer.isEmpty, parts.last)
              // RFC 9113 section 8.1: a trailing HEADERS with END_STREAM can complete the response before NO_ERROR.
              trailer.foreach(field => network.sendHEADERS(uploadId, endStream = true, Seq(field)))
              network.remainingWindowForIncomingDataOnConnection shouldBe window - expected.size
              val uploadStop = RstStreamFrame(uploadId, ErrorCode.NO_ERROR)
              if (finishUploadFirst) {
                // The server chose to stop an open upload. Let its stop cross the client's final DATA in transit.
                // Observing END_STREAM on the wire, not just completing the publisher, fixes the ordering.
                upload.sendComplete()
                network.expectDATA(uploadId, endStream = true, ByteString.empty)
              }
              network.sendFrame(uploadStop)
              if (!finishUploadFirst) upload.expectCancellation()

              // Check progress while the body is still unread. Record any premature connection credit, but defer its
              // assertion so that stock code can fail the independently observed body result first.
              val ping = ByteString("drain-ok")
              network.sendFrame(PingFrame(ack = false, ping))
              val earlyCredit = network.expect[FrameEvent]() match {
                case WindowUpdateFrame(0, increment) =>
                  network.expect[FrameEvent]() shouldBe PingFrame(ack = true, ping)
                  increment
                case ack: PingFrame =>
                  ack shouldBe PingFrame(ack = true, ping)
                  0
                case other => fail(s"Expected a PING acknowledgement, got $other")
              }
              def readResponse(): Unit = trailer match {
                case None =>
                  response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe expected
                case Some(field) =>
                  response.headers.exists(_.is(field.lowercaseName)) shouldBe false
                  val chunks = response.entity match {
                    case Chunked(_, parts) => parts.runWith(Sink.seq).futureValue
                    case other             => fail(s"Expected a chunked entity, got ${other.getClass.getSimpleName}")
                  }
                  val last = LastChunk(extension = "", List(field))
                  chunks.collect { case chunk: LastChunk => chunk } shouldBe Seq(last)
                  chunks.last shouldBe last
                  chunks.foldLeft(ByteString.empty)(_ ++ _.data) shouldBe expected
              }

              if (bareEof || peerGoAway) {
                if (peerGoAway) {
                  // Keep the peer writable until the reciprocal GOAWAY arrives.
                  network.sendFrame(GoAwayFrame(uploadId, ErrorCode.NO_ERROR))
                  network.expect[GoAwayFrame]() shouldBe GoAwayFrame(0, ErrorCode.NO_ERROR)
                }
                finishPeerWrite()
                if (bareEof) requests.expectCancellation()
                responses.expectComplete()
                network.plainDataProbe.expectComplete()
                // A direct client defers request cancellation during graceful retirement so that
                // a coupled request producer cannot cut off the accepted response entity.
                readResponse()
                if (peerGoAway) requests.expectCancellation()
                earlyCredit shouldBe 0
              } else {
                if (cancelUnread) {
                  earlyCredit shouldBe 0
                  val body = response.entity.dataBytes.withAttributes(Attributes.inputBuffer(1, 1))
                    .runWith(TestSink[ByteString]()(system.classicSystem))
                  body.ensureSubscription()
                  val unread = ByteString("unread!!")
                  network.sendFrame(PingFrame(ack = false, unread))
                  network.expect[FrameEvent]() shouldBe PingFrame(ack = true, unread)
                  // No application demand was sent. Cancel with the rest of the body still buffered.
                  body.cancel()
                } else {
                  readResponse()
                  earlyCredit shouldBe 0
                }
                // The first frame after the application releases the body must restore only the connection credit.
                network.expect[FrameEvent]() shouldBe WindowUpdateFrame(0, expected.size)

                // After either reading or cancelling the response, this socket is still reusable.
                val nextId = 3
                requests.sendNext(Get("/next"))
                val nextFields = network.decodeHeaders(network.expectHeaderBlock(nextId)).toMap
                (nextFields should contain).allOf(
                  ":method" -> "GET", ":scheme" -> "http", ":authority" -> authority, ":path" -> "/next")
                network.sendHEADERS(nextId, endStream = true, Seq(RawHeader(":status", "204")))
                responses.requestNext().status shouldBe StatusCodes.NoContent
                requests.sendComplete()
                responses.expectComplete()
                finishPeerWrite()
                network.plainDataProbe.expectComplete()
              }
            } finally {
              try {
                if (peerStarted && !peerWriteFinished) finishPeerWrite()
              } finally {
                try responses.cancel()
                finally {
                  try network.plainDataProbe.cancel()
                  finally binding.unbind().futureValue
                }
              }
            }
          }
        }

      "assemble split response trailers before completing the entity over TCP" in StreamTestKit.assertAllStagesStopped {
        val frames = Http2FrameProbe()
        val network = new NetworkSide(TestPublisher.probe[ByteString](), frames.plainDataProbe, frames)
        val peer = Flow.fromSinkAndSource(network.sink, Source.fromPublisher(network.fromNet))
        val binding = Tcp(system).bindAndHandle(peer, "127.0.0.1", 0).futureValue

        val requestOut = TestPublisher.probe[HttpRequest]()
        val responseIn = TestSubscriber.probe[HttpResponse]()
        val authority = s"${binding.localAddress.getHostString}:${binding.localAddress.getPort}"
        val client = Http().connectionTo(binding.localAddress.getHostString)
          .toPort(binding.localAddress.getPort)
          .http2WithPriorKnowledge()
        val connection = Source.fromPublisher(requestOut)
          .viaMat(client)(Keep.right)
          .toMat(Sink.fromSubscriber(responseIn))(Keep.left)
          .run()

        try {
          val remote = connection.futureValue.remoteAddress
          remote.getHostString shouldBe binding.localAddress.getHostString
          remote.getPort shouldBe binding.localAddress.getPort
          network.expectBytes(Http2Protocol.ClientConnectionPreface)
          network.expectSETTINGS()
          network.sendFrame(SettingsFrame(Nil))
          network.sendFrame(SettingsAckFrame(Nil))
          network.expectSettingsAck()

          val streamId = 1
          requestOut.sendNext(Get("/trailers"))
          val requestFields = network.decodeHeaders(network.expectHeaderBlock(streamId)).toMap
          (requestFields should contain).allOf(
            ":method" -> "GET", ":scheme" -> "http", ":authority" -> authority, ":path" -> "/trailers")
          network.sendHEADERS(streamId, endStream = false,
            Seq(RawHeader(":status", "200"), RawHeader("trailer", "x-result, x-count")))

          val response = responseIn.requestNext()
          response.protocol shouldBe HttpProtocols.`HTTP/2.0`
          response.status shouldBe StatusCodes.OK
          response.headers.exists(h => h.is("x-result") || h.is("x-count")) shouldBe false
          val chunks = response.entity match {
            case Chunked(_, parts) => parts.runWith(TestSink[ChunkStreamPart]()(system.classicSystem))
            case other             => fail(s"Expected a chunked entity, got ${other.getClass.getSimpleName}")
          }
          chunks.request(3)
          network.sendDATA(streamId, endStream = false, ByteString("body"))
          chunks.expectNext() shouldBe Chunk("body")

          // RFC 9113 sections 6.2 and 8.1: the trailing HEADERS sets END_STREAM even when its field block continues.
          // Use HPACK literals without indexing (RFC 7541 section 6.2.2), splitting inside a name and a value.
          val prefix = ByteString(0x00, 0x08) ++ ByteString("x-")
          val middle = ByteString("result") ++ ByteString(0x05) ++ ByteString("sa")
          val suffix = ByteString("ved") ++
            ByteString(0x00, 0x07) ++ ByteString("x-count") ++ ByteString(0x01) ++ ByteString("2")
          network.sendHEADERS(streamId, endStream = true, endHeaders = false, prefix)
          network.sendCONTINUATION(streamId, endHeaders = false, middle)
          chunks.expectNoMessage(100.millis)
          network.sendCONTINUATION(streamId, endHeaders = true, suffix)

          chunks.expectNext() match {
            case LastChunk(_, fields) =>
              fields should contain theSameElementsAs Seq(RawHeader("x-result", "saved"), RawHeader("x-count", "2"))
            case other =>
              fail(s"Expected a LastChunk, got $other")
          }
          chunks.expectComplete()
          requestOut.sendComplete()
          responseIn.expectComplete()
          // The accepted peer only stops once its output ends too: if it has seen the FIN of the client before
          // the cancellation below, cancelling its completed input does nothing.
          network.fromNet.sendComplete()
        } finally {
          try responseIn.cancel()
          finally {
            try network.plainDataProbe.cancel()
            finally binding.unbind().futureValue
          }
        }
      }

      "retain HPACK history after consuming only the body of a response with split trailers over TCP" in
      StreamTestKit.assertAllStagesStopped {
        val frames = Http2FrameProbe()
        val network = new NetworkSide(TestPublisher.probe[ByteString](), frames.plainDataProbe, frames)
        val peer = Flow.fromSinkAndSource(network.sink, Source.fromPublisher(network.fromNet))
        val requestOut = TestPublisher.probe[HttpRequest]()
        val responseIn = TestSubscriber.probe[HttpResponse]()
        val binding = Tcp(system).bindAndHandle(peer, "127.0.0.1", 0).futureValue

        try {
          val host = binding.localAddress.getHostString
          val port = binding.localAddress.getPort
          val client = Http().connectionTo(host).toPort(port).http2WithPriorKnowledge()
          val remote = Source.fromPublisher(requestOut).viaMat(client)(Keep.right)
            .toMat(Sink.fromSubscriber(responseIn))(Keep.left).run().futureValue.remoteAddress
          remote.getHostString shouldBe host
          remote.getPort shouldBe port

          def expectGet(streamId: Int, path: String): Unit = {
            responseIn.request(1)
            requestOut.sendNext(Get(path))
            // The request is independent of when the client replenishes receive credit for the previous body.
            val next = network.within(5.seconds) {
              Iterator.continually(network.expect[FrameEvent]()).dropWhile(_.isInstanceOf[WindowUpdateFrame]).next()
            }
            next match {
              case HeadersFrame(`streamId`, true, true, block, _) =>
                val pseudo = network.decodeHeaders(block).filter(_._1.startsWith(":"))
                pseudo should contain theSameElementsAs Seq(
                  ":method" -> "GET", ":scheme" -> "http", ":authority" -> s"$host:$port", ":path" -> path)
                network.decoder.endHeaderBlock() shouldBe false
              case other =>
                fail(s"Expected complete request headers on stream $streamId, got $other")
            }
          }

          network.expectBytes(Http2Protocol.ClientConnectionPreface)
          network.expectSETTINGS()
          network.sendFrame(SettingsFrame(Nil))
          network.sendFrame(SettingsAckFrame(Nil))
          network.expectSettingsAck()

          val body = ByteString("abc")
          // Precomputed SHA-256 of the body above, sent unchanged in both messages.
          val digest = "sha-256=:ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0=:"
          val fieldName = ByteString("content-digest")
          val value = ByteString(digest)

          expectGet(1, "/first")
          // The initial fields use static :status 200 plus a literal Trailer without indexing.
          val initial = ByteString(0x88, 0x00, 7) ++ ByteString("trailer") ++ ByteString(fieldName.size) ++ fieldName
          network.sendHEADERS(1, endStream = false, endHeaders = true, initial)
          val first = responseIn.expectNext()
          first.protocol shouldBe HttpProtocols.`HTTP/2.0`
          first.status shouldBe StatusCodes.OK
          first.headers.exists(_.is("content-digest")) shouldBe false
          first.entity.isChunked shouldBe true
          val firstBytes = first.entity.dataBytes.runFold(ByteString.empty)(_ ++ _)
          network.sendDATA(1, endStream = false, body)

          // RFC 9113 sections 4.3 and 6.10: finish decoding the field block even if the application ignores trailers.
          // Content-Digest is allowed here by RFC 9530 section 2. Insert it only in this fragmented trailing block.
          val prefix = ByteString(0x40, fieldName.size) ++ fieldName ++ ByteString(value.size) ++ value.take(8)
          network.sendHEADERS(1, endStream = true, endHeaders = false, prefix)
          network.sendCONTINUATION(1, endHeaders = true, value.drop(8))
          firstBytes.futureValue shouldBe body

          expectGet(3, "/second")
          // RFC 7541 sections 2.3.2 and 6.1: static :status 200 plus index 62, the sole dynamic entry.
          // This block cannot supply Content-Digest without decoding the earlier trailer on this connection.
          network.sendHEADERS(3, endStream = false, endHeaders = true, ByteString(0x88, 0xBE))
          val second = responseIn.expectNext()
          second.protocol shouldBe HttpProtocols.`HTTP/2.0`
          second.status shouldBe StatusCodes.OK
          second.headers.filter(_.is("content-digest")).map(_.value) shouldBe List(digest)
          val secondBytes = second.entity.dataBytes.runFold(ByteString.empty)(_ ++ _)
          network.sendDATA(3, endStream = true, body)
          secondBytes.futureValue shouldBe body
          requestOut.sendComplete()
          responseIn.expectComplete()
          // The accepted peer only stops once its output ends too: if it has seen the FIN of the client before
          // the cancellation below, cancelling its completed input does nothing.
          network.fromNet.sendComplete()
        } finally {
          try responseIn.cancel()
          finally {
            try network.plainDataProbe.cancel()
            finally binding.unbind().futureValue
          }
        }
      }

      "expose trailers without DATA or Content-Length".inAssertAllStagesStopped(new WaitingForResponseSetup {
        network.sendHEADERS(streamId, endStream = false,
          Seq(RawHeader(":status", "200"), RawHeader("trailer", "etag")))

        val response = user.expectResponse()
        response.status shouldBe StatusCodes.OK
        response.headers.exists(_.is("etag")) shouldBe false
        response.entity shouldBe a[Chunked]
        val chunks = response.entity.asInstanceOf[Chunked].chunks.runWith(Sink.seq)

        network.sendHEADERS(streamId, endStream = true, Seq(RawHeader("etag", "\"response-v1\"")))

        chunks.futureValue shouldBe Seq(LastChunk(trailer = Seq(headers.ETag("response-v1"))))
      })

      // RFC 9113 section 8.1: trailers must not include pseudo-header fields. Sections 8.2.1 and 8.2.2: a field block
      // with an invalid or a connection-specific field is malformed. Section 8.1.1: a malformed response is a stream
      // error of type PROTOCOL_ERROR.
      val malformedTrailers = Seq(
        "the pseudo-header :status" -> (":status" -> "200"),
        "the pseudo-header :path" -> (":path" -> "/"),
        "the pseudo-header :method" -> (":method" -> "GET"),
        "the pseudo-header :scheme" -> (":scheme" -> "https"),
        "the pseudo-header :authority" -> (":authority" -> "www.example.com"),
        "an unknown pseudo-header" -> (":grpc-status" -> "0"),
        "keep-alive" -> ("keep-alive" -> "timeout=5"),
        "proxy-connection" -> ("proxy-connection" -> "keep-alive"),
        "upgrade" -> ("upgrade" -> "websocket"),
        "te" -> ("te" -> "trailers"),
        "an uppercase field name" -> ("X-Result" -> "ok"),
        "a field value with leading whitespace" -> ("x-result" -> " ok"))

      for ((description, field) <- malformedTrailers) {
        s"fail the response entity for response trailers with $description".inAssertAllStagesStopped(
          new WaitingForResponseSetup {
            network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
            val chunks = user.expectResponse().entity.asInstanceOf[Chunked].chunks
              .runWith(TestSink[ChunkStreamPart]()(system.classicSystem))
            network.sendDATA(streamId, endStream = false, ByteString("abc"))
            chunks.requestNext() shouldBe Chunk(ByteString("abc"))
            // the first DATA frame raises the connection-level and the stream-level window
            network.expectWindowUpdate()
            network.expectWindowUpdate()

            network.sendHEADERS(streamId, endStream = true, endHeaders = true,
              network.encodeHeaderPairs(Seq("x-first" -> "1", field)))

            chunks.request(1)
            chunks.expectError().getMessage should include("Malformed HTTP/2 response trailer section")
            // the stream is closed on both sides, so the next frame is the next request and not an RST_STREAM
            connectionShouldStillBeUsable()
          })
      }

      "fail the response entity for malformed response trailers when only the data is read".inAssertAllStagesStopped(
        new WaitingForResponseSetup {
          network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
          val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
          network.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "200")))
          entityDataIn.ensureSubscription()
          entityDataIn.expectError().getMessage should include("Malformed HTTP/2 response trailer section")
          network.expectWindowUpdate()
          connectionShouldStillBeUsable()
        })

      "reset the stream and stop the upload for malformed response trailers".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          val upload = TestPublisher.probe[ByteString]()
          user.emitRequest(Post("https://www.example.com/",
            HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(upload))))
          network.expect[HeadersFrame]().streamId shouldBe 1
          network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "200")))
          val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
          network.sendHEADERS(1, endStream = true, Seq(RawHeader(":path", "/")))
          network.expectRST_STREAM(1, ErrorCode.PROTOCOL_ERROR)
          upload.expectCancellation()
          entityDataIn.ensureSubscription()
          entityDataIn.expectError().getMessage should include("Malformed HTTP/2 response trailer section")
          network.expectWindowUpdate()
          connectionShouldStillBeUsable()
        })

      "not fail on content-type and content-length in response trailers".inAssertAllStagesStopped(
        new WaitingForResponseSetup {
          network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
          val chunks = user.expectResponse().entity.asInstanceOf[Chunked].chunks.runWith(Sink.seq)
          network.sendHEADERS(streamId, endStream = true, endHeaders = true,
            network.encodeHeaderPairs(Seq("content-type" -> "text/plain", "content-length" -> "3", "x-result" -> "ok")))
          val Seq(LastChunk(_, trailer)) = chunks.futureValue
          trailer.map(header => header.lowercaseName -> header.value) shouldBe
          Seq("content-type" -> "text/plain", "content-length" -> "3", "x-result" -> "ok")
          connectionShouldStillBeUsable()
        })

      "still treat malformed HEADERS that do not end the stream as a connection error".inAssertAllStagesStopped(
        new WaitingForResponseSetup {
          network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
          user.expectResponse()
          network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
          network.expectGOAWAY()._2 shouldBe ErrorCode.PROTOCOL_ERROR
        })

    }

    "transport failure diagnostics" should {
      abstract class ReceivingResponseEntity extends TestSetup with NetProbes {
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(1, endStream = true)
        network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "200")))
        val entity = user.expectResponse().entity.dataBytes.runWith(TestSink[ByteString]()(system.classicSystem))
        entity.request(2)

        def receiveEntityData(): Unit = {
          network.sendDATA(1, endStream = false, ByteString("data"))
          entity.expectNext(ByteString("data"))
        }
      }

      "fail an exposed unfinished response entity when the peer closes its sending side".inAssertAllStagesStopped(
        new ReceivingResponseEntity {
          receiveEntityData()
          // Drain the connection- and stream-level window updates.
          network.expectWindowUpdate()
          network.expectWindowUpdate()

          network.fromNet.sendComplete()

          entity.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
          expectGracefulCompletion()
          user.requestOut.expectCancellation()
        })

      "deliver a response entity whose final data is still buffered when the peer closes its sending side".inAssertAllStagesStopped(
        new ReceivingResponseEntity {
          // Use up the demand of 2 signalled by the fixture.
          receiveEntityData()
          receiveEntityData()
          network.expectWindowUpdate()
          network.expectWindowUpdate()

          network.sendDATA(1, endStream = false, ByteString("more"))
          network.sendDATA(1, endStream = true, ByteString("tail"))
          // No remaining demand: the later assertion must observe these bytes only after EOF.
          entity.expectNoMessage(100.millis)
          network.fromNet.sendComplete()
          expectGracefulCompletion()
          user.requestOut.expectCancellation()

          // Only ask for the retained bytes once the connection has completed, without assuming chunk boundaries.
          val expected = ByteString("moretail")
          entity.request(2)
          val first = entity.expectNext()
          val actual = if (first.length < expected.length) first ++ entity.expectNext() else first
          actual shouldBe expected
          entity.expectComplete()
        })

      "preserve the connection failure in the delivered entity".inAssertAllStagesStopped(
        new ReceivingResponseEntity {
          // a second request that is still sending its entity and has no response yet when the connection fails
          val secondRequestEntity = TestPublisher.probe[ByteString]()
          user.emitRequest(HttpRequest(entity = HttpEntity(ContentTypes.`application/octet-stream`,
            Source.fromPublisher(secondRequestEntity))))
          network.expectDecodedHEADERS(3, endStream = false)
          secondRequestEntity.expectRequest()
          receiveEntityData()

          val cause = new IOException("ordinary transport failure marker")
          network.fromNet.sendError(cause)
          user.responseIn.expectError() shouldBe theSameInstanceAs(cause)
          entity.expectError() shouldBe theSameInstanceAs(cause)
          // the request still in flight has its entity source cancelled with the same cause
          secondRequestEntity.expectCancellationWithCause[Throwable]() shouldBe theSameInstanceAs(cause)
        })

      "keep a normal connection cancellation free of an unrelated cause".inAssertAllStagesStopped(
        new ReceivingResponseEntity {
          receiveEntityData()
          network.toNet.cancel()
          entity.expectError() shouldBe theSameInstanceAs(Http2StreamHandling.ConnectionWasAbortedException)
          // the response outlet reports the lost connection like the in-flight entity instead of completing
          user.responseIn.expectError() shouldBe theSameInstanceAs(
            Http2StreamHandling.ConnectionWasAbortedException)
        })

      "keep the cause of a connection cancellation in the delivered entity and the response outlet".inAssertAllStagesStopped(
        new ReceivingResponseEntity {
          receiveEntityData()
          val cause = new IOException("network side failure marker")
          network.toNet.cancel(cause)
          for (error <- Seq(entity.expectError(), user.responseIn.expectError())) {
            error shouldBe an[IllegalStateException]
            error.getMessage shouldBe Http2StreamHandling.ConnectionWasAbortedException.getMessage
            error.getCause shouldBe theSameInstanceAs(cause)
          }
        })

      "fail the response outlet when the network side cancels with a request awaiting its response".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          user.emitRequest(HttpRequest(uri = "https://www.example.com/"))
          network.expectDecodedResponseHEADERSPairs(1)

          network.toNet.cancel()
          user.responseIn.expectSubscriptionAndError() shouldBe theSameInstanceAs(
            Http2StreamHandling.ConnectionWasAbortedException)
        })

      "fail the response outlet after request input completion when the network side cancels".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          user.emitRequest(HttpRequest(uri = "https://www.example.com/"))
          user.requestOut.sendComplete()
          network.expectDecodedResponseHEADERSPairs(1)

          network.toNet.cancel()
          user.responseIn.expectSubscriptionAndError() shouldBe theSameInstanceAs(
            Http2StreamHandling.ConnectionWasAbortedException)
        })
    }

    "expose synthetic headers" should {
      "expose Tls-Session-Info".inAssertAllStagesStopped(new TestSetup {
        lazy val expectedSession = SSLContext.getDefault.createSSLEngine.getSession

        override def settings: ClientConnectionSettings =
          super.settings.withParserSettings(
            super.settings.parserSettings
              .withIncludeTlsSessionInfoHeader(true)
              // let's sneak in test coverage of the attribute here as well as it requires the same setup
              .withIncludeSslSessionAttribute(true))

        override def modifyClient(client: BidiFlow[HttpRequest, ByteString, ByteString, HttpResponse, NotUsed]) =
          BidiFlow.fromGraph(client.withAttributes(
            HttpAttributes.tlsSessionInfo(expectedSession)))

        val streamId = 0x1
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(streamId, endStream = true)

        network.sendHEADERS(streamId, endStream = false,
          Seq(
            RawHeader(":status", "200"),
            RawHeader("content-type", "application/octet-stream")))

        val response = user.expectResponse()
        val tlsSessionInfoHeader = response.header[headers.`Tls-Session-Info`].get
        tlsSessionInfoHeader.session shouldBe expectedSession
        response.attribute(AttributeKeys.sslSession).get.session shouldBe expectedSession
      })
    }

    "render the client User-Agent" should {
      import pekko.http.scaladsl.model.headers.`User-Agent`

      val configured = `User-Agent`("configured-client/1.0")
      val explicit = `User-Agent`("explicit-client/2.0")
      val raw = RawHeader("User-Agent", "reports-client/3.1  (report viewer)")
      val cases: Seq[(String, Option[`User-Agent`], Option[HttpHeader], List[String])] = Seq(
        ("omit an explicitly disabled default", None, None, List.empty[String]),
        ("use the configured value without a request header", Some(configured), None, List("configured-client/1.0")),
        ("keep an explicit request value with no default", None, Some(explicit), List("explicit-client/2.0")),
        ("send exactly one explicit value instead of a configured default", Some(configured), Some(explicit),
          List("explicit-client/2.0")),
        ("preserve an explicit raw value with no default", None, Some(raw),
          List("reports-client/3.1  (report viewer)")),
        ("send exactly one explicit raw value instead of a configured default", Some(configured), Some(raw),
          List("reports-client/3.1  (report viewer)")),
        ("send a non-grammar raw value verbatim instead of a configured default", Some(configured),
          Some(RawHeader("User-Agent", "Reports Client, Edition 3")),
          List("Reports Client, Edition 3")))

      "apply a raw User-Agent only to its own request on one HTTP/2 TCP connection" in
      StreamTestKit.assertAllStagesStopped {
        val received = TestProbe()
        val binding = Http().newServerAt("127.0.0.1", 0).bind { request =>
          val agents = request.headers.collect { case header if header.is("user-agent") => header.value }.toList
          received.ref ! ((request.uri.path.toString, request.protocol, agents))
          Future.successful(HttpResponse(StatusCodes.NoContent))
        }.futureValue
        try {
          val client = Http().connectionTo("127.0.0.1").toPort(binding.localAddress.getPort)
            .withClientConnectionSettings(ClientConnectionSettings(system).withUserAgentHeader(Some(configured)))
            .http2WithPriorKnowledge()
          val requests = List(
            HttpRequest(uri = "/explicit").addHeader(RawHeader("uSeR-aGeNt", "FieldNotes/2.0 (viewer)")),
            HttpRequest(uri = "/default"))
          Source(requests).via(client).runWith(Sink.seq).futureValue.map(_.status) shouldBe
          Seq(StatusCodes.NoContent, StatusCodes.NoContent)
          received.receiveN(2).toSet shouldBe Set(
            ("/explicit", HttpProtocols.`HTTP/2.0`, List("FieldNotes/2.0 (viewer)")),
            ("/default", HttpProtocols.`HTTP/2.0`, List("configured-client/1.0")))
        } finally {
          val _ = binding.unbind().futureValue
        }
      }

      def checkRendered(defaultAgent: Option[`User-Agent`], requestAgent: Option[HttpHeader], expected: List[String]) =
        StreamTestKit.assertAllStagesStopped {
          val setup = new TestSetup with NetProbes {
            override def settings = super.settings.withUserAgentHeader(defaultAgent)
          }

          try {
            setup.user.emitRequest(HttpRequest(
              uri = "https://www.example.com/client-info", headers = requestAgent.toList))
            val headers = setup.network.expectDecodedResponseHEADERSPairs(1)
            headers.filter(_._1.equalsIgnoreCase("user-agent")) shouldBe
            expected.map(value => "user-agent" -> value)
            setup.network.sendHEADERS(1, endStream = true, Seq(RawHeader(":status", "200")))
            setup.user.expectResponse().status shouldBe StatusCodes.OK
          } finally {
            setup.network.fromNet.sendComplete()
            setup.network.toNet.cancel()
          }
        }

      cases.foreach { case (name, defaultAgent, requestAgent, expected) =>
        name in checkRendered(defaultAgent, requestAgent, expected)
      }

      "keep the configured default when the raw value contains illegal HTTP/2 characters" in {
        for (value <- Seq("bad\rvalue", "bad\nvalue", "bad\u0000value")) {
          val rejected = RawHeader("User-Agent", value)
          EventFilter.warning(message = s"Explicitly set HTTP header '$rejected' is ignored, illegal RawHeader",
            occurrences = 1).intercept {
            checkRendered(Some(configured), Some(rejected), List("configured-client/1.0"))
          }
        }
      }

      "keep the configured default when the raw value has surrounding whitespace" in {
        for (value <- Seq(" leading", "trailing ", "\tleading", "trailing\t")) {
          val rejected = RawHeader("User-Agent", value)
          EventFilter.warning(message = s"Explicitly set HTTP header '$rejected' is ignored, illegal RawHeader",
            occurrences = 1).intercept {
            checkRendered(Some(configured), Some(rejected), List("configured-client/1.0"))
          }
        }
      }
    }

    "support for configurable ping" should {
      "send pings when there is an active but slow stream from client".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          override def settings = super.settings.mapHttp2Settings(_.withPingInterval(500.millis))
          val streamId = 0x1
          val requestStream = TestPublisher.probe[ByteString]()
          user.emitRequest(HttpRequest(
            protocol = HttpProtocols.`HTTP/2.0`,
            entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(requestStream))))
          network.expectDecodedHEADERS(streamId, endStream = false)
          network.expectNoBytes(250.millis) // no data for 500ms interval should trigger ping (but server counts from emitting last frame, so it's not really 500ms here)
          network.expectFrame(FrameType.PING, ByteFlag.Zero, 0, ConfigurablePing.Ping.data)
          network.expectNoBytes(2.millis) // no data after ping
        })
      "send pings when there is an active but slow stream to client".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          override def settings = {
            val default = super.settings
            default.withHttp2Settings(default.http2Settings.withPingInterval(500.millis))
          }
          val streamId = 0x1
          user.emitRequest(HttpRequest(
            protocol = HttpProtocols.`HTTP/2.0`))
          network.expectDecodedHEADERS(streamId)

          network.sendHEADERS(streamId, endStream = false,
            Seq(
              RawHeader(":status", "200"),
              RawHeader("content-type", "application/octet-stream")))
          user.expectResponse()
          network.expectNoBytes(250.millis) // no data for 500ms interval should trigger ping (but server counts from emitting last frame, so it's not really 500ms here)
          network.expectFrame(FrameType.PING, ByteFlag.Zero, 0, ConfigurablePing.Ping.data)
        })

      "send GOAWAY when ping ack times out".inAssertAllStagesStopped(new TestSetup with NetProbes {
        override def settings = {
          val default = super.settings
          default.withHttp2Settings(default.http2Settings.withPingInterval(800.millis).withPingTimeout(400.millis))
        }
        val streamId = 0x1
        val requestStream = TestPublisher.probe[ByteString]()
        user.emitRequest(HttpRequest(
          protocol = HttpProtocols.`HTTP/2.0`,
          entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(requestStream))))
        network.expectDecodedHEADERS(streamId, endStream = false)
        network.expectNoBytes(250.millis) // no data for 800ms interval should trigger ping (but server counts from emitting last frame, so it's not really 800ms here)
        network.expectFrame(FrameType.PING, ByteFlag.Zero, 0, ConfigurablePing.Ping.data)
        network.expectNoBytes(200.millis) // timeout is 400ms second from server emitting ping, (so not really 400ms here)
        val (_, errorCode) = network.expectGOAWAY(streamId)
        errorCode should ===(ErrorCode.PROTOCOL_ERROR)
        network.toNet.expectComplete()
      })
    }

    "throttle frame types" should {
      abstract class WaitingForResponseData extends TestSetup with NetProbes {
        user.emitRequest(Get("/"))
        val streamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)

        def emptyDataFrames(count: Int): ByteString =
          Seq.fill(count)(FrameRenderer.renderFrame(FrameType.DATA, ByteFlag.Zero, streamId, ByteString.empty))
            .reduce(_ ++ _)
      }

      "fail the connection when flooded with RST_STREAM frames by default".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          // Reset each stream once, after its response HEADERS, so that every RST_STREAM is valid on its own.
          // More streams than the default burst of 100.
          val streamIds = (1 to 200).map { _ =>
            user.emitRequest(Get("/"))
            // expect[HeadersFrame] only supports stream ids below 256
            val header = network.expectFrameHeader()
            header.frameType should ===(FrameType.HEADERS)
            network.expectBytes(header.payloadLength)
            header.streamId
          }
          streamIds.foreach { id =>
            network.sendHEADERS(id, endStream = false, Seq(RawHeader(":status", "200")))
            user.expectResponse()
          }
          network.sendBytes(
            streamIds.map(id => FrameRenderer.render(RstStreamFrame(id, ErrorCode.CANCEL))).reduce(_ ++ _))
          network.expectGOAWAYSkippingOtherFrames() should ===(ErrorCode.ENHANCE_YOUR_CALM)
        })

      "fail the connection when flooded with empty DATA frames that do not end the stream by default".inAssertAllStagesStopped(
        new WaitingForResponseData {
          network.sendBytes(emptyDataFrames(1000))
          // the client may send frames, such as WINDOW_UPDATE, for the frames it processed before the throttle failed
          network.expectGOAWAYSkippingOtherFrames() should ===(ErrorCode.ENHANCE_YOUR_CALM)
        })

      "not fail the connection on empty DATA frames when the throttle is disabled".inAssertAllStagesStopped(
        new WaitingForResponseData {
          override def settings = super.settings.mapHttp2Settings(_.withFrameTypeThrottleFrameTypes(Set.empty))

          // more than the default burst of 100
          network.sendBytes(emptyDataFrames(200))
          network.sendDATA(streamId, endStream = true, ByteString("abc"))
          entityDataIn.expectBytes(ByteString("abc"))
          entityDataIn.expectComplete()
        })
    }

    "delay stage completion" should {

      "complete when the last response entity is cancelled after request input completion".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          // Keep the fallback deadline outside the probes' normal completion expectations.
          override def settings = super.settings.mapHttp2Settings(_.withCompletionTimeout(30.seconds))

          user.emitRequest(HttpRequest(uri = "https://www.example.com/"))
          user.requestOut.sendComplete()
          network.expectDecodedResponseHEADERSPairs(1)
          network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "200")))
          val entity = user.expectResponse().entity.dataBytes.runWith(TestSink[ByteString]()(system.classicSystem))

          entity.ensureSubscription()
          entity.cancel()
          network.expectRST_STREAM(1, ErrorCode.CANCEL)
          user.responseIn.expectComplete()
          network.toNet.expectComplete()
          network.fromNet.expectCancellation()
        })

      "until in-flight responses are received".inAssertAllStagesStopped(new TestSetup with NetProbes {
        // Given an in-flight request...
        user.emitRequest(HttpRequest(uri = "https://www.example.com/"))
        network.expectDecodedResponseHEADERSPairs(1)
        // ... and a completed user handler
        user.requestOut.sendComplete()

        network.sendFrame(
          HeadersFrame(streamId = 1, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman,
            None))
        // Then the user can still consume the response
        user.expectResponse()
        user.responseIn.expectComplete()
      })

      "until in-flight streaming responses are received".inAssertAllStagesStopped(new TestSetup(
        Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 3)) with NetProbes {
        // Given several in-flight requests...
        val request = HttpRequest(uri = "https://www.example.com/")
        user.emitRequest(request)
        user.emitRequest(request)
        user.emitRequest(request)
        // ... and backpressured requests...
        user.emitRequest(request) // this emit succeeds but is buffered

        network.expect[HeadersFrame]().streamId shouldBe 1
        network.expect[HeadersFrame]().streamId shouldBe 3
        network.expect[HeadersFrame]().streamId shouldBe 5
        network.expectNoBytes(100.millis)

        // ... and some request already got their response (canary round-trip)
        network.sendFrame(HeadersFrame(streamId = 1, endStream = true, endHeaders = true,
          HPackSpecExamples.C61FirstResponseWithHuffman, None))
        val resp1: HttpResponse = user.expectResponse()

        // ... and a completed user handler.
        user.requestOut.sendComplete()

        // When the first few response-frames arrive...
        network.sendFrame(HeadersFrame(streamId = 3, endStream = true, endHeaders = true,
          HPackSpecExamples.C61FirstResponseWithHuffman, None))
        // Then the backpressured in-flight streams proceed (sending pending requests)...
        network.expect[HeadersFrame]().streamId shouldBe 7
        network.sendFrame(HeadersFrame(streamId = 5, endStream = false, endHeaders = true,
          HPackSpecExamples.C61FirstResponseWithHuffman, None))
        network.sendFrame(DataFrame(streamId = 5, endStream = true, ByteString("Hello World 5!")))
        network.sendFrame(HeadersFrame(streamId = 7, endStream = false, endHeaders = true,
          HPackSpecExamples.C61FirstResponseWithHuffman, None))
        network.sendFrame(DataFrame(streamId = 7, endStream = true, ByteString("Hello World 7!")))
        // ... and it is possible to consume all responses (from stream 1 to stream 7)
        val resp3: HttpResponse = user.expectResponse()
        val resp5: HttpResponse = user.expectResponse()
        val resp7: HttpResponse = user.expectResponse()

        private val eventualEntities: Seq[Future[HttpEntity.Strict]] =
          Seq(resp1, resp3, resp5, resp7).map(_.entity.toStrict(100.millis))
        private val entities: Seq[HttpEntity.Strict] = Future.sequence(eventualEntities).futureValue
        // The complete entity of the responses is available
        entities shouldBe Seq(
          HttpEntity.Empty, // 1 has no data
          HttpEntity.Empty, // 3 has no data
          HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString("Hello World 5!")),
          HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString("Hello World 7!")))

        // Completion doesn't happen until entities are consumed
        user.responseIn.expectComplete()
      })

      "until an in-flight request body and trailer are sent after the response completes".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          val requestStreamProbe = TestPublisher.probe[ChunkStreamPart]()
          val requestEntity = Chunked(ContentTypes.`application/octet-stream`, Source.fromPublisher(requestStreamProbe))
          user.emitRequest(HttpRequest(method = HttpMethods.POST, uri = "https://www.example.com/",
            entity = requestEntity))
          network.expectDecodedResponseHEADERSPairs(1, endStream = false)

          network.sendHEADERS(1, endStream = true, Seq(RawHeader(":status", "200")))
          user.expectResponse().status shouldBe StatusCodes.OK
          requestStreamProbe.sendNext(Chunk(ByteString("hello")))
          network.expectDATA(1, endStream = false, ByteString("hello"))
          user.requestOut.sendComplete()

          requestStreamProbe.sendNext(Chunk(ByteString("world")))
          requestStreamProbe.sendNext(LastChunk(trailer = Seq(RawHeader("x-result", "complete"))))
          requestStreamProbe.sendComplete()
          network.expectDATA(1, endStream = false, ByteString("world"))
          network.expectDecodedResponseHEADERSPairs(1, endStream = true) shouldEqual
          Seq("x-result" -> "complete")
          user.responseIn.expectComplete()
          network.toNet.expectComplete()
          network.fromNet.expectCancellation()
        })

      for (withTrailer <- Seq(false, true)) {
        s"until a flow-control-blocked request body is sent after the response completes (trailer=$withTrailer)".inAssertAllStagesStopped(
          new TestSetup(Setting(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, 8)) with NetProbes {
            // The probe tracks stream windows from the default initial window size, so tell it about the 8-byte window
            // as well, which lets it detect the client sending past its stream credit.
            network.updateFromServerWindows(1, _ => 8)

            // A strict entity (and a trailer attribute) means that everything the stream still has to send is known
            // up front. The final DATA frame and the trailer are then pulled by the multiplexer itself once the peer
            // grants more stream-level credit, which closes the last stream in the middle of a multiplexer transition.
            val body = ByteString("abcdefghijklmnop")
            val request = HttpRequest(method = HttpMethods.POST, uri = "https://www.example.com/",
              entity = HttpEntity(ContentTypes.`application/octet-stream`, body))
            user.emitRequest(
              if (withTrailer) request.addAttribute(AttributeKeys.trailer, Trailer(RawHeader("X-Result", "complete")))
              else request)
            network.expectDecodedResponseHEADERSPairs(1, endStream = false)
            val first = network.expectDATA(1, endStream = false, numBytes = 8)
            first shouldBe body.take(8)

            network.sendHEADERS(1, endStream = true, Seq(RawHeader(":status", "200")))
            user.expectResponse().status shouldBe StatusCodes.OK
            user.requestOut.sendComplete()

            network.sendWINDOW_UPDATE(1, 8)
            val rest = network.expectDATA(1, endStream = !withTrailer, numBytes = 8)
            first ++ rest shouldBe body
            if (withTrailer)
              network.expectDecodedResponseHEADERSPairs(1, endStream = true) shouldEqual
              Seq("x-result" -> "complete")
            user.responseIn.expectComplete()
            network.toNet.expectComplete()
            network.fromNet.expectCancellation()
          })
      }

      "until in-flight streaming requests are fully sent (after response is already complete) (uncommon)".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          val requestStreamProbe = TestPublisher.probe[ByteString]()
          val requestEntity =
            HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(requestStreamProbe))

          // Given several in-flight requests...
          val request = HttpRequest(method = HttpMethods.POST, uri = "https://www.example.com/", entity = requestEntity)
          user.emitRequest(request)

          network.expectDecodedResponseHEADERSPairs(1, endStream = false)

          // ... and some request already got their response (canary round-trip)
          network.sendFrame(HeadersFrame(streamId = 1, endStream = true, endHeaders = true,
            HPackSpecExamples.C61FirstResponseWithHuffman, None))
          user.expectResponse()

          requestStreamProbe.sendNext(ByteString("hello"))
          network.expectDATA(1, endStream = false, ByteString("hello"))

          // now closing user out
          user.requestOut.sendComplete()

          // stage needs to stay alive to send rest of request entity
          requestStreamProbe.sendNext(ByteString("world"))
          network.expectDATA(1, endStream = false, ByteString("world"))

          // queueing more data in the multiplexer without immediately fetching it on the network
          requestStreamProbe.sendNext(ByteString("almost"))
          requestStreamProbe.sendNext(ByteString(" done"))
          requestStreamProbe.sendComplete()
          network.expectDATA(1, endStream = true, ByteString("almost done"))

          // Completion doesn't happen until entities are sent
          user.responseIn.expectComplete()
          network.toNet.expectComplete()
          network.fromNet.expectCancellation()
        })

      "until a timeout occurs".inAssertAllStagesStopped(new TestSetup(
        Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 2)) with NetProbes {
        // Given several in-flight requests...
        val request = HttpRequest(uri = "https://www.example.com/")
        user.emitRequest(request)
        user.emitRequest(request)
        network.expect[HeadersFrame]().streamId shouldBe 1
        network.expect[HeadersFrame]().streamId shouldBe 3
        // got a complete response for 1 but but not for 3
        network.sendFrame(HeadersFrame(streamId = 1, endStream = false, endHeaders = true,
          HPackSpecExamples.C61FirstResponseWithHuffman, None))
        network.sendFrame(DataFrame(streamId = 1, endStream = true, ByteString("Hello World 1!")))
        user.expectResponse()

        // Then the user handler completes
        user.requestOut.sendComplete()

        // The streams is on hold until stream '3' finishes...
        // 400 millis is slightly less than the value of "pekko.http.client.http2.completion-timeout"
        user.responseIn.expectNoMessage(400.millis)

        // Eventually, completion happens after a timeout
        user.responseIn.expectComplete()
      })

      "actually complete as soon as required if there are no open (in-flight) streams".inAssertAllStagesStopped(
        new TestSetup with NetProbes {
          // Given a request...
          user.emitRequest(HttpRequest(uri = "https://www.example.com/"))
          network.expectDecodedResponseHEADERSPairs(1)
          // ... and return response for that request (so there's nothing in-flight)
          network.sendFrame(
            HeadersFrame(streamId = 1, endStream = true, endHeaders = true,
              HPackSpecExamples.C61FirstResponseWithHuffman, None))
          user.expectResponse()

          // When the user completes the stream
          user.requestOut.sendComplete()

          // Then all stages are stopped
          user.responseIn.expectComplete()
        })

    }

  }

  implicit class InWithStoppedStages(name: String) {
    def inAssertAllStagesStopped(runTest: => TestSetupWithoutHandshake with NetProbes) =
      name in StreamTestKit.assertAllStagesStopped {
        val setup = runTest

        // force connection to shutdown (in case it is an invalid state)
        setup.network.fromNet.sendError(new RuntimeException)
        setup.network.toNet.cancel()

        // and then assert that all stages, substreams in particular, are stopped
      }
  }

  protected /* To make ByteFlag warnings go away */ abstract class TestSetupWithoutHandshake {
    implicit def ec: ExecutionContext = system.dispatcher

    private lazy val responseIn = TestSubscriber.probe[HttpResponse]()
    private lazy val requestOut = TestPublisher.probe[HttpRequest]()

    def netFlow: Flow[ByteString, ByteString, NotUsed]

    // hook to modify client, for example to add attributes
    def modifyClient(client: BidiFlow[HttpRequest, ByteString, ByteString, HttpResponse, NotUsed]) = client

    // hook to modify client settings
    def settings = ClientConnectionSettings(system)

    final def theClient: BidiFlow[ByteString, HttpResponse, HttpRequest, ByteString, NotUsed] =
      modifyClient(Http2Blueprint.clientStack(settings, system.log, NoOpTelemetry))
        .atop(LogByteStringTools.logByteStringBidi("network-plain-text").addAttributes(
          Attributes(LogLevels(Logging.DebugLevel, Logging.DebugLevel, Logging.DebugLevel))))
        .reversed

    netFlow
      .join(theClient)
      .join(Flow.fromSinkAndSource(Sink.fromSubscriber(responseIn), Source.fromPublisher(requestOut)))
      .withAttributes(Attributes.inputBuffer(1, 1))
      .run()

    lazy val user = new UserSide(requestOut, responseIn)
  }

  class UserSide(val requestOut: TestPublisher.Probe[HttpRequest], val responseIn: TestSubscriber.Probe[HttpResponse]) {
    def expectResponse(): HttpResponse = responseIn.requestNext()
    def emitRequest(request: HttpRequest): Unit = requestOut.sendNext(request)
  }

  /** Basic TestSetup that has already passed the exchange of the connection preface */
  abstract class TestSetup(initialServerSettings: Setting*) extends TestSetupWithoutHandshake with NetProbes {
    network.toNet.expectBytes(Http2Protocol.ClientConnectionPreface)
    network.expectSETTINGS()

    network.sendFrame(SettingsFrame(Seq.empty ++ initialServerSettings))
    network.expectSettingsAck()

    /** Expects the response the client creates for a request whose stream was reset before response headers arrived */
    def expectResetResponse(streamId: Int, errorCode: ErrorCode, status: StatusCode): Unit = {
      val response = user.expectResponse()
      response.status shouldBe status
      ByteStringSinkProbe(response.entity.dataBytes).expectError() match {
        case ex: PeerClosedStreamException =>
          ex.streamId shouldBe streamId
          ex.numericErrorCode shouldBe errorCode.id
        case other => fail(s"Unexpected entity failure: $other")
      }
    }

    def connectionShouldStillBeUsable(): Unit = {
      user.emitRequest(Get("/"))
      val streamId = network.expect[HeadersFrame]().streamId
      network.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "418")))
      user.expectResponse().status should be(StatusCodes.ImATeapot)
    }
  }

  /** Provides the net flow as `toNet` and `fromNet` probes for manual stream interaction */
  trait NetProbes extends TestSetupWithoutHandshake {
    private lazy val framesOut: Http2FrameProbe = Http2FrameProbe()
    private lazy val toNet: ByteStringSinkProbe = framesOut.plainDataProbe
    private lazy val fromNet: TestPublisher.Probe[ByteString] = TestPublisher.probe[ByteString]()

    override def netFlow: Flow[ByteString, ByteString, NotUsed] =
      Flow.fromSinkAndSource(toNet.sink, Source.fromPublisher(fromNet))

    def expectGracefulCompletion(): Unit = {
      user.responseIn.expectComplete()
      toNet.expectComplete()
    }

    lazy val network = new NetworkSide(fromNet, toNet, framesOut)
  }
  class NetworkSide(val fromNet: TestPublisher.Probe[ByteString], val toNet: ByteStringSinkProbe,
      val framesOut: Http2FrameProbe) extends WindowTracking with Http2FrameHpackSupport {
    override def frameProbeDelegate: Http2FrameProbe = framesOut

    def sendBytes(bytes: ByteString): Unit = fromNet.sendNext(bytes)
  }
}
