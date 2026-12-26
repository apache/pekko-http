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

package org.apache.pekko.http.scaladsl.server
package directives

import scala.util.control.NonFatal

import org.apache.pekko
import pekko.http.scaladsl.coding._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.{ `Content-Encoding`, HttpEncoding, HttpEncodings }
import pekko.stream.scaladsl.Flow
import pekko.util.ByteString

/**
 * @groupname coding Coding directives
 * @groupprio coding 50
 */
trait CodingDirectives {
  import BasicDirectives._
  import CodingDirectives._
  import MiscDirectives._
  import RouteDirectives._

  // encoding

  /**
   * Rejects the request with an UnacceptedResponseEncodingRejection
   * if the given response encoding is not accepted by the client.
   *
   * @group coding
   */
  def responseEncodingAccepted(encoding: HttpEncoding): Directive0 =
    extractRequest.flatMap { request =>
      if (EncodingNegotiator(request.headers).isAccepted(encoding)) pass
      else reject(UnacceptedResponseEncodingRejection(Set(encoding)))
    }

  /**
   * Encodes the response with the encoding that is requested by the client via the `Accept-
   * Encoding` header. The response encoding is determined by the rules specified in
   * https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.3.
   *
   * If the `Accept-Encoding` header is missing or empty or specifies an encoding other than
   * identity, gzip or deflate then no encoding is used.
   *
   * @group coding
   */
  def encodeResponse: Directive0 =
    _encodeResponse(DefaultEncodeResponseEncoders)

  /**
   * Encodes the response with the encoding that is requested by the client via the `Accept-
   * Encoding` header. The response encoding is determined by the rules specified in
   * https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.3.
   *
   * If the `Accept-Encoding` header is missing then the response is encoded using the `first`
   * encoder.
   *
   * If the `Accept-Encoding` header is empty and `NoCoding` is part of the encoders then no
   * response encoding is used. Otherwise the request is rejected.
   *
   * @group coding
   */
  def encodeResponseWith(first: Encoder, more: Encoder*): Directive0 =
    _encodeResponse(Seq(first +: more: _*))

  // decoding

  /**
   * Decodes the incoming request using the given decoder. The built-in gzip decoder also accepts
   * a single modeled `x-gzip` coding.
   * Rejects an unsupported coding with an `UnsupportedRequestEncodingRejection`.
   * Built-in decoders also reject a non-empty request with multiple content codings, whether its
   * `Content-Encoding` headers are modeled or raw.
   *
   * @group coding
   */
  def decodeRequestWith(decoder: Decoder): Directive0 = {
    def applyDecoder: Directive0 =
      if (decoder == Coders.NoCoding) pass
      else
        extractSettings.flatMap { settings =>
          val effectiveDecoder = decoder.withMaxBytesPerChunk(settings.decodeMaxBytesPerChunk)
          mapRequest { msg =>
            val decoded = Decoder.decodeMatchedRequest(effectiveDecoder, msg)
            Decoder.transformEntityDataBytes(decoded,
              Flow[ByteString].mapError {
                case NonFatal(e) =>
                  IllegalRequestException(
                    StatusCodes.BadRequest,
                    ErrorInfo("The request's encoding is corrupt", e.getMessage))
              })
          } & withSizeLimit(settings.decodeMaxSize)
        }

    def acceptedEncoding: Directive0 = decoder match {
      case flow: FlowCoder =>
        extractRequest.flatMap { request =>
          if (flow.matchesSingleContentEncoding(request)) pass
          else reject(UnsupportedRequestEncodingRejection(flow.encoding))
        }
      case _ if Decoder.isBuiltIn(decoder) =>
        val encoding = decoder.encoding
        val singleContentCoding: Directive0 = extractRequest.flatMap { request =>
          // Built-in request decoding removes the metadata after one transform. Reject a stack before it can be
          // decoded only in part. Explicit decoder calls can handle one layer at a time.
          if (hasMultipleContentCodings(request.headers)) reject(UnsupportedRequestEncodingRejection(encoding))
          else pass
        }
        val exact = requestEncodedWith(encoding) & singleContentCoding
        if (encoding == HttpEncodings.gzip)
          exact | extractRequest.flatMap { request =>
            if (Decoder.hasSingleModeledGzipAlias(request)) pass else reject
          }
        else exact
      case _ => requestEncodedWith(decoder.encoding)
    }

    requestEntityEmpty | (
      acceptedEncoding &
      applyDecoder &
      cancelRejections(classOf[UnsupportedRequestEncodingRejection]))
  }

  /**
   * Matches the request content coding case-insensitively, or rejects it with an UnsupportedRequestEncodingRejection.
   *
   * @group coding
   */
  def requestEncodedWith(encoding: HttpEncoding): Directive0 =
    extract(_.request.encoding).flatMap { requestEncoding =>
      if (requestEncoding.value.equalsIgnoreCase(encoding.value)) pass
      else reject(UnsupportedRequestEncodingRejection(encoding))
    }

  /**
   * Decodes the incoming request if it is encoded with one of the given
   * encoders. If the request encoding doesn't match one of the given encoders
   * the request is rejected with an `UnsupportedRequestEncodingRejection`.
   * If no decoders are given the default decoders (`Gzip`, `Deflate`, `NoCoding`) are used.
   *
   * @group coding
   */
  def decodeRequestWith(decoders: Decoder*): Directive0 =
    theseOrDefault(decoders).map(decodeRequestWith).reduce(_ | _)

  /**
   * Decompresses the incoming request if it is `gzip` or `deflate` compressed. Also accepts `x-gzip`
   * as the only modeled content coding in a single field.
   * Uncompressed requests are passed through untouched.
   * If the request encoded with another encoding the request is rejected with an `UnsupportedRequestEncodingRejection`.
   *
   * @group coding
   */
  def decodeRequest: Directive0 =
    decodeRequestWith(DefaultCoders: _*)

  /**
   * Inspects the response entity and adds a `Content-Encoding: gzip` response header if
   * the entity's media-type is precompressed with gzip and no `Content-Encoding` header is present yet.
   *
   * @group coding
   */
  def withPrecompressedMediaTypeSupport: Directive0 =
    mapResponse { response =>
      if (response.entity.contentType.mediaType.comp != MediaType.Gzipped) response
      else response.withDefaultHeaders(headers.`Content-Encoding`(HttpEncodings.gzip))
    }
}

object CodingDirectives extends CodingDirectives {
  def DefaultCoders: Seq[Coder] = Coders.DefaultCoders

  // same entries as DefaultCoders but in different order
  private[http] val DefaultEncodeResponseEncoders = Seq(Coders.NoCoding, Coders.Gzip, Coders.Deflate)

  def theseOrDefault[T >: Coder](these: Seq[T]): Seq[T] = if (these.isEmpty) DefaultCoders else these

  import BasicDirectives._
  import RouteDirectives._

  // A raw Content-Encoding header counts like a modeled one, as it does for `HttpMessage.encoding`.
  // A raw value without list members names no coding. Any other raw value that cannot be parsed counts as one.
  private def hasMultipleContentCodings(headers: Seq[HttpHeader]): Boolean = {
    val iterator = headers.iterator
    var codings = 0
    while (codings < 2 && iterator.hasNext)
      iterator.next() match {
        case header: `Content-Encoding`                            => codings += header.encodings.size
        case header if header.is(`Content-Encoding`.lowercaseName) =>
          val value = header.value
          if (!value.forall(c => c == ',' || c == ' ' || c == '\t'))
            codings += `Content-Encoding`.parseFromValueString(value).fold(_ => 1, _.encodings.size)
        case _ =>
      }
    codings > 1
  }

  private def _encodeResponse(encoders: Seq[Encoder]): Directive0 =
    BasicDirectives.extractRequest.flatMap { request =>
      val negotiator = EncodingNegotiator(request.headers)
      val encodings: List[HttpEncoding] = encoders.map(_.encoding).toList
      val bestEncoder = negotiator.pickRankedEncoding(encodings).flatMap(be => encoders.find(_.encoding == be))
      bestEncoder match {
        case Some(encoder) => mapResponse(encoder.encodeMessage(_))
        case _             =>
          if (encoders.contains(Coders.NoCoding) && !negotiator.hasMatchingFor(HttpEncodings.identity)) pass
          else reject(UnacceptedResponseEncodingRejection(encodings.toSet))
      }
    }
}
