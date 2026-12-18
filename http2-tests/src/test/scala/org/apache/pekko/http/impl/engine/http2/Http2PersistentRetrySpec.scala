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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ LinkedBlockingQueue, ThreadFactory, TimeUnit }

import scala.concurrent.{ Await, ExecutionContext, Future, Promise }
import scala.concurrent.duration._

import com.typesafe.config.Config

import org.apache.pekko
import pekko.Done
import pekko.actor.Cancellable
import pekko.event.LoggingAdapter
import pekko.http.impl.engine.http2.Http2Blueprint.{ ClientFailure, ClientResult }
import pekko.http.impl.engine.http2.client.PersistentConnection
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http.OutgoingConnection
import pekko.http.scaladsl.model.{ AttributeKey, HttpRequest, HttpResponse, RequestResponseAssociation, StatusCodes }
import pekko.http.scaladsl.settings.Http2ClientSettings
import pekko.stream.{ ActorAttributes, Attributes, Inlet, Outlet, SinkShape, SourceShape, StreamTcpException }
import pekko.stream.impl.fusing.GraphInterpreter
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source }
import pekko.stream.stage.{
  AsyncCallback,
  GraphStage,
  GraphStageLogic,
  GraphStageWithMaterializedValue,
  InHandler,
  OutHandler
}
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.scaladsl.StreamTestKit
import pekko.testkit.{ ExplicitlyTriggeredScheduler, TestProbe }

object Http2PersistentRetrySpec {
  private val baseBackoff = 1.second

  private final class HeldBackoff(val delay: FiniteDuration, task: Runnable) extends Cancellable {
    private var pending = true
    private var cancelled = false

    override def cancel(): Boolean = synchronized {
      if (pending) {
        pending = false
        cancelled = true
        true
      } else false
    }

    override def isCancelled: Boolean = synchronized(cancelled)

    def release(): Unit = {
      synchronized {
        require(pending, "Retry timer was already released or cancelled")
        pending = false
      }
      task.run()
    }
  }

  final class RetryScheduler(config: Config, log: LoggingAdapter, threadFactory: ThreadFactory)
      extends ExplicitlyTriggeredScheduler(config, log, threadFactory) {
    private val scheduledBackoffs = new LinkedBlockingQueue[FiniteDuration]()
    private val heldBackoffs = new LinkedBlockingQueue[HeldBackoff]()
    private var holdBackoffs = false
    private var owner: GraphInterpreter = null
    private var captured = List.empty[HeldBackoff]

    def withHeldBackoffs(test: => Unit): Unit = {
      synchronized {
        require(!holdBackoffs, "Retry timer capture already active")
        holdBackoffs = true
      }
      try test
      finally synchronized {
          holdBackoffs = false
          owner = null
          captured.foreach { timer =>
            val _ = timer.cancel()
          }
          captured = Nil
          heldBackoffs.clear()
        }
    }

    def captureForCurrentGraph(): Unit = synchronized {
      require(holdBackoffs && (owner eq null), "Retry timer capture must have one graph owner")
      owner = GraphInterpreter.currentInterpreter
    }

    def expectHeldBackoff(): (FiniteDuration, () => Unit) = {
      val timer = Option(heldBackoffs.poll(3, TimeUnit.SECONDS))
        .getOrElse(throw new AssertionError("Retry timer not captured"))
      (timer.delay, () => timer.release())
    }

    override def scheduleOnce(delay: FiniteDuration, runnable: Runnable)(
        implicit executor: ExecutionContext): Cancellable = {
      val held: Option[Cancellable] = synchronized {
        // Catch both windows, including an erroneous repeat of the first.
        // Match the outer interpreter itself, not other substream shells on the same actor.
        if (holdBackoffs && captured.size < 2 && delay >= baseBackoff && delay < baseBackoff * 4 &&
          (owner ne null) &&
          (GraphInterpreter.currentInterpreterOrNull eq owner)) {
          val timer = new HeldBackoff(delay, runnable)
          captured = timer :: captured
          val _ = heldBackoffs.add(timer)
          Some(timer)
        } else None
      }
      held.getOrElse {
        val cancellable = super.scheduleOnce(delay, runnable)
        if (delay >= baseBackoff && delay < baseBackoff * 2) scheduledBackoffs.add(delay)
        cancellable
      }
    }

    def expectBackoff(): FiniteDuration =
      Option(scheduledBackoffs.poll(3, TimeUnit.SECONDS)).getOrElse(throw new AssertionError("Retry not scheduled"))
  }
}

class Http2PersistentRetrySpec extends PekkoSpecWithMaterializer("""
    pekko.scheduler.implementation = "org.apache.pekko.http.impl.engine.http2.Http2PersistentRetrySpec$RetryScheduler"
  """) {
  import Http2PersistentRetrySpec._

  private val settings = Http2ClientSettings(system)
    .withBaseConnectionBackoff(Http2PersistentRetrySpec.baseBackoff)
    .withMaxConnectionBackoff(Http2PersistentRetrySpec.baseBackoff * 4)
    .withMaxPersistentAttempts(2)

  private class Setup {
    val input = TestPublisher.probe[HttpRequest]()
    val output = TestSubscriber.probe[HttpResponse]()
    private val endpoint = new InetSocketAddress("localhost", 12345)
    private val attempts = TestProbe()
    private val dispatched = TestProbe()

    // Use an application-level transport stub; request/response association must survive the trip.
    private val flow = Flow[HttpRequest]
      .map { request =>
        dispatched.ref ! request.uri
        HttpResponse().withAttributes(request.attributes)
      }
      .mapMaterializedValue { _ =>
        val establishment = Promise[OutgoingConnection]()
        attempts.ref ! establishment
        establishment.future
      }
    Source.fromPublisher(input)
      .via(PersistentConnection.managedConnection(flow, settings))
      .runWith(Sink.fromSubscriber(output))

    def nextAttempt(): Promise[OutgoingConnection] =
      attempts.expectMsgType[Promise[OutgoingConnection]]

    def establish(attempt: Promise[OutgoingConnection]): Unit = {
      attempt.success(OutgoingConnection(endpoint, endpoint))
      ()
    }

    def start(request: HttpRequest): Promise[OutgoingConnection] = {
      output.request(2)
      input.sendNext(request)
      nextAttempt()
    }

    def expectOnlyOneResponseTo(request: HttpRequest): Unit = {
      dispatched.expectMsg(request.uri)
      output.expectNext() shouldBe HttpResponse()
      output.expectComplete()
    }
  }

  private final class TestContext extends RequestResponseAssociation
  private val testContextKey = AttributeKey[TestContext]("test-http2-result-context")

  private class ResultSetup {
    val input = TestPublisher.probe[HttpRequest]()
    val output = TestSubscriber.probe[ClientResult]()
    val sent = TestSubscriber.probe[HttpRequest]()
    val returned = TestPublisher.probe[ClientResult]()
    val connections = new AtomicInteger
    val firstContext = new TestContext
    val secondContext = new TestContext
    private val endpoint = new InetSocketAddress("localhost", 12345)

    // This is a transport substitute; the managed client stage and its correlation rules are real.
    private val transport = Flow.fromSinkAndSource(Sink.fromSubscriber(sent), Source.fromPublisher(returned))
      .mapMaterializedValue { _ =>
        val _ = connections.incrementAndGet()
        Future.successful(OutgoingConnection(endpoint, endpoint))
      }

    Source.fromPublisher(input)
      .via(PersistentConnection.managedConnectionWithResult(transport, settings))
      .runWith(Sink.fromSubscriber(output))

    def dispatchTwo(): (HttpRequest, HttpRequest) = {
      input.sendNext(HttpRequest(uri = "/one").addAttribute(testContextKey, firstContext))
      sent.request(2)
      val first = sent.expectNext()
      input.sendNext(HttpRequest(uri = "/two").addAttribute(testContextKey, secondContext))
      (first, sent.expectNext())
    }
  }

  private final class DemandControlledRequests(pulls: TestProbe)
      extends GraphStageWithMaterializedValue[SourceShape[HttpRequest], AsyncCallback[Option[HttpRequest]]] {
    private val out = Outlet[HttpRequest]("DemandControlledRequests.out")
    override val shape: SourceShape[HttpRequest] = SourceShape(out)

    override def createLogicAndMaterializedValue(
        inheritedAttributes: Attributes): (GraphStageLogic, AsyncCallback[Option[HttpRequest]]) = {
      final class Logic extends GraphStageLogic(shape) with OutHandler {
        val submit = getAsyncCallback[Option[HttpRequest]] {
          case Some(request) => push(out, request)
          case None          => complete(out)
        }

        setHandler(out, this)
        override def onPull(): Unit = pulls.ref ! Done
      }

      val logic = new Logic
      (logic, logic.submit)
    }
  }

  private final class ResponseControl(val end: AsyncCallback[Option[Throwable]], val demand: Future[Done])

  private final class EndControlledResponses
      extends GraphStageWithMaterializedValue[SourceShape[ClientResult], ResponseControl] {
    private val out = Outlet[ClientResult]("EndControlledResponses.out")
    override val shape: SourceShape[ClientResult] = SourceShape(out)

    override def createLogicAndMaterializedValue(
        inheritedAttributes: Attributes): (GraphStageLogic, ResponseControl) = {
      val demanded = Promise[Done]()
      final class Logic extends GraphStageLogic(shape) with OutHandler {
        val end = getAsyncCallback[Option[Throwable]] {
          case Some(cause) => fail(out, cause)
          case None        => complete(out)
        }

        setHandler(out, this)
        override def onPull(): Unit = {
          val _ = demanded.trySuccess(Done)
        }
      }

      val logic = new Logic
      (logic, new ResponseControl(logic.end, demanded.future))
    }
  }

  "A result-aware persistent HTTP/2 connection" should {
    "emit the matching failure and keep a different request on the same connection" in
    StreamTestKit.assertAllStagesStopped {
      val setup = new ResultSetup
      setup.output.request(2)
      val (first, second) = setup.dispatchTwo()
      setup.input.sendComplete()
      val failure = new IllegalStateException("test transport could not finish the first request")

      setup.returned.sendNext(Left(ClientFailure(failure, first.attributes)))
      setup.output.expectNext() match {
        case Left(result) =>
          result.cause shouldBe failure
          result.correlationAttributes.get(testContextKey) shouldBe Some(setup.firstContext)
        case Right(response) => fail(s"Unexpected successful response: $response")
      }

      setup.returned.sendNext(Right(HttpResponse(StatusCodes.Accepted).withAttributes(second.attributes)))
      setup.output.expectNext() match {
        case Right(response) =>
          response.status shouldBe StatusCodes.Accepted
          response.attribute(testContextKey) shouldBe Some(setup.secondContext)
        case Left(result) => fail(s"Unexpected failed request: ${result.cause}")
      }
      setup.returned.sendComplete()
      setup.output.expectComplete()
      setup.connections.get() shouldBe 1
    }

    "emit a still-pending request failure on demand after one response and connection closure" in
    StreamTestKit.assertAllStagesStopped {
      val setup = new ResultSetup
      setup.output.request(1)
      val (first, _) = setup.dispatchTwo()

      setup.returned.sendNext(Right(HttpResponse(StatusCodes.Accepted).withAttributes(first.attributes)))
      setup.output.expectNext() match {
        case Right(response) =>
          response.status shouldBe StatusCodes.Accepted
          response.attribute(testContextKey) shouldBe Some(setup.firstContext)
        case Left(result) => fail(s"Unexpected failed request: ${result.cause}")
      }
      setup.returned.sendComplete()

      // The managed stage has now observed physical closure while the result outlet has no demand.
      setup.sent.expectError()
      setup.input.sendComplete()
      setup.output.request(1)
      setup.output.expectNext() match {
        case Left(result) =>
          result.cause shouldBe a[StreamTcpException]
          result.correlationAttributes.get(testContextKey) shouldBe Some(setup.secondContext)
        case Right(response) => fail(s"Unexpected successful response: $response")
      }
      setup.output.expectComplete()
      setup.connections.get() shouldBe 1
    }

    "dispatch the buffered request after its application source completes on an established connection" in
    StreamTestKit.assertAllStagesStopped {
      val requestPulls = TestProbe()
      val responseDemand = Promise[Done]()
      val sent = TestSubscriber.probe[HttpRequest]()
      val returned = TestPublisher.probe[ClientResult]()
      val output = TestSubscriber.probe[ClientResult]()
      val context = new TestContext
      val materializations = new AtomicInteger
      val endpoint = InetSocketAddress.createUnresolved("in-process.invalid", 0)

      val responseSource = Source.lazySource(() => {
        // Connected issues the first response-lane pull; Connecting cannot trigger this callback.
        val _ = responseDemand.trySuccess(Done)
        Source.fromPublisher(returned)
      })
      val transport = Flow.fromSinkAndSource(Sink.fromSubscriber(sent), responseSource)
        .mapMaterializedValue { _ =>
          val _ = materializations.incrementAndGet()
          Future.successful(OutgoingConnection(endpoint, endpoint))
        }
      val requests = Source.fromGraph(new DemandControlledRequests(requestPulls))
        .via(PersistentConnection.managedConnectionWithResult(transport, settings))
        .to(Sink.fromSubscriber(output))
        .run()

      try {
        output.request(1)
        requestPulls.expectMsg(Done)
        val request = HttpRequest(uri = "/complete-while-parked").addAttribute(testContextKey, context)
        Await.result(requests.invokeWithFeedback(Some(request)), 3.seconds) shouldBe Done
        Await.result(responseDemand.future, 3.seconds) shouldBe Done

        // The app source and managed stage are fused: the EOF callback queues completion in that
        // interpreter before the separate request-lane demand can be handled there.
        Await.result(requests.invokeWithFeedback(None), 3.seconds) shouldBe Done
        sent.request(1)
        val dispatched = sent.expectNext()
        dispatched.uri.toString shouldBe "/complete-while-parked"
        dispatched.attribute(testContextKey) shouldBe Some(context)
        sent.expectComplete()

        returned.sendNext(Right(HttpResponse(StatusCodes.Accepted).withAttributes(dispatched.attributes)))
        output.expectNext() match {
          case Right(response) =>
            response.status shouldBe StatusCodes.Accepted
            response.attribute(testContextKey) shouldBe Some(context)
          case Left(result) => fail(s"Unexpected failed request: ${result.cause}")
        }
        returned.sendComplete()
        output.expectComplete()
        materializations.get() shouldBe 1
      } finally {
        val _ = output.cancel()
      }
    }

    def verifyWaitingAttemptBudget(backoffScheduler: Option[RetryScheduler]): Unit = {
      final case class Attempt(establishment: Promise[OutgoingConnection], response: ResponseControl)

      val requestPulls = TestProbe()
      val attempts = TestProbe()
      val output = TestSubscriber.probe[ClientResult]()
      val context = new TestContext
      val materializations = new AtomicInteger
      val endpoint = InetSocketAddress.createUnresolved("in-process.invalid", 0)
      val address = OutgoingConnection(endpoint, endpoint)
      val observedRequests = new AtomicInteger
      val attemptLimit = if (backoffScheduler.isDefined) 3 else 2
      val boundedSettings = settings.withMaxPersistentAttempts(attemptLimit)
      val retrySettings =
        if (backoffScheduler.isDefined) boundedSettings else boundedSettings.withBaseConnectionBackoff(Duration.Zero)

      val noRequestDemand = Sink.fromGraph(new GraphStage[SinkShape[HttpRequest]] {
        private val in = Inlet[HttpRequest]("NoRequestDemand.in")
        override val shape: SinkShape[HttpRequest] = SinkShape(in)
        override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
          new GraphStageLogic(shape) with InHandler {
            setHandler(in, this)
            override def onPush(): Unit = {
              val _ = observedRequests.incrementAndGet()
              failStage(new IllegalStateException("Request was not demanded"))
            }
          }
      })
      val transport =
        Flow.fromSinkAndSourceMat(noRequestDemand, Source.fromGraph(new EndControlledResponses))(Keep.right)
          .mapMaterializedValue { response =>
            val establishment = Promise[OutgoingConnection]()
            val _ = materializations.incrementAndGet()
            attempts.ref ! Attempt(establishment, response)
            establishment.future
          }
      val input = Source.fromGraph(new DemandControlledRequests(requestPulls))
      val selected = backoffScheduler.fold(input) { scheduler =>
        input.map { request =>
          // Select the fused outer interpreter before the managed stage sees the request.
          scheduler.captureForCurrentGraph()
          request
        }
      }
      val requests = selected
        .via(PersistentConnection.managedConnectionWithResult(transport, retrySettings))
        .to(Sink.fromSubscriber(output))
        .addAttributes(ActorAttributes.syncProcessingLimit(128))
        .run()

      def releaseBackoff(scheduler: RetryScheduler, lower: FiniteDuration, upper: FiniteDuration): Unit = {
        val (delay, release) = scheduler.expectHeldBackoff()
        assert(delay >= lower && delay < upper, s"Retry backoff $delay was not in [$lower, $upper)")
        release()
      }

      def closeEstablished(attempt: Attempt, cause: Throwable): Unit = {
        val _ = attempt.establishment.success(address)
        // Only the established managed stage asks its fused response source for an element.
        Await.result(attempt.response.demand, 3.seconds) shouldBe Done
        val _ = Await.result(attempt.response.end.invokeWithFeedback(Some(cause)), 3.seconds) shouldBe Done
      }

      try {
        output.request(1)
        requestPulls.expectMsg(Done)
        val request = HttpRequest(uri = "/one-attempt-budget").addAttribute(testContextKey, context)
        Await.result(requests.invokeWithFeedback(Some(request)), 3.seconds) shouldBe Done

        val early = attempts.expectMsgType[Attempt]
        // The fused response terminal queues the parent's close on the same actor before
        // establishment is sent from this test thread after callback feedback.
        Await.result(early.response.end.invokeWithFeedback(None), 3.seconds) shouldBe Done
        val _ = early.establishment.success(address)

        backoffScheduler.foreach(releaseBackoff(_, 1.second, 2.seconds))
        val late = attempts.expectMsgType[Attempt]
        early.response.demand.isCompleted shouldBe false
        val last = backoffScheduler match {
          case None            => late
          case Some(scheduler) =>
            closeEstablished(late, new IllegalStateException("The intermediate local response source stopped"))
            releaseBackoff(scheduler, 2.seconds, 4.seconds)
            attempts.expectMsgType[Attempt]
        }
        val localFailure = new IllegalStateException("The local response source stopped")
        closeEstablished(last, localFailure)

        val exhausted = output.expectNext() match {
          case Left(result) =>
            result.correlationAttributes.get(testContextKey) shouldBe Some(context)
            result.cause
          case Right(response) => fail(s"Unexpected successful response: $response")
        }
        assert(exhausted.getCause eq localFailure)
        assert(output.expectError() eq exhausted)
        materializations.get() shouldBe attemptLimit
        observedRequests.get() shouldBe 0
        ()
      } finally {
        val _ = output.cancel()
      }
    }

    "exhaust one waiting request's attempt budget across early and established connection closures" in
    StreamTestKit.assertAllStagesStopped {
      verifyWaitingAttemptBudget(None)
    }

    "retain nonzero retry backoff for a waiting request across early and established connection closures" in
    StreamTestKit.assertAllStagesStopped {
      val scheduler = system.scheduler.asInstanceOf[RetryScheduler]
      scheduler.withHeldBackoffs {
        verifyWaitingAttemptBudget(Some(scheduler))
      }
    }

    "not use an attempt if the server retires a connection before it takes the waiting request" in
    StreamTestKit.assertAllStagesStopped {
      val endpoint = InetSocketAddress.createUnresolved("in-process.invalid", 0)
      val materializations = new AtomicInteger
      // Never asks for the request. Only an established managed connection asks for a response.
      def retiringConnection(signal: Http2Demux.RequestAdmissionRetirement): Flow[HttpRequest, ClientResult, Any] =
        Flow.fromSinkAndSource(Sink.never,
          Source.lazySource { () =>
            signal.retire()
            Source.empty[ClientResult]
          })
      val transport = Flow.fromMaterializer { (_, attributes) =>
        if (materializations.incrementAndGet() == 1)
          retiringConnection(attributes.get[Http2Demux.RequestAdmissionRetirement].get)
        else Flow[HttpRequest].map[ClientResult](request => Right(HttpResponse().withAttributes(request.attributes)))
      }.mapMaterializedValue(_ => Future.successful(OutgoingConnection(endpoint, endpoint)))
      val context = new TestContext

      // With a single attempt, counting the retired connection would fail the request.
      val result = Source.single(HttpRequest(uri = "/waiting").addAttribute(testContextKey, context))
        .via(PersistentConnection.managedConnectionWithResult(transport, settings.withMaxPersistentAttempts(1)))
        .runWith(Sink.head)

      Await.result(result, 3.seconds) match {
        case Right(response) => response.attribute(testContextKey) shouldBe Some(context)
        case Left(failure)   => fail(s"Unexpected failed request: ${failure.cause}")
      }
      materializations.get() shouldBe 2
    }

    "park a late request until downstream asks again after a connection-loss result" in
    StreamTestKit.assertAllStagesStopped {
      val pulls = TestProbe()
      val attempts = TestProbe()
      val materializations = new AtomicInteger
      val endpoint = new InetSocketAddress("localhost", 12345)
      val firstContext = new TestContext
      val nextContext = new TestContext
      val output = TestSubscriber.probe[ClientResult]()

      val transport = Flow.fromMaterializer { (_, _) =>
        val sent = TestSubscriber.probe[HttpRequest]()
        val returned = TestPublisher.probe[ClientResult]()
        attempts.ref ! (sent -> returned)
        Flow.fromSinkAndSource(Sink.fromSubscriber(sent), Source.fromPublisher(returned))
          .mapMaterializedValue(_ => OutgoingConnection(endpoint, endpoint))
      }.mapMaterializedValue { connection =>
        // Count actual materialization, before the transport's probes are ready.
        val _ = materializations.incrementAndGet()
        connection
      }

      val requests = Source.fromGraph(new DemandControlledRequests(pulls))
        .via(PersistentConnection.managedConnectionWithResult(transport, settings))
        .to(Sink.fromSubscriber(output))
        .run()

      def submit(request: Option[HttpRequest]): Unit = {
        val _ = Await.result(requests.invokeWithFeedback(request), 3.seconds)
      }

      try {
        output.request(1)
        pulls.expectMsg(Done)
        submit(Some(HttpRequest(uri = "/first").addAttribute(testContextKey, firstContext)))
        val (firstSent, firstReturned) = attempts
          .expectMsgType[(TestSubscriber.Probe[HttpRequest], TestPublisher.Probe[ClientResult])]
        firstSent.request(2)
        firstSent.expectNext().uri.toString shouldBe "/first"
        pulls.expectMsg(Done)

        firstReturned.sendComplete()
        firstSent.expectError()
        output.expectNext() match {
          case Left(result) =>
            result.cause shouldBe a[StreamTcpException]
            result.correlationAttributes.get(testContextKey) shouldBe Some(firstContext)
          case Right(response) => fail(s"Unexpected successful response: $response")
        }

        submit(Some(HttpRequest(uri = "/late").addAttribute(testContextKey, nextContext)))
        // This separate callback runs on the same fused interpreter after the request push.
        submit(None)
        materializations.get() shouldBe 1

        output.request(1)
        val (nextSent, nextReturned) = attempts
          .expectMsgType[(TestSubscriber.Probe[HttpRequest], TestPublisher.Probe[ClientResult])]
        nextSent.request(1)
        val late = nextSent.expectNext()
        late.uri.toString shouldBe "/late"
        nextSent.expectComplete()
        nextReturned.sendNext(Right(HttpResponse(StatusCodes.Accepted).withAttributes(late.attributes)))
        output.expectNext() match {
          case Right(response) =>
            response.status shouldBe StatusCodes.Accepted
            response.attribute(testContextKey) shouldBe Some(nextContext)
          case Left(result) => fail(s"Unexpected failed request: ${result.cause}")
        }
        nextReturned.sendComplete()
        output.expectComplete()
        materializations.get() shouldBe 2
      } finally {
        val _ = output.cancel()
      }
    }
  }

  "A persistent HTTP/2 connection" should {
    "dispatch the final buffered request when its source completes during the first connection attempt" in
    StreamTestKit.assertAllStagesStopped {
      val setup = new Setup
      val request = HttpRequest(uri = "/while-connecting")
      val attempt = setup.start(request)
      setup.input.sendComplete()
      setup.output.expectNoMessage(100.millis)
      setup.establish(attempt)
      setup.expectOnlyOneResponseTo(request)
    }

    "dispatch the final buffered request when its source completes during retry backoff" in
    StreamTestKit.assertAllStagesStopped {
      val setup = new Setup
      val request = HttpRequest(uri = "/during-backoff")
      val attempt = setup.start(request)
      val scheduler = system.scheduler.asInstanceOf[RetryScheduler]
      attempt.failure(new StreamTcpException("test connection attempt did not establish"))
      val delay = scheduler.expectBackoff()
      setup.input.sendComplete()
      setup.output.expectNoMessage(100.millis)
      scheduler.timePasses(delay)
      setup.establish(setup.nextAttempt())
      setup.expectOnlyOneResponseTo(request)
    }
  }
}
