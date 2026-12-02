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

import java.net.InetSocketAddress
import java.util.concurrent.CompletionStage

import scala.concurrent.{ ExecutionContext, Future }
import scala.util.control.NonFatal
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
import pekko.http.scaladsl.HttpsConnectionContext
import pekko.http.scaladsl.OutgoingConnectionBuilder
import pekko.http.scaladsl.model.{ AttributeKey, HttpRequest, HttpResponse, RequestResponseAssociation }
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.http.telemetry.{ Http2ClientResultMetadata, Http2ClientResultTelemetry }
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

  def directResultJava[T](builder: JOutgoingConnectionBuilder, priorKnowledge: Boolean)
      : JFlow[
        Pair[javadsl.model.HttpRequest, T],
        Pair[javadsl.HttpResponseResult, T],
        CompletionStage[javadsl.OutgoingConnection]] = builder match {
    case actual: JavaAdapter => actual.directResult[T](priorKnowledge)
    case _                   => throw new UnsupportedOperationException("Use the builder returned by Http.connectionTo")
  }

  def managedResult[T](builder: OutgoingConnectionBuilder, priorKnowledge: Boolean)
      : Flow[(HttpRequest, T), (Try[HttpResponse], T), NotUsed] = builder match {
    case actual: Impl => actual.managedResult[T](priorKnowledge)
    case _            => throw new UnsupportedOperationException("Use the builder returned by Http.connectionTo")
  }

  def managedResultJava[T](builder: JOutgoingConnectionBuilder, priorKnowledge: Boolean)
      : JFlow[Pair[javadsl.model.HttpRequest, T], Pair[javadsl.HttpResponseResult, T], NotUsed] = builder match {
    case actual: JavaAdapter => actual.managedResult[T](priorKnowledge)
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
        // This is the same typed key populated above and carried by the request's stream or managed state.
        val context = failure.correlationAttributes(contextKey).asInstanceOf[ResultContext[T]].value
        (Failure(failure.cause), context)
    }
  }

  private sealed trait ResultObservation[T, Token] {
    def context: T
  }

  private final case class StartedResultObservation[T, Token](context: T, token: Token)
      extends ResultObservation[T, Token]
  private final case class SkippedResultObservation[T, Token](context: T)
      extends ResultObservation[T, Token]

  // A custom logging adapter must not fail the result flow while reporting an observer failure.
  private def reportObservationFailure(log: LoggingAdapter, cause: Throwable, message: String): Unit =
    try log.error(cause, message)
    catch { case NonFatal(_) => () }

  // Wrap the already-correlated flow. There is still a single downstream path for real results.
  private[http2] def observeResult[T, Token, M](
      flow: Flow[HttpRequest, Http2Blueprint.ClientResult, M],
      telemetry: Http2ClientResultTelemetry[Token],
      remote: InetSocketAddress,
      secure: Boolean,
      log: LoggingAdapter): Flow[(HttpRequest, T), (Try[HttpResponse], T), M] =
    Flow[(HttpRequest, T)].map {
      case (request, context) =>
        val observation: ResultObservation[T, Token] =
          try {
            val metadata = Http2ClientResultMetadata.request(request.method, request.getUri, remote, secure)
            StartedResultObservation(context, telemetry.onRequest(metadata))
          } catch {
            case NonFatal(cause) =>
              reportObservationFailure(log, cause, "HTTP/2 client result telemetry failed while observing a request")
              SkippedResultObservation[T, Token](context)
          }
        (request, observation)
    }.viaMat(correlateResult[ResultObservation[T, Token], M](flow))(Keep.right).map {
      case (result, observation) =>
        observation match {
          case StartedResultObservation(_, token) =>
            try {
              result match {
                case Success(response) =>
                  telemetry.onResponse(token, Http2ClientResultMetadata.response(response.status, response.protocol))
                case Failure(cause) => telemetry.onFailure(token, cause)
              }
            } catch {
              case NonFatal(cause) =>
                reportObservationFailure(log, cause, "HTTP/2 client result telemetry failed while observing a result")
            }
          case SkippedResultObservation(_) => ()
        }
        (result, observation.context)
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

    override def http2(): Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]] = {
      // http/2 tls
      val port = this.port.getOrElse(443)
      Http2(system.classicSystem).outgoingConnection(host, port,
        connectionContext.getOrElse(Http(system.classicSystem).defaultClientHttpsContext), clientConnectionSettings,
        log)
    }

    override def managedPersistentHttp2(): Flow[HttpRequest, HttpResponse, NotUsed] =
      PersistentConnection.managedConnection(
        http2(),
        clientConnectionSettings.http2Settings)

    override def http2WithPriorKnowledge(): Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]] = {
      // http/2 Prior Knowledge plaintext
      Http2(system.classicSystem).outgoingConnectionPriorKnowledge(host, port.getOrElse(80), clientConnectionSettings,
        log)
    }

    override def managedPersistentHttp2WithPriorKnowledge(): Flow[HttpRequest, HttpResponse, NotUsed] =
      PersistentConnection.managedConnection(
        http2WithPriorKnowledge(),
        clientConnectionSettings.http2Settings)

    def directResult[T](priorKnowledge: Boolean)
        : Flow[(HttpRequest, T), (Try[HttpResponse], T), Future[OutgoingConnection]] =
      resultFlow[T, Future[OutgoingConnection]](resultConnection(priorKnowledge), priorKnowledge)

    def managedResult[T](priorKnowledge: Boolean): Flow[(HttpRequest, T), (Try[HttpResponse], T), NotUsed] =
      resultFlow[T, NotUsed](
        PersistentConnection.managedConnectionWithResult(
          resultConnection(priorKnowledge), clientConnectionSettings.http2Settings),
        priorKnowledge)

    private def resultFlow[T, M](
        flow: Flow[HttpRequest, Http2Blueprint.ClientResult, M],
        priorKnowledge: Boolean): Flow[(HttpRequest, T), (Try[HttpResponse], T), M] =
      Http2(system.classicSystem).telemetry match {
        case telemetry: Http2ClientResultTelemetry[?] =>
          val remote = InetSocketAddress.createUnresolved(host, port.getOrElse(if (priorKnowledge) 80 else 443))
          observeResult(flow, telemetry, remote, !priorKnowledge, log)
        case _ => correlateResult[T, M](flow)
      }

    private def resultConnection(priorKnowledge: Boolean)
        : Flow[HttpRequest, Http2Blueprint.ClientResult, Future[OutgoingConnection]] = {
      val http2 = Http2(system.classicSystem)
      if (priorKnowledge)
        http2.outgoingConnectionPriorKnowledgeWithResult(host, port.getOrElse(80), clientConnectionSettings, log)
      else
        http2.outgoingConnectionWithResult(
          host,
          port.getOrElse(443),
          connectionContext.getOrElse(Http(system.classicSystem).defaultClientHttpsContext),
          clientConnectionSettings,
          log)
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

    def directResult[T](priorKnowledge: Boolean)
        : JFlow[
          Pair[javadsl.model.HttpRequest, T],
          Pair[javadsl.HttpResponseResult, T],
          CompletionStage[javadsl.OutgoingConnection]] = {
      import scala.jdk.FutureConverters._
      javaResultFlow(actual.directResult[T](priorKnowledge))
        .mapMaterializedValue(f => f.map(oc => new javadsl.OutgoingConnection(oc))(ExecutionContext.parasitic).asJava)
        .asJava
    }

    def managedResult[T](priorKnowledge: Boolean)
        : JFlow[Pair[javadsl.model.HttpRequest, T], Pair[javadsl.HttpResponseResult, T], NotUsed] =
      javaResultFlow(actual.managedResult[T](priorKnowledge)).asJava

    private def javaResultFlow[T, M](flow: Flow[(HttpRequest, T), (Try[HttpResponse], T), M])
        : Flow[Pair[javadsl.model.HttpRequest, T], Pair[javadsl.HttpResponseResult, T], M] =
      Flow[Pair[javadsl.model.HttpRequest, T]].map(pair => (JavaMapping.HttpRequest.toScala(pair.first), pair.second))
        .viaMat(flow)(Keep.right)
        .map { case (result, context) => Pair(javadsl.HttpResponseResult.fromTry(result), context) }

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
