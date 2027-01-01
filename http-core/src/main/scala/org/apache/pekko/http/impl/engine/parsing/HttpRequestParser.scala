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
import java.nio.charset.StandardCharsets
import javax.net.ssl.SSLSession

import scala.annotation.{ switch, tailrec }

import org.parboiled2.ParserInput

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.IllegalRequestContext
import ParserOutput._
import pekko.http.impl.engine.server.{ Http1Upgrade, HttpAttributes }
import pekko.http.impl.engine.ws.{ Handshake, UpgradeToWebSocketLowLevel }
import pekko.http.impl.model.parser.{ CharacterClasses, UriParser }
import pekko.http.impl.util.ByteStringParserInput
import pekko.http.impl.util.HttpConstants._
import pekko.http.scaladsl.model.StatusCodes._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.model.{ ParsingException => _, _ }
import pekko.http.scaladsl.settings.{ ParserSettings, WebSocketSettings }
import pekko.stream.TLSProtocol.SessionBytes
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }
import pekko.stream.{ Attributes, FlowShape, Inlet, Outlet }
import pekko.util.ByteString
import pekko.util.OptionVal

/**
 * INTERNAL API
 */
@InternalApi
private[http] final class HttpRequestParser(
    settings: ParserSettings,
    websocketSettings: WebSocketSettings,
    rawRequestUriHeader: Boolean,
    headerParser: HttpHeaderParser)
    extends GraphStage[FlowShape[SessionBytes, RequestOutput]] { self =>

  import settings._

  val in = Inlet[SessionBytes]("HttpRequestParser.in")
  val out = Outlet[RequestOutput]("HttpRequestParser.out")

  val shape = FlowShape.of(in, out)

  override protected def initialAttributes: Attributes = Attributes.name("HttpRequestParser")

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with HttpMessageParser[RequestOutput] with InHandler with OutHandler {

      import HttpMessageParser._

      override val settings = self.settings
      override val headerParser = self.headerParser.createShallowCopy()
      override val isResponseParser = false

      private var method: HttpMethod = null
      private var uri: Uri = null
      private var uriBytes: ByteString = null
      // whether `protocol` of the underlying parser belongs to the message currently being parsed
      private var protocolParsed: Boolean = false
      private var explicitHttp10Close = false

      override protected def onExplicitHttp10Close(): Unit = explicitHttp10Close = true

      // The server is still sending the response when the last request has been read, and the client is still
      // connected and reading it. Completing here would report that the client is gone, and would cancel the
      // connection's input, which starts the `linger-timeout` that cuts the response off. So read on until the
      // client closes the connection, as after a last request whose entity is strict.
      override protected def endOfLastMessage(): StateResult = ignoreRemainingInput()

      private val upgradeRegistration = inheritedAttributes.get[Http1Upgrade.Registration]
      private var awaitingUpgradeDecision = false
      private var pendingUpgradeBoundary: Http1Upgrade.Boundary = null
      private var resumedInput = ByteString.empty
      private lazy val resolveUpgrade = getAsyncCallback[Http1Upgrade.ParserDecision] {
        case Http1Upgrade.SwitchCommitted =>
          pendingUpgradeBoundary = null
          completeStage()
        case Http1Upgrade.ContinueHttp(bytes) =>
          pendingUpgradeBoundary = null
          awaitingUpgradeDecision = false
          resumedInput = bytes
          if (isAvailable(out)) onPull()
          else if (bytes.isEmpty && isClosed(in)) finishInput()
      }

      override def onPush(): Unit = handleParserOutput(parseSessionBytes(grab(in)))

      override def onPull(): Unit =
        if (resumedInput.nonEmpty) {
          val bytes = resumedInput
          resumedInput = ByteString.empty
          // No more SessionBytes were pulled since this remainder; the parser still has its original session.
          handleParserOutput(parseBytes(bytes))
        } else handleParserOutput(doPull())

      override def onUpstreamFinish(): Unit = {
        if (pendingUpgradeBoundary ne null) pendingUpgradeBoundary.markUpstreamClosed()
        // Wait for the decision even after EOF so a declined offer can return already-read data to HTTP.
        if (!awaitingUpgradeDecision && resumedInput.isEmpty) finishInput()
      }

      private def finishInput(): Unit =
        if (super.shouldComplete()) completeStage()
        else if (isAvailable(out)) handleParserOutput(doPull())

      setHandlers(in, out, this)

      private def handleParserOutput(output: RequestOutput): Unit = output match {
        case StreamEnd    => completeStage()
        case NeedMoreData =>
          if (!awaitingUpgradeDecision) {
            if (isClosed(in)) finishInput()
            else pull(in)
          }
        case x => push(out, x)
      }

      override def parseMessage(input: ByteString, offset: Int): StateResult =
        if (offset < input.length) {
          // the fields below are reused for every message on a connection, forget what the previous
          // one left behind so that a failure cannot report values belonging to another request
          method = null
          uri = null
          uriBytes = null
          protocolParsed = false
          explicitHttp10Close = false
          val requestLineStart = skipEmptyLine(input, offset)
          if (requestLineStart == input.length) {
            // Nothing but an empty line has been read. A connection that is closed now ends between two requests.
            // The empty line is kept, so that it is still the only one that is skipped when the request line follows.
            setCompletionHandling(CompletionOk)
            continue(input, offset)(startNewMessage)
          } else {
            var cursor = parseMethod(input, requestLineStart)
            cursor = parseRequestTarget(input, cursor)
            cursor = parseProtocol(input, cursor)
            protocolParsed = true
            if (byteAt(input, cursor) == CR_BYTE && byteAt(input, cursor + 1) == LF_BYTE)
              parseHeaderLines(input, cursor + 2)
            else if (byteAt(input, cursor) == LF_BYTE)
              if (settings.strictLineParsing) failMessageStart("Illegal line end in request line, CRLF is required")
              else parseHeaderLines(input, cursor + 1)
            else onBadProtocol(input.drop(cursor))
          }
        } else
          // Without HTTP pipelining it's likely that buffer is exhausted after reading one message,
          // so we check above explicitly if we are done and stop work here without running into NotEnoughDataException
          // when continuing to parse.
          continue(startNewMessage)

      /**
       * RFC 9112 section 2.2: a server should ignore at least one empty line received prior to the request line, as
       * some clients send an extra CRLF after the body of the request before it. Exactly one is ignored here. A bare
       * LF is taken for the empty line only where it is accepted as a line end.
       *
       * @return the index after the empty line at `offset`, or `offset` if there is none
       */
      private def skipEmptyLine(input: ByteString, offset: Int): Int =
        input(offset) match {
          case CR_BYTE => if (byteAt(input, offset + 1) == LF_BYTE) offset + 2 else offset
          case LF_BYTE => if (settings.strictLineParsing) offset else offset + 1
          case _       => offset
        }

      /**
       * The request target is the one part of the request line that can be long. While it is incomplete, all that the
       * next read can change is that the target ends or becomes too long, so it is not read again before that.
       */
      override protected def continueStartLine(input: ByteString, offset: Int): StateResult = {
        val methodEnd = input.indexOf(SPACE_BYTE, offset)
        if (methodEnd > offset && !endsRequestTarget(input, methodEnd + 1))
          continueUnless(input, offset)((length, _, more) =>
            length + more.length <= maxUriLength && !endsRequestTarget(more, 0))(startNewMessage)
        else super.continueStartLine(input, offset)
      }

      /** Whether a character that ends the request target is in `input`, at `from` or after it */
      @tailrec private def endsRequestTarget(input: ByteString, from: Int): Boolean =
        from < input.length &&
        (CharacterClasses.WSPCRLF(byteChar(input, from)) || endsRequestTarget(input, from + 1))

      def parseMethod(input: ByteString, cursor: Int): Int = {
        @tailrec def parseCustomMethod(ix: Int = 0, sb: JStringBuilder = new JStringBuilder(16)): Int =
          if (ix < maxMethodLength) {
            byteChar(input, cursor + ix) match {
              case ' ' =>
                customMethods(sb.toString) match {
                  case Some(m) =>
                    method = m
                    cursor + ix + 1
                  case None =>
                    throw new ParsingException(NotImplemented, ErrorInfo("Unsupported HTTP method", sb.toString))
                }
              case c => parseCustomMethod(ix + 1, sb.append(c))
            }
          } else
            throw new ParsingException(
              BadRequest,
              ErrorInfo("Unsupported HTTP method",
                s"HTTP method too long (started with '${sb.toString}')$remoteAddressStr. " +
                "Increase `pekko.http.server.parsing.max-method-length` to support HTTP methods with more characters."))

        @tailrec def parseMethod(meth: HttpMethod, ix: Int = 1): Int =
          if (ix == meth.value.length)
            if (byteAt(input, cursor + ix) == SPACE_BYTE) {
              method = meth
              cursor + ix + 1
            } else parseCustomMethod()
          else if (byteChar(input, cursor + ix) == meth.value.charAt(ix)) parseMethod(meth, ix + 1)
          else parseCustomMethod()

        import HttpMethods._
        (byteChar(input, cursor): @switch) match {
          case 'G' => parseMethod(GET)
          case 'P' => byteChar(input, cursor + 1) match {
              case 'O' => parseMethod(POST, 2)
              case 'U' => parseMethod(PUT, 2)
              case 'A' => parseMethod(PATCH, 2)
              case _   => parseCustomMethod()
            }
          case 'D'  => parseMethod(DELETE)
          case 'H'  => parseMethod(HEAD)
          case 'O'  => parseMethod(OPTIONS)
          case 'Q'  => parseMethod(QUERY)
          case 'T'  => parseMethod(TRACE)
          case 'C'  => parseMethod(CONNECT)
          case 0x16 =>
            throw new ParsingException(
              BadRequest,
              ErrorInfo(
                "Unsupported HTTP method",
                s"The HTTP method started with 0x16 rather than any known HTTP method$remoteAddressStr. " +
                "Perhaps this was an HTTPS request sent to an HTTP endpoint?"))
          case _ => parseCustomMethod()
        }
      }

      val uriParser = new UriParser(null: ParserInput, uriParsingMode = uriParsingMode)

      def parseRequestTarget(input: ByteString, cursor: Int): Int = {
        val uriStart = cursor
        val uriEndLimit = cursor + maxUriLength

        @tailrec def findUriEnd(ix: Int = cursor): Int =
          if (ix == input.length) throw NotEnoughDataException
          else if (CharacterClasses.WSPCRLF(input(ix).toChar)) ix
          else if (ix < uriEndLimit) findUriEnd(ix + 1)
          else throw new ParsingException(
            UriTooLong,
            s"URI length exceeds the configured limit of $maxUriLength characters$remoteAddressStr")

        val uriEnd = findUriEnd()
        // A CR or LF here ends the request line before any HTTP version. Skipping it as if it were the SP separator
        // would read `GET /<LF>HTTP/1.1` as one request line where another hop may see a line without a version.
        val separator = input(uriEnd)
        if (separator == CR_BYTE || separator == LF_BYTE) onBadProtocol(input.drop(uriEnd))
        try {
          uriBytes = input.slice(uriStart, uriEnd)
          // RFC 9112 section 3: every form of the request-target has at least one character. The URI parser would
          // read an empty target as an empty authority, which the server turns into the root path.
          if (uriEnd == uriStart)
            throw new ParsingException(
              BadRequest,
              ErrorInfo("Illegal request-target", "The request-target must not be empty"))
          // RFC 9112 section 3.2.4: the asterisk-form is only used for a server-wide OPTIONS request. The URI parser
          // would read the asterisk as the authority-form of another method.
          val isAsteriskForm = uriEnd - uriStart == 1 && input(uriStart) == '*'
          if (isAsteriskForm && method != HttpMethods.OPTIONS)
            throw new ParsingException(
              BadRequest,
              ErrorInfo("Illegal request-target", "The asterisk-form is only allowed for OPTIONS requests"))
          uriParser.reset(new ByteStringParserInput(uriBytes))
          uri = uriParser.parseHttpRequestTarget()
          // RFC 9112 section 3.2.3: the authority-form is only used for CONNECT. The origin-form and an absolute-form
          // with an authority have a slash. The URI parser reads `host` as an authority and `host:80` as a scheme.
          if (method != HttpMethods.CONNECT && uriBytes.indexOf('/'.toByte) < 0 && !isAsteriskForm)
            throw new ParsingException(
              BadRequest,
              ErrorInfo("Illegal request-target", "The authority-form is only allowed for CONNECT requests"))
        } catch {
          case IllegalUriException(info) => throw new ParsingException(BadRequest, info)
        }
        uriEnd + 1
      }

      override def onBadProtocol(input: ByteString): Nothing = throw new ParsingException(HttpVersionNotSupported, "")

      // https://www.rfc-editor.org/rfc/rfc9112.html#section-6.3
      override def parseEntity(headers: List[HttpHeader], protocol: HttpProtocol, input: ByteString, bodyStart: Int,
          clh: Option[`Content-Length`], cth: Option[`Content-Type`], isChunked: Boolean,
          expect100continue: Boolean, hostHeaderPresent: Boolean, closeAfterResponseCompletion: Boolean,
          sslSession: SSLSession): StateResult =
        if (!hostHeaderPresent && protocol != HttpProtocols.`HTTP/1.0`)
          failMessageStart("Request is missing required `Host` header")
        else if (method == HttpMethods.QUERY && cth.forall(_.contentType == ContentTypes.NoContentType))
          failMessageStart("QUERY request requires a valid Content-Type header")
        else {
          // RFC 9110 section 10.1.1: ignore the expectation on HTTP/1.0, without dropping the parsed header.
          val continueExpectationActive = expect100continue && protocol == HttpProtocols.`HTTP/1.1`

          def emitRequestStart(
              createEntity: EntityCreator[RequestOutput, RequestEntity],
              headers: List[HttpHeader] = headers,
              upgradeBoundary: Option[Http1Upgrade.Boundary] = None) = {
            val allHeaders0 =
              if (rawRequestUriHeader)
                `Raw-Request-URI`(uriBytes.decodeString(HttpCharsets.`US-ASCII`.nioCharset)) :: headers
              else headers

            val attributes0: Map[AttributeKey[?], Any] =
              if (settings.includeSslSessionAttribute) Map(AttributeKeys.sslSession -> SslSessionInfo(sslSession))
              else Map.empty
            val attributes =
              if (explicitHttp10Close) attributes0.updated(ExplicitHttp10Close, ())
              else attributes0

            val requestAttributes = upgradeBoundary match {
              case Some(boundary) => attributes.updated(Http1Upgrade.boundaryKey, boundary)
              case None           => attributes
            }

            val requestStart =
              if (method == HttpMethods.GET) {
                // RFC 6455 section 4.2.1: the opening handshake is "an HTTP/1.1 or higher GET request".
                // The connection is closed after the response to a request with the close option, so it would not go on
                // as a WebSocket. RFC 9110 section 7.8 allows a server to ignore the Upgrade header field.
                val websocketUpgrade: OptionVal[UpgradeToWebSocketLowLevel] =
                  if (protocol == HttpProtocols.`HTTP/1.1` && !closeAfterResponseCompletion)
                    Handshake.Server.websocketUpgrade(headers, hostHeaderPresent, websocketSettings, headerParser.log)
                  else OptionVal.None
                websocketUpgrade match {
                  case OptionVal.Some(upgrade) =>
                    RequestStart(method, uri, protocol, attributes.updated(AttributeKeys.webSocketUpgrade, upgrade),
                      upgrade :: allHeaders0, createEntity, continueExpectationActive, closeAfterResponseCompletion)
                  case OptionVal.None =>
                    RequestStart(method, uri, protocol, attributes, allHeaders0, createEntity,
                      continueExpectationActive, closeAfterResponseCompletion)
                }
              } else {
                // RFC 9112 sections 3.2.4 and 3.3: the asterisk target carries no authority, path or query.
                // Keep the original uriBytes for optional raw request target capture.
                val targetUri =
                  if (method == HttpMethods.OPTIONS && protocol == HttpProtocols.`HTTP/1.1` &&
                    uriBytes.length == 1 && uriBytes(0) == '*'.toByte) Uri.Empty
                  else uri
                RequestStart(method, targetUri, protocol, requestAttributes, allHeaders0, createEntity,
                  continueExpectationActive, closeAfterResponseCompletion)
              }

            requestStart.rawRequestTarget = Some(uriBytes)
            emit(requestStart)
          }

          // RFC 9112 section 9.6: a server must not process any further requests on a connection after it has received a
          // request with the close option. An HTTP/1.0 request that merely does not ask for keep-alive is not meant
          // here, the application can still keep the connection open after it.
          def isLastRequest =
            closeAfterResponseCompletion && (protocol == HttpProtocols.`HTTP/1.1` || explicitHttp10Close)

          if (!isChunked) {
            val contentLength = clh match {
              case Some(`Content-Length`(len)) => len
              case None                        => 0
            }
            if (contentLength == 0) {
              val upgradeBoundary =
                if (upgradeRegistration.isDefined && method == HttpMethods.OPTIONS &&
                  protocol == HttpProtocols.`HTTP/1.1` && !continueExpectationActive && !closeAfterResponseCompletion)
                  upgradeRegistration.flatMap(_.select(headers)).map { selected =>
                    val boundary = new Http1Upgrade.Boundary(selected, input.drop(bodyStart), resolveUpgrade.invoke)
                    if (isClosed(in)) boundary.markUpstreamClosed()
                    pendingUpgradeBoundary = boundary
                    boundary
                  }
                else None
              emitRequestStart(emptyEntity(cth), upgradeBoundary = upgradeBoundary)
              setCompletionHandling(HttpMessageParser.CompletionOk)
              if (upgradeBoundary.isDefined) {
                // An offer is never selected for a request that closes the connection.
                awaitingUpgradeDecision = true
                continue(startNewMessage)
              } else if (isLastRequest) ignoreRemainingInput()
              else startNextMessage(input, bodyStart)
            } else if (!method.isEntityAccepted) {
              failMessageStart(UnprocessableContent, s"${method.name} requests must not have an entity")
            } else if (contentLength <= input.size - bodyStart) {
              val cl = contentLength.toInt
              emitRequestStart(strictEntity(cth, input, bodyStart, cl))
              setCompletionHandling(HttpMessageParser.CompletionOk)
              if (isLastRequest) ignoreRemainingInput()
              else startNextMessage(input, bodyStart + cl)
            } else {
              emitRequestStart(defaultEntity(cth, contentLength))
              parseFixedLengthBody(contentLength, isLastRequest)(input, bodyStart)
            }
          } else {
            if (!method.isEntityAccepted) {
              failMessageStart(UnprocessableContent, s"${method.name} requests must not have an entity")
            } else {
              if (clh.isEmpty) {
                emitRequestStart(chunkedEntity(cth), headers)
                parseChunk(input, bodyStart, isLastRequest, totalBytesRead = 0L)
              } else failMessageStart("A chunked request must not contain a Content-Length header")
            }
          }
        }

      override protected def illegalRequestContext: IllegalRequestContext =
        IllegalRequestContext(
          Option(method),
          Option.unless(uriBytes eq null)(uriBytes.decodeString(StandardCharsets.US_ASCII)),
          Option.when(protocolParsed)(currentProtocol))

      private def remoteAddressStr: String =
        inheritedAttributes.get[HttpAttributes.RemoteAddress].map(_.address) match {
          case Some(addr) => s" from ${addr.getHostString}:${addr.getPort}"
          case None       => ""
        }
    }

  override def toString: String = "HttpRequestParser"
}
