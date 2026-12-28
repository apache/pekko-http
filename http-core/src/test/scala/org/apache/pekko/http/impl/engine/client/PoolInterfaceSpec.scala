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

package org.apache.pekko.http.impl.engine.client

import org.apache.pekko
import pekko.http.impl.engine.client.PoolFlow.{ RequestContext, ResponseContext }
import pekko.http.impl.settings.{ ConnectionPoolSetup, HostConnectionPoolSetup }
import pekko.http.impl.util._
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpRequest, HttpResponse }
import pekko.http.scaladsl.settings.ConnectionPoolSettings
import pekko.stream.BufferOverflowException
import pekko.stream.scaladsl.{ Flow, Sink, Source }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.testkit._
import pekko.util.ByteString

import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration._
import scala.util.Success

class PoolInterfaceSpec extends PekkoSpecWithMaterializer {

  /** Rejects one request because the buffer is full, and then completes the request that was accepted. */
  class OverflowSetup(idleTimeout: FiniteDuration) {
    val settings =
      ConnectionPoolSettings(system).withMaxConnections(1).withMaxOpenRequests(1).withIdleTimeout(idleTimeout)
    val poolId = new PoolId(
      HostConnectionPoolSetup("127.0.0.1", 1, ConnectionPoolSetup(settings, log = system.log)),
      PoolId.newUniquePool())

    val requestsToPool = TestSubscriber.probe[RequestContext]()
    val responsesFromPool = TestPublisher.probe[ResponseContext]()
    val poolInterface =
      Flow.fromGraph(
        new PoolInterface.PoolInterfaceStage(poolId, Http().poolMaster, settings.maxOpenRequests, system.log))
        .join(Flow.fromSinkAndSource(Sink.fromSubscriber(requestsToPool), Source.fromPublisher(responsesFromPool)))
        .run()

    // the pool does not signal demand yet, so the first request fills the buffer and the second one is rejected
    val accepted, rejected = Promise[HttpResponse]()
    poolInterface.request(HttpRequest(uri = "/accepted"), accepted)
    poolInterface.request(HttpRequest(uri = "/rejected"), rejected)
    Await.result(rejected.future.failed, 3.seconds.dilated) shouldBe a[BufferOverflowException]

    responsesFromPool.sendNext(ResponseContext(requestsToPool.requestNext(), Success(HttpResponse())))
    Await.result(accepted.future, 3.seconds.dilated) shouldBe HttpResponse()
  }

  "The pool interface" should {

    "shut down after it has rejected a request because the buffer was full" in new OverflowSetup(1.hour) {
      Await.result(poolInterface.shutdown()(system.dispatcher), 3.seconds.dilated) shouldBe
      PoolInterface.ShutdownReason.ShutdownRequested
    }

    "stop when idle after it has rejected a request because the buffer was full" in
    new OverflowSetup(1.second.dilated) {
      Await.result(poolInterface.whenShutdown, 3.seconds.dilated) shouldBe PoolInterface.ShutdownReason.IdleTimeout
    }

    "fail requests that are still queued when the pool stops" in {
      val settings = ConnectionPoolSettings(system).withMaxConnections(1).withMaxOpenRequests(4)
      // nothing is ever dispatched to this endpoint, it only identifies the pool
      val poolId = new PoolId(
        HostConnectionPoolSetup("127.0.0.1", 1, ConnectionPoolSetup(settings, log = system.log)),
        PoolId.newUniquePool())

      val requestsToPool = TestSubscriber.probe[RequestContext]()
      val responsesFromPool = TestPublisher.probe[ResponseContext]()
      val poolInterface =
        Flow.fromGraph(
          new PoolInterface.PoolInterfaceStage(poolId, Http().poolMaster, settings.maxOpenRequests, system.log))
          .join(Flow.fromSinkAndSource(Sink.fromSubscriber(requestsToPool), Source.fromPublisher(responsesFromPool)))
          .run()

      // the pool never signals demand, so these requests only ever reach the interface's buffer
      val queuedRequests = Vector.fill(3)(Promise[HttpResponse]())
      queuedRequests.foreach(poolInterface.request(HttpRequest(uri = "/"), _))

      // the pool flow going away takes the interface with it
      responsesFromPool.sendComplete()
      requestsToPool.expectSubscriptionAndComplete()

      queuedRequests.foreach { responsePromise =>
        Await.result(responsePromise.future.failed, 3.seconds.dilated) shouldBe an[IllegalStateException]
      }
    }

    "keep running when a response arrives for a request that was already failed" in {
      val settings = ConnectionPoolSettings(system).withMaxConnections(1)
      val poolId = new PoolId(
        HostConnectionPoolSetup("127.0.0.1", 1, ConnectionPoolSetup(settings, log = system.log)),
        PoolId.newUniquePool())

      val requestsToPool = TestSubscriber.probe[RequestContext]()
      val responsesFromPool = TestPublisher.probe[ResponseContext]()
      val poolInterface =
        Flow.fromGraph(
          new PoolInterface.PoolInterfaceStage(poolId, Http().poolMaster, settings.maxOpenRequests, system.log))
          .join(Flow.fromSinkAndSource(Sink.fromSubscriber(requestsToPool), Source.fromPublisher(responsesFromPool)))
          .run()

      val failed = Promise[HttpResponse]()
      poolInterface.request(HttpRequest(uri = "/failed"), failed)
      val failedRequest = requestsToPool.requestNext()
      failed.failure(new IllegalStateException("slot was shut down"))
      val entitySource = TestPublisher.probe[ByteString]()
      responsesFromPool.sendNext(ResponseContext(failedRequest,
        Success(HttpResponse(entity = HttpEntity.CloseDelimited(ContentTypes.`application/octet-stream`,
          Source.fromPublisher(entitySource))))))
      // nobody is going to read the entity, so it is discarded and the request is not outstanding any more
      entitySource.sendComplete()

      val next = Promise[HttpResponse]()
      poolInterface.request(HttpRequest(uri = "/next"), next)
      responsesFromPool.sendNext(ResponseContext(requestsToPool.requestNext(), Success(HttpResponse())))
      Await.result(next.future, 3.seconds.dilated) shouldBe HttpResponse()

      Await.result(poolInterface.shutdown()(system.dispatcher), 3.seconds.dilated) shouldBe
      PoolInterface.ShutdownReason.ShutdownRequested
    }
  }
}
