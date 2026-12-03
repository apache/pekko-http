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

package org.apache.pekko.http.javadsl.model.ws

import java.util.Optional
import java.util.concurrent.CompletionStage
import java.util.function.{ Function, Predicate }

import scala.concurrent.ExecutionContext
import scala.jdk.FutureConverters._
import scala.jdk.OptionConverters._

import org.apache.pekko
import pekko.http.impl.engine.ws.FrameOutHandler
import pekko.http.impl.util.JavaMapping.Implicits._
import pekko.http.javadsl.model._
import pekko.http.scaladsl.model.ws.{ WebSocketUpgrade => ScalaWebSocketUpgrade }
import pekko.stream.javadsl.Flow

object WebSocket {
  private val CompressEveryMessage: Predicate[Message] = _ => true

  /**
   * Accepts a native WebSocket upgrade with ordered data and Close commands and the default
   * compression behavior. The factory receives the separate peer Close result when materialized.
   *
   * @since 2.1.0
   */
  def handleCommandsWith(
      upgrade: WebSocketUpgrade,
      createHandler: Function[? >: CompletionStage[Optional[WebSocketPeerClose]],
        ? <: Flow[? >: Message, ? <: WebSocketCommand, ?]]): HttpResponse =
    handleCommandsWith(upgrade, createHandler, Optional.empty[String](), true, CompressEveryMessage)

  /**
   * Accepts a native WebSocket upgrade with an optional offered subprotocol and compression filter.
   * The factory runs once per accepted connection on materialization and receives a peer Close stage.
   * On successful completion, the stage contains the first valid Close observed from the peer,
   * including a Close without a status code, or an empty `Optional` if no valid Close was observed.
   * Handler setup failure can complete the stage exceptionally. No ordering is guaranteed between
   * competing terminal events. The stage does not report a locally sent Close or confirm transport
   * closure. Do not synchronously await it from the factory. The factory and compression
   * filter may accept supertypes of the peer Close stage and message, respectively.
   *
   * @see #handleCommandsWith(WebSocketUpgrade,java.util.function.Function)
   *
   * @since 2.1.0
   */
  def handleCommandsWith(
      upgrade: WebSocketUpgrade,
      createHandler: Function[? >: CompletionStage[Optional[WebSocketPeerClose]],
        ? <: Flow[? >: Message, ? <: WebSocketCommand, ?]],
      subprotocol: Optional[String],
      compressionEnabled: Boolean,
      shouldCompress: Predicate[? >: Message]): HttpResponse = {
    require(createHandler ne null, "The WebSocket handler factory must not be null")
    require(shouldCompress ne null, "The WebSocket compression filter must not be null")
    upgrade match {
      case scalaUpgrade: ScalaWebSocketUpgrade =>
        ScalaWebSocketUpgrade.handleCommands(
          scalaUpgrade,
          peerClose => {
            val javaPeerClose = peerClose.map(_.map[WebSocketPeerClose](close => close).toJava)(
              ExecutionContext.parasitic).asJava
            val handler: pekko.stream.scaladsl.Flow[Message, WebSocketCommand, Any] =
              createHandler.apply(javaPeerClose).asScala
            handler.map(_.asScala)
          },
          subprotocol.toScala,
          compressionEnabled,
          message => shouldCompress.test(message))
      case _ => throw new IllegalArgumentException("WebSocket commands require a native Pekko HTTP upgrade")
    }
  }

  /**
   * If a given request is a WebSocket request a response accepting the request is returned using the given handler to
   * handle the WebSocket message stream. If the request wasn't a WebSocket request a response with status code 400 is
   * returned.
   */
  def handleWebSocketRequestWith(request: HttpRequest, handler: Flow[? >: Message, ? <: Message, ?]): HttpResponse =
    request.asScala.attribute(AttributeKeys.webSocketUpgrade) match {
      case Some(header) => header.handleMessagesWith(handler)
      case None         => HttpResponse.create().withStatus(StatusCodes.BAD_REQUEST).withEntity("Expected WebSocket request")
    }

  /**
   * Sets the Close status and reason sent by a server WebSocket message handler when its outgoing stream
   * completes normally before the peer initiates closing. Apply this to the response returned by any message
   * handler overload; it does not change the negotiated subprotocol, compression, peer-initiated closes or failures.
   * Other responses are rendered normally. The status must be permitted for servers by RFC 6455, and the reason
   * must encode to at most 123 UTF-8 bytes.
   *
   * @since 2.1.0
   */
  def withCompletionClose(response: HttpResponse, closeCode: Int, closeReason: String): HttpResponse =
    response.addAttribute(FrameOutHandler.completionCloseKey,
      FrameOutHandler.completionClose(closeCode, closeReason))
}
