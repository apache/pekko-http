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
    catch { case NotEnoughDataException => continue(input, offset)(startNewMessage) }
  }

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

  @tailrec protected final def parseHeaderLines(input: ByteString, lineStart: Int,
      headers: ListBuffer[HttpHeader] = initialHeaderBuffer,
      headerCount: Int = 0, ch: Option[Connection] = None,
      clh: Option[`Content-Length`] = None, cth: Option[`Content-Type`] = None,
      isChunked: Boolean = false, e100c: Boolean = false,
      hh: Boolean = false): StateResult =
    if (headerCount < settings.maxHeaderCount) {
      var lineEnd = 0
      val resultHeader =
        try {
          lineEnd = headerParser.parseHeaderLine(input, lineStart)()
          headerParser.resultHeader
        } catch {
          case NotEnoughDataException => null
        }
      resultHeader match {
        case null =>
          continue(input, lineStart)(parseHeaderLinesAux(headers, headerCount, ch, clh, cth, isChunked, e100c, hh))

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

        case h: `Content-Length` => clh match {
            case None =>
              parseHeaderLines(input, lineEnd, headers, headerCount + 1, ch, Some(h), cth, isChunked, e100c, hh)
            // a repeated identical header is dropped, but it still counts towards maxHeaderCount, like every other
            // header line of the message
            case Some(`h`) =>
              parseHeaderLines(input, lineEnd, headers, headerCount + 1, ch, clh, cth, isChunked, e100c, hh)
            case _ => failMessageStart("HTTP message must not contain more than one Content-Length header")
          }
        case h: `Content-Type` => cth match {
            case None =>
              parseHeaderLines(input, lineEnd, headers, headerCount + 1, ch, clh, Some(h), isChunked, e100c, hh)
            case Some(`h`) => // dropped, but counted, see above
              parseHeaderLines(input, lineEnd, headers, headerCount + 1, ch, clh, cth, isChunked, e100c, hh)
            case Some(`Content-Type`(ContentTypes.`NoContentType`)) => // never encountered except when parsing conflicting headers (see below)
              parseHeaderLines(input, lineEnd, headers += h, headerCount + 1, ch, clh, cth, isChunked, e100c, hh)
            case Some(x) =>
              import ConflictingContentTypeHeaderProcessingMode._
              settings.conflictingContentTypeHeaderProcessingMode match {
                case Error => failMessageStart("HTTP message must not contain more than one Content-Type header")
                case First =>
                  parseHeaderLines(input, lineEnd, headers += h, headerCount + 1, ch, clh, cth, isChunked, e100c, hh)
                case Last => parseHeaderLines(input, lineEnd, headers += x, headerCount + 1, ch, clh, Some(h),
                    isChunked, e100c, hh)
                case NoContentType => parseHeaderLines(input, lineEnd, headers += x += h, headerCount + 1, ch, clh,
                    Some(`Content-Type`(ContentTypes.`NoContentType`)), isChunked, e100c, hh)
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
                parseHeaderLines(input, lineEnd, headers, headerCount + 1, ch, clh, cth, isChunked = true, e100c, hh)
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
              parseHeaderLines(input, lineEnd, headers += h, headerCount + 1, Some(h), clh, cth, isChunked, e100c, hh)
            // count each merged Connection header towards the limit: the tokens are accumulated into `x` (an O(n) copy
            // per header), so without incrementing headerCount the `headerCount < maxHeaderCount` guard never trips and
            // a flood of Connection headers drives unbounded quadratic work from a single message
            case Some(x) =>
              val merged = x.append(h.tokens)
              if (protocol == `HTTP/1.1`) mergedConnectionHeader = merged
              parseHeaderLines(input, lineEnd, headers, headerCount + 1, Some(merged), clh, cth, isChunked, e100c, hh)
          }
        case h: Host =>
          if (!hh || isResponseParser)
            parseHeaderLines(input, lineEnd, headers += h, headerCount + 1, ch, clh, cth, isChunked, e100c, hh = true)
          else failMessageStart("HTTP message must not contain more than one Host header")

        case h: Expect =>
          parseHeaderLines(input, lineEnd, headers += h, headerCount + 1, ch, clh, cth, isChunked, e100c = true, hh)

        case h => parseHeaderLines(input, lineEnd, headers += h, headerCount + 1, ch, clh, cth, isChunked, e100c, hh)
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
      e100c: Boolean, hh: Boolean)(input: ByteString, lineStart: Int): StateResult =
    parseHeaderLines(input, lineStart, headers, headerCount, ch, clh, cth, isChunked, e100c, hh)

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
        if (isLastMessage) terminate()
        else startNextMessage(input, offset)
      }
    } else continue(input, bodyStart)(parseFixedLengthBody(remainingBodyBytes, isLastMessage))
  }

  protected final def parseChunk(
      input: ByteString, offset: Int, isLastMessage: Boolean, totalBytesRead: Long, chunkCount: Int = 0)
      : StateResult = {
    @tailrec def parseTrailer(extension: String, lineStart: Int, headers: List[HttpHeader] = Nil,
        headerCount: Int = 0): StateResult = {
      var errorInfo: ErrorInfo = null
      val lineEnd =
        try headerParser.parseHeaderLine(input, lineStart)()
        catch { case e: ParsingException => errorInfo = e.info; 0 }
      if (errorInfo eq null) {
        if (lineHasBareLf(input, lineStart, lineEnd))
          failEntityStream("Illegal line end in chunk trailer, CRLF is required")
        else headerParser.resultHeader match {
          case EmptyHeader =>
            val lastChunk =
              if (extension.isEmpty && headers.isEmpty) HttpEntity.LastChunk
              else HttpEntity.LastChunk(extension, headers.reverse)
            emit(EntityChunk(lastChunk))
            emit(MessageEnd)
            setCompletionHandling(CompletionOk)
            if (isLastMessage) terminate()
            else startNextMessage(input, lineEnd)
          case header if headerCount < settings.maxHeaderCount =>
            parseTrailer(extension, lineEnd, header :: headers, headerCount + 1)
          case _ => failEntityStream(
              s"Chunk trailer contains more than the configured limit of ${settings.maxHeaderCount} headers")
        }
      } else failEntityStream(errorInfo)
    }

    // RFC 9112, section 7.1: the trailer section and the empty line that ends the chunked body are part of the chunked
    // coding, so their lines end with CRLF like the chunk-size line and the chunk data do, whatever
    // `strict-line-parsing` is set to. See `lineHasBareLf`.

    def parseChunkBody(chunkSize: Int, extension: String, cursor: Int): StateResult =
      if (chunkSize > 0) {
        if (chunkCount >= settings.maxChunkCount)
          failEntityStream(
            s"HTTP chunk count exceeds the configured limit of ${settings.maxChunkCount} chunks")
        // The chunk data and the CRLF after it are buffered as a whole, and a buffer is indexed with an `Int`. The end
        // index is computed as a `Long` so that a chunk size close to `Int.MaxValue` - only accepted when
        // `max-chunk-size` is set that high - is rejected here rather than turned into a negative index.
        //
        // `cursor` counts from the start of `input`, which still holds what was parsed before this chunk (from
        // `offset` back). Whether a chunk can be buffered must not depend on how much of that happens to be there, so
        // the limit is applied to the chunk as it will be buffered on its own, from `offset` on.
        else if ((cursor - offset).toLong + chunkSize + 2 > Int.MaxValue)
          failEntityStream(s"HTTP chunk of $chunkSize bytes is too large to be buffered")
        // The chunk fits once the bytes before it are dropped. They are dropped by waiting for more data, and the
        // rest of the chunk cannot have arrived yet: it would not fit into `input`.
        else if (cursor.toLong + chunkSize + 2 > Int.MaxValue)
          throw NotEnoughDataException
        else {
          val chunkBodyEnd = cursor + chunkSize
          def result() = {
            emit(EntityChunk(HttpEntity.Chunk(input.slice(cursor, chunkBodyEnd).compact, extension)))
            Trampoline(_ =>
              parseChunk(input, chunkBodyEnd + 2, isLastMessage, totalBytesRead + chunkSize,
                chunkCount + 1))
          }
          // RFC 9112, section 7.1: chunk data is followed by CRLF. A bare LF is not accepted here (the leniency of
          // section 2.2 covers the start-line and fields only): a fronting proxy that skips two bytes after the chunk
          // data, or that only knows CRLF, would otherwise disagree on where the next chunk starts.
          if (byteAt(input, chunkBodyEnd) == CR_BYTE && byteAt(input, chunkBodyEnd + 1) == LF_BYTE) result()
          else failEntityStream("Illegal chunk termination")
        }
      } else parseTrailer(extension, cursor)

    // RFC 9112, section 7.1.1:
    //
    //   chunk-ext      = *( BWS ";" BWS chunk-ext-name [ BWS "=" BWS chunk-ext-val ] )
    //   chunk-ext-name = token
    //   chunk-ext-val  = token / quoted-string
    //
    // `startIx` is the index after the `;` that ends the chunk size. The extensions are checked against this grammar
    // rather than skipped up to the next CRLF, so that this parser and a fronting proxy that does read them cannot
    // take a different CRLF - one inside what the other regards as a quoted string, say - as the end of the chunk
    // line. The chunk line ends with CRLF only, a bare CR or LF is rejected like any other character that the grammar
    // has no place for.
    def parseChunkExtensions(chunkSize: Int, startIx: Int): StateResult = {
      // No rule of the grammar accepts NUL, so handing it out for every index beyond the length limit stops the scan
      // there, whatever it is reading at that point, without looking at (or waiting for) more input.
      def charAt(ix: Int): Char = if (ix - startIx <= settings.maxChunkExtLength) byteChar(input, ix) else '\u0000'
      def reject(ix: Int): StateResult =
        if (ix - startIx > settings.maxChunkExtLength)
          failEntityStream(
            s"HTTP chunk extension length exceeds configured limit of ${settings.maxChunkExtLength} characters")
        else failEntityStream(s"Illegal character '${escape(byteChar(input, ix))}' in chunk extension")

      @tailrec def skipWhitespace(ix: Int): Int = if (CharacterClasses.WSP(charAt(ix))) skipWhitespace(ix + 1) else ix
      @tailrec def skipToken(ix: Int): Int = if (CharacterClasses.tchar(charAt(ix))) skipToken(ix + 1) else ix
      def isObsText(c: Char) = c >= '\u0080'
      def isQdText(c: Char) =
        c == '\t' || c == ' ' || c == '!' ||
        (c >= '#' && c <= '[') ||
        (c >= ']' && c <= '~') || isObsText(c)
      def isQuotedPairChar(c: Char) = c == '\t' || (c >= ' ' && c <= '~') || isObsText(c)
      // `ix` is inside a quoted string. The result is the index after its closing quote, or, when the string is not
      // a legal one, the index of the offending character as a negative number.
      @tailrec def skipQuotedString(ix: Int): Int =
        charAt(ix) match {
          case '"'              => ix + 1
          case '\\'             => if (isQuotedPairChar(charAt(ix + 1))) skipQuotedString(ix + 2) else -(ix + 1)
          case c if isQdText(c) => skipQuotedString(ix + 1)
          case _                => -ix
        }

      // `ix` is the index after the `;` that starts an extension
      @tailrec def parseExtension(ix: Int): StateResult = {
        val nameStart = skipWhitespace(ix)
        val nameEnd = skipToken(nameStart)
        if (nameEnd == nameStart) reject(nameStart)
        else {
          val afterName = skipWhitespace(nameEnd)
          val valueEnd =
            if (charAt(afterName) == '=') {
              val valueStart = skipWhitespace(afterName + 1)
              if (charAt(valueStart) == '"') skipQuotedString(valueStart + 1)
              else {
                val tokenEnd = skipToken(valueStart)
                if (tokenEnd == valueStart) -valueStart else tokenEnd
              }
            } else afterName
          if (valueEnd < 0) reject(-valueEnd)
          else {
            // Trailing whitespace before CRLF is tolerated here, consistent with trailing whitespace after chunk-size.
            val next = skipWhitespace(valueEnd)
            charAt(next) match {
              case ';'                                        => parseExtension(next + 1)
              case '\r' if byteAt(input, next + 1) == LF_BYTE =>
                parseChunkBody(chunkSize, asciiString(input, startIx, next), next + 2)
              case _ => reject(next)
            }
          }
        }
      }

      parseExtension(startIx)
    }

    // `sawWhitespace` records that the size digits are over and we are in trailing whitespace. Whitespace after the
    // size is tolerated (illegal per the spec but seen in the wild, see issue #1812), but whitespace *between* size
    // digits is not: without this a chunk size such as `5 0` would be read here as 0x50 = 80 bytes while a proxy that
    // stops at the space reads 5, a request-smuggling discrepancy. Once whitespace is seen only more whitespace or a
    // terminator may follow; a further hex digit falls through to the illegal-character case.
    //
    // The size and the whitespace after it are bounded like the chunk extension is: leading zeros and trailing
    // whitespace change neither `size` nor the parser state, so without a length limit a chunk size line that never
    // ends would be buffered and rescanned without limit. 16 hex digits already cover more than any size accepted.
    val maxSizeLength: Long = 16L + settings.maxChunkExtLength
    @tailrec def parseSize(cursor: Int, size: Long, sawWhitespace: Boolean): StateResult =
      if (cursor - offset > maxSizeLength)
        failEntityStream(s"HTTP chunk size length exceeds the limit of $maxSizeLength characters")
      else if (size <= Int.MaxValue) {
        byteChar(input, cursor) match {
          case c if CharacterClasses.HEXDIG(c) && !sawWhitespace =>
            parseSize(cursor + 1, size * 16 + CharUtils.hexValue(c), sawWhitespace = false)
          case c if size > settings.maxChunkSize =>
            failEntityStream(
              s"HTTP chunk of $size bytes exceeds the configured limit of ${settings.maxChunkSize} bytes")
          case ';' if cursor > offset => parseChunkExtensions(size.toInt, cursor + 1)
          // only CRLF ends the chunk-size line, a bare LF falls through to the illegal-character case
          case '\r' if cursor > offset && byteAt(input, cursor + 1) == LF_BYTE =>
            parseChunkBody(size.toInt, "", cursor + 2)
          case c if CharacterClasses.WSP(c) && cursor > offset => parseSize(cursor + 1, size, sawWhitespace = true)
          case c                                               => failEntityStream(s"Illegal character '${escape(c)}' in chunk start")
        }
      } else failEntityStream(s"HTTP chunk size exceeds Integer.MAX_VALUE (${Int.MaxValue}) bytes")

    try parseSize(offset, 0, sawWhitespace = false)
    catch {
      case NotEnoughDataException =>
        continue(input, offset)(parseChunk(_, _, isLastMessage, totalBytesRead, chunkCount))
    }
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
  sealed trait StateResult // phantom type for ensuring soundness of our parsing method setup
  final case class Trampoline(f: ByteString => StateResult) extends StateResult

  type CompletionHandling = () => Option[ErrorOutput]
  val CompletionOk: CompletionHandling = () => None
  val CompletionIsEntityStreamError: CompletionHandling =
    () =>
      Some(ParserOutput.EntityStreamError(ErrorInfo(
        "Entity stream truncation. The HTTP parser was receiving an entity when the underlying connection was " +
        "closed unexpectedly.")))
}
