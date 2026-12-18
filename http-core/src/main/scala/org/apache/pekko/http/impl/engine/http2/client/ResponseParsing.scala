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

package org.apache.pekko.http.impl.engine.http2
package client

import javax.net.ssl.SSLSession

import scala.annotation.tailrec
import scala.collection.immutable.VectorBuilder

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.impl.engine.http2.FrameEvent.ParsedHeadersFrame
import pekko.http.impl.engine.http2.Http2Compliance.Http2ProtocolException
import pekko.http.impl.engine.http2.Http2ResponseStatus
import pekko.http.impl.engine.http2.RequestParsing._
import pekko.http.impl.engine.parsing.HttpHeaderParser
import pekko.http.impl.engine.server.HttpAttributes
import pekko.http.impl.util._
import pekko.http.scaladsl.model
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.{ `Content-Type`, `Tls-Session-Info` }
import pekko.http.scaladsl.settings.ParserSettings
import pekko.stream.Attributes
import pekko.util.{ ByteString, OptionVal }

@InternalApi
private[http2] object ResponseParsing {
  private object HeadRequest
  private val headRequestKey = AttributeKey[HeadRequest.type]("pekko.http.internal.http2.head-request")

  def expectHeadResponse(stream: Http2SubStream): Http2SubStream =
    stream.withCorrelationAttributes(stream.correlationAttributes.updated(headRequestKey, HeadRequest))

  def parseResponse(httpHeaderParser: HttpHeaderParser, settings: ParserSettings, attributes: Attributes)
      : Http2SubStream => HttpResponse =
    parseResponse(httpHeaderParser, settings, attributes, exposeZeroLengthResponseTrailers = false)

  def parseResponse(
      httpHeaderParser: HttpHeaderParser,
      settings: ParserSettings,
      attributes: Attributes,
      exposeZeroLengthResponseTrailers: Boolean): Http2SubStream => HttpResponse = { subStream =>
    val tlsSessionInfoHeader: Option[`Tls-Session-Info`] =
      if (settings.includeTlsSessionInfoHeader) {
        attributes.get[HttpAttributes.TLSSessionInfo].map(sslSessionInfo =>
          model.headers.`Tls-Session-Info`(sslSessionInfo.session))
      } else None

    val sslSessionAttribute: Option[SSLSession] =
      if (settings.includeSslSessionAttribute)
        attributes.get[HttpAttributes.TLSSessionInfo].map(_.session)
      else
        None

    @tailrec
    def rec(
        remainingHeaders: Seq[(String, AnyRef)],
        status: StatusCode = null,
        contentType: OptionVal[ContentType] = OptionVal.None,
        contentLength: Long = -1,
        seenRegularHeader: Boolean = false,
        headers: VectorBuilder[HttpHeader] = new VectorBuilder[HttpHeader]): HttpResponse =
      if (remainingHeaders.isEmpty) {
        // Required response status: https://www.rfc-editor.org/rfc/rfc9113.html#section-8.3.2
        checkRequiredPseudoHeader(":status", status)

        if (status == StatusCodes.SwitchingProtocols)
          malformedResponse("HTTP/2 does not support the 101 status code")
        if (Http2ResponseStatus.isInformational(status.intValue) && subStream.initialHeaders.endStream)
          malformedResponse("Informational responses must not end the stream")

        val correlationAttributes = subStream.correlationAttributes
        val isHeadResponse = correlationAttributes.contains(headRequestKey)
        val entity =
          if (exposeZeroLengthResponseTrailers && contentLength == 0 && subStream.hasEntity &&
            status.allowsEntity && !isHeadResponse)
            subStream.createResponseEntityWithTrailers(contentType)
          // The stream handling checks the DATA of a response against its content-length, except for a response to
          // HEAD, whose content-length describes the content a GET would have received (RFC 9110 section 8.6).
          else subStream.createEntity(contentLength, contentType, settings.maxContentLength,
            contentLengthEnforced = !isHeadResponse)

        // user access to tls session info
        if (tlsSessionInfoHeader.isDefined) headers += tlsSessionInfoHeader.get

        val response = HttpResponse(
          status = status,
          headers = headers.result(),
          entity = entity,
          HttpProtocols.`HTTP/2.0`).withAttributes(
          if (isHeadResponse) correlationAttributes - headRequestKey else correlationAttributes)
        sslSessionAttribute match {
          case Some(sslSession) => response.addAttribute(AttributeKeys.sslSession, SslSessionInfo(sslSession))
          case None             => response
        }

      } else remainingHeaders.head match {
        case (":status", statusCodeValue: String) =>
          checkUniquePseudoHeader(":status", status)
          checkNoRegularHeadersBeforePseudoHeader(":status", seenRegularHeader)
          val resolved = Http2ResponseStatus.resolve(statusCodeValue, settings.customStatusCodes)
            .getOrElse(malformedResponse("The :status pseudo-header must contain three ASCII digits and be in 100–599"))
          rec(remainingHeaders.tail, resolved, contentType, contentLength, seenRegularHeader, headers)

        case ("content-type", contentTypeValue: ContentType) =>
          if (contentType.isEmpty)
            rec(remainingHeaders.tail, status, OptionVal.Some(contentTypeValue), contentLength,
              seenRegularHeader = true, headers)
          else
            malformedResponse("HTTP message must not contain more than one content-type header")

        case ("content-type", ct: String) =>
          if (contentType.isEmpty) {
            val contentTypeValue =
              ContentType.parse(ct).getOrElse(malformedResponse(s"Invalid content-type: '$ct'"))
            rec(remainingHeaders.tail, status, OptionVal.Some(contentTypeValue), contentLength,
              seenRegularHeader = true, headers)
          } else malformedResponse("HTTP message must not contain more than one content-type header")

        case ("content-length", length: String) =>
          if (contentLength == -1) {
            val contentLengthValue = RequestParsing.parseContentLength(length)
            if (contentLengthValue < 0)
              malformedResponse(s"content-length must be a non-negative number of at most ${Long.MaxValue}")
            rec(remainingHeaders.tail, status, contentType, contentLengthValue, seenRegularHeader = true, headers)
          } else malformedResponse("HTTP message must not contain more than one content-length header")

        case (name, _) if name.startsWith(':') =>
          malformedResponse(s"Unexpected pseudo-header '$name' in response")

        // Only a request may have a TE field: https://www.rfc-editor.org/rfc/rfc9113.html#section-8.2.2
        case ("te", _) =>
          malformedResponse("header field 'te' must not be used in a response")

        case (_, httpHeader: HttpHeader) =>
          rec(remainingHeaders.tail, status, contentType, contentLength, seenRegularHeader = true,
            headers += httpHeader)

        case (name, value: String) =>
          val httpHeader = parseHeaderPair(httpHeaderParser, name, value)
          validateHeader(httpHeader)
          rec(remainingHeaders.tail, status, contentType, contentLength, seenRegularHeader = true,
            headers += httpHeader)
      }

    subStream.initialHeaders.headerParseErrorDetails match {
      // a field HeaderDecompression rejected leaves no headers behind, which would otherwise be reported as a
      // missing ':status' rather than as what was wrong
      case Some(info) => malformedResponse(info.summary)
      case None       => rec(subStream.initialHeaders.keyValuePairs)
    }
  }

  /**
   * Parses a `103 Early Hints` response for an `EarlyHintsObserver`: all fields in the order in which they were
   * received, except for `:status` and `content-length`. It is validated like any other response, so this throws for
   * the same responses as `parseResponse`.
   */
  def parseEarlyHints(httpHeaderParser: HttpHeaderParser, settings: ParserSettings)
      : ParsedHeadersFrame => Seq[HttpHeader] = {
    // Without the attributes of the connection there is no local TLS metadata among the headers.
    val parse = parseResponse(httpHeaderParser, settings, Attributes.none)
    frame => {
      val response = parse(Http2SubStream(frame, OptionVal.None, Left(ByteString.empty), Map.empty))
      // The model keeps the content-type in the entity. All other regular fields are in the headers, in their order.
      val received = frame.keyValuePairs.iterator.map(_._1).filterNot(name =>
        name.startsWith(':') || name == "content-length")
      val index = received.indexOf("content-type")
      if (index < 0) response.headers
      else response.headers.patch(index, `Content-Type`(response.entity.contentType) :: Nil, 0)
    }
  }

  private def malformedResponse(msg: String): Nothing =
    throw new Http2ProtocolException(s"Malformed response: $msg")
}
