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

package org.apache.pekko.http.javadsl

import java.util.concurrent.{ CompletionStage, Executor }

import scala.concurrent.{ ExecutionContext, Future }
import scala.jdk.FutureConverters._

import org.apache.pekko
import pekko.actor.ClassicActorSystemProvider
import pekko.annotation.{ ApiMayChange, InternalApi }
import pekko.event.LoggingAdapter
import pekko.http.{ ContextualRequestBinding, ServerBindingContext }
import pekko.http.impl.util.JavaMapping.Implicits._
import pekko.http.javadsl.model.{ HttpRequest, HttpResponse }
import pekko.http.javadsl.settings.ServerSettings
import pekko.http.scaladsl
import pekko.http.scaladsl.ServerBuilder.BindingAwareHandler
import pekko.http.scaladsl.util.FastFuture
import pekko.http.scaladsl.{ model => sm }
import pekko.japi.function.Function
import pekko.stream.javadsl.{ Flow, Source }
import pekko.stream.{ Materializer, SystemMaterializer }

/**
 * Builder API to create server bindings.
 *
 * Use `Http.newServerAt()` to create a builder, use methods to customize settings,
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
  def adaptSettings(f: Function[ServerSettings, ServerSettings]): ServerBuilder

  /**
   * Enable HTTPS for this binding with the given context.
   */
  def enableHttps(context: HttpsConnectionContext): ServerBuilder

  /**
   * Use custom `Materializer` for the binding
   */
  def withMaterializer(materializer: Materializer): ServerBuilder

  /**
   * Bind a new HTTP server and use the given asynchronous `handler`
   * [[pekko.stream.javadsl.Flow]] for processing all incoming connections.
   *
   * The number of concurrently accepted connections can be configured by overriding
   * the `pekko.http.server.max-connections` setting. Please see the documentation in the reference.conf for more
   * information about what kind of guarantees to expect.
   *
   * Supports HTTP/2 on the same port if http2 support is enabled.
   */
  def bind(f: Function[HttpRequest, CompletionStage[HttpResponse]]): CompletionStage[ServerBinding]

  /**
   * Bind a new HTTP server and use the given handler provider to create an asynchronous `handler`
   * [[pekko.stream.javadsl.Flow]] for processing all incoming connections.
   *
   * Most importantly, you can pass a Route to this method because Route implements HandlerProvider.
   *
   * The number of concurrently accepted connections can be configured by overriding
   * the `pekko.http.server.max-connections` setting. Please see the documentation in the reference.conf for more
   * information about what kind of guarantees to expect.
   *
   * Supports HTTP/2 on the same port if http2 support is enabled.
   */
  def bind(handlerProvider: HandlerProvider): CompletionStage[ServerBinding]

  /**
   * Bind a new HTTP server at the given endpoint and uses the given `handler`
   * [[pekko.stream.javadsl.Flow]] for processing all incoming connections.
   *
   * The number of concurrently accepted connections can be configured by overriding
   * the `pekko.http.server.max-connections` setting. Please see the documentation in the reference.conf for more
   * information about what kind of guarantees to expect.
   *
   * Supports HTTP/2 on the same port if http2 support is enabled.
   */
  def bindSync(f: Function[HttpRequest, HttpResponse]): CompletionStage[ServerBinding]

  /**
   * Binds a new HTTP server at the given endpoint and uses the given `handler`
   * [[pekko.stream.scaladsl.Flow]] for processing all incoming connections.
   *
   * The number of concurrently accepted connections can be configured by overriding
   * the `pekko.http.server.max-connections` setting. Please see the documentation in the reference.conf for more
   * information about what kind of guarantees to expect.
   */
  def bindFlow(handlerFlow: Flow[HttpRequest, HttpResponse, ?]): CompletionStage[ServerBinding]

  /**
   * Creates a [[pekko.stream.javadsl.Source]] of [[pekko.http.javadsl.IncomingConnection]] instances which represents a prospective HTTP server binding
   * on the given `endpoint`.
   *
   * Note that each materialization will create a new binding, so
   *
   *  * if the configured  port is 0 the resulting source can be materialized several times. Each materialization will
   * then be assigned a new local port by the operating system, which can then be retrieved by the materialized
   * [[pekko.http.javadsl.ServerBinding]].
   *
   *  * if the configured  port is non-zero subsequent materialization attempts of the produced source will immediately
   * fail, unless the first materialization has already been unbound. Unbinding can be triggered via the materialized
   * [[pekko.http.javadsl.ServerBinding]].
   */
  def connectionSource(): Source[IncomingConnection, CompletionStage[ServerBinding]]
}

/**
 * A server builder that can construct its request handler from its final binding context.
 *
 * Use `Http.get(system).newContextualServerAt` to opt into this capability. Ordinary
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
  override def adaptSettings(f: Function[ServerSettings, ServerSettings]): ContextualServerBuilder
  override def enableHttps(context: HttpsConnectionContext): ContextualServerBuilder
  override def withMaterializer(materializer: Materializer): ContextualServerBuilder

  /**
   * Calls the factory once at bind time with the builder's materializer and its execution context.
   * Invokes the resulting request handler as `bind` normally does, without an extra executor submission.
   */
  def bindWithHandlerFactory(
      createHandler: Function[
        ? >: ServerBindingContext,
        ? <: Function[? >: HttpRequest, ? <: CompletionStage[? <: HttpResponse]]]): CompletionStage[ServerBinding]

  /**
   * Calls the factory once at bind time and submits handler entry to the supplied executor for each request.
   * This does not move transport I/O or change execution contexts already chosen by the handler.
   */
  def bindWithHandlerFactory(
      executor: Executor,
      createHandler: Function[
        ? >: ServerBindingContext,
        ? <: Function[? >: HttpRequest, ? <: CompletionStage[? <: HttpResponse]]]): CompletionStage[ServerBinding]
}

/**
 * A HandlerProvider can provide an asynchronous request handler given an ClassicActorSystemProvider.
 *
 * The main use case for this class is to enable passing a Route to ServerBuilder.bind().
 */
trait HandlerProvider {
  def handler(system: ClassicActorSystemProvider): Function[HttpRequest, CompletionStage[HttpResponse]]
}

@InternalApi
private[http] trait MaterializerAwareHandlerProvider extends HandlerProvider {
  def handlerWithMaterializer(
      system: ClassicActorSystemProvider,
      materializer: Materializer): Function[HttpRequest, CompletionStage[HttpResponse]]
}

object ServerBuilder {
  private[http] def apply(interface: String, port: Int, system: ClassicActorSystemProvider): ServerBuilder =
    contextual(interface, port, system)

  private[http] def contextual(interface: String, port: Int, system: ClassicActorSystemProvider)
      : ContextualServerBuilder =
    Impl(
      interface, port,
      scaladsl.HttpConnectionContext,
      system.classicSystem.log,
      ServerSettings.create(system.classicSystem),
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
    private implicit def executionContext: ExecutionContext = system.classicSystem.dispatcher
    private def http: scaladsl.HttpExt = scaladsl.Http(system.classicSystem)

    override def onInterface(newInterface: String): ContextualServerBuilder = copy(interface = newInterface)
    override def onPort(newPort: Int): ContextualServerBuilder = copy(port = newPort)
    override def logTo(newLog: LoggingAdapter): ContextualServerBuilder = copy(log = newLog)
    override def withSettings(newSettings: ServerSettings): ContextualServerBuilder = copy(settings = newSettings)
    override def adaptSettings(f: Function[ServerSettings, ServerSettings]): ContextualServerBuilder =
      copy(settings = f(settings))
    override def enableHttps(newContext: HttpsConnectionContext): ContextualServerBuilder = copy(context = newContext)
    override def withMaterializer(newMaterializer: Materializer): ContextualServerBuilder =
      copy(materializer = newMaterializer)

    private def bindHandler(handler: sm.HttpRequest => Future[sm.HttpResponse]): CompletionStage[ServerBinding] = {
      val bindingHandler = handler match {
        case aware: BindingAwareHandler => aware.forBinding(settings.asScala)
        case _                          => handler
      }
      http.bindAndHandleAsyncImpl(
        bindingHandler, interface, port, context.asScala, settings.asScala, parallelism = 0, log = log)(materializer)
        .map(new ServerBinding(_)).asJava
    }

    def bind(handler: Function[HttpRequest, CompletionStage[HttpResponse]]): CompletionStage[ServerBinding] = {
      val bindingHandler: sm.HttpRequest => Future[sm.HttpResponse] = handler match {
        case aware: BindingAwareHandler => aware.forBinding(settings.asScala)
        case _                          => request => handler(request).asScala.map(_.asScala)
      }
      bindHandler(bindingHandler)
    }

    override def bindWithHandlerFactory(
        createHandler: Function[
          ? >: ServerBindingContext,
          ? <: Function[? >: HttpRequest, ? <: CompletionStage[? <: HttpResponse]]]): CompletionStage[ServerBinding] = {
      java.util.Objects.requireNonNull(createHandler, "createHandler must not be null")
      val dispatcher = materializer.executionContext
      val handler = java.util.Objects.requireNonNull(
        createHandler.apply(new ServerBindingContext(system, materializer, dispatcher, dispatcher)),
        "createHandler must not return null")
      bindHandler(asScalaContextualHandler(handler))
    }

    override def bindWithHandlerFactory(
        executor: Executor,
        createHandler: Function[
          ? >: ServerBindingContext,
          ? <: Function[? >: HttpRequest, ? <: CompletionStage[? <: HttpResponse]]]): CompletionStage[ServerBinding] = {
      java.util.Objects.requireNonNull(createHandler, "createHandler must not be null")
      val selected =
        ContextualRequestBinding.fromJava(executor, cause => log.error(cause, "Unhandled request executor failure"))
      val handler = java.util.Objects.requireNonNull(
        createHandler.apply(new ServerBindingContext(system, materializer, selected, executor)),
        "createHandler must not return null")
      bindHandler(ContextualRequestBinding.schedule(asScalaContextualHandler(handler), selected))
    }

    // The response model conversion does not invoke user code or need a dispatcher hop.
    private def asScalaContextualHandler(
        handler: Function[? >: HttpRequest, ? <: CompletionStage[? <: HttpResponse]])
        : sm.HttpRequest => Future[sm.HttpResponse] =
      handler match {
        case aware: BindingAwareHandler =>
          aware.forBinding(settings.asScala)
        case _ =>
          request => {
            val response: CompletionStage[? <: HttpResponse] = handler.apply(request)
            val scalaResponse: Future[HttpResponse] = response.asScala
            scalaResponse.map(_.asScala)(ExecutionContext.parasitic)
          }
      }

    def bind(handlerProvider: HandlerProvider): CompletionStage[ServerBinding] = {
      val handler = handlerProvider match {
        case provider: MaterializerAwareHandlerProvider => provider.handlerWithMaterializer(system, materializer)
        case _                                          => handlerProvider.handler(system)
      }
      bind(handler)
    }

    def bindSync(handler: Function[HttpRequest, HttpResponse]): CompletionStage[ServerBinding] =
      http.bindAndHandleAsyncImpl(
        req => FastFuture.successful(handler(req).asScala),
        interface, port, context.asScala, settings.asScala, parallelism = 0, log)(materializer)
        .map(new ServerBinding(_)).asJava

    def bindFlow(handlerFlow: Flow[HttpRequest, HttpResponse, ?]): CompletionStage[ServerBinding] =
      http.bindAndHandleImpl(
        handlerFlow.asInstanceOf[Flow[sm.HttpRequest, sm.HttpResponse, ?]].asScala,
        interface, port, context.asScala, settings.asScala, log)(materializer)
        .map(new ServerBinding(_)).asJava

    def connectionSource(): Source[IncomingConnection, CompletionStage[ServerBinding]] =
      http.bindImpl(interface, port, context.asScala, settings.asScala, log)
        .map(new IncomingConnection(_))
        .mapMaterializedValue(_.map(new ServerBinding(_))(ExecutionContext.parasitic).asJava).asJava
  }
}
