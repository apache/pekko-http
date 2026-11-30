/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2020-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.scaladsl.server

import java.util.concurrent.Executors

import scala.annotation.nowarn
import scala.concurrent.duration.DurationInt
import scala.concurrent.{ Await, ExecutionContext, ExecutionContextExecutor, Future, Promise }

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.http.scaladsl.{ Http, ServerBuilder }
import pekko.http.scaladsl.model.{ HttpEntity, HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.server.Directives.{ complete, extractExecutionContext, extractMaterializer, onSuccess }
import pekko.stream.{ Materializer, SystemMaterializer }
import pekko.stream.scaladsl.Flow
import pekko.testkit.TestKit

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

@nowarn("msg=never used")
class RouteResultSpec extends AnyWordSpec with Matchers {
  "RouteResult" should {
    val route: Route = complete(StatusCodes.OK)
    "provide a conversion from Route to Flow when an ActorSystem is available" in {
      implicit val system = ActorSystem("RouteResultSpec1")

      val flow: Flow[HttpRequest, HttpResponse, Any] = route

      TestKit.shutdownActorSystem(system, verifySystemShutdown = true)
    }

    "provide a conversion from Route to Flow when an ActorSystem is implicitly available" in {
      implicit val system = ActorSystem("RouteResultSpec1")

      // In Pekko-Http 1.x this tested having an implicit Materializer in scope,
      // but that was deprecated with the suggestion to use the ActorSystem instead.
      val flow: Flow[HttpRequest, HttpResponse, Any] = route

      TestKit.shutdownActorSystem(system, verifySystemShutdown = true)
    }

    "provide a conversion from Route to Flow when both a Materializer and a system are implicitly  available" in {
      implicit val system = ActorSystem("RouteResultSpec1")
      // implemented with ??? so it produces an error when the materializer is selected over the system
      implicit def materializer: Materializer = ???

      val flow: Flow[HttpRequest, HttpResponse, Any] = route

      TestKit.shutdownActorSystem(system, verifySystemShutdown = true)
    }
  }

  "Route.toFunction with an execution context" should {
    "schedule route evaluation and asynchronous work on that context" in {
      implicit val system = ActorSystem("RouteFunctionExecutionContextSpec")
      val executor = Executors.newSingleThreadExecutor((task: Runnable) => new Thread(task, "scala-route-executor"))
      val ec = ExecutionContext.fromExecutor(executor)
      implicit val mat = SystemMaterializer(system).materializer
      try {
        val route = extractExecutionContext { observed =>
          (observed should be).theSameInstanceAs(ec)
          val entryThread = Thread.currentThread().getName
          onSuccess(Future(Thread.currentThread().getName)(observed)) { workThread =>
            complete(s"$entryThread/$workThread")
          }
        }
        val response = Await.result(Route.toFunction(route, ec)(system)(HttpRequest()), 5.seconds)
        response.status shouldBe StatusCodes.OK
        Await.result(response.entity.toStrict(5.seconds), 5.seconds).data.utf8String shouldBe
        "scala-route-executor/scala-route-executor"
      } finally {
        executor.shutdownNow()
        TestKit.shutdownActorSystem(system, verifySystemShutdown = true)
      }
    }
  }

  "Binding a Scala route" should {
    for ((method, viaFlow) <- List("bind" -> false, "bindFlow" -> true); configured <- List(false, true)) {
      val source = if (configured) "configured" else "system"
      s"use the $source materializer through $method" in {
        assertRouteMaterializer(configured = configured, expectConfigured = configured) {
          (builder, route, actorSystem) =>
            implicit val system: ActorSystem = actorSystem
            if (viaFlow) builder.bindFlow(route) else builder.bind(route)
        }
      }
    }

    "leave an explicitly converted Route.toFunction alone" in {
      assertRouteMaterializer(configured = true, expectConfigured = false) { (builder, route, actorSystem) =>
        builder.bind(Route.toFunction(route)(actorSystem))
      }
    }

    "retain the original graph and route materializer of a composed flow" in {
      assertRouteMaterializer(configured = true, expectConfigured = false, expectedBody = "decorated") {
        (builder, route, actorSystem) =>
          implicit val system: ActorSystem = actorSystem
          val converted: Flow[HttpRequest, HttpResponse, Any] = route
          // A composed graph can keep the attributes of the implicit conversion without being that conversion.
          val decorated = converted.map(_.withEntity(HttpEntity("decorated"))).withAttributes(converted.getAttributes)
          builder.bindFlow(decorated)
      }
    }
  }

  "Binding a server with a request executor" should {
    for (directRoute <- List(false, true)) {
      val handlerKind = if (directRoute) "direct route" else "raw request function"
      s"evaluate a $handlerKind on the selected HTTP/1.1 request executor" in {
        implicit val system: ActorSystem = ActorSystem("BoundRouteRequestExecutor")
        val threadName = "scala-binding-request-executor"
        val threads = Executors.newSingleThreadExecutor((task: Runnable) => new Thread(task, threadName))
        val requestExecutor = ExecutionContext.fromExecutor(threads)
        implicit val materializer: Materializer = SystemMaterializer(system).materializer
        val timeout = 5.seconds
        try {
          val http = Http()
          val builder = http.newServerAt("127.0.0.1", 0, requestExecutor).adaptSettings(_.withEnableHttp2(false))
          val binding = Await.result(
            if (directRoute) {
              val route: Route = extractExecutionContext { observed =>
                (observed should be).theSameInstanceAs(requestExecutor)
                complete(Thread.currentThread().getName)
              }
              builder.bind(route)
            } else
              builder.bind(_ => Future.successful(HttpResponse(entity = Thread.currentThread().getName))),
            timeout)
          try {
            val response = Await.result(
              http.singleRequest(HttpRequest(uri = s"http://127.0.0.1:${binding.localAddress.getPort}/")),
              timeout)
            response.status shouldBe StatusCodes.OK
            Await.result(response.entity.toStrict(timeout), timeout).data.utf8String shouldBe threadName
          } finally Await.result(binding.terminate(timeout), timeout)
        } finally {
          threads.shutdownNow()
          TestKit.shutdownActorSystem(system, verifySystemShutdown = true)
        }
      }
    }
  }

  private def assertRouteMaterializer(
      configured: Boolean,
      expectConfigured: Boolean,
      expectedBody: String = "route")(
      bind: (ServerBuilder, Route, ActorSystem) => Future[Http.ServerBinding]): Unit = {
    implicit val system: ActorSystem = ActorSystem("RouteMaterializerBinding")
    val timeout = 10.seconds
    val default = SystemMaterializer(system).materializer
    val custom = Option.when(configured)(Materializer.createMaterializer(system))
    try {
      val observed = Promise[(Materializer, ExecutionContextExecutor)]()
      val route: Route = extractMaterializer { materializer =>
        extractExecutionContext { dispatcher =>
          observed.trySuccess((materializer, dispatcher))
          complete("route")
        }
      }
      val http = Http()
      val base = http.newServerAt("127.0.0.1", 0).adaptSettings(_.withEnableHttp2(false))
      val builder = custom.fold(base)(base.withMaterializer)
      val binding = Await.result(bind(builder, route, system), timeout)
      try {
        val response = Await.result(
          http.singleRequest(HttpRequest(uri = s"http://127.0.0.1:${binding.localAddress.getPort}/")),
          timeout)
        val entity = Await.result(response.entity.toStrict(timeout)(default), timeout)
        response.status shouldBe StatusCodes.OK
        entity.data.utf8String shouldBe expectedBody
        val (materializer, dispatcher) = Await.result(observed.future, timeout)
        val expected = if (expectConfigured) custom.get else default
        (materializer should be).theSameInstanceAs(expected)
        (dispatcher should be).theSameInstanceAs(system.dispatcher)
      } finally Await.result(binding.terminate(timeout), timeout)
    } finally {
      custom.foreach(_.shutdown())
      TestKit.shutdownActorSystem(system, verifySystemShutdown = true)
    }
  }

}
