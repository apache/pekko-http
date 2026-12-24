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
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.{ HttpEncoding, HttpEncodings, `Content-Encoding`, `Content-Length` }
import pekko.stream.scaladsl.{ Flow, Sink, Source }
import pekko.stream.stage.GraphStage
import pekko.stream.{ FlowShape, Materializer }
import pekko.util.ByteString

trait Decoder {
  def encoding: HttpEncoding

  /**
   * Decodes a message explicitly with this decoder. Built-in decoders remove only a matching
   * outermost content coding from a request or response. If it does not match, the message is unchanged.
   * Decoding removes any explicit Content-Length header because it describes the encoded entity.
   * Responses whose status code forbids an entity are returned unchanged, including their Content-Encoding headers.
   * The decoded length is not known up front, and HTTP/1.0 does not support chunked entities. A decoded HTTP/1.0
   * request with a known entity length therefore becomes an HTTP/1.1 request, and such a response becomes
   * close-delimited.
   */
  def decodeMessage(message: HttpMessage): message.Self =
    Decoder.decodeLegacyMessage(this, message)

  def decodeData[T](t: T)(implicit mapper: DataMapper[T]): T = mapper.transformDataBytes(t, decoderFlow)

  def maxBytesPerChunk: Int
  def withMaxBytesPerChunk(maxBytesPerChunk: Int): Decoder

  def decoderFlow: Flow[ByteString, ByteString, NotUsed]
  def decode(input: ByteString)(implicit mat: Materializer): Future[ByteString] =
    Source.single(input).via(decoderFlow).runWith(Sink.fold(ByteString.empty)(_ ++ _))
}
object Decoder {
  val MaxBytesPerChunkDefault: Int = 65536

  // Includes configured copies, without inferring a decoder's behavior from its coding name.
  @InternalApi
  private[scaladsl] def isBuiltIn(decoder: Decoder): Boolean = decoder.isInstanceOf[BuiltInResponseDecoder]

  /**
   * INTERNAL API: routing has already selected a decoder. Keep its single-coding path for library-owned
   * configurations. Other decoders, including subclasses, may override decodeMessage.
   */
  @InternalApi
  private[scaladsl] def decodeMatchedRequest(decoder: Decoder, request: HttpRequest): HttpRequest =
    decoder match {
      case _: ConfiguredBuiltInDecoder | _: Zstd => decodeLegacyMessage(decoder, request)
      case _                                     => decoder.decodeMessage(request)
    }

  private val isContentLengthHeader: HttpHeader => Boolean = _.is(`Content-Length`.lowercaseName)

  // When the status forbids content there is nothing to decode. Preserve Content-Encoding because
  // it can describe the cached representation in a 304 response (RFC 9110 §§8.4 and 15.4.5).
  private val allowsDecoding: HttpMessage => Boolean = {
    case response: HttpResponse => response.status.allowsEntity
    case _                      => true
  }

  /**
   * INTERNAL API: transforms the entity of a message, whose length is not known afterwards. HTTP/1.0 messages cannot
   * have a chunked entity, so a response becomes close-delimited instead. There is no such entity for requests, which
   * become HTTP/1.1 requests. The server renders its response for the protocol that was received, not for this one.
   */
  @InternalApi
  private[scaladsl] def transformEntityDataBytes(
      message: HttpMessage, flow: Flow[ByteString, ByteString, Any]): message.Self =
    if (message.protocol == HttpProtocols.`HTTP/1.0` && message.entity.contentLengthOption.isDefined) {
      val transformed = message match {
        case request: HttpRequest   => request.withProtocol(HttpProtocols.`HTTP/1.1`).transformEntityDataBytes(flow)
        case response: HttpResponse =>
          response.mapEntity(e => HttpEntity.CloseDelimited(e.contentType, e.dataBytes.via(flow)))
      }
      transformed.asInstanceOf[message.Self]
    } else message.transformEntityDataBytes(flow)

  private def decodeLegacyMessage(decoder: Decoder, message: HttpMessage): message.Self =
    if (message.headers.exists(Encoder.isContentEncodingHeader) && allowsDecoding(message))
      transformEntityDataBytes(message, decoder.decoderFlow)
        .withHeaders(message.headers.filterNot(h => Encoder.isContentEncodingHeader(h) || isContentLengthHeader(h)))
    else message.self

  // RFC 9110 §8.4.1.3: the legacy name identifies the same coding as gzip.
  private[coding] def isGzipAlias(encoding: HttpEncoding): Boolean =
    encoding.value.equalsIgnoreCase("x-gzip")

  @InternalApi
  private[scaladsl] def hasSingleModeledGzipAlias(message: HttpMessage): Boolean =
    Coders.singleContentEncodingHeader(message).exists {
      case `Content-Encoding`(Seq(encoding)) => isGzipAlias(encoding)
      case _                                 => false
    }

  private[coding] def decodeBuiltInMessage(decoder: Decoder, message: HttpMessage): message.Self = {
    val headers = message.headers
    // List-valued fields preserve their order across field lines (RFC 9110 sections 5.3 and 8.4).
    val index = headers.lastIndexWhere(Encoder.isContentEncodingHeader)
    if (index < 0 || !allowsDecoding(message)) message.self
    else {
      val encodings: Seq[HttpEncoding] = headers(index) match {
        case ce: `Content-Encoding` => ce.encodings
        case raw                    => `Content-Encoding`.parseFromValueString(raw.value).fold(_ => Nil, _.encodings)
      }
      val expected = decoder.encoding
      if (encodings.lastOption.exists { last =>
          last.value.equalsIgnoreCase(expected.value) ||
          (expected == HttpEncodings.gzip && isGzipAlias(last))
        }) {
        val remaining = encodings.dropRight(1)
        val replacement = if (remaining.isEmpty) Nil else List(`Content-Encoding`(remaining))
        transformEntityDataBytes(message, decoder.decoderFlow)
          .withHeaders(headers.patch(index, replacement, 1).filterNot(isContentLengthHeader))
      } else message.self
    }
  }
}

/** INTERNAL API: built-in coders remove only the outermost matching content coding. */
@InternalApi
private[coding] trait BuiltInResponseDecoder extends Decoder {
  override def decodeMessage(message: HttpMessage): message.Self =
    Decoder.decodeBuiltInMessage(this, message)
}

/** INTERNAL API: only the configured copies created below, not extensible coder implementations. */
@InternalApi
private[coding] sealed trait ConfiguredBuiltInDecoder extends BuiltInResponseDecoder

/**
 * Internal API
 *
 * A decoder that is implemented in terms of a `Stage`
 */
@InternalApi
@deprecated("StreamDecoder is internal API and will be moved or removed in the future", since = "Akka HTTP 10.2.0")
trait StreamDecoder extends Decoder { outer =>
  protected def newDecompressorStage(maxBytesPerChunk: Int): () => GraphStage[FlowShape[ByteString, ByteString]]

  def maxBytesPerChunk: Int = Decoder.MaxBytesPerChunkDefault
  def withMaxBytesPerChunk(newMaxBytesPerChunk: Int): Decoder = {
    class Configured extends StreamDecoder {
      def encoding: HttpEncoding = outer.encoding
      override def maxBytesPerChunk: Int = newMaxBytesPerChunk

      def newDecompressorStage(maxBytesPerChunk: Int): () => GraphStage[FlowShape[ByteString, ByteString]] =
        outer.newDecompressorStage(maxBytesPerChunk)
    }

    if (outer.isInstanceOf[BuiltInResponseDecoder]) new Configured with ConfiguredBuiltInDecoder
    else new Configured
  }

  def decoderFlow: Flow[ByteString, ByteString, NotUsed] =
    Flow.fromGraph(newDecompressorStage(maxBytesPerChunk)())

}
