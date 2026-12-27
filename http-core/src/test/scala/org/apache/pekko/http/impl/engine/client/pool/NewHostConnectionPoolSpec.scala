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

package org.apache.pekko.http.impl.engine.client.pool

import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

import com.typesafe.config.Config

import org.apache.pekko
import pekko.actor.{ Cancellable, LightArrayRevolverScheduler }
import pekko.event.LoggingAdapter
import pekko.http.impl.engine.client.PoolFlow.{ RequestContext, ResponseContext }
import pekko.http.impl.util._
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpRequest, HttpResponse }
import pekko.http.scaladsl.settings.ConnectionPoolSettings
import pekko.stream.Materializer
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.testkit._
import pekko.util.ByteString

import scala.concurrent.{ Await, ExecutionContext, Future, Promise }
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.{ Failure, Success }
import scala.util.control.NoStackTrace

object NewHostConnectionPoolSpec {

  /** A delay no other part of the machinery schedules with, so that slot state timeouts can be told apart */
  val SlotStateTimeout = 7331.millis

  val slotStateTimeouts = new CopyOnWriteArrayList[Cancellable]

  /** Records the tasks scheduled for [[SlotStateTimeout]] so that a test can check whether they are cancelled */
  final class TrackingScheduler(config: Config, log: LoggingAdapter, threadFactory: ThreadFactory)
      extends LightArrayRevolverScheduler(config, log, threadFactory) {
    override def scheduleOnce(delay: FiniteDuration, runnable: Runnable)(
        implicit executor: ExecutionContext): Cancellable = {
      val cancellable = super.scheduleOnce(delay, runnable)
      if (delay == SlotStateTimeout) slotStateTimeouts.add(cancellable)
      cancellable
    }
  }
}

class NewHostConnectionPoolSpec extends PekkoSpecWithMaterializer(
      """
    pekko.scheduler.implementation = "org.apache.pekko.http.impl.engine.client.pool.NewHostConnectionPoolSpec$TrackingScheduler"
                                                                 """) {
  import NewHostConnectionPoolSpec._

  "The host connection pool" should {

    "cancel a pending slot state timeout when the pool is shut down" in {
      slotStateTimeouts.clear()

      val settings =
        ConnectionPoolSettings(system)
          .withMaxConnections(1)
          .withMinConnections(0)
          .withResponseEntitySubscriptionTimeout(SlotStateTimeout)

      val connectionRequests = TestSubscriber.probe[HttpRequest]()
      val connectionResponses = TestPublisher.probe[HttpResponse]()
      val connectionFlow =
        Flow.fromSinkAndSource(Sink.fromSubscriber(connectionRequests), Source.fromPublisher(connectionResponses))
          .mapMaterializedValue(_ => Future.successful(Http.OutgoingConnection(address, address)))

      val (requestsIn, responsesOut) =
        TestSource[RequestContext]()
          .via(NewHostConnectionPool(connectionFlow, settings, system.log))
          .toMat(TestSink[ResponseContext]())(Keep.both)
          .run()

      responsesOut.request(1)
      requestsIn.sendNext(RequestContext(HttpRequest(uri = "/"), Promise[HttpResponse](), 0))

      connectionRequests.requestNext()
      // a response whose entity is never subscribed to, which is what puts the slot on a state timeout
      connectionResponses.sendNext(
        HttpResponse(entity = HttpEntity.Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, Source.maybe[ByteString])))
      responsesOut.expectNext()

      awaitCond(slotStateTimeouts.size == 1)

      // tear the pool down while the slot is still waiting for that subscription
      responsesOut.cancel()

      awaitCond(slotStateTimeouts.asScala.forall(_.isCancelled))
    }

    "fail the requests that are not completed yet when its materializer is stopped" in {
      val settings =
        ConnectionPoolSettings(system)
          .withMaxConnections(3)
          .withMinConnections(0)
          // the last request must still wait for its retry when the pool stops
          .withMaxConnectionBackoff(10.minutes)
          .withBaseConnectionBackoff(5.minutes)

      val connectionAttempts = new AtomicInteger
      val connectionFlow =
        Flow[HttpRequest]
          .flatMapConcat { request =>
            if (request.uri.path.toString == "/streaming")
              Source.single(HttpResponse(entity =
                HttpEntity.CloseDelimited(ContentTypes.`application/octet-stream`, Source.maybe[ByteString])))
                .concat(Source.maybe[HttpResponse])
            else Source.maybe[HttpResponse]
          }
          .mapMaterializedValue { _ =>
            if (connectionAttempts.incrementAndGet() <= 2)
              Future.successful(Http.OutgoingConnection(address, address))
            else Future.failed(new RuntimeException("connection attempt failed") with NoStackTrace)
          }

      val poolMaterializer = Materializer(system)
      val (requestsIn, responsesOut) =
        TestSource[RequestContext]()
          .via(NewHostConnectionPool(connectionFlow, settings, system.log))
          .toMat(TestSink[ResponseContext]())(Keep.both)
          .run()(poolMaterializer)

      // the slots are shut down in order, so the one that still has a response entity must not prevent the others from
      // failing their requests
      requestsIn.sendNext(RequestContext(HttpRequest(uri = "/streaming"), Promise[HttpResponse](), 0))
      responsesOut.requestNext().response.isSuccess shouldBe true
      responsesOut.request(1)

      val inProgress = Promise[HttpResponse]()
      requestsIn.sendNext(RequestContext(HttpRequest(uri = "/in-progress"), inProgress, 0))

      val waitingForRetry = Promise[HttpResponse]()
      EventFilter.debug(pattern = "Request .* has 1 retries left, retrying", occurrences = 1).intercept {
        requestsIn.sendNext(RequestContext(HttpRequest(uri = "/waiting-for-retry"), waitingForRetry, 1))
      }

      poolMaterializer.shutdown()

      awaitAssert(
        Seq(inProgress, waitingForRetry).map(_.future.value.exists(_.isFailure)) shouldBe Seq(true, true),
        3.seconds.dilated)
    }

    "handle an exception while opening a connection like a failed connection attempt" in {
      val cause = new RuntimeException("cannot open connection") with NoStackTrace
      val connectionAttempts = new AtomicInteger
      val connectionFlow =
        Flow.fromSinkAndSource(Sink.ignore, Source.single(HttpResponse()).concat(Source.maybe[HttpResponse]))
          .mapMaterializedValue { _ =>
            if (connectionAttempts.incrementAndGet() <= 2) throw cause
            Future.successful(Http.OutgoingConnection(address, address))
          }

      val settings =
        ConnectionPoolSettings(system)
          .withMaxConnections(1)
          .withBaseConnectionBackoff(1.milli)
          .withMaxConnectionBackoff(2.millis)
      val (requestsIn, responsesOut) =
        TestSource[RequestContext]()
          .via(NewHostConnectionPool(connectionFlow, settings, system.log))
          .toMat(TestSink[ResponseContext]())(Keep.both)
          .run()

      // no retries left
      requestsIn.sendNext(RequestContext(HttpRequest(uri = "/1"), Promise[HttpResponse](), 0))
      val failed = responsesOut.requestNext()
      failed.rc.request.uri.path.toString shouldBe "/1"
      failed.response shouldBe Failure(cause)

      // succeeds with its last retry
      requestsIn.sendNext(RequestContext(HttpRequest(uri = "/2"), Promise[HttpResponse](), 1))
      val succeeded = responsesOut.requestNext()
      succeeded.rc.request.uri.path.toString shouldBe "/2"
      succeeded.response shouldBe Success(HttpResponse())
      connectionAttempts.get() shouldBe 3
    }
  }

  private def address = new InetSocketAddress("127.0.0.1", 1)
}
