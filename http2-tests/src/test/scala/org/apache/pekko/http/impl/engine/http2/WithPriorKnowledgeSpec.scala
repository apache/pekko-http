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

import java.util.Base64

import scala.concurrent.Future
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ HttpProtocols, HttpRequest, HttpResponse, StatusCodes }
import pekko.stream.OverflowStrategy
import pekko.stream.scaladsl.{ Keep, Source, Tcp }
import pekko.stream.scaladsl.Sink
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
        wire.expectGOAWAY() shouldBe ((0, ErrorCode.NO_ERROR))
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
          wire.expectGOAWAY() shouldBe ((1, ErrorCode.NO_ERROR))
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
      } finally server.unbind().futureValue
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
