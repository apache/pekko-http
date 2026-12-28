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

import java.util.zip.{ Deflater, Inflater, ZipException }

import scala.annotation.tailrec

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.impl.util.ByteStringOutputStream
import pekko.stream.Attributes
import pekko.stream.impl.io.ByteStringParser
import pekko.stream.impl.io.ByteStringParser.{ ParseResult, ParseStep }
import pekko.util.{ ByteString, ByteStringBuilder }

/** Internal API */
@InternalApi
private[coding] class DeflateCompressor private[coding] (compressionLevel: Int) extends Compressor {
  require(compressionLevel >= 0 && compressionLevel <= 9, "Compression level needs to be between 0 and 9")
  import DeflateCompressor._

  def this() = this(DeflateCompressor.DefaultCompressionLevel)

  protected lazy val deflater = new Deflater(compressionLevel, false)
  private var deflaterEnded = false

  override final def compressAndFlush(input: ByteString): ByteString = {
    val buffer = newTempBuffer(input.size)

    compressWithBuffer(input, buffer) ++ flushWithBuffer(buffer)
  }
  override final def compressAndFinish(input: ByteString): ByteString = {
    val buffer = newTempBuffer(input.size)

    compressWithBuffer(input, buffer) ++ finishWithBuffer(buffer)
  }
  override final def compress(input: ByteString): ByteString = compressWithBuffer(input, newTempBuffer())
  override final def flush(): ByteString = flushWithBuffer(newTempBuffer())
  override final def finish(): ByteString = finishWithBuffer(newTempBuffer())

  protected def compressWithBuffer(input: ByteString, buffer: Array[Byte]): ByteString = {
    require(deflater.needsInput())
    deflater.setInput(input.toArrayUnsafe())
    drainDeflater(deflater, buffer)
  }
  protected def flushWithBuffer(buffer: Array[Byte]): ByteString = flushDeflater(deflater, buffer)
  protected def finishWithBuffer(buffer: Array[Byte]): ByteString = {
    deflater.finish()
    val res = drainDeflater(deflater, buffer)
    endDeflater()
    res
  }

  private[coding] def endDeflater(): Unit =
    if (!deflaterEnded) {
      deflaterEnded = true
      deflater.end()
    }

  private[coding] override def cleanup(): Unit = endDeflater()

  private def newTempBuffer(size: Int = 65536): Array[Byte] = {
    // The default size is somewhat arbitrary, we'd like to guess a better value but Deflater/zlib
    // is buffering in an unpredictable manner.
    // `compress` will only return any data if the buffered compressed data has some size in
    // the region of 10000-50000 bytes.
    // `flush` and `finish` will return any size depending on the previous input.
    // This value will hopefully provide a good compromise between memory churn and
    // excessive fragmentation of ByteStrings.
    // We also make sure that buffer size stays within a reasonable range, to avoid
    // draining deflator with too small buffer.
    new Array[Byte](math.max(size, MinBufferSize))
  }
}

/** Internal API */
@InternalApi
private[coding] object DeflateCompressor {
  val MinBufferSize = 1024
  val DefaultCompressionLevel = 6

  @tailrec
  private def flushDeflater(
      deflater: Deflater, buffer: Array[Byte], flushed: ByteString = ByteString.empty): ByteString = {
    val written = deflater.deflate(buffer, 0, buffer.length, Deflater.SYNC_FLUSH)
    val result = flushed ++ ByteString.fromArray(buffer, 0, written)
    // the flush is complete only when the deflater leaves room in the buffer
    if (written == buffer.length) flushDeflater(deflater, buffer, result)
    else result
  }

  @tailrec
  def drainDeflater(
      deflater: Deflater, buffer: Array[Byte], result: ByteStringBuilder = new ByteStringBuilder()): ByteString = {
    val len = deflater.deflate(buffer)
    if (len > 0) {
      result ++= ByteString.fromArray(buffer, 0, len)
      drainDeflater(deflater, buffer, result)
    } else {
      require(deflater.needsInput())
      result.result()
    }
  }
}

/** Internal API */
@InternalApi
private[coding] class DeflateDecompressor(
    maxBytesPerChunk: Int = Decoder.MaxBytesPerChunkDefault) extends DeflateDecompressorBase(maxBytesPerChunk) {

  protected[coding] def createInflater(noWrap: Boolean): Inflater = new Inflater(noWrap)

  override def createLogic(attr: Attributes) = new ParsingLogic {
    private var currentInflater: Inflater = null

    private def cleanupInflater(): Unit = {
      val inflater = currentInflater
      currentInflater = null
      if (inflater != null) inflater.end()
    }

    override def postStop(): Unit = cleanupInflater()

    /** Step that probes if the deflate stream contains a zlib wrapper */
    case object ProbeWrapping extends ParseStep[ByteString] {
      override def onTruncation(): Unit = completeStage()

      override def parse(reader: ByteStringParser.ByteReader): ParseResult[ByteString] = {
        cleanupInflater()
        val wrapped = isZlibWrapped(reader.remainingData)
        val inflater = createInflater(!wrapped)
        currentInflater = inflater
        val inflate = new Inflate(inflater, noPostProcessing = true, ProbeWrapping) {
          // Raw DEFLATE is a legacy fallback; the nowrap inflater can require an extra byte at EOF.
          override protected def requiresCompleteMemberAtEof: Boolean = wrapped

          override def onTruncation(): Unit =
            if (wrapped) failStage(new ZipException("Truncated DEFLATE stream"))
            else super.onTruncation()
        }
        // No data is consumed and nothing is emitted here, so `inflate` always parses the same buffer next and
        // decides whether the upstream may finish.
        ParseResult(None, inflate)
      }
    }

    /**
     * We examine the head byte of the incoming data stream, looking for the standard 0x8 in the first 4 bits of the header
     * that marks a byte stream as using a wrapped deflate stream. If we don't find that header, we fall back to the no-wrap
     * inflater.
     *
     * Wrapped deflate streams usually start with the first byte being 0x78 == b01111000. The lower three bits == 000 would mean an
     * uncompressed stream for an unwrapped deflate stream. However, in that case the remaining bits are undefined and
     * would likely be set to zero as well. Therefore, checking the lower 4 bits to be b1000 seems to be sufficient to
     * decide that a stream is wrapped.
     *
     * More details on the structure of wrap and no-wrap headers of Deflate can be found at:
     * https://www.ietf.org/rfc/rfc1950.txt (wrap) and
     * https://www.ietf.org/rfc/rfc1951.txt (no-wrap)
     */
    private def isZlibWrapped(bytes: ByteString): Boolean = (bytes.head & 0x0F) == 0x08

    startWith(ProbeWrapping)
  }
}

/** Internal API */
@InternalApi
private[coding] abstract class DeflateDecompressorBase(maxBytesPerChunk: Int = Decoder.MaxBytesPerChunkDefault)
    extends ByteStringParser[ByteString] {

  class Inflate(inflater: Inflater, noPostProcessing: Boolean, afterInflate: ParseStep[ByteString])
      extends ParseStep[ByteString] {
    protected def afterBytesRead(buffer: Array[Byte], offset: Int, length: Int): Unit = {}
    protected def requiresCompleteMemberAtEof: Boolean = false

    // Output kept across calls, so that inflating a small input doesn't allocate a whole `maxBytesPerChunk` array
    // each time. `takeByteString` copies a result that fills at most half of the array and keeps the array for the
    // next call; a fuller result is handed over without copying.
    private val output = new ByteStringOutputStream(maxBytesPerChunk)

    override def canWorkWithPartialData = true
    override def parse(reader: ByteStringParser.ByteReader): ParseResult[ByteString] = {
      inflater.setInput(reader.remainingData.asByteBuffer)

      val position = output.reserve(maxBytesPerChunk)
      val read = inflater.inflate(output.array, position, maxBytesPerChunk)
      output.unreserve(maxBytesPerChunk - read)

      reader.skip(reader.remainingSize - inflater.getRemaining)

      if (read > 0) {
        afterBytesRead(output.array, position, read)
        val finished = inflater.finished()
        val next = if (finished) afterInflate else this
        ParseResult(
          Some(output.takeByteString()),
          next,
          acceptUpstreamFinish = noPostProcessing && (finished || !requiresCompleteMemberAtEof))
      } else {
        if (inflater.finished()) ParseResult(None, afterInflate, noPostProcessing)
        else throw ByteStringParser.NeedMoreData
      }
    }
  }
}
