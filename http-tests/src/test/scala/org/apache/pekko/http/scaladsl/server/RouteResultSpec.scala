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
import scala.concurrent.{ Await, ExecutionContext, Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.http.scaladsl.{ Http, ServerBuilder }
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.server.Directives.{ complete, extractExecutionContext, extractMaterializer, onSuccess }
import pekko.stream.{ Attributes, Materializer, SystemMaterializer }
import pekko.stream.scaladsl.{ Flow, Source }
import pekko.testkit.TestKit
import pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

object RouteResultSpec {
  private final class BindingMaterializerMarker extends Attributes.Attribute
}

@nowarn("msg=never used")
class RouteResultSpec extends AnyWordSpec with Matchers {
  import RouteResultSpec.BindingMaterializerMarker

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

  "Route.bindWithMaterializer" should {
    "use the explicit materializer for the binding and route context" in {
      withBindingMaterializer { (actorSystem, materializer, marker) =>
        implicit val system: ActorSystem = actorSystem
        val builder = http1Builder
        assertBoundMaterializers(materializer, marker) { route =>
          Route.bindWithMaterializer(builder, route, materializer)
        }
      }
    }

    "leave implicit and explicit route conversions on the system materializer" in {
      withBindingMaterializer { (actorSystem, materializer, marker) =>
        implicit val system: ActorSystem = actorSystem
        val builder = http1Builder.withMaterializer(materializer)
        val default = SystemMaterializer(system).materializer

        assertBoundMaterializers(default, marker)(route => builder.bind(route))
        assertBoundMaterializers(default, marker)(route => builder.bind(Route.toFunction(route)))
        assertBoundMaterializers(default, marker)(route => builder.bindFlow(route))
        assertBoundMaterializers(default, marker)(route => builder.bindFlow(Route.toFlow(route)))
      }
    }
  }

  private def http1Builder(implicit system: ActorSystem): ServerBuilder =
    Http().newServerAt("127.0.0.1", 0).adaptSettings(_.withEnableHttp2(false))

  private def withBindingMaterializer(
      test: (ActorSystem, Materializer, BindingMaterializerMarker) => Unit): Unit = {
    val system = ActorSystem("RouteMaterializerBinding")
    val marker = new BindingMaterializerMarker
    try {
      val materializer = Materializer.createMaterializer(system, Attributes(marker))
      try test(system, materializer, marker)
      finally materializer.shutdown()
    } finally TestKit.shutdownActorSystem(system, verifySystemShutdown = true)
  }

  private def assertBoundMaterializers(expectedRoute: Materializer, marker: BindingMaterializerMarker)(
      bind: Route => Future[Http.ServerBinding])(implicit system: ActorSystem): Unit = {
    val routeMaterializer = Promise[Materializer]()
    val bindingMarker = Promise[Option[BindingMaterializerMarker]]()
    // The transport materializes this source when rendering the streaming response, not in the route.
    val body = Source.fromMaterializer { (_, attributes) =>
      val _ = bindingMarker.trySuccess(attributes.get[BindingMaterializerMarker])
      Source.single(ByteString("ok"))
    }
    val route: Route = extractMaterializer { materializer =>
      val _ = routeMaterializer.trySuccess(materializer)
      complete(HttpResponse(entity = HttpEntity.Default(ContentTypes.`text/plain(UTF-8)`, 2L, body)))
    }
    val timeout = 10.seconds
    val binding = Await.result(bind(route), timeout)
    try {
      val request = HttpRequest(uri = s"http://127.0.0.1:${binding.localAddress.getPort}/")
      val response = Await.result(Http().singleRequest(request), timeout)
      val entity = Await.result(response.entity.toStrict(timeout)(SystemMaterializer(system).materializer), timeout)
      response.status shouldBe StatusCodes.OK
      entity.data shouldBe ByteString("ok")
      Await.result(bindingMarker.future, timeout) shouldBe Some(marker)
      (Await.result(routeMaterializer.future, timeout) should be).theSameInstanceAs(expectedRoute)
    } finally {
      val _ = Await.result(binding.terminate(3.seconds), timeout)
    }
  }
}
