/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.engine.http2

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.http.impl.engine.http2.RequestParsing.ParseRequestResult
import pekko.http.scaladsl.model.{ AttributeKey, HttpRequest, HttpResponse, RequestResponseAssociation, StatusCodes }
import pekko.stream.scaladsl.{ BidiFlow, Sink }
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }
import pekko.stream.{ Attributes, BidiShape, Inlet, Outlet }

/**
 * INTERNAL API
 */
@InternalApi
private[http2] object RequestErrorFlow {

  /**
   * Marks the `400 Bad Request` response generated for a malformed request. RFC 9113 section 8.1.1 makes a malformed
   * request a stream error of type `PROTOCOL_ERROR` and allows a response to be sent before the stream is reset, so
   * the stream handling resets the stream after this response if the peer has not finished its request by then.
   *
   * It is a `RequestResponseAssociation` only so that `ResponseRendering` passes it on with the rendered response.
   */
  object MalformedRequest extends RequestResponseAssociation

  val MalformedRequestKey = AttributeKey[MalformedRequest.type]("x-http2-malformed-request")

  private val _bidiFlow = BidiFlow.fromGraph(new RequestErrorFlow)
  def apply(): BidiFlow[HttpResponse, HttpResponse, ParseRequestResult, HttpRequest, NotUsed] = _bidiFlow

}

/**
 * INTERNAL API
 */
@InternalApi
private[http2] final class RequestErrorFlow
    extends GraphStage[BidiShape[HttpResponse, HttpResponse, ParseRequestResult, HttpRequest]] {

  val requestIn = Inlet[ParseRequestResult]("requestIn")
  val requestOut = Outlet[HttpRequest]("requestOut")
  val responseIn = Inlet[HttpResponse]("responseIn")
  val responseOut = Outlet[HttpResponse]("responseOut")

  override val shape: BidiShape[HttpResponse, HttpResponse, ParseRequestResult, HttpRequest] =
    BidiShape(responseIn, responseOut, requestIn, requestOut)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
    private def respondWithoutDispatch(response: HttpResponse, streamId: Int): Unit = {
      emit(responseOut, response.addAttribute(Http2.streamId, streamId))
      pull(requestIn)
    }

    setHandlers(requestIn, requestOut,
      new InHandler with OutHandler {
        override def onPush(): Unit = {
          grab(requestIn) match {
            case RequestParsing.OkRequest(request)         => push(requestOut, request)
            case RequestParsing.BadRequest(info, streamId) =>
              respondWithoutDispatch(
                HttpResponse(StatusCodes.BadRequest, entity = info.summary)
                  .addAttribute(RequestErrorFlow.MalformedRequestKey, RequestErrorFlow.MalformedRequest),
                streamId)
            case RequestParsing.MethodNotImplemented(streamId, entity) =>
              // No application will consume this entity. Drain it independently of the response (RFC 9113, 8.1).
              val _ = entity.discardBytes(subFusingMaterializer)
              respondWithoutDispatch(HttpResponse(StatusCodes.NotImplemented, entity = "Unsupported HTTP method"),
                streamId)
            case RequestParsing.RefusedRequest(status, info, streamId, entity) =>
              // The request is well-formed, so its response is not marked as the one for a malformed request and
              // the stream is not reset with PROTOCOL_ERROR. Nobody wants the entity either: once it is cancelled, the
              // stream handling ends the request with NO_ERROR after the response if the peer is still sending it
              // (RFC 9113, 8.1).
              entity.dataBytes.runWith(Sink.cancelled)(subFusingMaterializer)
              respondWithoutDispatch(HttpResponse(status, entity = info.summary), streamId)
          }
        }

        override def onPull(): Unit = pull(requestIn)
      })
    setHandlers(responseIn, responseOut,
      new InHandler with OutHandler {
        override def onPush(): Unit = push(responseOut, grab(responseIn))
        override def onPull(): Unit = if (!hasBeenPulled(responseIn)) pull(responseIn)
      })

  }
}
