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

package org.apache.pekko.http.scaladsl

import java.util.concurrent.RejectedExecutionException

import scala.concurrent.{ ExecutionContext, ExecutionContextExecutor, Future }
import scala.util.{ Failure, Success }

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.ClassicActorSystemProvider
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.scaladsl
import pekko.http.scaladsl.Http.ServerBinding
import pekko.http.scaladsl.model.{ HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.settings.ServerSettings
import pekko.http.scaladsl.util.FastFuture
import pekko.stream.scaladsl.{ Flow, Source }
import pekko.stream.{ Attributes, Materializer, SystemMaterializer }

/**
 * Builder API to create server bindings.
 *
 * Use `HttpExt.newServerAt()` to create a builder, use methods to customize settings,
 * and then call one of the bind* methods to bind a server.
 */
trait ServerBuilder {

  /** Change interface to bind to */
  def onInterface(interface: String): ServerBuilder

  /** Change port to bind to */
  def onPort(port: Int): ServerBuilder

  /** Use a custom logger */
  def logTo(log: LoggingAdapter): ServerBuilder

  /**
   * Use custom `ServerSettings` for the binding.
   */
  def withSettings(settings: ServerSettings): ServerBuilder

  /**
   * Adapt the current configured settings with a function.
   */
  def adaptSettings(f: ServerSettings => ServerSettings): ServerBuilder

  /**
   * Enable HTTPS for this binding with the given context.
   */
  def enableHttps(context: HttpsConnectionContext): ServerBuilder

  /**
   * Use a custom `Materializer` for the binding and for a Scala route implicitly converted
   * for `bind` or `bindFlow`. Handlers explicitly constructed from a route and flows composed
   * after conversion keep their own route materializer.
   */
  def withMaterializer(materializer: Materializer): ServerBuilder

  /**
   * Bind a new HTTP server at the given endpoint and use the given asynchronous `handler`
   * [[pekko.stream.scaladsl.Flow]] for processing all incoming connections.
   *
   * The number of concurrently accepted connections can be configured by overriding
   * the `pekko.http.server.max-connections` setting. Please see the documentation in the reference.conf for more
   * information about what kind of guarantees to expect.
   *
   * Supports HTTP/2 on the same port if http2 support is enabled.
   */
  def bind(f: HttpRequest => Future[HttpResponse]): Future[ServerBinding]

  /**
   * Bind a new HTTP server at the given endpoint and uses the given `handler`
   * [[pekko.stream.scaladsl.Flow]] for processing all incoming connections.
   *
   * The number of concurrently accepted connections can be configured by overriding
   * the `pekko.http.server.max-connections` setting. Please see the documentation in the reference.conf for more
   * information about what kind of guarantees to expect.
   *
   * Supports HTTP/2 on the same port if http2 support is enabled.
   */
  def bindSync(f: HttpRequest => HttpResponse): Future[ServerBinding]

  /**
   * Binds a new HTTP server at the given endpoint and uses the given `handler`
   * [[pekko.stream.scaladsl.Flow]] for processing all incoming connections.
   *
   * The number of concurrently accepted connections can be configured by overriding
   * the `pekko.http.server.max-connections` setting. Please see the documentation in the reference.conf for more
   * information about what kind of guarantees to expect.
   */
  def bindFlow(handlerFlow: Flow[HttpRequest, HttpResponse, ?]): Future[ServerBinding]

  /**
   * Creates a [[pekko.stream.scaladsl.Source]] of [[pekko.http.scaladsl.Http.IncomingConnection]] instances which represents a prospective HTTP server binding
   * on the given `endpoint`.
   *
   * Note that each materialization will create a new binding, so
   *
   *  * if the configured  port is 0 the resulting source can be materialized several times. Each materialization will
   * then be assigned a new local port by the operating system, which can then be retrieved by the materialized
   * [[pekko.http.scaladsl.Http.ServerBinding]].
   *
   *  * if the configured  port is non-zero subsequent materialization attempts of the produced source will immediately
   * fail, unless the first materialization has already been unbound. Unbinding can be triggered via the materialized
   * [[pekko.http.scaladsl.Http.ServerBinding]].
   */
  def connectionSource(): Source[Http.IncomingConnection, Future[ServerBinding]]
}

/**
 * Internal API
 *
 * Use [[HttpExt.newServerAt]] to create a new server builder.
 */
@InternalApi
private[http] object ServerBuilder {

  /** INTERNAL API: a routing handler that can capture this binding's settings without marking requests. */
  @InternalApi
  trait BindingAwareHandler {
    def forBinding(settings: ServerSettings): HttpRequest => Future[HttpResponse]
  }

  type RequestHandler = HttpRequest => Future[HttpResponse]

  final class MaterializerAwareHandler(
      val original: RequestHandler,
      defaultMaterializer: Materializer,
      defaultExecutor: ExecutionContextExecutor,
      createHandler: (Materializer, ExecutionContextExecutor) => RequestHandler)
      extends (HttpRequest => Future[HttpResponse]) {
    override def apply(request: HttpRequest): Future[HttpResponse] = original(request)
    def withMaterializer(materializer: Materializer): RequestHandler = createHandler(materializer, defaultExecutor)
    def withRequestExecutor(executor: ExecutionContextExecutor): RequestHandler =
      createHandler(defaultMaterializer, executor)
    def withMaterializerAndRequestExecutor(
        materializer: Materializer, executor: ExecutionContextExecutor): RequestHandler =
      createHandler(materializer, executor)
  }

  def scheduleHandler(
      handler: RequestHandler, requestExecutor: Option[ExecutionContextExecutor],
      log: LoggingAdapter): RequestHandler =
    requestExecutor match {
      case Some(executor) =>
        request => {
          // Inspect the outer future before forwarding the handler's result, so rejection from the
          // executor is separate from the same exception thrown or returned by application code.
          val submitted =
            try Future.unit.map { _ =>
                try handler(request)
                catch {
                  case rejected: RejectedExecutionException => Future.failed(rejected)
                }
              }(executor)
            catch {
              case rejected: RejectedExecutionException => Future.failed(rejected)
            }
          submitted.transformWith {
            case Success(response)                             => response
            case Failure(rejected: RejectedExecutionException) =>
              Future.successful(handlerErrorResponse(log, rejected))
            case Failure(error) => Future.failed(error)
          }(ExecutionContext.parasitic)
        }
      case None => handler
    }

  def handlerErrorResponse(log: LoggingAdapter, error: Throwable): HttpResponse = {
    log.error(error, "Internal server error, sending 500 response")
    HttpResponse(StatusCodes.InternalServerError)
  }

  final class MaterializerAwareFlow(handler: MaterializerAwareHandler) extends Attributes.Attribute {
    val original: Flow[HttpRequest, HttpResponse, NotUsed] =
      flowFor(handler.original).addAttributes(Attributes(this))

    def withMaterializer(materializer: Materializer): Flow[HttpRequest, HttpResponse, NotUsed] =
      flowFor(handler.withMaterializer(materializer))

    private def flowFor(requestHandler: RequestHandler): Flow[HttpRequest, HttpResponse, NotUsed] =
      Flow[HttpRequest].mapAsync(1)(requestHandler)
  }

  def apply(interface: String, port: Int, system: ClassicActorSystemProvider): ServerBuilder =
    create(interface, port, system, None)

  def apply(
      interface: String, port: Int, system: ClassicActorSystemProvider,
      requestExecutor: ExecutionContextExecutor): ServerBuilder = {
    require(requestExecutor ne null, "request executor must not be null")
    create(interface, port, system, Some(requestExecutor))
  }

  private def create(
      interface: String, port: Int, system: ClassicActorSystemProvider,
      requestExecutor: Option[ExecutionContextExecutor]): ServerBuilder =
    Impl(
      interface,
      port,
      scaladsl.HttpConnectionContext,
      system.classicSystem.log,
      ServerSettings(system.classicSystem),
      system,
      SystemMaterializer(system).materializer,
      hasMaterializerOverride = false,
      requestExecutor)

  private case class Impl(
      interface: String,
      port: Int,
      context: ConnectionContext,
      log: LoggingAdapter,
      settings: ServerSettings,
      system: ClassicActorSystemProvider,
      materializer: Materializer,
      hasMaterializerOverride: Boolean,
      requestExecutor: Option[ExecutionContextExecutor]) extends ServerBuilder {
    private val http: scaladsl.HttpExt = scaladsl.Http(system.classicSystem)

    def onInterface(newInterface: String): ServerBuilder = copy(interface = newInterface)
    def onPort(newPort: Int): ServerBuilder = copy(port = newPort)
    def logTo(newLog: LoggingAdapter): ServerBuilder = copy(log = newLog)
    def withSettings(newSettings: ServerSettings): ServerBuilder = copy(settings = newSettings)
    def adaptSettings(f: ServerSettings => ServerSettings): ServerBuilder = copy(settings = f(settings))
    def enableHttps(newContext: HttpsConnectionContext): ServerBuilder = copy(context = newContext)
    def withMaterializer(newMaterializer: Materializer): ServerBuilder =
      copy(materializer = newMaterializer, hasMaterializerOverride = true)

    def connectionSource(): Source[Http.IncomingConnection, Future[ServerBinding]] =
      http.bindImpl(interface, port, context, settings, log)

    def bindFlow(handlerFlow: Flow[HttpRequest, HttpResponse, ?]): Future[ServerBinding] = {
      val resolved =
        if (!hasMaterializerOverride) handlerFlow
        else handlerFlow.getAttributes.get[MaterializerAwareFlow] match {
          // Only replace the exact conversion result, never an application's composed flow.
          case Some(routeFlow) if handlerFlow eq routeFlow.original => routeFlow.withMaterializer(materializer)
          case _                                                    => handlerFlow
        }
      http.bindAndHandleImpl(resolved, interface, port, context, settings, log)(materializer)
    }

    def bind(handler: HttpRequest => Future[HttpResponse]): Future[ServerBinding] = {
      val resolved = handler match {
        case routeHandler: MaterializerAwareHandler =>
          requestExecutor match {
            case Some(executor) =>
              if (hasMaterializerOverride) routeHandler.withMaterializerAndRequestExecutor(materializer, executor)
              else routeHandler.withRequestExecutor(executor)
            case None =>
              if (hasMaterializerOverride) routeHandler.withMaterializer(materializer)
              else routeHandler.original
          }
        case _ => handler
      }
      val bindingHandler = resolved match {
        case aware: BindingAwareHandler => aware.forBinding(settings)
        case _                          => resolved
      }
      http.bindAndHandleAsyncImpl(
        bindingHandler, interface, port, context, settings, parallelism = 0, log, requestExecutor)(materializer)
    }

    def bindSync(handler: HttpRequest => HttpResponse): Future[ServerBinding] =
      bind(req => FastFuture.successful(handler(req)))
  }
}
