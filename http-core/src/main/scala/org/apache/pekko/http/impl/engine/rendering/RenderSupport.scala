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

import org.parboiled2.CharUtils

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.impl.util._
import pekko.http.scaladsl.model.ContentTypes._
import pekko.http.scaladsl.model._
import pekko.stream._
import pekko.stream.impl.fusing.GraphStages.SimpleLinearGraphStage
import pekko.stream.scaladsl._
import pekko.stream.scaladsl.{ Flow, Sink, Source }
import pekko.stream.stage.GraphStage
import pekko.stream.stage._
import pekko.stream.{ Attributes, SourceShape }
import pekko.util.ByteString

/**
 * INTERNAL API
 */
@InternalApi
private[http] object RenderSupport {
  val DefaultStatusLineBytes = "HTTP/1.1 200 OK\r\n".asciiBytes
  val StatusLineStartBytes = "HTTP/1.1 ".asciiBytes
  val ChunkedBytes = "chunked".asciiBytes
  val KeepAliveBytes = "Keep-Alive".asciiBytes
  val CloseBytes = "close".asciiBytes
  val CrLf = "\r\n".asciiBytes
  val ContentLengthBytes = "Content-Length: ".asciiBytes

  private def preRenderContentType(ct: ContentType): Array[Byte] =
    (new ByteArrayRendering(64) ~~ headers.`Content-Type` ~~ ct ~~ CrLf).get

  private val ApplicationJsonContentType = preRenderContentType(`application/json`)
  private val TextPlainContentType = preRenderContentType(`text/plain(UTF-8)`)
  private val TextXmlContentType = preRenderContentType(`text/xml(UTF-8)`)
  private val TextHtmlContentType = preRenderContentType(`text/html(UTF-8)`)
  private val TextCsvContentType = preRenderContentType(`text/csv(UTF-8)`)

  val defaultLastChunkBytes: ByteString = renderChunk(HttpEntity.LastChunk)

  def CancelSecond[T, Mat](first: Source[T, Mat], second: Source[T, Any]): Source[T, Mat] =
    Source.fromGraph(GraphDSL.createGraph(first) { implicit b => frst =>
      import GraphDSL.Implicits._
      second ~> Sink.cancelled
      SourceShape(frst.out)
    })

  def renderEntityContentType(r: Rendering, entity: HttpEntity): r.type = {
    val ct = entity.contentType

    if (ct eq NoContentType) r
    else if (ct eq `application/json`) r ~~ ApplicationJsonContentType
    else if (ct eq `text/plain(UTF-8)`) r ~~ TextPlainContentType
    else if (ct eq `text/xml(UTF-8)`) r ~~ TextXmlContentType
    else if (ct eq `text/html(UTF-8)`) r ~~ TextHtmlContentType
    else if (ct eq `text/csv(UTF-8)`) r ~~ TextCsvContentType
    else
      // rendered as a header, so that it gets the same character check as the other headers
      r ~~ headers.`Content-Type`(ct)
  }

  object ChunkTransformer {
    val flow = Flow.fromGraph(new ChunkTransformer).named("renderChunks")
  }

  class ChunkTransformer extends GraphStage[FlowShape[HttpEntity.ChunkStreamPart, ByteString]] {
    val in: Inlet[HttpEntity.ChunkStreamPart] = Inlet("ChunkTransformer.in")
    val out: Outlet[ByteString] = Outlet("ChunkTransformer.out")
    val shape: FlowShape[HttpEntity.ChunkStreamPart, ByteString] = FlowShape.of(in, out)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler {
        override def onPush(): Unit = {
          val chunk = grab(in)
          val bytes = renderChunk(chunk)
          push(out, bytes)
          if (chunk.isLastChunk) completeStage()
        }

        override def onPull(): Unit = pull(in)

        override def onUpstreamFinish(): Unit = {
          emit(out, defaultLastChunkBytes)
          completeStage()
        }
        setHandlers(in, out, this)
      }
  }

  object CheckContentLengthTransformer {
    def flow(contentLength: Long) = Flow[ByteString].via(new CheckContentLengthTransformer(contentLength))
  }

  final class CheckContentLengthTransformer(length: Long) extends SimpleLinearGraphStage[ByteString] {
    override def initialAttributes: Attributes = Attributes.name("CheckContentLength")

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler {
        override def toString = s"CheckContentLength(sent=$sent)"

        private var sent = 0L

        override def onPush(): Unit = {
          val elem = grab(in)
          sent += elem.length
          if (sent <= length) {
            push(out, elem)
          } else {
            failStage(InvalidContentLengthException(
              s"HTTP message had declared Content-Length $length but entity data stream amounts to more bytes"))
          }
        }

        override def onUpstreamFinish(): Unit = {
          if (sent < length) {
            failStage(InvalidContentLengthException(
              s"HTTP message had declared Content-Length $length but entity data stream amounts to ${length - sent} bytes less"))
          } else {
            completeStage()
          }
        }

        override def onPull(): Unit = pull(in)

        setHandlers(in, out, this)
      }

    override def toString = "CheckContentLength"
  }

  private def renderChunk(chunk: HttpEntity.ChunkStreamPart): ByteString = {
    import chunk._
    val renderedSize = // buffer space required for rendering (without trailer)
      CharUtils.numberOfHexDigits(data.length) +
      (if (extension.isEmpty) 0 else extension.length + 1) +
      data.length +
      2 + 2
    val r = new ByteStringRendering(renderedSize)
    r ~~% data.length
    // drop an extension carrying CR, LF or NUL: it is rendered raw into the chunk-size line, so a CR/LF would break the
    // chunk framing / split the response, and a NUL is not a legal character there and can truncate the line in a
    // consumer that treats it as a C string. The extension is optional metadata, so omitting an illegal one is safe
    if (extension.nonEmpty && !extension.exists(ch => Rendering.isIllegalHeaderChar(ch))) r ~~ ';' ~~ extension
    r ~~ CrLf
    chunk match {
      case HttpEntity.Chunk(data, _)        => r ~~ data
      case HttpEntity.LastChunk(_, Nil)     => // nothing to do
      case HttpEntity.LastChunk(_, trailer) =>
        // render each trailer header through the `~~(HttpHeader)` overload, which scans the rendered bytes for CR/LF
        // and drops the header if it finds them; the generic sequence renderer would call `header.render` directly
        // and let an attacker-controlled trailer value (e.g. a RawHeader) inject CRLF and split the response
        trailer.foreach(r ~~ _)
    }
    r ~~ CrLf
    r.get
  }

  def suppressionWarning(log: LoggingAdapter, h: HttpHeader,
      msg: String = "the pekko-http-core layer sets this header automatically!"): Unit =
    log.warning("Explicitly set HTTP header '{}' is ignored, {}", h, msg)
}
