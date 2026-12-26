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
import pekko.http.scaladsl.model.{
  AttributeKey,
  Http1UpgradeProtocol,
  HttpEntity,
  HttpHeader,
  HttpProtocols,
  HttpRequest,
  HttpResponse,
  StatusCodes
}
import pekko.http.scaladsl.model.headers.{ `Sec-WebSocket-Accept`, Connection, CustomHeader, Upgrade }
import pekko.stream.Attributes
import pekko.stream.scaladsl.{ Flow, Keep, Source }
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

/** INTERNAL API: an HTTP/1.1 request-boundary handshake for an explicitly registered custom protocol. */
@InternalApi
private[http] object Http1Upgrade {
  final class Registration private (protocols: Vector[Http1UpgradeProtocol]) extends Attributes.Attribute {
    def select(headers: List[HttpHeader]): Option[Http1UpgradeProtocol] =
      if (headers.exists {
          case connection: Connection => connection.hasUpgrade
          case _                      => false
        } && !headers.exists {
          case upgrade: Upgrade => upgrade.protocols.exists(p => Http1UpgradeProtocol.isBuiltIn(p.name))
          case _                => false
        }) {
        // Keep the preference order in which the client offered the protocols.
        headers.iterator.flatMap {
          case upgrade: Upgrade => upgrade.protocols.iterator
          case _                => Iterator.empty
        }.flatMap { offered =>
          protocols.find(p => offered.name.equalsIgnoreCase(p.name) && offered.version == p.version)
        }.nextOption()
      } else None
  }

  object Registration {
    def from(protocols: IterableOnce[Http1UpgradeProtocol]): Option[Registration] = {
      java.util.Objects.requireNonNull(protocols, "protocols")
      val supported = protocols.iterator.map(java.util.Objects.requireNonNull(_, "protocol")).toVector
      if (supported.isEmpty) None else Some(new Registration(supported))
    }
  }

  sealed trait ParserDecision
  final case class ContinueHttp(unread: ByteString) extends ParserDecision
  case object SwitchCommitted extends ParserDecision

  // Created by the parser, consumed only by the controller. The app's capability can refer to this identity but
  // cannot read the remainder or decide where it goes. No subsequent transport read is needed to claim these bytes.
  final class Boundary(val protocol: Http1UpgradeProtocol, unread: ByteString, resolve: ParserDecision => Unit) {
    private var pending: Option[ByteString] = Some(unread)
    @volatile private var upstreamClosed = false

    def markUpstreamClosed(): Unit = upstreamClosed = true
    def hasMoreHttpInputAfterDecline: Boolean = unread.nonEmpty || !upstreamClosed

    private def takeUnread(): Option[ByteString] = {
      val result = pending
      pending = None
      result
    }

    def decline(): Unit =
      takeUnread().foreach(bytes => resolve(ContinueHttp(bytes)))

    private[Http1Upgrade] def switchResponse(
        applicationHeaders: Seq[HttpHeader],
        createHandler: => Flow[ByteString, ByteString, Any]): HttpResponse =
      takeUnread() match {
        case None        => HttpResponse(StatusCodes.ServiceUnavailable)
        case Some(bytes) =>
          val handler =
            try java.util.Objects.requireNonNull(createHandler, "handler result")
            catch {
              case scala.util.control.NonFatal(ex) =>
                resolve(SwitchCommitted)
                throw ex
            }
          val withBoundary = Flow.fromMaterializer { (_, _) =>
            // The switch stage only materializes this flow after it has emitted the 101 and closed the old HTTP side.
            resolve(SwitchCommitted)
            if (bytes.isEmpty) handler
            else Flow[ByteString].prepend(Source.single(bytes)).via(handler)
          }
          HttpResponse(StatusCodes.SwitchingProtocols,
            headers = Upgrade(Seq(protocol.headerValue)) +: Connection("Upgrade") +:
              UpgradeToOtherProtocolResponseHeader(withBoundary) +: applicationHeaders)
      }
  }

  val boundaryKey: AttributeKey[Boundary] = AttributeKey("pekko.http.internal.h1-upgrade-boundary")
  private val offerKey: AttributeKey[Offer] = AttributeKey("pekko.http.internal.h1-upgrade-offer")
  private val acceptanceKey: AttributeKey[Acceptance] = AttributeKey("pekko.http.internal.h1-upgrade-acceptance")

  final class Offer private[Http1Upgrade] (
      private[Http1Upgrade] val boundary: Boundary,
      private[Http1Upgrade] val request: HttpRequest) {
    def protocol: Http1UpgradeProtocol = boundary.protocol

    // Only the controller can commit this response intent for its matching request.
    def accept(createHandler: HttpRequest => Flow[ByteString, ByteString, Any]): HttpResponse = {
      java.util.Objects.requireNonNull(createHandler, "handler")
      HttpResponse(StatusCodes.SwitchingProtocols).addAttribute(acceptanceKey, new Acceptance(this, createHandler))
    }
  }

  private final class Acceptance(val offer: Offer, createHandler: HttpRequest => Flow[ByteString, ByteString, Any]) {
    def handler: Flow[ByteString, ByteString, Any] = createHandler(offer.request)
  }

  def attachOffer(request: HttpRequest): HttpRequest =
    request.attribute(boundaryKey) match {
      case Some(boundary) =>
        val original = request.removeAttribute(boundaryKey)
        original.addAttribute(offerKey, new Offer(boundary, original))
      case None => request
    }

  def offerFor(request: HttpRequest): Option[Offer] = request.attribute(offerKey)

  private val negotiationHeaders =
    Set("connection", "upgrade", "content-length", "content-type", "transfer-encoding", "trailer",
      "upgradetootherprotocolresponseheader")

  def decide(boundary: Option[Boundary], response: HttpResponse, canSwitch: Boolean): HttpResponse = {
    val acceptance = response.attribute(acceptanceKey)
    val isSwitching = response.status == StatusCodes.SwitchingProtocols

    if (canSwitch && isSwitching && response.protocol == HttpProtocols.`HTTP/1.1` &&
      response.entity == HttpEntity.Empty && !response.headers.exists(h => negotiationHeaders(h.lowercaseName))) {
      acceptance match {
        case Some(accepted) if boundary.contains(accepted.offer.boundary) =>
          return accepted.offer.boundary.switchResponse(response.headers, accepted.handler)
        case _ =>
      }
    }

    boundary.foreach(_.decline())
    if (isSwitching && (boundary.isDefined || acceptance.isDefined))
      HttpResponse(StatusCodes.ServiceUnavailable)
    else if (acceptance.isDefined) response.removeAttribute(acceptanceKey)
    else response
  }
}
