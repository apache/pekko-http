/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2019-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.engine.http2

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Random
import java.util.concurrent.CompletionStage
import java.util.zip.GZIPOutputStream
import javax.net.ssl.SSLEngine

import scala.annotation.tailrec
import scala.concurrent.{ Future, Promise }
import scala.concurrent.duration._
import scala.jdk.FutureConverters._
import scala.util.Using

import org.apache.pekko
import pekko.http.impl.engine.http2.FrameEvent.{ PingFrame, Setting, SettingsAckFrame, SettingsFrame }
import pekko.http.impl.engine.http2.Http2Protocol.SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE
import pekko.http.impl.engine.http2.Http2Protocol.{ Flags, FrameType }
import pekko.http.impl.engine.http2.framing.FrameRenderer
import pekko.http.impl.util.{ ExampleHttpContexts, PekkoSpecWithMaterializer }
import pekko.http.javadsl
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.coding.Coders
import pekko.http.scaladsl.model.{
  AttributeKeys,
  ContentTypes,
  HttpEntity,
  HttpMethods,
  HttpProtocol,
  HttpProtocols,
  HttpRequest,
  HttpResponse,
  StatusCodes,
  Uri
}
import pekko.http.scaladsl.model.headers.{ HttpEncoding, HttpEncodings }
import pekko.http.scaladsl.server.Directives._
import pekko.http.scaladsl.server.Route
import pekko.http.scaladsl.settings.ServerSettings
import pekko.japi.function.Function
import pekko.stream.{ ActorAttributes, Materializer, OverflowStrategy, TLSClosing }
import pekko.stream.TLSProtocol._
import pekko.stream.scaladsl.{ BidiFlow, Compression, Flow, Keep, Sink, Source, TLS, Tcp }
import pekko.stream.testkit.TestPublisher
import pekko.testkit.TestProbe
import pekko.util.ByteString

class WithPriorKnowledgeSpec extends PekkoSpecWithMaterializer("""
    pekko.http.server.http2.log-frames = on
  """) {

  private def withWireClient(port: Int)(test: Http2FrameHpackSupport => Unit): Unit = {
    import FrameEvent.{ SettingsAckFrame, SettingsFrame }
    import pekko.stream.testkit.TestPublisher

    val output = TestPublisher.probe[ByteString]()
    val input = Http2FrameProbe()
    Source.fromPublisher(output).via(Tcp(system).outgoingConnection("127.0.0.1", port)).runWith(input.sink)
    val wire = new Http2FrameHpackSupport {
      override def frameProbeDelegate: Http2FrameProbe = input
      override def sendBytes(bytes: ByteString): Unit = { output.sendNext(bytes); () }
    }
    try {
      wire.sendBytes(Http2Protocol.ClientConnectionPreface)
      wire.sendFrame(SettingsFrame(Nil))
      val settings = wire.expectSETTINGS()
      wire.expectSettingsAck()
      wire.sendFrame(SettingsAckFrame(settings.settings))
      test(wire)
    } finally {
      output.sendComplete()
      input.plainDataProbe.cancel()
    }
  }

  "An HTTP server with PriorKnowledge" should {
    val binding = Http().newServerAt("127.0.0.1", 0).bind(_ =>
      Future.successful(HttpResponse(status = StatusCodes.ImATeapot))).futureValue

    "finish a graceful client GOAWAY over TCP without an active request" in {
      import FrameEvent.GoAwayFrame
      import Http2Protocol.ErrorCode

      withWireClient(binding.localAddress.getPort) { wire =>
        wire.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR, ByteString.empty))
        wire.expectGOAWAY(0) shouldBe ((0, ErrorCode.NO_ERROR))
        wire.expectComplete()
      }
    }

    "finish an admitted POST over TCP after the client starts graceful shutdown" in {
      import scala.concurrent.Promise
      import FrameEvent.{ GoAwayFrame, HeadersFrame, WindowUpdateFrame }
      import Http2Protocol.ErrorCode
      import pekko.http.scaladsl.model.HttpMethods
      import system.dispatcher

      val admitted = Promise[HttpRequest]()
      val server = Http().newServerAt("127.0.0.1", 0).bind { request =>
        val _ = admitted.trySuccess(request)
        request.entity.toStrict(5.seconds).map(entity => HttpResponse(entity = "echo:" + entity.data.utf8String))
      }.futureValue
      try {
        val port = server.localAddress.getPort
        withWireClient(port) { wire =>
          wire.sendRequestHEADERS(1, HttpRequest(HttpMethods.POST, s"http://127.0.0.1:$port/upload"), endStream = false)
          admitted.future.futureValue.protocol shouldBe HttpProtocols.`HTTP/2.0`

          // Zero describes streams initiated by the server, not the POST already admitted by its handler.
          wire.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR, ByteString.empty))
          wire.expectGOAWAY(1) shouldBe ((1, ErrorCode.NO_ERROR))
          wire.sendDATA(1, endStream = true, ByteString("upload"))

          @scala.annotation.tailrec
          def nextResponseHeaders(): HeadersFrame = wire.expect[FrameEvent]() match {
            case _: WindowUpdateFrame  => nextResponseHeaders()
            case headers: HeadersFrame => headers
            case other                 => fail(s"Expected response HEADERS, got $other")
          }
          val response = nextResponseHeaders()
          response.streamId shouldBe 1
          response.endStream shouldBe false
          wire.decodeHeaders(response.headerBlockFragment) should contain(":status" -> "200")
          wire.expectDATA(1, endStream = true, ByteString("echo:upload"))
          wire.expectComplete()
        }
      } finally server.terminate(1.second).futureValue
    }

    "respond to cleartext HTTP/1.1 requests with cleartext HTTP/1.1" in {
      val (host, port) = (binding.localAddress.getHostName, binding.localAddress.getPort)
      val responseFuture: Future[HttpResponse] = Http().singleRequest(HttpRequest(uri = s"http://$host:$port"))
      val response = responseFuture.futureValue
      response.protocol should be(HttpProtocols.`HTTP/1.1`)
      response.status should be(StatusCodes.ImATeapot)
    }

    "respond to cleartext HTTP/2 requests with cleartext HTTP/2" in {
      val (host, port) = (binding.localAddress.getHostName, binding.localAddress.getPort)

      val fromServer = Http2FrameProbe()

      val source =
        Source.queue[String](1000, OverflowStrategy.fail)
          .map(str => ByteString(Base64.getDecoder.decode(str)))
          .via(Tcp(system).outgoingConnection(host, port))
          .toMat(fromServer.sink)(Keep.left)
          .run()

      // Obtained by converting the input request bytes from curl with --http2-prior-knowledge
      // This includes port 9009 as 'authority', which our server accepts.
      source.offer(
        "UFJJICogSFRUUC8yLjANCg0KU00NCg0KAAASBAAAAAAAAAMAAABkAARAAAAAAAIAAAAAAAAECAAAAAAAP/8AAQAAHgEFAAAAAYKEhkGKCJ1cC4Fw3HwAf3qIJbZQw6u20uBTAyovKg==").futureValue

      fromServer.expectFrameFlagsAndPayload(Http2Protocol.FrameType.SETTINGS, 0) // don't check data
      fromServer.expectSettingsAck()

      // ack settings
      source.offer("AAAABAEAAAAA")

      fromServer.expectHeaderBlock(1, true)

      source.complete()
      fromServer.plainDataProbe.expectComplete()
    }

    "run an HTTP/2 handler on the dispatcher of the binding's materializer" in {
      val dispatcherId = "pekko.actor.default-blocking-io-dispatcher"
      val bindingMaterializer = Materializer.createMaterializer(system, ActorAttributes.dispatcher(dispatcherId))
      try {
        val server = Http().newServerAt("127.0.0.1", 0).withMaterializer(bindingMaterializer).bind(_ =>
          Future.successful(HttpResponse(entity = Thread.currentThread().getName))).futureValue
        try {
          val connection = Http().connectionTo(server.localAddress.getHostString).toPort(server.localAddress.getPort)
            .http2WithPriorKnowledge()
          val response = Source.single(HttpRequest(uri = "/")).via(connection).runWith(Sink.head).futureValue
          response.protocol should be(HttpProtocols.`HTTP/2.0`)
          response.entity.toStrict(3.seconds).futureValue.data.utf8String should include(dispatcherId)
        } finally server.terminate(1.second).futureValue
      } finally bindingMaterializer.shutdown()
    }

    "serve a new request after a PRIORITY frame on a closed stream" in {
      val loopback = Http().newServerAt("127.0.0.1", 0).bind { request =>
        val status = (request.method, request.uri.path.toString) match {
          case (HttpMethods.GET, "/closed") => StatusCodes.NoContent
          case (HttpMethods.GET, "/next")   => StatusCodes.OK
          case _                            => StatusCodes.NotFound
        }
        Future.successful(HttpResponse(status = status))
      }.futureValue
      val host = loopback.localAddress.getHostString
      val port = loopback.localAddress.getPort
      val toServer = TestPublisher.probe[ByteString]()
      val network = new Http2FrameHpackSupport {
        override val frameProbeDelegate: Http2FrameProbe = Http2FrameProbe()
        override def sendBytes(bytes: ByteString): Unit = toServer.sendNext(bytes)
      }

      def get(streamId: Int, path: String): Unit = {
        val fields = network.encodeHeaderPairs(Seq(
          ":method" -> "GET", ":scheme" -> "http", ":authority" -> s"$host:$port", ":path" -> path))
        network.sendHEADERS(streamId, endStream = true, endHeaders = true, fields)
      }

      try {
        Source.fromPublisher(toServer).via(Tcp(system).outgoingConnection(host, port)).runWith(network.sink)
        network.sendBytes(Http2Protocol.ClientConnectionPreface ++ FrameRenderer.render(SettingsFrame(Nil)))
        network.expectSETTINGS()
        network.sendFrame(SettingsAckFrame(Nil))
        network.expectSettingsAck()

        get(1, "/closed")
        network.expectDecodedResponseHEADERSPairs(1, endStream = true) should contain(":status" -> "204")

        // RFC 9113 §6.3 permits PRIORITY in any stream state, including closed.
        network.sendPRIORITY(1, exclusiveFlag = false, streamDependency = 0, weight = 16)
        get(3, "/next")
        network.expectDecodedResponseHEADERSPairs(3, endStream = true) should contain(":status" -> "200")
        toServer.sendComplete()
        network.plainDataProbe.expectComplete()
      } finally {
        try network.plainDataProbe.cancel()
        finally loopback.terminate(1.second).futureValue
      }
    }

    "give a sibling new connection credit when a stream has exhausted both windows" in {
      val firstPrefix = ByteString(Array.tabulate[Byte](65535)(i => (i + (i >>> 8)).toByte))
      val firstTail = ByteString("A")
      val sibling = ByteString("B")
      val requests = TestProbe()
      val loopback = Http().newServerAt("127.0.0.1", 0).bind { request =>
        requests.ref ! request
        request.uri.path.toString match {
          case "/first" =>
            Future.successful(HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
              firstPrefix ++ firstTail)))
          case "/sibling" =>
            Future.successful(HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, sibling)))
          case _ =>
            Future.successful(HttpResponse(status = StatusCodes.NotFound))
        }
      }.futureValue
      val host = loopback.localAddress.getHostString
      val port = loopback.localAddress.getPort
      val authority = s"$host:$port"

      val toServer = TestPublisher.probe[ByteString]()
      val network = new Http2FrameHpackSupport with WindowTracking {
        override val frameProbeDelegate: Http2FrameProbe = Http2FrameProbe()
        override def sendBytes(bytes: ByteString): Unit = toServer.sendNext(bytes)
      }

      def request(streamId: Int, path: String): Unit = {
        val fields = network.encodeHeaderPairs(Seq(
          ":method" -> "GET", ":scheme" -> "http", ":authority" -> authority, ":path" -> path))
        network.sendHEADERS(streamId, endStream = true, endHeaders = true, fields)
        val received = requests.expectMsgType[HttpRequest]
        received.method shouldBe HttpMethods.GET
        received.uri shouldBe Uri(s"http://$authority$path")
        received.protocol shouldBe HttpProtocols.`HTTP/2.0`
        network.expectDecodedHEADERS(streamId, endStream = false).status shouldBe StatusCodes.OK
      }

      def expectBlocked(marker: String): Unit = {
        network.expectNoBytes(100.millis)
        // The same wire probe consumes the PING reply, so no buffered DATA may precede it.
        val payload = ByteString(marker)
        network.sendFrame(PingFrame(ack = false, payload))
        network.expectFrame(FrameType.PING, Flags.ACK, 0, payload)
      }

      try {
        val connected = Source.fromPublisher(toServer)
          .viaMat(Tcp(system).outgoingConnection(host, port))(Keep.right)
          .toMat(network.sink)(Keep.left)
          .run()
        connected.futureValue.remoteAddress.getPort shouldBe port

        network.sendBytes(Http2Protocol.ClientConnectionPreface ++ FrameRenderer.render(SettingsFrame(Nil)))
        network.expectSETTINGS()
        network.sendFrame(SettingsAckFrame(Nil))
        network.expectSettingsAck()

        request(1, "/first")
        var remaining = firstPrefix
        var framesLeft = firstPrefix.length + 1
        while (remaining.nonEmpty && framesLeft > 0) {
          val (endStream, data) = network.expectDATAFrame(1)
          endStream shouldBe false
          data shouldBe remaining.take(data.length)
          remaining = remaining.drop(data.length)
          framesLeft -= 1
        }
        remaining shouldBe ByteString.empty

        // RFC 9113 section 6.9.1: DATA consumes both windows, but HEADERS does not consume either.
        request(3, "/sibling")
        expectBlocked("before-B")
        network.sendWINDOW_UPDATE(0, 1)
        network.expectDATA(3, endStream = true, sibling)

        network.sendWINDOW_UPDATE(1, 1)
        expectBlocked("before-A")
        network.sendWINDOW_UPDATE(0, 1)
        network.expectDATA(1, endStream = true, firstTail)

        toServer.sendComplete()
        network.plainDataProbe.expectComplete()
      } finally {
        try network.plainDataProbe.cancel()
        finally loopback.terminate(1.second).futureValue
      }
    }

    "retain separate stream credits after reducing the initial window on a live connection" in {
      val siblingTail = Promise[ByteString]()
      val siblingFinished = Promise[pekko.Done]()
      val requests = TestProbe()
      val loopback = Http().newServerAt("127.0.0.1", 0).bind { request =>
        requests.ref ! request
        val response = request.uri.path.toString match {
          case "/debt" =>
            HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, ByteString("abcdEF")))
          case "/positive" =>
            val body = Source.single(ByteString("b")).concat(Source.future(siblingTail.future))
              .watchTermination { (_, done) =>
                val _ = siblingFinished.completeWith(done)
              }
            HttpResponse(entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, body))
          case _ => HttpResponse(status = StatusCodes.NotFound)
        }
        Future.successful(response)
      }.futureValue
      val host = loopback.localAddress.getHostString
      val port = loopback.localAddress.getPort
      val toServer = TestPublisher.probe[ByteString]()
      val network = new Http2FrameHpackSupport {
        override val frameProbeDelegate: Http2FrameProbe = Http2FrameProbe()
        override def sendBytes(bytes: ByteString): Unit = toServer.sendNext(bytes)
      }

      def open(streamId: Int, path: String): Unit = {
        val uri = Uri(s"http://$host:$port$path")
        val fields = network.encodeHeaderPairs(Seq(
          ":method" -> "GET", ":scheme" -> "http", ":authority" -> s"$host:$port", ":path" -> path))
        network.sendHEADERS(streamId, endStream = true, endHeaders = true, fields)
        val request = requests.expectMsgType[HttpRequest]
        request.method shouldBe HttpMethods.GET
        request.uri shouldBe uri
        request.protocol shouldBe HttpProtocols.`HTTP/2.0`
        network.expectDecodedHEADERS(streamId, endStream = false).status shouldBe StatusCodes.OK
      }

      def readNonterminal(streamId: Int, expected: ByteString): Unit = {
        @scala.annotation.tailrec
        def read(remaining: ByteString): Unit = {
          if (remaining.nonEmpty) {
            val (end, data) = network.expectDATAFrame(streamId)
            end shouldBe false
            data shouldBe remaining.take(data.length)
            read(remaining.drop(data.length))
          }
        }
        read(expected)
      }

      def checkpoint(marker: String): Unit = {
        val opaque = ByteString(marker)
        network.sendFrame(PingFrame(ack = false, opaque))
        // Use the same wire reader, so a DATA frame already sent cannot be skipped to find the ACK.
        network.expectFrame(FrameType.PING, Flags.ACK, 0, opaque)
      }

      try {
        val connected = Source.fromPublisher(toServer)
          .viaMat(Tcp(system).outgoingConnection(host, port))(Keep.right)
          .toMat(network.sink)(Keep.left)
          .run()
        connected.futureValue.remoteAddress.getPort shouldBe port

        val settings = SettingsFrame(Seq(Setting(SETTINGS_INITIAL_WINDOW_SIZE, 4)))
        network.sendBytes(Http2Protocol.ClientConnectionPreface ++ FrameRenderer.render(settings))
        network.expectSETTINGS()
        network.sendFrame(SettingsAckFrame(Nil))
        network.expectSettingsAck()

        open(1, "/debt")
        readNonterminal(1, ByteString("abcd"))
        open(3, "/positive")
        readNonterminal(3, ByteString("b"))

        // RFC 9113 §6.9.2: apply the signed delta to both active stream windows, not the connection.
        // The -2 delta leaves stream 1 at -2 and stream 3 at +1. Paying only the debt must not allow DATA.
        network.sendSETTING(SETTINGS_INITIAL_WINDOW_SIZE, 2)
        network.expectSettingsAck()
        network.sendWINDOW_UPDATE(1, 2)
        checkpoint("debtpaid")

        siblingTail.success(ByteString("CD"))
        readNonterminal(3, ByteString("C"))
        checkpoint("sibling0")
        network.sendWINDOW_UPDATE(3, 1)
        network.expectDATA(3, endStream = true, ByteString("D"))
        siblingFinished.future.futureValue shouldBe pekko.Done
        checkpoint("siblingX")

        network.sendWINDOW_UPDATE(1, 2)
        network.expectDATA(1, endStream = true, ByteString("EF"))
        toServer.sendComplete()
        network.plainDataProbe.expectComplete()
      } finally {
        siblingTail.trySuccess(ByteString("CD"))
        try network.plainDataProbe.cancel()
        finally loopback.terminate(1.second).futureValue
      }
    }

    for (batchDecodedBytes <- Seq(false, true)) {
      s"deliver a gzip request across both receive windows (batch decoded bytes: $batchDecodedBytes)" in {
        val connectionWindow = Http2Protocol.InitialWindowSize
        val streamId = 1
        val contentType = ContentTypes.`application/octet-stream`
        val input = new Array[Byte](3 * 64 * 1024)
        new Random(19L).nextBytes(input)
        val expectedBody = ByteString.fromArray(input)
        val compressedBytes = new ByteArrayOutputStream
        Using.resource(new GZIPOutputStream(compressedBytes))(_.write(input))
        val compressedBody = ByteString.fromArray(compressedBytes.toByteArray)
        compressedBody.size - 1 should be > (2 * connectionWindow)

        val firstDecoded = Promise[pekko.Done]()
        val firstDelivered = Promise[pekko.Done]()
        val requestSeen = Promise[(HttpProtocol, Boolean, HttpEncoding)]()
        val bodySeen = Promise[ByteString]()
        val coder = Coders.fromFlows(HttpEncodings.gzip, Compression.gzip,
          max => {
            val decode = Coders.Gzip.withMaxBytesPerChunk(max).decoderFlow.map { chunk =>
              if (chunk.nonEmpty) firstDecoded.trySuccess(pekko.Done)
              chunk
            }
            val deliver =
              if (batchDecodedBytes)
                decode.fold(Vector.empty[ByteString])(_ :+ _).mapConcat(chunks => chunks)
              else decode
            deliver.map { chunk =>
              if (chunk.nonEmpty) firstDelivered.trySuccess(pekko.Done)
              chunk
            }
          })

        val route = extractRequest { request =>
          requestSeen.trySuccess((request.protocol, request.entity.isStrict, request.encoding))
          decodeRequestWith(coder) {
            entity(as[ByteString]) { decoded =>
              bodySeen.trySuccess(decoded)
              complete(StatusCodes.NoContent)
            }
          }
        }
        val settings = ServerSettings(system).withEnableHttp2(true).mapHttp2Settings(
          _.withMinCollectStrictEntitySize(0)
            .withIncomingConnectionLevelBufferSize(connectionWindow)
            .withIncomingStreamLevelBufferSize(connectionWindow))
        val loopback = Http().newServerAt("127.0.0.1", 0).withSettings(settings)
          .bind(Route.toFunction(route)).futureValue
        val host = loopback.localAddress.getHostString
        val port = loopback.localAddress.getPort
        val toServer = TestPublisher.probe[ByteString]()
        val network = new Http2FrameHpackSupport with WindowTracking {
          override val frameProbeDelegate: Http2FrameProbe = Http2FrameProbe()
          override def sendBytes(bytes: ByteString): Unit = toServer.sendNext(bytes)
        }

        def sendBody(bytes: ByteString, endStream: Boolean): Unit = {
          var remaining = bytes
          while (remaining.nonEmpty) {
            val available = network.remainingWindowForIncomingData(streamId)
            if (available == 0) network.expectWindowUpdate()
            else {
              val size = available min Http2Protocol.InitialMaxFrameSize
              val (chunk, rest) = remaining.splitAt(size)
              network.sendDATA(streamId, endStream && rest.isEmpty, chunk)
              remaining = rest
            }
          }
        }

        @tailrec def expectResponse(updatesLeft: Int): Unit = {
          val frame = network.expectFrameHeader()
          val payload = network.expectBytes(frame.payloadLength)
          if (frame.frameType == FrameType.WINDOW_UPDATE && updatesLeft > 0) expectResponse(updatesLeft - 1)
          else {
            frame.frameType shouldBe FrameType.HEADERS
            frame.streamId shouldBe streamId
            frame.flags shouldBe (Flags.END_HEADERS | Flags.END_STREAM)
            network.decodeHeadersToResponse(payload).status shouldBe StatusCodes.NoContent
          }
        }

        try {
          val connected = Source.fromPublisher(toServer)
            .viaMat(Tcp(system).outgoingConnection(host, port))(Keep.right)
            .toMat(network.sink)(Keep.left)
            .run()
          connected.futureValue.remoteAddress.getPort shouldBe port
          network.sendBytes(Http2Protocol.ClientConnectionPreface ++ FrameRenderer.render(SettingsFrame(Nil)))
          val initial = network.expectSETTINGS()
          val streamWindow = initial.settings.collectFirst {
            case Setting(SETTINGS_INITIAL_WINDOW_SIZE, size) => size
          }.getOrElse(Http2Protocol.InitialWindowSize)
          streamWindow shouldBe connectionWindow
          network.remainingWindowForIncomingDataOnConnection shouldBe connectionWindow
          network.sendFrame(SettingsAckFrame(Nil))
          network.expectSettingsAck()

          val fields = network.encodeHeaderPairs(Seq(
            ":method" -> "POST", ":scheme" -> "http", ":authority" -> s"$host:$port", ":path" -> "/upload",
            "content-type" -> contentType.toString, "content-encoding" -> "gzip"))
          network.sendHEADERS(streamId, endStream = false, endHeaders = true, fields)
          requestSeen.future.futureValue shouldBe (HttpProtocols.`HTTP/2.0`, false, HttpEncodings.gzip)

          // RFC 9113 sections 5.2.1 and 6.9.1: credit applies to DATA payload bytes, not decoded bytes.
          // Leave the request open until a prefix larger than both initial windows has crossed the wire.
          val (prefix, lastByte) = compressedBody.splitAt(compressedBody.size - 1)
          network.within(8.seconds) { sendBody(prefix, endStream = false) }
          firstDecoded.future.futureValue shouldBe pekko.Done
          if (batchDecodedBytes) firstDelivered.isCompleted shouldBe false
          else firstDelivered.future.futureValue shouldBe pekko.Done
          bodySeen.isCompleted shouldBe false

          network.within(8.seconds) {
            sendBody(lastByte, endStream = true)
            expectResponse(updatesLeft = 16)
          }
          firstDelivered.future.futureValue shouldBe pekko.Done
          bodySeen.future.futureValue shouldBe expectedBody
          toServer.sendComplete()
          network.plainDataProbe.expectComplete()
        } finally {
          try network.plainDataProbe.cancel()
          finally loopback.terminate(1.second).futureValue
        }
      }
    }

    "respond to cleartext HTTP/2 requests with cleartext HTTP/2 (connection level client API)" in {
      val connectionFlow = Http().connectionTo(binding.localAddress.getHostName).toPort(
        binding.localAddress.getPort).http2WithPriorKnowledge()

      val (queue, headFuture) = Source.queue(1000, OverflowStrategy.fail)
        .via(connectionFlow)
        .toMat(Sink.headOption)(Keep.both)
        .run()
      queue.offer(HttpRequest())
      val head = headFuture.futureValue
      head.isEmpty should be(false)
      val response = head.get
      response.entity.discardBytes()
      response.status should ===(StatusCodes.ImATeapot)
      queue.complete()
    }

    for ((javaApi, https) <- Seq(false -> false, true -> false, true -> true)) {
      val api = if (javaApi) "Java" else "Scala"
      val transport = if (https) "HTTPS with h2 ALPN" else "cleartext"
      s"serve application-handled HTTP/2 CONNECT through the $api ServerBuilder.bind over $transport" in {
        val (port, unbind) =
          if (javaApi) {
            val settings = Http2ConnectJavaHandler.settings(system, Http2Protocol.InitialWindowSize)
            val builder = pekko.http.javadsl.Http.get(system).newServerAt("127.0.0.1", 0).withSettings(settings)
            val secured = if (https) builder.enableHttps(ExampleHttpContexts.getExampleServerContext()) else builder
            val handler: Function[javadsl.model.HttpRequest, CompletionStage[javadsl.model.HttpResponse]] =
              Http2ConnectJavaHandler.echo(_)
            val server = secured.bind(handler).asScala.futureValue
            (server.localAddress.getPort, () => server.unbind().asScala)
          } else {
            val settings = ServerSettings(system).mapHttp2Settings(_.withAcceptConnectRequests(true)
              .withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))
            val server = Http().newServerAt("127.0.0.1", 0).withSettings(settings).bind { request =>
              val tunnel = request.attribute(AttributeKeys.http2ConnectData).get
              Future.successful(tunnel.accept(HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`,
                tunnel.data.map(bytes => ByteString("local:") ++ bytes))))
            }.futureValue
            (server.localAddress.getPort, () => server.unbind())
          }

        val fromServer = Http2FrameProbe()
        val tcp = Tcp(system).outgoingConnection("127.0.0.1", port)
        val clientEngine = Promise[SSLEngine]()
        val connection =
          if (https) {
            val commands = BidiFlow.fromFlows(
              Flow[ByteString].map(SendBytes(_)),
              Flow[SslTlsInbound].collect { case SessionBytes(_, bytes) => bytes })
            val tls = TLS(() => {
                // Use the example CA and the certificate's name without doing a DNS lookup.
                val engine = ExampleHttpContexts.exampleClientContext.engineCreator(Some("pekko.example.org" -> port))
                val params = engine.getSSLParameters
                params.setApplicationProtocols(Array("h2"))
                engine.setSSLParameters(params)
                clientEngine.success(engine)
                engine
              }, TLSClosing.eagerClose)
            commands.atop(tls).join(tcp)
          } else tcp
        val queue = Source.queue[ByteString](8, OverflowStrategy.fail)
          .via(connection)
          .toMat(fromServer.sink)(Keep.left)
          .run()
        try {
          def enqueue(bytes: ByteString): Unit = {
            val _ = queue.offer(bytes).futureValue
          }
          val codec = new Http2FrameHpackSupport {
            override def frameProbeDelegate: Http2FrameProbe = fromServer
            override def sendBytes(bytes: ByteString): Unit = enqueue(bytes)
          }
          codec.sendBytes(Http2Protocol.ClientConnectionPreface ++ FrameRenderer.render(SettingsFrame(Nil)))
          fromServer.expectSETTINGS()
          fromServer.expectSettingsAck()
          if (https) clientEngine.future.futureValue.getApplicationProtocol shouldBe "h2"
          codec.sendFrame(SettingsAckFrame(Nil))

          val headers = codec.encodeHeaderPairs(Seq(":method" -> "CONNECT", ":authority" -> "example.com:443"))
          codec.sendHEADERS(1, endStream = false, endHeaders = true, headers)
          // Inspect the wire status without replacing the decoder's cached representation.
          val responseHeaders = codec.expectDecodedResponseHEADERSPairs(1, endStream = false)
          codec.decoder.endHeaderBlock() shouldBe false
          responseHeaders.collect { case (":status", code) => code } shouldBe Seq("200")

          // Normal tunnel traffic addressed only to this loopback handler, not the request's authority.
          codec.sendDATA(1, endStream = true, ByteString("hello"))
          fromServer.expectDATA(1, endStream = true, ByteString("local:hello"))
        } finally {
          queue.complete()
          fromServer.plainDataProbe.cancel()
          unbind().futureValue
        }
      }
    }

    "send ':scheme' and ':authority' for a relative URI from the connection (connection level client API)" in {
      val echoBinding = Http().newServerAt("127.0.0.1", 0).bind(request =>
        Future.successful(HttpResponse(entity = request.uri.toString))).futureValue
      val (host, port) = (echoBinding.localAddress.getHostName, echoBinding.localAddress.getPort)
      val connectionFlow = Http().connectionTo(host).toPort(port).http2WithPriorKnowledge()

      val response = Source.single(HttpRequest(uri = "/foo")).via(connectionFlow).runWith(Sink.head).futureValue
      response.status should ===(StatusCodes.OK)
      response.entity.toStrict(3.seconds).futureValue.data.utf8String should ===(s"http://$host:$port/foo")
      echoBinding.unbind().futureValue
    }
  }
}
