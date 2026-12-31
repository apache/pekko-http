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

package org.apache.pekko.http.impl.engine.parsing

import java.lang.{ StringBuilder => JStringBuilder }
import javax.net.ssl.SSLSession

import scala.annotation.tailrec
import scala.collection.mutable.ListBuffer

import org.parboiled2.CharUtils

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.IllegalRequestContext
import ParserOutput._
import pekko.http.impl.model.parser.CharacterClasses
import pekko.http.impl.util.HttpConstants._
import pekko.http.scaladsl.model.HttpProtocols._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.model.{ ParsingException => _, _ }
import pekko.http.scaladsl.settings.ParserSettings
import pekko.http.scaladsl.settings.ParserSettings.ConflictingContentTypeHeaderProcessingMode
import pekko.stream.TLSProtocol._
import pekko.util.ByteString

/**
 * INTERNAL API
 *
 * Common logic for http request and response message parsing
 */
@InternalApi
private[http] trait HttpMessageParser[Output >: MessageOutput <: ParserOutput] {

  import HttpMessageParser._

  // Either:
  //   - null: currently no output
  //   - Output: one output element
  //   - ListBuffer: several output elements
  private var result: AnyRef = null
  private var state: ByteString => StateResult = startNewMessage(_, 0)
  private var protocol: HttpProtocol = `HTTP/1.1`
  protected var completionHandling: CompletionHandling = CompletionOk
  protected var terminated = false

  private var lastSession: SSLSession = null // used to prevent having to recreate header on each message
  private var tlsSessionInfoHeader: `Tls-Session-Info` = null
  // Set only for repeated typed HTTP/1.1 field lines, so the common path needs no header-list scan.
  // Keep the HTTP/1.0 header view unchanged here because upgrade handling also consumes these headers.
  // Connection management already uses the combined options independently of this field.
  private var mergedConnectionHeader: Connection = null

  protected def settings: ParserSettings
  protected def headerParser: HttpHeaderParser
  protected def isResponseParser: Boolean

  /** invoked if the specified protocol is unknown */
  protected def onBadProtocol(input: ByteString): Nothing

  /**
   * What is known about the message that is currently being parsed, at the point where parsing failed.
   * Only the request parser has anything to report here.
   */
  protected def illegalRequestContext: IllegalRequestContext = IllegalRequestContext.empty

  /** The protocol of the message that is currently being parsed */
  protected final def currentProtocol: HttpProtocol = protocol

  /**
   * Completion handling for a message start that was truncated by the connection closing, reporting
   * what the parser had already read of that message.
   */
  protected final val completionIsMessageStartError: CompletionHandling =
    () =>
      Some(MessageStartError(StatusCodes.BadRequest, ErrorInfo("Illegal HTTP message start"),
        illegalRequestContext))

  // An HTTP/1.0 request can ask for closure explicitly or simply default to it.
  protected def onExplicitHttp10Close(): Unit = ()

  protected def parseMessage(input: ByteString, offset: Int): HttpMessageParser.StateResult
  protected def parseEntity(headers: List[HttpHeader], protocol: HttpProtocol, input: ByteString, bodyStart: Int,
      clh: Option[`Content-Length`], cth: Option[`Content-Type`], isChunked: Boolean,
      expect100continue: Boolean, hostHeaderPresent: Boolean, closeAfterResponseCompletion: Boolean,
      sslSession: SSLSession): HttpMessageParser.StateResult

  protected final def initialHeaderBuffer: ListBuffer[HttpHeader] =
    if (settings.includeTlsSessionInfoHeader && tlsSessionInfoHeader != null) new ListBuffer() += tlsSessionInfoHeader
    else new ListBuffer()

  final def parseSessionBytes(input: SessionBytes): Output = {
    if (input.session ne lastSession) {
      lastSession = input.session
      tlsSessionInfoHeader = `Tls-Session-Info`(input.session)
    }
    parseBytes(input.bytes)
  }
  final def parseBytes(input: ByteString): Output = {
    @tailrec def run(next: ByteString => StateResult): StateResult =
      (try next(input)
      catch {
        case e: ParsingException    => failMessageStart(e.status, e.info)
        case NotEnoughDataException =>
          // we are missing a try/catch{continue} wrapper somewhere
          throw new IllegalStateException("unexpected NotEnoughDataException", NotEnoughDataException)
        case IllegalHeaderException(error) =>
          failMessageStart(StatusCodes.BadRequest, error)
      }) match {
        case Trampoline(x) => run(x)
        case x             => x
      }

    if (result ne null) throw new IllegalStateException("Unexpected `onPush`")
    run(state)
    doPull()
  }

  protected final def doPull(): Output =
    result match {
      case null                                  => if (terminated) StreamEnd else NeedMoreData
      case buffer: ListBuffer[Output] @unchecked =>
        val head = buffer.head
        buffer.remove(0) // faster than `ListBuffer::drop`
        if (buffer.isEmpty) result = null
        head
      case ele: Output @unchecked =>
        result = null
        ele
    }

  protected final def shouldComplete(): Boolean = {
    completionHandling() match {
      case Some(x) => emit(x)
      case None    => // nothing to do
    }
    terminated = true
    result eq null
  }

  protected final def startNewMessage(input: ByteString, offset: Int): StateResult = {
    if (offset < input.length) setCompletionHandling(completionIsMessageStartError)
    try parseMessage(input, offset)
    catch { case NotEnoughDataException => continueStartLine(input, offset) }
  }

  /** Waits for more of a start-line that is incomplete, and parses it again from `offset` then. */
  protected def continueStartLine(input: ByteString, offset: Int): StateResult =
    continue(input, offset)(startNewMessage)

  /**
   * Goes on to the message that follows the one just read from `input`.
   *
   * Handing the step back to the loop in `parseBytes`, rather than calling `startNewMessage` from here, keeps the
   * stack depth independent of the number of messages in `input`. Called directly, every message adds the frames of
   * its own parse to those of the ones before it, and a peer that fills one buffer with enough small messages -
   * pipelined requests, or interim responses - overflows the stack.
   */
  protected final def startNextMessage(input: ByteString, offset: Int): StateResult =
    Trampoline(_ => startNewMessage(input, offset))

  protected final def parseProtocol(input: ByteString, cursor: Int): Int = {
    def c(ix: Int) = byteChar(input, cursor + ix)
    if (c(0) == 'H' && c(1) == 'T' && c(2) == 'T' && c(3) == 'P' && c(4) == '/' && c(5) == '1' && c(6) == '.') {
      protocol = c(7) match {
        case '0' => `HTTP/1.0`
        case '1' => `HTTP/1.1`
        case _   => onBadProtocol(input.drop(cursor))
      }
      cursor + 8
    } else onBadProtocol(input.drop(cursor))
  }

  protected final def parseHeaderLines(input: ByteString, lineStart: Int,
      headers: ListBuffer[HttpHeader] = initialHeaderBuffer,
      headerCount: Int = 0, ch: Option[Connection] = None,
      clh: Option[`Content-Length`] = None, cth: Option[`Content-Type`] = None,
      isChunked: Boolean = false, e100c: Boolean = false,
      hh: Boolean = false): StateResult =
    parseHeaderLinesWithBudget(input, lineStart, headers, headerCount, ch, clh, cth, isChunked, e100c, hh,
      settings.maxHttp1FieldSectionSize)

  @tailrec private def parseHeaderLinesWithBudget(input: ByteString, lineStart: Int, headers: ListBuffer[HttpHeader],
      headerCount: Int, ch: Option[Connection], clh: Option[`Content-Length`], cth: Option[`Content-Type`],
      isChunked: Boolean, e100c: Boolean, hh: Boolean, remainingFieldSectionBytes: Long): StateResult =
    if (headerCount < settings.maxHeaderCount) {
      var lineEnd = 0
      val resultHeader =
        try {
          lineEnd = headerParser.parseHeaderLine(input, lineStart)()
          headerParser.resultHeader
        } catch {
          case NotEnoughDataException => null
        }
      val afterField =
        if (remainingFieldSectionBytes == Long.MaxValue || (resultHeader eq null) || (resultHeader eq EmptyHeader))
          remainingFieldSectionBytes
        else remainingBytesAfterField(remainingFieldSectionBytes, lineStart, lineEnd)
      resultHeader match {
        case null =>
          continueHeaderLine(input, lineStart)(parseHeaderLinesAux(headers, headerCount, ch, clh, cth, isChunked,
            e100c, hh, remainingFieldSectionBytes))

        case _ if settings.strictLineParsing && lineHasBareLf(input, lineStart, lineEnd) =>
          failMessageStart("Illegal line end in header section, CRLF is required")

        case EmptyHeader =>
          val explicitHttp10Close = protocol == `HTTP/1.0` && !isResponseParser && ch.exists(_.hasClose)
          if (explicitHttp10Close) onExplicitHttp10Close()
          val close = explicitHttp10Close || HttpMessage.connectionCloseExpected(protocol, ch)
          if (mergedConnectionHeader ne null) {
            // Reuse the combined value and keep the first field line's position (RFC 9110 §5.3).
            val index = headers.indexWhere(_.isInstanceOf[Connection])
            headers(index) = mergedConnectionHeader
            mergedConnectionHeader = null
          }
          setCompletionHandling(CompletionIsEntityStreamError)
          parseEntity(headers.toList, protocol, input, lineEnd, clh, cth, isChunked, e100c, hh, close, lastSession)

        case _ if afterField < 0L =>
          failMessageStart(StatusCodes.RequestHeaderFieldsTooLarge, fieldSectionSizeError)

        case h: `Content-Length` => clh match {
            case None =>
              parseHeaderLinesWithBudget(input, lineEnd, headers, headerCount + 1, ch, Some(h), cth, isChunked, e100c,
                hh, afterField)
            // a repeated identical header is dropped, but it still counts towards maxHeaderCount, like every other
            // header line of the message
            case Some(`h`) =>
              parseHeaderLinesWithBudget(input, lineEnd, headers, headerCount + 1, ch, clh, cth, isChunked, e100c,
                hh, afterField)
            case _ => failMessageStart("HTTP message must not contain more than one Content-Length header")
          }
        case h: `Content-Type` => cth match {
            case None =>
              parseHeaderLinesWithBudget(input, lineEnd, headers, headerCount + 1, ch, clh, Some(h), isChunked, e100c,
                hh, afterField)
            case Some(`h`) => // dropped, but counted, see above
              parseHeaderLinesWithBudget(input, lineEnd, headers, headerCount + 1, ch, clh, cth, isChunked, e100c,
                hh, afterField)
            case Some(`Content-Type`(ContentTypes.`NoContentType`)) => // never encountered except when parsing conflicting headers (see below)
              parseHeaderLinesWithBudget(input, lineEnd, headers += h, headerCount + 1, ch, clh, cth, isChunked, e100c,
                hh, afterField)
            case Some(x) =>
              import ConflictingContentTypeHeaderProcessingMode._
              settings.conflictingContentTypeHeaderProcessingMode match {
                case Error => failMessageStart("HTTP message must not contain more than one Content-Type header")
                case First =>
                  parseHeaderLinesWithBudget(input, lineEnd, headers += h, headerCount + 1, ch, clh, cth, isChunked,
                    e100c, hh, afterField)
                case Last => parseHeaderLinesWithBudget(input, lineEnd, headers += x, headerCount + 1, ch, clh, Some(h),
                    isChunked, e100c, hh, afterField)
                case NoContentType =>
                  parseHeaderLinesWithBudget(input, lineEnd, headers += x += h, headerCount + 1, ch, clh,
                    Some(`Content-Type`(ContentTypes.`NoContentType`)), isChunked, e100c, hh, afterField)
              }
          }
        // RFC 9112, section 6.1: an HTTP/1.0 message with Transfer-Encoding must be treated as having faulty framing,
        // even if it also has a Content-Length. HTTP/1.0 has no transfer codings, so an HTTP/1.0 recipient on the
        // path would frame the message by Content-Length or by connection close rather than by chunked encoding.
        case _: `Transfer-Encoding` if protocol == `HTTP/1.0` =>
          failMessageStart("An HTTP/1.0 message must not contain a Transfer-Encoding header")
        case h: `Transfer-Encoding` =>
          if (!isChunked) {
            h.encodings match {
              case Seq(TransferEncodings.chunked) =>
                // A single chunked is the only one we support
                parseHeaderLinesWithBudget(input, lineEnd, headers, headerCount + 1, ch, clh, cth, isChunked = true,
                  e100c, hh, afterField)
              case Seq(unknown) =>
                failMessageStart(s"Unsupported Transfer-Encoding '${unknown.name}'")
              case _ =>
                failMessageStart("Multiple Transfer-Encoding entries not supported")

            }
          } else {
            // only allow one 'chunked'
            failMessageStart("Multiple Transfer-Encoding entries not supported")
          }

        // `transfer-encoding` is always modelled (it is in `alwaysParsedHeaders`), so it only reaches us as a
        // RawHeader when its value failed to parse and was degraded to one. Framing must not silently fall back to
        // Content-Length then: an upstream that does understand the value would frame the message differently, which
        // is a request smuggling discrepancy.
        case h: RawHeader if h.lowercaseName == "transfer-encoding" =>
          failMessageStart("Illegal `Transfer-Encoding` header value")
        case h: Connection => ch match {
            case None =>
              parseHeaderLinesWithBudget(input, lineEnd, headers += h, headerCount + 1, Some(h), clh, cth, isChunked,
                e100c, hh, afterField)
            // count each merged Connection header towards the limit: the tokens are accumulated into `x` (an O(n) copy
            // per header), so without incrementing headerCount the `headerCount < maxHeaderCount` guard never trips and
            // a flood of Connection headers drives unbounded quadratic work from a single message
            case Some(x) =>
              val merged = x.append(h.tokens)
              if (protocol == `HTTP/1.1`) mergedConnectionHeader = merged
              parseHeaderLinesWithBudget(input, lineEnd, headers, headerCount + 1, Some(merged), clh, cth, isChunked,
                e100c, hh, afterField)
          }
        case h: Host =>
          if (!hh || isResponseParser)
            parseHeaderLinesWithBudget(input, lineEnd, headers += h, headerCount + 1, ch, clh, cth, isChunked, e100c,
              hh = true, afterField)
          else failMessageStart("HTTP message must not contain more than one Host header")

        // `host` is always modelled as well, so a RawHeader is a `Host` whose value failed to parse. It must not pass
        // as an ordinary header next to a valid `Host`: RFC 9112, section 3.2 requires a 400 for an invalid value as
        // well as for a second `Host`, and another hop might pick the other one of the two.
        case h: RawHeader if !isResponseParser && h.lowercaseName == "host" =>
          failMessageStart("Illegal `Host` header value")

        case h: Expect =>
          parseHeaderLinesWithBudget(input, lineEnd, headers += h, headerCount + 1, ch, clh, cth, isChunked,
            e100c = true, hh, afterField)

        case h => parseHeaderLinesWithBudget(input, lineEnd, headers += h, headerCount + 1, ch, clh, cth, isChunked,
            e100c, hh, afterField)
      }
    } else
      failMessageStart(s"HTTP message contains more than the configured limit of ${settings.maxHeaderCount} headers")

  /**
   * Whether the header line `from` until `until` - one line as the header line parser delimited it, including the lines
   * folded into it - has an LF that no CR precedes. The header line parser takes a bare LF as a line end, and as the
   * line break of a folded value. A peer that only knows CRLF reads on past such an LF, and so places the end of the
   * line, of the header section or of the message somewhere else than this parser does.
   */
  protected final def lineHasBareLf(input: ByteString, from: Int, until: Int): Boolean = {
    var bareLf = false
    var lf = input.indexOf(LF_BYTE, from)
    while (!bareLf && lf >= 0 && lf < until) {
      bareLf = lf == from || byteAt(input, lf - 1) != CR_BYTE
      lf = if (!bareLf && lf + 1 < until) input.indexOf(LF_BYTE, lf + 1) else -1
    }
    bareLf
  }

  // work-around for compiler complaining about non-tail-recursion if we inline this method
  private def parseHeaderLinesAux(headers: ListBuffer[HttpHeader], headerCount: Int, ch: Option[Connection],
      clh: Option[`Content-Length`], cth: Option[`Content-Type`], isChunked: Boolean,
      e100c: Boolean, hh: Boolean, remainingFieldSectionBytes: Long)(input: ByteString, lineStart: Int): StateResult =
    parseHeaderLinesWithBudget(input, lineStart, headers, headerCount, ch, clh, cth, isChunked, e100c, hh,
      remainingFieldSectionBytes)

  private def fieldSectionSizeError: String =
    s"HTTP field section exceeds the configured limit of ${settings.maxHttp1FieldSectionSize} bytes"

  protected final def parseFixedLengthBody(
      remainingBodyBytes: Long,
      isLastMessage: Boolean)(input: ByteString, bodyStart: Int): StateResult = {
    val remainingInputBytes = input.length - bodyStart
    if (remainingInputBytes > 0) {
      if (remainingInputBytes < remainingBodyBytes) {
        emit(EntityPart(input.drop(bodyStart).compact))
        continue(parseFixedLengthBody(remainingBodyBytes - remainingInputBytes, isLastMessage))
      } else {
        val offset = bodyStart + remainingBodyBytes.toInt
        emit(EntityPart(input.slice(bodyStart, offset).compact))
        emit(MessageEnd)
        setCompletionHandling(CompletionOk)
        if (isLastMessage) endOfLastMessage()
        else startNextMessage(input, offset)
      }
    } else continue(input, bodyStart)(parseFixedLengthBody(remainingBodyBytes, isLastMessage))
  }

  /**
   * Parses a chunk, and the chunks after it.
   *
   * A chunk can arrive in any number of reads, and how often it is split is up to the peer. Each of the steps below
   * therefore goes on where it stopped when `input` runs out, instead of starting again at the chunk size: what has
   * been read of the chunk line is neither kept in the buffer nor looked at again, whether the read ended inside of
   * the line, the chunk data or the trailer section.
   */
  protected final def parseChunk(
      input: ByteString, offset: Int, isLastMessage: Boolean, totalBytesRead: Long, chunkCount: Int = 0)
      : StateResult = {

    // RFC 9112, section 7.1: the trailer section and the empty line that ends the chunked body are part of the chunked
    // coding, so their lines end with CRLF like the chunk-size line and the chunk data do, whatever
    // `strict-line-parsing` is set to. See `lineHasBareLf`.
    @tailrec def parseTrailer(input: ByteString, lineStart: Int, extension: String, headers: List[HttpHeader],
        headerCount: Int, remainingFieldSectionBytes: Long = settings.maxHttp1FieldSectionSize): StateResult = {
      var errorInfo: ErrorInfo = null
      val lineEnd =
        try headerParser.parseHeaderLine(input, lineStart)()
        catch {
          case e: ParsingException    => errorInfo = e.info; 0
          case NotEnoughDataException => -1
        }
      if (errorInfo ne null) failEntityStream(errorInfo)
      else if (lineEnd < 0)
        continueHeaderLine(input, lineStart)(resumeTrailer(extension, headers, headerCount, remainingFieldSectionBytes))
      else if (lineHasBareLf(input, lineStart, lineEnd))
        failEntityStream("Illegal line end in chunk trailer, CRLF is required")
      else headerParser.resultHeader match {
        case EmptyHeader =>
          val lastChunk =
            if (extension.isEmpty && headers.isEmpty) HttpEntity.LastChunk
            else HttpEntity.LastChunk(extension, headers.reverse)
          emit(EntityChunk(lastChunk))
          emit(MessageEnd)
          setCompletionHandling(CompletionOk)
          if (isLastMessage) endOfLastMessage()
          else startNextMessage(input, lineEnd)
        case header if headerCount < settings.maxHeaderCount =>
          val afterField = remainingBytesAfterField(remainingFieldSectionBytes, lineStart, lineEnd)
          if (afterField < 0L) failEntityStream(fieldSectionSizeError)
          else parseTrailer(input, lineEnd, extension, header :: headers, headerCount + 1, afterField)
        case _ => failEntityStream(
            s"Chunk trailer contains more than the configured limit of ${settings.maxHeaderCount} headers")
      }
    }
    // work-around for compiler complaining about non-tail-recursion if we inline this method
    def resumeTrailer(extension: String, headers: List[HttpHeader], headerCount: Int,
        remainingFieldSectionBytes: Long)(input: ByteString, lineStart: Int): StateResult =
      parseTrailer(input, lineStart, extension, headers, headerCount, remainingFieldSectionBytes)

    // `start` is the index of the first byte of the chunk data
    def parseChunkData(input: ByteString, start: Int, chunkSize: Int, extension: String): StateResult = {
      def waitForMore(): StateResult = continue(input, start)(parseChunkData(_, _, chunkSize, extension))

      // A `Long`, because `input` still holds what was parsed before the chunk data: for a chunk size close to
      // `Int.MaxValue` the index is past anything that `input` can hold, until these bytes have been dropped by
      // waiting for more data.
      val end = start.toLong + chunkSize
      // RFC 9112, section 7.1: chunk data is followed by CRLF. A bare LF is not accepted here (the leniency of
      // section 2.2 covers the start-line and fields only): a fronting proxy that skips two bytes after the chunk
      // data, or that only knows CRLF, would otherwise disagree on where the next chunk starts.
      if (end >= input.length) waitForMore()
      else if (input(end.toInt) != CR_BYTE) failEntityStream("Illegal chunk termination")
      else if (end + 1 >= input.length) waitForMore()
      else if (input(end.toInt + 1) != LF_BYTE) failEntityStream("Illegal chunk termination")
      else {
        emit(EntityChunk(HttpEntity.Chunk(input.slice(start, end.toInt).compact, extension)))
        Trampoline(_ =>
          parseChunk(input, end.toInt + 2, isLastMessage, totalBytesRead + chunkSize, chunkCount + 1))
      }
    }

    // `cursor` is the index after the CRLF of the chunk line
    def parseChunkBody(input: ByteString, cursor: Int, chunkSize: Int, extension: String): StateResult =
      if (chunkSize == 0) parseTrailer(input, cursor, extension, Nil, 0)
      else if (chunkCount >= settings.maxChunkCount)
        failEntityStream(
          s"HTTP chunk count exceeds the configured limit of ${settings.maxChunkCount} chunks")
      // The chunk data and the CRLF after it are buffered as a whole, and a buffer is indexed with an `Int`. This
      // rejects a chunk size close to `Int.MaxValue`, which is only accepted when `max-chunk-size` is set that high.
      else if (chunkSize.toLong + 2 > Int.MaxValue)
        failEntityStream(s"HTTP chunk of $chunkSize bytes is too large to be buffered")
      else parseChunkData(input, cursor, chunkSize, extension)

    // `cursor` is the index after the CR that ends the chunk line. Only CRLF does that, a bare CR is rejected.
    def parseChunkLineEnd(input: ByteString, cursor: Int, chunkSize: Int, extension: String): StateResult =
      if (cursor >= input.length) continue(input, cursor)(parseChunkLineEnd(_, _, chunkSize, extension))
      else if (input(cursor) == LF_BYTE) parseChunkBody(input, cursor + 1, chunkSize, extension)
      else {
        // an extension is never empty, it has a name at least
        val place = if (extension.isEmpty) "chunk start" else "chunk extension"
        failEntityStream(s"Illegal character '\\r' in $place")
      }

    // Reads the extensions, from the `;` that ends the chunk size (exclusively) up to the CR that ends the chunk line.
    // They are checked against the grammar (see `ChunkExtState`) rather than skipped up to the next CRLF, so that this
    // parser and a fronting proxy that does read them cannot take a different CRLF - one inside what the other regards
    // as a quoted string, say - as the end of the chunk line.
    //
    // `previous` holds what earlier reads brought of the extensions, `input` the rest from `start` on. The length limit
    // comes first, so that it stops the scan without looking at (or waiting for) more input.
    @tailrec def parseExtensions(input: ByteString, start: Int, cursor: Int, chunkSize: Int, state: Int,
        previous: JStringBuilder): StateResult =
      if (previous.length.toLong + (cursor - start) > settings.maxChunkExtLength)
        failEntityStream(
          s"HTTP chunk extension length exceeds configured limit of ${settings.maxChunkExtLength} characters")
      else if (cursor >= input.length)
        continue(input, cursor)(
          resumeExtensions(chunkSize, state, previous.append(asciiString(input, start, cursor))))
      else {
        val c = byteChar(input, cursor)
        ChunkExtState.next(state, c) match {
          case ChunkExtState.Illegal =>
            failEntityStream(s"Illegal character '${escape(c)}' in chunk extension")
          case ChunkExtState.End =>
            parseChunkLineEnd(input, cursor + 1, chunkSize,
              previous.append(asciiString(input, start, cursor)).toString)
          case nextState => parseExtensions(input, start, cursor + 1, chunkSize, nextState, previous)
        }
      }
    // work-around for compiler complaining about non-tail-recursion if we inline this method
    def resumeExtensions(chunkSize: Int, state: Int, previous: JStringBuilder)(
        input: ByteString, start: Int): StateResult =
      parseExtensions(input, start, start, chunkSize, state, previous)

    // `sawWhitespace` records that the size digits are over and we are in trailing whitespace. Whitespace after the
    // size is tolerated (illegal per the spec but seen in the wild, see issue #1812), but whitespace *between* size
    // digits is not: without this a chunk size such as `5 0` would be read here as 0x50 = 80 bytes while a proxy that
    // stops at the space reads 5, a request-smuggling discrepancy. Once whitespace is seen only more whitespace or a
    // terminator may follow; a further hex digit falls through to the illegal-character case.
    //
    // The size and the whitespace after it are bounded like the chunk extension is: leading zeros and trailing
    // whitespace change neither `size` nor the parser state, so without a length limit a chunk size line that never
    // ends would be read without limit. 16 hex digits already cover more than any size accepted. `length` is the
    // number of characters read so far, in this and in earlier reads.
    val maxSizeLength: Long = 16L + settings.maxChunkExtLength
    @tailrec def parseSize(input: ByteString, cursor: Int, size: Long, length: Long, sawWhitespace: Boolean)
        : StateResult =
      if (length > maxSizeLength)
        failEntityStream(s"HTTP chunk size length exceeds the limit of $maxSizeLength characters")
      else if (size > Int.MaxValue)
        failEntityStream(s"HTTP chunk size exceeds Integer.MAX_VALUE (${Int.MaxValue}) bytes")
      else if (cursor >= input.length) continue(input, cursor)(resumeSize(size, length, sawWhitespace))
      else
        byteChar(input, cursor) match {
          case c if CharacterClasses.HEXDIG(c) && !sawWhitespace =>
            parseSize(input, cursor + 1, size * 16 + CharUtils.hexValue(c), length + 1, sawWhitespace = false)
          case c if size > settings.maxChunkSize =>
            failEntityStream(
              s"HTTP chunk of $size bytes exceeds the configured limit of ${settings.maxChunkSize} bytes")
          case ';' if length > 0 =>
            parseExtensions(input, cursor + 1, cursor + 1, size.toInt, ChunkExtState.NameStart, new JStringBuilder)
          // only CRLF ends the chunk-size line, a bare LF falls through to the illegal-character case
          case '\r' if length > 0                         => parseChunkLineEnd(input, cursor + 1, size.toInt, "")
          case c if CharacterClasses.WSP(c) && length > 0 =>
            parseSize(input, cursor + 1, size, length + 1, sawWhitespace = true)
          case c => failEntityStream(s"Illegal character '${escape(c)}' in chunk start")
        }
    // work-around for compiler complaining about non-tail-recursion if we inline this method
    def resumeSize(size: Long, length: Long, sawWhitespace: Boolean)(input: ByteString, cursor: Int): StateResult =
      parseSize(input, cursor, size, length, sawWhitespace)

    parseSize(input, offset, 0, 0, sawWhitespace = false)
  }

  protected def emit(output: Output): Unit = result match {
    case null                                  => result = output
    case buffer: ListBuffer[Output] @unchecked => buffer += output
    case old: Output @unchecked                =>
      val buffer = new ListBuffer[Output]
      buffer += old
      buffer += output
      result = buffer
  }

  protected final def continue(input: ByteString, offset: Int)(next: (ByteString, Int) => StateResult): StateResult = {
    state =
      math.signum(offset - input.length) match {
        case -1 =>
          val remaining = input.drop(offset)
          more => next(remaining ++ more, 0)
        case 0 => next(_, 0)
        case 1 => throw new IllegalStateException
      }
    done()
  }

  /**
   * Like [[continue]], for a header or trailer line that is incomplete.
   *
   * The header parser always reads a line from its start, and how many reads the line is split into is up to the peer.
   * So the line is not handed to it again on every read, but once it is complete. Two things are still left to the
   * header parser right away, which are both bounded by the limits: the header name, as it is short, and a line that
   * may exceed the length limit.
   *
   * A control character in the header value is therefore rejected when the line ends, unless it arrived in the same
   * read as the start of the line.
   */
  private def continueHeaderLine(input: ByteString, lineStart: Int)(
      next: (ByteString, Int) => StateResult): StateResult =
    if (input.indexOf(COLON_BYTE, lineStart) > lineStart)
      continueUnless(input, lineStart)((length, last, more) =>
        length + more.length <= settings.maxHeaderValueLength && !endsHeaderLine(last, more))(next)
    else continue(input, lineStart)(next)

  /**
   * Like [[continue]], but collects input without calling `next` as long as `keepWaiting` says that this is of no use.
   * `keepWaiting` gets the length and the last byte of what has been collected, and the bytes that were just read. It
   * must not need more than that, so that the cost of a read does not depend on how much has been collected.
   *
   * @param offset where the input to keep starts, must be less than the length of `input`
   */
  protected final def continueUnless(input: ByteString, offset: Int)(keepWaiting: (Long, Byte, ByteString) => Boolean)(
      next: (ByteString, Int) => StateResult): StateResult = {
    def collect(collected: ByteString, last: Byte): StateResult = {
      state = more =>
        if (more.isEmpty) done()
        else if (keepWaiting(collected.length, last, more)) collect(collected ++ more, more.last)
        else next(collected.compact ++ more, 0)
      done()
    }
    // what was parsed before `offset` must not be kept while waiting
    collect(input.drop(offset), input.last)
  }

  protected final def continue(next: (ByteString, Int) => StateResult): StateResult = {
    state = next(_, 0)
    done()
  }

  protected final def failMessageStart(summary: String): StateResult = failMessageStart(summary, "")
  protected final def failMessageStart(summary: String, detail: String): StateResult =
    failMessageStart(StatusCodes.BadRequest, summary, detail)
  protected final def failMessageStart(status: StatusCode): StateResult =
    failMessageStart(status, status.defaultMessage)
  protected final def failMessageStart(status: StatusCode, summary: String, detail: String = ""): StateResult =
    failMessageStart(status, ErrorInfo(summary, detail))
  protected final def failMessageStart(status: StatusCode, info: ErrorInfo): StateResult = {
    emit(MessageStartError(status, info, illegalRequestContext))
    setCompletionHandling(CompletionOk)
    terminate()
  }

  protected final def failEntityStream(summary: String): StateResult = failEntityStream(summary, "")
  protected final def failEntityStream(summary: String, detail: String): StateResult =
    failEntityStream(ErrorInfo(summary, detail))
  protected final def failEntityStream(info: ErrorInfo): StateResult = {
    emit(EntityStreamError(info))
    setCompletionHandling(CompletionOk)
    terminate()
  }

  protected final def terminate(): StateResult = {
    terminated = true
    done()
  }

  /**
   * Invoked when the streamed entity of the last message on the connection has been read completely. A parser that
   * terminates here completes its output as soon as it is asked for more, even when the peer has not closed the
   * connection.
   */
  protected def endOfLastMessage(): StateResult = terminate()

  /** Reads on until the end of the input, but drops everything that comes. */
  protected final def ignoreRemainingInput(): StateResult = {
    state = _ => done()
    done()
  }

  /**
   * Use [[continue]] or [[terminate]] to suspend or terminate processing.
   * Do not call this directly.
   */
  private def done(): StateResult = null // StateResult is a phantom type

  protected final def contentType(cth: Option[`Content-Type`]) = cth match {
    case Some(x) => x.contentType
    case None    => ContentTypes.`application/octet-stream`
  }

  protected final def emptyEntity(cth: Option[`Content-Type`]): StrictEntityCreator[Output, UniversalEntity] =
    StrictEntityCreator(if (cth.isDefined) HttpEntity.empty(cth.get.contentType) else HttpEntity.Empty)

  protected final def strictEntity(cth: Option[`Content-Type`], input: ByteString, bodyStart: Int,
      contentLength: Int): StrictEntityCreator[Output, UniversalEntity] =
    StrictEntityCreator(HttpEntity.Strict(contentType(cth), input.slice(bodyStart, bodyStart + contentLength)))

  protected final def defaultEntity[A <: ParserOutput](cth: Option[`Content-Type`], contentLength: Long) =
    StreamedEntityCreator[A, UniversalEntity] { entityParts =>
      val data = entityParts.collect {
        case EntityPart(bytes)       => bytes
        case EntityStreamError(info) => throw EntityStreamException(info)
      }
      HttpEntity.Default(contentType(cth), contentLength, data)
    }

  protected final def chunkedEntity[A <: ParserOutput](cth: Option[`Content-Type`]) =
    StreamedEntityCreator[A, RequestEntity] { entityChunks =>
      val chunks = entityChunks.collect {
        case EntityChunk(chunk)      => chunk
        case EntityStreamError(info) => throw EntityStreamException(info)
      }
      HttpEntity.Chunked(contentType(cth), chunks)
    }

  protected final def setCompletionHandling(completionHandling: CompletionHandling): Unit =
    this.completionHandling = completionHandling

}

/**
 * INTERNAL API
 */
@InternalApi
private[http] object HttpMessageParser {

  /**
   * Whether `more` holds the end of a header line, if `last` is the byte before it. Only a character after the line
   * break tells: whitespace there continues the line (obs-fold).
   */
  private[parsing] def endsHeaderLine(last: Byte, more: ByteString): Boolean = {
    var afterLf = last == LF_BYTE
    var ix = 0
    while (ix < more.length) {
      val c = more(ix)
      if (afterLf && !CharacterClasses.WSP((c & 0xFF).toChar)) return true
      afterLf = c == LF_BYTE
      ix += 1
    }
    false
  }

  // Called only with a complete, non-empty field span. Clamp the unlimited path by not subtracting at all.
  def remainingBytesAfterField(remaining: Long, lineStart: Int, lineEnd: Int): Long =
    if (remaining == Long.MaxValue) remaining else remaining - (lineEnd - lineStart)

  sealed trait StateResult // phantom type for ensuring soundness of our parsing method setup
  final case class Trampoline(f: ByteString => StateResult) extends StateResult

  /**
   * The grammar of the chunk extensions, as the states of a scanner that takes one character at a time.
   *
   * RFC 9112, section 7.1.1:
   * {{{
   *   chunk-ext      = *( BWS ";" BWS chunk-ext-name [ BWS "=" BWS chunk-ext-val ] )
   *   chunk-ext-name = token
   *   chunk-ext-val  = token / quoted-string
   * }}}
   *
   * The scan starts in `NameStart`, after the first `;`. Trailing whitespace before the CR is tolerated, consistent
   * with trailing whitespace after the chunk size.
   */
  private object ChunkExtState {
    final val Illegal = -1 // the character is not allowed here
    final val End = 0 // the character is the CR that ends the chunk line
    final val NameStart = 1 // before a name
    final val Name = 2 // inside of a name
    final val AfterName = 3 // in whitespace after a name
    final val ValueStart = 4 // after the `=`, before a value
    final val Token = 5 // inside of a token value
    final val Quoted = 6 // inside of a quoted string
    final val QuotedPair = 7 // after a backslash in a quoted string
    final val AfterValue = 8 // after a quoted string, or in whitespace after any value

    /** The state after reading `c` in `state` */
    def next(state: Int, c: Char): Int = state match {
      case NameStart =>
        if (CharacterClasses.tchar(c)) Name
        else if (CharacterClasses.WSP(c)) NameStart
        else Illegal
      case Name =>
        if (CharacterClasses.tchar(c)) Name
        else if (c == '=') ValueStart
        else separator(c, AfterName)
      case AfterName =>
        if (c == '=') ValueStart
        else separator(c, AfterName)
      case ValueStart =>
        if (CharacterClasses.tchar(c)) Token
        else if (c == '"') Quoted
        else if (CharacterClasses.WSP(c)) ValueStart
        else Illegal
      case Token =>
        if (CharacterClasses.tchar(c)) Token
        else separator(c, AfterValue)
      case Quoted =>
        if (c == '"') AfterValue
        else if (c == '\\') QuotedPair
        else if (isQuotable(c)) Quoted
        else Illegal
      case QuotedPair => if (isQuotable(c)) Quoted else Illegal
      case AfterValue => separator(c, AfterValue)
    }

    private def separator(c: Char, whitespaceState: Int): Int =
      if (c == ';') NameStart
      else if (c == '\r') End
      else if (CharacterClasses.WSP(c)) whitespaceState
      else Illegal

    // What can follow a backslash. Apart from `"` and `\`, which `Quoted` handles first, this is qdtext as well.
    private def isQuotable(c: Char): Boolean = c == '\t' || (c >= ' ' && c <= '~') || c >= '\u0080'
  }

  /**
   * Whether `extension`, which is what a chunk line holds after its first `;`, matches the chunk-ext grammar the
   * parser accepts. Each character is checked as the byte the renderer writes for it (its low 8 bits).
   */
  def isLegalChunkExtension(extension: String): Boolean = {
    @tailrec def rec(ix: Int, state: Int): Boolean =
      if (ix == extension.length) ChunkExtState.next(state, '\r') == ChunkExtState.End
      else
        ChunkExtState.next(state, (extension.charAt(ix) & 0xFF).toChar) match {
          case ChunkExtState.Illegal | ChunkExtState.End => false
          case nextState                                 => rec(ix + 1, nextState)
        }
    rec(0, ChunkExtState.NameStart)
  }

  type CompletionHandling = () => Option[ErrorOutput]
  val CompletionOk: CompletionHandling = () => None
  val CompletionIsEntityStreamError: CompletionHandling =
    () =>
      Some(ParserOutput.EntityStreamError(ErrorInfo(
        "Entity stream truncation. The HTTP parser was receiving an entity when the underlying connection was " +
        "closed unexpectedly.")))
}
