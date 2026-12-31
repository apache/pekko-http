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

package org.apache.pekko.http.scaladsl.server

import java.util.concurrent.{ CountDownLatch, Executors, RejectedExecutionException, TimeUnit }
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.{ Await, ExecutionContext, Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.ContextualRequestBinding
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ HttpMethods, HttpProtocols, HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.model.headers.Allow
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.{ ActorAttributes, Materializer }

class ContextualRouteBindingSpec extends PekkoSpecWithMaterializer {
  private val waitTimeout = 5.seconds

  private def bindAddress(materializer: Materializer) =
    Http().newServerAt("127.0.0.1", 0)
      .withSettings(ServerSettings(system).withEnableHttp2(false))
      .withMaterializer(materializer)

  private def contextualBindAddress(materializer: Materializer) =
    Http().newContextualServerAt("127.0.0.1", 0)
      .withSettings(ServerSettings(system).withEnableHttp2(false))
      .withMaterializer(materializer)

  private def sendRequest(binding: Http.ServerBinding, path: String = "/"): Future[HttpResponse] =
    Http().singleRequest(HttpRequest(uri = s"http://127.0.0.1:${binding.localAddress.getPort}$path"))

  private def responseBody(result: Future[HttpResponse]): String = {
    val response = Await.result(result, waitTimeout)
    response.status shouldBe StatusCodes.OK
    response.protocol shouldBe HttpProtocols.`HTTP/1.1`
    Await.result(response.entity.toStrict(waitTimeout), waitTimeout).data.utf8String
  }

  "A contextual route binding" should {
    "use the configured materializer and executor in both the initial route and its asynchronous work" in {
      val materializer = Materializer.createMaterializer(system)
      val threadName = "contextual-scala-route"
      val executor = ExecutionContext.fromExecutorService(
        Executors.newSingleThreadExecutor(runnable => new Thread(runnable, threadName)))

      try {
        val route: Route = context => {
          (context.materializer should be).theSameInstanceAs(materializer)
          (context.executionContext should be).theSameInstanceAs(executor)
          val entry = Thread.currentThread().getName
          Future {
            RouteResult.Complete(HttpResponse(entity = s"$entry/${Thread.currentThread().getName}"))
          }(context.executionContext)
        }
        val binding =
          Await.result(contextualBindAddress(materializer).bindWithHandlerFactory(executor,
            Route.handlerFactory(route)),
            waitTimeout)
        try responseBody(sendRequest(binding)) shouldBe s"$threadName/$threadName"
        finally Await.result(binding.terminate(waitTimeout), waitTimeout + 1.second)
      } finally {
        materializer.shutdown()
        executor.shutdownNow()
      }
    }

    "finish a health request on a separate binding while the business executor is occupied" in {
      val businessExecutor = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
      val managementThread = "contextual-health-route"
      val managementExecutor = ExecutionContext.fromExecutorService(
        Executors.newSingleThreadExecutor(task => new Thread(task, managementThread)))
      val releaseBusiness = new CountDownLatch(1)
      val businessEntered = Promise[Unit]()
      val healthEntered = Promise[Unit]()
      val releaseHealth = Promise[Unit]()
      var businessBinding: Option[Http.ServerBinding] = None
      var managementBinding: Option[Http.ServerBinding] = None

      try {
        val business = Await.result(bindAddress(materializer).bind { request =>
            request.uri.path.toString shouldBe "/business"
            Future {
              businessEntered.success(())
              if (!releaseBusiness.await(3L * waitTimeout.toMillis, TimeUnit.MILLISECONDS))
                throw new IllegalStateException("business worker was not released")
              HttpResponse(entity = "business")
            }(businessExecutor)
          }, waitTimeout)
        businessBinding = Some(business)

        val managementRoute: Route = context => {
          context.request.uri.path.toString shouldBe "/health"
          (context.executionContext should be).theSameInstanceAs(managementExecutor)
          Thread.currentThread().getName shouldBe managementThread
          val result = releaseHealth.future.map { _ =>
            RouteResult.Complete(HttpResponse(entity = s"healthy/${Thread.currentThread().getName}"))
          }(context.executionContext)
          healthEntered.success(())
          result
        }
        val management = Await.result(
          contextualBindAddress(materializer).bindWithHandlerFactory(managementExecutor,
            Route.handlerFactory(managementRoute)),
          waitTimeout)
        managementBinding = Some(management)

        val businessResponse = sendRequest(business, "/business")
        Await.result(businessEntered.future, waitTimeout)
        val queued = Future("queued")(businessExecutor)

        val healthResponse = sendRequest(management, "/health")
        Await.result(healthEntered.future, waitTimeout)
        releaseHealth.success(())
        responseBody(healthResponse) shouldBe s"healthy/$managementThread"
        businessResponse.isCompleted shouldBe false
        queued.isCompleted shouldBe false

        releaseBusiness.countDown()
        responseBody(businessResponse) shouldBe "business"
        Await.result(queued, waitTimeout) shouldBe "queued"
      } finally {
        releaseBusiness.countDown()
        releaseHealth.trySuccess(())
        try managementBinding.foreach(binding => Await.result(binding.terminate(waitTimeout), waitTimeout + 1.second))
        finally {
          try businessBinding.foreach(binding => Await.result(binding.terminate(waitTimeout), waitTimeout + 1.second))
          finally {
            managementExecutor.shutdownNow()
            businessExecutor.shutdownNow()
          }
        }
      }
    }

    "create its handler once and inherit the configured materializer's dispatcher in route callbacks" in {
      val dispatcherId = "pekko.actor.default-blocking-io-dispatcher"
      val expected = system.dispatchers.lookup(dispatcherId)
      val materializer = Materializer.createMaterializer(system, ActorAttributes.dispatcher(dispatcherId))
      try {
        val handlerCreations = new AtomicInteger
        val entered = Promise[Unit]()
        val release = Promise[Unit]()
        val route: Route = context => {
          (context.materializer should be).theSameInstanceAs(materializer)
          (context.executionContext should be).theSameInstanceAs(expected)
          val result = release.future.map { _ =>
            RouteResult.Complete(HttpResponse(entity = Thread.currentThread().getName))
          }(context.executionContext)
          entered.trySuccess(())
          result
        }
        val createHandler = Route.handlerFactory(route)
        val binding = Await.result(contextualBindAddress(materializer).bindWithHandlerFactory { context =>
            (context.executionContext should be).theSameInstanceAs(expected)
            handlerCreations.incrementAndGet()
            createHandler(context)
          }, waitTimeout)
        try {
          val first = sendRequest(binding)
          Await.result(entered.future, waitTimeout)
          release.success(())
          responseBody(first) should include("default-blocking-io-dispatcher")
          responseBody(sendRequest(binding)) should include("default-blocking-io-dispatcher")
          handlerCreations.get() shouldBe 1
        } finally {
          release.trySuccess(())
          Await.result(binding.terminate(waitTimeout), waitTimeout + 1.second)
        }
      } finally materializer.shutdown()
    }

    "honor ServerSettings.transparentHeadRequests for contextual route bindings" in {
      val materializer = Materializer.createMaterializer(system)
      val executor = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
      val route: Route = Directives.get {
        Directives.complete("report")
      }
      val baseSettings = ServerSettings(system).withEnableHttp2(false)

      def assertAllowedMethods(binding: Http.ServerBinding, expected: Seq[pekko.http.scaladsl.model.HttpMethod])
          : Unit = {
        val response = Await.result(
          Http().singleRequest(
            HttpRequest(method = HttpMethods.POST, uri = s"http://127.0.0.1:${binding.localAddress.getPort}/")),
          waitTimeout)
        Await.result(response.discardEntityBytes().future(), waitTimeout)
        response.status shouldBe StatusCodes.MethodNotAllowed
        response.header[Allow] shouldBe Some(Allow(expected))
      }

      try {
        val enabledExplicit = Await.result(
          contextualBindAddress(materializer)
            .withSettings(baseSettings.withTransparentHeadRequests(true))
            .bindWithHandlerFactory(executor, Route.handlerFactory(route)),
          waitTimeout)
        try {
          assertAllowedMethods(enabledExplicit, Seq(HttpMethods.GET, HttpMethods.HEAD))
          val headResponse = Await.result(
            Http().singleRequest(
              HttpRequest(
                method = HttpMethods.HEAD,
                uri = s"http://127.0.0.1:${enabledExplicit.localAddress.getPort}/")),
            waitTimeout)
          Await.result(headResponse.discardEntityBytes().future(), waitTimeout)
          headResponse.status shouldBe StatusCodes.OK
        } finally Await.result(enabledExplicit.terminate(waitTimeout), waitTimeout + 1.second)

        val disabledExplicit = Await.result(
          contextualBindAddress(materializer)
            .withSettings(baseSettings.withTransparentHeadRequests(false))
            .bindWithHandlerFactory(executor, Route.handlerFactory(route)),
          waitTimeout)
        try assertAllowedMethods(disabledExplicit, Seq(HttpMethods.GET))
        finally Await.result(disabledExplicit.terminate(waitTimeout), waitTimeout + 1.second)

        val enabledInherited = Await.result(
          contextualBindAddress(materializer)
            .withSettings(baseSettings.withTransparentHeadRequests(true))
            .bindWithHandlerFactory(Route.handlerFactory(route)),
          waitTimeout)
        try assertAllowedMethods(enabledInherited, Seq(HttpMethods.GET, HttpMethods.HEAD))
        finally Await.result(enabledInherited.terminate(waitTimeout), waitTimeout + 1.second)

        val detached = Route.toFunctionOn(route, materializer, executor)
        val enabledDetached = Await.result(
          bindAddress(materializer)
            .withSettings(baseSettings.withTransparentHeadRequests(true))
            .bind(detached),
          waitTimeout)
        try {
          val disabledDetached = Await.result(
            bindAddress(materializer)
              .withSettings(baseSettings.withTransparentHeadRequests(false))
              .bind(detached),
            waitTimeout)
          try {
            assertAllowedMethods(enabledDetached, Seq(HttpMethods.GET, HttpMethods.HEAD))
            assertAllowedMethods(disabledDetached, Seq(HttpMethods.GET))
          } finally Await.result(disabledDetached.terminate(waitTimeout), waitTimeout + 1.second)
        } finally Await.result(enabledDetached.terminate(waitTimeout), waitTimeout + 1.second)
      } finally {
        Await.result(Http().shutdownAllConnectionPools(), waitTimeout)
        executor.shutdownNow()
        materializer.shutdown()
      }
    }
  }

  "A standalone route handler" should {
    "use both explicit resources without a server builder" in {
      val materializer = Materializer.createMaterializer(system)
      val threadName = "detached-scala-route"
      val executor = ExecutionContext.fromExecutorService(
        Executors.newSingleThreadExecutor(task => new Thread(task, threadName)))
      val release = Promise[Unit]()
      try {
        val entered = Promise[String]()
        val route: Route = context => {
          (context.materializer should be).theSameInstanceAs(materializer)
          (context.executionContext should be).theSameInstanceAs(executor)
          val result = release.future.map { _ =>
            RouteResult.Complete(HttpResponse(entity = Thread.currentThread().getName))
          }(context.executionContext)
          entered.success(Thread.currentThread().getName)
          result
        }
        val handle = Route.toFunctionOn(route, materializer, executor)
        val result = handle(HttpRequest())
        Await.result(entered.future, waitTimeout) shouldBe threadName
        release.success(())
        Await.result(Await.result(result, waitTimeout).entity.toStrict(waitTimeout), waitTimeout)
          .data.utf8String shouldBe threadName
      } finally {
        release.trySuccess(())
        executor.shutdownNow()
        materializer.shutdown()
      }
    }
  }

  "Explicit contextual dispatch" should {
    "return a failed Future without invoking the handler if the executor rejects submission" in {
      val rejection = new RejectedExecutionException("rejected by test executor")
      val executor = ExecutionContext.fromExecutor(_ => throw rejection)
      val dispatch = ContextualRequestBinding.schedule(_ => fail("handler was not submitted"), executor)

      (Await.result(dispatch(HttpRequest()).failed, waitTimeout) should be).theSameInstanceAs(rejection)
    }

    "return a failed Future if the handler throws synchronously" in {
      val failure = new IllegalStateException("request handler failed")
      val dispatch = ContextualRequestBinding.schedule(_ => throw failure, ExecutionContext.parasitic)

      (Await.result(dispatch(HttpRequest()).failed, waitTimeout) should be).theSameInstanceAs(failure)
    }
  }
}
