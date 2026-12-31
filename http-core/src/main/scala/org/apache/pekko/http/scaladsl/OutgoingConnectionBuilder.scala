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
import scala.util.Try

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.{ ApiMayChange, DoNotInherit, InternalApi }
import pekko.event.LoggingAdapter
import pekko.http.impl.engine.http2.OutgoingConnectionBuilderImpl
import pekko.http.javadsl.{ OutgoingConnectionBuilder => JOutgoingConnectionBuilder }
import pekko.http.scaladsl.Http.OutgoingConnection
import pekko.http.scaladsl.model.HttpRequest
import pekko.http.scaladsl.model.HttpResponse
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.scaladsl.Flow

/**
 * Builder for setting up a flow that will create one single connection per materialization to the specified host.
 * When customization is done, the flow is created using `http()`, `https()`, `http2()` or `http2WithPriorKnowledge()`.
 *
 * Not for user extension
 */
@DoNotInherit
trait OutgoingConnectionBuilder {

  /**
   * Change which host flows built with this builder connects to
   */
  def toHost(host: String): OutgoingConnectionBuilder

  /**
   * Change with port flows built with this builder connects to, if not set
   * the protocol default is used.
   */
  def toPort(port: Int): OutgoingConnectionBuilder

  /**
   * Create a flow that when materialized creates a single HTTP/1.1 plaintext connection with a default port 80 to the server.
   */
  def http(): Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]]

  /**
   * Create a flow that when materialized creates a single HTTP/1.1 TLS connection with a default port 443
   */
  def https(): Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]]

  /**
   * Create a flow that when materialized creates a single HTTP/2 TLS connection with a default port 443
   *
   * Note that the responses are not guaranteed to arrive in the same order as the requests go out (In the case of a HTTP/2 connection)
   * so therefore requests needs to have a [[pekko.http.scaladsl.model.RequestResponseAssociation]]
   * which Pekko HTTP will carry over to the corresponding response for a request.
   */
  def http2(): Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]]

  /**
   * Create a flow that when materialized creates a managed HTTP/2 TLS connection with a default port 443.
   *
   * The connection will be re-established as needed.
   *
   * Note that the responses are not guaranteed to arrive in the same order as the requests go out
   * so therefore requests needs to have a [[pekko.http.scaladsl.model.RequestResponseAssociation]]
   * which Pekko HTTP will carry over to the corresponding response for a request.
   */
  @ApiMayChange
  def managedPersistentHttp2(): Flow[HttpRequest, HttpResponse, NotUsed]

  /**
   * Create a flow that when materialized creates a single HTTP/2 with 'Prior Knowledge' plaintext connection with a default port 80
   *
   * Note that the responses are not guaranteed to arrive in the same order as the requests go out (In the case of a HTTP/2 connection)
   * so therefore requests needs to have a [[pekko.http.scaladsl.model.RequestResponseAssociation]]
   * which Pekko HTTP will carry over to the corresponding response for a request.
   */
  def http2WithPriorKnowledge(): Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]]

  /**
   * Create a flow that when materialized creates a single HTTP/2 with 'Prior Knowledge' plaintext connection with a default port 80
   *
   * The connection will be re-established as needed.
   *
   * Note that the responses are not guaranteed to arrive in the same order as the requests go out (In the case of a HTTP/2 connection)
   * so therefore requests needs to have a [[pekko.http.scaladsl.model.RequestResponseAssociation]]
   * which Pekko HTTP will carry over to the corresponding response for a request.
   */
  @ApiMayChange
  def managedPersistentHttp2WithPriorKnowledge(): Flow[HttpRequest, HttpResponse, NotUsed]

  /**
   * Opens one TLS HTTP/2 connection and returns final responses and the failures described below with their request contexts.
   * Results can arrive out of order. Once the client opens a stream, a local or peer stream reset or an upload
   * failure before final response headers produces a failure with that request's context. An upload failure retains
   * the source's original exception. A request waiting for an available stream has not yet been admitted.
   *
   * After a `GOAWAY`, a request that the peer has not processed fails with a
   * [[pekko.http.scaladsl.model.http2.GoAwayExcludedStreamException]]. This includes a request that the connection has
   * pulled but not yet admitted. An admitted request that the peer may have processed fails with a
   * [[pekko.http.scaladsl.model.http2.GoAwayUncertainStreamException]] if the peer closes the connection before the
   * response, or at once if the `GOAWAY` has an error code and the last stream ID 0. Requests are not automatically
   * retried.
   *
   * After a final response, no later failure produces a second result for that request. Read the response entity
   * separately to observe body completion or failure. A connection-level failure can still fail this flow.
   * This method throws `UnsupportedOperationException` if the configured HTTP telemetry provider
   * does not implement `Http2ClientResultTelemetry`.
   *
   * @since 2.1.0
   */
  @ApiMayChange
  def http2WithResult[T](): Flow[(HttpRequest, T), (Try[HttpResponse], T), Future[OutgoingConnection]] =
    OutgoingConnectionBuilderImpl.directResult[T](this, priorKnowledge = false)

  /**
   * Opens one cleartext HTTP/2 connection using prior knowledge, with the same result handling, retry behavior
   * and telemetry restrictions as [[http2WithResult]].
   *
   * @since 2.1.0
   */
  @ApiMayChange
  def http2WithPriorKnowledgeAndResult[T]()
      : Flow[(HttpRequest, T), (Try[HttpResponse], T), Future[OutgoingConnection]] =
    OutgoingConnectionBuilderImpl.directResult[T](this, priorKnowledge = true)

  /**
   * Like [[http2WithResult]], but manages a persistent TLS HTTP/2 connection. While the managed flow
   * remains open, later requests can use a replacement connection. A reset affects only its matching
   * request. Admitted requests that still await final response headers when the connection ends complete
   * with a failure; they are never replayed. Already delivered responses retain their original entity lifecycle.
   * Before its first dispatch, a waiting request keeps the same configured attempt budget and retry backoff,
   * even if a connection opens and then closes. On exhaustion, its correlated failure result is emitted
   * before the managed flow fails.
   *
   * This method throws `UnsupportedOperationException` if the configured HTTP telemetry provider
   * does not implement `Http2ClientResultTelemetry`.
   *
   * @since 2.1.0
   */
  @ApiMayChange
  def managedPersistentHttp2WithResult[T](): Flow[(HttpRequest, T), (Try[HttpResponse], T), NotUsed] =
    OutgoingConnectionBuilderImpl.managedResult[T](this, priorKnowledge = false)

  /**
   * Like [[managedPersistentHttp2WithResult]] but uses cleartext HTTP/2 with prior knowledge.
   *
   * @since 2.1.0
   */
  @ApiMayChange
  def managedPersistentHttp2WithPriorKnowledgeAndResult[T]()
      : Flow[(HttpRequest, T), (Try[HttpResponse], T), NotUsed] =
    OutgoingConnectionBuilderImpl.managedResult[T](this, priorKnowledge = true)

  /**
   * Use a custom [[HttpsConnectionContext]] for the connection.
   * Overrides the default client HTTPS context for `https()`, `http2()`, `http2WithResult()`,
   * `managedPersistentHttp2()`, and `managedPersistentHttp2WithResult()`.
   * Cleartext prior-knowledge connections do not use this context.
   */
  def withCustomHttpsConnectionContext(httpsConnectionContext: HttpsConnectionContext): OutgoingConnectionBuilder

  /**
   * Use custom `ClientConnectionSettings` for the connection.
   */
  def withClientConnectionSettings(settings: ClientConnectionSettings): OutgoingConnectionBuilder

  /**
   * Use a custom logger
   */
  def logTo(logger: LoggingAdapter): OutgoingConnectionBuilder

  /**
   * INTERNAL API
   */
  @InternalApi
  private[pekko] def toJava: JOutgoingConnectionBuilder

}
