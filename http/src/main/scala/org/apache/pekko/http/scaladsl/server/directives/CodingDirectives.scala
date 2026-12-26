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

  /**
   * Encodes the response with the 'dcz' encoding of RFC 9842 if the client accepts it and `lookup` finds the
   * dictionary with the hash in the request's `Available-Dictionary` header. Otherwise the response is encoded like
   * in [[encodeResponse]]. 'dcz' is ranked with the other encoders by the quality values of `Accept-Encoding`; on
   * equal quality the dictionary wins.
   *
   * All responses vary by `Accept-Encoding` and `Available-Dictionary`, as caches must not reuse them for other
   * dictionaries: the fields that a `Vary` header of the response does not list yet are added, and none to a response
   * with `Vary: *`. Following RFC 9842, section 9.3.3, the dictionary is not used for a cross-origin request whose
   * response cannot be read by the client. This looks at `Access-Control-Allow-Origin`, so a directive that adds this
   * header has to be inside this one.
   *
   * @param lookup finds the coder of the dictionary with the given SHA-256 hash, see [[Coders.Dcz]]. It should not
   *               create the coder on every call, as that hashes the dictionary
   * @group coding
   * @since 2.1.0
   */
  def encodeResponseWithDictionary(lookup: ByteString => Option[DictionaryCoder]): Directive0 =
    _encodeResponseWithDictionary(lookup, DefaultEncodeResponseEncoders)

  /**
   * Encodes the response with the 'dcz' encoding of RFC 9842 if possible, see
   * [[encodeResponseWithDictionary(lookup:* encodeResponseWithDictionary]]. Otherwise the response is encoded like in
   * [[encodeResponseWith]].
   *
   * @group coding
   * @since 2.1.0
   */
  def encodeResponseWithDictionary(
      lookup: ByteString => Option[DictionaryCoder], first: Encoder, more: Encoder*): Directive0 =
    _encodeResponseWithDictionary(lookup, Seq(first +: more: _*))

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

  /** The encoder that ordinary negotiation picks, if any, or the rejection if the client accepts none of them. */
  private def negotiate(
      request: HttpRequest, encoders: Seq[Encoder]): Either[UnacceptedResponseEncodingRejection, Option[Encoder]] = {
    val negotiator = EncodingNegotiator(request.headers)
    val encodings: List[HttpEncoding] = encoders.map(_.encoding).toList
    negotiator.pickRankedEncoding(encodings).flatMap(be => encoders.find(_.encoding == be)) match {
      case None if !(encoders.contains(Coders.NoCoding) && !negotiator.hasMatchingFor(HttpEncodings.identity)) =>
        Left(UnacceptedResponseEncodingRejection(encodings.toSet))
      case bestEncoder => Right(bestEncoder)
    }
  }

  private def _encodeResponse(encoders: Seq[Encoder]): Directive0 =
    BasicDirectives.extractRequest.flatMap { request =>
      negotiate(request, encoders) match {
        case Right(Some(encoder)) => mapResponse(encoder.encodeMessage(_))
        case Right(None)          => pass
        case Left(rejection)      => reject(rejection)
      }
    }

  private val DictionaryVaryFields = List("Accept-Encoding", "Available-Dictionary")

  /** Adds the fields that are not listed in a `Vary` header of the response yet, and nothing if it has `Vary: *`. */
  private def addDictionaryVary(response: HttpResponse): HttpResponse = {
    val listed = response.headers.iterator.filter(_.is("vary")).flatMap(_.value.split(',').iterator.map(_.trim))
      .toList
    if (listed.contains("*")) response
    else
      DictionaryVaryFields.filterNot(field => listed.exists(_.equalsIgnoreCase(field))) match {
        case Nil     => response
        case missing => response.addHeader(headers.RawHeader("Vary", missing.mkString(", ")))
      }
  }

  private def _encodeResponseWithDictionary(
      lookup: ByteString => Option[DictionaryCoder], encoders: Seq[Encoder]): Directive0 =
    BasicDirectives.extractRequest.flatMap { request =>
      def addVary(response: HttpResponse): HttpResponse = addDictionaryVary(response)

      val dczQuality = explicitDczQuality(request)
      val dictionaryCoder =
        if (dczQuality > 0f)
          request.header[headers.`Available-Dictionary`].flatMap { available =>
            lookup(available.hash).filter(_.dictionaryHash == available.hash)
          }
        else None

      // without a usable dictionary this is ordinary negotiation, including its rejection
      def withoutDictionary: Directive0 = mapResponse(addVary) & _encodeResponse(encoders)

      dictionaryCoder match {
        case Some(coder) =>
          dictionaryUse(request) match {
            case DictionaryUse.Denied => withoutDictionary
            case use                  =>
              def allowedFor(response: HttpResponse) = (use eq DictionaryUse.Allowed) || corsAllows(request, response)

              negotiate(request, encoders) match {
                // the client prefers an ordinary coding to 'dcz' (on equal quality 'dcz' wins)
                case Right(Some(fallback))
                    if EncodingNegotiator(request.headers).qValueFor(fallback.encoding) > dczQuality =>
                  withoutDictionary
                case Right(fallback) =>
                  mapResponse { response =>
                    val encoded = if (allowedFor(response)) coder.encodeMessage(response) else response
                    // does nothing if the dictionary was used, as there is a Content-Encoding header then
                    addVary(fallback.fold(encoded)(_.encodeMessage(encoded)))
                  }
                case Left(rejection) =>
                  // only the dictionary makes the response acceptable, and for a CORS request the response decides
                  // whether it may be used, so the rejection of ordinary negotiation can only happen afterwards
                  BasicDirectives.extractMaterializer.flatMap { implicit materializer =>
                    mapRouteResult {
                      case RouteResult.Complete(response) if !allowedFor(response) =>
                        response.discardEntityBytes()
                        RouteResult.Rejected(rejection :: Nil)
                      case RouteResult.Complete(response) =>
                        val encoded = coder.encodeMessage(response)
                        // The message filter of the coder may decline the response. Without a Content-Encoding it
                        // would be sent as identity, which the client does not accept, unless it has no content.
                        if (encoded.headers.exists(_.is(headers.`Content-Encoding`.lowercaseName)) ||
                          encoded.entity.isKnownEmpty || !encoded.status.allowsEntity)
                          RouteResult.Complete(addVary(encoded))
                        else {
                          response.discardEntityBytes()
                          RouteResult.Rejected(rejection :: Nil)
                        }
                      case rejected => rejected
                    }
                  }
              }
          }
        case None => withoutDictionary
      }
    }

  // Only an explicit 'dcz' counts: a client sends it only if it has the dictionary, which a wildcard says nothing about
  private def explicitDczQuality(request: HttpRequest): Float =
    request.headers.iterator.flatMap {
      case headers.`Accept-Encoding`(encodings) =>
        encodings.iterator.collect {
          case headers.HttpEncodingRange.One(encoding, qValue) if encoding == HttpEncodings.dcz => qValue
        }
      case _ => Iterator.empty
    }.foldLeft(0f)(math.max)

  private sealed trait DictionaryUse
  private object DictionaryUse {
    case object Allowed extends DictionaryUse
    case object Denied extends DictionaryUse

    /** Depends on the `Access-Control-Allow-Origin` header of the response */
    case object Cors extends DictionaryUse
  }

  // Found by name, so that raw headers count too: an inner route may add a RawHeader, and a request has one when
  // modeled header parsing is off
  private def headerValue(message: HttpMessage, lowercaseName: String): Option[String] =
    message.headers.find(_.is(lowercaseName)).map(_.value.trim)

  // https://www.rfc-editor.org/rfc/rfc9842#section-9.3.3
  private def dictionaryUse(request: HttpRequest): DictionaryUse = {
    def requestHeader(lowercaseName: String) = headerValue(request, lowercaseName)

    requestHeader("sec-fetch-site") match {
      case None | Some("same-origin") => DictionaryUse.Allowed
      case _                          =>
        requestHeader("sec-fetch-mode") match {
          case None | Some("navigate") | Some("same-origin")     => DictionaryUse.Allowed
          case Some("cors") if requestHeader("origin").isDefined => DictionaryUse.Cors
          case _                                                 => DictionaryUse.Denied
        }
    }
  }

  private def corsAllows(request: HttpRequest, response: HttpResponse): Boolean =
    (headerValue(response, "access-control-allow-origin"), headerValue(request, "origin")) match {
      case (Some(allowed), Some(origin)) => allowed == "*" || allowed == origin
      case _                             => false
    }
}
