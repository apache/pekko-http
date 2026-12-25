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

package org.apache.pekko.http.javadsl

import java.net.InetSocketAddress
import java.util.concurrent.{ CompletionStage, TimeUnit }

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.FiniteDuration
import scala.jdk.DurationConverters._
import scala.jdk.FutureConverters._

import org.apache.pekko
import pekko.Done
import pekko.actor.ClassicActorSystemProvider
import pekko.annotation.DoNotInherit

/**
 * Represents a prospective HTTP server binding.
 */
class ServerBinding private[http] (delegate: pekko.http.scaladsl.Http.ServerBinding) {

  /**
   * The local address of the endpoint bound by the materialization of the `connections` [[pekko.stream.javadsl.Source]].
   */
  def localAddress: InetSocketAddress = delegate.localAddress

  /**
   * Asynchronously triggers the unbinding of the port that was bound by the materialization of the `connections`
   * [[pekko.stream.javadsl.Source]]
   *
   * The produced [[java.util.concurrent.CompletionStage]] is fulfilled when the unbinding has been completed.
   */
  def unbind(): CompletionStage[Done] =
    delegate.unbind().asJava

  /**
   * Triggers "graceful" termination request being handled on this connection.
   *
   * Termination works as follows:
   *
   * 1) Unbind:
   * - the server port is unbound; no new connections will be accepted.
   *
   * 1.5) Immediately the ServerBinding `whenTerminationSignalIssued` future is completed.
   * This can be used to signal parts of the application that the http server is shutting down and they should clean up as well.
   * Note also that for more advanced shut down scenarios you may want to use the Coordinated Shutdown capabilities of Apache Pekko.
   *
   * For HTTP/2 the server sends GOAWAY and drains accepted streams instead of sending
   * a termination response. With `pekko.http.server.http2.graceful-shutdown-advisory-timeout`
   * enabled, it can accept requests already in flight during a bounded advisory round trip,
   * even on a connection with no currently active streams. This does not extend `hardDeadline`.
   *
   * The following request and response details describe HTTP/1.x.
   *
   * 2) if a connection has no "in-flight" request, it is terminated immediately, or once the responses that are still being
   *    sent have ended
   *
   * 3) Handle in-flight request:
   * - if a request is "in-flight" (being handled by user code), it is given `hardDeadline` time to complete,
   *   - if user code emits a response within the timeout, then this response is sent to the client with a `Connection: close` header and the connection is closed.
   *     - however if it is a streaming response, it is also mandated that it shall complete within the deadline, and if it does not
   *       the connection will be terminated regardless of status of the streaming response (this is because such response could be infinite,
   *       which could trap the server in a situation where it could not terminate if it were to wait for a response to "finish")
   *     - existing streaming responses must complete before the deadline as well.
   *       When the deadline is reached the connection will be terminated regardless of status of the streaming responses.
   *     - an open WebSocket connection is treated like a streaming response: it stays open until it is closed by either side,
   *       and is terminated when the deadline is reached.
   *   - if user code does not reply with a response within the deadline the server tries to send a special [[pekko.http.javadsl.settings.ServerSettings.getTerminationDeadlineExceededResponse]]
   *     HTTP response (e.g. 503 Service Unavailable). It closes the connection right after that, so the response can get lost.
   *
   * 4) Keep draining incoming requests on existing connection:
   * - No new requests will be delivered to the user handler. Requests that arrive on an existing connection are dropped:
   *   the connection is closed after the responses to the requests that were received before, at the latest when the
   *   `hardDeadline` is exceeded.
   *
   * 5) Close still existing connections
   * - Connections are terminated forcefully once the `hardDeadline` is exceeded.
   *   The `whenTerminated` future is completed as well, so the graceful termination (of the `ActorSystem` or entire JVM
   *   itself can be safely performed, as by then it is known that no connections remain alive to this server).
   *
   * Note that the termination response is configurable in [[pekko.http.javadsl.settings.ServerSettings]], and by default is an `503 Service Unavailable`,
   * with an empty response entity.
   *
   * @param hardDeadline timeout after which all requests and connections shall be forcefully terminated
   * @return completion stage which completes successfully with a marker object once all connections have been terminated
   */

  def terminate(hardDeadline: java.time.Duration): CompletionStage[HttpTerminated] = {
    delegate.terminate(FiniteDuration.apply(hardDeadline.toMillis, TimeUnit.MILLISECONDS))
      .asJava
      .asInstanceOf[CompletionStage[HttpTerminated]]
  }

  /**
   * Completes when the [[terminate]] is called and server termination is in progress.
   * Can be useful to make parts of your application aware that termination has been issued,
   * and they have [[java.time.Duration]] time remaining to clean-up before the server will forcefully close
   * existing connections.
   *
   * Note that while termination is in progress, no new connections will be accepted (i.e. termination implies prior [[unbind]]).
   */
  def whenTerminationSignalIssued: CompletionStage[java.time.Duration] =
    delegate.whenTerminationSignalIssued
      .map(deadline => deadline.time.toJava)(ExecutionContext.parasitic)
      .asJava

  /**
   * This completion stage completes when the termination process, as initiated by an [[terminate]] call has completed.
   * This means that the server is by then: unbound, and has closed all existing connections.
   *
   * This signal can for example be used to safely terminate the underlying ActorSystem.
   *
   * Note: This mechanism is currently NOT hooked into the Coordinated Shutdown mechanisms of Akka.
   *       TODO: This feature request is tracked by: https://github.com/akka/akka-http/issues/1210
   *
   * Note that this signal may be used for Coordinated Shutdown to proceed to next steps in the shutdown.
   * You may also explicitly depend on this completion stage to perform your next shutting down steps.
   */
  def whenTerminated: CompletionStage[HttpTerminated] =
    delegate.whenTerminated
      .asJava
      .asInstanceOf[CompletionStage[HttpTerminated]]

  /**
   * Adds this `ServerBinding` to the actor system's coordinated shutdown, so that [[unbind]] and [[terminate]] get
   * called appropriately before the system is shut down.
   *
   * @param hardTerminationDeadline timeout after which all requests and connections shall be forcefully terminated
   */
  def addToCoordinatedShutdown(
      hardTerminationDeadline: java.time.Duration, system: ClassicActorSystemProvider): ServerBinding = {
    delegate.addToCoordinatedShutdown(hardTerminationDeadline.toScala)(system)
    this
  }
}

/** Type used to carry meaningful information when server termination has completed successfully. */
@DoNotInherit
abstract class HttpTerminated
