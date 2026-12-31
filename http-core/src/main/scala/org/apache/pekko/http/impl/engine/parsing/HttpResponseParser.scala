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
import scala.concurrent.Promise
import scala.util.control.{ NoStackTrace, NonFatal }

import org.apache.pekko
import pekko.annotation.InternalApi
import ParserOutput._
import pekko.http.impl.engine.rendering.RequestEntityProgress
import pekko.http.impl.model.parser.CharacterClasses
import pekko.http.impl.util.HttpConstants._
import pekko.http.impl.util.LogByteStringTools
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.model.{ ParsingException => _, _ }
import pekko.http.scaladsl.settings.ParserSettings
import pekko.stream.scaladsl.Source
import pekko.util.ByteString

/**
 * INTERNAL API
 */
@InternalApi
private[http] class HttpResponseParser(protected val settings: ParserSettings,
    protected val headerParser: HttpHeaderParser)
    extends HttpMessageParser[ResponseOutput] { self =>
  import HttpResponseParser._
  import HttpMessageParser._
  import settings._

  private var contextForCurrentResponse: Option[ResponseContext] = None
  private var statusCode: StatusCode = StatusCodes.OK
  private var pendingResetContentResponse: Option[ResponseStart] = None
  private var expectationRejected = false

  final override val isResponseParser = true

  final def createShallowCopy(): HttpResponseParser = new HttpResponseParser(settings, headerParser.createShallowCopy())

  final def setContextForNextResponse(responseContext: ResponseContext): Unit =
    if (contextForCurrentResponse.isEmpty) contextForCurrentResponse = Some(responseContext)

  protected final def hasPendingResponse: Boolean = contextForCurrentResponse.isDefined

  final def onPull(): ResponseOutput = doPull()

  final def onUpstreamFinish(): Boolean = shouldComplete()

  override final def emit(output: ResponseOutput): Unit = output match {
    case EntityChunk(chunk) if pendingResetContentResponse.isDefined =>
      if (!chunk.isLastChunk) throw new ParsingException("A 205 response must not contain content")
    case MessageEnd =>
      pendingResetContentResponse.foreach(super.emit)
      pendingResetContentResponse = None
      contextForCurrentResponse = None
      super.emit(output)
    case EntityStreamError(info) if pendingResetContentResponse.isDefined =>
      pendingResetContentResponse = None
      super.emit(MessageStartError(StatusCodes.BadRequest, info))
    case _: MessageStartError =>
      pendingResetContentResponse = None
      super.emit(output)
    case _ => super.emit(output)
  }

  override protected def parseMessage(input: ByteString, offset: Int): StateResult =
    if (contextForCurrentResponse.isDefined) {
      var cursor = parseProtocol(input, offset)
      if (byteAt(input, cursor) == SPACE_BYTE) {
        cursor = parseStatus(input, cursor + 1)
        parseHeaderLines(input, cursor)
      } else onBadProtocol(input.drop(cursor))
    } else if (expectationRejected) {
      // The head of the request has announced an entity that was withheld. The server can take whatever follows on this
      // connection for that entity (RFC 9110 section 10.1.1), so do not ask for another request.
      setCompletionHandling(CompletionOk)
      terminate()
    } else {
      emit(NeedNextRequestMethod)
      continue(input, offset)(startNewMessage)
    }

  override final def onBadProtocol(input: ByteString) =
    throw new ParsingException(
      "The server-side protocol or HTTP version is not supported",
      s"start of response: [${LogByteStringTools.printByteString(input.take(16), 16, addPrefix = false, indent = "")}]")

  private def parseStatus(input: ByteString, cursor: Int): Int = {
    def badStatusCode() = throw new ParsingException("Illegal response status code")
    def badStatusCodeSpecific(code: Int) = throw new ParsingException("Illegal response status code: " + code)

    def parseStatusCode(reasonStartIdx: Int = -1, reasonEndIdx: Int = -1): Unit = {
      def intValue(offset: Int): Int = {
        val c = byteChar(input, cursor + offset)
        if (CharacterClasses.DIGIT(c)) c - '0' else badStatusCode()
      }
      val code = intValue(0) * 100 + intValue(1) * 10 + intValue(2)
      statusCode = code match {
        case 200  => StatusCodes.OK
        case code => StatusCodes.getForKey(code) match {
            case Some(x) => x
            case None    => customStatusCodes(code).getOrElse {
                // RFC 9110 section 15: give an unrecognized status code the default behavior of its class,
                // while preserving the numeric code. See RFC 9112 section 4 for the status line syntax.
                try {
                  // RFC 9112 section 4: a client SHOULD ignore the reason-phrase content. Drop characters that a
                  // status model can't carry (controls other than HTAB, and DEL) instead of failing the response.
                  val reason = asciiString(input, reasonStartIdx, reasonEndIdx)
                    .filter(c => c == '\t' || (c >= ' ' && c != '\u007f'))
                  if (code < 600) StatusCodes.custom(code, reason)
                  // RFC 9110 section 15: process a response with an invalid status code as if it had a 5xx status
                  // code. A code below 100 is not kept, since the model can't render it with three digits.
                  else StatusCodes.custom(code, reason, defaultMessage = "", isSuccess = false, allowsEntity = true)
                } catch {
                  case NonFatal(_) => badStatusCodeSpecific(code)
                }
              }
          }
      }
    }

    def isLF(idx: Int) = byteAt(input, idx) == LF_BYTE
    def isCRLF(idx: Int) = byteAt(input, idx) == CR_BYTE && isLF(idx + 1)
    def isNewLine(idx: Int) = isLF(idx) || isCRLF(idx)

    def skipNewLine(idx: Int) = {
      if (isCRLF(idx)) idx + 2
      else if (isLF(idx))
        if (settings.strictLineParsing) throw new ParsingException("Illegal line end in status line, CRLF is required")
        else idx + 1
      else idx
    }

    if (byteAt(input, cursor + 3) == SPACE_BYTE) {
      val startIdx = cursor + 4
      @tailrec def scanNewLineIdx(idx: Int): Int =
        if (idx - startIdx <= maxResponseReasonLength)
          if (isNewLine(idx)) idx
          else scanNewLineIdx(idx + 1)
        else throw new ParsingException("Response reason phrase exceeds the configured limit of " +
          maxResponseReasonLength + " characters")
      val newLineIdx = scanNewLineIdx(startIdx)
      parseStatusCode(startIdx, newLineIdx)
      skipNewLine(newLineIdx)
    } else if (isNewLine(cursor + 3)) {
      parseStatusCode()
      // Status format with no reason phrase and no trailing space accepted, diverging from the spec
      // See https://github.com/apache/pekko-http/pull/989
      skipNewLine(cursor + 3)
    } else badStatusCode()
  }

  def handleInformationalResponses: Boolean = true

  protected def ignoreBodylessInformationalResponse(status: StatusCode, protocol: HttpProtocol): Boolean = false

  // HTTP/1 response body framing: https://www.rfc-editor.org/rfc/rfc9112.html#section-6.3
  protected final def parseEntity(headers: List[HttpHeader], protocol: HttpProtocol, input: ByteString, bodyStart: Int,
      clh: Option[`Content-Length`], cth: Option[`Content-Type`], isChunked: Boolean,
      expect100continue: Boolean, hostHeaderPresent: Boolean, closeAfterResponseCompletion: Boolean,
      sslSession: SSLSession): StateResult = {

    def emitResponseStart(
        createEntity: EntityCreator[ResponseOutput, ResponseEntity],
        headers: List[HttpHeader] = headers,
        defer: Boolean = false) = {

      val attributes: Map[AttributeKey[?], Any] =
        if (settings.includeSslSessionAttribute) Map(AttributeKeys.sslSession -> SslSessionInfo(sslSession))
        else Map.empty

      val close =
        contextForCurrentResponse.get.oneHundredContinueTrigger match {
          case None                                  => closeAfterResponseCompletion
          case Some(trigger) if statusCode.isSuccess =>
            trigger.trySuccess(())
            closeAfterResponseCompletion
          case Some(trigger) =>
            trigger.tryFailure(OneHundredContinueError)
            expectationRejected = true
            true
        }
      val start = ResponseStart(statusCode, protocol, attributes, headers, createEntity, close)
      start.requestEntityProgress = contextForCurrentResponse.get.requestEntityProgress
      if (defer) pendingResetContentResponse = Some(start)
      else emit(start)
    }

    def finishEmptyResponse() = {
      emitResponseStart(emptyEntity(cth))
      setCompletionHandling(HttpMessageParser.CompletionOk)
      emit(MessageEnd)
      startNewMessage(input, bodyStart)
    }

    val code = statusCode.intValue

    // RFC 9110 sections 15.2 and 15.2.1: classify interim responses by their numeric status,
    // before applying any custom entity policy. Keep the response context for the final response.
    if (code >= 100 && code < 200) {
      if (handleInformationalResponses) {
        // RFC 9110 section 15.2.2: no final response follows a 101, the next bytes belong to another protocol.
        if (statusCode == StatusCodes.SwitchingProtocols)
          return failMessageStart(
            "Received a 101 Switching Protocols response, which is only supported with the client-side WebSocket API")
        if (statusCode == StatusCodes.Continue)
          contextForCurrentResponse.get.oneHundredContinueTrigger.foreach(_.trySuccess(()))
        // no entity is being received while waiting for the final response
        setCompletionHandling(CompletionOk)
        return startNextMessage(input, bodyStart)
      }
      // A specialized upgrade parser can opt in to selected interim responses without accepting body framing.
      if (clh.isEmpty && !isChunked && ignoreBodylessInformationalResponse(statusCode, protocol))
        return Trampoline(_ => startNewMessage(input, bodyStart))
    }
    if (statusCode == StatusCodes.ResetContent &&
      contextForCurrentResponse.get.requestMethod != HttpMethods.HEAD &&
      contextForCurrentResponse.get.requestMethod != HttpMethods.CONNECT) {
      // A 205 forbids content, but unlike 204 it still uses HTTP/1 message framing (RFC 9112, 6.3).
      // Keep its public entity known-empty. An empty chunked body is consumed before the response is published.
      // Without Content-Length or Transfer-Encoding it is strictly close-delimited, but since it can't carry content
      // it is delivered immediately, as before, so a server that keeps the connection open doesn't stall the client.
      if (isChunked) {
        if (clh.isEmpty) {
          emitResponseStart(emptyEntity(cth), defer = true)
          parseChunk(input, bodyStart, closeAfterResponseCompletion, totalBytesRead = 0L)
        } else failMessageStart("A chunked response must not contain a Content-Length header")
      } else clh match {
        case Some(`Content-Length`(0)) => finishEmptyResponse()
        case Some(_)                   => failMessageStart("A 205 response must not contain content")
        case None                      => finishEmptyResponse()
      }
    } else if (statusCode.allowsEntity) {
      contextForCurrentResponse.get.requestMethod match {
        case HttpMethods.HEAD => clh match {
            case Some(`Content-Length`(contentLength)) if contentLength > 0 =>
              emitResponseStart {
                StrictEntityCreator(HttpEntity.Default(contentType(cth), contentLength, Source.empty))
              }
              setCompletionHandling(HttpMessageParser.CompletionOk)
              emit(MessageEnd)
              startNewMessage(input, bodyStart)
            case _ => finishEmptyResponse()
          }
        // RFC 9112 section 6.3: only a 2xx response to CONNECT switches to a tunnel right after the header section,
        // whatever Content-Length or Transfer-Encoding it carries. Any other response is framed as usual.
        case HttpMethods.CONNECT if code >= 200 && code < 300 =>
          finishEmptyResponse()
        case _ =>
          if (!isChunked) {
            clh match {
              case Some(`Content-Length`(contentLength)) =>
                if (contentLength == 0) finishEmptyResponse()
                else if (contentLength <= input.size - bodyStart) {
                  val cl = contentLength.toInt
                  emitResponseStart(strictEntity(cth, input, bodyStart, cl))
                  setCompletionHandling(HttpMessageParser.CompletionOk)
                  emit(MessageEnd)
                  startNewMessage(input, bodyStart + cl)
                } else {
                  emitResponseStart(defaultEntity(cth, contentLength))
                  parseFixedLengthBody(contentLength, closeAfterResponseCompletion)(input, bodyStart)
                }
              case None =>
                emitResponseStart {
                  StreamedEntityCreator { entityParts =>
                    val data = entityParts.collect { case EntityPart(bytes) => bytes }
                    HttpEntity.CloseDelimited(contentType(cth), data)
                  }
                }
                setCompletionHandling(HttpMessageParser.CompletionOk)
                parseToCloseBody(input, bodyStart, totalBytesRead = 0)
            }
          } else {
            if (clh.isEmpty) {
              emitResponseStart(chunkedEntity(cth), headers)
              parseChunk(input, bodyStart, closeAfterResponseCompletion, totalBytesRead = 0L)
            } else failMessageStart("A chunked response must not contain a Content-Length header")
          }
      }
    } else finishEmptyResponse()
  }

  private def parseToCloseBody(input: ByteString, bodyStart: Int, totalBytesRead: Long): StateResult = {
    val newTotalBytes = totalBytesRead + math.max(0, input.length - bodyStart)
    if (input.length > bodyStart)
      emit(EntityPart(input.drop(bodyStart).compact))
    continue(parseToCloseBody(_, _, newTotalBytes))
  }
}

private[http] object HttpResponseParser {

  /**
   * @param requestMethod the request's HTTP method
   * @param oneHundredContinueTrigger if the request contains an `Expect: 100-continue` header this option contains
   *                                  a promise whose completion either triggers the sending of the (suspended)
   *                                  request entity or the closing of the connection (for error completion)
   * @param requestEntityProgress passed on with the [[ParserOutput.ResponseStart]], can be `null`
   */
  private[http] final case class ResponseContext(
      requestMethod: HttpMethod,
      oneHundredContinueTrigger: Option[Promise[Unit]],
      requestEntityProgress: RequestEntityProgress = null)

  private[http] object OneHundredContinueError
      extends RuntimeException("Received error response for request with `Expect: 100-continue` header")
      with NoStackTrace
}
