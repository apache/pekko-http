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

package org.apache.pekko.http.scaladsl.coding

import scala.concurrent.Future

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.http.impl.util.StreamUtils
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers._
import pekko.stream.{ FlowShape, Graph, Materializer }
import pekko.stream.scaladsl.{ Flow, Sink, Source }
import pekko.stream.stage.GraphStage
import pekko.util.ByteString

trait Encoder {
  def encoding: HttpEncoding

  def messageFilter: HttpMessage => Boolean

  /**
   * Encodes a message unless it already declares a Content-Encoding, including an application-provided raw header.
   * HTTP/1.0 messages with a known entity length are left unchanged.
   * Encoding removes any explicit Content-Length header because it describes the entity before it was encoded.
   */
  def encodeMessage(message: HttpMessage): message.Self =
    Encoder.encodeMessageWithFlow(message, encoding, messageFilter)(singleUseEncoderFlow())

  def encodeData[T](t: T)(implicit mapper: DataMapper[T]): T =
    mapper.transformDataBytes(t, Flow.fromGraph(singleUseEncoderFlow()))

  def encoderFlow: Flow[ByteString, ByteString, NotUsed] =
    Flow.fromMaterializer { (_, _) => Flow.fromGraph(singleUseEncoderFlow()) }
      .mapMaterializedValue(_ => NotUsed)

  def encodeAsync(input: ByteString)(implicit mat: Materializer): Future[ByteString] =
    Source.single(input).via(singleUseEncoderFlow()).runWith(Sink.fold(ByteString.empty)(_ ++ _))

  @InternalApi
  private[http] def newCompressor: Compressor

  private def singleUseEncoderFlow(): GraphStage[FlowShape[ByteString, ByteString]] = {
    val compressor = newCompressor

    def encodeChunk(bytes: ByteString): ByteString = compressor.compressAndFlush(bytes)
    def finish(): ByteString = compressor.finish()

    StreamUtils.byteStringTransformer(encodeChunk, () => finish(), () => compressor.cleanup())
  }
}

object Encoder {
  private[coding] def encodeMessageWithFlow(
      message: HttpMessage,
      encoding: => HttpEncoding,
      messageFilter: HttpMessage => Boolean)(
      flow: => Graph[FlowShape[ByteString, ByteString], ?]): message.Self =
    // Encoding a known-length entity would produce a chunked entity,
    // which HTTP/1.0 does not support.
    if (message.protocol == HttpProtocols.`HTTP/1.0` && message.entity.contentLengthOption.isDefined)
      message.self
    else if (messageFilter(message) && !message.headers.exists(isContentEncodingHeader))
      message.transformEntityDataBytes(Flow.fromGraph(flow)).withHeaders(
        `Content-Encoding`(encoding) +: message.headers.filterNot(isContentLengthHeader))
    else message.self

  val DefaultFilter: HttpMessage => Boolean = {
    case req: HttpRequest                    => isCompressible(req)
    case res @ HttpResponse(status, _, _, _) => isCompressible(res) && status.allowsEntity
  }
  private[coding] def isCompressible(msg: HttpMessage): Boolean =
    msg.entity.contentType.mediaType.isCompressible

  /**
   * Matches a `Content-Encoding` header by name, so that a `RawHeader` is treated like the modeled header.
   * Shared by `Encoder.encodeMessage` and `Decoder.decodeMessage` to keep both sides consistent.
   */
  private[coding] val isContentEncodingHeader: HttpHeader => Boolean = _.is(`Content-Encoding`.lowercaseName)

  /**
   * Matches a `Content-Length` header by name, so that a `RawHeader` is treated like the modeled header.
   * An explicit one no longer describes the entity after `Encoder.encodeMessage` or `Decoder.decodeMessage`.
   */
  private[coding] val isContentLengthHeader: HttpHeader => Boolean = _.is(`Content-Length`.lowercaseName)
}

/** A stateful object representing ongoing compression. */
@InternalApi
@deprecated("Compressor is internal API and will be moved or removed in the future.", since = "Akka HTTP 10.2.0")
abstract class Compressor {

  /**
   * Compresses the given input and returns compressed data. The implementation
   * can and will choose to buffer output data to improve compression. Use
   * `flush` or `compressAndFlush` to make sure that all input data has been
   * compressed and pending output data has been returned.
   */
  def compress(input: ByteString): ByteString

  /**
   * Flushes any output data and returns the currently remaining compressed data.
   */
  def flush(): ByteString

  /**
   * Closes this compressed stream and return the remaining compressed data. After
   * calling this method, this Compressor cannot be used any further.
   */
  def finish(): ByteString

  /** Combines `compress` + `flush` */
  def compressAndFlush(input: ByteString): ByteString

  /** Combines `compress` + `finish` */
  def compressAndFinish(input: ByteString): ByteString

  /** Release any native resources held by this compressor. Idempotent. */
  private[coding] def cleanup(): Unit = ()
}
