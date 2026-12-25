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

import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.{ Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.{ Done, NotUsed }
import pekko.actor.{ ActorRef, ActorSystem }
import pekko.http.impl.engine.http2.client.PersistentConnection
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.{ ClientTransport, Http }
import pekko.http.scaladsl.model.{
  AttributeKey,
  ContentTypes,
  HttpEntity,
  HttpMethods,
  HttpRequest,
  HttpResponse,
  StatusCodes
}
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.{ Attributes, BidiShape, Inlet, Outlet, OverflowStrategy, QueueOfferResult, SystemMaterializer }
import pekko.stream.scaladsl.{ BidiFlow, Flow, Keep, Sink, Source, Tcp }
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.testkit.TestProbe
import pekko.util.ByteString

object Http2ManagedRetirementSpec {
  val consumed = AttributeKey[Promise[ByteString]]("retirement-input-consumed")
  val requestGate = AttributeKey[Future[Done]]("retirement-input-gate")
  private[http2] val connectionSignal =
    AttributeKey[Promise[Http2Demux.RequestAdmissionRetirement]]("retirement-connection-signal")
  val requestLaneObserver = AttributeKey[ActorRef]("retirement-request-lane-observer")
  val keepResponseLaneOnRequestCompletion = AttributeKey[Boolean]("retirement-keep-response-lane")
  val keepRequestLaneOnResponseCompletion = AttributeKey[Boolean]("retirement-keep-request-lane")
  case object RequestLaneCompleted
  final case class RequestLaneFailed(cause: Throwable)
  case object ResponseLaneCompleted
}

/** Test provider with real coupling, buffering, and optional request inspection. */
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
    BidiFlow.fromGraph(new CoupledRetirementTelemetry)
      .atop(BidiFlow.fromFlows(inspectRequests, Flow[HttpResponse]))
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
          request.attribute(connectionSignal).foreach { observation =>
            inheritedAttributes.get[Http2Demux.RequestAdmissionRetirement].foreach { signal =>
              val _ = observation.trySuccess(signal)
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

  /** A managed client whose connections can open a single stream. */
  protected def managed(
      binding: Http.ServerBinding, physicalConnections: AtomicInteger): Flow[HttpRequest, HttpResponse, NotUsed] = {
    val transport = new ClientTransport {
      override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
          implicit actorSystem: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] =
        ClientTransport.TCP.connectTo(host, port, settings)(actorSystem).mapMaterializedValue { connected =>
          val _ = physicalConnections.incrementAndGet()
          connected
        }
    }
    val clientSettings = ClientConnectionSettings(system).withTransport(transport)
      .mapHttp2Settings(_.withCompletionTimeout(30.seconds))
    val connection = Http().connectionTo("127.0.0.1").toPort(binding.localAddress.getPort)
      .withClientConnectionSettings(clientSettings)
      .http2WithPriorKnowledge()
      .addAttributes(Attributes(ClientStreamIds.Limit(1)))
    PersistentConnection.managedConnection(connection, clientSettings.http2Settings)
  }
}

class Http2ManagedRetirementSpec extends Http2ManagedRetirementSpecBase("") {
  "Managed HTTP/2 retirement" should {
    "send the waiting request on the replacement with built-in telemetry" in {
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
          .via(managed(binding, physicalConnections)).runWith(Sink.seq)
        handled.expectMsg(("/first", Some(1)))
        physicalConnections.get shouldBe 1
        firstResponse.success(HttpResponse(StatusCodes.Accepted))

        result.futureValue(timeout(6.seconds)).map(_.status) shouldBe Seq(StatusCodes.Accepted, StatusCodes.NoContent)
        handled.expectMsg(("/next", Some(1)))
        physicalConnections.get shouldBe 2
      } finally {
        firstResponse.trySuccess(HttpResponse(StatusCodes.NoContent))
        binding.terminate(1.second).futureValue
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
      val signal = Promise[Http2Demux.RequestAdmissionRetirement]()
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
        .via(managed(binding, physicalConnections))
        .toMat(TestSink[HttpResponse]())(Keep.both).run()
      try {
        responses.request(3)
        requests.offer(HttpRequest(uri = "/first")
          .addAttribute(requestGate, allowAdmission.future)
          .addAttribute(connectionSignal, signal)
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
        val retirement = signal.future.futureValue
        awaitCond(retirement.isRetired)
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
      val signal = Promise[Http2Demux.RequestAdmissionRetirement]()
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
        .via(managed(binding, physicalConnections))
        .toMat(TestSink[HttpResponse]())(Keep.both).run()
      try {
        responses.request(2)
        requests.sendNext(HttpRequest(uri = "/drain")
          .addAttribute(connectionSignal, signal)
          .addAttribute(requestLaneObserver, lane.ref)
          .addAttribute(keepResponseLaneOnRequestCompletion, true)
          .addAttribute(keepRequestLaneOnResponseCompletion, true))
        handled.expectMsg(("/drain", Some(1)))
        val retirement = signal.future.futureValue
        awaitCond(retirement.isRetired)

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
  }
}
