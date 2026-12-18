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

import scala.concurrent.Future

import org.apache.pekko
import pekko.actor.ClassicActorSystemProvider
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.impl.engine.server.Http1Upgrade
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
    apply(interface, port, system, None)

  private[http] def apply(
      interface: String,
      port: Int,
      system: ClassicActorSystemProvider,
      upgrade: Option[Http1Upgrade.Registration]): ServerBuilder =
    Impl(
      interface,
      port,
      scaladsl.HttpConnectionContext,
      system.classicSystem.log,
      ServerSettings(system.classicSystem),
      system,
      SystemMaterializer(system).materializer,
      upgrade)

  private case class Impl(
      interface: String,
      port: Int,
      context: ConnectionContext,
      log: LoggingAdapter,
      settings: ServerSettings,
      system: ClassicActorSystemProvider,
      materializer: Materializer,
      upgrade: Option[Http1Upgrade.Registration]) extends ServerBuilder {
    private val http: scaladsl.HttpExt = scaladsl.Http(system.classicSystem)

    def onInterface(newInterface: String): ServerBuilder = copy(interface = newInterface)
    def onPort(newPort: Int): ServerBuilder = copy(port = newPort)
    def logTo(newLog: LoggingAdapter): ServerBuilder = copy(log = newLog)
    def withSettings(newSettings: ServerSettings): ServerBuilder = copy(settings = newSettings)
    def adaptSettings(f: ServerSettings => ServerSettings): ServerBuilder = copy(settings = f(settings))
    def enableHttps(newContext: HttpsConnectionContext): ServerBuilder = copy(context = newContext)
    def withMaterializer(newMaterializer: Materializer): ServerBuilder = copy(materializer = newMaterializer)

    def connectionSource(): Source[Http.IncomingConnection, Future[ServerBinding]] =
      http.bindImpl(interface, port, context, settings, log, upgrade)

    def bindFlow(handlerFlow: Flow[HttpRequest, HttpResponse, ?]): Future[ServerBinding] =
      http.bindAndHandleImpl(handlerFlow, interface, port, context, settings, log, upgrade)(materializer)

    def bind(handler: HttpRequest => Future[HttpResponse]): Future[ServerBinding] = {
      val bindingHandler = handler match {
        case aware: BindingAwareHandler => aware.forBinding(settings)
        case _                          => handler
      }
      http.bindAndHandleAsyncImpl(bindingHandler, interface, port, context, settings, parallelism = 0, log, upgrade)(
        materializer)
    }

    def bindSync(handler: HttpRequest => HttpResponse): Future[ServerBinding] =
      bind(req => FastFuture.successful(handler(req)))
  }
}
