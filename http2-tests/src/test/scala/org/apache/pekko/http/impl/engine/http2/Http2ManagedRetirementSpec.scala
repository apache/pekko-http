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

import java.net.InetSocketAddress
import java.util.concurrent.{ ThreadFactory, TimeUnit }
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }

import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.{ Done, NotUsed }
import pekko.actor.{ ActorRef, ActorSystem, Cancellable, LightArrayRevolverScheduler }
import pekko.event.LoggingAdapter
import pekko.http.impl.engine.http2.FrameEvent.{ SettingsAckFrame, SettingsFrame }
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.{ ClientTransport, Http, Http2ClientConnection }
import pekko.http.scaladsl.model.{
  AttributeKey,
  ContentTypes,
  HttpEntity,
  HttpMethods,
  HttpProtocols,
  HttpRequest,
  HttpResponse,
  RequestResponseAssociation,
  StatusCodes
}
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.http.scaladsl.model.http2.Http2RetirementTimeoutException
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.{ Attributes, BidiShape, Inlet, Outlet, OverflowStrategy, QueueOfferResult, SystemMaterializer }
import pekko.stream.scaladsl.{ BidiFlow, Flow, Keep, Sink, Source, Tcp }
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.scaladsl.{ StreamTestKit, TestSink, TestSource }
import pekko.testkit.{ EventFilter, TestKit, TestProbe }
import pekko.util.ByteString

import com.typesafe.config.{ Config, ConfigFactory }

object Http2ManagedRetirementSpec {
  val consumed = AttributeKey[Promise[ByteString]]("retirement-input-consumed")
  val requestGate = AttributeKey[Future[Done]]("retirement-input-gate")
  val admitted = AttributeKey[Promise[Http2ClientConnection.Retirement]]("retirement-admission-observed")
  private[http2] val physicalRetirement = AttributeKey[Promise[ClientRetirement]]("retirement-physical-state")
  val requestLaneObserver = AttributeKey[ActorRef]("retirement-request-lane-observer")
  val keepResponseLaneOnRequestCompletion = AttributeKey[Boolean]("retirement-keep-response-lane")
  val keepRequestLaneOnResponseCompletion = AttributeKey[Boolean]("retirement-keep-request-lane")
  val responseGate = AttributeKey[ResponseGate]("retirement-response-gate")
  final case class ResponseGate(entered: Promise[Done], permit: Future[Done]) extends RequestResponseAssociation
  case object RequestLaneCompleted
  final case class RequestLaneFailed(cause: Throwable)
  case object ResponseLaneCompleted

  private[http2] final class CodecDeadlineGate(val marker: FiniteDuration) {
    val registered = Promise[Done]()
    val release = Promise[Done]()
  }

  final class ManagedFirstScheduler(config: Config, log: LoggingAdapter, threadFactory: ThreadFactory)
      extends LightArrayRevolverScheduler(config, log, threadFactory) {
    private val gate = new AtomicReference[CodecDeadlineGate]()

    private[http2] def holdCodecDeadline(marker: FiniteDuration): CodecDeadlineGate = {
      val next = new CodecDeadlineGate(marker)
      require(gate.compareAndSet(null, next), "one codec deadline gate per test scheduler")
      next
    }

    override def scheduleOnce(delay: FiniteDuration, runnable: Runnable)(
        implicit executor: ExecutionContext): Cancellable = {
      val current = gate.get()
      // The codec schedules with the settings object; the managed timer uses a new timeLeft duration.
      if ((current ne null) && (delay eq current.marker)) {
        val scheduled = super.scheduleOnce(delay, () => current.release.future.foreach(_ => runnable.run()))
        val _ = current.registered.trySuccess(Done)
        scheduled
      } else super.scheduleOnce(delay, runnable)
    }
  }
}

/** Test provider with real coupling, buffering, and optional request inspection and response delay. */
class RetirementTestTelemetry(system: ActorSystem) extends TelemetrySpi {
  import Http2ManagedRetirementSpec._

  override def client: BidiFlow[HttpRequest, HttpRequest, HttpResponse, HttpResponse, NotUsed] = {
    implicit val ec: scala.concurrent.ExecutionContext = system.dispatcher
    implicit val mat: pekko.stream.Materializer = SystemMaterializer(system).materializer
    val inspectRequests = Flow[HttpRequest].mapAsync(1) { request =>
      request.attribute(consumed) match {
        case Some(seen) => request.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map { bytes =>
            val _ = seen.trySuccess(bytes)
            request.withEntity(HttpEntity(request.entity.contentType, bytes))
          }
        case None => Future.successful(request)
      }
    }.buffer(4, OverflowStrategy.backpressure).async.mapAsync(1) { request =>
      request.attribute(requestGate).fold(Future.successful(request))(_.map(_ => request))
    }
    val observeResponses = Flow[HttpResponse].mapAsync(1) { response =>
      response.attribute(responseGate) match {
        case Some(gate) =>
          val _ = gate.entered.trySuccess(Done)
          gate.permit.map(_ => response)
        case None => Future.successful(response)
      }
    }
    BidiFlow.fromGraph(new CoupledRetirementTelemetry)
      .atop(BidiFlow.fromFlows(inspectRequests, observeResponses))
  }

  override def serverBinding: Flow[Tcp.IncomingConnection, Tcp.IncomingConnection, NotUsed] =
    NoOpTelemetry.serverBinding
  override def serverConnection: BidiFlow[HttpResponse, HttpResponse, HttpRequest, HttpRequest, NotUsed] =
    NoOpTelemetry.serverConnection
}

private final class CoupledRetirementTelemetry
    extends GraphStage[BidiShape[HttpRequest, HttpRequest, HttpResponse, HttpResponse]] {
  import Http2ManagedRetirementSpec._

  private val requestIn = Inlet[HttpRequest]("coupledTelemetry.requestIn")
  private val requestOut = Outlet[HttpRequest]("coupledTelemetry.requestOut")
  private val responseIn = Inlet[HttpResponse]("coupledTelemetry.responseIn")
  private val responseOut = Outlet[HttpResponse]("coupledTelemetry.responseOut")
  override val shape: BidiShape[HttpRequest, HttpRequest, HttpResponse, HttpResponse] =
    BidiShape(requestIn, requestOut, responseIn, responseOut)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
    private var requestObserver: Option[ActorRef] = None
    private var coupleRequestCompletion = true
    private var coupleResponseCompletion = true

    setHandler(requestIn,
      new InHandler {
        override def onPush(): Unit = {
          val request = grab(requestIn)
          request.attribute(requestLaneObserver).foreach(ref => requestObserver = Some(ref))
          if (request.attribute(keepResponseLaneOnRequestCompletion).contains(true)) coupleRequestCompletion = false
          if (request.attribute(keepRequestLaneOnResponseCompletion).contains(true)) coupleResponseCompletion = false
          request.attribute(admitted).foreach { observation =>
            inheritedAttributes.get[ClientRetirement].foreach { physical =>
              val _ = observation.completeWith(physical.result)
            }
          }
          request.attribute(physicalRetirement).foreach { observation =>
            inheritedAttributes.get[ClientRetirement].foreach { physical =>
              val _ = observation.trySuccess(physical)
            }
          }
          push(requestOut, request)
        }
        override def onUpstreamFinish(): Unit = {
          requestObserver.foreach(_ ! RequestLaneCompleted)
          if (coupleRequestCompletion) super.onUpstreamFinish()
          else complete(requestOut)
        }
        override def onUpstreamFailure(cause: Throwable): Unit = {
          requestObserver.foreach(_ ! RequestLaneFailed(cause))
          super.onUpstreamFailure(cause)
        }
      })
    setHandler(requestOut,
      new OutHandler {
        override def onPull(): Unit = pull(requestIn)
        // Codec-side cancellation need not release a response awaiting asynchronous telemetry.
        override def onDownstreamFinish(cause: Throwable): Unit = cancel(requestIn, cause)
      })
    setHandler(responseIn,
      new InHandler {
        override def onPush(): Unit = push(responseOut, grab(responseIn))
        override def onUpstreamFinish(): Unit =
          if (coupleResponseCompletion) super.onUpstreamFinish()
          else {
            requestObserver.foreach(_ ! ResponseLaneCompleted)
            complete(responseOut)
          }
      })
    setHandler(responseOut,
      new OutHandler {
        override def onPull(): Unit = pull(responseIn)
      })
  }
}

abstract class Http2ManagedRetirementSpecBase(config: String) extends PekkoSpecWithMaterializer(config) {
  protected def managed(binding: Http.ServerBinding, physicalConnections: AtomicInteger,
      completionTimeout: FiniteDuration, maxAge: Duration = Duration.Inf): Flow[HttpRequest, HttpResponse, NotUsed] = {
    val transport = new ClientTransport {
      override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
          implicit actorSystem: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] =
        ClientTransport.TCP.connectTo(host, port, settings)(actorSystem).mapMaterializedValue { connected =>
          val _ = physicalConnections.incrementAndGet()
          connected
        }
    }
    val clientSettings = ClientConnectionSettings(system).withTransport(transport)
      .mapHttp2Settings(_.withCompletionTimeout(completionTimeout)
        .withPersistentConnectionMaxAge(maxAge).withPersistentConnectionMaxAgeJitter(0.0))
    Http().connectionTo("127.0.0.1").toPort(binding.localAddress.getPort)
      .withClientConnectionSettings(clientSettings)
      .managedPersistentHttp2WithPriorKnowledge()
      .addAttributes(Attributes(ClientStreamIds.Limit(1)))
  }
}

class Http2ManagedRetirementSpec extends Http2ManagedRetirementSpecBase("") {
  "Managed HTTP/2 retirement" should {
    for (firstTimesOut <- Seq(false, true)) {
      s"send only the waiting request on the replacement with built-in telemetry, firstTimesOut=$firstTimesOut" in {
        (Http2(system).telemetry eq NoOpTelemetry) shouldBe true
        val handled = TestProbe()
        val firstResponse = Promise[HttpResponse]()
        val physicalConnections = new AtomicInteger(0)
        val binding = Http().newServerAt("127.0.0.1", 0).bind { request =>
          val path = request.uri.path.toString
          handled.ref ! (path, request.attribute(Http2.streamId))
          if (path == "/first") firstResponse.future
          else Future.successful(HttpResponse(StatusCodes.NoContent))
        }.futureValue

        try {
          val result = Source(List(HttpRequest(uri = "/first"), HttpRequest(uri = "/next")))
            .via(managed(binding, physicalConnections, 2.seconds)).runWith(Sink.seq)
          handled.expectMsg(("/first", Some(1)))
          physicalConnections.get shouldBe 1
          if (!firstTimesOut) firstResponse.success(HttpResponse(StatusCodes.Accepted))

          val expected = if (firstTimesOut) StatusCodes.BadGateway else StatusCodes.Accepted
          result.futureValue(timeout(6.seconds)).map(_.status) shouldBe Seq(expected, StatusCodes.NoContent)
          handled.expectMsg(("/next", Some(1)))
          physicalConnections.get shouldBe 2
        } finally {
          firstResponse.trySuccess(HttpResponse(StatusCodes.NoContent))
          binding.terminate(1.second).futureValue
        }
      }
    }
  }
}

class Http2ManagedTelemetryRetirementSpec extends Http2ManagedRetirementSpecBase(
      "pekko.http.http2-telemetry-class = org.apache.pekko.http.impl.engine.http2.RetirementTestTelemetry") {
  import Http2ManagedRetirementSpec._

  "Managed HTTP/2 retirement with custom telemetry" should {
    "drain a coupled provider and not replay an entity the provider already consumed" in {
      Http2(system).telemetry shouldBe a[RetirementTestTelemetry]
      val handled = TestProbe()
      val lane = TestProbe()
      val bodySeen = Promise[ByteString]()
      val allowAdmission = Promise[Done]()
      val lastAdmission = Promise[Http2ClientConnection.Retirement]()
      val firstResponse = Promise[HttpResponse]()
      val materializations = new AtomicInteger(0)
      val physicalConnections = new AtomicInteger(0)
      val upload = ByteString("normal upload")
      val binding = Http().newServerAt("127.0.0.1", 0).bind { request =>
        val path = request.uri.path.toString
        handled.ref ! (path, request.attribute(Http2.streamId))
        // If a regression replays that POST, still consume it as an ordinary application request.
        if (path == "/buffered") {
          val _ = request.discardEntityBytes()
        }
        if (path == "/first") firstResponse.future
        else Future.successful(HttpResponse(StatusCodes.NoContent))
      }.futureValue

      val (requests, responses) = Source.queue[HttpRequest](4, OverflowStrategy.backpressure)
        .via(managed(binding, physicalConnections, 4.seconds))
        .toMat(TestSink[HttpResponse]())(Keep.both).run()
      try {
        responses.request(3)
        requests.offer(HttpRequest(uri = "/first")
          .addAttribute(requestGate, allowAdmission.future)
          .addAttribute(admitted, lastAdmission)
          .addAttribute(requestLaneObserver, lane.ref)).futureValue shouldBe QueueOfferResult.Enqueued
        val body = Source.single(upload).mapMaterializedValue { _ =>
          val _ = materializations.incrementAndGet()
          NotUsed
        }
        requests.offer(HttpRequest(HttpMethods.POST, "/buffered",
          entity = HttpEntity(ContentTypes.`application/octet-stream`, upload.length.toLong, body))
          .addAttribute(consumed, bodySeen)).futureValue shouldBe QueueOfferResult.Enqueued

        bodySeen.future.futureValue shouldBe upload
        materializations.get shouldBe 1
        physicalConnections.get shouldBe 1
        allowAdmission.success(Done)
        handled.expectMsg(("/first", Some(1)))
        lastAdmission.future.futureValue shouldBe Http2ClientConnection.StreamIdsExhausted
        // This offer becomes available after the codec sealed admission, while the first response is still held.
        requests.offer(HttpRequest(uri = "/next")).futureValue shouldBe QueueOfferResult.Enqueued
        lane.expectNoMessage(150.millis)
        firstResponse.success(HttpResponse(StatusCodes.Accepted))

        responses.expectNext().status shouldBe StatusCodes.Accepted
        responses.expectNext().status shouldBe StatusCodes.BadGateway
        materializations.get shouldBe 1

        handled.expectMsg(("/next", Some(1)))
        responses.expectNext().status shouldBe StatusCodes.NoContent
        physicalConnections.get shouldBe 2
        requests.complete()
        responses.expectComplete()
      } finally {
        responses.cancel()
        allowAdmission.trySuccess(Done)
        firstResponse.trySuccess(HttpResponse(StatusCodes.NoContent))
        binding.terminate(1.second).futureValue
      }
    }

    "retain a delivered entity after clean EOF with uncoupled telemetry" in {
      Http2(system).telemetry shouldBe a[RetirementTestTelemetry]
      val handled = TestProbe()
      val lane = TestProbe()
      val lastAdmission = Promise[Http2ClientConnection.Retirement]()
      val tail = Promise[ByteString]()
      val physicalConnections = new AtomicInteger(0)
      val prefix = ByteString("first part ")
      val suffix = ByteString("last part")
      val binding = Http().newServerAt("127.0.0.1", 0).bindSync { request =>
        handled.ref ! (request.uri.path.toString, request.attribute(Http2.streamId))
        HttpResponse(StatusCodes.Accepted,
          entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`,
            Source.single(prefix).concat(Source.future(tail.future))))
      }.futureValue

      val (requests, responses) = TestSource[HttpRequest]()
        .via(managed(binding, physicalConnections, 30.seconds))
        .toMat(TestSink[HttpResponse]())(Keep.both).run()
      try {
        responses.request(2)
        requests.sendNext(HttpRequest(uri = "/drain")
          .addAttribute(admitted, lastAdmission)
          .addAttribute(requestLaneObserver, lane.ref)
          .addAttribute(keepResponseLaneOnRequestCompletion, true)
          .addAttribute(keepRequestLaneOnResponseCompletion, true))
        handled.expectMsg(("/drain", Some(1)))
        lastAdmission.future.futureValue shouldBe Http2ClientConnection.StreamIdsExhausted

        val response = responses.expectNext()
        response.status shouldBe StatusCodes.Accepted
        response.entity.isChunked shouldBe true
        tail.success(suffix)
        binding.terminate(3.seconds).futureValue(timeout(5.seconds))
        lane.expectMsg(5.seconds, ResponseLaneCompleted)
        lane.expectMsg(5.seconds, RequestLaneCompleted)

        // Keep the request producer open and wait for response-lane EOF before subscribing to the original body.
        response.entity.toStrict(3.seconds).futureValue(timeout(5.seconds)).data shouldBe (prefix ++ suffix)
        physicalConnections.get shouldBe 1
        requests.sendComplete()
        responses.expectComplete()
      } finally {
        responses.cancel()
        tail.trySuccess(suffix)
        if (!binding.whenTerminated.isCompleted)
          binding.terminate(1.second).futureValue(timeout(5.seconds))
      }
    }

    "fail a delivered entity with the retirement cause when managed telemetry times out first" in {
      val marker = new FiniteDuration(4L, TimeUnit.SECONDS)
      val prefix = ByteString("prefix")
      val tail = Promise[ByteString]()
      val retired = Promise[ClientRetirement]()
      val handled = TestProbe()
      val binding = Http().newServerAt("127.0.0.1", 0).bindSync { request =>
        handled.ref ! (request.uri.path.toString, request.attribute(Http2.streamId))
        HttpResponse(StatusCodes.Accepted,
          entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`,
            Source.single(prefix).concat(Source.future(tail.future))))
      }.futureValue

      try {
        val clientConfig = ConfigFactory.parseString(s"""
          pekko.actor.provider = local
          pekko.scheduler.implementation = "${classOf[ManagedFirstScheduler].getName}"
          pekko.coordinated-shutdown.run-by-actor-system-terminate = off
          pekko.coordinated-shutdown.run-by-jvm-shutdown-hook = off
        """).withFallback(system.settings.config)
        val clientSystem = ActorSystem("http2-managed-first-deadline", clientConfig)
        try {
          val clientMaterializer = SystemMaterializer(clientSystem).materializer
          val scheduler = clientSystem.scheduler.asInstanceOf[ManagedFirstScheduler]
          val codecGate = scheduler.holdCodecDeadline(marker)
          try {
            Http2(clientSystem).telemetry shouldBe a[RetirementTestTelemetry]
            val settings = ClientConnectionSettings(clientSystem).mapHttp2Settings(_.withCompletionTimeout(marker))
            (settings.http2Settings.completionTimeout eq marker) shouldBe true
            val flow = Http()(clientSystem).connectionTo("127.0.0.1").toPort(binding.localAddress.getPort)
              .withClientConnectionSettings(settings)
              .managedPersistentHttp2WithPriorKnowledge()
              .addAttributes(Attributes(ClientStreamIds.Limit(1)))
            val (requests, responses) = TestSource[HttpRequest]()(clientSystem)
              .via(flow)
              .toMat(TestSink[HttpResponse]()(clientSystem))(Keep.both)
              .run()(clientMaterializer)
            try {
              responses.request(1)
              requests.sendNext(HttpRequest(uri = "/managed-deadline").addAttribute(physicalRetirement, retired))
              handled.expectMsg(("/managed-deadline", Some(1)))

              val response = responses.expectNext()
              response.status shouldBe StatusCodes.Accepted
              response.entity.isChunked shouldBe true
              val physical = retired.future.futureValue
              physical.result.futureValue shouldBe Http2ClientConnection.StreamIdsExhausted
              val deadline = physical.deadline.getOrElse(fail("No deadline for the final admitted request"))
              codecGate.registered.future.futureValue shouldBe Done

              val body = response.entity.dataBytes.runWith(TestSink[ByteString]()(clientSystem))(clientMaterializer)
              try {
                body.request(2).expectNext(prefix)
                val cause = body.within(10.seconds) { body.expectError() }
                cause shouldBe a[Http2RetirementTimeoutException]
                val registered = physical.deadlineExpiryCause.getOrElse(fail("Managed cutoff did not record its cause"))
                (registered eq cause) shouldBe true
                deadline.isOverdue() shouldBe true
                codecGate.release.isCompleted shouldBe false
                tail.isCompleted shouldBe false
              } finally {
                body.cancel()
              }
            } finally {
              responses.cancel()
            }
          } finally {
            val _ = codecGate.release.trySuccess(Done)
          }
        } finally {
          TestKit.shutdownActorSystem(clientSystem, verifySystemShutdown = true)
        }
      } finally {
        val _ = tail.trySuccess(ByteString.empty)
        binding.terminate(1.second).futureValue(timeout(5.seconds))
      }
    }

    for (holdBeyondCutoff <- Seq(false, true)) {
      s"bound the direct telemetry response at the codec deadline with held response $holdBeyondCutoff" in {
        Http2(system).telemetry shouldBe a[RetirementTestTelemetry]
        val observed = TestProbe()
        val entered = Promise[Done]()
        val release = Promise[Done]()
        val token = ResponseGate(entered, release.future)
        val binding = Http().newServerAt("127.0.0.1", 0).bindSync { request =>
          observed.ref ! (request.protocol, request.uri.path.toString, request.attribute(Http2.streamId))
          if (holdBeyondCutoff) HttpResponse(StatusCodes.NoContent)
          else HttpResponse(StatusCodes.Accepted, entity = "original")
        }.futureValue

        try {
          val settings = ClientConnectionSettings(system)
            .mapHttp2Settings(_.withCompletionTimeout(if (holdBeyondCutoff) 2.seconds else 10.seconds))
          val connect = Http().connectionTo("127.0.0.1").toPort(binding.localAddress.getPort)
            .withClientConnectionSettings(settings)
            .http2WithPriorKnowledgeAndRetirement()
            .addAttributes(Attributes(ClientStreamIds.Limit(1)))
          val ((requests, control), responses) = TestSource[HttpRequest]()
            .viaMat(connect)(Keep.both)
            .toMat(TestSink[HttpResponse]())(Keep.both).run()
          try {
            responses.request(1)
            requests.sendNext(HttpRequest(uri = "/direct-telemetry").addAttribute(responseGate, token))
            observed.expectMsg((HttpProtocols.`HTTP/2.0`, "/direct-telemetry", Some(1)))
            control.retirement.futureValue shouldBe Http2ClientConnection.StreamIdsExhausted
            entered.future.futureValue shouldBe Done
            if (holdBeyondCutoff) {
              // The actual codec finished this ordinary 204; telemetry still owns its modeled response.
              responses.within(10.seconds) { responses.expectError() } shouldBe a[Http2RetirementTimeoutException]
              release.success(Done)
            } else {
              release.success(Done)
              val delivered = responses.expectNext()
              delivered.status shouldBe StatusCodes.Accepted
              (delivered.attribute(responseGate).get eq token) shouldBe true
              delivered.entity.toStrict(3.seconds).futureValue.data shouldBe ByteString("original")
            }
          } finally responses.cancel()
        } finally {
          val _ = release.trySuccess(Done)
          binding.terminate(1.second).futureValue(timeout(5.seconds))
        }
      }
    }

    for (ageRetiresFirst <- Seq(false, true)) {
      s"bound an undelivered telemetry response when ageRetiresFirst=$ageRetiresFirst" in {
        val handled = TestProbe()
        val lane = TestProbe()
        val allowAdmission = Promise[Done]()
        val lastAdmission = Promise[Http2ClientConnection.Retirement]()
        val held = Promise[Done]()
        val release = Promise[Done]()
        val physicalConnections = new AtomicInteger(0)
        val binding = Http().newServerAt("127.0.0.1", 0).bindSync { request =>
          handled.ref ! request.uri.path.toString
          HttpResponse(StatusCodes.NoContent)
        }.futureValue

        val maxAge = if (ageRetiresFirst) 1.second else Duration.Inf
        val (requests, responses) = TestSource[HttpRequest]()
          .via(managed(binding, physicalConnections, 2.seconds, maxAge))
          .toMat(TestSink[HttpResponse]())(Keep.both).run()
        try {
          responses.request(2)
          val request = HttpRequest(uri = "/held").addAttribute(responseGate, ResponseGate(held, release.future))
          if (ageRetiresFirst) {
            requests.sendNext(request.addAttribute(requestGate, allowAdmission.future)
              .addAttribute(requestLaneObserver, lane.ref)
              .addAttribute(keepResponseLaneOnRequestCompletion, true)
              .addAttribute(admitted, lastAdmission))
            lane.expectMsg(5.seconds, RequestLaneCompleted)
            // The earlier age retirement closed only the telemetry request input, with a request
            // still being processed in that lane. It is not in the codec yet.
            lastAdmission.isCompleted shouldBe false
            allowAdmission.success(Done)
            lastAdmission.future.futureValue shouldBe Http2ClientConnection.StreamIdsExhausted
          } else requests.sendNext(request)
          handled.expectMsg("/held")
          held.future.futureValue shouldBe Done
          release.isCompleted shouldBe false
          responses.expectNext(6.seconds).status shouldBe StatusCodes.BadGateway
          release.isCompleted shouldBe false

          requests.sendNext(HttpRequest(uri = "/next"))
          handled.expectMsg("/next")
          responses.expectNext().status shouldBe StatusCodes.NoContent
          physicalConnections.get shouldBe 2
          requests.sendComplete()
          responses.expectComplete()
        } finally {
          responses.cancel()
          allowAdmission.trySuccess(Done)
          release.trySuccess(Done)
          binding.terminate(1.second).futureValue
        }
      }
    }
  }
}

/** Both directions are independent; the ordered response mapper can pull with one response already held. */
class ParallelRetirementTestTelemetry(system: ActorSystem) extends RetirementTestTelemetry(system) {
  import Http2ManagedRetirementSpec._

  private[http2] val responseInputEnded = Promise[Done]()

  override def client: BidiFlow[HttpRequest, HttpRequest, HttpResponse, HttpResponse, NotUsed] = {
    implicit val ec: ExecutionContext = system.dispatcher
    val responses = Flow[HttpResponse]
      .watchTermination { (_, ended) =>
        val _ = responseInputEnded.completeWith(ended)
        NotUsed
      }
      .mapAsync(2) { response =>
        response.attribute(responseGate) match {
          case Some(gate) =>
            val _ = gate.entered.trySuccess(Done)
            gate.permit.map(_ => response)
          case None => Future.successful(response)
        }
      }
    BidiFlow.fromFlows(Flow[HttpRequest], responses)
  }
}

class Http2DirectParallelTelemetryRetirementSpec extends PekkoSpecWithMaterializer(
      "pekko.http.http2-telemetry-class = org.apache.pekko.http.impl.engine.http2.ParallelRetirementTestTelemetry") {
  import Http2ManagedRetirementSpec._

  "Direct HTTP/2 retirement with asynchronous telemetry" should {
    "drain an earlier response held in parallel telemetry before reporting a local upload failure" in
    StreamTestKit.assertAllStagesStopped {
      val telemetry = Http2(system).telemetry.asInstanceOf[ParallelRetirementTestTelemetry]
      val frames = Http2FrameProbe()
      val fromPeer = TestPublisher.probe[ByteString]()
      val peer = new Http2FrameHpackSupport {
        override def frameProbeDelegate: Http2FrameProbe = frames
        override def sendBytes(bytes: ByteString): Unit = fromPeer.sendNext(bytes)
      }
      val transport = new ClientTransport {
        override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
            implicit actorSystem: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] =
          Flow.fromSinkAndSource(frames.sink, Source.fromPublisher(fromPeer)).mapMaterializedValue { _ =>
            Future.successful(Http.OutgoingConnection(new InetSocketAddress(0),
              InetSocketAddress.createUnresolved(host, port)))
          }
      }
      val settings = ClientConnectionSettings(system).withTransport(transport)
        .withIdleTimeout(Duration.Inf)
        .withStreamCancellationDelay(Duration.Zero)
        .mapHttp2Settings(_.withCompletionTimeout(30.seconds))
      val client = Http().connectionTo("example.test").withClientConnectionSettings(settings)
        .http2WithPriorKnowledgeAndRetirement()
        .addAttributes(Attributes(ClientStreamIds.Limit(3)))
      val ((requests, control), responses) = TestSource[HttpRequest]()
        .viaMat(client)(Keep.both)
        .toMat(TestSink[HttpResponse]())(Keep.both).run()
      val entered = Promise[Done]()
      val release = Promise[Done]()
      val token = ResponseGate(entered, release.future)
      val prefix = ByteString("ordinary upload")
      val uploadTail = Promise[ByteString]()
      val failure = new IllegalStateException("application stopped the upload")

      try {
        peer.expectBytes(Http2Protocol.ClientConnectionPreface)
        peer.expectSETTINGS()
        peer.sendFrame(SettingsFrame(Nil))
        peer.sendFrame(SettingsAckFrame(Nil))
        peer.expectSettingsAck()

        responses.request(1)
        requests.sendNext(HttpRequest(uri = "/healthy").addAttribute(responseGate, token))
        peer.expectDecodedResponseHEADERSPairs(1).toMap should contain(":method" -> "GET")
        val entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`,
          Source.single(prefix).concat(Source.future(uploadTail.future)))
        requests.sendNext(HttpRequest(HttpMethods.POST, "/upload", entity = entity))
        peer.expectDecodedResponseHEADERSPairs(3, endStream = false).toMap should contain(":method" -> "POST")
        peer.expectDATAFrame(3) shouldBe (false -> prefix)
        control.retirement.futureValue shouldBe Http2ClientConnection.StreamIdsExhausted

        peer.sendHEADERS(1, endStream = true,
          Seq(RawHeader(":status", "204"), RawHeader("x-retirement-result", "healthy")))
        entered.future.futureValue shouldBe Done
        EventFilter[IllegalStateException](pattern = "Substream 3 failed with .*", occurrences = 1).intercept {
          val _ = uploadTail.failure(failure)
          peer.expectRST_STREAM(3, Http2Protocol.ErrorCode.INTERNAL_ERROR)
        }
        peer.expectComplete()
        // The guard must close the provider's input normally: failing it would discard the pending mapAsync result.
        telemetry.responseInputEnded.future.futureValue shouldBe Done
        release.isCompleted shouldBe false

        release.success(Done)
        val earlier = responses.expectNext()
        earlier.status shouldBe StatusCodes.NoContent
        earlier.header("x-retirement-result").map(_.value) shouldBe Some("healthy")
        (earlier.attribute(responseGate).get eq token) shouldBe true
        responses.request(1)
        (responses.expectError() eq failure) shouldBe true
      } finally {
        release.trySuccess(Done)
        uploadTail.trySuccess(ByteString.empty)
        requests.sendComplete()
        responses.cancel()
        fromPeer.sendComplete()
        frames.plainDataProbe.cancel()
      }
    }
  }
}
