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

import scala.concurrent.{ ExecutionContext, Future }

import org.apache.pekko
import pekko.actor.ClassicActorSystemProvider
import pekko.annotation.{ ApiMayChange, InternalApi }
import pekko.event.LoggingAdapter
import pekko.http.{ ContextualRequestBinding, ServerBindingContext }
import pekko.http.scaladsl
import pekko.http.scaladsl.Http.ServerBinding
import pekko.http.scaladsl.model.{ HttpRequest, HttpResponse }
import pekko.http.scaladsl.settings.ServerSettings
import pekko.http.scaladsl.util.FastFuture
import pekko.stream.scaladsl.{ Flow, Source }
import pekko.stream.{ Materializer, SystemMaterializer }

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
   * Use custom `Materializer` for the binding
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
 * A server builder that can construct its request handler from its final binding context.
 *
 * Use `Http().newContextualServerAt` to opt into this capability. Ordinary
 * server builders and existing `ServerBuilder` implementations do not need to support it.
 *
 * @since 2.1.0
 */
@ApiMayChange
sealed trait ContextualServerBuilder extends ServerBuilder {
  override def onInterface(interface: String): ContextualServerBuilder
  override def onPort(port: Int): ContextualServerBuilder
  override def logTo(log: LoggingAdapter): ContextualServerBuilder
  override def withSettings(settings: ServerSettings): ContextualServerBuilder
  override def adaptSettings(f: ServerSettings => ServerSettings): ContextualServerBuilder
  override def enableHttps(context: HttpsConnectionContext): ContextualServerBuilder
  override def withMaterializer(materializer: Materializer): ContextualServerBuilder

  /**
   * Calls the factory once at bind time with the builder's materializer and its execution context.
   * Invokes the resulting request handler as `bind` normally does, without an extra executor submission.
   */
  def bindWithHandlerFactory(
      createHandler: ServerBindingContext => HttpRequest => Future[HttpResponse]): Future[ServerBinding]

  /**
   * Calls the factory once at bind time and submits handler entry to the supplied executor for each request.
   * This does not move transport I/O or change execution contexts already chosen by the handler.
   */
  def bindWithHandlerFactory(
      executionContext: ExecutionContext,
      createHandler: ServerBindingContext => HttpRequest => Future[HttpResponse]): Future[ServerBinding]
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

  def apply(interface: String, port: Int, system: ClassicActorSystemProvider): ServerBuilder =
    contextual(interface, port, system)

  private[http] def contextual(interface: String, port: Int, system: ClassicActorSystemProvider)
      : ContextualServerBuilder =
    Impl(
      interface,
      port,
      scaladsl.HttpConnectionContext,
      system.classicSystem.log,
      ServerSettings(system.classicSystem),
      system,
      SystemMaterializer(system).materializer)

  private case class Impl(
      interface: String,
      port: Int,
      context: ConnectionContext,
      log: LoggingAdapter,
      settings: ServerSettings,
      system: ClassicActorSystemProvider,
      materializer: Materializer) extends ContextualServerBuilder {
    private val http: scaladsl.HttpExt = scaladsl.Http(system.classicSystem)

    override def onInterface(newInterface: String): ContextualServerBuilder = copy(interface = newInterface)
    override def onPort(newPort: Int): ContextualServerBuilder = copy(port = newPort)
    override def logTo(newLog: LoggingAdapter): ContextualServerBuilder = copy(log = newLog)
    override def withSettings(newSettings: ServerSettings): ContextualServerBuilder = copy(settings = newSettings)
    override def adaptSettings(f: ServerSettings => ServerSettings): ContextualServerBuilder =
      copy(settings = f(settings))
    override def enableHttps(newContext: HttpsConnectionContext): ContextualServerBuilder = copy(context = newContext)
    override def withMaterializer(newMaterializer: Materializer): ContextualServerBuilder =
      copy(materializer = newMaterializer)

    def connectionSource(): Source[Http.IncomingConnection, Future[ServerBinding]] =
      http.bindImpl(interface, port, context, settings, log)

    def bindFlow(handlerFlow: Flow[HttpRequest, HttpResponse, ?]): Future[ServerBinding] =
      http.bindAndHandleImpl(handlerFlow, interface, port, context, settings, log)(materializer)

    def bind(handler: HttpRequest => Future[HttpResponse]): Future[ServerBinding] = {
      val bindingHandler = handler match {
        case aware: BindingAwareHandler => aware.forBinding(settings)
        case _                          => handler
      }
      http.bindAndHandleAsyncImpl(bindingHandler, interface, port, context, settings, parallelism = 0, log)(
        materializer)
    }

    override def bindWithHandlerFactory(
        createHandler: ServerBindingContext => HttpRequest => Future[HttpResponse]): Future[ServerBinding] = {
      java.util.Objects.requireNonNull(createHandler, "createHandler must not be null")
      val dispatcher = materializer.executionContext
      val handler = java.util.Objects.requireNonNull(
        createHandler(new ServerBindingContext(system, materializer, dispatcher, dispatcher)),
        "createHandler must not return null")
      bind(handler)
    }

    override def bindWithHandlerFactory(
        executionContext: ExecutionContext,
        createHandler: ServerBindingContext => HttpRequest => Future[HttpResponse]): Future[ServerBinding] = {
      java.util.Objects.requireNonNull(createHandler, "createHandler must not be null")
      val selected = ContextualRequestBinding.fromScala(executionContext)
      val handler = java.util.Objects.requireNonNull(
        createHandler(new ServerBindingContext(system, materializer, selected, selected)),
        "createHandler must not return null")
      bind(ContextualRequestBinding.schedule(handler, selected))
    }

    def bindSync(handler: HttpRequest => HttpResponse): Future[ServerBinding] =
      bind(req => FastFuture.successful(handler(req)))
  }
}
