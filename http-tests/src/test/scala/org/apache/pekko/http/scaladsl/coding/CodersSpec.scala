/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.http.scaladsl.coding

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

import scala.annotation.nowarn
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers._
import pekko.stream.scaladsl.Source
import pekko.testkit._
import pekko.util.ByteString

import org.scalatest.wordspec.AnyWordSpec

class CodersSpec extends AnyWordSpec with CodecSpecSupport {

  private val coders = Seq(Coders.Zstd, Coders.Gzip, Coders.Deflate, Coders.NoCoding)

  private def encoded(coder: Coder): HttpResponse =
    coder.encodeMessage(HttpResponse(entity = HttpEntity(smallText)))

  private def body(response: HttpResponse): String =
    response.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated).data.utf8String

  private def gzipAliasHeaders: List[HttpHeader] =
    HttpHeader.parse("Content-Encoding", "X-GZip") match {
      case HttpHeader.ParsingResult.Ok(header: `Content-Encoding`, Nil) =>
        List(header, RawHeader("cOnTeNt-EnCoDiNg", "X-GZip"))
      case other => fail(s"Expected a modeled Content-Encoding header, got $other")
    }

  private def gzipEntity: HttpEntity.Strict =
    HttpEntity(ContentTypes.`text/plain(UTF-8)`,
      Coders.Gzip.encodeAsync(ByteString(smallText)).awaitResult(3.seconds.dilated))

  "Encoder.encodeMessage" should {
    for ((kind, entity) <- Seq(
        "strict" -> HttpEntity(smallText),
        "streamed" -> HttpEntity(ContentTypes.`text/plain(UTF-8)`, 5L, Source.single(ByteString("hello"))))) {
      s"preserve a $kind HTTP/1.0 request with a known length" in {
        val request = HttpRequest(HttpMethods.POST, entity = entity, protocol = HttpProtocols.`HTTP/1.0`)
        (Coders.Gzip.encodeMessage(request) should be).theSameInstanceAs(request)
      }

      s"preserve a $kind HTTP/1.0 response with a known length" in {
        val response = HttpResponse(entity = entity, protocol = HttpProtocols.`HTTP/1.0`)
        (Coders.Gzip.encodeMessage(response) should be).theSameInstanceAs(response)
      }
    }

    val closeDelimited =
      HttpEntity.CloseDelimited(ContentTypes.`text/plain(UTF-8)`, Source.single(ByteString(smallText)))
    for ((protocol, entity, expectChunked) <- Seq(
        (HttpProtocols.`HTTP/1.0`, closeDelimited, false),
        (HttpProtocols.`HTTP/1.1`, HttpEntity(smallText), true))) {
      val framing = if (expectChunked) "chunked" else "close-delimited"
      s"encode an ${protocol.value} response with $framing framing" in {
        val response = HttpResponse(entity = entity, protocol = protocol)
        val compressed = Coders.Gzip.encodeMessage(response)
        compressed.entity.isChunked shouldBe expectChunked
        compressed.entity.isCloseDelimited shouldBe !expectChunked
        compressed.encoding shouldEqual HttpEncodings.gzip
        body(Coders.Gzip.decodeMessage(compressed)) shouldEqual smallText
      }
    }

    for (coder <- Seq(Coders.Gzip, Coders.Deflate)) {
      s"preserve a pre-encoded request with a raw ${coder.encoding} Content-Encoding header" in {
        val bytes = coder.encodeAsync(ByteString(smallText)).awaitResult(3.seconds.dilated)
        val header = RawHeader("cOnTeNt-EnCoDiNg", coder.encoding.value)
        val entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, bytes)
        val request = HttpRequest(method = HttpMethods.POST, headers = List(header), entity = entity)

        val encoded = coder.encodeMessage(request)

        (encoded should be).theSameInstanceAs(request)
        encoded.headers shouldEqual List(header)
        encoded.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated) shouldEqual entity
      }
    }

    val gzip = Coders.Gzip
    val flowBasedGzip = Coders.fromFlows(HttpEncodings.gzip, gzip.encoderFlow, _ => gzip.decoderFlow)
    val length = smallText.length.toLong
    val other = RawHeader("X-Other", "kept")
    for {
      (kind, encoder) <- Seq("built-in" -> gzip, "flow-based" -> flowBasedGzip)
      header <- Seq(`Content-Length`(length), RawHeader("cOnTeNt-LeNgTh", length.toString))
    } s"remove the header [$header] of the original entity when a $kind encoder encodes the message" in {
      val headers = List(header, other)
      val expected = List(`Content-Encoding`(HttpEncodings.gzip), other)

      val request = encoder.encodeMessage(HttpRequest(HttpMethods.POST, headers = headers, entity = smallText))
      request.headers shouldEqual expected

      val response = encoder.encodeMessage(HttpResponse(headers = headers, entity = smallText))
      response.headers shouldEqual expected
      body(encoder.decodeMessage(response)) shouldEqual smallText
    }

    "preserve an explicit Content-Length when the message is not encoded" in {
      val image = HttpEntity(ContentType(MediaTypes.`image/png`), ByteString("abc"))
      val notCompressible = HttpResponse(headers = List(`Content-Length`(3L)), entity = image)
      (Coders.Gzip.encodeMessage(notCompressible) should be).theSameInstanceAs(notCompressible)
    }
  }

  "Decoder.decodeMessage" should {
    for (coder <- Seq(Coders.Gzip, Coders.Deflate)) {
      s"decode a request with a raw ${coder.encoding} Content-Encoding header and remove the header" in {
        val bytes = coder.encodeAsync(ByteString(smallText)).awaitResult(3.seconds.dilated)
        val header = RawHeader("cOnTeNt-EnCoDiNg", coder.encoding.value)
        val other = RawHeader("X-Other", "kept")
        val request = HttpRequest(method = HttpMethods.POST, headers = List(header, other),
          entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, bytes))

        val decoded = coder.decodeMessage(request)

        decoded.headers shouldEqual List(other)
        decoded.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated).data.utf8String shouldEqual smallText
      }
    }
  }

  "explicit request decoding with a built-in coder" should {
    val gzip = `Content-Encoding`(HttpEncodings.gzip)
    val other = RawHeader("X-Other", "kept")

    for ((label, headers, remaining) <- List(
        ("one field", List(other, `Content-Encoding`(HttpEncodings.gzip, HttpEncodings.deflate)), List(other, gzip)),
        ("separate fields", List(gzip, other, `Content-Encoding`(HttpEncodings.deflate)), List(gzip, other)))) {
      s"remove just the matching outer coding for $label" in {
        val inner = gzipEntity
        val encoded = Coders.Deflate.encodeAsync(inner.data).awaitResult(3.seconds.dilated)
        val request =
          HttpRequest(method = HttpMethods.POST, headers = `Content-Length`(encoded.length.toLong) +: headers,
            entity = HttpEntity(inner.contentType, encoded))

        (Coders.decodeMessage(request) should be).theSameInstanceAs(request)
        (Coders.Gzip.decodeMessage(request) should be).theSameInstanceAs(request)

        val partial = Coders.Deflate.withMaxBytesPerChunk(16).decodeMessage(request)
        partial.headers shouldEqual remaining
        val first = partial.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated)
        first shouldEqual inner

        val decoded = Coders.Gzip.decodeMessage(partial.withEntity(first))
        decoded.headers shouldEqual List(other)
        decoded.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated).data.utf8String shouldEqual smallText
      }
    }
  }

  "explicit response decoding with a built-in coder" should {
    val gzip = `Content-Encoding`(HttpEncodings.gzip)
    val other = RawHeader("X-Other", "kept")

    for ((label, outer, headers, remaining) <- List(
        ("one field", Coders.Deflate.withMaxBytesPerChunk(16),
          List(other, `Content-Encoding`(HttpEncodings.gzip, HttpEncodings.deflate)), List(other, gzip)),
        ("separate fields", Coders.Deflate,
          List(gzip, other, `Content-Encoding`(HttpEncodings.deflate)), List(gzip, other)),
        ("zstd as the outer coding", Coders.Zstd,
          List(other, `Content-Encoding`(HttpEncodings.gzip, HttpEncodings.zstd)), List(other, gzip)))) {
      s"decode only the outer coding and retain the inner one for $label" in {
        val original = ByteString(smallText)
        val inner = Coders.Gzip.encodeAsync(original).awaitResult(3.seconds.dilated)
        // The explicitly selected decoder can also be a configured Decoder, not a Coder.
        val outerEncoder = if (outer.encoding == HttpEncodings.zstd) Coders.Zstd else Coders.Deflate
        val encoded = outerEncoder.encodeAsync(inner).awaitResult(3.seconds.dilated)
        val contentType = ContentTypes.`text/plain(UTF-8)`
        val response = HttpResponse(StatusCodes.Accepted, headers = headers, entity = HttpEntity(contentType, encoded))

        (Coders.Gzip.decodeMessage(response) should be).theSameInstanceAs(response)

        val partial = outer.decodeMessage(response)
        partial.headers shouldEqual remaining
        val partialEntity = partial.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated)
        partialEntity shouldEqual HttpEntity(contentType, inner)

        val decoded = Coders.Gzip.decodeMessage(partial.withEntity(partialEntity))
        decoded.headers shouldEqual List(other)
        decoded.status shouldEqual response.status
        decoded.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated) shouldEqual
        HttpEntity(contentType, original)
      }
    }

    "remove one matching coding at a time when two field lines name the same coding" in {
      val original = ByteString(smallText)
      val inner = Coders.Gzip.encodeAsync(original).awaitResult(3.seconds.dilated)
      val outer = Coders.Gzip.encodeAsync(inner).awaitResult(3.seconds.dilated)
      val response = HttpResponse(headers = List(gzip, other, gzip), entity = HttpEntity(outer))
      val decoder = Coders.Gzip.withMaxBytesPerChunk(32).withMaxBytesPerChunk(16)

      (Coders.decodeMessage(response) should be).theSameInstanceAs(response)
      val partial = decoder.decodeMessage(response)
      partial.headers shouldEqual List(gzip, other)
      val partialEntity = partial.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated)
      partialEntity.data shouldEqual inner

      val decoded = decoder.decodeMessage(partial.withEntity(partialEntity))
      decoded.headers shouldEqual List(other)
      body(decoded) shouldEqual smallText
    }

    "preserve custom stream decoders' explicit choice of a compatible codec" in {
      @nowarn("msg=deprecated")
      val custom = new StreamDecoder {
        val encoding = HttpEncoding.custom("x-application-gzip")
        protected def newDecompressorStage(maxBytesPerChunk: Int) = () => new GzipDecompressor(maxBytesPerChunk)
      }
      for (decoder <- Seq(custom, custom.withMaxBytesPerChunk(16))) {
        val decoded = decoder.decodeMessage(encoded(Coders.Gzip))
        decoded.headers shouldEqual Nil
        body(decoded) shouldEqual smallText
      }
    }

    "leave a response without a coding or with a different coding unchanged" in {
      val plain = HttpResponse(entity = HttpEntity(smallText))
      val compressed = encoded(Coders.Deflate)
      (Coders.Gzip.decodeMessage(plain) should be).theSameInstanceAs(plain)
      (Coders.Gzip.decodeMessage(compressed) should be).theSameInstanceAs(compressed)
    }

    "decode one gzip layer with a case-insensitive raw x-gzip field" in {
      val response = encoded(Coders.Gzip).withHeaders(RawHeader("cOnTeNt-EnCoDiNg", "X-GZip"), other)
      val decoded = Coders.Gzip.decodeMessage(response)
      decoded.headers shouldEqual List(other)
      body(decoded) shouldEqual smallText
    }
  }

  "Coders.decodeMessage" should {
    val gzip = Coders.Gzip
    val flowBasedGzip = Coders.fromFlows(HttpEncodings.gzip, gzip.encoderFlow, _ => gzip.decoderFlow)
    val customGzip = new Decoder {
      def encoding = HttpEncodings.gzip
      def maxBytesPerChunk = gzip.maxBytesPerChunk
      def withMaxBytesPerChunk(maxBytesPerChunk: Int): Decoder = this
      def decoderFlow = gzip.decoderFlow
    }
    for ((kind, decoder) <- Seq("built-in" -> gzip, "flow-based" -> flowBasedGzip)) {
      s"remove the encoded Content-Length from a request decoded by a $kind decoder" in {
        val entity = gzipEntity
        val headers = List(`Content-Length`(entity.contentLength), `Content-Encoding`(HttpEncodings.gzip))
        val request = HttpRequest(HttpMethods.POST, headers = headers, entity = entity)
        val decoded = Coders.decodeMessage(request, Seq(decoder))
        decoded.headers shouldEqual Nil
        decoded.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated).data.utf8String shouldEqual smallText
      }

      s"remove a raw Content-Length from a response decoded by a $kind decoder" in {
        val entity = gzipEntity
        val headers =
          List(`Content-Encoding`(HttpEncodings.gzip), RawHeader("cOnTeNt-LeNgTh", entity.contentLength.toString))
        val response = HttpResponse(headers = headers, entity = entity)
        val decoded = Coders.decodeMessage(response, Seq(decoder))
        decoded.headers shouldEqual Nil
        body(decoded) shouldEqual smallText
      }
    }

    for {
      (decoderKind, decoder) <- Seq("built-in" -> gzip, "flow-based" -> flowBasedGzip, "custom" -> customGzip)
      (entityKind, streamed) <- Seq("strict" -> false, "streamed" -> true)
    } {
      def http10Entity: UniversalEntity = {
        val strict = gzipEntity
        if (streamed) HttpEntity.Default(strict.contentType, strict.contentLength, Source.single(strict.data))
        else strict
      }
      val headers = List(`Content-Encoding`(HttpEncodings.gzip))

      s"decode a $entityKind HTTP/1.0 request with a $decoderKind decoder as an HTTP/1.1 request" in {
        val request =
          HttpRequest(HttpMethods.POST, headers = headers, entity = http10Entity, protocol = HttpProtocols.`HTTP/1.0`)
        val decoded = decoder.decodeMessage(request)
        decoded.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        decoded.headers shouldEqual Nil
        decoded.entity.contentType shouldEqual request.entity.contentType
        decoded.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated).data.utf8String shouldEqual smallText
      }

      s"decode a $entityKind HTTP/1.0 response with a $decoderKind decoder as a close-delimited response" in {
        val response = HttpResponse(headers = headers, entity = http10Entity, protocol = HttpProtocols.`HTTP/1.0`)
        val decoded = decoder.decodeMessage(response)
        decoded.protocol shouldEqual HttpProtocols.`HTTP/1.0`
        decoded.entity.isCloseDelimited shouldBe true
        decoded.headers shouldEqual Nil
        decoded.entity.contentType shouldEqual response.entity.contentType
        body(decoded) shouldEqual smallText
      }
    }

    "leave an HTTP/1.0 request that is not decoded unchanged" in {
      val request = HttpRequest(HttpMethods.POST, entity = "hello", protocol = HttpProtocols.`HTTP/1.0`)
      (Coders.Gzip.decodeMessage(request) should be).theSameInstanceAs(request)
    }

    "preserve Content-Length when there is no Content-Encoding" in {
      val response = HttpResponse(headers = List(`Content-Length`(5L)), entity = "hello")
      (Coders.Gzip.decodeMessage(response) should be).theSameInstanceAs(response)
    }

    for (status <- Seq(StatusCodes.Continue, StatusCodes.EarlyHints, StatusCodes.NoContent,
        StatusCodes.ResetContent, StatusCodes.NotModified)) {
      s"preserve the empty entity and Content-Encoding of a $status response" in {
        val response = HttpResponse(status, headers = List(`Content-Encoding`(HttpEncodings.gzip)))
        (Coders.decodeMessage(response) should be).theSameInstanceAs(response)
      }

      s"preserve a raw Content-Encoding on a $status response with a flow-based decoder" in {
        val response = HttpResponse(status, headers = List(RawHeader("Content-Encoding", "gzip")))
        (Coders.decodeMessage(response, Seq(flowBasedGzip)) should be).theSameInstanceAs(response)
      }
    }

    "decode a message with the decoder matching its Content-Encoding" in {
      for (coder <- Seq(Coders.Zstd, Coders.Gzip, Coders.Deflate)) {
        val response = encoded(coder)
        response.encoding shouldEqual coder.encoding
        val decoded = Coders.decodeMessage(response, coders)
        decoded.header[`Content-Encoding`] shouldEqual None
        body(decoded) shouldEqual smallText
      }
    }
    "decode a response when a custom coding differs only in case" in {
      class ExampleDecoder(val maxBytesPerChunk: Int = Decoder.MaxBytesPerChunkDefault) extends Decoder {
        override val encoding = HttpEncoding.custom("example-codec")
        override def withMaxBytesPerChunk(n: Int): Decoder = new ExampleDecoder(n)
        override def decoderFlow = Coders.Gzip.withMaxBytesPerChunk(maxBytesPerChunk).decoderFlow
      }
      val response = encoded(Coders.Gzip).withHeaders(`Content-Encoding`(HttpEncoding.custom("Example-Codec")))

      val decoded = Coders.decodeMessage(response, Seq(new ExampleDecoder))
      decoded.header[`Content-Encoding`] shouldEqual None
      body(decoded) shouldEqual smallText
    }
    "decode a gzip close-delimited response and preserve its entity type and content type" in {
      val original = ByteString(smallText)
      val compressed = Coders.Gzip.encodeAsync(original).awaitResult(3.seconds.dilated)
      val contentType = ContentTypes.`text/plain(UTF-8)`
      val response = HttpResponse(
        entity = HttpEntity.CloseDelimited(contentType, Source.single(compressed)),
        headers = List(`Content-Encoding`(HttpEncodings.gzip)))

      val decoded = Coders.decodeMessage(response)
      decoded.header[`Content-Encoding`] shouldEqual None
      decoded.entity shouldBe a[HttpEntity.CloseDelimited]
      decoded.entity.contentType shouldEqual contentType
      decoded.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated).data shouldEqual original
    }
    "decode with the default coders if none are given" in {
      body(Coders.decodeMessage(encoded(Coders.Gzip))) shouldEqual smallText
    }
    "decode a chunked gzip response with its footer in a separate chunk" in {
      val expected = "compressed report"
      val target = new ByteArrayOutputStream()
      val encoder = new GZIPOutputStream(target)
      try encoder.write(ByteString(expected).toArray)
      finally encoder.close()

      val gzipMember = ByteString.fromArray(target.toByteArray)
      // RFC 1952 places CRC32 and ISIZE in the last eight octets of the gzip member.
      val (compressedData, footer) = gzipMember.splitAt(gzipMember.length - 8)
      val entity = HttpEntity.Chunked(
        ContentTypes.`text/plain(UTF-8)`,
        Source(List(HttpEntity.Chunk(compressedData), HttpEntity.Chunk(footer))))
      val response = HttpResponse(headers = List(`Content-Encoding`(HttpEncodings.gzip)), entity = entity)

      val decoded = Coders.decodeMessage(response)
      body(decoded) shouldEqual expected
      decoded.headers.exists(_.is("content-encoding")) shouldBe false
    }
    "leave a message without Content-Encoding unchanged" in {
      val response = HttpResponse(entity = HttpEntity(smallText))
      Coders.decodeMessage(response, coders) shouldEqual response
    }
    "leave a message with an encoding that none of the decoders supports unchanged" in {
      val response = encoded(Coders.Zstd)
      val decoded = Coders.decodeMessage(response)
      decoded shouldEqual response
      decoded.encoding shouldEqual HttpEncodings.zstd
    }
    "select a default or configured gzip decoder for a single modeled or raw gzip alias" in {
      val entity = gzipEntity
      val other = RawHeader("X-Other", "kept")
      val configured = Coders.Gzip.withMaxBytesPerChunk(16)
      for (header <- gzipAliasHeaders :+ RawHeader("Content-Encoding", "gzip")) {
        val response = HttpResponse(headers = List(header, other), entity = entity)
        for (decoded <- List(Coders.decodeMessage(response), Coders.decodeMessage(response, Seq(configured)))) {
          decoded.headers shouldEqual List(other)
          body(decoded) shouldEqual smallText
        }
      }
    }

    "prefer an exact custom gzip alias decoder over the canonical gzip fallback" in {
      val entity = gzipEntity
      for (header <- gzipAliasHeaders) {
        var selected = false
        val alias = new Decoder {
          override val encoding = HttpEncoding.custom("x-gzip")
          override def maxBytesPerChunk = Decoder.MaxBytesPerChunkDefault
          override def withMaxBytesPerChunk(size: Int): Decoder = this
          override def decoderFlow = Coders.Gzip.decoderFlow
          override def decodeMessage(message: HttpMessage): message.Self = {
            message.encoding.value shouldEqual "X-GZip"
            selected = true
            super.decodeMessage(message)
          }
        }
        val response = HttpResponse(headers = List(header), entity = entity)

        val decoded = Coders.decodeMessage(response, Seq(Coders.Gzip, alias))

        selected shouldBe true
        decoded.headers shouldEqual Nil
        body(decoded) shouldEqual smallText
      }
    }

    "select a configured flow-based gzip decoder for a single gzip alias" in {
      val entity = gzipEntity
      for (header <- gzipAliasHeaders) {
        val response = HttpResponse(headers = List(header), entity = entity)
        val decoded = Coders.decodeMessage(response, Seq(flowBasedGzip))

        decoded.headers shouldEqual Nil
        body(decoded) shouldEqual smallText
      }
    }

    "preserve the original response when a gzip alias fallback leaves it untouched" in {
      val entity = gzipEntity
      for (header <- gzipAliasHeaders) {
        var called = false
        val selectiveGzip = new Decoder {
          override val encoding = HttpEncodings.gzip
          override def maxBytesPerChunk = Decoder.MaxBytesPerChunkDefault
          override def withMaxBytesPerChunk(size: Int): Decoder = this
          override def decoderFlow = Coders.Gzip.decoderFlow
          override def decodeMessage(message: HttpMessage): message.Self = {
            message.encoding shouldEqual HttpEncodings.gzip
            called = true
            message.self
          }
        }
        val response = HttpResponse(headers = List(header), entity = entity)
        (Coders.decodeMessage(response, Seq(selectiveGzip)) should be).theSameInstanceAs(response)
        called shouldBe true
      }
    }

    "leave a gzip alias unchanged on requests and without a matching response decoder" in {
      val entity = gzipEntity
      for (header <- gzipAliasHeaders) {
        val request = HttpRequest(method = HttpMethods.POST, headers = List(header), entity = entity)
        (Coders.decodeMessage(request) should be).theSameInstanceAs(request)

        val response = HttpResponse(headers = List(header), entity = entity)
        (Coders.decodeMessage(response, Nil) should be).theSameInstanceAs(response)
        (Coders.decodeMessage(response, Seq(Coders.Deflate)) should be).theSameInstanceAs(response)
      }
    }

    "leave layered gzip aliases for an explicitly selected decoder" in {
      val inner = Coders.Deflate.encodeAsync(ByteString(smallText)).awaitResult(3.seconds.dilated)
      val outer = Coders.Gzip.encodeAsync(inner).awaitResult(3.seconds.dilated)
      val alias = HttpEncoding.custom("X-GZip")
      val response = HttpResponse(
        headers = List(`Content-Encoding`(HttpEncodings.deflate, alias)),
        entity = HttpEntity(outer))

      (Coders.decodeMessage(response) should be).theSameInstanceAs(response)

      val partial = Coders.Gzip.decodeMessage(response)
      partial.headers shouldEqual List(`Content-Encoding`(HttpEncodings.deflate))
      partial.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated).data shouldEqual inner
    }

    "leave a message with more than one encoding unchanged" in {
      val response = HttpResponse(
        entity = HttpEntity(ByteString("abc")),
        headers = List(`Content-Encoding`(HttpEncodings.gzip, HttpEncodings.zstd)))
      Coders.decodeMessage(response, coders) shouldEqual response
    }
  }
}
