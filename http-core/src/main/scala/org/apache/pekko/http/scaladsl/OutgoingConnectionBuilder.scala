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
import pekko.NotUsed
import pekko.annotation.{ ApiMayChange, DoNotInherit, InternalApi }
import pekko.event.LoggingAdapter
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
   * Creates a direct HTTP/2 TLS connection with an independent retirement result.
   * Retirement stops admitting requests and lets already admitted responses drain until the completion timeout.
   * A request buffered by the caller is not necessarily admitted.
   *
   * This method requires the Pekko-supplied connection builder.
   *
   * @since 2.1.0
   */
  @ApiMayChange
  def http2WithRetirement(): Flow[HttpRequest, HttpResponse, Http2ClientConnection] =
    throw new UnsupportedOperationException("HTTP/2 retirement requires a Pekko HTTP connection builder")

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
   * Creates a direct HTTP/2 prior-knowledge plaintext connection with an independent retirement result.
   * Retirement stops admitting requests and lets already admitted responses drain until the completion timeout.
   * A request buffered by the caller is not necessarily admitted.
   *
   * This method requires the Pekko-supplied connection builder.
   *
   * @since 2.1.0
   */
  @ApiMayChange
  def http2WithPriorKnowledgeAndRetirement(): Flow[HttpRequest, HttpResponse, Http2ClientConnection] =
    throw new UnsupportedOperationException("HTTP/2 retirement requires a Pekko HTTP connection builder")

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
   * Use a custom [[HttpsConnectionContext]] for the connection.
   * Only applicable for `https()` and `http2()`, overrides `defaultHttpsContext`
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
