/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2020-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.scaladsl.coding

import scala.annotation.nowarn

import org.apache.pekko
import pekko.http.impl.model.parser.CharacterClasses
import pekko.http.scaladsl.model.{ HttpHeader, HttpMessage }
import pekko.http.scaladsl.model.headers.{ `Content-Encoding`, HttpEncoding, HttpEncodings }
import pekko.stream.scaladsl.Flow
import pekko.util.ByteString

@nowarn("msg=in package coding is deprecated")
object Coders {
  def Gzip: Coder = pekko.http.scaladsl.coding.Gzip
  def Gzip(
      messageFilter: HttpMessage => Boolean = Encoder.DefaultFilter,
      compressionLevel: Int = GzipCompressor.DefaultCompressionLevel): Coder =
    new Gzip(compressionLevel, messageFilter)

  def Deflate: Coder = pekko.http.scaladsl.coding.Deflate
  def Deflate(
      messageFilter: HttpMessage => Boolean = Encoder.DefaultFilter,
      compressionLevel: Int = DeflateCompressor.DefaultCompressionLevel): Coder =
    new Deflate(compressionLevel, messageFilter)

  def NoCoding: Coder = pekko.http.scaladsl.coding.NoCoding

  /**
   * A coder for the 'zstd' encoding. It is not one of the [[DefaultCoders]], as it needs the optional
   * `com.github.luben:zstd-jni` dependency on the classpath, version 1.5.7-25 or later.
   *
   * Following RFC 9659, it does not compress with a window larger than 8 MB, and does not decode frames that need
   * a larger window, so that a peer cannot make it allocate more memory than that for one message.
   *
   * @since 2.0.0
   */
  def Zstd: Coder = pekko.http.scaladsl.coding.Zstd.Default

  /**
   * A coder for the 'zstd' encoding with a custom message filter, compression level and decoder window limit,
   * see [[Zstd]].
   *
   * @param compressionLevel must be between `Compression.ZstdMinCompressionLevel` and
   *                         `Compression.ZstdMaxCompressionLevel` of pekko-stream
   * @param windowLogMax     the log2 of the largest window that the decoder accepts, 23 (8 MB, the limit of RFC 9659)
   *                         by default. It must be 0 or between `Compression.ZstdMinWindowLog` and
   *                         `Compression.ZstdMaxWindowLog` of pekko-stream; 0 uses the limit of libzstd (128 MB)
   *                         and also works with versions of zstd-jni older than 1.5.7-25
   * @since 2.0.0
   */
  def Zstd(
      messageFilter: HttpMessage => Boolean = Encoder.DefaultFilter,
      compressionLevel: Int = pekko.http.scaladsl.coding.Zstd.DefaultCompressionLevel,
      windowLogMax: Int = pekko.http.scaladsl.coding.Zstd.DefaultWindowLogMax): Coder =
    new Zstd(compressionLevel, messageFilter, Decoder.MaxBytesPerChunkDefault, windowLogMax)

  /**
   * Creates an explicitly selected coder from reusable stream flows. Every materialization of the supplied graphs
   * must own independent codec state; their materialized values are discarded.
   * The encoding must be an HTTP token other than the reserved names `identity` and `*`. The decoder
   * decodes messages with exactly one matching Content-Encoding value, matching case-insensitively.
   * It leaves messages with other, repeated, or stacked encodings unchanged.
   *
   * @param decoderFlowForMaxBytesPerChunk creates a decoding flow on each materialization for the requested maximum
   *                                      output chunk size.
   *                                      The decoder implementation is responsible for respecting that size.
   *                                      This does not limit decoder allocations or total bytes. The server
   *                                      `decodeRequestWith` directive separately applies the routing setting
   *                                      `pekko.http.routing.decode-max-size` to the full decoded entity.
   * @param messageFilter                 whether to encode a message; messages with a Content-Encoding header
   *                                      are never encoded again.
   * @since 2.1.0
   */
  def fromFlows(
      encoding: HttpEncoding,
      encoderFlow: Flow[ByteString, ByteString, ?],
      decoderFlowForMaxBytesPerChunk: Int => Flow[ByteString, ByteString, ?],
      messageFilter: HttpMessage => Boolean = Encoder.DefaultFilter): Coder = {
    require(encoding.value.nonEmpty && encoding.value.forall(c => CharacterClasses.tchar(c)),
      "A flow-based coder requires a valid content-coding token")
    require(encoding.value != "*" && !encoding.value.equalsIgnoreCase("identity"),
      "A flow-based coder cannot use a reserved content-coding name")
    new FlowCoder(encoding, messageFilter, encoderFlow, decoderFlowForMaxBytesPerChunk, Decoder.MaxBytesPerChunkDefault)
  }

  /**
   * A coder for the 'dcz' encoding of RFC 9842, which compresses with a dictionary that both sides have. It is not one
   * of the [[DefaultCoders]], as it needs a dictionary and the optional `com.github.luben:zstd-jni` dependency on the
   * classpath, version 1.5.7-25 or later.
   *
   * Creating one hashes the dictionary, so create one per dictionary and reuse it.
   *
   * @param dictionary       the dictionary, which is used as raw content. It must not be empty, and must not start
   *                         with the zstd dictionary magic number, as such a dictionary cannot be loaded as raw content
   * @param compressionLevel must be between `Compression.ZstdMinCompressionLevel` and
   *                         `Compression.ZstdMaxCompressionLevel` of pekko-stream
   * @since 2.0.0
   */
  def Dcz(
      dictionary: ByteString,
      messageFilter: HttpMessage => Boolean = Encoder.DefaultFilter,
      compressionLevel: Int = pekko.http.scaladsl.coding.Zstd.DefaultCompressionLevel): DictionaryCoder =
    pekko.http.scaladsl.coding.Dcz(dictionary, messageFilter, compressionLevel)

  val DefaultCoders: Seq[Coder] = Seq(Gzip, Deflate, NoCoding)

  /**
   * Decodes the message with the first of `decoders` whose encoding matches the message's `Content-Encoding`
   * header, for example to decode a response on the client side without checking its encoding first.
   *
   * The message is returned unchanged if it has no `Content-Encoding` header, if none of `decoders` matches its
   * encoding, or if more than one field or coding is present. In those cases the headers and entity are preserved.
   *
   * For responses, a supplied `gzip` decoder can also decode `x-gzip` if no decoder matches that name directly.
   * This applies to a single modeled coding or a single application-supplied raw gzip or gzip-alias field.
   * Existing raw-field matches for flow-based coders take precedence. Request decoding is unchanged.
   *
   * @param decoders the decoders to choose from, [[Zstd]] is not one of the [[DefaultCoders]]
   * @since 2.0.0
   */
  def decodeMessage(message: HttpMessage, decoders: Seq[Decoder] = DefaultCoders): message.Self =
    singleContentEncodingHeader(message) match {
      case Some(header @ `Content-Encoding`(Seq(encoding))) =>
        decodeSingleCoding(message, header, encoding, decoders)
      case Some(_: `Content-Encoding`) => message.self
      case Some(header)                =>
        decoders.collectFirst {
          case flow: FlowCoder if flow.matchesSingleContentEncoding(message) => flow.decodeMessage(message)
        }.getOrElse {
          if (message.isResponse)
            `Content-Encoding`.parseFromValueString(header.value) match {
              case Right(`Content-Encoding`(Seq(encoding))) if isGzip(encoding) || Decoder.isGzipAlias(encoding) =>
                decodeSingleCoding(message, header, encoding, decoders)
              case _ => message.self
            }
          else message.self
        }
      case None => message.self
    }

  private def isGzip(encoding: HttpEncoding): Boolean =
    encoding.value.equalsIgnoreCase(HttpEncodings.gzip.value)

  private def decodeSingleCoding(
      message: HttpMessage,
      header: HttpHeader,
      encoding: HttpEncoding,
      decoders: Seq[Decoder]): message.Self =
    decoders.find(_.encoding.value.equalsIgnoreCase(encoding.value)) match {
      case Some(decoder) if header.isInstanceOf[`Content-Encoding`]    => decoder.decodeMessage(message)
      case Some(decoder)                                               => decodeWithModeledEncoding(message, header, encoding, decoder)
      case None if message.isResponse && Decoder.isGzipAlias(encoding) =>
        decoders.find(decoder => isGzip(decoder.encoding)) match {
          case Some(decoder) => decodeWithModeledEncoding(message, header, HttpEncodings.gzip, decoder)
          case None          => message.self
        }
      case None => message.self
    }

  private def decodeWithModeledEncoding(
      message: HttpMessage, header: HttpHeader, encoding: HttpEncoding, decoder: Decoder): message.Self = {
    val modeled = message.mapHeaders(_.map {
      case `header` => `Content-Encoding`(encoding)
      case other    => other
    })
    val decoded = decoder.decodeMessage(modeled)
    if (decoded eq modeled) message.self else decoded
  }

  private[coding] def singleContentEncodingHeader(message: HttpMessage): Option[HttpHeader] = {
    val headers = message.headers.iterator
    val first = headers.find(Encoder.isContentEncodingHeader)
    if (first.isDefined && headers.exists(Encoder.isContentEncodingHeader)) None else first
  }

}
