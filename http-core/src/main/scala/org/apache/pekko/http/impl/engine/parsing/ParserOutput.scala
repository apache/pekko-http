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

package org.apache.pekko.http.impl.engine.parsing

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.http.IllegalRequestContext
import pekko.http.impl.engine.rendering.RequestEntityProgress
import pekko.http.impl.util.StreamUtils
import pekko.http.scaladsl.model._
import pekko.stream.scaladsl.Source
import pekko.util.ByteString

/**
 * INTERNAL API
 */
@InternalApi
private[http] sealed trait ParserOutput

/**
 * INTERNAL API
 */
@InternalApi
private[http] object ParserOutput {
  sealed trait RequestOutput extends ParserOutput
  sealed trait ResponseOutput extends ParserOutput
  sealed trait MessageStart extends ParserOutput
  sealed trait MessageOutput extends RequestOutput with ResponseOutput
  sealed trait ErrorOutput extends MessageOutput

  // Private parser-to-controller metadata, stripped before constructing the application's HttpRequest.
  private[http] val ExplicitHttp10Close: AttributeKey[Unit] =
    AttributeKey[Unit]("pekko.http.internal.explicit-http10-close")

  // Private server-to-routing marker for requests whose wire method was HEAD and was rewritten to GET
  // under `transparent-head-requests`.
  private[http] val TranslatedHeadRequest: AttributeKey[Unit] =
    AttributeKey[Unit]("pekko.http.internal.translated-head-request")

  final case class RequestStart(
      method: HttpMethod,
      uri: Uri,
      protocol: HttpProtocol,
      attributes: Map[AttributeKey[?], ?],
      headers: List[HttpHeader],
      createEntity: EntityCreator[RequestOutput, RequestEntity],
      expect100Continue: Boolean,
      closeRequested: Boolean) extends MessageStart with RequestOutput {
    // Set by the parser before emitting. The server validates the original instance before calling copy.
    private[http] var rawRequestTarget: Option[ByteString] = None
  }

  final case class ResponseStart(
      statusCode: StatusCode,
      protocol: HttpProtocol,
      attributes: Map[AttributeKey[?], ?],
      headers: List[HttpHeader],
      createEntity: EntityCreator[ResponseOutput, ResponseEntity],
      closeRequested: Boolean) extends MessageStart with ResponseOutput {
    // Set by the parser before emitting, `null` if there is nothing to know about the request.
    private[http] var requestEntityProgress: RequestEntityProgress = null
  }

  case object MessageEnd extends MessageOutput

  final case class EntityPart(data: ByteString) extends MessageOutput

  final case class EntityChunk(chunk: HttpEntity.ChunkStreamPart) extends MessageOutput

  final case class MessageStartError(
      status: StatusCode,
      info: ErrorInfo,
      context: IllegalRequestContext = IllegalRequestContext.empty) extends MessageStart with ErrorOutput

  final case class EntityStreamError(info: ErrorInfo) extends ErrorOutput

  //////////// meta messages ///////////

  case object StreamEnd extends MessageOutput

  case object NeedMoreData extends MessageOutput

  case object NeedNextRequestMethod extends ResponseOutput

  final case class RemainingBytes(bytes: ByteString) extends ResponseOutput

  //////////////////////////////////////

  sealed abstract class EntityCreator[-A <: ParserOutput, +B <: HttpEntity] extends (Source[A, NotUsed] => B)

  /**
   * An entity creator that uses the given entity directly and ignores the passed-in source.
   */
  final case class StrictEntityCreator[-A <: ParserOutput, +B <: UniversalEntity](
      entity: B) extends EntityCreator[A, B] {
    def apply(parts: Source[A, NotUsed]) = {
      // We might need to drain stray empty tail streams which will be read by no one.
      StreamUtils.cancelSource(parts)(StreamUtils.OnlyRunInGraphInterpreterContext) // only called within Http graphs stages
      entity
    }
  }

  /**
   * An entity creator that creates the entity from the a source of parts.
   */
  final case class StreamedEntityCreator[-A <: ParserOutput, +B <: HttpEntity](creator: Source[A, NotUsed] => B)
      extends EntityCreator[A, B] {
    def apply(parts: Source[A, NotUsed]) = creator(parts)
  }
}
