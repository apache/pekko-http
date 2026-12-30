/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.scaladsl

import java.io.ByteArrayOutputStream
import java.net.{ Socket, SocketException }
import java.util.concurrent.{ ArrayBlockingQueue, ConcurrentLinkedQueue, LinkedBlockingQueue, TimeUnit }
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import javax.net.ssl.SSLException
import org.apache.pekko
import pekko.Done
import pekko.actor.ActorSystem
import pekko.http.impl.engine.server.{
  GracefulTerminatorStage,
  Http2UpgradeResponseHeader,
  NoMoreResponses,
  ServerTerminationDeadlineReached,
  ServerTerminator
}
import pekko.http.impl.util._
import pekko.http.scaladsl.model.HttpEntity._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.{ `Content-Encoding`, Connection, HttpEncodings }
import pekko.http.scaladsl.model.ws.{ Message, TextMessage }
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.http.scaladsl.settings.{ ConnectionPoolSettings, ServerSettings }
import pekko.stream.scaladsl._
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.TestSubscriber.{ OnComplete, OnError, OnNext }
import pekko.stream.testkit.scaladsl.{ StreamTestKit, TestSink, TestSource }
import pekko.stream.{ Server => _, _ }
import pekko.testkit._
import pekko.util.ByteString
import org.scalactic.Tolerance
import org.scalatest.BeforeAndAfterEach
import org.scalatest.concurrent.Eventually

import scala.annotation.tailrec
import scala.concurrent.duration._
import scala.concurrent.{ Await, ExecutionContext, Future, Promise }
import scala.util.{ Failure, Success, Try }
import scala.util.control.NoStackTrace

class GracefulTerminationSpec
    extends PekkoSpecWithMaterializer("""
    windows-connection-abort-workaround-enabled = auto
    pekko.http.server.request-timeout = infinite
    pekko.http.server.log-unencrypted-network-bytes = 200
    pekko.http.client.log-unencrypted-network-bytes = 200
                                                   """)
    with Tolerance with Eventually with BeforeAndAfterEach {
  implicit lazy val dispatcher: ExecutionContext = system.dispatcher

  implicit override val patience: PatienceConfig = PatienceConfig(5.seconds.dilated(system), 200.millis)

  "Unbinding" should {
    "not allow new connections" in new TestSetup {
      Await.result(serverBinding.unbind(), 1.second) should ===(Done)

      // immediately trying a new connection should cause `Connection refused` since we unbind immediately:
      val r = makeRequest(ensureNewConnection = true)
      val ex = intercept[StreamTcpException] {
        Await.result(r, 2.seconds)
      }
      ex.getMessage should include("Connection refused")
      serverBinding.terminate(hardDeadline = 2.seconds)
    }
  }

  "Graceful termination of a server with a connection source" should {

    for (secure <- Seq(false, true)) {
      val scheme = if (secure) "HTTPS" else "HTTP"

      s"close idle connections at once and others after the pending response ($scheme)" in
      new ConnectionSourceSetup(secure) {
        val idle = openConnection()
        idle.exchange()
        val busy = openConnection()
        busy.sendRequest()

        // the message is logged when a connection starts to terminate
        val termination =
          EventFilter.debug(start = "[terminator] Initializing termination", occurrences = 2).intercept {
            binding.terminate(1.minute)
          }
        binding.whenTerminationSignalIssued.isCompleted shouldBe true
        idle.expectTerminated()
        termination.isCompleted shouldBe false

        busy.serverOut.sendNext(HttpResponse(entity = "late"))
        busy.clientIn.requestNext().header[Connection] shouldBe Some(Connection("close"))
        termination.futureValue shouldBe Http.HttpServerTerminated
        binding.whenTerminated.futureValue shouldBe Http.HttpServerTerminated
      }
    }

    "close a connection with a pending request at the deadline" in new ConnectionSourceSetup {
      val busy = openConnection()
      busy.sendRequest()

      val termination = binding.terminate(500.millis.dilated)
      busy.expectTerminated()
      termination.futureValue shouldBe Http.HttpServerTerminated
    }

    "terminate a connection that is materialized after the termination started" in new ConnectionSourceSetup {
      val (client1, connection1) = acceptConnection()
      val (client2, connection2) = acceptConnection()

      binding.terminate(1.second.dilated).futureValue shouldBe Http.HttpServerTerminated
      new OpenConnection(client1, connection1).expectTerminated()

      val deadline = binding.whenTerminationSignalIssued.futureValue
      eventually(deadline.isOverdue() shouldBe true)
      new OpenConnection(client2, connection2).expectTerminated()
    }

    "not wait for connections that could not be materialized" in new ConnectionSourceSetup {
      val open = openConnection()
      intercept[IllegalStateException](open.connection.handleWithSyncHandler(_ => HttpResponse()))
      open.exchange()

      val failingHandler = Flow[HttpRequest].map(_ => HttpResponse())
        .mapMaterializedValue[Any](_ => throw new RuntimeException("no handler") with NoStackTrace)
      // the handler fails before the connection is materialized, or after it
      intercept[RuntimeException](acceptConnection()._2.handleWith(failingHandler)).getMessage shouldBe "no handler"
      intercept[RuntimeException](
        failingHandler.join(acceptConnection()._2.flow).run()).getMessage shouldBe "no handler"

      val termination = binding.terminate(1.minute)
      open.expectTerminated()
      termination.futureValue shouldBe Http.HttpServerTerminated
    }

    "only affect the connections of the same binding" in new ConnectionSourceSetup {
      val first = openConnection()
      first.exchange()
      val otherServer = new ConnectionSourceSetup(sharedSource = Some(source))
      val second = otherServer.openConnection()
      second.exchange()

      binding.terminate(1.minute).futureValue shouldBe Http.HttpServerTerminated
      first.expectTerminated()
      second.exchange()
      otherServer.openConnection().exchange()

      otherServer.binding.terminate(1.minute).futureValue shouldBe Http.HttpServerTerminated
      second.expectTerminated()
    }
  }

  "Graceful termination" should {

    "stop accepting new connections" in new TestSetup {
      val r1 = makeRequest()
      reply(_ => HttpResponse(entity = "reply"))

      r1.futureValue.entity should ===(HttpResponse(entity = "reply").entity)

      serverBinding.terminate(hardDeadline = 2.seconds)
      Thread.sleep(200)

      // immediately trying a new connection should cause `Connection refused` since we unbind immediately:
      val r3 = makeRequest(ensureNewConnection = true)
      val ex = intercept[StreamTcpException] {
        Await.result(r3, 2.seconds)
      }
      ex.getMessage should include("Connection refused")
    }

    "fail chunked response streams" in {
      // client system created on the outside, so we simulate that client is not shut down at the same time as server
      val clientSystem = ActorSystem("client")
      try {
        StreamTestKit.assertAllStagesStopped {
          new TestSetup {
            val r1 =
              Http()(clientSystem).singleRequest(nextRequest(), connectionContext = clientConnectionContext,
                settings = basePoolSettings)

            // reply with an infinite entity stream
            val chunks = Source
              .fromIterator(() => Iterator.from(1).map(v => ChunkStreamPart(s"reply$v,")))
              .throttle(1, 100.millis)
            reply(_ => HttpResponse(entity = HttpEntity.Chunked(ContentTypes.`text/plain(UTF-8)`, chunks)))

            // start reading the response
            val responseEntity = r1.futureValue.entity.dataBytes
              .via(Framing.delimiter(ByteString(","), 20))
              .runWith(TestSink[ByteString]())(SystemMaterializer(clientSystem).materializer)
            responseEntity.requestNext().utf8String should ===("reply1")

            val termination = serverBinding.terminate(hardDeadline = 1.second)
            // Right now graceful terminate will immediately kill the connection
            // even if a streamed response is still ongoing
            // FIXME: https://github.com/akka/akka-http/issues/3209
            eventually {
              responseEntity.expectEvent() shouldBe a[OnError]
            }
            termination.futureValue shouldBe Http.HttpServerTerminated
          }
        }
      } finally TestKit.shutdownActorSystem(clientSystem)
    }

    "fail close delimited response streams" ignore new TestSetup {
      val clientSystem = ActorSystem("client")
      val r1 =
        Http()(clientSystem).singleRequest(nextRequest(), connectionContext = clientConnectionContext,
          settings = basePoolSettings)

      // reply with an infinite entity stream
      val chunks = Source
        .fromIterator(() => Iterator.from(1).map(v => ByteString(s"reply$v,")))
        .throttle(1, 300.millis)
      reply(_ => HttpResponse(entity = HttpEntity.CloseDelimited(ContentTypes.`text/plain(UTF-8)`, chunks)))

      // start reading the response
      val response = r1.futureValue.entity.dataBytes
        .via(Framing.delimiter(ByteString(","), 20))
        .runWith(TestSink[ByteString]())
      response.requestNext().utf8String should ===("reply1")

      try {
        val termination = serverBinding.terminate(hardDeadline = 50.millis)
        response.request(20)
        // local testing shows the stream fails long after the 50 ms deadline
        response.expectNext().utf8String should ===("reply2")
        eventually {
          response.expectEvent() shouldBe a[OnError]
        }
        termination.futureValue shouldBe Http.HttpServerTerminated
      } finally {
        TestKit.shutdownActorSystem(clientSystem)
      }
    }

    "provide whenTerminated future that completes once server has completed termination (no connections)" in
    new TestSetup {
      val time: FiniteDuration = 2.seconds
      val deadline: Deadline = time.fromNow

      serverBinding.terminate(hardDeadline = time)
      serverBinding.whenTerminationSignalIssued.futureValue.time.toMillis shouldEqual (deadline.time.toMillis +- 500)

      // termination should kill all connections within the deadline and complete its whenTerminated by then as well
      // (we give it a second wiggle room)
      Await.result(serverBinding.whenTerminated, 3.seconds)
    }

    "provide whenTerminated future that completes once server has completed termination (existing connection, no user reply)" in
    new TestSetup {
      val r1 = makeRequest() // establish connection

      val time: FiniteDuration = 1.second

      ensureServerDeliveredRequest(r1)
      val terminateFuture = serverBinding.terminate(hardDeadline = time)

      Try(r1.futureValue) match {
        // either, the connection manages to get a 503 error code out
        case Success(r) => r.status should ===(StatusCodes.ServiceUnavailable)
        // or, the connection was already torn down in which case we might get an error based on a retry
        case Failure(ex) => ex.getMessage.contains("Connection refused") shouldBe true
      }

      Await.result(terminateFuture, 2.seconds)
      Await.result(serverBinding.whenTerminated, 2.seconds)
    }

    "provide whenTerminated future that completes once server has completed termination (existing connection, user reply)" in
    new TestSetup {
      val r1 = makeRequest() // establish connection
      val time: FiniteDuration = 3.seconds

      ensureServerDeliveredRequest(r1) // we want the request to be in the server user's hands before we cause termination
      serverBinding.terminate(hardDeadline = time)
      // avoid race condition between termination and sending out response
      // FIXME: https://github.com/akka/akka-http/issues/4060
      Thread.sleep(500)
      reply(_ => HttpResponse(StatusCodes.OK))

      r1.futureValue.status should ===(StatusCodes.OK)

      Await.result(serverBinding.whenTerminated, 3.seconds)
    }
    "provide whenTerminated future that completes once server has completed termination (existing connection, user reply, terminate, no reply)" in
    new TestSetup {
      val r1 = makeRequest() // establish connection
      val time: FiniteDuration = 3.seconds

      ensureServerDeliveredRequest(r1) // we want the request to be in the server user's hands before we cause termination
      serverBinding.terminate(hardDeadline = time)
      // avoid race condition between termination and sending out response
      // FIXME: https://github.com/akka/akka-http/issues/4060
      Thread.sleep(500)
      reply(_ => HttpResponse(StatusCodes.OK))
      r1.futureValue.status should ===(StatusCodes.OK)

      val r2 = makeRequest() // on the same connection
      // connections should be terminated, and no new requests should be accepted
      ensureConnectionIsClosed(r2)

      Await.result(serverBinding.whenTerminated, 3.seconds)
    }

    "in-flight request responses should include additional Connection: close header and connection should be closed" in
    new TestSetup {
      override val basePoolSettings: ConnectionPoolSettings =
        super.basePoolSettings
          .withTransport(new ClientTransport {
            override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
                implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] = {
              ClientTransport.TCP.connectTo(serverBinding.localAddress.getHostName, serverBinding.localAddress.getPort,
                settings)
                .mapMaterializedValue { conn =>
                  val result = Promise[Http.OutgoingConnection]()
                  conn.onComplete {
                    case Success(s)  => result.trySuccess(s)
                    case Failure(ex) =>
                      log.debug("Delaying failure {}", ex.getMessage)
                      system.scheduler.scheduleOnce(100.millis)(result.tryFailure(ex))
                  }
                  result.future
                }
            }
          })
          .withMaxRetries(0) // disable retries for this test since they will be extra slow because we delay failures each by 100ms

      val r1 = makeRequest() // establish connection
      val time: FiniteDuration = 3.seconds

      ensureServerDeliveredRequest(r1) // we want the request to be in the server user's hands before we cause termination
      serverBinding.terminate(hardDeadline = time)
      Thread.sleep(time.toMillis / 2)
      reply(_ =>
        HttpResponse(StatusCodes.OK, List(Connection("keep-alive"), `Content-Encoding`(List(HttpEncodings.gzip)))))

      val response = r1.futureValue
      response.header[Connection] shouldBe Some(Connection("close"))
      response.header[`Content-Encoding`] shouldBe Some(`Content-Encoding`(List(HttpEncodings.gzip)))
      response.status should ===(StatusCodes.OK)

      val r2 = makeRequest()
      ensureConnectionIsClosed(r2)

      Await.result(serverBinding.whenTerminated, 3.seconds)
    }

    "deliver the pending response when the network side only pulls after termination started" in {
      StreamTestKit.assertAllStagesStopped {
        val userFlow = Flow.fromSinkAndSourceMat(TestSink[HttpRequest](), TestSource[HttpResponse]())(Keep.both)
          .joinMat(GracefulTerminatorStage(system, ServerSettings(system)))(Keep.both)
        val ((netIn, ((userIn, userOut), terminator)), netOut) =
          TestSource[HttpRequest]()
            .viaMat(userFlow)(Keep.both)
            .toMat(TestSink[HttpResponse]())(Keep.both)
            .run()

        netOut.request(1)
        userIn.request(2)
        netIn.sendNext(HttpRequest())
        userIn.expectNext()
        userOut.sendNext(HttpResponse(StatusCodes.Accepted))
        netOut.expectNext().status should ===(StatusCodes.Accepted)

        // the next request is in the user's hands while the network side has no outstanding demand
        netIn.sendNext(HttpRequest())
        userIn.expectNext()

        // the parasitic context signals the stage before the demand below is sent
        val termination = terminator.terminate(10.seconds)(ExecutionContext.parasitic)
        netOut.request(1)

        userOut.sendNext(HttpResponse(StatusCodes.OK))
        val response = netOut.expectNext()
        response.status should ===(StatusCodes.OK)
        response.header[Connection] shouldBe Some(Connection("close"))
        netOut.expectError() shouldBe a[NoMoreResponses]
        netIn.sendComplete()
        termination.futureValue shouldBe Http.HttpConnectionTerminated
      }
    }

    "meet the deadline when the network side has no demand for the pending response" in {
      StreamTestKit.assertAllStagesStopped {
        val userFlow = Flow.fromSinkAndSourceMat(TestSink[HttpRequest](), TestSource[HttpResponse]())(Keep.both)
          .joinMat(GracefulTerminatorStage(system, ServerSettings(system)))(Keep.both)
        val ((netIn, ((userIn, _), terminator)), netOut) =
          TestSource[HttpRequest]()
            .viaMat(userFlow)(Keep.both)
            .toMat(TestSink[HttpResponse]())(Keep.both)
            .run()

        netOut.ensureSubscription()
        userIn.request(1)
        netIn.sendNext(HttpRequest())
        userIn.expectNext()

        val termination = terminator.terminate(100.millis)(ExecutionContext.parasitic)
        netOut.expectError() shouldBe a[ServerTerminationDeadlineReached]
        termination.futureValue shouldBe Http.HttpConnectionTerminated
      }
    }

    "keep the pending response when a request arrives during termination without demand from the network side" in {
      StreamTestKit.assertAllStagesStopped {
        val userFlow = Flow.fromSinkAndSourceMat(TestSink[HttpRequest](), TestSource[HttpResponse]())(Keep.both)
          .joinMat(GracefulTerminatorStage(system, ServerSettings(system)))(Keep.both)
        val ((netIn, ((userIn, userOut), terminator)), netOut) =
          TestSource[HttpRequest]()
            .viaMat(userFlow)(Keep.both)
            .toMat(TestSink[HttpResponse]())(Keep.both)
            .run()

        netOut.ensureSubscription()
        userIn.request(2)
        netIn.sendNext(HttpRequest())
        userIn.expectNext()

        // the parasitic context signals the stage before the request below is sent
        val termination = terminator.terminate(10.seconds)(ExecutionContext.parasitic)
        netIn.sendNext(HttpRequest(uri = "/late"))
        // the completion reaches the user side after the late request was handled
        netIn.sendComplete()
        userIn.expectComplete()

        netOut.request(1)
        userOut.sendNext(HttpResponse(StatusCodes.Accepted))
        val response = netOut.expectNext()
        response.status should ===(StatusCodes.Accepted)
        response.header[Connection] shouldBe Some(Connection("close"))
        netOut.cancel()
        termination.futureValue shouldBe Http.HttpConnectionTerminated
      }
    }

    "meet the deadline when a request is pending behind an unfinished streamed response" in {
      val pendingRequestReceived = Promise[Done]()
      val binding = Http().newServerAt("localhost", 0).bind { request =>
        request.uri.path.toString match {
          case "/streamed" =>
            val data = Source.single(ByteString("first")).concat(Source.maybe[ByteString])
            Future.successful(HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, data)))
          case "/answered" => Future.successful(HttpResponse())
          case _           =>
            pendingRequestReceived.trySuccess(Done)
            Future.never
        }
      }.futureValue

      val requests = List("/streamed", "/answered", "/pending")
        .map(path => s"GET $path HTTP/1.1\r\nHost: localhost\r\n\r\n").mkString
      val clientDone = Source.single(ByteString(requests)).concat(Source.maybe[ByteString])
        .via(Tcp(system).outgoingConnection(binding.localAddress))
        .runWith(Sink.ignore)

      // the response to `/answered` waits for the streamed one, so there is no demand for the response to `/pending`
      pendingRequestReceived.future.futureValue

      Await.result(binding.terminate(500.millis), 5.seconds.dilated) shouldBe Http.HttpServerTerminated
      Await.ready(clientDone, 5.seconds.dilated)
    }

    "allow configuring the automatic termination response (in config)" in {
      new TestSetup {

        override def serverSettings: ServerSettings =
          ServerSettings(
            """pekko.http.server {
                 termination-deadline-exceeded-response.status = 418 # I'm a teapot
               }""")

        val r1 = makeRequest() // establish connection
        val time: FiniteDuration = 1.seconds

        ensureServerDeliveredRequest(r1) // we want the request to be in the server user's hands before we cause termination
        serverBinding.terminate(hardDeadline = time)

        pekko.pattern.after(2.second, system.scheduler) {
          Future.successful(reply(_ => HttpResponse(StatusCodes.OK)))
        }

        Try(r1.futureValue) match {
          // either, the connection manages to send out the configured status
          case Success(r) => r.status should ===(StatusCodes.ImATeapot) // the injected 503 response

          // or, the connection was already torn down in which case we might get an error based on a retry
          case Failure(ex) => ex.getMessage.contains("Connection refused") shouldBe true
        }

        Await.result(serverBinding.whenTerminated, 3.seconds)
      }
    }

    "allow configuring the automatic termination response (in code)" in {
      new TestSetup(Some(HttpResponse(status = StatusCodes.EnhanceYourCalm, entity = "Chill out, man!"))) {
        val r1 = makeRequest() // establish connection
        val time: FiniteDuration = 1.seconds

        ensureServerDeliveredRequest(r1) // we want the request to be in the server user's hands before we cause termination
        serverBinding.terminate(hardDeadline = time)

        pekko.pattern.after(2.second, system.scheduler) {
          Future.successful(reply(_ => HttpResponse(StatusCodes.OK)))
        }

        // the user handler will not receive this request and we will emit the termination response
        Try(r1.futureValue) match {
          // either, the connection manages to send out the configured response
          case Success(r) =>
            r.status should ===(StatusCodes.EnhanceYourCalm) // the injected 503 response
            r.entity.toStrict(1.second).futureValue.data.utf8String should ===("Chill out, man!")

          // or, the connection was already torn down in which case we might get an error based on a retry
          case Failure(ex) => ex.getMessage.contains("Connection refused") shouldBe true
        }

        Await.result(serverBinding.whenTerminated, 3.seconds)
      }
    }

    "complete the termination when the network side has sent the last response" in {
      new PendingResponseSetup {
        val termination = terminate(1.minute)
        userOut.sendNext(HttpResponse(entity = "ok"))

        netOut.expectNext().header[Connection] shouldBe Some(Connection("close"))
        expectNoMoreResponses().timeLeft should be > 30.seconds
        netIn.expectNoMessage(100.millis)
        termination.isCompleted shouldBe false

        netIn.sendComplete()
        Await.result(termination, 3.seconds.dilated) shouldBe Http.HttpConnectionTerminated
      }
    }

    "not touch the entity of a streamed response that is sent during termination" in {
      new PendingResponseSetup {
        val termination = terminate(1.minute)
        val (entityIn, entityOut) = startStreamedResponse()
        expectNoMoreResponses()
        entityIn.sendNext(ByteString("a"))
        entityOut.requestNext() shouldBe ByteString("a")
        entityIn.sendComplete()
        entityOut.expectComplete()

        netIn.sendComplete()
        Await.result(termination, 3.seconds.dilated) shouldBe Http.HttpConnectionTerminated
      }
    }

    "complete the termination at the deadline when the last response is still being sent" in {
      new PendingResponseSetup {
        val deadline = 1.second.dilated.fromNow
        val termination = terminate(deadline.timeLeft)
        userOut.sendNext(HttpResponse(entity = "ok"))
        netOut.expectNext()
        expectNoMoreResponses().timeLeft should be <= 1.second.dilated

        netIn.expectCancellation()
        Await.result(termination, 3.seconds.dilated) shouldBe Http.HttpConnectionTerminated
        deadline.isOverdue() shouldBe true
      }
    }

    "complete the termination when the connection fails while the last response is being sent" in {
      new PendingResponseSetup {
        val termination = terminate(1.minute)
        userOut.sendNext(HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.maybe)))
        netOut.expectNext()
        expectNoMoreResponses()
        netIn.sendError(new RuntimeException("connection failed") with NoStackTrace)
        Await.result(termination, 3.seconds.dilated) shouldBe Http.HttpConnectionTerminated
      }
    }

    Seq(false, true).foreach { clientClosesFirst =>
      val condition = if (clientClosesFirst) " after the client has closed its side" else ""
      s"close a connection with an endless response that starts during termination$condition" in {
        val requestReceived = Promise[Done]()
        val reply = Promise[HttpResponse]()
        val binding = Http().newServerAt("localhost", 0)
          .withSettings(ServerSettings(system).withEnableHttp2(false))
          .bind { _ =>
            requestReceived.trySuccess(Done)
            reply.future
          }.futureValue

        val clientClose = Promise[Option[ByteString]]()
        val responseStarted = Promise[Done]()
        val (_, connectionClosed) = Source.single(ByteString("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n"))
          .concat(Source.futureSource(clientClose.future.map(_ => Source.empty[ByteString])))
          .via(Tcp(system).outgoingConnection(binding.localAddress, halfClose = true))
          .toMat(Sink.foreach(_ => responseStarted.trySuccess(Done)))(Keep.both)
          .run()
        requestReceived.future.futureValue

        val termination = terminateAndAwaitConnection(binding, 1500.millis.dilated)
        reply.success(HttpResponse(entity =
          HttpEntity(ContentTypes.`application/octet-stream`, Source.tick(Duration.Zero, 50.millis, ByteString("a")))))
        responseStarted.future.futureValue
        if (clientClosesFirst) clientClose.success(None)

        Await.result(termination, 5.seconds.dilated) shouldBe Http.HttpServerTerminated
        Await.ready(connectionClosed, 3.seconds.dilated)
      }
    }

    "preserve a pending response when the request stream completes during termination" in {
      StreamTestKit.assertAllStagesStopped {
        val userSide = Flow.fromSinkAndSourceMat(TestSink[HttpRequest](), TestSource[HttpResponse]())(Keep.both)
        val ((requests, (terminator, (userRequests, userResponses))), responses) =
          TestSource[HttpRequest]()
            .viaMat(GracefulTerminatorStage(system, ServerSettings(system)).reversed.joinMat(userSide)(Keep.both))(
              Keep.both)
            .toMat(TestSink[HttpResponse]())(Keep.both)
            .run()

        responses.request(1)
        requests.sendNext(HttpRequest())
        userRequests.requestNext() // the request is in the user's hands before we cause termination

        // parasitic, so the termination signal is enqueued before the request stream completion
        val termination = terminator.terminate(3.seconds)(ExecutionContext.parasitic)
        requests.sendComplete()
        userRequests.expectComplete()
        userResponses.sendNext(HttpResponse(StatusCodes.OK))

        val response = responses.expectNext()
        response.status should ===(StatusCodes.OK)
        response.header[Connection] shouldBe Some(Connection("close"))
        responses.cancel()
        termination.futureValue shouldBe Http.HttpConnectionTerminated
      }
    }

    for (http2Enabled <- Seq(false, true)) {
      val server = if (http2Enabled) "a server with HTTP/2 enabled" else "an HTTP/1.1 server"

      s"close a WebSocket connection of $server at the deadline" in new WebSocketSetup(http2Enabled) {
        val termination = binding.terminate(hardDeadline = 2.seconds.dilated)
        termination.isCompleted shouldBe false
        exchangeMessage("during the termination")

        expectClosedAtDeadline()
        termination.futureValue shouldBe Http.HttpServerTerminated
      }

      s"complete the termination of $server when the last WebSocket is closed" in
      new WebSocketSetup(http2Enabled, cancellationDelay = 1.minute) { // the termination must not wait for it
        val termination = binding.terminate(hardDeadline = 1.minute)
        // enough to unbind the port, so that the termination waits for nothing but the connection
        Thread.sleep(500)
        exchangeMessage("during the termination")
        termination.isCompleted shouldBe false

        serverOut.sendComplete()
        clientIn.expectComplete()
        clientOut.sendComplete()
        termination.futureValue shouldBe Http.HttpServerTerminated
      }

      s"close a WebSocket connection of $server at the deadline that is accepted during the termination" in
      new WebSocketSetup(http2Enabled, acceptAtOnce = false) {
        val response = handshake.future.futureValue
        val termination = terminateAndAwaitConnection(binding, 2.seconds.dilated)
        reply.success(response)
        exchangeMessage("during the termination")
        termination.isCompleted shouldBe false

        expectClosedAtDeadline()
        termination.futureValue shouldBe Http.HttpServerTerminated
      }
    }

    for {
      upgradeCompletes <- Seq(true, false)
      terminateFirst <- Seq(false, true)
    } {
      val name =
        if (upgradeCompletes) "terminate the HTTP/2 stages if they take over the connection after termination started"
        else "complete if the connection is closed after termination started and before the HTTP/2 stages take over"
      val responseName = if (terminateFirst) "during the termination" else "before the termination"
      s"$name, with an upgrade response $responseName" in {
        StreamTestKit.assertAllStagesStopped {
          val http2Stages = Promise[ServerTerminator]()
          val http2Deadline = Promise[FiniteDuration]()
          val http2Terminated = Promise[Http.HttpTerminated]()

          val ((requests, (terminator, (userRequests, userResponses))), responses) = runTerminatorStage()

          responses.request(1)
          requests.sendNext(HttpRequest())
          userRequests.requestNext()

          val upgradeResponse = HttpResponse(StatusCodes.SwitchingProtocols,
            List(Connection("Upgrade"), new Http2UpgradeResponseHeader(Flow[ByteString], http2Stages.future)))
          // parasitic, so the termination signal is enqueued before a response that is sent next
          def terminate() = terminator.terminate(1.minute)(ExecutionContext.parasitic)
          def upgrade(): Unit = {
            userResponses.sendNext(upgradeResponse)
            responses.expectNext(upgradeResponse)
          }

          val termination =
            if (terminateFirst) {
              val result = terminate()
              upgrade()
              result
            } else {
              upgrade()
              terminate()
            }
          // The response has not been rendered yet, so the connection must not be closed.
          responses.expectNoMessage(100.millis)
          termination.isCompleted shouldBe false

          if (upgradeCompletes) {
            http2Stages.success(new ServerTerminator {
              override def terminate(deadline: FiniteDuration)(
                  implicit ex: ExecutionContext): Future[Http.HttpTerminated] = {
                // told at once, and again when the stage under test has ended
                http2Deadline.trySuccess(deadline)
                http2Terminated.future
              }
            })
            http2Deadline.future.futureValue should (be <= 1.minute and be > 30.seconds)
            responses.cancel()
            termination.isCompleted shouldBe false
            http2Terminated.success(Http.HttpConnectionTerminated)
          } else responses.cancel()

          termination.futureValue shouldBe Http.HttpConnectionTerminated
        }
      }
    }

    for (canSend <- Seq(true, false)) {
      val name = if (canSend) "after its response was taken" else "while the connection is still busy with a response"
      s"not answer a request that follows an upgrade to HTTP/2 $name" in {
        StreamTestKit.assertAllStagesStopped {
          val http2Stages = Promise[ServerTerminator]()
          val http2Terminated = Promise[Http.HttpTerminated]()

          val ((requests, (terminator, (userRequests, userResponses))), responses) = runTerminatorStage()

          responses.request(if (canSend) 2 else 1)
          requests.sendNext(HttpRequest())
          userRequests.requestNext()
          userResponses.sendNext(HttpResponse(StatusCodes.SwitchingProtocols,
            List(new Http2UpgradeResponseHeader(Flow[ByteString], http2Stages.future))))
          responses.expectNext().status shouldBe StatusCodes.SwitchingProtocols
          userRequests.request(1)

          // parasitic, so the termination signal is enqueued before the next request
          val termination = terminator.terminate(1.minute)(ExecutionContext.parasitic)
          requests.sendNext(HttpRequest(uri = "/too-late"))
          responses.expectNoMessage(100.millis)
          termination.isCompleted shouldBe false

          http2Stages.success(new ServerTerminator {
            override def terminate(deadline: FiniteDuration)(
                implicit ex: ExecutionContext): Future[Http.HttpTerminated] = http2Terminated.future
          })
          responses.cancel()
          http2Terminated.success(Http.HttpConnectionTerminated)
          termination.futureValue shouldBe Http.HttpConnectionTerminated
        }
      }
    }

    for {
      (protocol, upgradeHeaders) <- Seq(
        "WebSocket" ->
        ("Connection: Upgrade\r\nUpgrade: websocket\r\n" +
        "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n"),
        "h2c" -> "Connection: Upgrade, HTTP2-Settings\r\nUpgrade: h2c\r\nHTTP2-Settings: AAMAAABk\r\n")
      acceptedBefore <- if (protocol == "h2c") Seq(true) else Seq(true, false) // h2c is accepted at once
      closedBefore <- Seq(true, false)
    } {
      def when(before: Boolean) = if (before) "before" else "during"

      class PipelinedUpgradeSetup(cancellationDelay: FiniteDuration)
          extends RawConnectionSetup(cancellationDelay, tls = false, http2Enabled = protocol == "h2c") {
        val entityIn = startStreamedResponse()
        sendRaw(s"GET /upgrade HTTP/1.1\r\nHost: localhost\r\n$upgradeHeaders\r\n")
        val acceptUpgrade: () => Unit =
          if (protocol == "h2c") () => Thread.sleep(200)
          else {
            val (request, reply) = takeRequest()
            () => reply.success(request.attribute(AttributeKeys.webSocketUpgrade).get.handleMessages(Flow[Message]))
          }
        def closeClientSide(): Unit = {
          socket.shutdownOutput()
          Thread.sleep(200)
        }
        if (acceptedBefore) acceptUpgrade()
        if (closedBefore) closeClientSide()

        def terminateDuringResponse(deadline: FiniteDuration): Future[Http.HttpTerminated] = {
          val termination = terminate(deadline)
          if (!acceptedBefore) acceptUpgrade()
          if (!closedBefore) closeClientSide()
          entityIn.sendNext(ByteString("b"))
          readUntil("1\r\nb")
          termination.isCompleted shouldBe false
          termination
        }
      }

      val upgrade = s"an upgrade to $protocol, accepted ${when(acceptedBefore)} the termination, waits behind"
      val halfClose = s"the client closes its side ${when(closedBefore)} it"

      s"close a connection at the deadline when $upgrade an endless response and $halfClose" in
      new PipelinedUpgradeSetup(100.millis) {
        val deadline = 1500.millis.dilated.fromNow
        val termination = terminateDuringResponse(deadline.timeLeft)
        entityIn.expectCancellation()
        deadline.isOverdue() shouldBe true
        Await.result(termination, 5.seconds.dilated) shouldBe Http.HttpServerTerminated
      }

      // A 101 response that the server gives after the client has closed its side is the last one, there is no switch. As
      // for other such responses, the end of the connection is then only seen after the cancellation delay.
      val cancellationDelay = if (closedBefore && !acceptedBefore) 100.millis else 1.minute

      s"complete the termination without delay when $upgrade a streamed response and $halfClose" in
      new PipelinedUpgradeSetup(cancellationDelay) {
        val termination = terminateDuringResponse(1.minute)
        entityIn.sendComplete()
        readAll() should include("HTTP/1.1 101 Switching Protocols\r\n")
        Await.result(termination, 5.seconds.dilated) shouldBe Http.HttpServerTerminated
      }
    }

    for {
      cancellationDelay <- Seq(100.millis, Duration.Zero)
      (tls, http2Enabled) <- Seq((false, false), (false, true), (true, false), (true, true))
    } {
      val connection =
        s"${if (tls) "a TLS" else "a plain"} connection (stream-cancellation-delay = $cancellationDelay, " +
        s"enable-http2 = $http2Enabled)"

      s"complete a streamed response in progress on $connection" in
      new RawConnectionSetup(cancellationDelay, tls, http2Enabled) {
        val entityIn = startStreamedResponse()
        val termination = terminate(1.minute)
        termination.isCompleted shouldBe false

        entityIn.sendNext(ByteString("b"))
        entityIn.sendNext(ByteString("c"))
        entityIn.sendComplete()
        readAll() should endWith("\r\n1\r\nb\r\n1\r\nc\r\n0\r\n\r\n")
        Await.result(termination, 5.seconds.dilated) shouldBe Http.HttpServerTerminated
      }

      s"close $connection with an endless response in progress at the deadline" in
      new RawConnectionSetup(cancellationDelay, tls, http2Enabled) {
        val entityIn = startStreamedResponse()
        val deadline = 1.second.dilated.fromNow
        val termination = terminate(deadline.timeLeft)
        entityIn.sendNext(ByteString("b"))
        termination.isCompleted shouldBe false

        entityIn.expectCancellation()
        deadline.isOverdue() shouldBe true
        (readAll(aborted = true) should not).include("0\r\n\r\n")
        Await.result(termination, 5.seconds.dilated) shouldBe Http.HttpServerTerminated
      }

      s"complete a strict response to a slow reader on $connection" in
      new RawConnectionSetup(cancellationDelay, tls, http2Enabled) {
        val size = 8 * 1024 * 1024
        send("/strict")
        takeRequest()._2.success(HttpResponse(entity = ByteString(new Array[Byte](size))))
        readUntil("\r\n\r\n")

        val termination = terminate(1.minute)
        readAll().length shouldBe size
        Await.result(termination, 5.seconds.dilated) shouldBe Http.HttpServerTerminated
      }

      if (!tls) s"close $connection at the deadline when the client stops reading a strict response" in
      new RawConnectionSetup(cancellationDelay, tls, http2Enabled) {
        val size = 32 * 1024 * 1024
        send("/strict")
        takeRequest()._2.success(HttpResponse(entity = ByteString(new Array[Byte](size))))
        readUntil("\r\n\r\n")

        val deadline = 1.second.dilated.fromNow
        val termination = terminate(deadline.timeLeft)
        Await.result(termination, 5.seconds.dilated) shouldBe Http.HttpServerTerminated
        deadline.isOverdue() shouldBe true
        Thread.sleep(200)
        readAll(aborted = true).length should be < size
      }

      s"complete pipelined responses in progress on $connection" in
      new RawConnectionSetup(cancellationDelay, tls, http2Enabled) {
        send("/first", "/second")
        val entityIn = startStreamedResponse(alreadySent = true)
        takeRequest()._2.success(HttpResponse(entity = "second"))

        val termination = terminate(1.minute)
        entityIn.sendComplete()
        val received = readAll()
        received should include("\r\n0\r\n\r\nHTTP/1.1 200 OK\r\n")
        received should endWith("\r\n\r\nsecond")
        Await.result(termination, 5.seconds.dilated) shouldBe Http.HttpServerTerminated
      }

      s"send the replies to all pipelined requests that are pending on $connection" in
      new RawConnectionSetup(cancellationDelay, tls, http2Enabled) {
        send("/first", "/second")
        val (_, first) = takeRequest()
        val (_, second) = takeRequest()

        val termination = terminate(1.minute)
        first.success(HttpResponse(entity = "first"))
        send("/dropped")
        second.success(HttpResponse(entity = "second"))
        val received = readAll()
        received should include("first")
        received should endWith("second")
        "Connection: close".r.findAllIn(received) should have size 1
        Await.result(termination, 5.seconds.dilated) shouldBe Http.HttpServerTerminated
      }

      s"close $connection at the deadline with an endless response behind a reply that is sent during termination" in
      new RawConnectionSetup(cancellationDelay, tls, http2Enabled) {
        send("/first", "/second")
        val entityIn = startStreamedResponse(alreadySent = true)
        val (_, second) = takeRequest()

        val deadline = 1.second.dilated.fromNow
        val termination = terminate(deadline.timeLeft)
        second.success(HttpResponse(entity = "second"))
        entityIn.expectCancellation()
        deadline.isOverdue() shouldBe true
        (readAll(aborted = true) should not).include("0\r\n\r\n")
        Await.result(termination, 5.seconds.dilated) shouldBe Http.HttpServerTerminated
      }

      if (!tls && !http2Enabled) for (before <- Seq(true, false)) {
        val when = if (before) "before" else "during the termination"
        s"close $connection at the deadline when the client has closed its side $when" in
        new RawConnectionSetup(cancellationDelay, tls, http2Enabled) {
          val entityIn = startStreamedResponse()
          def closeClientSide(): Unit = {
            socket.shutdownOutput()
            Thread.sleep(200)
          }
          if (before) closeClientSide()

          val deadline = 1500.millis.dilated.fromNow
          val termination = terminate(deadline.timeLeft)
          if (!before) closeClientSide()
          entityIn.sendNext(ByteString("b"))
          readUntil("1\r\nb")
          termination.isCompleted shouldBe false
          entityIn.expectCancellation()
          deadline.isOverdue() shouldBe true
          Await.result(termination, 5.seconds.dilated) shouldBe Http.HttpServerTerminated
        }
      }

      s"complete a response that depends on a request which is still being received on $connection" in
      new RawConnectionSetup(cancellationDelay, tls, http2Enabled) {
        sendRaw("POST /echo HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n1\r\na\r\n")
        val (request, reply) = takeRequest()
        reply.success(HttpResponse(entity =
          HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, request.entity.dataBytes)))
        readUntil("\r\n\r\n1\r\na")

        val termination = terminate(1.minute)
        sendRaw("1\r\nb\r\n")
        readUntil("1\r\nb")
        sendRaw("1\r\nc\r\n0\r\n\r\n")
        readAll() should endWith("1\r\nc\r\n0\r\n\r\n")
        Await.result(termination, 5.seconds.dilated) shouldBe Http.HttpServerTerminated
      }

      s"send the pending reply when an upload that is too large is dropped on $connection" in
      new RawConnectionSetup(cancellationDelay, tls, http2Enabled) {
        send("/first")
        val (_, reply) = takeRequest()

        val termination = terminate(1.minute)
        sendRaw(s"POST /dropped HTTP/1.1\r\nHost: localhost\r\nContent-Length: ${Long.MaxValue}\r\n\r\nabc")
        Thread.sleep(200)
        reply.success(HttpResponse(entity = "first"))
        readUntil("\r\n\r\nfirst")
        Await.result(termination, 5.seconds.dilated) shouldBe Http.HttpServerTerminated
      }
    }

    // The cancellation delay applies to every stage, so a long one shows that closing does not depend on it.
    for ((tls, http2Enabled) <- Seq((false, false), (false, true), (true, false), (true, true)))
      s"close idle connections at once, before their clients can lose a request (${if (tls) "TLS" else "plain"}, " +
      s"stream-cancellation-delay = 1 minute, enable-http2 = $http2Enabled)" in
      new RawConnectionSetup(1.minute, tls, http2Enabled) {
        val sockets = socket +: Vector.fill(9)(connect())
        sockets.zipWithIndex.foreach { case (socket, i) =>
          sendRaw("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n", socket)
          val streamed = i % 2 == 0
          val entity: ResponseEntity =
            if (streamed)
              HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.single(ByteString("ok")))
            else HttpEntity("ok")
          takeRequest()._2.success(HttpResponse(entity = entity))
          readUntil(if (streamed) "\r\nok\r\n0\r\n\r\n" else "\r\n\r\nok", socket)
        }

        Await.result(binding.terminate(1.minute), 3.seconds.dilated) shouldBe Http.HttpServerTerminated
        sockets.foreach { socket =>
          socket.setSoTimeout(3.seconds.dilated.toMillis.toInt)
          readAll(from = socket) shouldBe ""
        }
        requests.isEmpty shouldBe true
      }

    for {
      (tls, http2Enabled) <- Seq((false, false), (false, true), (true, false), (true, true))
      streamed <- Seq(false, true)
    }
      s"complete the termination once the last ${if (streamed) "streamed" else "strict"} response is sent " +
      s"(${if (tls) "TLS" else "plain"}, stream-cancellation-delay = 1 minute, enable-http2 = $http2Enabled)" in
      new RawConnectionSetup(1.minute, tls, http2Enabled) {
        send("/pending")
        val (_, reply) = takeRequest()
        val termination = terminate(1.minute)
        val entity: ResponseEntity =
          if (streamed)
            HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.single(ByteString("ok")))
          else HttpEntity("ok")
        reply.success(HttpResponse(entity = entity))

        Await.result(termination, 5.seconds.dilated) shouldBe Http.HttpServerTerminated
        readAll() should endWith(if (streamed) "\r\nok\r\n0\r\n\r\n" else "\r\n\r\nok")
      }

    "close a TLS connection at once before the handshake" in
    new RawConnectionSetup(100.millis, tls = true, http2Enabled = false) {
      val plainSocket = connect(plain = true)
      Thread.sleep(200.millis.dilated.toMillis) // both connections have to be accepted before

      Await.result(terminate(1.minute), 5.seconds.dilated) shouldBe Http.HttpServerTerminated
      Try(plainSocket.getInputStream.read()) match {
        case Success(read) => read shouldBe -1
        case Failure(ex)   => ex.getMessage should include("reset")
      }
    }

  }

  private val openSockets = new ConcurrentLinkedQueue[Socket]

  override protected def afterEach(): Unit = {
    Iterator.continually(openSockets.poll()).takeWhile(_ ne null).foreach(socket => Try(socket.close()))
    super.afterEach()
  }

  /** A server with a blocking client on the socket level. */
  private class RawConnectionSetup(cancellationDelay: FiniteDuration, tls: Boolean, http2Enabled: Boolean) {
    val requests = new LinkedBlockingQueue[(HttpRequest, Promise[HttpResponse])]
    private val builder = Http().newServerAt("127.0.0.1", 0)
      .withSettings(ServerSettings(system)
        .withStreamCancellationDelay(cancellationDelay)
        .withPipeliningLimit(4)
        .withEnableHttp2(http2Enabled))
    val binding = (if (tls) builder.enableHttps(ExampleHttpContexts.exampleServerContext) else builder)
      .bind { request =>
        val reply = Promise[HttpResponse]()
        requests.add(request -> reply)
        reply.future
      }
      .futureValue

    def takeRequest(): (HttpRequest, Promise[HttpResponse]) = {
      val next = requests.poll(10.seconds.dilated.toMillis, TimeUnit.MILLISECONDS)
      if (next eq null) fail("No request was received")
      next
    }

    private var connections = Vector.empty[Socket]
    def connect(plain: Boolean = !tls): Socket = {
      val factory =
        if (plain) SocketFactory.getDefault else ExampleHttpContexts.exampleClientSSLContext.getSocketFactory
      val result = factory.createSocket("127.0.0.1", binding.localAddress.getPort)
      openSockets.add(result)
      result.setSoTimeout(10.seconds.dilated.toMillis.toInt)
      connections :+= result
      result
    }
    val socket: Socket = connect()

    def sendRaw(data: String, to: Socket = socket): Unit =
      to.getOutputStream.write(data.getBytes("ASCII"))

    def send(paths: String*): Unit =
      sendRaw(paths.map(path => s"GET $path HTTP/1.1\r\nHost: localhost\r\n\r\n").mkString)

    /** Starts a chunked response and reads it up to its first chunk, `a`. */
    def startStreamedResponse(alreadySent: Boolean = false): TestPublisher.Probe[ByteString] = {
      if (!alreadySent) send("/streamed")
      val (entityIn, entity) = TestSource[ByteString]().preMaterialize()
      takeRequest()._2.success(HttpResponse(entity =
        HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, entity)))
      entityIn.sendNext(ByteString("a"))
      readUntil("\r\n\r\n1\r\na")
      entityIn
    }

    def terminate(deadline: FiniteDuration): Future[Http.HttpTerminated] = {
      // the port is closed before the connections are told to terminate
      EventFilter.debug(start = "[terminator] Initializing termination", occurrences = connections.size)
        .intercept(binding.terminate(deadline))
    }

    def readUntil(end: String, from: Socket = socket): Unit = {
      val received = new StringBuilder
      while (!received.endsWith(end)) {
        val next = from.getInputStream.read()
        if (next < 0) fail(s"The connection was closed after [$received]")
        received.append(next.toChar)
      }
    }

    /** Reads until the connection is closed, which has to happen in an orderly way unless `aborted`. */
    def readAll(aborted: Boolean = false, from: Socket = socket): String = {
      val received = new ByteArrayOutputStream
      val buffer = new Array[Byte](64 * 1024)
      @tailrec def readNext(): Unit = {
        val count = from.getInputStream.read(buffer)
        if (count >= 0) {
          received.write(buffer, 0, count)
          readNext()
        }
      }
      try readNext()
      catch { case _: SocketException | _: SSLException if aborted => }
      received.toString("ISO-8859-1")
    }
  }

  /** Runs a `GracefulTerminatorStage` between test probes for the network and for the user handler. */
  private def runTerminatorStage() = {
    val userSide = Flow.fromSinkAndSourceMat(TestSink[HttpRequest](), TestSource[HttpResponse]())(Keep.both)
    TestSource[HttpRequest]()
      .viaMat(GracefulTerminatorStage(system, ServerSettings(system)).reversed.joinMat(userSide)(Keep.both))(Keep.both)
      .toMat(TestSink[HttpResponse]())(Keep.both)
      .run()
  }

  /**
   * Starts the termination and waits until it has reached the only connection of the server, so that a response from
   * then on is one during the termination. The log message comes from the stage that handles the termination.
   */
  private def terminateAndAwaitConnection(
      binding: Http.ServerBinding, hardDeadline: FiniteDuration): Future[Http.HttpTerminated] =
    EventFilter.debug(start = "[terminator] Initializing termination", occurrences = 1)
      .intercept(binding.terminate(hardDeadline))

  /** A server with a WebSocket connection, and probes for the messages on both of its sides. */
  private class WebSocketSetup(http2Enabled: Boolean, acceptAtOnce: Boolean = true,
      cancellationDelay: FiniteDuration = 100.millis) {
    val serverIn = TestSubscriber.probe[Message]()
    val serverOut = TestPublisher.probe[Message]()
    val clientIn = TestSubscriber.probe[Message]()
    val clientOut = TestPublisher.probe[Message]()

    /** The response that accepts the handshake, and what the server replies with. */
    val handshake = Promise[HttpResponse]()
    val reply = Promise[HttpResponse]()

    val binding = Http().newServerAt("127.0.0.1", 0)
      .withSettings(ServerSettings(system)
        .withEnableHttp2(http2Enabled)
        .withStreamCancellationDelay(cancellationDelay))
      .bind { request =>
        handshake.success(request.attribute(AttributeKeys.webSocketUpgrade).get.handleMessages(
          Flow.fromSinkAndSource(Sink.fromSubscriber(serverIn), Source.fromPublisher(serverOut))))
        reply.future
      }
      .futureValue

    Http().singleWebSocketRequest(s"ws://127.0.0.1:${binding.localAddress.getPort}/",
      Flow.fromSinkAndSource(Sink.fromSubscriber(clientIn), Source.fromPublisher(clientOut)))
    if (acceptAtOnce) {
      reply.completeWith(handshake.future)
      exchangeMessage("before the termination")
    }

    def expectClosedAtDeadline(): Unit = {
      // the default timeout of the probe may be shorter than the deadline
      serverIn.expectEvent(10.seconds.dilated) should matchPattern {
        case OnError(_: ServerTerminationDeadlineReached) =>
      }
      clientIn.expectEvent() should matchPattern { case OnError(_) | TestSubscriber.OnComplete => }
    }

    def exchangeMessage(text: String): Unit = {
      clientOut.sendNext(TextMessage(text))
      serverIn.requestNext(TextMessage(text))
      serverOut.sendNext(TextMessage(text))
      clientIn.requestNext(TextMessage(text))
    }
  }

  private def ensureConnectionIsClosed(r: Future[HttpResponse]): StreamTcpException =
    the[StreamTcpException] thrownBy Await.result(r, 1.second)

  /** A server that hands out its connections, which are handled by probes. */
  private class ConnectionSourceSetup(
      secure: Boolean = false,
      sharedSource: Option[Source[Http.IncomingConnection, Future[Http.ServerBinding]]] = None) {
    val source = sharedSource.getOrElse {
      val builder = Http().newServerAt("127.0.0.1", 0)
      (if (secure) builder.enableHttps(ExampleHttpContexts.exampleServerContext) else builder).connectionSource()
    }
    private val (bound, connections) = source.toMat(TestSink[Http.IncomingConnection]())(Keep.both).run()
    val binding = bound.futureValue

    type Client = (TestPublisher.Probe[HttpRequest], TestSubscriber.Probe[HttpResponse])

    def acceptConnection(): (Client, Http.IncomingConnection) = {
      val builder = Http().connectionTo("pekko.example.org")
        .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)
        .withClientConnectionSettings(ClientConnectionSettings(system)
          .withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress)))
      val client = TestSource[HttpRequest]()
        .via(if (secure) builder.https() else builder.http())
        .toMat(TestSink[HttpResponse]())(Keep.both)
        .run()
      client -> connections.requestNext(5.seconds.dilated)
    }

    def openConnection(): OpenConnection = {
      val (client, connection) = acceptConnection()
      new OpenConnection(client, connection)
    }

    class OpenConnection(client: Client, val connection: Http.IncomingConnection) {
      val (clientOut, clientIn) = client
      val (serverIn, serverOut) = connection.handleWith(
        Flow.fromSinkAndSourceMat(TestSink[HttpRequest](), TestSource[HttpResponse]())(Keep.both))

      def sendRequest(): Unit = {
        clientOut.sendNext(HttpRequest())
        serverIn.request(1)
        serverIn.expectNext(5.seconds.dilated)
      }

      def exchange(): Unit = {
        sendRequest()
        serverOut.sendNext(HttpResponse())
        clientIn.requestNext().status shouldBe StatusCodes.OK
      }

      def expectTerminated(): Unit = {
        serverIn.ensureSubscription()
        serverIn.expectError() shouldBe a[ServerTerminationDeadlineReached]
        clientIn.request(1)
        clientIn.expectEvent(5.seconds.dilated) match {
          case OnNext(response: HttpResponse) => // the termination response can still get through
            response.status shouldBe StatusCodes.ServiceUnavailable
            clientIn.expectEvent(5.seconds.dilated) should matchPattern { case OnError(_) | OnComplete => }
          case event => event should matchPattern { case OnError(_) | OnComplete => }
        }
      }
    }
  }

  /** A terminator stage between probes, with a request in the hands of the user handler. */
  class PendingResponseSetup {
    private val userSide = Flow.fromSinkAndSourceMat(TestSink[HttpRequest](), TestSource[HttpResponse]())(Keep.both)
    val ((netIn, (terminator, (userIn, userOut))), netOut) =
      TestSource[HttpRequest]()
        .viaMat(GracefulTerminatorStage(system, ServerSettings(system)).reversed.joinMat(userSide)(Keep.both))(
          Keep.both)
        .toMat(TestSink[HttpResponse]())(Keep.both)
        .run()

    netOut.request(1)
    netIn.sendNext(HttpRequest())
    userIn.requestNext()

    // parasitic, so the termination signal is enqueued before the signals that follow
    def terminate(deadline: FiniteDuration): Future[Http.HttpTerminated] =
      terminator.terminate(deadline)(ExecutionContext.parasitic)

    /** Expects that the network side is told that no other response follows, and returns the deadline. */
    def expectNoMoreResponses(): Deadline = netOut.expectError() match {
      case ex: NoMoreResponses => ex.deadline
      case ex                  => fail("unexpected failure", ex)
    }

    /** Sends a streamed response and starts its entity on the network side. */
    def startStreamedResponse(): (TestPublisher.Probe[ByteString], TestSubscriber.Probe[ByteString]) = {
      val (entityIn, entity) = TestSource[ByteString]().preMaterialize()
      userOut.sendNext(HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, entity)))
      val response = netOut.expectNext()
      response.header[Connection] shouldBe Some(Connection("close"))
      entityIn -> response.entity.dataBytes.runWith(TestSink[ByteString]())
    }
  }

  class TestSetup(overrideResponse: Option[HttpResponse] = None) {
    val counter = new AtomicInteger()
    var idleTimeoutBaseForUniqueness = 10

    def nextRequest() =
      HttpRequest(uri = s"https://pekko.example.org/${counter.incrementAndGet()}", entity = "hello-from-client")
    val serverConnectionContext = ExampleHttpContexts.exampleServerContext
    val clientConnectionContext = ExampleHttpContexts.exampleClientContext

    val serverQueue = new ArrayBlockingQueue[(HttpRequest, Promise[HttpResponse])](16)

    def handler(req: HttpRequest): Future[HttpResponse] = {
      val p = Promise[HttpResponse]()
      val entry = req -> p
      serverQueue.add(entry)
      p.future
    }

    def ensureServerDeliveredRequest(clientView: Future[HttpResponse]): HttpRequest = {
      try eventually {
          // we're trying this until a request sent from client arrives in the "user handler" (in the queue)
          serverQueue.peek()._1
        }
      catch {
        case ex: Throwable =>
          // If we didn't see the request at the server, perhaps it failed already at the client:
          clientView.value match {
            case Some(result) =>
              fail(s"Did not see request arrive at server, but client saw result [$result]")
            case _ =>
              fail("Unable to ensure request arriving at server within time limit", ex)
          }
      }
    }

    def reply(fn: HttpRequest => HttpResponse): Unit = {
      val popped = serverQueue.poll(2, TimeUnit.SECONDS)
      val (req, promise) = popped
      val res = fn(req.toStrict(1.second).futureValue)
      promise.complete(Success(res))
    }

    def serverSettings = {
      val s = settings.ServerSettings(system)
      overrideResponse match {
        case Some(response) => s.withTerminationDeadlineExceededResponse(response)
        case _              => s
      }
    }

    val handlerFlow: Flow[HttpRequest, HttpResponse, Any] = Flow[HttpRequest].mapAsync(1)(handler)
    val serverBinding =
      Http().newServerAt("localhost", 0).enableHttps(serverConnectionContext).withSettings(serverSettings).bindFlow(
        handlerFlow)
        .futureValue

    def basePoolSettings = ConnectionPoolSettings(system)
      .withBaseConnectionBackoff(Duration.Zero)
      .withTransport(ExampleHttpContexts.proxyTransport(serverBinding.localAddress))

    def makeRequest(ensureNewConnection: Boolean = false): Future[HttpResponse] = {
      if (ensureNewConnection) {
        // by changing the settings, we ensure we'll hit a new connection pool, which means it will be a new connection for sure.
        idleTimeoutBaseForUniqueness += 1
        val clientSettings = basePoolSettings.withIdleTimeout(idleTimeoutBaseForUniqueness.seconds)

        Http().singleRequest(nextRequest(), connectionContext = clientConnectionContext, settings = clientSettings)
      } else {
        Http().singleRequest(nextRequest(), connectionContext = clientConnectionContext, settings = basePoolSettings)
      }
    }
  }

}
