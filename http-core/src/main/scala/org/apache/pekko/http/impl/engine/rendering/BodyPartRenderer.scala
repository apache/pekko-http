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

package org.apache.pekko.http.impl.engine.rendering

import java.security.SecureRandom

import org.parboiled2.util.Base64

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.impl.engine.parsing.BodyPartParser
import pekko.http.impl.engine.rendering.RenderSupport._
import pekko.http.impl.util._
import pekko.http.scaladsl.model.HttpEntity._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers._
import pekko.stream.scaladsl.Source
import pekko.stream.stage._
import pekko.stream.{ Attributes, FlowShape, Inlet, Outlet }
import pekko.util.ByteString

/**
 * INTERNAL API
 */
@InternalApi
private[http] object BodyPartRenderer {

  type FilenameEncoding = Multipart.FormData.FilenameEncoding
  val ExtendedFilename = Multipart.FormData.FilenameEncoding.Extended
  val AsciiFilename = Multipart.FormData.FilenameEncoding.Ascii
  val PercentEncodedFilename = Multipart.FormData.FilenameEncoding.PercentEncoded

  def streamed(
      boundary: String,
      partHeadersSizeHint: Int,
      log: LoggingAdapter): GraphStage[FlowShape[Multipart.BodyPart, Source[ChunkStreamPart, Any]]] =
    streamed(boundary, partHeadersSizeHint, log, ExtendedFilename)

  def streamed(
      boundary: String,
      partHeadersSizeHint: Int,
      _log: LoggingAdapter,
      filenameEncoding: FilenameEncoding): GraphStage[FlowShape[Multipart.BodyPart, Source[ChunkStreamPart, Any]]] = {
    requireValidBoundary(boundary)
    new GraphStage[FlowShape[Multipart.BodyPart, Source[ChunkStreamPart, Any]]] {
      var firstBoundaryRendered = false

      val in: Inlet[Multipart.BodyPart] = Inlet("BodyPartRenderer.in")
      val out: Outlet[Source[ChunkStreamPart, Any]] = Outlet("BodyPartRenderer.out")
      override val shape: FlowShape[Multipart.BodyPart, Source[ChunkStreamPart, Any]] = FlowShape(in, out)

      override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
        new GraphStageLogic(shape) with InHandler with OutHandler with StageLoggingWithOverride {
          override def logOverride: LoggingAdapter = _log

          override def onPush(): Unit = {
            val r = new ByteStringRendering(partHeadersSizeHint)

            def bodyPartChunks(data: Source[ByteString, Any]): Source[ChunkStreamPart, Any] = {
              val entityChunks = data.map[ChunkStreamPart](Chunk(_))
              (chunkStream(r.get) ++ entityChunks).mapMaterializedValue(_ => ())
            }

            def completePartRendering(entity: HttpEntity): Source[ChunkStreamPart, Any] =
              entity match {
                case x if x.isKnownEmpty       => chunkStream(r.get)
                case Strict(_, data)           => chunkStream((r ~~ data).get)
                case Default(_, _, data)       => bodyPartChunks(data)
                case IndefiniteLength(_, data) => bodyPartChunks(data)
              }

            val bodyPart = grab(in)
            renderPartHead(r, boundary, first = !firstBoundaryRendered, bodyPart, filenameEncoding, log)
            firstBoundaryRendered = true

            push(out, completePartRendering(bodyPart.entity))
          }

          override def onPull(): Unit =
            if (isClosed(in)) completeRendering()
            else pull(in)

          override def onUpstreamFinish(): Unit =
            if (isAvailable(out)) completeRendering()

          private def completeRendering(): Unit = {
            push(out, chunkStream(closingBoundary(boundary)))
            completeStage()
          }

          setHandlers(in, out, this)
        }

      private def chunkStream(byteString: ByteString): Source[ChunkStreamPart, Any] =
        Source.single(Chunk(byteString))

    }
  }

  // `partHead` and `closingBoundary` are for sources that supply the data of all parts themselves, for example to
  // read them through one file handle. Such a source emits a head, the data of the part, the next head and so on.
  def partHead(boundary: String, first: Boolean, part: Multipart.BodyPart, log: LoggingAdapter): ByteString = {
    val r = new ByteStringRendering(128)
    renderPartHead(r, boundary, first, part, ExtendedFilename, log)
    r.get
  }

  def closingBoundary(boundary: String): ByteString = {
    val r = new ByteStringRendering(boundary.length + 6)
    renderFinalBoundary(r, boundary)
    r.get
  }

  def strict(parts: Seq[Multipart.BodyPart.Strict], boundary: String,
      partHeadersSizeHint: Int, log: LoggingAdapter): ByteString =
    strict(parts, boundary, partHeadersSizeHint, log, ExtendedFilename)

  def strict(parts: Seq[Multipart.BodyPart.Strict], boundary: String,
      partHeadersSizeHint: Int, log: LoggingAdapter, filenameEncoding: FilenameEncoding): ByteString = {
    requireValidBoundary(boundary)
    val r = new ByteStringRendering(partHeadersSizeHint)
    if (parts.nonEmpty) {
      var first = true
      for (part <- parts) {
        renderPartHead(r, boundary, first, part, filenameEncoding, log)
        first = false
        r ~~ part.entity.data
      }
    }
    renderFinalBoundary(r, boundary)
    r.get
  }

  private def partHeaders(part: Multipart.BodyPart, encoding: FilenameEncoding): Seq[HttpHeader] =
    if (encoding == ExtendedFilename || !part.isInstanceOf[Multipart.FormData.BodyPart]) part.headers
    else part.headers.map {
      case header: `Content-Disposition`
          if header.dispositionType == ContentDispositionTypes.`form-data` && header.params.contains("filename") =>
        val params = header.params - "filename*"
        val renderedParams = params.get("filename").fold(params) { filename =>
          val r = new StringRendering
          if (encoding == AsciiFilename)
            r.putReplaced(filename, keep = Rendering.contentDispositionFilenameSafeChars, placeholder = '?')
          else
            UriRendering.encode(r, filename, java.nio.charset.StandardCharsets.UTF_8,
              keep = Rendering.contentDispositionFilenameSafeChars, replaceSpaces = false)
          params.updated("filename", r.get)
        }
        // Render the header here rather than with the shared `Content-Disposition` renderer, which would add a
        // filename* parameter for the percent signs that the percent-encoded filename contains. `filename` comes
        // first, the other parameters follow as the shared renderer writes them.
        renderedParams.get("filename").fold[HttpHeader](header.copy(params = renderedParams)) { filename =>
          val r = new StringRendering
          r ~~ header.dispositionType ~~ "; filename=\"" ~~ filename ~~ '"'
          (renderedParams - "filename").foreach {
            case (k, v) if k.endsWith("*") =>
              r ~~ "; " ~~ k ~~ '=' ~~ "UTF-8''"
              UriRendering.encode(r, v, java.nio.charset.StandardCharsets.UTF_8,
                keep = pekko.http.impl.model.parser.CharacterClasses.`attr-char`, replaceSpaces = false)
            case (k, v) => r ~~ "; " ~~ k ~~ '=' ~~#! v
          }
          RawHeader("Content-Disposition", r.get)
        }
      case header => header
    }

  // RFC 2046, section 5.1.1: boundary delimiters "must be no longer than 70 characters, not counting the two
  // leading hyphens"
  private final val MaxBoundaryLength = 70

  // The boundary is written to the delimiter lines as it is.
  def requireValidBoundary(boundary: String): Unit = {
    BodyPartParser.requireValidBoundary(boundary)
    require(boundary.length <= MaxBoundaryLength,
      s"'boundary' parameter of multipart Content-Type must not be longer than $MaxBoundaryLength characters")
  }

  private def renderPartHead(r: Rendering, boundary: String, first: Boolean, part: Multipart.BodyPart,
      filenameEncoding: FilenameEncoding, log: LoggingAdapter): Unit = {
    renderBoundary(r, boundary, suppressInitialCrLf = first)
    renderEntityContentType(r, part.entity)
    renderHeaders(r, partHeaders(part, filenameEncoding), log)
  }

  private def renderBoundary(r: Rendering, boundary: String, suppressInitialCrLf: Boolean): Unit = {
    if (!suppressInitialCrLf) r ~~ CrLf
    r ~~ '-' ~~ '-' ~~ boundary ~~ CrLf
  }

  private def renderFinalBoundary(r: Rendering, boundary: String): Unit =
    r ~~ CrLf ~~ '-' ~~ '-' ~~ boundary ~~ '-' ~~ '-'

  private def renderHeaders(r: Rendering, headers: Seq[HttpHeader], log: LoggingAdapter): Unit = {
    headers.foreach(renderHeader(r, log))
    r ~~ CrLf
  }

  private def renderHeader(r: Rendering, log: LoggingAdapter): HttpHeader => Unit = {
    case x: `Content-Length` =>
      suppressionWarning(log, x,
        "explicit `Content-Length` header is not allowed. Use the appropriate HttpEntity subtype.")

    case x: `Content-Type` =>
      suppressionWarning(log, x,
        "explicit `Content-Type` header is not allowed. Set `HttpRequest.entity.contentType` instead.")

    case x: RawHeader if (x.is("content-type")) || (x.is("content-length")) =>
      suppressionWarning(log, x, "illegal RawHeader")

    case x => r ~~ x
  }

  // Both direct entities and marshallers draw from the same lazily initialized secure source.
  lazy val defaultBoundaryRandom: SecureRandom = new SecureRandom()

  /**
   * Creates a new random number of the given length and base64 encodes it (using a custom "safe" alphabet).
   * The encoding gives four characters for every three bytes. More bytes than fit into a boundary are not used.
   */
  def randomBoundary(length: Int = 18, random: java.util.Random = defaultBoundaryRandom): String = {
    val array = new Array[Byte](math.min(length, MaxBoundaryLength / 4 * 3))
    random.nextBytes(array)
    Base64.custom().encodeToString(array, false)
  }

  /**
   * Creates a new random number of default length and base64 encodes it (using a custom "safe" alphabet).
   */
  def randomBoundaryWithDefaults(): String = randomBoundary()

  /**
   * Creates a new random number of the given length and base64 encodes it (using a custom "safe" alphabet).
   */
  def randomBoundaryWithDefaultRandom(length: Int): String = randomBoundary(length)
}
