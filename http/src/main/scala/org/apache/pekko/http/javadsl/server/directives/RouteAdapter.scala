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

package org.apache.pekko.http.javadsl.server.directives

import java.util.concurrent.CompletionStage

import scala.concurrent.{ ExecutionContextExecutor, Future }
import scala.jdk.FutureConverters._

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.{ ActorSystem, ClassicActorSystemProvider }
import pekko.annotation.InternalApi
import pekko.http.javadsl.ExecutorAwareHandlerProvider
import pekko.http.impl.util.JavaMapping.Implicits._
import pekko.http.javadsl.MaterializerAwareHandlerProvider
import pekko.http.javadsl.model.HttpRequest
import pekko.http.javadsl.model.HttpResponse
import pekko.http.javadsl.server.{ ExceptionHandler, RejectionHandler, Route }
import pekko.http.scaladsl
import pekko.http.scaladsl.ServerBuilder.BindingAwareHandler
import pekko.http.scaladsl.server.RouteConcatenation._
import pekko.japi.function.Function
import pekko.stream.{ javadsl, Materializer, SystemMaterializer }
import pekko.stream.scaladsl.Flow

/** INTERNAL API */
@InternalApi
final class RouteAdapter(val delegate: pekko.http.scaladsl.server.Route)
    extends Route with ExecutorAwareHandlerProvider {

  override def flow(system: ActorSystem, materializer: Materializer): javadsl.Flow[HttpRequest, HttpResponse, NotUsed] =
    scalaFlow(system, materializer).asJava

  override def handler(system: ClassicActorSystemProvider): Function[HttpRequest, CompletionStage[HttpResponse]] =
    handlerWithMaterializer(system, SystemMaterializer(system).materializer)

  override def handlerWithMaterializer(
      system: ClassicActorSystemProvider,
      materializer: Materializer): Function[HttpRequest, CompletionStage[HttpResponse]] =
    adaptHandler(scaladsl.server.Route.toRouteHandler(delegate, materializer)(system))

  override def handlerWithRequestExecutor(
      system: ClassicActorSystemProvider, materializer: Materializer,
      executor: ExecutionContextExecutor): Function[HttpRequest, CompletionStage[HttpResponse]] =
    adaptHandler(scaladsl.server.Route.toRouteHandler(delegate, materializer, executor)(system))

  private def adaptHandler(scalaHandler: scaladsl.server.Route.RouteHandler)
      : Function[HttpRequest, CompletionStage[HttpResponse]] =
    new Function[HttpRequest, CompletionStage[HttpResponse]] with BindingAwareHandler {
      override def forBinding(settings: scaladsl.settings.ServerSettings): scaladsl.server.Route.RouteHandler =
        scalaHandler.forBinding(settings)

      override def apply(request: HttpRequest): CompletionStage[HttpResponse] =
        (scalaHandler(request.asScala): Future[HttpResponse]).asJava
    }

  private def scalaFlow(system: ActorSystem, materializer: Materializer): Flow[HttpRequest, HttpResponse, NotUsed] = {
    val scalaFunction = scaladsl.server.Route.toFunction(delegate, materializer)(system)
    Flow[HttpRequest].mapAsync(1)(request => scalaFunction(request.asScala)).map(_.asJava)
  }

  override def orElse(alternative: Route): Route =
    alternative match {
      case adapt: RouteAdapter =>
        RouteAdapter(delegate ~ adapt.delegate)
    }

  override def seal(): Route = RouteAdapter(scaladsl.server.Route.seal(delegate))

  override def seal(rejectionHandler: RejectionHandler, exceptionHandler: ExceptionHandler): Route =
    RouteAdapter(scaladsl.server.Route.seal(delegate)(
      rejectionHandler = rejectionHandler.asScala,
      exceptionHandler = exceptionHandler.asScala))

  override def toString = s"org.apache.pekko.http.javadsl.server.Route($delegate)"
}

object RouteAdapter {
  def apply(delegate: pekko.http.scaladsl.server.Route): RouteAdapter = new RouteAdapter(delegate)

  /** Java DSL: Adapt an existing ScalaDSL Route as an Java DSL Route */
  def asJava(delegate: pekko.http.scaladsl.server.Route): Route = new RouteAdapter(delegate)
}
