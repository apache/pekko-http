/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2018-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.engine.server

import scala.concurrent.{ Future, Promise }

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.impl.engine.ws.FrameOutHandler
import pekko.http.scaladsl.model.{ HttpHeader, HttpResponse }
import pekko.http.scaladsl.model.headers.{ `Sec-WebSocket-Accept`, CustomHeader }
import pekko.stream.Attributes
import pekko.stream.scaladsl.{ Flow, Keep }
import pekko.util.ByteString

/**
 * Internal API
 */
@InternalApi
private[http] sealed abstract class ProtocolSwitchResponseHeader
    extends InternalCustomHeader("UpgradeToOtherProtocolResponseHeader") {
  def handler: Flow[ByteString, ByteString, Any]

  /**
   * Completed with the terminator of the stages of the other protocol once they have taken over the connection, or
   * `None` if a termination of the server does not reach them.
   */
  def terminator: Option[Future[ServerTerminator]] = None

  final def handlerFor(response: HttpResponse): Flow[ByteString, ByteString, Any] =
    response.attribute(FrameOutHandler.completionCloseKey).fold(handler)(close =>
      handler.addAttributes(Attributes(close)))
}

/** Internal API */
@InternalApi
private[http] final case class UpgradeToOtherProtocolResponseHeader(handler: Flow[ByteString, ByteString, Any])
    extends ProtocolSwitchResponseHeader

/**
 * Internal API
 *
 * @param http2Terminator completed with the terminator of the HTTP/2 stages once they have taken over the connection
 */
@InternalApi
private[http] final class Http2UpgradeResponseHeader(
    val handler: Flow[ByteString, ByteString, Any],
    http2Terminator: Future[ServerTerminator])
    extends ProtocolSwitchResponseHeader {
  override def terminator: Option[Future[ServerTerminator]] = Some(http2Terminator)
}

/** Internal API */
@InternalApi
private[http] final class WebSocketUpgradeResponseHeader(
    webSocketHandler: Flow[ByteString, ByteString, Any],
    accept: `Sec-WebSocket-Accept`)
    extends ProtocolSwitchResponseHeader {

  private val webSocketTerminator = Promise[ServerTerminator]()
  override def terminator: Option[Future[ServerTerminator]] = Some(webSocketTerminator.future)

  val handler: Flow[ByteString, ByteString, Any] =
    WebSocketTerminatorStage.flow
      .joinMat(webSocketHandler)(Keep.left)
      .mapMaterializedValue(webSocketTerminator.trySuccess)

  def headersWithGeneratedAccept(headers: Seq[HttpHeader]): Seq[HttpHeader] = {
    val result = List.newBuilder[HttpHeader]
    val acceptName = accept.lowercaseName
    var emittedAccept = false
    headers.foreach { header =>
      if (!header.is(acceptName)) result += header
      else if (!emittedAccept) {
        result += accept
        emittedAccept = true
      }
    }
    if (!emittedAccept) result += accept
    result.result()
  }
}

/**
 * Internal API
 */
@InternalApi
private[http] abstract class InternalCustomHeader(val name: String) extends CustomHeader {
  final def renderInRequests = false
  final def renderInResponses = false
  def value: String = ""
}
