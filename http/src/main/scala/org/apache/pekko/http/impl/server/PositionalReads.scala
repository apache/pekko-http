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

package org.apache.pekko.http.impl.server

import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.{ Path, StandardOpenOption }
import java.util.Objects.requireNonNull

import scala.concurrent.ExecutionContext.parasitic
import scala.concurrent.Future
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.http.impl.engine.rendering.BodyPartRenderer
import pekko.http.scaladsl.model._
import pekko.stream.{ ActorAttributes, Attributes, Outlet, SourceShape, StreamDetachedException }
import pekko.stream.scaladsl.Source
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }
import pekko.util.ByteString

/**
 * INTERNAL API
 *
 * Response bodies that read byte ranges by position. All ranges of one body come from one [[PositionalReads.Reader]].
 */
@InternalApi
private[http] object PositionalReads {

  trait Reader {

    /** Supplies the `length` bytes at `offset`. The source is cancelled after the last of these bytes. */
    def read(offset: Long, length: Long): Source[ByteString, Any]

    def close(): Unit
  }

  /** Reads through one file handle. All calls can block. */
  final class FileReader(path: Path) extends Reader {
    private val channel = FileChannel.open(path, StandardOpenOption.READ)

    override def read(offset: Long, length: Long): Source[ByteString, NotUsed] =
      Source.unfold(offset) { position =>
        val buffer = ByteBuffer.allocate(math.min(8192L, offset + length - position).toInt)
        val count = channel.read(buffer, position)
        if (count > 0) Some((position + count, ByteString.fromArrayUnsafe(buffer.array, 0, count)))
        else None // end of file, reported by the reading stage
      }

    override def close(): Unit = channel.close()
  }

  /** The marshaller still negotiates the media type and selects the boundary. */
  def multipart(
      contentType: ContentType,
      ranges: Seq[ContentRange.Default],
      open: () => Future[Reader]): Multipart.ByteRanges =
    Multipart.ByteRanges.fromEntity { (boundary, log) =>
      val partEntity = HttpEntity.empty(contentType)
      val parts = ranges.zipWithIndex.flatMap { case (range, index) =>
        val part = Multipart.ByteRanges.BodyPart(range, partEntity)
        Seq(
          Literal(BodyPartRenderer.partHead(boundary, first = index == 0, part, log)),
          Read(range.first, range.last - range.first + 1L))
      }
      HttpEntity.Chunked.fromData(
        MediaTypes.`multipart/byteranges`.withBoundary(boundary),
        Source.fromGraph(new BodyStage(parts :+ Literal(BodyPartRenderer.closingBoundary(boundary)), open)))
    }

  private sealed trait Segment
  private final case class Literal(data: ByteString) extends Segment
  private final case class Read(offset: Long, length: Long) extends Segment

  /**
   * Emits the segments in order. The reader is opened when the body stream starts and closed when it stops. All its
   * methods are called on the dispatcher for blocking I/O.
   */
  private final class BodyStage(segments: Seq[Segment], open: () => Future[Reader])
      extends GraphStage[SourceShape[ByteString]] {
    private val out = Outlet[ByteString]("PositionalReads.out")
    override val shape: SourceShape[ByteString] = SourceShape(out)
    override def initialAttributes: Attributes = Attributes(ActorAttributes.IODispatcher)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with OutHandler {
        private val pending = segments.iterator
        private var reader: Reader = null
        // The source of the current `Read` segment and the number of bytes it still has to supply.
        private var bytes: SubSinkInlet[ByteString] = null
        private var remaining = 0L

        private val opened = getAsyncCallback[Try[Reader]] {
          case Success(value) =>
            reader = requireNonNull(value, "reader must not be null")
            nextSegment()
          case Failure(ex) => failStage(ex)
        }

        private val bytesHandler = new InHandler {
          override def onPush(): Unit = {
            val data = bytes.grab()
            if (data.size > remaining)
              failStage(new IllegalStateException(
                s"The reader supplied more than the requested bytes: $remaining expected, ${data.size} received"))
            else if (data.isEmpty) bytes.pull()
            else {
              remaining -= data.size
              if (remaining == 0L) {
                bytes.cancel()
                bytes = null
              }
              pushBytes(data)
            }
          }

          override def onUpstreamFinish(): Unit =
            failStage(new EOFException(s"The reader supplied $remaining bytes less than requested"))
        }

        override def onPull(): Unit =
          if (reader eq null) openReader()
          else if (bytes ne null) bytes.pull()
          else nextSegment()

        private def openReader(): Unit = {
          val ioDispatcher = materializer.system.dispatchers.lookup(ActorAttributes.IODispatcher.dispatcher)
          open().onComplete { result =>
            opened.invokeWithFeedback(result).onComplete {
              case Failure(_: StreamDetachedException) => result.foreach(_.close()) // the stage stopped before
              case _                                   =>
            }(ioDispatcher)
          }(parasitic)
        }

        private def nextSegment(): Unit =
          pending.next() match {
            case Literal(data)        => pushBytes(data)
            case Read(offset, length) =>
              remaining = length
              bytes = new SubSinkInlet[ByteString]("PositionalReads.in")
              bytes.setHandler(bytesHandler)
              reader.read(offset, length).runWith(bytes.sink)(subFusingMaterializer)
              bytes.pull()
          }

        private def pushBytes(data: ByteString): Unit = {
          push(out, data)
          if ((bytes eq null) && !pending.hasNext) completeStage()
        }

        override def postStop(): Unit = if (reader ne null) reader.close()

        setHandler(out, this)
      }
  }
}
