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

import java.io.IOException
import java.net.{ Socket, SocketTimeoutException }
import javax.net.ssl.SSLSocket

import scala.concurrent.{ Await, ExecutionContext, Future, Promise }
import scala.concurrent.duration._
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.Done
import pekko.http.impl.engine.server.ServerTerminator
import pekko.http.impl.util.ExampleHttpContexts
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ HttpRequest, HttpResponse }
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.{ Attributes, OverflowStrategy }
import pekko.stream.QueueOfferResult.Enqueued
import pekko.stream.TLSProtocol._
import pekko.stream.scaladsl.Flow
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.stream.scaladsl.TLSPlacebo
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.Utils.{ assertAllStagesStopped, TE }
import pekko.testkit._
import pekko.util.ByteString

import org.scalatest.exceptions.TestFailedException
import org.scalatest.time.{ Milliseconds, Seconds, Span }

class ProtocolSwitchSpec extends PekkoSpec {
  override implicit val patience: PatienceConfig =
    PatienceConfig(timeout = Span(2, Seconds), interval = Span(50, Milliseconds))

  "The ProtocolSwitch" should {
    "switch to http2 when the connection preface arrives separately from the payload" in {
      val payload = ByteString("dfadfasdfa")
      val http1flowMaterialized = Promise[Done]()
      val http2flowMaterialized = Promise[Done]()
      val (in, out) = Source.queue(100, OverflowStrategy.fail)
        .viaMat(ProtocolSwitch.byPreface(
          Flow[SslTlsInbound]
            .collect { case SessionBytes(_, bytes) => SendBytes(bytes) }
            .mapMaterializedValue(_ => { http1flowMaterialized.success(Done); DummyTerminator }),
          Flow[SslTlsInbound]
            .collect { case SessionBytes(_, bytes) => SendBytes(bytes) }
            .mapMaterializedValue(_ => { http2flowMaterialized.success(Done); DummyTerminator })))(Keep.left)
        .toMat(Sink.queue())(Keep.both)
        .run()

      in.offer(SessionBytes(TLSPlacebo.dummySession, Http2Protocol.ClientConnectionPreface)).futureValue should be(
        Enqueued)
      in.offer(SessionBytes(TLSPlacebo.dummySession, payload)).futureValue should be(Enqueued)

      assertThrows[TestFailedException] {
        http1flowMaterialized.future.futureValue
      }
      http2flowMaterialized.future.futureValue should be(Done)
      out.pull().futureValue should be(Some(SendBytes(Http2Protocol.ClientConnectionPreface)))
      out.pull().futureValue should be(Some(SendBytes(payload)))
    }

    "switch to http2 when the connection preface arrives together with the payload" in {
      val payload = ByteString("dfadfasdfa")
      val http1flowMaterialized = Promise[Done]()
      val http2flowMaterialized = Promise[Done]()

      val (in, out) = Source.queue(100, OverflowStrategy.fail)
        .viaMat(ProtocolSwitch.byPreface(
          Flow[SslTlsInbound]
            .collect { case SessionBytes(_, bytes) => SendBytes(bytes) }
            .mapMaterializedValue(_ => { http1flowMaterialized.success(Done); DummyTerminator }),
          Flow[SslTlsInbound]
            .collect { case SessionBytes(_, bytes) => SendBytes(bytes) }
            .mapMaterializedValue(_ => { http2flowMaterialized.success(Done); DummyTerminator })))(Keep.left)
        .toMat(Sink.queue())(Keep.both)
        .run()

      in.offer(SessionBytes(TLSPlacebo.dummySession,
        Http2Protocol.ClientConnectionPreface ++ payload)).futureValue should be(Enqueued)

      assertThrows[TestFailedException] {
        http1flowMaterialized.future.futureValue
      }
      http2flowMaterialized.future.futureValue should be(Done)
      out.pull().futureValue should be(Some(SendBytes(Http2Protocol.ClientConnectionPreface ++ payload)))
    }

    "switch to http2 when the connection preface arrives in two parts" ignore {
      val payload = ByteString("dfadfasdfa")
      val http1flowMaterialized = Promise[Done]()
      val http2flowMaterialized = Promise[Done]()

      val (in, out) = Source.queue(100, OverflowStrategy.fail)
        .viaMat(ProtocolSwitch.byPreface(
          Flow[SslTlsInbound]
            .collect { case SessionBytes(_, bytes) => SendBytes(bytes) }
            .mapMaterializedValue(_ => { http1flowMaterialized.success(Done); DummyTerminator }),
          Flow[SslTlsInbound]
            .collect { case SessionBytes(_, bytes) => SendBytes(bytes) }
            .mapMaterializedValue(_ => { http2flowMaterialized.success(Done); DummyTerminator })))(Keep.left)
        .toMat(Sink.queue())(Keep.both)
        .run()

      in.offer(SessionBytes(TLSPlacebo.dummySession,
        Http2Protocol.ClientConnectionPreface.take(15))).futureValue should be(Enqueued)
      in.offer(SessionBytes(TLSPlacebo.dummySession,
        Http2Protocol.ClientConnectionPreface.drop(15))).futureValue should be(Enqueued)
      in.offer(SessionBytes(TLSPlacebo.dummySession, payload)).futureValue should be(Enqueued)

      assertThrows[TestFailedException] {
        http1flowMaterialized.future.futureValue
      }
      http2flowMaterialized.future.futureValue should be(Done)
      out.pull().futureValue should be(Some(SendBytes(Http2Protocol.ClientConnectionPreface)))
      out.pull().futureValue should be(Some(SendBytes(payload)))
    }

    "select http1 when receiving a short http1 request" in {
      val payload = ByteString("GET / HTTP/1.0\n\n")
      val http1flowMaterialized = Promise[Done]()
      val http2flowMaterialized = Promise[Done]()

      val (in, out) = Source.queue(100, OverflowStrategy.fail)
        .viaMat(ProtocolSwitch.byPreface(
          Flow[SslTlsInbound]
            .collect { case SessionBytes(_, bytes) => SendBytes(bytes) }
            .mapMaterializedValue(_ => { http1flowMaterialized.success(Done); DummyTerminator }),
          Flow[SslTlsInbound]
            .collect { case SessionBytes(_, bytes) => SendBytes(bytes) }
            .mapMaterializedValue(_ => { http2flowMaterialized.success(Done); DummyTerminator })))(Keep.left)
        .toMat(Sink.queue())(Keep.both)
        .run()

      in.offer(SessionBytes(TLSPlacebo.dummySession, payload)).futureValue should be(Enqueued)

      assertThrows[TestFailedException] {
        http2flowMaterialized.future.futureValue
      }
      http1flowMaterialized.future.futureValue should be(Done)
      out.pull().futureValue should be(Some(SendBytes(payload)))
    }

    "close a plain connection that has not sent anything when the server terminates" in
    new SilentConnectionSetup(tls = false) {
      closedByTermination(connect())
    }

    "close a TLS connection that has not started the handshake when the server terminates" in
    new SilentConnectionSetup(tls = true) {
      closedByTermination(connect())
    }

    "close a TLS connection that has only completed the handshake when the server terminates" in
    new SilentConnectionSetup(tls = true) {
      val socket = connectTls()
      socket.startHandshake()
      closedByTermination(socket)
    }

    "pass a termination on to the chosen server implementation" in {
      val terminated = Promise[FiniteDuration]()
      val result = Promise[Http.HttpTerminated]()
      val http2Terminator = new ServerTerminator {
        override def terminate(deadline: FiniteDuration)(implicit ex: ExecutionContext): Future[Http.HttpTerminated] = {
          terminated.success(deadline)
          result.future
        }
      }
      val echo = Flow[SslTlsInbound].collect { case SessionBytes(_, bytes) => SendBytes(bytes) }

      val ((in, terminator), out) = Source.queue[SslTlsInbound](100, OverflowStrategy.fail)
        .viaMat(ProtocolSwitch.byPreface(
          echo.mapMaterializedValue(_ => DummyTerminator), echo.mapMaterializedValue(_ => http2Terminator)))(Keep.both)
        .toMat(Sink.queue())(Keep.both)
        .run()

      in.offer(SessionBytes(TLSPlacebo.dummySession, Http2Protocol.ClientConnectionPreface))
      out.pull().futureValue should be(Some(SendBytes(Http2Protocol.ClientConnectionPreface)))

      val termination = terminator.terminate(1.minute)(system.dispatcher)
      terminated.future.futureValue should be(1.minute)
      termination.isCompleted should be(false)

      // the connection still works, as only the chosen implementation ends it
      in.offer(SessionBytes(TLSPlacebo.dummySession, ByteString("abc")))
      out.pull().futureValue should be(Some(SendBytes(ByteString("abc"))))

      result.success(Http.HttpConnectionTerminated)
      termination.futureValue should be(Http.HttpConnectionTerminated)
    }

    "let the server respond after the client has finished sending" in assertAllStagesStopped(new ConnectionSetup {
      receiveRequest()

      netIn.sendComplete()
      serverIn.expectComplete()

      netOut.request(2)
      serverOut.sendNext(response)
      netOut.expectNext(response)
      serverOut.sendNext(response)
      netOut.expectNext(response)
      serverOut.sendComplete()
      netOut.expectComplete()
    })

    "deliver the first bytes when the client has finished sending before the server reads them" in
    assertAllStagesStopped(new ConnectionSetup {
      netIn.sendNext(request)
      netIn.sendComplete()
      serverIn.ensureSubscription()
      // the response shows that the stage has handled the completion, which was sent before
      netOut.request(1)
      serverOut.sendNext(response)
      netOut.expectNext(response)

      serverIn.requestNext(request)
      serverIn.expectComplete()
      serverOut.sendComplete()
      netOut.expectComplete()
    })

    "let the server receive data after it has finished sending" in assertAllStagesStopped(new ConnectionSetup {
      receiveRequest()

      serverOut.sendComplete()
      netOut.expectSubscriptionAndComplete()

      netIn.sendNext(request)
      serverIn.requestNext(request)
      netIn.sendComplete()
      serverIn.expectComplete()
    })

    "let the server respond after it has cancelled reading" in assertAllStagesStopped(new ConnectionSetup {
      receiveRequest()

      serverIn.cancel()
      netIn.expectCancellation()

      netOut.request(1)
      serverOut.sendNext(response)
      netOut.expectNext(response)
      serverOut.sendComplete()
      netOut.expectComplete()
    })

    "let the server respond after it has cancelled reading before the first bytes" in
    assertAllStagesStopped(new ConnectionSetup {
      netIn.sendNext(request)

      serverIn.cancel()
      netIn.expectCancellation()

      netOut.request(1)
      serverOut.sendNext(response)
      netOut.expectNext(response)
      serverOut.sendComplete()
      netOut.expectComplete()
    })

    "let the server respond if the client finishes while the cancellation of reading is delayed" in
    assertAllStagesStopped(new ConnectionSetup(Attributes(Attributes.CancellationStrategy(
      Attributes.CancellationStrategy.AfterDelay(1.second, Attributes.CancellationStrategy.FailStage)))) {
      receiveRequest()

      serverIn.cancel()
      netIn.sendComplete()

      netOut.request(2)
      serverOut.sendNext(response)
      netOut.expectNext(response)
      netOut.expectNoMessage(100.millis)
      serverOut.sendNext(response)
      netOut.expectNext(response)
      serverOut.sendComplete()
      netOut.expectComplete()
    })

    "stop the server and the connection when receiving fails" in assertAllStagesStopped(new ConnectionSetup {
      receiveRequest()
      netOut.ensureSubscription()

      netIn.sendError(failure)
      serverIn.expectError(failure)
      netOut.expectError(failure)
      serverOut.expectCancellation()
    })

    "stop the server and the connection when receiving fails after the server has finished sending" in
    assertAllStagesStopped(new ConnectionSetup {
      receiveRequest()
      serverOut.sendComplete()
      netOut.expectSubscriptionAndComplete()

      netIn.sendError(failure)
      serverIn.expectError(failure)
    })

    "stop the server and the connection when the client cancels" in assertAllStagesStopped(new ConnectionSetup {
      receiveRequest()

      netOut.cancel()
      serverOut.expectCancellation()
      netIn.expectCancellation()
      serverIn.expectComplete()
    })

    "stop the server and the connection when the client cancels after it has finished sending" in
    assertAllStagesStopped(new ConnectionSetup {
      receiveRequest()
      netIn.sendComplete()
      serverIn.expectComplete()

      netOut.cancel()
      serverOut.expectCancellation()
    })

    "stop the connection when the server fails" in assertAllStagesStopped(new ConnectionSetup {
      receiveRequest()

      serverOut.sendError(failure)
      netOut.expectSubscriptionAndError(failure)
      netIn.expectCancellation()
      serverIn.expectError(failure)
    })

    "stop the connection when the server fails after the client has finished sending" in
    assertAllStagesStopped(new ConnectionSetup {
      receiveRequest()
      netIn.sendComplete()
      serverIn.expectComplete()

      serverOut.sendError(failure)
      netOut.expectSubscriptionAndError(failure)
    })

    "close the connection when the client has finished without sending anything" in
    assertAllStagesStopped(new ConnectionSetup {
      netIn.sendComplete()
      netOut.expectSubscriptionAndComplete()
    })
  }

  /** A server with HTTP/2 enabled and blocking clients on the socket level. */
  private class SilentConnectionSetup(tls: Boolean) {
    private val timeout = 5.seconds.dilated
    private val builder = Http().newServerAt("127.0.0.1", 0)
      .withSettings(ServerSettings(system).withEnableHttp2(true))
    private val binding = Await.result(
      (if (tls) builder.enableHttps(ExampleHttpContexts.exampleServerContext) else builder)
        .bindSync((_: HttpRequest) => HttpResponse()),
      timeout)

    def connect(): Socket = withTimeout(new Socket("127.0.0.1", binding.localAddress.getPort))

    def connectTls(): SSLSocket = {
      val socketFactory = ExampleHttpContexts.exampleClientSSLContext.getSocketFactory
      withTimeout(socketFactory.createSocket("127.0.0.1", binding.localAddress.getPort).asInstanceOf[SSLSocket])
    }

    private def withTimeout[T <: Socket](socket: T): T = {
      socket.setSoTimeout(timeout.toMillis.toInt)
      socket
    }

    def closedByTermination(socket: Socket): Unit =
      try {
        // connections are accepted in order, so the server has set up the silent one when this one has got a response
        val other = if (tls) connectTls() else connect()
        try {
          other.getOutputStream.write("GET / HTTP/1.1\r\nHost: example.com\r\n\r\n".getBytes("ASCII"))
          other.getInputStream.read() should be('H'.toInt)

          Await.result(binding.terminate(1.minute), timeout)
          Try(socket.getInputStream.read()) match {
            case Success(read)                       => read should be(-1)
            case Failure(ex: SocketTimeoutException) => fail("The connection is still open", ex)
            case Failure(_: IOException)             => // reset by the server
            case Failure(ex)                         => throw ex
          }
        } finally other.close()
      } finally socket.close()
  }

  /** A connection whose four ends - two of the network and two of the chosen server - are controlled by the test. */
  private class ConnectionSetup(attributes: Attributes = Attributes.none) {
    val request = SessionBytes(TLSPlacebo.dummySession, ByteString("GET / HTTP/1.1\r\n\r\n"))
    val response = SendBytes(ByteString("HTTP/1.1 200 OK\r\n\r\n"))
    val failure = TE("connection failed")

    val netIn = TestPublisher.probe[SslTlsInbound]()
    val netOut = TestSubscriber.probe[SslTlsOutbound]()
    val serverIn = TestSubscriber.probe[SslTlsInbound]()
    val serverOut = TestPublisher.probe[SslTlsOutbound]()

    private val http1 =
      Flow.fromSinkAndSource(Sink.fromSubscriber(serverIn), Source.fromPublisher(serverOut))
        .mapMaterializedValue(_ => DummyTerminator)
    private val http2 = Flow[SslTlsInbound].collect { case SessionBytes(_, bytes) => SendBytes(bytes) }
      .mapMaterializedValue(_ => DummyTerminator)

    Source.fromPublisher(netIn)
      .via(ProtocolSwitch.byPreface(http1, http2).addAttributes(attributes))
      .runWith(Sink.fromSubscriber(netOut))

    def receiveRequest(): Unit = {
      netIn.sendNext(request)
      serverIn.requestNext(request)
    }
  }

  object DummyTerminator extends ServerTerminator {
    override def terminate(deadline: FiniteDuration)(implicit ex: ExecutionContext): Future[Http.HttpTerminated] =
      ???
  }
}
