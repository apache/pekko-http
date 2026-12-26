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

import java.io.ByteArrayInputStream
import java.util.Random
import java.util.zip.GZIPInputStream

import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.util.Success

import com.github.luben.zstd.{ Zstd => JniZstd }

import org.apache.pekko
import pekko.http.impl.engine.http2.Http2Protocol
import pekko.http.impl.util._
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.coding.Coders._
import pekko.http.scaladsl.coding.{ Decoder, Encoder }
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.ContentTypes.`application/octet-stream`
import pekko.http.scaladsl.model.HttpCharsets._
import pekko.http.scaladsl.model.HttpEntity.{ Chunk, ChunkStreamPart, LastChunk }
import pekko.http.scaladsl.model.MediaTypes._
import pekko.http.scaladsl.model.StatusCodes._
import pekko.http.scaladsl.model.headers.{ Trailer => TrailerHeader, _ }
import pekko.http.scaladsl.model.headers.HttpEncodings._
import pekko.http.scaladsl.settings.ServerSettings
import pekko.http.scaladsl.testkit.RouteTestTimeout
import pekko.stream.scaladsl.{ Flow, Sink, Source, Tcp }
import pekko.testkit._
import pekko.util.ByteString

import org.scalatest.Inside
import org.scalatest.matchers.Matcher

class CodingDirectivesSpec extends RoutingSpec with Inside {

  implicit val routeTestTimeout: RouteTestTimeout = RouteTestTimeout(3.seconds.dilated)

  val echoRequestContent: Route = { ctx => ctx.complete(ctx.request.entity.dataBytes.utf8String) }

  val yeah = complete("Yeah!")
  lazy val yeahGzipped = compress("Yeah!", Gzip)
  lazy val yeahDeflated = compress("Yeah!", Deflate)

  lazy val helloGzipped = compress("Hello", Gzip)
  lazy val helloDeflated = compress("Hello", Deflate)

  val nope = complete(404, "Nope!")
  lazy val nopeGzipped = compress("Nope!", Gzip)
  lazy val nopeDeflated = compress("Nope!", Deflate)

  "the requestEncodedWith directive" should {
    "match differently cased spellings of the same content coding" in {
      val coding = HttpEncoding.custom("example-codec")
      Post("/")                           ~> `Content-Encoding`(HttpEncoding.custom("Example-Codec")) ~>
      requestEncodedWith(coding) { yeah } ~> check { responseAs[String] shouldEqual "Yeah!" }
    }

    "reject a different content coding" in {
      val coding = HttpEncoding.custom("example-codec")
      Post("/")                           ~> `Content-Encoding`(HttpEncoding.custom("other-codec")) ~>
      requestEncodedWith(coding) { yeah } ~> check { rejection shouldEqual UnsupportedRequestEncodingRejection(coding) }
    }
  }

  "the NoEncoding decoder" should {
    "decode the request content if it has encoding 'identity'" in {
      Post("/", "yes") ~> `Content-Encoding`(identity) ~> {
        decodeRequestWith(NoCoding) { echoRequestContent }
      } ~> check { responseAs[String] shouldEqual "yes" }
    }
    "reject requests with content encoded with 'deflate'" in {
      Post("/", "yes") ~> `Content-Encoding`(deflate) ~> {
        decodeRequestWith(NoCoding) { echoRequestContent }
      } ~> check { rejection shouldEqual UnsupportedRequestEncodingRejection(identity) }
    }
    "decode the request content if no Content-Encoding header is present" in {
      Post("/", "yes") ~> decodeRequestWith(NoCoding) { echoRequestContent } ~> check {
        responseAs[String] shouldEqual "yes"
      }
    }
    "leave request without content unchanged" in {
      Post() ~> decodeRequestWith(NoCoding) { completeOk } ~> check { response shouldEqual Ok }
    }

    val echoDecodedEntity =
      decodeRequestWith(NoCoding) {
        extractRequest { request =>
          complete(HttpResponse(200, entity = request.entity))
        }
      }
    "leave Strict request entity unchanged" in {
      val data = ByteString(Array.fill[Byte](10000)(42.toByte))
      val strictEntity = HttpEntity.Strict(`application/octet-stream`, data)

      Post("/", strictEntity) ~> echoDecodedEntity ~> check {
        responseEntity shouldEqual strictEntity
      }
    }
    "leave Default request entity unchanged" in {
      val chunks = Vector(ByteString("abc"), ByteString("def"), ByteString("ghi"))
      val data = Source(chunks)

      val defaultEntity = HttpEntity.Default(`application/octet-stream`, 9, data)

      Post("/", defaultEntity) ~> echoDecodedEntity ~> check {
        inside(responseEntity) {
          case HttpEntity.Default(`application/octet-stream`, 9, dataChunks) =>
            dataChunks.grouped(1000).runWith(Sink.head).awaitResult(1.second.dilated).toVector shouldEqual chunks
        }
      }
    }
    // CloseDelimited not support for requests
    "leave Chunked request entity unchanged" in {
      val chunks =
        Vector(ByteString("abc"), ByteString("def"), ByteString("ghi"))
          .map(ChunkStreamPart(_))
      val data = Source(chunks)

      val defaultEntity = HttpEntity.Chunked(`application/octet-stream`, data)

      Post("/", defaultEntity) ~> echoDecodedEntity ~> check {
        inside(responseEntity) {
          case HttpEntity.Chunked(`application/octet-stream`, dataChunks) =>
            dataChunks.grouped(1000).runWith(Sink.head).awaitResult(1.second.dilated).toVector shouldEqual chunks
        }
      }
    }
  }

  "the Gzip decoder" should {
    "decode the request content if it has encoding 'gzip'" in {
      Post("/", helloGzipped) ~> `Content-Encoding`(gzip) ~> {
        decodeRequestWith(Gzip) { echoRequestContent }
      } ~> check { responseAs[String] shouldEqual "Hello" }
    }
    "preserve request trailers after decoding a chunked gzip entity" in {
      val trailer = LastChunk(trailer = List(RawHeader("x-test-trailer", "complete")))
      val (first, second) = helloGzipped.splitAt(helloGzipped.size / 2)
      val entity =
        HttpEntity.Chunked(ContentTypes.`text/plain(UTF-8)`, Source(List(Chunk(first), Chunk(second), trailer)))

      Post("/", entity) ~> `Content-Encoding`(gzip) ~> TrailerHeader(Seq("x-test-trailer")) ~> {
        decodeRequestWith(Gzip) {
          extractRequest { request =>
            inside(request.entity) {
              case decoded: HttpEntity.Chunked => complete(decoded)
            }
          }
        }
      } ~> check {
        inside(responseEntity) {
          case decoded: HttpEntity.Chunked =>
            val chunks = decoded.chunks.runWith(Sink.seq).awaitResult(1.second.dilated)
            chunks.last shouldEqual trailer
            chunks.collect { case part: LastChunk => part } shouldEqual Seq(trailer)
            chunks.init.map(_.data).foldLeft(ByteString.empty)(_ ++ _) shouldEqual ByteString("Hello")
        }
      }
    }
    "decode the request content if a raw Content-Encoding header says 'gzip'" in {
      Post("/", helloGzipped) ~> RawHeader("Content-Encoding", "gzip") ~> {
        decodeRequestWith(Gzip) { echoRequestContent }
      } ~> check { responseAs[String] shouldEqual "Hello" }
    }
    "reject the request content if it has encoding 'gzip' but is corrupt" in {
      // make sure there are no extra error logs
      EventFilter[IllegalRequestException](occurrences = 0).intercept {
        EventFilter.warning(start = "Illegal request", occurrences = 1).intercept {
          Post("/", fromHexDump("000102")) ~> `Content-Encoding`(gzip) ~> {
            decodeRequestWith(Gzip) {
              echoRequestContent
            }
          } ~> check {
            status shouldEqual BadRequest
            responseAs[String] shouldEqual "The request's encoding is corrupt"
          }
        }
      }
    }
    "reject truncated gzip request content" in {
      // make sure there are no extra error logs
      EventFilter[IllegalRequestException](occurrences = 0).intercept {
        EventFilter.warning(start = "Illegal request", occurrences = 1).intercept {
          Post("/", helloGzipped.dropRight(2)) ~> `Content-Encoding`(gzip) ~> {
            decodeRequestWith(Gzip) {
              echoRequestContent
            }
          } ~> check {
            status shouldEqual BadRequest
            responseAs[String] shouldEqual "The request's encoding is corrupt"
          }
        }
      }
    }
    "reject requests with content encoded with 'deflate'" in {
      Post("/", "Hello") ~> `Content-Encoding`(deflate) ~> {
        decodeRequestWith(Gzip) { completeOk }
      } ~> check { rejection shouldEqual UnsupportedRequestEncodingRejection(gzip) }
    }
    "reject requests without Content-Encoding header" in {
      Post("/", "Hello") ~> {
        decodeRequestWith(Gzip) { completeOk }
      } ~> check { rejection shouldEqual UnsupportedRequestEncodingRejection(gzip) }
    }
    "leave request without content unchanged" in {
      Post() ~> {
        decodeRequestWith(Gzip) { completeOk }
      } ~> check { response shouldEqual Ok }
    }
  }

  "a (decodeRequestWith(Gzip) | decodeRequestWith(NoEncoding)) compound directive" should {
    lazy val decodeWithGzipOrNoEncoding = decodeRequestWith(Gzip) | decodeRequestWith(NoCoding)
    "decode the request content if it has encoding 'gzip'" in {
      Post("/", helloGzipped) ~> `Content-Encoding`(gzip) ~> {
        decodeWithGzipOrNoEncoding { echoRequestContent }
      } ~> check { responseAs[String] shouldEqual "Hello" }
    }
    "decode the request content if it has encoding 'identity'" in {
      Post("/", "yes") ~> `Content-Encoding`(identity) ~> {
        decodeWithGzipOrNoEncoding { echoRequestContent }
      } ~> check { responseAs[String] shouldEqual "yes" }
    }
    "decode the request content if no Content-Encoding header is present" in {
      Post("/", "yes") ~> decodeWithGzipOrNoEncoding { echoRequestContent } ~> check {
        responseAs[String] shouldEqual "yes"
      }
    }
    "reject requests with content encoded with 'deflate'" in {
      Post("/", "yes") ~> `Content-Encoding`(deflate) ~> {
        decodeWithGzipOrNoEncoding { echoRequestContent }
      } ~> check {
        rejections shouldEqual Seq(
          UnsupportedRequestEncodingRejection(gzip),
          UnsupportedRequestEncodingRejection(identity))
      }
    }
  }

  "the default rejection handler for request encodings" should {
    "advertise when the route requires encoded request content" in {
      val gzipOnly = Route.seal(decodeRequestWith(Gzip) { echoRequestContent })

      Post("/", "ordinary upload") ~> gzipOnly ~> check {
        status shouldBe UnsupportedMediaType
        response.header[`Accept-Encoding`].map(_.encodings) shouldBe
        Some(Seq(HttpEncodingRange(gzip), identity.withQValue(0f)))
      }
      Post("/", helloGzipped) ~> `Content-Encoding`(gzip) ~> gzipOnly ~> check {
        status shouldBe OK
        responseAs[String] shouldBe "Hello"
        response.header[`Accept-Encoding`] shouldBe None
      }
    }

    "reject multiple modeled request codings without entering the inner route over HTTP/1.1" in {
      val layered = Deflate.encodeAsync(helloGzipped).awaitResult(3.seconds.dilated)
      val combined = List(RawHeader("Content-Encoding", "gzip, deflate"))
      val repeated = List(RawHeader("Content-Encoding", "gzip"), RawHeader("Content-Encoding", "deflate"))
      val cases = List(Gzip -> combined, Gzip.withMaxBytesPerChunk(1024) -> repeated)

      for ((decoder, fields) <- cases) {
        val invoked = new java.util.concurrent.atomic.AtomicBoolean(false)
        val inner: Route = context => {
          invoked.set(true)
          context.complete("accepted")
        }
        val route = extractRequest { request =>
          val codings = request.headers.collect { case header: `Content-Encoding` => header.encodings }.flatten
          codings shouldEqual Seq(gzip, deflate)
          decodeRequestWith(decoder) { inner }
        }

        Post("/", layered).withHeaders(fields) ~!> route ~> check {
          response.protocol shouldBe HttpProtocols.`HTTP/1.1`
          status shouldBe UnsupportedMediaType
          response.header[`Accept-Encoding`].map(_.encodings) shouldBe
          Some(Seq(HttpEncodingRange(gzip), identity.withQValue(0f)))
          invoked.get() shouldBe false
        }
      }
    }

    "reject multiple request codings in raw Content-Encoding headers without entering the inner route" in {
      val layered = Deflate.encodeAsync(helloGzipped).awaitResult(3.seconds.dilated)
      // A raw header reaches a route from an application, or from the wire if its value could not be parsed.
      val cases = List[(Decoder, List[HttpHeader])](
        Gzip -> List(RawHeader("Content-Encoding", "gzip, deflate")),
        Gzip.withMaxBytesPerChunk(1024) -> List(RawHeader("Content-Encoding", "gzip, deflate")),
        Gzip -> List(RawHeader("Content-Encoding", "gzip"), RawHeader("Content-Encoding", "deflate")),
        Gzip -> List(`Content-Encoding`(gzip), RawHeader("Content-Encoding", "deflate")),
        Deflate -> List(RawHeader("Content-Encoding", "gzip"), `Content-Encoding`(deflate)),
        Gzip -> List(RawHeader("Content-Encoding", "gzip"), RawHeader("Content-Encoding", "@")))

      for ((decoder, fields) <- cases) withClue(s"${decoder.encoding.value} decoder, $fields: ") {
        val invoked = new java.util.concurrent.atomic.AtomicBoolean(false)
        val inner: Route = context => {
          invoked.set(true)
          context.complete("accepted")
        }

        Post("/", layered).withHeaders(fields) ~> Route.seal(decodeRequestWith(decoder) { inner }) ~> check {
          status shouldBe UnsupportedMediaType
          response.header[`Accept-Encoding`].map(_.encodings) shouldBe
          Some(Seq(HttpEncodingRange(decoder.encoding), identity.withQValue(0f)))
          invoked.get() shouldBe false
        }
      }

      // The default decoders are alternatives as well, not a pipeline.
      Post("/", layered) ~> RawHeader("Content-Encoding", "gzip, deflate") ~> decodeRequest {
        echoRequestContent
      } ~> check {
        rejections.collect { case r: UnsupportedRequestEncodingRejection => r.supported } should not be empty
      }
    }

    "decode a single request coding next to a raw Content-Encoding header without codings" in {
      // A received `Content-Encoding` field without codings is kept as a raw header and adds no coding.
      val cases = List[List[HttpHeader]](
        List(`Content-Encoding`(gzip), RawHeader("Content-Encoding", "")),
        List(RawHeader("Content-Encoding", " "), `Content-Encoding`(gzip)),
        List(RawHeader("Content-Encoding", "gzip"), RawHeader("Content-Encoding", "")),
        List(RawHeader("Content-Encoding", "gzip, "), RawHeader("Content-Encoding", ",")))

      for (fields <- cases) withClue(s"$fields: ") {
        Post("/", helloGzipped).withHeaders(fields) ~> Route.seal(decodeRequestWith(Gzip) {
          echoRequestContent
        }) ~> check {
          status shouldBe OK
          responseAs[String] shouldEqual "Hello"
        }
      }
    }

    "keep delegating to a custom decoder with the same name as a built-in decoder" in {
      val layered = Deflate.encodeAsync(helloGzipped).awaitResult(3.seconds.dilated)
      val delegated = new java.util.concurrent.atomic.AtomicBoolean(false)
      val custom = new Decoder {
        override val encoding: HttpEncoding = gzip
        override val maxBytesPerChunk: Int = Decoder.MaxBytesPerChunkDefault
        override def withMaxBytesPerChunk(maxBytesPerChunk: Int): Decoder = this
        override def decoderFlow = Flow[ByteString]
        override def decodeMessage(message: HttpMessage): message.Self = {
          delegated.set(true)
          message.self
        }
      }

      Post("/", layered) ~> `Content-Encoding`(gzip, deflate) ~> decodeRequestWith(custom) { yeah } ~> check {
        status shouldBe OK
        delegated.get() shouldBe true
      }
    }

    "advertise only the route's supported codings in their first spelling and drain the entity" in {
      val custom = HttpEncoding.custom("Example-Codec")
      val sameCoding = HttpEncoding.custom("example-codec")
      val upload = path("upload") {
        (requestEncodedWith(custom) | requestEncodedWith(sameCoding) | decodeRequestWith(NoCoding)) { yeah }
      }
      val other = path("other") {
        decodeRequestWith(Gzip) { yeah }
      }
      val bodyChunks = Vector(ByteString("ordinary "), ByteString("upload"))
      val drainedChunks = Promise[Vector[ByteString]]()
      val terminated = Promise[pekko.Done]()
      val data = Source.unfold(Vector.empty[ByteString]) { emitted =>
        if (emitted.size < bodyChunks.size) {
          val next = bodyChunks(emitted.size)
          Some((emitted :+ next, next))
        } else {
          drainedChunks.success(emitted)
          None
        }
      }.watchTermination((_, done) => terminated.completeWith(done))
      val entity = HttpEntity(`application/octet-stream`, data)
      val request = Post("/upload", entity).addHeader(`Content-Encoding`(HttpEncoding.custom("other-codec")))

      request ~> Route.seal(upload ~ other) ~> check {
        status shouldBe UnsupportedMediaType
        response.headers.filter(_.is("accept-encoding")) shouldEqual Seq(
          `Accept-Encoding`(Seq(HttpEncodingRange(custom), HttpEncodingRange(identity))))
        responseAs[String] shouldEqual
        "The request's Content-Encoding is not supported. Expected:\nExample-Codec or example-codec or identity"
      }
      terminated.future.awaitResult(3.seconds.dilated) shouldBe pekko.Done
      // Normal cancellation can also complete watchTermination, but does not pull the source through EOF.
      drainedChunks.future.value shouldBe Some(Success(bodyChunks))
    }

    "not advertise a literal wildcard declaration as a supported coding" in {
      val literalWildcard = requestEncodedWith(HttpEncoding.custom("*")) { yeah }
      val gzipOnly = requestEncodedWith(gzip) { yeah }

      Post() ~> Route.seal(literalWildcard ~ gzipOnly) ~> check {
        status shouldBe UnsupportedMediaType
        response.headers.filter(_.is("accept-encoding")) shouldEqual Seq(
          `Accept-Encoding`(Seq(HttpEncodingRange(gzip), identity.withQValue(0f))))
      }
      Post() ~> Route.seal(literalWildcard) ~> check {
        status shouldBe UnsupportedMediaType
        response.headers.exists(_.is("accept-encoding")) shouldBe false
        responseAs[String] shouldEqual "The request's Content-Encoding is not supported. Expected:\n*"
      }
    }

    "keep a content-type rejection ahead of a coding rejection without advertising codings" in {
      val route = requestEncodedWith(gzip) { yeah } ~
        reject(UnsupportedRequestContentTypeRejection(Set.empty, Some(`application/octet-stream`)))

      Post("/", HttpEntity(`application/octet-stream`, ByteString("ordinary upload"))) ~> Route.seal(route) ~> check {
        status shouldBe UnsupportedMediaType
        response.headers.exists(_.is("accept-encoding")) shouldBe false
        responseAs[String] shouldEqual "The request's Content-Type [application/octet-stream] is not supported."
      }
    }

    "keep a later rejection after an alternative accepts the request coding" in {
      val route = decodeRequestWith(Gzip) { yeah } ~
        decodeRequestWith(NoCoding) { reject(ValidationRejection("A description is required.")) }

      Post("/", "ordinary upload") ~> Route.seal(route) ~> check {
        status shouldBe BadRequest
        response.headers.exists(_.is("accept-encoding")) shouldBe false
        responseAs[String] shouldEqual "A description is required."
      }
    }
  }

  "the encoder" should {
    "encode the response content with GZIP if the response is not a success and request has no Accept-Encoding header" in {
      Post() ~> {
        encodeResponseWith(Gzip) { nope }
      } ~> check { strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), nopeGzipped) }
    }
    "encode the response content with Deflate if the response is not a success and request has no Accept-Encoding header" in {
      Post() ~> {
        encodeResponseWith(Deflate) { nope }
      } ~> check { strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), nopeDeflated) }
    }
    "leave a 204 with a compressible media type unencoded over HTTP/1.1" in {
      // Keep the 204 bodyless while giving its entity a compressible media type.
      val textType = ContentTypes.`text/plain(UTF-8)`
      val payload = ByteString("gzip control")
      val validator = ETag(EntityTag("document-v1", weak = true))
      val request = Get().addHeader(`Accept-Encoding`(gzip))

      def routeFor(code: StatusCode, entity: ResponseEntity): Route =
        encodeResponseWith(Gzip) {
          complete(HttpResponse(code, headers = List(validator), entity = entity))
        }

      request ~!> routeFor(NoContent, HttpEntity.empty(textType)) ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        status shouldBe NoContent
        header[ETag] shouldBe Some(validator)
        header("Content-Encoding") shouldBe None
        strictify(responseEntity).data shouldBe ByteString.empty
      }

      request ~!> routeFor(OK, HttpEntity(textType, payload)) ~> check {
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        status shouldBe OK
        contentType shouldBe textType
        header[ETag] shouldBe Some(validator)
        response should haveContentEncoding(gzip)
        val compressed = strictify(responseEntity).data
        val in = new GZIPInputStream(new ByteArrayInputStream(compressed.toArray))
        try ByteString(in.readAllBytes()) shouldBe payload
        finally in.close()
      }
    }
    "not encode the response content with Deflate if the response is of status not allowing entity" in {
      Post() ~> {
        encodeResponseWith(Deflate) { complete(100, "Let's continue!") }
      } ~> check {
        response should haveNoContentEncoding
        response shouldEqual HttpResponse(StatusCodes.Continue, entity = HttpEntity.Empty)
      }
    }
    "encode the response content with GZIP if the response is of status allowing entity" in {
      Post() ~> {
        encodeResponseWith(Gzip) { nope }
      } ~> check {
        response should haveContentEncoding(gzip)
      }
    }
  }

  "the Gzip encoder" should {
    "encode the response content with GZIP if the client accepts it with a dedicated Accept-Encoding header" in {
      Post() ~> `Accept-Encoding`(gzip) ~> {
        encodeResponseWith(Gzip) { yeah }
      } ~> check {
        response should haveContentEncoding(gzip)
        strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), yeahGzipped)
      }
    }
    "encode the response content with GZIP if the request has no Accept-Encoding header" in {
      Post() ~> {
        encodeResponseWith(Gzip) { yeah }
      } ~> check { strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), yeahGzipped) }
    }
    "reject the request if the client does not accept GZIP encoding" in {
      Post() ~> `Accept-Encoding`(identity) ~> {
        encodeResponseWith(Gzip) { completeOk }
      } ~> check { rejection shouldEqual UnacceptedResponseEncodingRejection(gzip) }
    }
    "leave responses without content unchanged" in {
      Post() ~> `Accept-Encoding`(gzip) ~> {
        encodeResponseWith(Gzip) { completeOk }
      } ~> check {
        response shouldEqual Ok
        response should haveNoContentEncoding
      }
    }
    "leave responses with an already set Content-Encoding header unchanged" in {
      Post() ~> `Accept-Encoding`(gzip) ~> {
        encodeResponseWith(Gzip) {
          RespondWithDirectives.respondWithHeader(`Content-Encoding`(identity)) { completeOk }
        }
      } ~> check { response shouldEqual Ok.withHeaders(`Content-Encoding`(identity)) }
    }
    "leave a pre-encoded response with a raw Content-Encoding header unchanged" in {
      val header = RawHeader("cOnTeNt-EnCoDiNg", "gzip")
      val entity = HttpEntity(ContentType(`text/plain`, `UTF-8`), helloGzipped)

      Post() ~> `Accept-Encoding`(gzip) ~> {
        encodeResponseWith(Gzip) {
          complete(Ok.withHeaders(header).withEntity(entity))
        }
      } ~> check {
        response.headers.filter(_.is("content-encoding")) shouldEqual List(header)
        strictify(responseEntity) shouldEqual entity
      }
    }
    "preserve an acceptable declared coding when another encoder is preferred over HTTP/1.1" in {
      val text = ByteString("A selected body that can be sent as plain text or deflate.")
      val contentType = ContentTypes.`text/plain(UTF-8)`
      val buffer = new java.io.ByteArrayOutputStream
      // RFC 9110 section 8.4.1.2: the deflate content coding has a zlib wrapper.
      val deflated = new java.util.zip.DeflaterOutputStream(buffer)
      try deflated.write(text.toArray)
      finally deflated.close()
      val storedBytes = ByteString.fromArray(buffer.toByteArray)

      val route = encodeResponseWith(Deflate, Gzip) {
        parameter("body") {
          case "stored" =>
            complete(HttpResponse(
              headers = List(RawHeader("Content-Encoding", "deflate")),
              entity = HttpEntity(contentType, storedBytes)))
          case _ => complete(HttpEntity(contentType, text))
        }
      }
      // Both codings are acceptable, but gzip has the higher weight (RFC 9110 section 12.5.3).
      val headers = List(`Accept-Encoding`(gzip, deflate.withQValue(0.4f)))
      val timeout = 5.seconds.dilated
      val http = Http()
      val binding = http.newServerAt("127.0.0.1", 0).bind(route).awaitResult(timeout)
      try {
        def fetch(variant: String): (HttpResponse, ByteString) = {
          val uri = Uri(s"http://127.0.0.1:${binding.localAddress.getPort}/?body=$variant")
          val response = http.singleRequest(HttpRequest(uri = uri, headers = headers)).awaitResult(timeout)
          val body = response.entity.toStrict(timeout).awaitResult(timeout).data
          response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
          response.status shouldEqual OK
          (response, body)
        }

        val (stored, received) = fetch("stored")
        stored.headers.filter(_.is("content-encoding")) shouldEqual List(`Content-Encoding`(deflate))
        received shouldEqual storedBytes
        val inflated = new java.util.zip.InflaterInputStream(new ByteArrayInputStream(received.toArray))
        try ByteString.fromArray(inflated.readAllBytes()) shouldEqual text
        finally inflated.close()

        val (fresh, compressed) = fetch("fresh")
        fresh.headers.filter(_.is("content-encoding")) shouldEqual List(`Content-Encoding`(gzip))
        val unzipped = new GZIPInputStream(new ByteArrayInputStream(compressed.toArray))
        try ByteString.fromArray(unzipped.readAllBytes()) shouldEqual text
        finally unzipped.close()
      } finally binding.terminate(timeout).awaitResult(timeout + timeout)
    }
    "correctly encode the chunk stream produced by a chunked response" in {
      val text = "This is a somewhat lengthy text that is being chunked by the autochunk directive!"
      val textChunks =
        () =>
          text.grouped(8).map { chars =>
            Chunk(chars.mkString): ChunkStreamPart
          }
      val chunkedTextEntity = HttpEntity.Chunked(ContentTypes.`text/plain(UTF-8)`, Source.fromIterator(textChunks))

      Post() ~> `Accept-Encoding`(gzip) ~> {
        encodeResponseWith(Gzip) {
          complete(chunkedTextEntity)
        }
      } ~> check {
        response should haveContentEncoding(gzip)
        chunks.size shouldEqual (11 + 1) // 11 regular + the last one
        val bytes = chunks.foldLeft(ByteString.empty)(_ ++ _.data)
        Gzip.decode(bytes).awaitResult(1.second.dilated) should readAs(text)
      }
    }
    "preserve a declared trailer when decoding an HTTP/1.1 gzip response" in {
      val first = ByteString("report ")
      val second = ByteString("complete")
      val trailer = RawHeader("X-Report-State", "ready")
      val declaration = TrailerHeader(Seq(trailer.name))
      val terminal = LastChunk(trailer = List(trailer))
      val entity =
        HttpEntity.Chunked(ContentTypes.`text/plain(UTF-8)`, Source(List(Chunk(first), Chunk(second), terminal)))
      val acceptsTrailers = TE(TransferEncodings.trailers)
      val receivedTrailerSupport = Promise[(Option[TE], Option[Connection])]()

      val host = "127.0.0.1"
      val timeout = 3.seconds.dilated
      val route = extractRequest { request =>
        receivedTrailerSupport.success((request.header[TE], request.header[Connection]))
        encodeResponseWith(Gzip) {
          complete(HttpResponse(headers = List(declaration), entity = entity))
        }
      }
      val binding = Http().newServerAt(host, 0).bind(route).awaitResult(timeout)
      try {
        val request = HttpRequest(uri = "/report",
          headers = List(`Accept-Encoding`(gzip), acceptsTrailers, Connection("TE")))
        val parts = Source.single(request)
          .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
          .mapAsync(1) { result =>
            result.status shouldEqual OK
            result.protocol shouldEqual HttpProtocols.`HTTP/1.1`
            result should haveContentEncoding(gzip)
            val decoded = decodeMessage(result)
            decoded.headers.exists(_.is("content-encoding")) shouldBe false
            // RFC 9110 section 6.5: keep retained trailer fields separate from the initial fields.
            decoded.header[TrailerHeader].map(_.values) shouldEqual Some(Seq("X-Report-State"))
            decoded.headers.exists(_.is("x-report-state")) shouldBe false
            decoded.entity match {
              case chunked: HttpEntity.Chunked => chunked.chunks.runWith(Sink.seq)
              case other                       => fail(s"Expected a decoded chunked response entity, got $other")
            }
          }
          .runWith(Sink.head)
          .awaitResult(timeout)

        val (receivedTE, receivedConnection) = receivedTrailerSupport.future.awaitResult(timeout)
        receivedTE shouldEqual Some(acceptsTrailers)
        withClue(s"Expected the TE connection option in $receivedConnection: ") {
          receivedConnection.exists(_.tokens.exists(_.equalsIgnoreCase("TE"))) shouldBe true
        }
        parts.lastOption shouldEqual Some(terminal)
        parts.collect { case last: LastChunk => last } shouldEqual Seq(terminal)
        parts.foldLeft(ByteString.empty)(_ ++ _.data) shouldEqual ByteString("report complete")
      } finally binding.terminate(1.second.dilated).awaitResult(timeout)
    }
    "preserve gzip response bytes across an empty stream element" in {
      val first = ByteString("before ")
      val last = ByteString("after")
      // Include an empty element in the application source and check that the decoded surrounding bytes survive.
      val entity = HttpEntity.Default(ContentTypes.`text/plain(UTF-8)`, first.size + last.size,
        Source(List(first, ByteString.empty, last)))

      Post() ~> `Accept-Encoding`(gzip) ~> {
        encodeResponseWith(Gzip) {
          complete(entity)
        }
      } ~> check {
        response should haveContentEncoding(gzip)
        val compressed = chunks.foldLeft(ByteString.empty)(_ ++ _.data)
        Gzip.decode(compressed).awaitResult(1.second.dilated) shouldEqual (first ++ last)
      }
    }
    "correctly encode the chunk stream produced by an empty chunked response" in {
      val emptyChunkedEntity = HttpEntity.Chunked(ContentTypes.`text/plain(UTF-8)`, Source.empty)

      Post() ~> `Accept-Encoding`(gzip) ~> {
        encodeResponseWith(Gzip) {
          complete(emptyChunkedEntity)
        }
      } ~> check {
        response should haveContentEncoding(gzip)
        val bytes = chunks.foldLeft(ByteString.empty)(_ ++ _.data)
        Gzip.decode(bytes).awaitResult(1.second.dilated) should readAs("")
      }
    }
  }

  private def checkWireResponse(headers: Seq[HttpHeader], route: Route)(
      assertions: (HttpResponse, ByteString) => Unit): Unit = {
    val binding = Http().newServerAt("127.0.0.1", 0).bind(route).awaitResult(3.seconds.dilated)
    try {
      val uri = s"http://127.0.0.1:${binding.localAddress.getPort}/"
      val response = Http().singleRequest(HttpRequest(uri = uri, headers = headers)).awaitResult(3.seconds.dilated)
      val data = response.entity.toStrict(3.seconds.dilated).awaitResult(3.seconds.dilated).data
      assertions(response, data)
    } finally binding.terminate(1.second.dilated).awaitResult(3.seconds.dilated)
  }

  "response encoding negotiation for an optional Accept-Encoding field" should {
    "distinguish an omitted field from requests that select identity over HTTP/1.1" in {
      val expectedBody = ByteString("Yeah!")
      // RFC 9110 section 12.5.5: application-supplied selecting fields apply to both variants.
      val vary = RawHeader("Vary", "Accept-Language, Accept-Encoding")

      def checkRequest(headers: Seq[HttpHeader], expectedFields: Seq[HttpHeader])(
          assertions: (HttpResponse, ByteString) => Unit): Unit = {
        val receivedFields = Promise[Seq[HttpHeader]]()
        val route = extractRequest { request =>
          receivedFields.trySuccess(request.headers.filter(_.is("accept-encoding")))
          // Put gzip first so the preference when any coding is acceptable is observable.
          encodeResponseWith(Gzip, NoCoding) {
            RespondWithDirectives.respondWithHeader(vary) { yeah }
          }
        }

        checkWireResponse(headers, route) { (response, data) =>
          receivedFields.future.awaitResult(3.seconds.dilated) shouldEqual expectedFields
          response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
          response.status shouldEqual OK
          response.headers.filter(_.is("vary")).map(_.value) shouldEqual List("Accept-Language, Accept-Encoding")
          assertions(response, data)
        }
      }

      checkRequest(Nil, Nil) { (response, data) =>
        response.headers.filter(_.is("content-encoding")) shouldEqual List(`Content-Encoding`(gzip))
        val decoded = new GZIPInputStream(new ByteArrayInputStream(data.toArray))
        try ByteString.fromArray(decoded.readAllBytes()) shouldEqual expectedBody
        finally decoded.close()
      }

      // RFC 9110 section 12.5.3: excluding gzip still allows identity; a named identity overrides "*;q=0".
      val identityCases = List(
        "" -> `Accept-Encoding`(),
        "gzip;q=0" -> `Accept-Encoding`(gzip.withQValue(0f)),
        "*;q=0, identity;q=0.4" -> `Accept-Encoding`(HttpEncodingRange.`*`(0f), identity.withQValue(0.4f)))
      for ((value, expectedField) <- identityCases) {
        withClue(s"Accept-Encoding: '$value': ") {
          checkRequest(List(RawHeader("Accept-Encoding", value)), List(expectedField)) { (response, data) =>
            response.headers.exists(_.is("content-encoding")) shouldBe false
            data shouldEqual expectedBody
          }
        }
      }
    }
  }

  "response coding for a transparent HEAD" should {
    "preserve the GET coding selected for gzip or identity over HTTP/1.1" in {
      val timeout = 5.seconds.dilated
      val host = "127.0.0.1"
      val contentType = ContentTypes.`text/plain(UTF-8)`
      val expected = ByteString("report: ready")
      val route = path("report") {
        get { encodeResponseWith(Gzip, NoCoding) { complete(HttpEntity(contentType, expected)) } }
      }
      val settings = pekko.http.scaladsl.settings.ServerSettings(system)
        .withEnableHttp2(false)
        .withTransparentHeadRequests(true)
      val binding = Http().newServerAt(host, 0).withSettings(settings).bind(route).awaitResult(timeout)
      try {
        val cases = for {
          (encoding, coding) <- List("gzip;q=1, identity;q=0.4" -> Some(gzip), "identity;q=1, gzip;q=0.4" -> None)
          method <- List(HttpMethods.HEAD, HttpMethods.GET)
        } yield HttpRequest(method, "/report", headers = List(RawHeader("Accept-Encoding", encoding))) -> coding

        val responses = Source(cases.map(_._1))
          .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
          .mapAsync(1)(response => response.entity.toStrict(timeout).map(entity => response -> entity))
          .runWith(Sink.seq)
          .awaitResult(timeout)

        responses.size shouldBe cases.size
        // RFC 9110 section 9.3.2: HEAD preserves known GET metadata but does not send content.
        for (((request, coding), (response, entity)) <- cases.zip(responses)) {
          withClue(s"${request.method.value}, ${coding.map(_.value).getOrElse("identity")}: ") {
            response.protocol shouldBe HttpProtocols.`HTTP/1.1`
            response.status shouldBe OK
            entity.contentType shouldBe contentType
            response.headers.filter(_.is("content-encoding")) shouldBe coding.map(`Content-Encoding`(_)).toList
            if (request.method == HttpMethods.HEAD) entity.data shouldBe ByteString.empty
            else if (coding.contains(gzip)) {
              val decoded = new GZIPInputStream(new ByteArrayInputStream(entity.data.toArray))
              try ByteString.fromArray(decoded.readAllBytes()) shouldBe expected
              finally decoded.close()
            } else entity.data shouldBe expected
          }
        }
      } finally binding.terminate(1.second.dilated).awaitResult(timeout)
    }
  }

  "response coding for a localized representation" should {
    "preserve the selected language and body over HTTP/1.1" in {
      val english = Language("en")
      val frenchCanadian = Language("fr-CA")
      val route = MiscDirectives.selectPreferredLanguage(english, frenchCanadian) { selected =>
        encodeResponseWith(Gzip, NoCoding) {
          val greeting = if (selected == frenchCanadian) "Allô!" else "Welcome!"
          RespondWithDirectives.respondWithHeader(`Content-Language`(selected)) {
            complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, greeting))
          }
        }
      }

      val identityPreferred = "identity;q=1, gzip;q=0.4"
      val frenchPreferred = "fr;q=1, en;q=0.6"
      // A language range may select a longer tag: RFC 9110 section 12.5.4 and RFC 4647 section 3.3.1.
      val cases = List(
        ("en;q=1, fr;q=0.6", identityPreferred, "en", "Welcome!", false),
        (frenchPreferred, identityPreferred, "fr-ca", "Allô!", false),
        (frenchPreferred, "gzip;q=1, identity;q=0.4", "fr-ca", "Allô!", true))
      for ((language, encoding, expectedLanguage, expectedBody, compressed) <- cases) {
        val headers = List(RawHeader("Accept-Language", language), RawHeader("Accept-Encoding", encoding))
        checkWireResponse(headers, route) { (response, data) =>
          response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
          response.status shouldEqual OK
          response.headers.count(_.is("content-language")) shouldBe 1
          response.header[`Content-Language`].map(_.value.toLowerCase(java.util.Locale.ROOT)) shouldBe
          Some(expectedLanguage)
          val payload = if (compressed) {
            response.headers.filter(_.is("content-encoding")) shouldEqual List(`Content-Encoding`(gzip))
            val decoded = new GZIPInputStream(new ByteArrayInputStream(data.toArray))
            try ByteString.fromArray(decoded.readAllBytes())
            finally decoded.close()
          } else {
            response.headers.exists(_.is("content-encoding")) shouldBe false
            data
          }
          payload shouldEqual ByteString(expectedBody)
        }
      }
    }
  }

  "response encoding negotiation across repeated Accept-Encoding header fields" should {
    // Each scenario lists Accept-Encoding field values, sent over the network either as separate header lines or
    // combined into one line, so that the server's parsing of repeated header lines is covered too.
    val scenarios = Seq(
      ("weight codings listed in different fields", Seq("gzip;q=0.5", "deflate;q=0.9"), Some(Deflate)),
      ("apply an explicit exclusion over a wildcard", Seq("*;q=0.8", "gzip;q=0"), Some(Deflate)),
      ("reject when all available codings are explicitly excluded", Seq("*", "gzip;q=0", "deflate;q=0"), None),
      // RFC 9110 doesn't define the meaning of a repeated coding; the range with the highest q-value wins,
      // regardless of field order.
      ("prefer the higher q-value when a coding is excluded and then accepted", Seq("gzip;q=0", "gzip"), Some(Gzip)),
      ("prefer the higher q-value when a coding is accepted and then excluded", Seq("gzip", "gzip;q=0"), Some(Gzip)))

    for {
      (description, fieldValues, expected) <- scenarios
      split <- Seq(false, true)
    } {
      s"$description (split=$split)" in {
        val headers =
          if (split) fieldValues.map(RawHeader("Accept-Encoding", _))
          else Seq(RawHeader("Accept-Encoding", fieldValues.mkString(", ")))
        checkWireResponse(headers, encodeResponseWith(Gzip, Deflate) { yeah }) { (response, data) =>
          expected match {
            case Some(coder) =>
              response.status shouldEqual OK
              response should haveContentEncoding(coder.encoding)
              coder.decode(data).awaitResult(1.second.dilated) should readAs("Yeah!")
            case None =>
              response.status shouldEqual NotAcceptable
              response.header[`Content-Encoding`] shouldEqual None
          }
        }
      }
    }

    "ignore an empty list element without losing the weights" in {
      val received = Promise[Option[`Accept-Encoding`]]()
      val route = extractRequest { request =>
        received.trySuccess(request.header[`Accept-Encoding`])
        encodeResponseWith(Gzip, Deflate) { yeah }
      }

      checkWireResponse(Seq(RawHeader("Accept-Encoding", "gzip;q=0.5,, deflate;q=0.9")), route) { (response, data) =>
        received.future.awaitResult(3.seconds.dilated) shouldEqual
        Some(`Accept-Encoding`(gzip.withQValue(0.5f), deflate.withQValue(0.9f)))
        response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
        response.status shouldEqual OK
        response should haveContentEncoding(deflate)
        Deflate.decode(data).awaitResult(1.second.dilated) should readAs("Yeah!")
      }
    }
  }

  "the Zstd coder" should {
    "decode the request content if it has encoding 'zstd'" in {
      Post("/", compress("Hello", Zstd)) ~> `Content-Encoding`(zstd) ~> {
        decodeRequestWith(Zstd) { echoRequestContent }
      } ~> check { responseAs[String] shouldEqual "Hello" }
    }
    "decode a zstd frame larger than both HTTP/2 receive windows" in {
      val timeout = 5.seconds.dilated
      val host = "127.0.0.1"
      val window = Http2Protocol.InitialWindowSize
      val input = new Array[Byte](3 * 64 * 1024)
      new Random(41L).nextBytes(input)
      val plain = ByteString.fromArray(input)
      val compressed = ByteString.fromArray(JniZstd.compress(input))
      compressed.size should be > (2 * window)

      val seen = Promise[(HttpProtocol, Boolean, HttpEncoding)]()
      val route = extractRequest { request =>
        seen.trySuccess((request.protocol, request.entity.isStrict, request.encoding))
        decodeRequestWith(Zstd) {
          entity(as[ByteString]) { decoded => complete(HttpEntity(`application/octet-stream`, decoded)) }
        }
      }
      val settings = ServerSettings(system).withEnableHttp2(true).mapHttp2Settings(
        _.withMinCollectStrictEntitySize(0)
          .withIncomingConnectionLevelBufferSize(window)
          .withIncomingStreamLevelBufferSize(window))
      val http = Http()
      val binding = http.newServerAt(host, 0).withSettings(settings).bind(route).awaitResult(timeout)
      try {
        // RFC 9113 section 6.9.1: the receive windows account for the encoded DATA payload.
        val upload = HttpEntity(`application/octet-stream`, Source(compressed.grouped(8192).toVector))
        val request = HttpRequest(HttpMethods.POST, "/upload",
          headers = List(`Content-Encoding`(zstd)), entity = upload)
        val responses = Source.single(request)
          .via(http.connectionTo(host).toPort(binding.localAddress.getPort).http2WithPriorKnowledge())
          .mapAsync(1)(_.toStrict(timeout))
          .runWith(Sink.seq)
          .awaitResult(timeout)

        seen.future.awaitResult(timeout) shouldBe (HttpProtocols.`HTTP/2.0`, false, zstd)
        responses.map(r => (r.protocol, r.status, r.entity)) shouldBe
        Seq((HttpProtocols.`HTTP/2.0`, OK, HttpEntity(`application/octet-stream`, plain)))
      } finally binding.terminate(1.second.dilated).awaitResult(timeout)
    }
    "encode the response content with zstd if the client accepts it" in {
      Post() ~> `Accept-Encoding`(zstd) ~> {
        encodeResponseWith(Zstd) { yeah }
      } ~> check {
        response should haveContentEncoding(zstd)
        Zstd.decode(strictify(responseEntity).data).awaitResult(1.second.dilated) should readAs("Yeah!")
      }
    }
    "prefer zstd if it is the first coder and the client accepts it" in {
      Post() ~> `Accept-Encoding`(gzip, zstd) ~> {
        encodeResponseWith(Zstd, Gzip) { yeah }
      } ~> check {
        response should haveContentEncoding(zstd)
      }
    }
    "not be used by the default coders" in {
      Post() ~> `Accept-Encoding`(zstd) ~> {
        encodeResponse { yeah }
      } ~> check {
        response should haveNoContentEncoding
      }
    }
  }

  "the encodeResponseWithDictionary directive" should {
    val dictionary = ByteString("the content of the dictionary, Yeah!")
    lazy val coder = Dcz(dictionary)
    lazy val route = encodeResponseWithDictionary(hash => if (hash == coder.dictionaryHash) Some(coder) else None) {
      yeah
    }
    lazy val available = `Available-Dictionary`(coder.dictionaryHash)
    val otherHash = `Available-Dictionary`(ByteString(new Array[Byte](32)))
    val site = RawHeader("Sec-Fetch-Site", "cross-site")
    val origin = Origin(HttpOrigin("https://example.com"))
    def varyHeader = response.headers.filter(_.is("vary")).map(_.value)
    val vary = Seq("Accept-Encoding, Available-Dictionary")

    def shouldBeDcz() = {
      response should haveContentEncoding(dcz)
      coder.decode(strictify(responseEntity).data).awaitResult(1.second.dilated) should readAs("Yeah!")
      varyHeader shouldEqual vary
    }

    "use the dictionary if the client accepts dcz and has it" in {
      Get() ~> `Accept-Encoding`(dcz, gzip) ~> available ~> route ~> check { shouldBeDcz() }
      Get() ~> `Accept-Encoding`(dcz)       ~> available ~> route ~> check { shouldBeDcz() }
    }
    "fall back to the default coders for an unknown dictionary" in {
      Get() ~> `Accept-Encoding`(dcz, gzip) ~> otherHash ~> route ~> check {
        response should haveContentEncoding(gzip)
        varyHeader shouldEqual vary
      }
    }
    "fall back to the default coders if the client does not accept dcz" in {
      Get() ~> `Accept-Encoding`(gzip) ~> available ~> route ~> check {
        response should haveContentEncoding(gzip)
        varyHeader shouldEqual vary
      }
      Get() ~> `Accept-Encoding`(dcz.withQValue(0f), gzip) ~> available ~> route ~> check {
        response should haveContentEncoding(gzip)
      }
    }
    "not treat a wildcard in Accept-Encoding as accepting dcz" in {
      Get() ~> `Accept-Encoding`(HttpEncodingRange.`*`) ~> available ~> route ~> check {
        (response.encoding should not).equal(dcz)
      }
    }
    "not use a coder of another dictionary than the requested one" in {
      val wrongRoute = encodeResponseWithDictionary(_ => Some(coder)) { yeah }
      Get() ~> `Accept-Encoding`(dcz, gzip) ~> otherHash ~> wrongRoute ~> check {
        response should haveContentEncoding(gzip)
      }
    }
    "use the given fallback encoders" in {
      val withFallback =
        encodeResponseWithDictionary(hash => if (hash == coder.dictionaryHash) Some(coder) else None, Deflate) { yeah }
      Get() ~> `Accept-Encoding`(deflate) ~> withFallback ~> check {
        response should haveContentEncoding(deflate)
      }
      Get() ~> `Accept-Encoding`(gzip) ~> withFallback ~> check {
        rejection shouldEqual UnacceptedResponseEncodingRejection(deflate)
      }
    }
    "reject like ordinary negotiation if there is no usable dictionary and no acceptable fallback" in {
      val onlyDcz = `Accept-Encoding`(dcz, identity.withQValue(0f))
      val expected = UnacceptedResponseEncodingRejection(Set[HttpEncoding](identity, gzip, deflate))
      var innerRouteRuns = 0
      def corsRoute(allowed: Option[`Access-Control-Allow-Origin`]) =
        encodeResponseWithDictionary(_ => Some(coder)) { ctx =>
          innerRouteRuns += 1
          val inner: Route = allowed.fold[Route](yeah)(respondWithHeader(_) { yeah })
          inner(ctx)
        }

      // the dictionary is used if it can be, as the client accepts 'dcz'
      Get() ~> onlyDcz ~> available ~> route ~> check { shouldBeDcz() }

      // an unknown dictionary
      Get() ~> onlyDcz ~> otherHash ~> route ~> check { rejection shouldEqual expected }
      // no Available-Dictionary header
      Get() ~> onlyDcz ~> route ~> check { rejection shouldEqual expected }
      // a cross-origin request that must not use the dictionary, which is known without the response
      Get()           ~> onlyDcz ~> available ~> site ~> RawHeader("Sec-Fetch-Mode", "no-cors") ~>
      corsRoute(None) ~> check { rejection shouldEqual expected }
      innerRouteRuns shouldEqual 0

      // for a CORS request it depends on the response
      def cors = Get() ~> onlyDcz                                                                         ~> available ~> site ~> RawHeader("Sec-Fetch-Mode", "cors") ~> origin
      cors             ~> corsRoute(Some(`Access-Control-Allow-Origin`.`*`))                              ~> check { shouldBeDcz() }
      cors             ~> corsRoute(None)                                                                 ~> check { rejection shouldEqual expected }
      cors             ~> corsRoute(Some(`Access-Control-Allow-Origin`(HttpOrigin("https://other.org")))) ~> check {
        rejection shouldEqual expected
      }
    }
    "not encode a response that the message filter excludes" in {
      val binary = encodeResponseWithDictionary(_ => Some(coder)) {
        complete(HttpEntity(ContentType(`image/png`), ByteString("png")))
      }
      Get() ~> `Accept-Encoding`(dcz) ~> available ~> binary ~> check {
        response should haveNoContentEncoding
      }
    }
    "reject a response that the message filter excludes if the client accepts no other coding" in {
      val onlyDcz = `Accept-Encoding`(dcz, identity.withQValue(0f))
      val binary = encodeResponseWithDictionary(_ => Some(coder)) {
        complete(HttpEntity(ContentType(`image/png`), ByteString("png")))
      }
      Get() ~> onlyDcz ~> available ~> binary ~> check {
        rejection shouldEqual UnacceptedResponseEncodingRejection(Set[HttpEncoding](identity, gzip, deflate))
      }
      // a response without content needs no coding
      val noContent = encodeResponseWithDictionary(_ => Some(coder)) { complete(NoContent) }
      Get() ~> onlyDcz ~> available ~> noContent ~> check {
        status shouldEqual NoContent
        response should haveNoContentEncoding
      }
    }
    "rank dcz with the other codings by the quality the client gives them" in {
      Get() ~> `Accept-Encoding`(gzip, dcz.withQValue(0.1f)) ~> available ~> route ~> check {
        response should haveContentEncoding(gzip)
        varyHeader shouldEqual vary
      }
      Get() ~> `Accept-Encoding`(identity, dcz.withQValue(0.1f)) ~> available ~> route ~> check {
        response should haveNoContentEncoding
        varyHeader shouldEqual vary
      }
      // on equal quality the dictionary wins
      Get() ~> `Accept-Encoding`(gzip.withQValue(0.5f), dcz.withQValue(0.5f)) ~> available ~> route ~> check {
        shouldBeDcz()
      }
      Get() ~> `Accept-Encoding`(gzip.withQValue(0.5f), dcz) ~> available ~> route ~> check { shouldBeDcz() }
    }
    "follow the cross-origin rules of RFC 9842" in {
      def withMode(mode: String) = Get() ~> `Accept-Encoding`(dcz, gzip) ~> available ~> site ~>
        RawHeader("Sec-Fetch-Mode", mode)
      def corsRoute(allowed: `Access-Control-Allow-Origin`) =
        encodeResponseWithDictionary(_ => Some(coder)) { respondWithHeader(allowed) { yeah } }

      Get()                                  ~> `Accept-Encoding`(dcz) ~> available ~> RawHeader("Sec-Fetch-Site", "same-origin") ~>
      RawHeader("Sec-Fetch-Mode", "no-cors") ~> route                  ~> check { shouldBeDcz() }
      Get()                                  ~> `Accept-Encoding`(dcz) ~> available ~> site                                       ~> route ~> check { shouldBeDcz() }
      withMode("navigate")                   ~> route                  ~> check { shouldBeDcz() }

      withMode("no-cors") ~> route ~> check { response should haveContentEncoding(gzip) }
      // no Access-Control-Allow-Origin
      withMode("cors") ~> origin ~> route ~> check { response should haveContentEncoding(gzip) }
      // no Origin
      withMode("cors") ~> corsRoute(`Access-Control-Allow-Origin`.`*`) ~> check {
        response should haveContentEncoding(gzip)
      }
      withMode("cors") ~> origin ~> corsRoute(`Access-Control-Allow-Origin`.`*`) ~> check {
        response should haveContentEncoding(dcz)
      }
      withMode("cors") ~> origin ~> corsRoute(`Access-Control-Allow-Origin`(origin.origins.head)) ~> check {
        response should haveContentEncoding(dcz)
      }
      withMode("cors") ~> origin ~> corsRoute(`Access-Control-Allow-Origin`(HttpOrigin("https://other.org"))) ~> check {
        response should haveContentEncoding(gzip)
      }
    }
    "match Origin and Access-Control-Allow-Origin that are raw headers" in {
      def withCors = Get() ~> `Accept-Encoding`(dcz, gzip) ~> available ~> site ~> RawHeader("Sec-Fetch-Mode", "cors")
      def rawCorsRoute(allowed: String) =
        encodeResponseWithDictionary(_ => Some(coder)) {
          respondWithHeader(RawHeader("Access-Control-Allow-Origin", allowed)) { yeah }
        }
      val rawOrigin = RawHeader("Origin", "https://example.com")

      withCors ~> rawOrigin ~> rawCorsRoute("*")                     ~> check { shouldBeDcz() }
      withCors ~> rawOrigin ~> rawCorsRoute(" https://example.com ") ~> check { shouldBeDcz() }
      withCors ~> origin    ~> rawCorsRoute("https://example.com")   ~> check { shouldBeDcz() }
      withCors ~> rawOrigin ~> rawCorsRoute("https://other.org")     ~> check { response should haveContentEncoding(gzip) }
    }
    "add only the Vary fields that the response does not list yet" in {
      def withVary(vary: String*) =
        encodeResponseWithDictionary(_ => Some(coder)) { respondWithHeaders(vary.map(RawHeader("Vary", _))) { yeah } }
      def dczWithVary(expected: String*) = {
        response should haveContentEncoding(dcz)
        varyHeader should contain theSameElementsAs expected
      }

      Get() ~> `Accept-Encoding`(dcz) ~> available ~> withVary("Origin") ~> check {
        dczWithVary("Origin", "Accept-Encoding, Available-Dictionary")
      }
      Get() ~> `Accept-Encoding`(dcz) ~> available ~> withVary("origin, accept-encoding") ~> check {
        dczWithVary("origin, accept-encoding", "Available-Dictionary")
      }
      Get() ~> `Accept-Encoding`(dcz) ~> available ~> withVary("Accept-Encoding", "Available-Dictionary") ~> check {
        dczWithVary("Accept-Encoding", "Available-Dictionary")
      }
      Get() ~> `Accept-Encoding`(dcz) ~> available ~> withVary("*") ~> check { dczWithVary("*") }
      // also without the dictionary
      Get() ~> `Accept-Encoding`(gzip) ~> available ~> withVary("*") ~> check {
        response should haveContentEncoding(gzip)
        varyHeader shouldEqual Seq("*")
      }
    }
  }

  "the Dcz coder" should {
    "decode a request with decodeRequestWith, and reject one for another dictionary with 400" in {
      val coder = Dcz(ByteString("the content of the dictionary"))
      Post("/", compress("Hello", coder)) ~> `Content-Encoding`(dcz) ~> {
        decodeRequestWith(coder) { echoRequestContent }
      } ~> check { responseAs[String] shouldEqual "Hello" }

      Post("/", compress("Hello", Dcz(ByteString("another dictionary")))) ~> `Content-Encoding`(dcz) ~> {
        handleExceptions(ExceptionHandler { case e: IllegalRequestException => complete(e.status) }) {
          decodeRequestWith(coder) { echoRequestContent }
        }
      } ~> check { status shouldEqual BadRequest }
    }
    "reject a request with more than one content coding in decodeRequestWith" in {
      val coder = Dcz(ByteString("the content of the dictionary"))
      Post("/", compress("Hello", coder)) ~> `Content-Encoding`(gzip, dcz) ~> {
        decodeRequestWith(coder) { echoRequestContent }
      } ~> check { rejection shouldEqual UnsupportedRequestEncodingRejection(dcz) }
    }
    "remove only a matching outermost coding in decodeMessage" in {
      val coder = Dcz(ByteString("the content of the dictionary"))
      val layered = Post("/", compress("Hello", coder)).withHeaders(`Content-Encoding`(gzip, dcz))
      val decoded = coder.decodeMessage(layered)
      decoded.header[`Content-Encoding`] shouldEqual Some(`Content-Encoding`(gzip))
      decoded.entity.toStrict(1.second.dilated).awaitResult(1.second.dilated).data should readAs("Hello")

      val other = Post("/", "Hello").withHeaders(`Content-Encoding`(gzip))
      coder.decodeMessage(other) shouldEqual other
    }
  }

  "the encodeResponseWith(NoEncoding) directive" should {
    "produce a response if no Accept-Encoding is present in the request" in {
      Post() ~> encodeResponseWith(NoCoding) { completeOk } ~> check {
        response shouldEqual Ok
        response should haveNoContentEncoding
      }
    }
    "produce a not encoded response if the client only accepts non matching encodings" in {
      Post() ~> `Accept-Encoding`(gzip, identity) ~> {
        encodeResponseWith(NoCoding) { completeOk }
      } ~> check {
        response shouldEqual Ok
        response should haveNoContentEncoding
      }

      Post() ~> `Accept-Encoding`(gzip) ~> {
        encodeResponseWith(Deflate, NoCoding) { completeOk }
      } ~> check {
        response shouldEqual Ok
        response should haveNoContentEncoding
      }
    }
    "reject the request if the request has an 'Accept-Encoding: identity; q=0' header" in {
      Post() ~> `Accept-Encoding`(identity.withQValue(0f)) ~> {
        encodeResponseWith(NoCoding) { completeOk }
      } ~> check { rejection shouldEqual UnacceptedResponseEncodingRejection(identity) }
    }
  }

  "a (encodeResponse(Gzip) | encodeResponse(NoEncoding)) compound directive" should {
    lazy val encodeGzipOrIdentity = encodeResponseWith(Gzip) | encodeResponseWith(NoCoding)
    "produce a not encoded response if the request has no Accept-Encoding header" in {
      Post() ~> {
        encodeGzipOrIdentity { completeOk }
      } ~> check {
        response shouldEqual Ok
        response should haveNoContentEncoding
      }
    }
    "produce a GZIP encoded response if the request has an `Accept-Encoding: deflate;q=0.5, gzip` header" in {
      Post() ~> `Accept-Encoding`(deflate.withQValue(.5f), gzip) ~> {
        encodeGzipOrIdentity { yeah }
      } ~> check {
        response should haveContentEncoding(gzip)
        strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), yeahGzipped)
      }
    }
    "produce a non-encoded response if the request has an `Accept-Encoding: identity` header" in {
      Post() ~> `Accept-Encoding`(identity) ~> {
        encodeGzipOrIdentity { completeOk }
      } ~> check {
        response shouldEqual Ok
        response should haveNoContentEncoding
      }
    }
    "produce a non-encoded response if the request has an `Accept-Encoding: deflate` header" in {
      Post() ~> `Accept-Encoding`(deflate) ~> {
        encodeGzipOrIdentity { completeOk }
      } ~> check {
        response shouldEqual Ok
        response should haveNoContentEncoding
      }
    }
  }

  "implicit identity response encoding" should {
    val identityRoute = responseEncodingAccepted(identity) { yeah }

    "accept an unencoded response when the request lists only gzip" in {
      Get("/") ~> `Accept-Encoding`(gzip.withQValue(0.4f)) ~> identityRoute ~> check {
        responseAs[String] shouldEqual "Yeah!"
        response should haveNoContentEncoding
      }
    }

    "reject when identity is explicitly excluded or excluded by a wildcard" in {
      val wildcardExcluded = HttpEncodingRange.`*`(0f)
      for (accept <-
          List(`Accept-Encoding`(gzip, identity.withQValue(0f)), `Accept-Encoding`(gzip, wildcardExcluded))) {
        Get("/") ~> accept ~> identityRoute ~> check {
          rejection shouldEqual UnacceptedResponseEncodingRejection(identity)
        }
      }
    }

    "give explicit identity precedence over a wildcard" in {
      Get("/") ~> `Accept-Encoding`(HttpEncodingRange.`*`(0f), identity.withQValue(0.4f)) ~> identityRoute ~> check {
        responseAs[String] shouldEqual "Yeah!"
      }
      Get("/") ~> `Accept-Encoding`(HttpEncodingRange.`*`, identity.withQValue(0f)) ~> identityRoute ~> check {
        rejection shouldEqual UnacceptedResponseEncodingRejection(identity)
      }
    }

    "not change the preference for an explicitly accepted compressor" in {
      Get("/") ~> `Accept-Encoding`(gzip.withQValue(0.4f)) ~> encodeResponse { yeah } ~> check {
        response should haveContentEncoding(gzip)
        strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), yeahGzipped)
      }
    }
  }

  "the encodeResponse directive" should {
    "produce a non-encoded response if the request has no Accept-Encoding header" in {
      Get("/") ~> {
        encodeResponse { completeOk }
      } ~> check {
        response shouldEqual Ok
        response should haveNoContentEncoding
      }
    }
    "produce a GZIP encoded response if the request has an `Accept-Encoding: gzip, deflate` header" in {
      Get("/") ~> `Accept-Encoding`(gzip, deflate) ~> {
        encodeResponse { yeah }
      } ~> check {
        response should haveContentEncoding(gzip)
        strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), yeahGzipped)
      }
    }
    "produce a Deflate encoded response if the request has an `Accept-Encoding: deflate` header" in {
      Get("/") ~> `Accept-Encoding`(deflate) ~> {
        encodeResponse { yeah }
      } ~> check {
        response should haveContentEncoding(deflate)
        strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), yeahDeflated)
      }
    }
  }

  "the encodeResponseWith directive" should {
    "produce a response encoded with the specified Encoder if the request has a matching Accept-Encoding header" in {
      Get("/") ~> `Accept-Encoding`(gzip) ~> {
        encodeResponseWith(Gzip) { yeah }
      } ~> check {
        response should haveContentEncoding(gzip)
        strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), yeahGzipped)
      }
    }
    "produce a response encoded with one of the specified Encoders if the request has a matching Accept-Encoding header" in {
      Get("/") ~> `Accept-Encoding`(deflate) ~> {
        encodeResponseWith(Gzip, Deflate) { yeah }
      } ~> check {
        response should haveContentEncoding(deflate)
        strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), yeahDeflated)
      }
    }
    "produce a response encoded with the first of the specified Encoders if the request has no Accept-Encoding header" in {
      Get("/") ~> {
        encodeResponseWith(Gzip, Deflate) { yeah }
      } ~> check {
        response should haveContentEncoding(gzip)
        strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), yeahGzipped)
      }
    }
    "produce a response with no encoding if the request has an empty Accept-Encoding header" in {
      Get("/") ~> `Accept-Encoding`() ~> {
        encodeResponseWith(Gzip, Deflate, NoCoding) { yeah }
      } ~> check {
        responseAs[String] shouldEqual "Yeah!"
        response should haveNoContentEncoding
      }
    }
    "prefer an explicitly allowed identity coding over an excluded wildcard" in {
      val excludedWildcard = HttpEncodingRange.`*`(0f)
      val route = encodeResponseWith(Gzip, NoCoding) { yeah }

      Get("/") ~> `Accept-Encoding`(excludedWildcard, identity) ~> route ~> check {
        responseAs[String] shouldEqual "Yeah!"
        response should haveNoContentEncoding
      }

      Get("/") ~> `Accept-Encoding`(excludedWildcard) ~> route ~> check {
        rejection shouldEqual UnacceptedResponseEncodingRejection(Set(gzip, identity))
      }
    }
    "reject an empty Accept-Encoding header when no identity encoder is offered" in {
      Get("/") ~> `Accept-Encoding`() ~> {
        encodeResponseWith(Gzip, Deflate) { yeah }
      } ~> check {
        rejection shouldEqual UnacceptedResponseEncodingRejection(Set(gzip, deflate))
      }
    }
    "combine an empty Accept-Encoding field with a non-empty field in either order" in {
      for (fields <- List(List(`Accept-Encoding`(), `Accept-Encoding`(gzip)),
          List(`Accept-Encoding`(gzip), `Accept-Encoding`()))) {
        Get("/").withHeaders(fields) ~> {
          encodeResponseWith(Gzip, Deflate) { yeah }
        } ~> check {
          response should haveContentEncoding(gzip)
          strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), yeahGzipped)
        }
      }
    }
    "negotiate the correct content encoding" in {
      Get("/") ~> `Accept-Encoding`(identity.withQValue(.5f), deflate.withQValue(0f), gzip) ~> {
        encodeResponseWith(NoCoding, Deflate, Gzip) { yeah }
      } ~> check {
        response should haveContentEncoding(gzip)
        strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), yeahGzipped)
      }

      Get("/") ~> `Accept-Encoding`(HttpEncodingRange.`*`, deflate.withQValue(0.2)) ~> {
        encodeResponseWith(Deflate, Gzip) { yeah }
      } ~> check {
        response should haveContentEncoding(gzip)
        strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), yeahGzipped)
      }
    }
    "select an available response encoding when an unsupported extension has higher quality" in {
      val unavailable = HttpEncoding.custom("example-coding")
      Get("/") ~> `Accept-Encoding`(unavailable, gzip.withQValue(0.4f)) ~> {
        encodeResponseWith(Gzip) { yeah }
      } ~> check {
        status shouldBe OK
        response should haveContentEncoding(gzip)
        val compressed = strictify(responseEntity).data
        Gzip.decode(compressed).awaitResult(1.second.dilated) should readAs("Yeah!")
      }
    }
    "reject the request if it has an Accept-Encoding header with an encoding that doesn't match" in {
      Get("/") ~> `Accept-Encoding`(deflate) ~> {
        encodeResponseWith(Gzip) { yeah }
      } ~> check {
        rejection shouldEqual UnacceptedResponseEncodingRejection(gzip)
      }
    }
    "reject the request if it has an Accept-Encoding header with an encoding that matches but is blacklisted" in {
      Get("/") ~> `Accept-Encoding`(gzip.withQValue(0f)) ~> {
        encodeResponseWith(Gzip) { yeah }
      } ~> check {
        rejection shouldEqual UnacceptedResponseEncodingRejection(gzip)
      }
    }
  }

  "the decodeRequest directive" should {
    "decode the request content if it has a `Content-Encoding: gzip` header and the content is gzip encoded" in {
      Post("/", helloGzipped) ~> `Content-Encoding`(gzip) ~> {
        decodeRequest { echoRequestContent }
      } ~> check { responseAs[String] shouldEqual "Hello" }
    }
    "decode the request content if it has a `Content-Encoding: deflate` header and the content is deflate encoded" in {
      Post("/", helloDeflated) ~> `Content-Encoding`(deflate) ~> {
        decodeRequest { echoRequestContent }
      } ~> check { responseAs[String] shouldEqual "Hello" }
    }
    "decode the request content if it has a `Content-Encoding: identity` header and the content is not encoded" in {
      Post("/", "yes") ~> `Content-Encoding`(identity) ~> {
        decodeRequest { echoRequestContent }
      } ~> check { responseAs[String] shouldEqual "yes" }
    }
    "decode the request content using NoEncoding if no Content-Encoding header is present" in {
      Post("/", "yes") ~> decodeRequest { echoRequestContent } ~> check { responseAs[String] shouldEqual "yes" }
    }
    "reject the request if it has a `Content-Encoding: deflate` header but the request is encoded with Gzip" in {
      // make sure there are no extra error logs
      EventFilter[IllegalRequestException](occurrences = 0).intercept {
        EventFilter.warning(start = "Illegal request", occurrences = 1).intercept {
          Post("/", helloGzipped) ~> `Content-Encoding`(deflate) ~>
          decodeRequest {
            echoRequestContent
          } ~> check {
            status shouldEqual BadRequest
            responseAs[String] shouldEqual "The request's encoding is corrupt"
          }
        }
      }
    }
  }

  "request decoding over HTTP/1.0" should {
    "decode a gzipped request with a Content-Length and send a close-delimited response over TCP" in {
      val route = decodeRequest {
        extractRequest { request =>
          complete(HttpEntity.Chunked.fromData(`application/octet-stream`, request.entity.dataBytes))
        }
      }
      val binding = Http().newServerAt("localhost", 0).bind(route).awaitResult(3.seconds.dilated)
      try {
        val head = ByteString(
          s"POST / HTTP/1.0\r\nHost: localhost\r\nContent-Encoding: gzip\r\nContent-Length: ${helloGzipped.size}\r\n\r\n")
        val response = Source.single(head ++ helloGzipped)
          .concat(Source.maybe[ByteString])
          .via(Tcp().outgoingConnection(binding.localAddress))
          .runFold(ByteString.empty)(_ ++ _)
          .awaitResult(3.seconds.dilated)
          .utf8String
        response should startWith("HTTP/1.1 200 OK\r\n")
        response should include("Connection: close\r\n")
        (response should not).include("Transfer-Encoding")
        response should endWith("\r\n\r\nHello")
      } finally binding.unbind().awaitResult(3.seconds.dilated)
    }

    "reject corrupt gzip content" in {
      Post("/", "not gzip").withProtocol(HttpProtocols.`HTTP/1.0`) ~> `Content-Encoding`(gzip) ~>
      decodeRequest { echoRequestContent }                         ~> check {
        status shouldEqual BadRequest
        responseAs[String] shouldEqual "The request's encoding is corrupt"
      }
    }

    "accept a custom decoder that keeps the request's protocol and entity length" in {
      val coding = HttpEncoding.custom("example-codec")
      val decoder = new Decoder {
        def encoding = coding
        def maxBytesPerChunk = Decoder.MaxBytesPerChunkDefault
        def withMaxBytesPerChunk(maxBytesPerChunk: Int): Decoder = this
        def decoderFlow = Flow[ByteString]
        override def decodeMessage(message: HttpMessage): message.Self = message.removeHeader("Content-Encoding")
      }
      Post("/", "Hello").withProtocol(HttpProtocols.`HTTP/1.0`) ~> `Content-Encoding`(coding) ~>
      decodeRequestWith(decoder) { echoRequestContent }         ~> check { responseAs[String] shouldEqual "Hello" }
    }
  }

  "the decodeRequestWith directive" should {
    "decode the request content if its `Content-Encoding` header matches the specified encoder" in {
      Post("/", helloGzipped) ~> `Content-Encoding`(gzip) ~> {
        decodeRequestWith(Gzip) { echoRequestContent }
      } ~> check { responseAs[String] shouldEqual "Hello" }
    }
    "reject the request if its `Content-Encoding` header doesn't match the specified encoder" in {
      Post("/", helloGzipped) ~> `Content-Encoding`(deflate) ~> {
        decodeRequestWith(Gzip) { echoRequestContent }
      } ~> check {
        rejection shouldEqual UnsupportedRequestEncodingRejection(gzip)
      }
    }
    "reject the request when decoding with GZIP and no Content-Encoding header is present" in {
      Post("/", "yes") ~> decodeRequestWith(Gzip) { echoRequestContent } ~> check {
        rejection shouldEqual UnsupportedRequestEncodingRejection(gzip)
      }
    }
  }

  "the (decodeRequest & encodeResponse) compound directive" should {
    lazy val decodeEncode = decodeRequest & encodeResponse
    "decode a GZIP encoded request and produce a none encoded response if the request has no Accept-Encoding header" in {
      Post("/", helloGzipped) ~> `Content-Encoding`(gzip) ~> {
        decodeEncode { echoRequestContent }
      } ~> check {
        response should haveNoContentEncoding
        strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), "Hello")
      }
    }
    "decode a GZIP encoded request and produce a Deflate encoded response if the request has an `Accept-Encoding: deflate` header" in {
      Post("/", helloGzipped) ~> `Content-Encoding`(gzip) ~> `Accept-Encoding`(deflate) ~> {
        decodeEncode { echoRequestContent }
      } ~> check {
        response should haveContentEncoding(deflate)
        strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), helloDeflated)
      }
    }
    "decode an unencoded request and produce a GZIP encoded response if the request has an `Accept-Encoding: gzip` header" in {
      Post("/", "Hello") ~> `Accept-Encoding`(gzip) ~> {
        decodeEncode { echoRequestContent }
      } ~> check {
        response should haveContentEncoding(gzip)
        strictify(responseEntity) shouldEqual HttpEntity(ContentType(`text/plain`, `UTF-8`), helloGzipped)
      }
    }
  }

  "the default marshaller" should {
    "allow compressed responses with no body for informational messages" in {
      Get() ~> `Accept-Encoding`(HttpEncodings.compress) ~> {
        encodeResponse {
          complete { StatusCodes.Continue }
        }
      } ~> check {
        status shouldBe StatusCodes.Continue
      }
    }
    "allow gzipped responses with no body for 204 messages" in {
      Get() ~> `Accept-Encoding`(HttpEncodings.gzip) ~> {
        encodeResponse {
          complete { StatusCodes.NoContent }
        }
      } ~> check {
        status shouldBe StatusCodes.NoContent
      }
    }
  }

  def compress(input: String, encoder: Encoder): ByteString =
    encoder.encodeAsync(ByteString(input)).awaitResult(3.seconds.dilated)

  def hexDump(bytes: Array[Byte]) = bytes.map("%02x" format _).mkString
  def fromHexDump(dump: String) = dump.grouped(2).toArray.map(chars => Integer.parseInt(new String(chars), 16).toByte)

  def haveNoContentEncoding: Matcher[HttpResponse] = be(None).compose { (_: HttpResponse).header[`Content-Encoding`] }
  def haveContentEncoding(encoding: HttpEncoding): Matcher[HttpResponse] =
    be(Some(`Content-Encoding`(encoding))).compose { (_: HttpResponse).header[`Content-Encoding`] }

  def readAs(string: String, charset: String = "UTF8") = be(string).compose { (_: ByteString).decodeString(charset) }

  def strictify(entity: HttpEntity) = entity.toStrict(1.second.dilated).awaitResult(1.second.dilated)
}
