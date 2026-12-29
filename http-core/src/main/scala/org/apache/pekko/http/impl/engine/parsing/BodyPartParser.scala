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

import scala.annotation.tailrec
import scala.collection.mutable.ListBuffer

import org.parboiled2.CharPredicate

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.impl.util.HttpConstants._
import pekko.http.impl.util._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers._
import pekko.stream.scaladsl.Source
import pekko.stream.stage._
import pekko.stream.{ Attributes, FlowShape, Inlet, Outlet }
import pekko.util.ByteString

/**
 * INTERNAL API
 *
 * see: http://tools.ietf.org/html/rfc2046#section-5.1.1
 */
@InternalApi
private[http] final class BodyPartParser(
    defaultContentType: ContentType,
    boundary: String,
    log: LoggingAdapter,
    settings: BodyPartParser.Settings)
    extends GraphStage[FlowShape[ByteString, BodyPartParser.Output]] {
  import BodyPartParser._
  import settings._

  requireValidBoundary(boundary)

  sealed trait StateResult // phantom type for ensuring soundness of our parsing method setup

  // the longest boundary line, from the line end before it to the line end after the transport padding, or to the
  // two dashes after the boundary
  private val maxBoundaryLineLength = "\r\n--".length + boundary.length + maxTransportPaddingLength + 2

  // TODO: prevent re-priming header parser from scratch
  private val headerParser = HttpHeaderParser(settings, log, alwaysParsedPartHeaders)

  val in = Inlet[ByteString]("BodyPartParser.in")
  val out = Outlet[BodyPartParser.Output]("BodyPartParser.out")

  override val shape = FlowShape(in, out)

  override def createLogic(attributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      private var output = collection.immutable.Queue.empty[Output] // FIXME this probably is too wasteful
      private var state: ByteString => StateResult = tryParseInitialBoundary
      private var shouldTerminate = false
      private var partCount = 0
      // Will be override at the beginning of the parsing (tryParseInitialBoundary and parsePreamble)
      // But initially defined here as norm version to avoid NPE
      private var eolConfiguration: EndOfLineConfiguration = UndefinedEndOfLineConfiguration(boundary)

      override def onPush(): Unit = {
        if (!shouldTerminate) {
          val elem = grab(in)
          try run(elem)
          catch {
            case e: ParsingException    => fail(e.info)
            case NotEnoughDataException =>
              // we are missing a try/catch{continue} wrapper somewhere
              throw new IllegalStateException("unexpected NotEnoughDataException", NotEnoughDataException)
          }
          if (output.nonEmpty) push(out, dequeue())
          else if (!shouldTerminate) pull(in)
          else completeStage()
        } else completeStage()
      }

      override def onPull(): Unit = {
        if (output.nonEmpty) push(out, dequeue())
        else if (isClosed(in)) {
          if (!shouldTerminate) push(out, ParseError(ErrorInfo("Unexpected end of multipart entity")))
          completeStage()
        } else pull(in)
      }

      override def onUpstreamFinish(): Unit = {
        if (isAvailable(out)) onPull()
      }

      // hacky trampolining support: parsing states may call `trampoline(continuation)` to loop safely
      def run(data: ByteString): Unit = {
        @tailrec def loop(): Unit =
          trampoline match {
            case null =>
            case f    =>
              trampoline = null
              f()
              loop()
          }

        state(data)
        loop()
      }
      private var trampoline: () => StateResult = null
      def trampoline(continue: => StateResult): StateResult = {
        require(trampoline eq null)
        trampoline = () => continue
        done()
      }

      setHandlers(in, out, this)

      def tryParseInitialBoundary(input: ByteString): StateResult =
        // we don't use boyerMoore here because we are testing for the boundary *without* a
        // preceding LF or CRLF and at a known location (the very beginning of the entity)
        try {
          eolConfiguration = eolConfiguration.defineOnce(input)
          if (eolConfiguration.isBoundary(input, 0)) {
            val ix = eolConfiguration.boundaryLength
            val lineEnd = skipTransportPadding(input, ix)
            if (eolConfiguration.isEndOfLine(input, lineEnd))
              parsePartHeaderLines(input, lineEnd + eolConfiguration.eolLength)
            else if (doubleDash(input, ix)) setShouldTerminate()
            else parsePreamble(input)
          } else parsePreamble(input)
        } catch {
          case NotEnoughDataException => continue(input, 0)((newInput, _) => tryParseInitialBoundary(newInput))
        }

      /**
       * Looks for the first boundary line. The preamble is dropped, so only its last bytes, which may be the start of a
       * boundary line, are searched again with the next read. They are enough whichever line end is in use: a
       * boundary line with CRLF is at most as long as `maxBoundaryLineLength`, one with LF is shorter, and `defineOnce`
       * sees the line that settles the line end before it is searched for.
       *
       * Until the line end is known the search is for CRLF. With LF line ends that misses a closing delimiter before
       * the first boundary line, as `defineOnce` does not go by a closing delimiter, so the dropped bytes are checked
       * for one, see `lfClosingDelimiterInPreamble`.
       */
      def parsePreamble(input: ByteString): StateResult = {
        // a boundary line at the start of the entity is not part of the preamble, and later reads do not start there
        eolConfiguration = eolConfiguration.defineOnce(input, entityStart = false)
        if (lfClosingDelimiterInPreamble && eolConfiguration.isDefined && eolConfiguration.eol == "\n")
          setShouldTerminate()
        else
          try {
            @tailrec def rec(index: Int): StateResult = {
              val needleEnd = eolConfiguration.boyerMoore.nextIndex(input, index) + eolConfiguration.needle.length
              val lineEnd = skipTransportPadding(input, needleEnd)
              if (eolConfiguration.isEndOfLine(input, lineEnd))
                parsePartHeaderLines(input, lineEnd + eolConfiguration.eolLength)
              else if (doubleDash(input, needleEnd)) setShouldTerminate()
              else rec(needleEnd)
            }
            rec(0)
          } catch {
            case NotEnoughDataException =>
              if (!eolConfiguration.isDefined && !lfClosingDelimiterInPreamble)
                lfClosingDelimiterInPreamble = hasLfClosingDelimiter(input)
              val searched = math.max(0, input.length - maxBoundaryLineLength)
              continue(input.drop(searched).compact, 0)((newInput, _) => parsePreambleAux(newInput))
          }
      }

      // Set while the line end is not known yet, once the preamble searched so far contains a closing delimiter with
      // an LF line end. It comes before the first boundary line, so it ends the entity if LF turns out to be in use.
      private var lfClosingDelimiterInPreamble = false
      private lazy val lfConfiguration = DefinedEndOfLineConfiguration("\n", boundary)

      private def hasLfClosingDelimiter(input: ByteString): Boolean = {
        @tailrec def rec(index: Int): Boolean = {
          val needleEnd = lfConfiguration.boyerMoore.nextIndex(input, index) + lfConfiguration.needle.length
          doubleDash(input, needleEnd) || rec(needleEnd)
        }
        // a delimiter that is cut off at the end of `input` is kept for the next read, which checks it again
        try rec(0)
        catch { case NotEnoughDataException => false }
      }

      // work-around for compiler complaining about non-tail-recursion if we inline this method
      def parsePreambleAux(input: ByteString): StateResult = parsePreamble(input)

      /**
       * Registers the start of a new body part, bounding how many of them one entity may contain. Each part costs a
       * set of parsed headers and an entity of its own, so a body packed with minimal parts amplifies the work a
       * request of a given size causes beyond what `max-content-length` bounds. Returns false once the limit is
       * exhausted, in which case the caller must fail the entity via `failMaxPartCount`.
       */
      def startPart(): Boolean = {
        val withinLimit = partCount < maxPartCount
        if (withinLimit) partCount += 1
        withinLimit
      }

      def failMaxPartCount(): StateResult =
        fail(s"multipart entity contains more than the configured limit of $maxPartCount parts")

      def parsePartHeaderLines(input: ByteString, lineStart: Int): StateResult =
        if (startPart()) parseHeaderLines(input, lineStart) else failMaxPartCount()

      @tailrec def parseHeaderLines(input: ByteString, lineStart: Int,
          headers: ListBuffer[HttpHeader] = ListBuffer[HttpHeader](),
          headerCount: Int = 0, cth: Option[`Content-Type`] = None): StateResult = {
        def contentType =
          cth match {
            case Some(x) => x.contentType
            case None    => defaultContentType
          }

        var lineEnd = 0
        val resultHeader =
          try {
            if (!eolConfiguration.isBoundary(input, lineStart)) {
              lineEnd = headerParser.parseHeaderLine(input, lineStart)()
              headerParser.resultHeader
            } else {
              // only go on once it is known how the boundary line ends, there is no way back below
              val ix = lineStart + eolConfiguration.boundaryLength
              if (!eolConfiguration.isEndOfLine(input, skipTransportPadding(input, ix))) doubleDash(input, ix)
              BoundaryHeader
            }
          } catch {
            case NotEnoughDataException => null
          }
        resultHeader match {
          case null => continueHeaderLine(input, lineStart)(parseHeaderLinesAux(headers, headerCount, cth))

          case BoundaryHeader =>
            emit(BodyPartStart(headers.toList,
              { rest =>
                // nobody reads it, and the next part only arrives once it has ended
                StreamUtils.cancelSource(rest)(materializer)
                HttpEntity.empty(contentType)
              }))
            val ix = lineStart + eolConfiguration.boundaryLength
            val boundaryLineEnd = skipTransportPadding(input, ix)
            if (eolConfiguration.isEndOfLine(input, boundaryLineEnd)) {
              // an empty part; the boundary starts another one, so it counts towards the limit as well and its
              // header state starts empty. We must not route this through `parsePartHeaderLines`: the
              // self-recursive call below is what keeps this method tail-recursive, and a mutual recursion here
              // would risk the stack overflow the trampoline in `parseEntity` guards against.
              if (startPart())
                parseHeaderLines(input, boundaryLineEnd + eolConfiguration.eolLength, ListBuffer[HttpHeader](), 0,
                  None)
              else failMaxPartCount()
            } else if (doubleDash(input, ix)) setShouldTerminate()
            else fail("Illegal multipart boundary in message content")

          case EmptyHeader => parseEntity(headers.toList, contentType)(input, lineEnd)

          case _ if headerCount >= maxHeaderCount => failMaxHeaderCount()

          case h: `Content-Type` =>
            if (cth.isEmpty) parseHeaderLines(input, lineEnd, headers, headerCount + 1, Some(h))
            else if (cth.get != h) fail("multipart part must not contain more than one Content-Type header")
            // a repeated identical header is dropped, but it still counts towards maxHeaderCount
            else parseHeaderLines(input, lineEnd, headers, headerCount + 1, cth)

          case h =>
            parseHeaderLines(input, lineEnd, headers += h, headerCount + 1, cth)
        }
      }

      def failMaxHeaderCount(): StateResult =
        fail(s"multipart part contains more than the configured limit of $maxHeaderCount headers")

      // work-around for compiler complaining about non-tail-recursion if we inline this method
      def parseHeaderLinesAux(headers: ListBuffer[HttpHeader], headerCount: Int,
          cth: Option[`Content-Type`])(input: ByteString, lineStart: Int): StateResult =
        parseHeaderLines(input, lineStart, headers, headerCount, cth)

      def parseEntity(headers: List[HttpHeader], contentType: ContentType,
          emitPartChunk: (List[HttpHeader], ContentType, ByteString) => Unit = {
            (headers, ct, bytes) =>
              emit(BodyPartStart(headers,
                entityParts =>
                  HttpEntity.IndefiniteLength(
                    ct,
                    entityParts.collect { case EntityPart(data) => data })))
              emit(bytes)
          },
          emitFinalPartChunk: (List[HttpHeader], ContentType, ByteString) => Unit = {
            (headers, ct, bytes) =>
              emit(BodyPartStart(headers,
                { rest =>
                  StreamUtils.cancelSource(rest)(materializer)
                  HttpEntity.Strict(ct, bytes)
                }))
          })(input: ByteString, offset: Int): StateResult = {
        // where the boundary starts of which it is not known yet whether it makes up a boundary line
        var undecidedBoundary = Int.MaxValue
        try {
          @tailrec def rec(index: Int): StateResult = {
            val currentPartEnd = eolConfiguration.boyerMoore.nextIndex(input, index)
            def emitFinalChunk() = emitFinalPartChunk(headers, contentType, input.slice(offset, currentPartEnd))
            val needleEnd = currentPartEnd + eolConfiguration.needle.length
            undecidedBoundary = currentPartEnd
            val lineEnd = skipTransportPadding(input, needleEnd)
            if (eolConfiguration.isEndOfLine(input, lineEnd)) {
              emitFinalChunk()
              // Need to trampoline here, otherwise we have a mutual tail recursion between parseHeaderLines and
              // parseEntity that is not tail-call optimized away and may lead to stack overflows on big chunks of data
              // containing many parts.
              trampoline(parsePartHeaderLines(input, lineEnd + eolConfiguration.eolLength))
            } else if (doubleDash(input, needleEnd)) {
              emitFinalChunk()
              setShouldTerminate()
            } else {
              undecidedBoundary = Int.MaxValue
              rec(needleEnd)
            }
          }
          rec(offset)
        } catch {
          case NotEnoughDataException =>
            // we cannot emit all input bytes since the end of the input might be the start of the next boundary, or
            // the transport padding of a boundary that started before that
            val emitEnd =
              math.min(undecidedBoundary, input.length - eolConfiguration.needle.length - eolConfiguration.eolLength)
            if (emitEnd > offset) {
              emitPartChunk(headers, contentType, input.slice(offset, emitEnd))
              val simpleEmit: (List[HttpHeader], ContentType, ByteString) => Unit = (_, _, bytes) => emit(bytes)
              continue(input.drop(emitEnd), 0)(parseEntity(null, null, simpleEmit, simpleEmit))
            } else continue(input, offset)(parseEntity(headers, contentType, emitPartChunk, emitFinalPartChunk))
        }
      }

      def emit(bytes: ByteString): Unit = if (bytes.nonEmpty) emit(EntityPart(bytes))

      def emit(element: Output): Unit = output = output.enqueue(element)

      def dequeue(): Output = {
        val head = output.head
        output = output.tail
        head
      }

      def continue(input: ByteString, offset: Int)(next: (ByteString, Int) => StateResult): StateResult = {
        state =
          math.signum(offset - input.length) match {
            case -1 => more => next(input ++ more, offset)
            case 0  => next(_, 0)
            case 1  => throw new IllegalStateException
          }
        done()
      }

      /**
       * Like `continue`, for a header line that is incomplete. As in `HttpMessageParser.continueHeaderLine`, a line is
       * not parsed again on every read, but once it is complete or may exceed the length limit. That is different for
       * a line that may still turn out to be a boundary. It is short, and it does not need a character after its line
       * end to be complete.
       */
      def continueHeaderLine(input: ByteString, lineStart: Int)(
          next: (ByteString, Int) => StateResult): StateResult = {
        def collect(collected: ByteString, last: Byte): StateResult = {
          state = more =>
            if (more.isEmpty) done()
            else if (collected.length.toLong + more.length <= maxHeaderValueLength &&
              !HttpMessageParser.endsHeaderLine(last, more)) collect(collected ++ more, more.last)
            else next(collected.compact ++ more, 0)
          done()
        }

        if (input.indexOf(COLON_BYTE, lineStart) > lineStart && !mayBeBoundary(input, lineStart))
          collect(input.drop(lineStart), input.last)
        else continue(input, lineStart)(next)
      }

      def mayBeBoundary(input: ByteString, lineStart: Int): Boolean =
        try eolConfiguration.isBoundary(input, lineStart)
        catch { case NotEnoughDataException => true }

      def fail(summary: String): StateResult = fail(ErrorInfo(summary))

      def fail(info: ErrorInfo): StateResult = {
        emit(ParseError(info))
        setShouldTerminate()
      }

      def setShouldTerminate(): StateResult = {
        shouldTerminate = true
        done()
      }

      def done(): StateResult = null // StateResult is a phantom type

      def doubleDash(input: ByteString, offset: Int): Boolean =
        byteAt(input, offset) == DASH_BYTE && byteAt(input, offset + 1) == DASH_BYTE
    }
}

private[http] object BodyPartParser {

  /**
   * Fails with an `IllegalArgumentException` for a boundary that does not follow the grammar of RFC 2046, section
   * 5.1.1, except for its length: the limit of 70 characters is for composers, so the parser does not check it.
   */
  def requireValidBoundary(boundary: String): Unit = {
    require(boundary.nonEmpty, "'boundary' parameter of multipart Content-Type must be non-empty")
    require(boundary.charAt(boundary.length - 1) != ' ',
      "'boundary' parameter of multipart Content-Type must not end with a space char")
    require(
      boundaryChar.matchesAll(boundary),
      s"'boundary' parameter of multipart Content-Type contains illegal character '${boundaryChar.firstMismatch(boundary).get}'")
  }

  // http://tools.ietf.org/html/rfc2046#section-5.1.1
  val boundaryChar = CharPredicate.Digit ++ CharPredicate.Alpha ++ "'()+_,-./:=? "

  /**
   * How much transport padding, that is spaces and tabs between the boundary and the line end, a boundary line may
   * have. RFC 2046, section 5.1.1 lets message transports add such padding and does not limit it, while composers
   * must not generate it. The limit is a choice of this parser. It is needed, as the parser has to keep a boundary
   * and its padding until the line end shows that it is a boundary line.
   */
  val maxTransportPaddingLength = 78

  private def isTransportPadding(byte: Byte): Boolean = byte == SPACE_BYTE || byte == '\t'

  /**
   * The index of the first byte at or after `offset` that is not transport padding. It is the index of a byte of
   * padding when there is more of it than `maxTransportPaddingLength`, so that no line end is found there.
   */
  def skipTransportPadding(input: ByteString, offset: Int): Int = {
    @tailrec def rec(ix: Int): Int =
      if (ix - offset < maxTransportPaddingLength && isTransportPadding(byteAt(input, ix))) rec(ix + 1) else ix
    rec(offset)
  }

  // `Multipart` reads the disposition and the range of a part from the models of these headers
  private val alwaysParsedPartHeaders = Set("content-disposition", "content-range")

  private object BoundaryHeader extends HttpHeader {
    def renderInRequests = false
    def renderInResponses = false
    def name = ""
    def lowercaseName = ""
    def value = ""
    def render[R <: Rendering](r: R): r.type = r
    override def toString = "BoundaryHeader"
  }

  sealed trait Output
  sealed trait PartStart extends Output
  final case class BodyPartStart(headers: List[HttpHeader], createEntity: Source[Output, NotUsed] => BodyPartEntity)
      extends PartStart
  final case class EntityPart(data: ByteString) extends Output
  final case class ParseError(info: ErrorInfo) extends PartStart

  abstract class Settings extends HttpHeaderParser.Settings {
    def maxHeaderCount: Int
    def maxPartCount: Int
    def illegalHeaderWarnings: Boolean
    def defaultHeaderValueCacheLimit: Int
  }

  sealed trait EndOfLineConfiguration {
    def eol: String
    def boundary: String
    /*
     * At first, the configuration is mocked with a default value to avoid NPE (CRLF).
     * We need to define afterward but only once and avoid redefining it several times.
     *
     * The line end is the one of the first boundary line, which is `--` and the boundary at the start of a line.
     * `entityStart` tells whether the input starts where the entity starts, which is the start of a line as well.
     */
    def defineOnce(input: ByteString, entityStart: Boolean = true): EndOfLineConfiguration

    def isDefined: Boolean

    val eolLength: Int = eol.length

    val needle: Array[Byte] = s"$eol--$boundary".asciiBytes

    // the length of the needle without the preceding End Of Line (CRLF or LF)
    val boundaryLength: Int = needle.length - eolLength

    // we use the Boyer-Moore string search algorithm for finding the boundaries in the multipart entity,
    // TODO: evaluate whether an upgrade to the more efficient FJS is worth the implementation cost
    // see: http://www.cgjennings.ca/fjs/ and http://ijes.info/4/1/42544103.pdf
    val boyerMoore: BoyerMoore = new BoyerMoore(needle)

    def isBoundary(input: ByteString, offset: Int, ix: Int = eolLength): Boolean = {
      @tailrec def process(input: ByteString, offset: Int, ix: Int): Boolean = (ix == needle.length) ||
        (byteAt(input, offset + ix - eol.length) == needle(ix)) && process(input, offset,
          ix + 1)

      process(input, offset, ix)
    }

    def isEndOfLine(input: ByteString, offset: Int): Boolean = {
      @tailrec def process(input: ByteString, offset: Int, ix: Int): Boolean =
        (ix == eolLength) || (byteAt(input, offset + ix) == eol(ix)) && process(input, offset, ix + 1)

      process(input, offset, 0)
    }
  }

  case class DefinedEndOfLineConfiguration(eol: String, boundary: String) extends EndOfLineConfiguration {
    override def defineOnce(input: ByteString, entityStart: Boolean): EndOfLineConfiguration = this
    override def isDefined: Boolean = true
  }

  case class UndefinedEndOfLineConfiguration(boundary: String) extends EndOfLineConfiguration {

    override def eol: String = "\r\n"
    override def isDefined: Boolean = false

    // the boundary only contains ASCII characters, see `boundaryChar`
    private val dashBoundaryBytes: Array[Byte] = s"--$boundary".asciiBytes

    override def defineOnce(byteString: ByteString, entityStart: Boolean): EndOfLineConfiguration = {
      // Hypothesis: There is either CRLF or LF as EOL, no mix possible
      checkForBoundary(byteString, entityStart) match {
        case CR_BYTE => DefinedEndOfLineConfiguration("\r\n", boundary)
        case LF_BYTE => DefinedEndOfLineConfiguration("\n", boundary)
        case _       => this
      }
    }

    // returns CR for CRLF, LF for LF, 0 otherwise
    private def checkForBoundary(byteString: ByteString, entityStart: Boolean): Byte = {
      // The boundary may also be part of other text before the first boundary line, which RFC 2046, section 5.1.1
      // tells to ignore. Only at the start of a line it makes up a boundary line.
      def startsLine(index: Int): Boolean = if (index == 0) entityStart else byteString(index - 1) == LF_BYTE

      @tailrec def findBoundary(offset: Int): Byte = {
        val index = byteString.indexOfSlice(dashBoundaryBytes, offset)
        if (index != -1) {
          if (startsLine(index)) {
            // the line end follows the transport padding, if there is any
            val newIndex = skipTransportPadding(byteString, index + dashBoundaryBytes.length)
            byteAt(byteString, newIndex) match {
              case CR_BYTE =>
                if (byteAt(byteString, newIndex + 1) == LF_BYTE) CR_BYTE else findBoundary(index + 1)
              case LF_BYTE => LF_BYTE
              case _       => findBoundary(index + 1)
            }
          } else findBoundary(index + 1)
        } else 0
      }
      try findBoundary(0)
      catch {
        case NotEnoughDataException => 0
      }
    }
  }
}
