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

import scala.annotation.tailrec
import scala.concurrent.duration._
import scala.concurrent.{ Future, Promise }

import org.apache.pekko
import pekko.http.impl.engine.http2.FrameEvent.{ GoAwayFrame, Setting, SettingsAckFrame, SettingsFrame }
import pekko.http.impl.engine.http2.Http2Protocol.{ ErrorCode, SettingIdentifier }
import pekko.http.impl.engine.http2.Http2Protocol.SettingIdentifier._
import pekko.http.impl.engine.http2.framing.FrameRenderer
import pekko.http.impl.util._
import pekko.http.scaladsl.{ Http, HttpConnectionContext }
import pekko.http.scaladsl.model.{
  ContentTypes,
  HttpEntity,
  HttpMethod,
  HttpMethods,
  HttpRequest,
  HttpResponse,
  ResponseEntity,
  StatusCodes
}
import pekko.http.scaladsl.model.headers.{ `If-None-Match`, EntityTag }
import pekko.http.scaladsl.model.http2.Http2SettingsHeader
import pekko.http.scaladsl.server.Directives.{ complete, conditionalWithRepresentationLength }
import pekko.http.scaladsl.server.Route
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.{ ActorAttributes, Materializer }
import pekko.stream.scaladsl.{ Flow, Source, Tcp }
import pekko.stream.testkit.TestPublisher
import pekko.testkit.TestProbe
import pekko.util.ByteString

class H2cUpgradeSpec extends PekkoSpecWithMaterializer("""
    pekko.http.server.http2.log-frames = on
  """) {

  override implicit val patience: PatienceConfig = PatienceConfig(5.seconds, 5.seconds)

  "An HTTP/1.1 server without TLS that allows upgrading to cleartext HTTP/2" should {
    val binding = Http2().bindAndHandleAsync(
      _ => Future.successful(HttpResponse(status = StatusCodes.ImATeapot)),
      "127.0.0.1",
      port = 0,
      HttpConnectionContext()).futureValue

    // Legacy h2c Upgrade from RFC 7540 section 3.2. RFC 9113 sections 11.1 and 11.2 mark it obsolete.
    "respond with HTTP 101 and no initial settings" in {
      val settings = encode(Nil)
      // Settings are placed directly in the HTTP header, without any framing,
      // so 'no settings' just yields the empty string:
      settings shouldBe ""
      testWith(settings)
    }

    "respond with HTTP 101 and some initial settings" in {
      // Real-world settings example as used by curl.
      val settings = encode(Seq(
        (SETTINGS_MAX_CONCURRENT_STREAMS, 100),
        (SETTINGS_INITIAL_WINDOW_SIZE, 33554432),
        (SETTINGS_ENABLE_PUSH, 0)))
      settings shouldBe "AAMAAABkAAQCAAAAAAIAAAAA"
      // Settings payload without the HTTP/2 frame header.
      Http2SettingsHeader.headerValueToBinary("AAMAAABkAAQCAAAAAAIAAAAA") shouldBe ByteString.fromInts(
        0, 3, 0, 0, 0, 100, // SETTINGS_MAX_CONCURRENT_STREAMS = 100
        0, 4, 2, 0, 0, 0, // SETTINGS_INITIAL_WINDOW_SIZE = 33554432
        0, 2, 0, 0, 0, 0) // SETTINGS_ENABLE_PUSH = 0
      testWith(settings)
    }

    "run the handler of an upgraded connection on the dispatcher of the binding's materializer" in {
      val dispatcherId = "pekko.actor.default-blocking-io-dispatcher"
      val bindingMaterializer = Materializer.createMaterializer(system, ActorAttributes.dispatcher(dispatcherId))
      val handlerThread = Promise[String]()
      try {
        val server = Http2().bindAndHandleAsync(
          _ => {
            handlerThread.trySuccess(Thread.currentThread().getName)
            Future.successful(HttpResponse(status = StatusCodes.ImATeapot))
          },
          "127.0.0.1",
          port = 0,
          HttpConnectionContext())(bindingMaterializer).awaitResult(5.seconds)
        try {
          testWith(encode(Nil), server)
          handlerThread.future.awaitResult(5.seconds) should include(dispatcherId)
        } finally server.terminate(1.second).awaitResult(5.seconds)
      } finally bindingMaterializer.shutdown()
    }

    "respond with HTTP 101 for initial settings at the bounds of their valid ranges" in {
      testWith(encode(Seq(
        (SETTINGS_ENABLE_PUSH, 1),
        (SETTINGS_INITIAL_WINDOW_SIZE, Int.MaxValue),
        (SETTINGS_MAX_FRAME_SIZE, Http2Protocol.MinFrameSize))))
      testWith(encode(Seq(
        (SETTINGS_INITIAL_WINDOW_SIZE, 0),
        (SETTINGS_MAX_FRAME_SIZE, Http2Protocol.MaxFrameSize))))
    }

    // RFC 9113, section 6.5.2 defines the valid values, any other is a connection error in a SETTINGS frame. The
    // connection is not switched to HTTP/2 with such a value, so that the request is still answered.
    for ((name, setting) <- Seq[(String, (SettingIdentifier, Int))](
        "SETTINGS_ENABLE_PUSH = 2" -> (SETTINGS_ENABLE_PUSH -> 2),
        "SETTINGS_ENABLE_PUSH = 2^32-1" -> (SETTINGS_ENABLE_PUSH -> -1),
        "SETTINGS_MAX_FRAME_SIZE = 100" -> (SETTINGS_MAX_FRAME_SIZE -> 100),
        "SETTINGS_MAX_FRAME_SIZE = 2^14-1" -> (SETTINGS_MAX_FRAME_SIZE -> (Http2Protocol.MinFrameSize - 1)),
        "SETTINGS_MAX_FRAME_SIZE = 2^24" -> (SETTINGS_MAX_FRAME_SIZE -> (Http2Protocol.MaxFrameSize + 1)),
        "SETTINGS_INITIAL_WINDOW_SIZE = 2^31" -> (SETTINGS_INITIAL_WINDOW_SIZE -> Int.MinValue))) {
      s"not upgrade a request with $name in HTTP2-Settings, and handle it as HTTP/1.1" in {
        // a valid setting before and after the invalid one
        val settings =
          encode(Seq(SETTINGS_MAX_CONCURRENT_STREAMS -> 100, setting, SETTINGS_HEADER_TABLE_SIZE -> 4096))
        val request = Seq("GET / HTTP/1.1", "Host: localhost", "Connection: Upgrade, HTTP2-Settings", "Upgrade: h2c",
          s"HTTP2-Settings: $settings", "", "").mkString("\r\n")
        val frameProbe = Http2FrameProbe()

        Source.single(ByteString(request)).concat(Source.maybe)
          .via(Tcp(system).outgoingConnection(binding.localAddress.getHostString, binding.localAddress.getPort))
          .runWith(frameProbe.sink)

        try {
          val headers = readToEndOfHeader(frameProbe)
          headers should startWith("HTTP/1.1 418 ")
          (headers should not).include("Upgrade: h2c")
          // nothing follows the HTTP/1.1 response: no SETTINGS or GOAWAY frame and no response on stream 1
          frameProbe.plainDataProbe.expectNoBytes(100.millis)
        } finally frameProbe.plainDataProbe.cancel()
      }
    }

    for ((name, connectionFields) <- Seq(
        "a combined field" -> Seq("Connection: Upgrade, HTTP2-Settings"),
        "separate fields" -> Seq("Connection: Upgrade", "Connection: HTTP2-Settings"),
        "separate fields beside another option" ->
        Seq("Connection: keep-alive", "Connection: Upgrade", "Connection: HTTP2-Settings"),
        "a different case" -> Seq("Connection: UPGRADE, http2-settings"))) {
      s"accept h2c upgrade with required Connection options in $name" in {
        val settings = encode(Seq(SETTINGS_ENABLE_PUSH -> 0))
        val receivedRequest = Promise[HttpRequest]()
        val applicationResponse = Promise[HttpResponse]()
        val binding = Http2().bindAndHandleAsync(
          request => {
            val _ = receivedRequest.trySuccess(request)
            applicationResponse.future
          },
          "127.0.0.1",
          port = 0,
          HttpConnectionContext()).awaitResult(5.seconds)

        val outgoing = TestPublisher.probe[ByteString]()
        val network = new Http2FrameHpackSupport {
          override val frameProbeDelegate: Http2FrameProbe = Http2FrameProbe()
          override def sendBytes(bytes: ByteString): Unit = outgoing.sendNext(bytes)
        }
        try {
          Source.fromPublisher(outgoing)
            .via(Tcp(system).outgoingConnection(binding.localAddress.getHostString, binding.localAddress.getPort))
            .runWith(network.sink)

          try {
            val host = s"${binding.localAddress.getHostString}:${binding.localAddress.getPort}"
            val request = Seq("GET /upgrade HTTP/1.1", s"Host: $host", "Upgrade: h2c",
              s"HTTP2-Settings: $settings") ++ connectionFields ++ Seq("", "")
            network.sendBytes(ByteString(request.mkString("\r\n")))
            expectSwitchingProtocols(network)

            network.sendBytes(Http2Protocol.ClientConnectionPreface ++
              FrameRenderer.render(SettingsFrame(Seq(Setting(SETTINGS_ENABLE_PUSH, 0)))))
            network.expectSETTINGS()
            network.sendFrame(SettingsAckFrame(Nil))
            network.expectSettingsAck()

            val handled = receivedRequest.future.awaitResult(5.seconds)
            handled.method shouldBe HttpMethods.GET
            handled.uri.path.toString shouldBe "/upgrade"
            applicationResponse.success(HttpResponse())
            network.expectDecodedResponseHEADERSPairs(streamId = 1) should contain(":status" -> "200")
          } finally network.plainDataProbe.cancel()
        } finally binding.terminate(1.second).awaitResult(5.seconds)
      }
    }

    // RFC 9110, section 7.8
    "ignore an upgrade of an HTTP/1.0 request" in {
      val request = Seq("GET / HTTP/1.0", "Host: localhost", "Connection: Upgrade, HTTP2-Settings", "Upgrade: h2c",
        s"HTTP2-Settings: ${encode(Nil)}", "", "").mkString("\r\n")
      val frameProbe = Http2FrameProbe()

      Source.single(ByteString(request)).concat(Source.maybe)
        .via(Tcp(system).outgoingConnection(binding.localAddress.getHostString, binding.localAddress.getPort))
        .runWith(frameProbe.sink)

      try {
        val headers = readToEndOfHeader(frameProbe)
        headers should startWith("HTTP/1.1 418 ")
        (headers should not).include("Upgrade: h2c")
      } finally frameProbe.plainDataProbe.cancel()
    }

    // RFC 7540, section 3.2.1 and RFC 9110, section 7.8: `Upgrade` and `HTTP2-Settings` are only meant for the next
    // hop, so their sender has to list both as connection options.
    for ((name, connectionFields) <- Seq(
        "no Connection field" -> Nil,
        "only the upgrade connection option" -> Seq("Connection: Upgrade"),
        "only the HTTP2-Settings connection option" -> Seq("Connection: HTTP2-Settings"),
        "only other connection options" -> Seq("Connection: keep-alive", "Connection: te"))) {
      s"not upgrade a request with $name, and handle it as HTTP/1.1" in {
        val request =
          (Seq("GET / HTTP/1.1", "Host: localhost", "Upgrade: h2c", s"HTTP2-Settings: ${encode(Nil)}") ++
          connectionFields ++ Seq("", "")).mkString("\r\n")
        val frameProbe = Http2FrameProbe()

        Source.single(ByteString(request)).concat(Source.maybe)
          .via(Tcp(system).outgoingConnection(binding.localAddress.getHostString, binding.localAddress.getPort))
          .runWith(frameProbe.sink)

        try {
          val headers = readToEndOfHeader(frameProbe)
          headers should startWith("HTTP/1.1 418 ")
          (headers should not).include("Upgrade: h2c")
          // nothing follows the HTTP/1.1 response: no SETTINGS frame and no response on stream 1
          frameProbe.plainDataProbe.expectNoBytes(100.millis)
        } finally frameProbe.plainDataProbe.cancel()
      }
    }

    // RFC 9112, section 9.6: the connection is closed after the response to such a request, so it cannot go on with
    // HTTP/2. RFC 9110, section 7.8 allows a server to ignore `Upgrade`.
    for ((name, connectionFields) <- Seq(
        "a combined field" -> Seq("Connection: close, Upgrade, HTTP2-Settings"),
        "separate fields" -> Seq("Connection: Upgrade, HTTP2-Settings", "Connection: Close"))) {
      s"not upgrade a request with the close connection option in $name, and handle it as HTTP/1.1" in {
        val request =
          (Seq("GET / HTTP/1.1", "Host: localhost", "Upgrade: h2c", s"HTTP2-Settings: ${encode(Nil)}") ++
          connectionFields ++ Seq("", "")).mkString("\r\n")
        val frameProbe = Http2FrameProbe()

        Source.single(ByteString(request)).concat(Source.maybe)
          .via(Tcp(system).outgoingConnection(binding.localAddress.getHostString, binding.localAddress.getPort))
          .runWith(frameProbe.sink)

        try {
          val headers = readToEndOfHeader(frameProbe)
          headers should startWith("HTTP/1.1 418 ")
          headers should include("Connection: close\r\n")
          (headers should not).include("Upgrade: h2c")
          frameProbe.plainDataProbe.expectComplete()
        } finally frameProbe.plainDataProbe.cancel()
      }
    }

    // The content of the upgrade request would still be arriving as HTTP/1.1 after the switch: the handler of stream 1
    // would not get it, and the HTTP/2 layer would read it as the connection preface and frames. Each body below is
    // such a preface and SETTINGS frame, which an upgraded connection would answer with HTTP/2 frames.
    for ((name, framing) <- Seq[(String, ByteString => ByteString)](
        "a Content-Length body" -> (body => ByteString(s"Content-Length: ${body.length}\r\n\r\n") ++ body),
        "a chunked body" ->
        (body =>
          ByteString(s"Transfer-Encoding: chunked\r\n\r\n${body.length.toHexString}\r\n") ++ body ++
          ByteString("\r\n0\r\n\r\n")))) {
      s"not upgrade a request with $name, and handle it as HTTP/1.1" in {
        val receivedBody = Promise[ByteString]()
        val binding = Http2().bindAndHandleAsync(
          request =>
            request.entity.toStrict(5.seconds).map { entity =>
              receivedBody.trySuccess(entity.data)
              HttpResponse(entity = "handled")
            }(system.dispatcher),
          "127.0.0.1",
          port = 0,
          HttpConnectionContext()).awaitResult(5.seconds)

        try {
          val body = Http2Protocol.ClientConnectionPreface ++
            FrameRenderer.render(SettingsFrame(Seq(Setting(SETTINGS_ENABLE_PUSH, 0))))
          val request = ByteString(s"POST /upgrade HTTP/1.1\r\nHost: localhost\r\nUpgrade: h2c\r\n" +
            s"HTTP2-Settings: ${encode(Nil)}\r\nConnection: Upgrade, HTTP2-Settings\r\n") ++ framing(body)
          val frameProbe = Http2FrameProbe()

          Source.single(request).concat(Source.maybe)
            .via(Tcp(system).outgoingConnection(binding.localAddress.getHostString, binding.localAddress.getPort))
            .runWith(frameProbe.sink)

          try {
            val headers = readToEndOfHeader(frameProbe)
            headers should startWith("HTTP/1.1 200 OK")
            (headers should not).include("Upgrade: h2c")
            frameProbe.plainDataProbe.expectBytes(ByteString("handled"))
            receivedBody.future.awaitResult(5.seconds) shouldEqual body
            // nothing follows the HTTP/1.1 response: the body was not read as an HTTP/2 preface and SETTINGS frame
            frameProbe.plainDataProbe.expectNoBytes(100.millis)
          } finally frameProbe.plainDataProbe.cancel()
        } finally binding.terminate(1.second).awaitResult(5.seconds)
      }
    }

    "not upgrade a request whose Content-Length body arrives after the headers, and handle it as HTTP/1.1" in {
      val handlerStarted = Promise[Unit]()
      val receivedBody = Promise[ByteString]()
      val binding = Http2().bindAndHandleAsync(
        request => {
          handlerStarted.trySuccess(())
          request.entity.toStrict(5.seconds).map { entity =>
            receivedBody.trySuccess(entity.data)
            HttpResponse(entity = "handled")
          }(system.dispatcher)
        },
        "127.0.0.1",
        port = 0,
        HttpConnectionContext()).awaitResult(5.seconds)

      val outgoing = TestPublisher.probe[ByteString]()
      val frameProbe = Http2FrameProbe()
      try {
        val body = Http2Protocol.ClientConnectionPreface ++
          FrameRenderer.render(SettingsFrame(Seq(Setting(SETTINGS_ENABLE_PUSH, 0))))
        val requestHeaders = ByteString(s"POST /upgrade HTTP/1.1\r\nHost: localhost\r\nUpgrade: h2c\r\n" +
          s"HTTP2-Settings: ${encode(Nil)}\r\nConnection: Upgrade, HTTP2-Settings\r\n" +
          s"Content-Length: ${body.length}\r\n\r\n")

        Source.fromPublisher(outgoing)
          .via(Tcp(system).outgoingConnection(binding.localAddress.getHostString, binding.localAddress.getPort))
          .runWith(frameProbe.sink)

        try {
          outgoing.sendNext(requestHeaders)
          // Wait until the handler has been invoked with the streamed (HttpEntity.Default) entity before sending body.
          handlerStarted.future.awaitResult(5.seconds)
          outgoing.sendNext(body)

          val headers = readToEndOfHeader(frameProbe)
          headers should startWith("HTTP/1.1 200 OK")
          (headers should not).include("Upgrade: h2c")
          frameProbe.plainDataProbe.expectBytes(ByteString("handled"))
          receivedBody.future.awaitResult(5.seconds) shouldEqual body
          frameProbe.plainDataProbe.expectNoBytes(100.millis)
        } finally frameProbe.plainDataProbe.cancel()
      } finally binding.terminate(1.second).awaitResult(5.seconds)
    }

    // RFC 7540, section 3.2.1: the settings of the upgrade request apply from the start, the 101 response acknowledges
    // them. RFC 7541, section 4.2: a reduced table size has to be signalled at the start of the next header block.
    for ((size, sizeUpdate) <- Seq(0 -> ByteString(0x20), 1024 -> ByteString(0x3F, 0xE1, 0x07))) {
      s"apply SETTINGS_HEADER_TABLE_SIZE = $size from HTTP2-Settings to the first header block" in {
        val outgoing = TestPublisher.probe[ByteString]()
        val network = new Http2FrameHpackSupport {
          override val frameProbeDelegate: Http2FrameProbe = Http2FrameProbe()
          override def sendBytes(bytes: ByteString): Unit = outgoing.sendNext(bytes)
        }
        Source.fromPublisher(outgoing)
          .via(Tcp(system).outgoingConnection(binding.localAddress.getHostString, binding.localAddress.getPort))
          .runWith(network.sink)

        try {
          // the decoder of the client already uses the size that it announced, and insists on the size update
          network.decoder.setMaxHeaderTableSize(size)
          val request = Seq("GET / HTTP/1.1", "Host: localhost", "Connection: Upgrade, HTTP2-Settings", "Upgrade: h2c",
            s"HTTP2-Settings: ${encode(Seq(SETTINGS_HEADER_TABLE_SIZE -> size))}", "", "").mkString("\r\n")
          network.sendBytes(ByteString(request))
          expectSwitchingProtocols(network)
          network.expectSETTINGS()

          val block = network.expectHeaderBlock(1, endStream = true)
          block.take(sizeUpdate.length) shouldBe sizeUpdate
          network.decodeHeaders(block) should contain(":status" -> "418")
          network.decoder.endHeaderBlock() shouldBe false
          network.decoder.getMaxHeaderTableSize shouldBe size
        } finally network.plainDataProbe.cancel()
      }
    }

    // RFC 9110, section 9.3.2: the response to HEAD has no content, but it can have the content-length that the response
    // to GET would have.
    for {
      transparentHeadRequests <- Seq(false, true)
      (name, entity, contentLength) <- Seq[(String, ResponseEntity, Option[String])](
        ("a strict entity", HttpEntity("content"), Some("7")),
        ("a chunked entity",
          HttpEntity(ContentTypes.`application/octet-stream`, Source.single(ByteString("content"))), None),
        ("an empty entity", HttpEntity.Empty, None))
    } s"not send the content of $name for a HEAD upgrade request with transparent-head-requests = $transparentHeadRequests" in {
      val receivedMethod = Promise[HttpMethod]()
      val applicationResponse = Promise[HttpResponse]()
      val binding = Http2().bindAndHandleAsync(
        request => {
          receivedMethod.trySuccess(request.method)
          applicationResponse.future
        },
        "127.0.0.1",
        port = 0,
        HttpConnectionContext(),
        ServerSettings(system).withTransparentHeadRequests(transparentHeadRequests)).awaitResult(5.seconds)

      val outgoing = TestPublisher.probe[ByteString]()
      val network = new Http2FrameHpackSupport {
        override val frameProbeDelegate: Http2FrameProbe = Http2FrameProbe()
        override def sendBytes(bytes: ByteString): Unit = outgoing.sendNext(bytes)
      }
      try {
        Source.fromPublisher(outgoing)
          .via(Tcp(system).outgoingConnection(binding.localAddress.getHostString, binding.localAddress.getPort))
          .runWith(network.sink)

        try {
          network.sendBytes(ByteString(Seq("HEAD / HTTP/1.1", "Host: localhost",
            "Connection: Upgrade, HTTP2-Settings", "Upgrade: h2c", s"HTTP2-Settings: ${encode(Nil)}", "", "").mkString(
            "\r\n")))
          expectSwitchingProtocols(network)
          network.sendBytes(Http2Protocol.ClientConnectionPreface ++ FrameRenderer.render(SettingsFrame(Nil)))
          network.expectSETTINGS()

          network.sendFrame(SettingsAckFrame(Nil))
          network.expectSettingsAck()

          receivedMethod.future.awaitResult(5.seconds) shouldBe (
            if (transparentHeadRequests) HttpMethods.GET else HttpMethods.HEAD)
          applicationResponse.success(HttpResponse(entity = entity))
          val response = network.expectDecodedResponseHEADERSPairs(streamId = 1, endStream = true)
          response should contain(":status" -> "200")
          response.collectFirst { case ("content-length", value) => value } shouldBe contentLength

          // the response to a later GET request is not affected
          network.sendRequest(3, HttpRequest(uri = "http://localhost/"))
          network.expectDecodedResponseHEADERSPairs(streamId = 3, endStream = entity.isKnownEmpty) should contain(
            ":status" -> "200")
        } finally network.plainDataProbe.cancel()
      } finally binding.terminate(1.second).awaitResult(5.seconds)
    }

    "advertise a conditional representation length for an HTTP/2 request, but not for the upgrade request" in {
      val handler = Route.toFunction(
        conditionalWithRepresentationLength(Some(EntityTag("v1")), None, 7L) { complete("content") })(system)
      val settingsAcknowledged = Promise[Unit]()
      val binding = Http2().bindAndHandleAsync(
        request => settingsAcknowledged.future.flatMap(_ => handler(request))(system.dispatcher),
        "127.0.0.1",
        port = 0,
        HttpConnectionContext()).awaitResult(5.seconds)

      val outgoing = TestPublisher.probe[ByteString]()
      val network = new Http2FrameHpackSupport {
        override val frameProbeDelegate: Http2FrameProbe = Http2FrameProbe()
        override def sendBytes(bytes: ByteString): Unit = outgoing.sendNext(bytes)
      }
      try {
        Source.fromPublisher(outgoing)
          .via(Tcp(system).outgoingConnection(binding.localAddress.getHostString, binding.localAddress.getPort))
          .runWith(network.sink)

        try {
          network.sendBytes(ByteString(Seq("GET / HTTP/1.1", "Host: localhost", "If-None-Match: \"v1\"",
            "Connection: Upgrade, HTTP2-Settings", "Upgrade: h2c", s"HTTP2-Settings: ${encode(Nil)}", "", "").mkString(
            "\r\n")))
          expectSwitchingProtocols(network)
          network.sendBytes(Http2Protocol.ClientConnectionPreface ++ FrameRenderer.render(SettingsFrame(Nil)))
          network.expectSETTINGS()

          network.sendFrame(SettingsAckFrame(Nil))
          network.expectSettingsAck()
          settingsAcknowledged.success(())

          // the upgrade request was received as HTTP/1.1
          val upgraded = network.expectDecodedResponseHEADERSPairs(streamId = 1, endStream = true)
          upgraded should contain(":status" -> "304")
          upgraded.filter(_._1 == "content-length") shouldBe empty

          network.sendRequest(3,
            HttpRequest(uri = "http://localhost/", headers = List(`If-None-Match`(EntityTag("v1")))))
          val native = network.expectDecodedResponseHEADERSPairs(streamId = 3, endStream = true)
          native should contain(":status" -> "304")
          native.filter(_._1 == "content-length") shouldBe Vector("content-length" -> "7")
        } finally network.plainDataProbe.cancel()
      } finally binding.terminate(1.second).awaitResult(5.seconds)
    }

    "upgrade a POST request with Content-Length: 0" in {
      val receivedRequest = Promise[HttpRequest]()
      val applicationResponse = Promise[HttpResponse]()
      val binding = Http2().bindAndHandleAsync(
        request => {
          receivedRequest.trySuccess(request)
          applicationResponse.future
        },
        "127.0.0.1",
        port = 0,
        HttpConnectionContext()).awaitResult(5.seconds)

      val outgoing = TestPublisher.probe[ByteString]()
      val network = new Http2FrameHpackSupport {
        override val frameProbeDelegate: Http2FrameProbe = Http2FrameProbe()
        override def sendBytes(bytes: ByteString): Unit = outgoing.sendNext(bytes)
      }
      try {
        Source.fromPublisher(outgoing)
          .via(Tcp(system).outgoingConnection(binding.localAddress.getHostString, binding.localAddress.getPort))
          .runWith(network.sink)

        try {
          val request = Seq(
            "POST /upgrade HTTP/1.1",
            "Host: localhost",
            "Upgrade: h2c",
            s"HTTP2-Settings: ${encode(Nil)}",
            "Connection: Upgrade, HTTP2-Settings",
            "Content-Length: 0",
            "",
            "").mkString("\r\n")
          network.sendBytes(ByteString(request))
          expectSwitchingProtocols(network)

          network.sendBytes(Http2Protocol.ClientConnectionPreface ++
            FrameRenderer.render(SettingsFrame(Seq(Setting(SETTINGS_ENABLE_PUSH, 0)))))
          network.expectSETTINGS()
          network.sendFrame(SettingsAckFrame(Nil))
          network.expectSettingsAck()

          receivedRequest.future.awaitResult(5.seconds).method shouldBe HttpMethods.POST
          applicationResponse.success(HttpResponse())
          network.expectDecodedResponseHEADERSPairs(streamId = 1) should contain(":status" -> "200")
        } finally network.plainDataProbe.cancel()
      } finally binding.terminate(1.second).awaitResult(5.seconds)
    }

    // RFC 7540, section 3.2: the upgrade request is stream 1, which is half-closed on the side of the client.
    "answer the upgrade request after a later request" in new UpgradedConnection {
      network.sendRequest(3, HttpRequest(uri = "http://localhost/later"))
      expectRequest("/later").success(HttpResponse(StatusCodes.Accepted))
      network.expectDecodedResponseHEADERSPairs(streamId = 3) should contain(":status" -> "202")

      upgradeResponse.success(HttpResponse())
      network.expectDecodedResponseHEADERSPairs(streamId = 1) should contain(":status" -> "200")
      terminateBinding()
    }

    "answer the upgrade request after a GOAWAY of the client" in new UpgradedConnection {
      network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR))
      network.expectGOAWAY(1)._2 shouldBe ErrorCode.NO_ERROR

      upgradeResponse.success(HttpResponse())
      network.expectDecodedResponseHEADERSPairs(streamId = 1) should contain(":status" -> "200")
      network.plainDataProbe.expectComplete()
      terminateBinding()
    }

    "close an idle upgraded connection when the binding is terminated" in new UpgradedConnection {
      upgradeResponse.success(HttpResponse())
      network.expectDecodedResponseHEADERSPairs(streamId = 1) should contain(":status" -> "200")

      val terminated = server.terminate(1.minute)
      network.expectGOAWAY(1)._2 shouldBe ErrorCode.NO_ERROR
      network.plainDataProbe.expectComplete()
      terminated.awaitResult(5.seconds)
    }

    "answer requests in flight on an upgraded connection before the termination of the binding completes" in
    new UpgradedConnection {
      network.sendRequest(3, HttpRequest(uri = "http://localhost/later"))
      val laterResponse = expectRequest("/later")

      val terminated = server.terminate(1.minute)
      network.expectGOAWAY(3)._2 shouldBe ErrorCode.NO_ERROR
      network.sendRequest(5, HttpRequest(uri = "http://localhost/too-late"))
      network.expectRST_STREAM(5, ErrorCode.REFUSED_STREAM)

      laterResponse.success(HttpResponse(StatusCodes.Accepted))
      network.expectDecodedResponseHEADERSPairs(streamId = 3) should contain(":status" -> "202")
      terminated.isCompleted shouldBe false

      upgradeResponse.success(HttpResponse())
      network.expectDecodedResponseHEADERSPairs(streamId = 1) should contain(":status" -> "200")
      network.plainDataProbe.expectComplete()
      terminated.awaitResult(5.seconds)
      expectNoRequest()
    }

    "close an upgraded connection with a request in flight when the termination deadline is reached" in
    new UpgradedConnection {
      val terminated = server.terminate(200.millis)
      network.expectGOAWAY(1)._2 shouldBe ErrorCode.NO_ERROR
      network.plainDataProbe.expectComplete()
      terminated.awaitResult(5.seconds)
    }

    "close an upgraded connection when an HTTP/1.1 request was sent together with the upgrade request" in
    new UpgradedConnection(followedBy = "GET /follow-up HTTP/1.1\r\nHost: localhost\r\n\r\n") {
      upgradeResponse.success(HttpResponse())
      network.expectDecodedResponseHEADERSPairs(streamId = 1) should contain(":status" -> "200")

      val terminated = server.terminate(1.minute)
      network.expectGOAWAY(1)._2 shouldBe ErrorCode.NO_ERROR
      network.plainDataProbe.expectComplete()
      terminated.awaitResult(5.seconds)
    }

    // The response that upgrades the connection waits behind the responses to earlier pipelined requests.
    "upgrade a connection and terminate it when the termination starts before the response to the upgrade request" in {
      val firstEntity = TestPublisher.probe[ByteString]()
      val upgradeResponse = Promise[HttpResponse]()
      val lastRequestHandled = Promise[Unit]()
      val server = Http2().bindAndHandleAsync(
        request =>
          if (request.uri.path.toString == "/first")
            Future.successful(HttpResponse(entity =
              HttpEntity.Default(ContentTypes.`application/octet-stream`, 2, Source.fromPublisher(firstEntity))))
          else if (request.uri.path.toString == "/second") Future.successful(HttpResponse(entity = "second"))
          else if (request.uri.path.toString == "/last") {
            lastRequestHandled.success(())
            Future.successful(HttpResponse())
          } else upgradeResponse.future,
        "127.0.0.1",
        port = 0,
        HttpConnectionContext(),
        ServerSettings(system).withPipeliningLimit(4)).awaitResult(5.seconds)

      val outgoing = TestPublisher.probe[ByteString]()
      val network = new Http2FrameHpackSupport {
        override val frameProbeDelegate: Http2FrameProbe = Http2FrameProbe()
        override def sendBytes(bytes: ByteString): Unit = outgoing.sendNext(bytes)
      }
      try {
        Source.fromPublisher(outgoing)
          .via(Tcp(system).outgoingConnection(server.localAddress.getHostString, server.localAddress.getPort))
          .runWith(network.sink)

        try {
          network.sendBytes(ByteString("GET /first HTTP/1.1\r\nHost: localhost\r\n\r\n"))
          firstEntity.sendNext(ByteString("1"))
          readToEndOfHeader(network.frameProbeDelegate) should startWith("HTTP/1.1 200 OK")
          network.plainDataProbe.expectBytes(ByteString("1"))

          network.sendBytes(ByteString(Seq("GET /second HTTP/1.1", "Host: localhost", "", "GET /upgrade HTTP/1.1",
            "Host: localhost", "Connection: Upgrade, HTTP2-Settings", "Upgrade: h2c",
            s"HTTP2-Settings: ${encode(Nil)}", "", "GET /last HTTP/1.1", "Host: localhost", "", "").mkString("\r\n")))
          // the server has read the upgrade request by then, but cannot send its response yet
          lastRequestHandled.future.awaitResult(5.seconds)

          val terminated = server.terminate(1.minute)
          server.whenTerminationSignalIssued.awaitResult(5.seconds)
          network.plainDataProbe.expectNoBytes(200.millis)
          firstEntity.sendNext(ByteString("2")).sendComplete()
          network.plainDataProbe.expectBytes(ByteString("2"))
          readToEndOfHeader(network.frameProbeDelegate) should startWith("HTTP/1.1 200 OK")
          network.plainDataProbe.expectBytes(ByteString("second"))

          expectSwitchingProtocols(network)
          network.expectSETTINGS()
          // only then the client goes on, so that the order of the frames is known
          network.expectGOAWAY(1)._2 shouldBe ErrorCode.NO_ERROR
          network.sendBytes(Http2Protocol.ClientConnectionPreface ++ FrameRenderer.render(SettingsFrame(Nil)))
          network.expectSettingsAck()
          network.sendRequest(3, HttpRequest(uri = "http://localhost/too-late"))
          network.expectRST_STREAM(3, ErrorCode.REFUSED_STREAM)
          terminated.isCompleted shouldBe false

          upgradeResponse.success(HttpResponse())
          network.expectDecodedResponseHEADERSPairs(streamId = 1) should contain(":status" -> "200")
          network.plainDataProbe.expectComplete()
          terminated.awaitResult(5.seconds)
        } finally {
          outgoing.sendComplete()
          network.plainDataProbe.cancel()
        }
      } finally server.terminate(1.second).awaitResult(5.seconds)
    }

    /**
     * A connection whose upgrade request has reached the handler, which has not answered it yet.
     *
     * @param followedBy HTTP/1.1 requests in the same TCP segment, the handler answers them at once
     */
    abstract class UpgradedConnection(followedBy: String = "") {
      private val requests = TestProbe()
      val server: Http.ServerBinding = Http2().bindAndHandleAsync(
        request =>
          if (request.uri.path.toString == "/follow-up") Future.successful(HttpResponse())
          else {
            val response = Promise[HttpResponse]()
            requests.ref ! (request.uri.path.toString -> response)
            response.future
          },
        "127.0.0.1",
        port = 0,
        HttpConnectionContext()).awaitResult(5.seconds)

      private val outgoing = TestPublisher.probe[ByteString]()
      val network = new Http2FrameHpackSupport {
        override val frameProbeDelegate: Http2FrameProbe = Http2FrameProbe()
        override def sendBytes(bytes: ByteString): Unit = outgoing.sendNext(bytes)
      }
      Source.fromPublisher(outgoing)
        .via(Tcp(system).outgoingConnection(server.localAddress.getHostString, server.localAddress.getPort))
        .runWith(network.sink)

      network.sendBytes(ByteString(Seq("GET /upgrade HTTP/1.1", "Host: localhost",
        "Connection: Upgrade, HTTP2-Settings", "Upgrade: h2c", s"HTTP2-Settings: ${encode(Nil)}", "", followedBy)
        .mkString("\r\n")))
      expectSwitchingProtocols(network)
      network.sendBytes(Http2Protocol.ClientConnectionPreface ++ FrameRenderer.render(SettingsFrame(Nil)))
      network.expectSETTINGS()
      network.sendFrame(SettingsAckFrame(Nil))
      network.expectSettingsAck()
      val upgradeResponse: Promise[HttpResponse] = expectRequest("/upgrade")

      def expectRequest(path: String): Promise[HttpResponse] = {
        val (receivedPath, response) = requests.expectMsgType[(String, Promise[HttpResponse])]
        receivedPath shouldBe path
        response
      }

      def expectNoRequest(): Unit = requests.expectNoMessage(Duration.Zero)

      def terminateBinding(): Unit = server.terminate(1.second).awaitResult(5.seconds)
    }

    def testWith(settings: String, server: Http.ServerBinding = binding) = {
      val upgradeRequest =
        Seq("GET / HTTP/1.1", "Host: localhost", "Connection: Upgrade, HTTP2-Settings", "Upgrade: h2c",
          s"HTTP2-Settings: $settings", "", "").mkString("\r\n")
      val frameProbe = Http2FrameProbe()

      Source.single(ByteString(upgradeRequest)).concat(Source.maybe)
        .via(Tcp(system).outgoingConnection(server.localAddress.getHostName, server.localAddress.getPort))
        .runWith(frameProbe.sink)

      expectSwitchingProtocols(frameProbe)
      frameProbe.expectFrameFlagsStreamIdAndPayload(Http2Protocol.FrameType.SETTINGS)
      frameProbe.expectHeaderBlock(1, true)
    }

    @tailrec def readToEndOfHeader(frameProbe: Http2FrameProbe, currentlyRead: String = ""): String =
      if (currentlyRead.endsWith("\r\n\r\n")) currentlyRead
      else readToEndOfHeader(frameProbe, currentlyRead + frameProbe.plainDataProbe.expectBytes(1).utf8String)

    def expectSwitchingProtocols(frameProbe: Http2FrameProbe): Unit = {
      val headers = readToEndOfHeader(frameProbe)

      headers should include("HTTP/1.1 101 Switching Protocols")
      headers should include("Upgrade: h2c")
      headers should include("Connection: upgrade")
    }
  }

  // An upgrade request with an invalid value is declined before the connection is switched, see above. The HTTP/2 layer
  // checks its initial settings as well, because it applies them like the settings of a SETTINGS frame.
  "The HTTP/2 server layer of an upgraded connection" should {
    for ((name, setting) <- Seq(
        "SETTINGS_MAX_FRAME_SIZE = 100" -> Setting(SETTINGS_MAX_FRAME_SIZE, 100),
        "SETTINGS_ENABLE_PUSH = 2" -> Setting(SETTINGS_ENABLE_PUSH, 2))) {
      s"close the connection with PROTOCOL_ERROR for initial settings with $name" in {
        val frameProbe = Http2FrameProbe()
        // set up like `Http2Ext.handleUpgradeRequests` does: the upgrade request goes to the handler as stream 1
        Flow[HttpRequest]
          .prepend(Source.single(HttpRequest().addAttribute(Http2.streamId, 1)))
          .via(Http2Blueprint.handleWithStreamIdHeader(1)(_ =>
            Future.successful(HttpResponse(status = StatusCodes.ImATeapot)))(system.dispatcher))
          .join(Http2Blueprint.serverStack(ServerSettings(system), system.log,
            Seq(Setting(SETTINGS_MAX_CONCURRENT_STREAMS, 100), setting, Setting(SETTINGS_HEADER_TABLE_SIZE, 4096)),
            upgraded = true, NoOpTelemetry, Http().dateHeaderRendering))
          .join(Flow.fromSinkAndSource(frameProbe.sink, Source.maybe[ByteString]))
          .run()

        // the GOAWAY is the first frame: no SETTINGS frame and no response on stream 1 with the invalid value in use
        val (_, errorCode) = frameProbe.expectGOAWAY()
        errorCode shouldBe Http2Protocol.ErrorCode.PROTOCOL_ERROR
        frameProbe.plainDataProbe.expectComplete()
      }
    }
  }

  def encode(settings: Seq[(SettingIdentifier, Int)]): String = {
    val bytes = settings.flatMap {
      case (id, value) => Seq(
          0.toByte,
          id.id.toByte,
          (value >> 24).toByte,
          (value >> 16).toByte,
          (value >> 8).toByte,
          value.toByte)
    }
    // base64url, RFC 4648 section 5: `-` and `_` in place of `+` and `/`
    ByteString.fromArrayUnsafe(bytes.toArray).encodeBase64.utf8String.replace('+', '-').replace('/', '_')
  }
}
