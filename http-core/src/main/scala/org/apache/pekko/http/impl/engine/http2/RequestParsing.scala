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

package org.apache.pekko.http.impl.engine.http2

import java.nio.charset.StandardCharsets
import javax.net.ssl.SSLSession

import scala.annotation.tailrec
import scala.collection.immutable.VectorBuilder
import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.impl.engine.http2.hpack.Http2HeaderParsing.UnregisteredMethod
import pekko.http.impl.engine.parsing.{ HttpHeaderParser, ParserOutput }
import pekko.http.impl.engine.server.HttpAttributes
import pekko.http.impl.engine.ws.Handshake
import pekko.http.scaladsl.model
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.`Tls-Session-Info`
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.Attributes
import pekko.util.ByteString
import pekko.util.OptionVal

/**
 * INTERNAL API
 */
@InternalApi
private[http2] object RequestParsing {

  sealed trait ParseRequestResult
  final case class OkRequest(request: HttpRequest) extends ParseRequestResult
  final case class BadRequest(info: ErrorInfo, streamId: Int) extends ParseRequestResult
  final case class MethodNotImplemented(streamId: Int, entity: RequestEntity) extends ParseRequestResult

  /**
   * A request that is well-formed but is answered with `status` without being passed to the application. Nothing
   * else reads `entity`, so whoever answers the request has to drain it.
   */
  final case class RefusedRequest(status: StatusCode, info: ErrorInfo, streamId: Int, entity: RequestEntity)
      extends ParseRequestResult

  def parseRequest(httpHeaderParser: HttpHeaderParser, serverSettings: ServerSettings, streamAttributes: Attributes)
      : Http2SubStream => ParseRequestResult = {

    val remoteAddressAttribute: Option[RemoteAddress] =
      if (serverSettings.remoteAddressAttribute) {
        streamAttributes.get[HttpAttributes.RemoteAddress].map(remote => RemoteAddress(remote.address))
      } else None

    val tlsSessionInfoHeader: Option[`Tls-Session-Info`] =
      if (serverSettings.parserSettings.includeTlsSessionInfoHeader) {
        streamAttributes.get[HttpAttributes.TLSSessionInfo].map(sslSessionInfo =>
          model.headers.`Tls-Session-Info`(sslSessionInfo.session))
      } else None

    val sslSessionAttribute: Option[SSLSession] =
      if (serverSettings.parserSettings.includeSslSessionAttribute)
        streamAttributes.get[HttpAttributes.TLSSessionInfo].map(_.session)
      else
        None

    val baseAttributes = {
      var map = Map.empty[AttributeKey[?], Any]
      map = sslSessionAttribute match {
        case Some(sslSession) => map.updated(AttributeKeys.sslSession, SslSessionInfo(sslSession))
        case None             => map
      }
      map = remoteAddressAttribute match {
        case Some(remoteAddress) => map.updated(AttributeKeys.remoteAddress, remoteAddress)
        case None                => map
      }
      map
    }

    { subStream =>
      // `hostHeaders` holds all the `host` headers of the request, most recent first, including raw ones whose value
      // did not parse. They are also in `headers`, at their original position. `rec` collects them while it traverses
      // the header block, so that they can be compared with `:authority` here without scanning all the headers a
      // second time.
      def createRequest(
          method: AnyRef,
          scheme: String,
          authority: Uri.Authority,
          pathAndRawQuery: (Uri.Path, Option[String]),
          contentType: OptionVal[ContentType],
          contentLength: Long,
          cookies: StringBuilder,
          headers: VectorBuilder[HttpHeader],
          hostHeaders: List[HttpHeader],
          protocol: String): ParseRequestResult = {
        // CONNECT is not supported, as with HTTP/1.1. Refuse it on its own stream, the connection stays usable. It has
        // an ':authority' but no ':scheme' and ':path': https://www.rfc-editor.org/rfc/rfc9113.html#section-8.5
        // Only with a ':protocol' it is an extended CONNECT request, which is handled below.
        if (method == HttpMethods.CONNECT && (protocol eq null)) {
          if ((authority eq null) || (scheme ne null) || (pathAndRawQuery ne null))
            parseError("A CONNECT request must have an ':authority' pseudo-header, but no ':scheme' and ':path'",
              ":method")
          return RefusedRequest(
            StatusCodes.BadRequest,
            ErrorInfo("CONNECT requests are not supported"),
            subStream.streamId,
            subStream.createEntity(contentLength, contentType))
        }

        // Required for ordinary requests: https://www.rfc-editor.org/rfc/rfc9113.html#section-8.3.1
        checkRequiredPseudoHeader(":scheme", scheme)
        checkRequiredPseudoHeader(":method", method)
        checkRequiredPseudoHeader(":path", pathAndRawQuery)

        // The extended CONNECT method: https://www.rfc-editor.org/rfc/rfc8441.html#section-4
        if (protocol ne null) {
          checkRequiredPseudoHeader(":authority", authority)
          if (method != HttpMethods.CONNECT)
            parseError("The ':protocol' pseudo-header is only allowed in a CONNECT request", ":protocol")
          // What follows is not the content of the request but the data of the protocol, which has no length.
          if (contentLength >= 0)
            parseError("A CONNECT request must not have a content-length header", "content-length")
          if (!protocol.equalsIgnoreCase("websocket"))
            return RefusedRequest(
              StatusCodes.NotImplemented,
              ErrorInfo("The protocol of the CONNECT request is not supported"),
              subStream.streamId,
              subStream.createEntity(contentLength, contentType))
        }

        // A `:path` longer than `max-uri-length` was not parsed. It is only looked at here, once the whole header
        // list went through the pseudo-header checks above and in `rec`: those are connection errors and stay so.
        if (pathAndRawQuery eq hpack.Http2HeaderParsing.PathAndQuery.TooLong)
          // the status and the message of the HTTP/1.1 request parser
          return RefusedRequest(
            StatusCodes.UriTooLong,
            ErrorInfo(
              s"URI length exceeds the configured limit of ${serverSettings.parserSettings.maxUriLength} characters"),
            subStream.streamId,
            subStream.createEntity(contentLength, contentType))

        // RFC 10008 sections 2 and 2.1: check before entity construction can supply a fallback type.
        if (method == HttpMethods.QUERY && contentType.isEmpty)
          parseError("QUERY request requires a valid Content-Type header")

        if (cookies != null) {
          // Compress 'cookie' headers if present
          headers += parseHeaderPair(httpHeaderParser, "cookie", cookies.toString)
        }

        if (tlsSessionInfoHeader.isDefined) headers += tlsSessionInfoHeader.get

        val effectiveAuthority: Uri.Authority =
          if (authority ne null) {
            // A `host` header must identify the same entity as `:authority`:
            // https://www.rfc-editor.org/rfc/rfc9113.html#section-8.3.1
            if (hostHeaders.nonEmpty && !authority.isEmpty) checkHostMatchesAuthority(scheme, authority, hostHeaders)
            authority
          } else authorityWithoutPseudoHeader(scheme, hostHeaders)

        val (path, rawQueryString) = pathAndRawQuery
        val asterisk = path match {
          case Uri.Path.Segment("*", Uri.Path.Empty) => true
          case _                                     => false
        }
        def targetUri: Uri = {
          if (asterisk) {
            if (method != HttpMethods.OPTIONS)
              parseError("An asterisk request target is only supported for OPTIONS", ":path")
            if (!serverSettings.http2Settings.acceptAsteriskOptions)
              parseError("Server-wide OPTIONS is disabled", ":path")
          }
          Uri(scheme, effectiveAuthority, if (asterisk) Uri.Path.Empty else path, rawQueryString)
        }

        method match {
          case UnregisteredMethod =>
            // No request is created or dispatched, but still apply the request model's URI checks.
            HttpRequest.verifyUri(targetUri)
            MethodNotImplemented(subStream.streamId, subStream.createEntity(contentLength, contentType))
          case supported: HttpMethod =>
            val entity =
              // The model allows no entity for CONNECT. The DATA of the stream is only available through the upgrade.
              if (protocol ne null) subStream.createEntity(0, contentType)
              else
                subStream.createEntity(contentLength, contentType, serverSettings.parserSettings.maxContentLength,
                  contentLengthEnforced = true)

            // mirrors HttpServerBluePrint's ControllerStage for HTTP/1.1: the handler sees a GET, while the substream
            // handling in Http2StreamHandling still knows the request was a HEAD and strips the response body
            val rewriteHead = supported == HttpMethods.HEAD && serverSettings.transparentHeadRequests
            val effectiveMethod = if (rewriteHead) HttpMethods.GET else supported
            val uri = targetUri
            val streamAttributes = baseAttributes.updated(Http2.streamId, subStream.streamId)
            // Keep the raw target out of headers: the client uses Raw-Request-URI to override normal rendering.
            val withAsterisk =
              if (asterisk) streamAttributes.updated(AttributeKeys.asteriskRequestTarget, "*") else streamAttributes
            val attributes =
              if (rewriteHead) withAsterisk.updated(ParserOutput.TranslatedHeadRequest, ()) else withAsterisk
            val requestHeaders = headers.result()
            val withUpgrade =
              if (protocol eq null) attributes
              else
                Handshake.Server.http2WebsocketUpgrade(requestHeaders,
                  subStream.createEntity(-1, OptionVal.None).dataBytes, serverSettings.websocketSettings,
                  httpHeaderParser.log) match {
                  case OptionVal.Some(upgrade) => attributes.updated(AttributeKeys.webSocketUpgrade, upgrade)
                  case _                       => attributes
                }

            OkRequest(new HttpRequest(effectiveMethod, uri, requestHeaders, withUpgrade, entity,
              HttpProtocols.`HTTP/2.0`))
          case _ => throw new IllegalStateException("Expected a parsed HTTP/2 method")
        }
      }

      @tailrec
      def rec(
          incomingHeaders: IndexedSeq[(String, AnyRef)],
          offset: Int,
          method: AnyRef = null,
          scheme: String = null,
          authority: Uri.Authority = null,
          pathAndRawQuery: (Uri.Path, Option[String]) = null,
          contentType: OptionVal[ContentType] = OptionVal.None,
          contentLength: Long = -1,
          cookies: StringBuilder = null,
          seenRegularHeader: Boolean = false,
          headers: VectorBuilder[HttpHeader] = new VectorBuilder[HttpHeader],
          hostHeaders: List[HttpHeader] = Nil,
          protocol: String = null): ParseRequestResult =
        if (offset == incomingHeaders.size)
          createRequest(method, scheme, authority, pathAndRawQuery, contentType, contentLength, cookies, headers,
            hostHeaders, protocol)
        else {
          import hpack.Http2HeaderParsing._
          val (name, value) = incomingHeaders(offset)
          name match {
            case ":scheme" =>
              checkUniquePseudoHeader(":scheme", scheme)
              checkNoRegularHeadersBeforePseudoHeader(":scheme", seenRegularHeader)
              rec(incomingHeaders, offset + 1, method, Scheme.get(value), authority, pathAndRawQuery, contentType,
                contentLength, cookies, seenRegularHeader, headers, hostHeaders, protocol)

            case ":method" =>
              checkUniquePseudoHeader(":method", method)
              checkNoRegularHeadersBeforePseudoHeader(":method", seenRegularHeader)

              rec(incomingHeaders, offset + 1, value, scheme, authority, pathAndRawQuery, contentType,
                contentLength, cookies, seenRegularHeader, headers, hostHeaders, protocol)

            case ":path" =>
              checkUniquePseudoHeader(":path", pathAndRawQuery)
              checkNoRegularHeadersBeforePseudoHeader(":path", seenRegularHeader)
              rec(incomingHeaders, offset + 1, method, scheme, authority, PathAndQuery.get(value), contentType,
                contentLength, cookies, seenRegularHeader, headers, hostHeaders, protocol)

            case ":authority" =>
              checkUniquePseudoHeader(":authority", authority)
              checkNoRegularHeadersBeforePseudoHeader(":authority", seenRegularHeader)

              rec(incomingHeaders, offset + 1, method, scheme, Authority.get(value), pathAndRawQuery, contentType,
                contentLength, cookies, seenRegularHeader, headers, hostHeaders, protocol)

            case ":protocol" if serverSettings.http2Settings.acceptWebSockets =>
              checkUniquePseudoHeader(":protocol", protocol)
              checkNoRegularHeadersBeforePseudoHeader(":protocol", seenRegularHeader)
              rec(incomingHeaders, offset + 1, method, scheme, authority, pathAndRawQuery, contentType,
                contentLength, cookies, seenRegularHeader, headers, hostHeaders, value.asInstanceOf[String])

            case "content-type" =>
              if (contentType.isEmpty)
                rec(incomingHeaders, offset + 1, method, scheme, authority, pathAndRawQuery,
                  OptionVal.Some(ContentType.get(value)), contentLength, cookies, true, headers, hostHeaders, protocol)
              else
                parseError("HTTP message must not contain more than one content-type header", "content-type")

            case ":status" =>
              protocolError("Pseudo-header ':status' is for responses only; it cannot appear in a request")

            case name if name.startsWith(":") =>
              protocolError(s"Unexpected pseudo-header '$name' in request")

            case "content-length" =>
              if (contentLength == -1) {
                val contentLengthValue = parseContentLength(ContentLength.get(value))
                if (contentLengthValue < 0)
                  parseError(
                    s"content-length must be a non-negative number of at most ${Long.MaxValue}", "content-length")
                rec(incomingHeaders, offset + 1, method, scheme, authority, pathAndRawQuery, contentType,
                  contentLengthValue, cookies, true, headers, hostHeaders, protocol)
              } else parseError("HTTP message must not contain more than one content-length header", "content-length")

            case "cookie" =>
              // Recombine Cookie fields: https://www.rfc-editor.org/rfc/rfc9113.html#section-8.2.3
              val cookiesBuilder = if (cookies == null) {
                new StringBuilder
              } else {
                cookies.append("; ") // Append octets as required by the spec
              }
              cookiesBuilder.append(Cookie.get(value))
              rec(incomingHeaders, offset + 1, method, scheme, authority, pathAndRawQuery, contentType, contentLength,
                cookiesBuilder, true, headers, hostHeaders, protocol)

            case "host" =>
              val header = OtherHeader.get(value)
              rec(incomingHeaders, offset + 1, method, scheme, authority, pathAndRawQuery, contentType, contentLength,
                cookies, true, headers += header, header :: hostHeaders, protocol)

            case _ =>
              rec(incomingHeaders, offset + 1, method, scheme, authority, pathAndRawQuery, contentType, contentLength,
                cookies, true, headers += OtherHeader.get(value), hostHeaders, protocol)
          }
        }

      try {
        subStream.initialHeaders.headerParseErrorDetails match {
          case Some(details) =>
            // header errors already found in decompression
            BadRequest(details, subStream.streamId)
          case None =>
            val incomingHeaders = subStream.initialHeaders.keyValuePairs.toIndexedSeq
            if (incomingHeaders.size > serverSettings.parserSettings.maxHeaderCount)
              parseError(
                s"HTTP message contains more than the configured limit of ${serverSettings.parserSettings.maxHeaderCount} headers")
            else rec(incomingHeaders, 0)
        }
      } catch {
        case bre: ParsingException => BadRequest(bre.info, subStream.streamId)
        // Both paths validate the URI: construction for known methods, verifyUri for unknown methods.
        case ex: IllegalUriException => BadRequest(ex.info, subStream.streamId)
      }
    }
  }

  private[http2] def parseHeaderPair(httpHeaderParser: HttpHeaderParser, name: String, value: String): HttpHeader = {
    // FIXME: later modify by adding HttpHeaderParser.parseHttp2Header that would use (name, value) pair directly
    //        or use a separate, simpler, parser for Http2
    // The odd-looking 'x' below is a by-product of how current parser and HTTP/1.1 work.
    // Without '\r\n\x' (x being any additional byte) parsing will fail. See HttpHeaderParserSpec for examples.
    // HPACK decodes string literals as ISO-8859-1, one char per octet, so encoding the line as ISO-8859-1 again hands
    // the parser the octets that were on the wire. It then decodes UTF-8 in a value exactly as it does for HTTP/1.1.
    // Encoding as UTF-8 here would encode each octet above 0x7F as a char of its own, so a UTF-8 value such as "café"
    // came out as "cafÃ©".
    val concHeaderLine = name + ": " + value + "\r\nx"
    try {
      httpHeaderParser.parseHttp2HeaderLine(ByteString(concHeaderLine, StandardCharsets.ISO_8859_1))
      httpHeaderParser.resultHeader
    } catch {
      // the HTTP/1.1 parser reports a malformed field with its own, internal exception type, which nothing on the
      // HTTP/2 side catches: left alone it fails the decompression stage and with it the whole connection. Rethrow
      // it as the model exception `HeaderDecompression` turns into a 400 for the one stream.
      case e: pekko.http.impl.engine.parsing.ParsingException => throw new ParsingException(e.info)
    }
  }

  /**
   * Parses a `content-length` value, which is `1*DIGIT` (RFC 9110 section 8.6), and returns -1 if it is anything else
   * or does not fit a `Long`. Both the request parser and the stream handling, which accounts the received DATA
   * against the declared length, use it, so that every length the parser accepts is also accounted for.
   */
  private[http2] def parseContentLength(value: String): Long = {
    @tailrec def rec(ix: Int, result: Long): Long =
      if (ix == value.length) result
      else {
        val digit = value.charAt(ix) - '0'
        if (digit < 0 || digit > 9 || result > (Long.MaxValue - digit) / 10) -1L
        else rec(ix + 1, result * 10 + digit)
      }
    if (value.isEmpty) -1L else rec(0, 0L)
  }

  /**
   * RFC 9113 section 8.3.1: a server should treat a request as malformed if it has a `Host` header that identifies
   * a different entity than `:authority`. The request URI is built from `:authority`, so without this check the
   * application could see one authority in `request.uri` and another in the `Host` header. Host names are compared
   * ignoring case and IP addresses by their bytes, so two spellings of one IPv6 address match. Ports are compared after
   * dropping the default port of the scheme, so `example.com:443` and `example.com` match for `https`.
   *
   * A `Host` value with an empty port, such as `example.com:` or `[::1]:`, is allowed by RFC 9110 section 7.2 with
   * the port grammar of RFC 3986 section 3.2.3, and means the same as no port. The modeled `Host` parser reads it
   * as a host without a port.
   */
  private[http2] def checkHostMatchesAuthority(
      scheme: String, authority: Uri.Authority, hostHeaders: List[HttpHeader]): Unit =
    checkHostMatches(scheme, authority, hostHeaders, "'host' header does not match the ':authority' pseudo-header")

  private def checkHostMatches(
      scheme: String, authority: Uri.Authority, hostHeaders: List[HttpHeader], mismatchSummary: String): Unit = {
    val authorityPort = Uri.normalizePort(authority.port, scheme)
    def matches(host: Uri.Host, port: Int): Boolean =
      host.equalsIgnoreCase(authority.host) && Uri.normalizePort(port, scheme) == authorityPort
    def mismatch(): Nothing = parseError(mismatchSummary, "host")

    hostHeaders.foreach {
      case model.headers.Host(host, port) =>
        if (!matches(host, port)) mismatch()
      // `host` is always modelled, so a raw header means its value did not parse and cannot be shown to match.
      case _ => mismatch()
    }
  }

  /**
   * The authority of a request that has no `:authority` pseudo-header. A recipient must not use the `Host` header to
   * determine the target URI if `:authority` is present (RFC 9113 section 8.3.1); without it, a `Host` header is the
   * only authority information of the request (RFC 9110 section 7.2), as in a request that an intermediary
   * translated from HTTP/1.1. The first `Host` header is used then, as for an HTTP/1.1 request with an origin-form
   * target. Further `Host` headers have to name the same host and port.
   *
   * A request with neither `:authority` nor a non-empty `Host` header has an empty authority.
   *
   * @param hostHeaders the `host` headers of the request, most recent first
   */
  private[http2] def authorityWithoutPseudoHeader(scheme: String, hostHeaders: List[HttpHeader]): Uri.Authority =
    if (hostHeaders.isEmpty) Uri.Authority.Empty
    else {
      val fromHost = hostHeaders.last match {
        case model.headers.Host(host, port) => Uri.Authority(host, port)
        // `host` is always modelled, so a raw header means its value did not parse.
        case _ => parseError("'host' header is not a valid host and port", "host")
      }

      if (hostHeaders.tail.nonEmpty)
        checkHostMatches(scheme, fromHost, hostHeaders, "'host' headers do not name the same host and port")
      fromHost
    }

  private[http2] def checkRequiredPseudoHeader(name: String, value: AnyRef): Unit =
    if (value eq null) protocolError(s"Mandatory pseudo-header '$name' missing")
  private[http2] def checkUniquePseudoHeader(name: String, value: AnyRef): Unit =
    if (value ne null) protocolError(s"Pseudo-header '$name' must not occur more than once")
  private[http2] def checkNoRegularHeadersBeforePseudoHeader(name: String, seenRegularHeader: Boolean): Unit =
    if (seenRegularHeader) protocolError(s"Pseudo-header field '$name' must not appear after a regular header")
  // Connection-specific fields and TE: https://www.rfc-editor.org/rfc/rfc9113.html#section-8.2.2
  private[http2] def validateHeader(httpHeader: HttpHeader) = httpHeader.lowercaseName match {
    case "connection" =>
      protocolError("Header 'Connection' must not be used with HTTP/2")
    case "transfer-encoding" =>
      protocolError("Header 'Transfer-Encoding' must not be used with HTTP/2")
    // The other connection-specific fields of section 8.2.2 make the message malformed as well. They are reported
    // as a malformed field of the one stream, like the field checks in `HeaderDecompression`, which also decodes
    // responses and trailers: the message does not say "request", and a trailer section is still a stream error.
    case name @ ("keep-alive" | "proxy-connection" | "upgrade") =>
      throw new ParsingException(
        ErrorInfo(s"header field '$name' is connection-specific and must not be used with HTTP/2")
          .withErrorHeaderName(name)) with NoStackTrace
    case "te" =>
      if (httpHeader.value.compareToIgnoreCase("trailers") != 0)
        protocolError(s"Header 'TE' must not contain value other than 'trailers', value was '${httpHeader.value}")
    case _ => // ok
  }

  // parse errors lead to BadRequest response while Protocol
  private[http2] def protocolError(summary: String): Nothing =
    throw new Http2Compliance.Http2ProtocolException(s"Malformed request: $summary")

  private[http2] def parseError(summary: String, headerName: String): Nothing =
    throw new ParsingException(ErrorInfo(s"Malformed request: $summary").withErrorHeaderName(headerName))
      with NoStackTrace

  private def parseError(summary: String): Nothing =
    throw new ParsingException(ErrorInfo(s"Malformed request: $summary")) with NoStackTrace

}
