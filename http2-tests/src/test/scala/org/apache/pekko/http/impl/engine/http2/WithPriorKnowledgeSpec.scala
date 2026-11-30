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
import java.util.concurrent.{ Executors, RejectedExecutionException }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }

import scala.concurrent.{ ExecutionContext, Future }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ HttpProtocols, HttpRequest, HttpResponse, StatusCodes }
import pekko.stream.{ OverflowStrategy, QueueOfferResult }
import pekko.stream.scaladsl.{ Keep, Source, Tcp }
import pekko.stream.scaladsl.Sink
import pekko.testkit.EventFilter
import pekko.util.ByteString

class WithPriorKnowledgeSpec extends PekkoSpecWithMaterializer("""
    pekko.http.server.http2.log-frames = on
  """) {

  "An HTTP server with PriorKnowledge" should {
    val binding = Http().newServerAt("127.0.0.1", 0).bind(_ =>
      Future.successful(HttpResponse(status = StatusCodes.ImATeapot))).futureValue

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

    "use the binding request executor for HTTP/1.1 fallback and native HTTP/2" in {
      val threadName = "dual-protocol-request-executor"
      val threads = Executors.newSingleThreadExecutor((task: Runnable) => new Thread(task, threadName))
      try {
        val http = Http()
        val selected = http.newServerAt("127.0.0.1", 0, ExecutionContext.fromExecutor(threads))
          .adaptSettings(_.withEnableHttp2(true))
          .bind(request =>
            Future.successful(HttpResponse(entity = s"${request.uri.path}/${Thread.currentThread().getName}")))
          .futureValue
        try {
          val host = selected.localAddress.getHostString
          val port = selected.localAddress.getPort

          val http1 = http.singleRequest(HttpRequest(uri = s"http://$host:$port/http1")).futureValue
          http1.protocol shouldBe HttpProtocols.`HTTP/1.1`
          http1.status shouldBe StatusCodes.OK
          http1.entity.toStrict(3.seconds).futureValue.data.utf8String shouldBe s"/http1/$threadName"

          val connection = http.connectionTo(host).toPort(port).http2WithPriorKnowledge()
          val http2 = Source.single(HttpRequest(uri = "/http2")).via(connection).runWith(Sink.head).futureValue
          http2.protocol shouldBe HttpProtocols.`HTTP/2.0`
          http2.status shouldBe StatusCodes.OK
          http2.entity.toStrict(3.seconds).futureValue.data.utf8String shouldBe s"/http2/$threadName"
        } finally selected.terminate(3.seconds).futureValue
      } finally threads.shutdownNow()
    }

    for (nativeHttp2 <- List(false, true)) {
      val protocol = if (nativeHttp2) HttpProtocols.`HTTP/2.0` else HttpProtocols.`HTTP/1.1`
      s"return one error and keep the same $protocol connection usable when the request executor rejects a task" in {
        val threadName = "bounded-binding-request-executor"
        val threads = Executors.newSingleThreadExecutor((task: Runnable) => new Thread(task, threadName))
        val rejectFirst = new AtomicBoolean(true)
        val submissions = new AtomicInteger()
        val invocations = new AtomicInteger()
        val requestExecutor = ExecutionContext.fromExecutor { (task: Runnable) =>
          submissions.incrementAndGet()
          if (rejectFirst.getAndSet(false)) throw new RejectedExecutionException("test executor rejected one task")
          threads.execute(task)
        }
        try {
          val http = Http()
          val selected = http.newServerAt("127.0.0.1", 0, requestExecutor)
            .adaptSettings(_.withEnableHttp2(nativeHttp2))
            .bind { _ =>
              invocations.incrementAndGet()
              Future.successful(HttpResponse(entity = Thread.currentThread().getName))
            }.futureValue
          try {
            val outgoing = http.connectionTo(selected.localAddress.getHostString).toPort(selected.localAddress.getPort)
            val connection = if (nativeHttp2) outgoing.http2WithPriorKnowledge() else outgoing.http()
            val (requests, responses) = Source.queue[HttpRequest](1, OverflowStrategy.fail).via(connection)
              .toMat(Sink.queue[HttpResponse]())(Keep.both).run()
            try {
              EventFilter[RejectedExecutionException](occurrences = 1).intercept {
                requests.offer(HttpRequest(uri = "/first")).futureValue shouldBe QueueOfferResult.Enqueued
                val first = responses.pull().futureValue.get
                first.protocol shouldBe protocol
                first.status shouldBe StatusCodes.InternalServerError
                first.entity.toStrict(3.seconds).futureValue
              }
              requests.offer(HttpRequest(uri = "/second")).futureValue shouldBe QueueOfferResult.Enqueued
              val second = responses.pull().futureValue.get
              second.protocol shouldBe protocol
              second.status shouldBe StatusCodes.OK
              second.entity.toStrict(3.seconds).futureValue.data.utf8String shouldBe threadName
              invocations.get() shouldBe 1
              submissions.get() shouldBe 2 // one submission per request; protocol work is not submitted here
            } finally {
              requests.complete()
              responses.cancel()
            }
          } finally selected.terminate(3.seconds).futureValue
        } finally threads.shutdownNow()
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
