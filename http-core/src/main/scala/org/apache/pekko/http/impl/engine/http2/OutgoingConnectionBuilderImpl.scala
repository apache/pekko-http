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

package org.apache.pekko.http.impl.engine.http2

import java.util.concurrent.CompletionStage

import scala.concurrent.{ ExecutionContext, Future }
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.ClassicActorSystemProvider
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.impl.engine.http2.client.PersistentConnection
import pekko.http.impl.util.JavaMapping
import pekko.http.javadsl
import pekko.http.javadsl.{ OutgoingConnectionBuilder => JOutgoingConnectionBuilder }
import pekko.http.scaladsl.ConnectionContext
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.Http.OutgoingConnection
import pekko.http.scaladsl.Http2ClientConnection
import pekko.http.scaladsl.HttpsConnectionContext
import pekko.http.scaladsl.OutgoingConnectionBuilder
import pekko.http.scaladsl.model.{ AttributeKey, HttpRequest, HttpResponse, RequestResponseAssociation }
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.japi.Pair
import pekko.stream.javadsl.{ Flow => JFlow }
import pekko.stream.scaladsl.{ Flow, Keep }

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] object OutgoingConnectionBuilderImpl {

  def apply(host: String, system: ClassicActorSystemProvider): OutgoingConnectionBuilder =
    Impl(
      host,
      None,
      clientConnectionSettings = ClientConnectionSettings(system),
      connectionContext = None,
      log = system.classicSystem.log,
      system = system,
      usingHttp2 = false)

  private final class ResultContext[T](val value: T) extends RequestResponseAssociation

  def directResult[T](builder: OutgoingConnectionBuilder, priorKnowledge: Boolean)
      : Flow[(HttpRequest, T), (Try[HttpResponse], T), Future[OutgoingConnection]] = builder match {
    case actual: Impl => actual.directResult[T](priorKnowledge)
    case _            => throw new UnsupportedOperationException("Use the builder returned by Http.connectionTo")
  }

  def directRetirement(builder: OutgoingConnectionBuilder, priorKnowledge: Boolean)
      : Flow[HttpRequest, HttpResponse, Http2ClientConnection] = builder match {
    case actual: Impl =>
      if (priorKnowledge) actual.http2WithPriorKnowledgeAndRetirement() else actual.http2WithRetirement()
    case _ => throw new UnsupportedOperationException("Use the builder returned by Http.connectionTo")
  }

  def directRetirementJava(builder: JOutgoingConnectionBuilder, priorKnowledge: Boolean)
      : JFlow[javadsl.model.HttpRequest, javadsl.model.HttpResponse, javadsl.Http2ClientConnection] = builder match {
    case actual: JavaAdapter =>
      if (priorKnowledge) actual.http2WithPriorKnowledgeAndRetirement() else actual.http2WithRetirement()
    case _ => throw new UnsupportedOperationException("Use the builder returned by Http.connectionTo")
  }

  def directResultJava[T](builder: JOutgoingConnectionBuilder, priorKnowledge: Boolean)
      : JFlow[
        Pair[javadsl.model.HttpRequest, T],
        Pair[javadsl.HttpResponseResult, T],
        CompletionStage[javadsl.OutgoingConnection]] = builder match {
    case actual: JavaAdapter => actual.directResult[T](priorKnowledge)
    case _                   => throw new UnsupportedOperationException("Use the builder returned by Http.connectionTo")
  }

  private def correlateResult[T, M](flow: Flow[HttpRequest, Http2Blueprint.ClientResult, M])
      : Flow[(HttpRequest, T), (Try[HttpResponse], T), M] = {
    val contextKey = AttributeKey[ResultContext[T]]("pekko.http2.client-result-context")
    Flow[(HttpRequest, T)].map {
      case (request, context) => request.addAttribute(contextKey, new ResultContext(context))
    }.viaMat(flow)(Keep.right).map {
      case Right(response) =>
        val context = response.attribute(contextKey).get.value
        (Success(response.removeAttribute(contextKey)), context)
      case Left(failure) =>
        // This is the same typed key populated above and carried by this request's stream state.
        val context = failure.correlationAttributes(contextKey).asInstanceOf[ResultContext[T]].value
        (Failure(failure.cause), context)
    }
  }
  // Only the built-in builder can bind the observer to the physical demux. Decide
  // when selecting the flow, not when an application first materializes or uses it.
  def observing(builder: OutgoingConnectionBuilder, priorKnowledge: Boolean)
      : Option[Flow[HttpRequest, HttpResponse, Http2ClientConnection]] =
    builder match {
      case b: Impl => Some(if (priorKnowledge) b.http2WithPriorKnowledgeAndRetirement() else b.http2WithRetirement())
      case _       => None
    }

  def observingJava(builder: JOutgoingConnectionBuilder, priorKnowledge: Boolean)
      : Option[JFlow[javadsl.model.HttpRequest, javadsl.model.HttpResponse, javadsl.Http2ClientConnection]] =
    builder match {
      case b: JavaAdapter =>
        Some(if (priorKnowledge) b.http2WithPriorKnowledgeAndRetirement() else b.http2WithRetirement())
      case _ => None
    }

  private final case class Impl(
      host: String,
      port: Option[Int],
      clientConnectionSettings: ClientConnectionSettings,
      connectionContext: Option[HttpsConnectionContext],
      log: LoggingAdapter,
      system: ClassicActorSystemProvider,
      usingHttp2: Boolean) extends OutgoingConnectionBuilder {

    override def toHost(host: String): OutgoingConnectionBuilder = copy(host = host)

    override def toPort(port: Int): OutgoingConnectionBuilder = copy(port = Some(port))

    override def withCustomHttpsConnectionContext(
        httpsConnectionContext: HttpsConnectionContext): OutgoingConnectionBuilder =
      copy(connectionContext = Some(httpsConnectionContext))

    override def withClientConnectionSettings(settings: ClientConnectionSettings): OutgoingConnectionBuilder =
      copy(clientConnectionSettings = settings)

    override def logTo(logger: LoggingAdapter): OutgoingConnectionBuilder = copy(log = logger)

    override def http(): Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]] = {
      // http/1.1 plaintext
      Http(system.classicSystem).outgoingConnectionUsingContext(host, port.getOrElse(80),
        ConnectionContext.noEncryption(), clientConnectionSettings, log)
    }

    override def https(): Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]] = {
      // http/1.1 tls
      Http(system.classicSystem).outgoingConnectionHttps(host, port.getOrElse(443),
        connectionContext.getOrElse(Http(system.classicSystem).defaultClientHttpsContext), None,
        clientConnectionSettings, log)
    }

    override def http2(): Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]] =
      connectHttp2(Http2(system.classicSystem))

    private def connectHttp2(implementation: Http2Ext): Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]] = {
      // http/2 tls
      val port = this.port.getOrElse(443)
      implementation.outgoingConnection(host, port,
        connectionContext.getOrElse(Http(system.classicSystem).defaultClientHttpsContext), clientConnectionSettings,
        log)
    }

    override def http2WithRetirement(): Flow[HttpRequest, HttpResponse, Http2ClientConnection] = {
      val port = this.port.getOrElse(443)
      Http2(system.classicSystem).outgoingConnectionWithRetirement(host, port,
        connectionContext.getOrElse(Http(system.classicSystem).defaultClientHttpsContext), clientConnectionSettings,
        log)
    }

    override def managedPersistentHttp2(): Flow[HttpRequest, HttpResponse, NotUsed] = {
      val implementation = Http2(system.classicSystem)
      PersistentConnection.managedConnection(connectHttp2(implementation), clientConnectionSettings.http2Settings,
        closeRequestLaneOnExhaustion = implementation.telemetry eq NoOpTelemetry)
    }

    override def http2WithPriorKnowledge(): Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]] =
      connectHttp2PriorKnowledge(Http2(system.classicSystem))

    private def connectHttp2PriorKnowledge(
        implementation: Http2Ext): Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]] = {
      // http/2 Prior Knowledge plaintext
      implementation.outgoingConnectionPriorKnowledge(host, port.getOrElse(80), clientConnectionSettings,
        log)
    }

    override def http2WithPriorKnowledgeAndRetirement(): Flow[HttpRequest, HttpResponse, Http2ClientConnection] =
      Http2(system.classicSystem).outgoingConnectionPriorKnowledgeWithRetirement(
        host, port.getOrElse(80), clientConnectionSettings, log)

    override def managedPersistentHttp2WithPriorKnowledge(): Flow[HttpRequest, HttpResponse, NotUsed] = {
      val implementation = Http2(system.classicSystem)
      PersistentConnection.managedConnection(connectHttp2PriorKnowledge(implementation),
        clientConnectionSettings.http2Settings,
        closeRequestLaneOnExhaustion = implementation.telemetry eq NoOpTelemetry)
    }

    // Explicitly override the annotated trait defaults to keep the API markers on the public declarations.
    override def http2WithResult[T](): Flow[(HttpRequest, T), (Try[HttpResponse], T), Future[OutgoingConnection]] =
      super.http2WithResult[T]()

    override def http2WithPriorKnowledgeAndResult[T]()
        : Flow[(HttpRequest, T), (Try[HttpResponse], T), Future[OutgoingConnection]] =
      super.http2WithPriorKnowledgeAndResult[T]()

    def directResult[T](priorKnowledge: Boolean)
        : Flow[(HttpRequest, T), (Try[HttpResponse], T), Future[OutgoingConnection]] = {
      val http2 = Http2(system.classicSystem)
      val flow =
        if (priorKnowledge)
          http2.outgoingConnectionPriorKnowledgeWithResult(host, port.getOrElse(80), clientConnectionSettings, log)
        else
          http2.outgoingConnectionWithResult(
            host,
            port.getOrElse(443),
            connectionContext.getOrElse(Http(system.classicSystem).defaultClientHttpsContext),
            clientConnectionSettings,
            log)
      correlateResult[T, Future[OutgoingConnection]](flow)
    }

    override private[pekko] def toJava: JOutgoingConnectionBuilder = new JavaAdapter(this)
  }

  private class JavaAdapter(actual: Impl) extends JOutgoingConnectionBuilder {

    override def toHost(host: String): JOutgoingConnectionBuilder =
      new JavaAdapter(actual.toHost(host).asInstanceOf[Impl])

    override def toPort(port: Int): JOutgoingConnectionBuilder = new JavaAdapter(actual.toPort(port).asInstanceOf[Impl])

    override def http()
        : JFlow[javadsl.model.HttpRequest, javadsl.model.HttpResponse, CompletionStage[javadsl.OutgoingConnection]] =
      javaFlow(actual.http())

    override def https()
        : JFlow[javadsl.model.HttpRequest, javadsl.model.HttpResponse, CompletionStage[javadsl.OutgoingConnection]] =
      javaFlow(actual.https())

    override def managedPersistentHttp2(): JFlow[javadsl.model.HttpRequest, javadsl.model.HttpResponse, NotUsed] =
      javaFlowKeepMatVal(actual.managedPersistentHttp2())

    override def http2WithPriorKnowledge()
        : JFlow[javadsl.model.HttpRequest, javadsl.model.HttpResponse, CompletionStage[javadsl.OutgoingConnection]] =
      javaFlow(actual.http2WithPriorKnowledge())

    override def managedPersistentHttp2WithPriorKnowledge()
        : JFlow[javadsl.model.HttpRequest, javadsl.model.HttpResponse, NotUsed] =
      javaFlowKeepMatVal(actual.managedPersistentHttp2WithPriorKnowledge())

    override def http2()
        : JFlow[javadsl.model.HttpRequest, javadsl.model.HttpResponse, CompletionStage[javadsl.OutgoingConnection]] =
      javaFlow(actual.http2())

    override def http2WithRetirement()
        : JFlow[javadsl.model.HttpRequest, javadsl.model.HttpResponse, javadsl.Http2ClientConnection] =
      javaFlowKeepMatVal(actual.http2WithRetirement().mapMaterializedValue(new javadsl.Http2ClientConnection(_)))

    override def http2WithPriorKnowledgeAndRetirement()
        : JFlow[javadsl.model.HttpRequest, javadsl.model.HttpResponse, javadsl.Http2ClientConnection] =
      javaFlowKeepMatVal(actual.http2WithPriorKnowledgeAndRetirement()
        .mapMaterializedValue(new javadsl.Http2ClientConnection(_)))

    override def withCustomHttpsConnectionContext(
        httpsConnectionContext: javadsl.HttpsConnectionContext): JOutgoingConnectionBuilder =
      new JavaAdapter(actual.withCustomHttpsConnectionContext(
        httpsConnectionContext.asInstanceOf[HttpsConnectionContext]).asInstanceOf[Impl])

    override def withClientConnectionSettings(
        settings: pekko.http.javadsl.settings.ClientConnectionSettings): JOutgoingConnectionBuilder =
      new JavaAdapter(
        actual.withClientConnectionSettings(settings.asInstanceOf[ClientConnectionSettings]).asInstanceOf[Impl])

    override def logTo(logger: LoggingAdapter): JOutgoingConnectionBuilder =
      new JavaAdapter(actual.logTo(logger).asInstanceOf[Impl])

    // As in Impl, keep the API markers on the public trait rather than its private implementation.
    override def http2WithResult[T]()
        : JFlow[
          Pair[javadsl.model.HttpRequest, T],
          Pair[javadsl.HttpResponseResult, T],
          CompletionStage[javadsl.OutgoingConnection]] =
      super.http2WithResult[T]()

    override def http2WithPriorKnowledgeAndResult[T]()
        : JFlow[
          Pair[javadsl.model.HttpRequest, T],
          Pair[javadsl.HttpResponseResult, T],
          CompletionStage[javadsl.OutgoingConnection]] =
      super.http2WithPriorKnowledgeAndResult[T]()

    def directResult[T](priorKnowledge: Boolean)
        : JFlow[
          Pair[javadsl.model.HttpRequest, T],
          Pair[javadsl.HttpResponseResult, T],
          CompletionStage[javadsl.OutgoingConnection]] = {
      import scala.jdk.FutureConverters._
      Flow[Pair[javadsl.model.HttpRequest, T]].map(pair => (JavaMapping.HttpRequest.toScala(pair.first), pair.second))
        .viaMat(actual.directResult[T](priorKnowledge))(Keep.right)
        .map { case (result, context) => Pair(javadsl.HttpResponseResult.fromTry(result), context) }
        .mapMaterializedValue(f => f.map(oc => new javadsl.OutgoingConnection(oc))(ExecutionContext.parasitic).asJava)
        .asJava
    }

    private def javaFlow(flow: Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]])
        : JFlow[javadsl.model.HttpRequest, javadsl.model.HttpResponse, CompletionStage[javadsl.OutgoingConnection]] = {
      import scala.jdk.FutureConverters._
      javaFlowKeepMatVal(flow.mapMaterializedValue(f =>
        f.map(oc => new javadsl.OutgoingConnection(oc))(ExecutionContext.parasitic).asJava))
    }

    private def javaFlowKeepMatVal[M](
        flow: Flow[HttpRequest, HttpResponse, M]): JFlow[javadsl.model.HttpRequest, javadsl.model.HttpResponse, M] =
      flow.asInstanceOf[Flow[javadsl.model.HttpRequest, javadsl.model.HttpResponse, M]].asJava
  }
}
