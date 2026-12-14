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

  require(boundary.nonEmpty, "'boundary' parameter of multipart Content-Type must be non-empty")
  require(boundary.charAt(boundary.length - 1) != ' ',
    "'boundary' parameter of multipart Content-Type must not end with a space char")
  require(
    boundaryChar.matchesAll(boundary),
    s"'boundary' parameter of multipart Content-Type contains illegal character '${boundaryChar.firstMismatch(boundary).get}'")

  sealed trait StateResult // phantom type for ensuring soundness of our parsing method setup

  // TODO: prevent re-priming header parser from scratch
  private val headerParser = HttpHeaderParser(settings, log)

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
            if (eolConfiguration.isEndOfLine(input, ix))
              parsePartHeaderLines(input, ix + eolConfiguration.eolLength)
            else if (doubleDash(input, ix)) setShouldTerminate()
            else parsePreamble(input)
          } else parsePreamble(input)
        } catch {
          case NotEnoughDataException => continue(input, 0)((newInput, _) => tryParseInitialBoundary(newInput))
        }

      def parsePreamble(input: ByteString): StateResult =
        try {
          @tailrec def rec(index: Int): StateResult = {
            val needleEnd = eolConfiguration.boyerMoore.nextIndex(input, index) + eolConfiguration.needle.length
            if (eolConfiguration.isEndOfLine(input, needleEnd))
              parsePartHeaderLines(input, needleEnd + eolConfiguration.eolLength)
            else if (doubleDash(input, needleEnd)) setShouldTerminate()
            else rec(needleEnd)
          }
          eolConfiguration = eolConfiguration.defineOnce(input)
          rec(0)
        } catch {
          case NotEnoughDataException => continue(input, 0)((newInput, _) => parsePreamble(newInput))
        }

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
            } else BoundaryHeader
          } catch {
            case NotEnoughDataException => null
          }
        resultHeader match {
          case null => continue(input, lineStart)(parseHeaderLinesAux(headers, headerCount, cth))

          case BoundaryHeader =>
            emit(BodyPartStart(headers.toList, _ => HttpEntity.empty(contentType)))
            val ix = lineStart + eolConfiguration.boundaryLength
            if (eolConfiguration.isEndOfLine(input, ix)) {
              // an empty part; the boundary starts another one, so it counts towards the limit as well and its
              // header state starts empty. We must not route this through `parsePartHeaderLines`: the
              // self-recursive call below is what keeps this method tail-recursive, and a mutual recursion here
              // would risk the stack overflow the trampoline in `parseEntity` guards against.
              if (startPart())
                parseHeaderLines(input, ix + eolConfiguration.eolLength, ListBuffer[HttpHeader](), 0, None)
              else failMaxPartCount()
            } else if (doubleDash(input, ix)) setShouldTerminate()
            else fail("Illegal multipart boundary in message content")

          case EmptyHeader => parseEntity(headers.toList, contentType)(input, lineEnd)

          case h: `Content-Type` =>
            if (cth.isEmpty) parseHeaderLines(input, lineEnd, headers, headerCount + 1, Some(h))
            else if (cth.get != h) fail("multipart part must not contain more than one Content-Type header")
            // a repeated identical header is dropped, but it still counts towards maxHeaderCount
            else if (headerCount < maxHeaderCount) parseHeaderLines(input, lineEnd, headers, headerCount + 1, cth)
            else failMaxHeaderCount()

          case h if headerCount < maxHeaderCount =>
            parseHeaderLines(input, lineEnd, headers += h, headerCount + 1, cth)

          case _ => failMaxHeaderCount()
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
          })(input: ByteString, offset: Int): StateResult =
        try {
          @tailrec def rec(index: Int): StateResult = {
            val currentPartEnd = eolConfiguration.boyerMoore.nextIndex(input, index)
            def emitFinalChunk() = emitFinalPartChunk(headers, contentType, input.slice(offset, currentPartEnd))
            val needleEnd = currentPartEnd + eolConfiguration.needle.length
            if (eolConfiguration.isEndOfLine(input, needleEnd)) {
              emitFinalChunk()
              // Need to trampoline here, otherwise we have a mutual tail recursion between parseHeaderLines and
              // parseEntity that is not tail-call optimized away and may lead to stack overflows on big chunks of data
              // containing many parts.
              trampoline(parsePartHeaderLines(input, needleEnd + eolConfiguration.eolLength))
            } else if (doubleDash(input, needleEnd)) {
              emitFinalChunk()
              setShouldTerminate()
            } else rec(needleEnd)
          }
          rec(offset)
        } catch {
          case NotEnoughDataException =>
            // we cannot emit all input bytes since the end of the input might be the start of the next boundary
            val emitEnd = input.length - eolConfiguration.needle.length - eolConfiguration.eolLength
            if (emitEnd > offset) {
              emitPartChunk(headers, contentType, input.slice(offset, emitEnd))
              val simpleEmit: (List[HttpHeader], ContentType, ByteString) => Unit = (_, _, bytes) => emit(bytes)
              continue(input.drop(emitEnd), 0)(parseEntity(null, null, simpleEmit, simpleEmit))
            } else continue(input, offset)(parseEntity(headers, contentType, emitPartChunk, emitFinalPartChunk))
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
  // http://tools.ietf.org/html/rfc2046#section-5.1.1
  val boundaryChar = CharPredicate.Digit ++ CharPredicate.Alpha ++ "'()+_,-./:=? "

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
     */
    def defineOnce(input: ByteString): EndOfLineConfiguration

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
    override def defineOnce(input: ByteString): EndOfLineConfiguration = this
  }

  case class UndefinedEndOfLineConfiguration(boundary: String) extends EndOfLineConfiguration {

    override def eol: String = "\r\n"

    override def defineOnce(byteString: ByteString): EndOfLineConfiguration = {
      // Hypothesis: There is either CRLF or LF as EOL, no mix possible
      checkForBoundary(byteString) match {
        case CR_BYTE => DefinedEndOfLineConfiguration("\r\n", boundary)
        case LF_BYTE => DefinedEndOfLineConfiguration("\n", boundary)
        case _       => this
      }
    }

    // returns CR for CRLF, LF for LF, 0 otherwise
    private def checkForBoundary(byteString: ByteString): Byte = {
      val check = ByteString(boundary)
      @tailrec def findBoundary(offset: Int): Byte = {
        val index = byteString.indexOfSlice(check, offset)
        if (index != -1) {
          val newIndex = index + boundary.length
          byteAt(byteString, newIndex) match {
            case CR_BYTE =>
              if (byteAt(byteString, newIndex + 1) == LF_BYTE) CR_BYTE else findBoundary(index + 1)
            case LF_BYTE => LF_BYTE
            case _       => findBoundary(index + 1)
          }
        } else 0
      }
      try findBoundary(0)
      catch {
        case NotEnoughDataException => 0
      }
    }
  }
}
