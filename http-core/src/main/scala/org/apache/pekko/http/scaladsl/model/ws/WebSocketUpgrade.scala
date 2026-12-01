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

package org.apache.pekko.http.scaladsl.model.ws

import java.lang.Iterable
import java.util.function.{ Predicate => JPredicate }

import scala.concurrent.Future

import org.apache.pekko
import pekko.NotUsed
import pekko.http.impl.engine.ws.{ FrameOutHandler, Handshake }
import pekko.http.impl.util.JavaMapping
import pekko.http.javadsl.{ model => jm }
import pekko.http.scaladsl.model.HttpResponse
import pekko.stream._

/**
 * An attribute that will be added to an WebSocket upgrade HttpRequest that
 * enables a request handler to upgrade this connection to a WebSocket connection and
 * registers a WebSocket handler.
 *
 * This is a low-level API. You might want to use `handleWebSocketMessages` instead as documented
 * at https://pekko.apache.org/docs/pekko-http/current/server-side/websocket-support.html#routing-support
 */
trait WebSocketUpgrade extends jm.ws.WebSocketUpgrade {

  /**
   * The subprotocols offered by the client. Subprotocol names are matched case-sensitively.
   *
   * See RFC 6455 section 4.1 (https://www.rfc-editor.org/rfc/rfc6455.html#section-4.1)
   * and RFC 7936 section 2 (https://www.rfc-editor.org/rfc/rfc7936.html#section-2).
   */
  def requestedProtocols: Seq[String]

  /**
   * The high-level interface to create a WebSocket server based on "messages".
   *
   * Returns a response to return in a request handler that will signal the
   * low-level HTTP implementation to upgrade the connection to WebSocket and
   * use the supplied handler to handle incoming WebSocket messages.
   *
   * Optionally, a subprotocol out of the ones requested by the client can be chosen.
   */
  def handleMessages(
      handlerFlow: Graph[FlowShape[Message, Message], Any],
      subprotocol: Option[String] = None): HttpResponse

  /**
   * The high-level interface to create a WebSocket server based on "messages".
   *
   * Returns a response to return in a request handler that will signal the
   * low-level HTTP implementation to upgrade the connection to WebSocket and
   * use the supplied handler to handle incoming WebSocket messages.
   *
   * Optionally, a subprotocol out of the ones requested by the client can be chosen.
   * The `compressionEnabled` flag allows declining negotiated WebSocket compression
   * for this accepted WebSocket.
   *
   * @since 2.0.0
   */
  def handleMessages(
      handlerFlow: Graph[FlowShape[Message, Message], Any],
      subprotocol: Option[String],
      compressionEnabled: Boolean): HttpResponse =
    handleMessages(handlerFlow, subprotocol)

  /**
   * The high-level interface to create a WebSocket server based on "messages".
   *
   * If `permessage-deflate` is negotiated, `shouldCompress` is evaluated synchronously once for each outbound text or
   * binary message. The result applies to every fragment of that message. Returning `true` compresses the message and
   * returning `false` sends it uncompressed. The filter is not invoked for control frames or when compression was not
   * negotiated, and it does not affect inbound messages or whether compression is negotiated.
   *
   * The filter should be fast and non-blocking; if it throws, the WebSocket stream fails. For streamed messages, the
   * complete payload and its final size are not available when the filter is evaluated.
   *
   * @since 2.0.0
   */
  def handleMessages(
      handlerFlow: Graph[FlowShape[Message, Message], Any],
      shouldCompress: Message => Boolean): HttpResponse =
    handleMessages(handlerFlow, None, shouldCompress)

  /**
   * The high-level interface to create a WebSocket server based on "messages".
   *
   * Optionally, a subprotocol out of the ones requested by the client can be chosen. If `permessage-deflate` is
   * negotiated, `shouldCompress` is evaluated synchronously once for each outbound text or binary message. The result
   * applies to every fragment of that message. Returning `true` compresses the message and returning `false` sends it
   * uncompressed. The filter is not invoked for control frames or when compression was not negotiated, and it does not
   * affect inbound messages or whether compression is negotiated.
   *
   * The filter should be fast and non-blocking; if it throws, the WebSocket stream fails. For streamed messages, the
   * complete payload and its final size are not available when the filter is evaluated.
   *
   * @since 2.0.0
   */
  def handleMessages(
      handlerFlow: Graph[FlowShape[Message, Message], Any],
      subprotocol: Option[String],
      shouldCompress: Message => Boolean): HttpResponse =
    handleMessages(handlerFlow, subprotocol)

  /**
   * The high-level interface to create a WebSocket server based on "messages".
   *
   * Returns a response to return in a request handler that will signal the
   * low-level HTTP implementation to upgrade the connection to WebSocket and
   * use the supplied inSink to consume messages received from the client and
   * the supplied outSource to produce message to sent to the client.
   *
   * Optionally, a subprotocol out of the ones requested by the client can be chosen.
   */
  def handleMessagesWithSinkSource(
      inSink: Graph[SinkShape[Message], Any],
      outSource: Graph[SourceShape[Message], Any],
      subprotocol: Option[String] = None): HttpResponse =
    handleMessages(scaladsl.Flow.fromSinkAndSource(inSink, outSource), subprotocol)

  /**
   * The high-level interface to create a WebSocket server based on "messages".
   *
   * Returns a response to return in a request handler that will signal the
   * low-level HTTP implementation to upgrade the connection to WebSocket and
   * use the supplied inSink to consume messages received from the client and
   * the supplied outSource to produce message to sent to the client.
   *
   * Optionally, a subprotocol out of the ones requested by the client can be chosen.
   * The `compressionEnabled` flag allows declining negotiated WebSocket compression
   * for this accepted WebSocket.
   *
   * @since 2.0.0
   */
  def handleMessagesWithSinkSource(
      inSink: Graph[SinkShape[Message], Any],
      outSource: Graph[SourceShape[Message], Any],
      subprotocol: Option[String],
      compressionEnabled: Boolean): HttpResponse =
    handleMessages(scaladsl.Flow.fromSinkAndSource(inSink, outSource), subprotocol, compressionEnabled)

  /**
   * The high-level interface to create a WebSocket server based on "messages".
   *
   * If `permessage-deflate` is negotiated, `shouldCompress` is evaluated synchronously once for each outbound text or
   * binary message. The result applies to every fragment of that message. Returning `true` compresses the message and
   * returning `false` sends it uncompressed. The filter is not invoked for control frames or when compression was not
   * negotiated, and it does not affect inbound messages or whether compression is negotiated.
   *
   * The filter should be fast and non-blocking; if it throws, the WebSocket stream fails. For streamed messages, the
   * complete payload and its final size are not available when the filter is evaluated.
   *
   * @since 2.0.0
   */
  def handleMessagesWithSinkSource(
      inSink: Graph[SinkShape[Message], Any],
      outSource: Graph[SourceShape[Message], Any],
      shouldCompress: Message => Boolean): HttpResponse =
    handleMessages(scaladsl.Flow.fromSinkAndSource(inSink, outSource), None, shouldCompress)

  /**
   * The high-level interface to create a WebSocket server based on "messages".
   *
   * Optionally, a subprotocol out of the ones requested by the client can be chosen. If `permessage-deflate` is
   * negotiated, `shouldCompress` is evaluated synchronously once for each outbound text or binary message. The result
   * applies to every fragment of that message. Returning `true` compresses the message and returning `false` sends it
   * uncompressed. The filter is not invoked for control frames or when compression was not negotiated, and it does not
   * affect inbound messages or whether compression is negotiated.
   *
   * The filter should be fast and non-blocking; if it throws, the WebSocket stream fails. For streamed messages, the
   * complete payload and its final size are not available when the filter is evaluated.
   *
   * @since 2.0.0
   */
  def handleMessagesWithSinkSource(
      inSink: Graph[SinkShape[Message], Any],
      outSource: Graph[SourceShape[Message], Any],
      subprotocol: Option[String],
      shouldCompress: Message => Boolean): HttpResponse =
    handleMessages(scaladsl.Flow.fromSinkAndSource(inSink, outSource), subprotocol, shouldCompress)

  import scala.jdk.CollectionConverters._

  /**
   * Java API
   */
  def getRequestedProtocols(): Iterable[String] = requestedProtocols.asJava

  /**
   * Java API
   */
  def handleMessagesWith(
      handlerFlow: Graph[? <: FlowShape[? >: jm.ws.Message, ? <: jm.ws.Message], ? <: Any]): HttpResponse =
    handleMessages(javaFlowToScala(handlerFlow))

  /**
   * Java API
   *
   * @since 2.0.0
   */
  def handleMessagesWith(
      handlerFlow: Graph[? <: FlowShape[? >: jm.ws.Message, ? <: jm.ws.Message], ? <: Any],
      compressionEnabled: Boolean): HttpResponse =
    handleMessages(javaFlowToScala(handlerFlow), None, compressionEnabled)

  /**
   * Java API
   *
   * @since 2.0.0
   */
  override def handleMessagesWith(
      handlerFlow: Graph[? <: FlowShape[? >: jm.ws.Message, ? <: jm.ws.Message], ? <: Any],
      shouldCompress: JPredicate[jm.ws.Message]): HttpResponse =
    handleMessages(javaFlowToScala(handlerFlow), message => shouldCompress.test(message))

  /**
   * Java API
   */
  def handleMessagesWith(
      handlerFlow: Graph[? <: FlowShape[? >: jm.ws.Message, ? <: jm.ws.Message], ? <: Any], subprotocol: String)
      : HttpResponse =
    handleMessages(javaFlowToScala(handlerFlow), subprotocol = Some(subprotocol))

  /**
   * Java API
   *
   * @since 2.0.0
   */
  def handleMessagesWith(
      handlerFlow: Graph[? <: FlowShape[? >: jm.ws.Message, ? <: jm.ws.Message], ? <: Any],
      subprotocol: String,
      compressionEnabled: Boolean): HttpResponse =
    handleMessages(javaFlowToScala(handlerFlow), subprotocol = Some(subprotocol), compressionEnabled)

  /**
   * Java API
   *
   * @since 2.0.0
   */
  override def handleMessagesWith(
      handlerFlow: Graph[? <: FlowShape[? >: jm.ws.Message, ? <: jm.ws.Message], ? <: Any],
      subprotocol: String,
      shouldCompress: JPredicate[jm.ws.Message]): HttpResponse =
    handleMessages(javaFlowToScala(handlerFlow), Some(subprotocol), message => shouldCompress.test(message))

  /**
   * Java API
   */
  def handleMessagesWith(inSink: Graph[? <: SinkShape[? >: jm.ws.Message], ? <: Any],
      outSource: Graph[? <: SourceShape[? <: jm.ws.Message], ? <: Any]): HttpResponse =
    handleMessages(createScalaFlow(inSink, outSource))

  /**
   * Java API
   *
   * @since 2.0.0
   */
  def handleMessagesWith(
      inSink: Graph[? <: SinkShape[? >: jm.ws.Message], ? <: Any],
      outSource: Graph[? <: SourceShape[? <: jm.ws.Message], ? <: Any],
      compressionEnabled: Boolean): HttpResponse =
    handleMessages(createScalaFlow(inSink, outSource), None, compressionEnabled)

  /**
   * Java API
   *
   * @since 2.0.0
   */
  override def handleMessagesWith(
      inSink: Graph[? <: SinkShape[? >: jm.ws.Message], ? <: Any],
      outSource: Graph[? <: SourceShape[? <: jm.ws.Message], ? <: Any],
      shouldCompress: JPredicate[jm.ws.Message]): HttpResponse =
    handleMessages(createScalaFlow(inSink, outSource), message => shouldCompress.test(message))

  /**
   * Java API
   *
   * @since 2.0.0
   */
  def handleMessagesWith(
      inSink: Graph[? <: SinkShape[? >: jm.ws.Message], ? <: Any],
      outSource: Graph[? <: SourceShape[? <: jm.ws.Message], ? <: Any],
      subprotocol: String): HttpResponse =
    handleMessages(createScalaFlow(inSink, outSource), subprotocol = Some(subprotocol))

  /**
   * Java API
   *
   * @since 2.0.0
   */
  def handleMessagesWith(
      inSink: Graph[? <: SinkShape[? >: jm.ws.Message], ? <: Any],
      outSource: Graph[? <: SourceShape[? <: jm.ws.Message], ? <: Any],
      subprotocol: String,
      compressionEnabled: Boolean): HttpResponse =
    handleMessages(createScalaFlow(inSink, outSource), subprotocol = Some(subprotocol), compressionEnabled)

  /**
   * Java API
   *
   * @since 2.0.0
   */
  override def handleMessagesWith(
      inSink: Graph[? <: SinkShape[? >: jm.ws.Message], ? <: Any],
      outSource: Graph[? <: SourceShape[? <: jm.ws.Message], ? <: Any],
      subprotocol: String,
      shouldCompress: JPredicate[jm.ws.Message]): HttpResponse =
    handleMessages(createScalaFlow(inSink, outSource), Some(subprotocol), message => shouldCompress.test(message))

  // Graph and the stream shapes are declared variant, so widening the wildcard types to the exact types is safe
  // (Scala 3 does not infer this subtyping for the nested wildcards, hence the casts)
  private def javaFlowToScala(handlerFlow: Graph[? <: FlowShape[? >: jm.ws.Message, ? <: jm.ws.Message], ? <: Any])
      : Graph[FlowShape[Message, Message], Any] =
    JavaMapping.toScala(handlerFlow.asInstanceOf[Graph[FlowShape[jm.ws.Message, jm.ws.Message], Any]])

  private def createScalaFlow(inSink: Graph[? <: SinkShape[? >: jm.ws.Message], ? <: Any],
      outSource: Graph[? <: SourceShape[? <: jm.ws.Message], ? <: Any]): Graph[FlowShape[Message, Message], NotUsed] =
    JavaMapping.toScala(scaladsl.Flow.fromSinkAndSourceMat(inSink.asInstanceOf[Graph[SinkShape[jm.ws.Message], Any]],
      outSource.asInstanceOf[Graph[SourceShape[jm.ws.Message], Any]])(scaladsl.Keep.none): Graph[FlowShape[
        jm.ws.Message, jm.ws.Message], NotUsed])
}

object WebSocketUpgrade {
  private val CompressEveryMessage: Message => Boolean = _ => true

  /**
   * Accepts a native WebSocket upgrade with an ordered stream of data and Close commands.
   *
   * The handler factory is invoked once when the accepted connection is materialized, not when
   * creating the response. Its future observes the first valid peer Close without waiting for the
   * application outbound stream to finish. Keep consuming incoming messages so the connection can
   * progress. A Close without a status is distinct from termination without observing a Close (`None`).
   * A handler setup failure may fail this future. Do not wait for it synchronously in the factory.
   *
   * The selected subprotocol must be offered by the peer. When compression is enabled and negotiated,
   * the compression filter applies to outbound data messages only, as with `handleMessages`.
   *
   * @throws IllegalArgumentException if the upgrade is not a native Pekko HTTP upgrade, or if the
   *         selected subprotocol was not offered by the peer.
   * @since 2.1.0
   */
  def handleCommands(
      upgrade: WebSocketUpgrade,
      createHandler: Future[Option[WebSocketPeerClose]] => scaladsl.Flow[Message, WebSocketCommand, Any],
      subprotocol: Option[String] = None,
      compressionEnabled: Boolean = true,
      shouldCompress: Message => Boolean = CompressEveryMessage): HttpResponse = {
    require(createHandler ne null, "The WebSocket handler factory must not be null")
    require(shouldCompress ne null, "The WebSocket compression filter must not be null")
    upgrade match {
      case native: Handshake.Server.CommandUpgrade =>
        native.handleCommands(createHandler, subprotocol, compressionEnabled, shouldCompress)
      case _ => throw new IllegalArgumentException("WebSocket commands require a native Pekko HTTP upgrade")
    }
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
