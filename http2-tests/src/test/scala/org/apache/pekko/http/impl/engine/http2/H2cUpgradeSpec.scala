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

import java.util.concurrent.Executors

import scala.annotation.tailrec
import scala.concurrent.duration._
import scala.concurrent.{ ExecutionContext, Future, Promise }

import org.apache.pekko
import pekko.http.impl.engine.http2.FrameEvent.{ Setting, SettingsAckFrame, SettingsFrame }
import pekko.http.impl.engine.http2.Http2Protocol.SettingIdentifier
import pekko.http.impl.engine.http2.Http2Protocol.SettingIdentifier._
import pekko.http.impl.engine.http2.framing.FrameRenderer
import pekko.http.impl.util._
import pekko.http.scaladsl.{ Http, HttpConnectionContext }
import pekko.http.scaladsl.model.{ HttpMethods, HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.model.http2.Http2SettingsHeader
import pekko.stream.scaladsl.{ Source, Tcp }
import pekko.stream.testkit.TestPublisher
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

    for ((name, connectionFields) <- Seq(
        "a combined field" -> Seq("Connection: Upgrade, HTTP2-Settings"),
        "separate fields" -> Seq("Connection: Upgrade", "Connection: HTTP2-Settings"))) {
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

    "evaluate the injected h2c request on the binding request executor" in {
      val threadName = "h2c-binding-request-executor"
      val threads = Executors.newSingleThreadExecutor((task: Runnable) => new Thread(task, threadName))
      val invokedOn = Promise[String]()
      try {
        val selected = Http().newServerAt("127.0.0.1", 0, ExecutionContext.fromExecutor(threads))
          .adaptSettings(_.withEnableHttp2(true))
          .bind { _ =>
            invokedOn.success(Thread.currentThread().getName)
            Future.successful(HttpResponse(status = StatusCodes.ImATeapot))
          }.awaitResult(5.seconds)
        try {
          testWith(encode(Seq(SETTINGS_ENABLE_PUSH -> 0)), selected)
          invokedOn.future.awaitResult(5.seconds) shouldBe threadName
        } finally selected.terminate(1.second).awaitResult(5.seconds)
      } finally threads.shutdownNow()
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

    def testWith(settings: String, serverBinding: Http.ServerBinding = binding): Unit = {
      val upgradeRequest = Seq(
        "GET / HTTP/1.1",
        "Host: localhost",
        "Upgrade: h2c",
        "Connection: Upgrade, HTTP2-Settings",
        s"HTTP2-Settings: $settings",
        "",
        "").mkString("\r\n")
      val frameProbe = Http2FrameProbe()

      Source.single(ByteString(upgradeRequest)).concat(Source.maybe)
        .via(Tcp(system).outgoingConnection(serverBinding.localAddress.getHostName, serverBinding.localAddress.getPort))
        .runWith(frameProbe.sink)

      try {
        expectSwitchingProtocols(frameProbe)
        frameProbe.expectFrameFlagsStreamIdAndPayload(Http2Protocol.FrameType.SETTINGS)
        frameProbe.expectHeaderBlock(1, true)
      } finally frameProbe.plainDataProbe.cancel()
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
    ByteString.fromArrayUnsafe(bytes.toArray).encodeBase64.utf8String
  }
}
