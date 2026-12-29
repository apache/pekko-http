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

import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets

import FrameEvent._

import org.apache.pekko
import pekko.http.impl.engine.http2.hpack.HeaderDecompression
import pekko.http.impl.engine.parsing.HttpHeaderParser
import pekko.http.impl.engine.http2.Http2Compliance.Http2ProtocolException
import pekko.http.impl.engine.http2.RequestParsing.ParseRequestResult
import pekko.http.impl.engine.server.HttpAttributes
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.{
  Accept,
  `Cache-Control`,
  CacheDirectives,
  Cookie,
  Host,
  `Raw-Request-URI`,
  RawHeader
}
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.Attributes
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.util.{ ByteString, OptionVal }

import org.scalatest.{ Inside, Inspectors }
import org.scalatest.exceptions.TestFailedException

class RequestParsingSpec extends PekkoSpecWithMaterializer with Inside with Inspectors {
  "RequestParsing" should {

    /** Helper to test parsing */
    def parse(
        keyValuePairs: Seq[(String, String)],
        data: Source[ByteString, Any],
        attributes: Attributes,
        uriParsingMode: Uri.ParsingMode,
        settings: ServerSettings,
        onIllegalHeader: Option[ErrorInfo => Unit] = None): RequestParsing.ParseRequestResult = {
      val (serverSettings, parserSettings) = {
        val ps = settings.parserSettings.withUriParsingMode(uriParsingMode)
        (settings.withParserSettings(ps), ps)
      }
      val headerParser = onIllegalHeader.fold(HttpHeaderParser(parserSettings, log)) { handler =>
        HttpHeaderParser.prime(HttpHeaderParser.unprimed(parserSettings, log, handler))
      }

      val encoder = new HPackEncodingSupport {}
      val frame =
        HeadersFrame(1, data == Source.empty, endHeaders = true, encoder.encodeHeaderPairs(keyValuePairs), None)

      val parseRequest: Http2SubStream => ParseRequestResult = RequestParsing.parseRequest(headerParser, serverSettings,
        attributes)

      Source.single(frame)
        .via(new HeaderDecompression(
          headerParser, parserSettings, serverSettings.http2Settings.maxHeaderListSize,
          acceptUnregisteredRequestMethods = true))
        .map { // emulate demux
          case headers: ParsedHeadersFrame =>
            Http2SubStream(
              initialHeaders = headers,
              trailingHeaders = OptionVal.None,
              data = Right(data),
              correlationAttributes = Map.empty)
        }
        .map(parseRequest)
        .runWith(Sink.head)
        .futureValue
    }

    def parseExpectOk(
        keyValuePairs: Seq[(String, String)],
        data: Source[ByteString, Any] = Source.empty,
        attributes: Attributes = Attributes(),
        uriParsingMode: Uri.ParsingMode = Uri.ParsingMode.Relaxed,
        settings: ServerSettings = ServerSettings(system),
        onIllegalHeader: Option[ErrorInfo => Unit] = None): HttpRequest =
      parse(keyValuePairs, data, attributes, uriParsingMode, settings, onIllegalHeader) match {
        case RequestParsing.OkRequest(req)                => req
        case RequestParsing.BadRequest(info, _)           => fail(s"Failed parsing request: $info")
        case RequestParsing.MethodNotImplemented(_, _)    => fail("Request method is not implemented")
        case RequestParsing.RefusedRequest(_, info, _, _) => fail(s"Request was refused: $info")
      }

    def parseExpectError(
        keyValuePairs: Seq[(String, String)],
        data: Source[ByteString, Any] = Source.empty,
        attributes: Attributes = Attributes(),
        uriParsingMode: Uri.ParsingMode = Uri.ParsingMode.Relaxed,
        settings: ServerSettings = ServerSettings(system)): ErrorInfo =
      parse(keyValuePairs, data, attributes, uriParsingMode, settings) match {
        case RequestParsing.OkRequest(req)                => fail("Unexpectedly succeeded parsing request")
        case RequestParsing.BadRequest(info, _)           => info
        case RequestParsing.MethodNotImplemented(_, _)    => fail("Expected a parse error, not an unregistered method")
        case RequestParsing.RefusedRequest(_, info, _, _) => fail(s"Request was refused instead of rejected: $info")
      }

    def parseExpectProtocolError(
        keyValuePairs: Seq[(String, String)],
        data: Source[ByteString, Any] = Source.empty,
        attributes: Attributes = Attributes(),
        uriParsingMode: Uri.ParsingMode = Uri.ParsingMode.Relaxed,
        settings: ServerSettings = ServerSettings(system)): Http2ProtocolException =
      try {
        parse(keyValuePairs, data, attributes, uriParsingMode, settings)
        fail("expected parsing to throw")
      } catch {
        case futureValueEx: TestFailedException if futureValueEx.getCause.isInstanceOf[Http2ProtocolException] =>
          futureValueEx.getCause.asInstanceOf[Http2ProtocolException]
      }

    "apply max-uri-length to the ':path' pseudo-header" should {
      val settings = ServerSettings(system).mapParserSettings(_.withMaxUriLength(16))
      def parseWithPath(path: String): RequestParsing.ParseRequestResult =
        parse(Vector(":method" -> "GET", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> path),
          Source.empty, Attributes(), Uri.ParsingMode.Relaxed, settings)
      def expectUriTooLong(result: RequestParsing.ParseRequestResult) =
        result match {
          case RequestParsing.RefusedRequest(status, info, _, _) =>
            status shouldBe StatusCodes.UriTooLong
            info.summary shouldBe "URI length exceeds the configured limit of 16 characters"
          case other => fail(s"Expected the request to be refused but got $other")
        }

      "accept a ':path' as long as the limit" in {
        parseWithPath("/" + "a" * 15) match {
          case RequestParsing.OkRequest(request) => request.uri.path.toString shouldBe "/" + "a" * 15
          case other                             => fail(s"Expected the request to be accepted but got $other")
        }
      }
      "refuse a ':path' longer than the limit" in {
        expectUriTooLong(parseWithPath("/" + "a" * 16))
      }
      "count the query of a ':path' against the limit" in {
        expectUriTooLong(parseWithPath("/a?" + "b" * 14))
      }
      "refuse a ':path' longer than the limit that could not be parsed as a path" in {
        // the value is not handed to the URI parser, so what is reported is its length
        expectUriTooLong(parseWithPath("/" + "%" * 16))
      }

      // ':path: /index.html' is an entry of the HPACK static table, which is shared by all connections and servers
      // of the JVM, and the decoder keeps the parsed value of an entry with it. Neither may what one server made of
      // the entry decide what a server with another limit makes of it.
      "apply the limit of each server to a ':path' from the HPACK static table" in {
        val lowLimit = ServerSettings(system).mapParserSettings(_.withMaxUriLength(5))
        def parseIndexHtml(settings: ServerSettings): RequestParsing.ParseRequestResult =
          parse(Vector(":method" -> "GET", ":scheme" -> "https", ":authority" -> "example.com",
            ":path" -> "/index.html"),
            Source.empty, Attributes(), Uri.ParsingMode.Relaxed, settings)
        def expectRefused(result: RequestParsing.ParseRequestResult) =
          result match {
            case RequestParsing.RefusedRequest(status, info, _, _) =>
              status shouldBe StatusCodes.UriTooLong
              info.summary shouldBe "URI length exceeds the configured limit of 5 characters"
            case other => fail(s"Expected the request to be refused but got $other")
          }
        def expectAccepted(result: RequestParsing.ParseRequestResult) =
          result match {
            case RequestParsing.OkRequest(request) => request.uri.path.toString shouldBe "/index.html"
            case other                             => fail(s"Expected the request to be accepted but got $other")
          }

        expectRefused(parseIndexHtml(lowLimit))
        // not refused because the server with the low limit saw the entry first
        expectAccepted(parseIndexHtml(ServerSettings(system)))
        // not accepted because the server with the default limit parsed the entry before
        expectRefused(parseIndexHtml(lowLimit))
        expectAccepted(parseIndexHtml(ServerSettings(system)))
      }

      // RFC 9113 section 8.3 and 8.3.1: these stay connection errors, the over-long ':path' does not turn them
      // into a 414 on the stream
      val tooLong = ":path" -> ("/" + "a" * 16)
      def expectProtocolError(headers: (String, String)*): String =
        parseExpectProtocolError(headers.toVector, settings = settings).getMessage
      "still fail the connection for a second ':path'" in {
        expectProtocolError(":method" -> "GET", ":scheme" -> "https", tooLong, tooLong) shouldBe
        "Malformed request: Pseudo-header ':path' must not occur more than once"
        expectProtocolError(":method" -> "GET", ":scheme" -> "https", ":path" -> "/", tooLong) shouldBe
        "Malformed request: Pseudo-header ':path' must not occur more than once"
      }
      "still fail the connection for a ':path' after a regular header" in {
        expectProtocolError(":method" -> "GET", ":scheme" -> "https", "x-a" -> "b", tooLong) shouldBe
        "Malformed request: Pseudo-header field ':path' must not appear after a regular header"
      }
      "still fail the connection for a pseudo-header that follows the ':path' and is not allowed" in {
        expectProtocolError(":method" -> "GET", ":scheme" -> "https", tooLong, ":method" -> "GET") shouldBe
        "Malformed request: Pseudo-header ':method' must not occur more than once"
        expectProtocolError(":method" -> "GET", ":scheme" -> "https", tooLong, ":status" -> "200") shouldBe
        "Malformed request: Pseudo-header ':status' is for responses only; it cannot appear in a request"
        expectProtocolError(":method" -> "GET", ":scheme" -> "https", tooLong, ":foo" -> "bar") shouldBe
        "Malformed request: Unexpected pseudo-header ':foo' in request"
      }
      "still fail the connection for a missing mandatory pseudo-header" in {
        expectProtocolError(":scheme" -> "https", tooLong) shouldBe
        "Malformed request: Mandatory pseudo-header ':method' missing"
        expectProtocolError(":method" -> "GET", tooLong) shouldBe
        "Malformed request: Mandatory pseudo-header ':scheme' missing"
      }
    }

    "count each field name once against the local decompressed header budget" in {
      val fields = Vector("x-request-correlation" -> "abc-123", "x-request-label" -> "primary")
      val headerPairs =
        Vector(":method" -> "GET", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/") ++ fields
      // This is the local name-plus-value limit, not the advertised HTTP/2 field section size.
      val fieldBytes = headerPairs.map { case (name, value) => name.length + value.length }.sum
      val settings = ServerSettings(system).mapHttp2Settings(_.withMaxHeaderListSize(fieldBytes))

      val request = parseExpectOk(headerPairs, settings = settings)
      request.uri shouldBe Uri("https://example.com/")
      val decodedFields = request.headers.filter(_.lowercaseName.startsWith("x-request-"))
      decodedFields.map(header => header.lowercaseName -> header.value) shouldBe fields
    }

    "accept a header value with whitespace inside it, or an empty value" in {
      val request = parseExpectOk(Vector(":method" -> "GET", ":scheme" -> "https", ":path" -> "/", "x-a" -> "a b",
        "x-b" -> ""))
      (request.headers.map(h => h.lowercaseName -> h.value) should contain).allOf("x-a" -> "a b", "x-b" -> "")
    }

    "preserve repeated Accept-Language field value order" in {
      import scala.jdk.CollectionConverters._

      val request = parseExpectOk(Vector(
        ":method" -> "GET",
        ":scheme" -> "https",
        ":path" -> "/",
        "accept-language" -> "da",
        "x-example-marker" -> "kept",
        "accept-language" -> "en"))
      val expected = Seq("da", "en")
      request.headers[headers.`Accept-Language`].map(_.value) shouldBe expected
      request.header("x-example-marker").map(_.value) shouldBe Some("kept")

      val javaRequest: pekko.http.javadsl.model.HttpRequest = request
      val javaHeaders = javaRequest.getHeaders().iterator().asScala
      javaHeaders.filter(_.is("accept-language")).map(_.value()).toVector shouldBe expected
    }

    "retain zero-directive Cache-Control before the modeled field without warning" in {
      for (value <- Seq("", ",", ", ,")) {
        val warnings = Vector.newBuilder[ErrorInfo]
        val request = parseExpectOk(
          Vector(
            ":method" -> "GET", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/",
            "cache-control" -> value, "cache-control" -> "max-age=60"),
          onIllegalHeader = Some(warning => { warnings += warning; () }))
        val populated = `Cache-Control`(CacheDirectives.`max-age`(60))
        request.headers.filter(_.is("cache-control")) shouldBe Seq(RawHeader("cache-control", value), populated)
        request.header[`Cache-Control`] shouldBe Some(populated)
        warnings.result() shouldBe empty
      }
    }

    "decode non-ASCII octets in a header value as the HTTP/1.1 parser does" should {
      // HPACK hands out string literals as ISO-8859-1, one char per octet, and `encodeHeaderPairs` writes each
      // char back as that octet: a pair value here is what was on the wire
      def wire(s: String): String = new String(s.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1)
      def request(extra: (String, String)*): Vector[(String, String)] =
        Vector(":method" -> "GET", ":scheme" -> "https", ":path" -> "/") ++ extra
      def headerValues(request: HttpRequest): Seq[(String, String)] =
        request.headers.map(h => h.lowercaseName -> h.value)

      "a UTF-8 value" in {
        val req = parseExpectOk(request("x-a" -> wire("café €"), "x-b" -> "b"))
        (headerValues(req) should contain).allOf("x-a" -> "café €", "x-b" -> "b")
      }
      "an octet that is not valid UTF-8, copied as one char" in {
        // 0xE9 alone is the lead byte of a 3-byte sequence: it must not take the line end with it, or the next
        // field would be lost
        val req = parseExpectOk(request("x-a" -> "café", "x-b" -> "b"))
        (headerValues(req) should contain).allOf("x-a" -> "café", "x-b" -> "b")
      }
      "an obs-text octet that cannot start a UTF-8 sequence, copied as one char" in {
        // ISO-8859-1 '°' (0xB0), 'ü' (0xFC) and 'ÿ' (0xFF): a lone continuation byte and octets that never occur in
        // UTF-8, kept as obs-text rather than rejected as illegal characters
        val req = parseExpectOk(request("x-a" -> "° ü ÿ", "x-b" -> "b"))
        (headerValues(req) should contain).allOf("x-a" -> "° ü ÿ", "x-b" -> "b")
      }
      "a 4-byte UTF-8 sequence, decoded to a surrogate pair" in {
        val req = parseExpectOk(request("x-a" -> wire("a \uD801\uDC1B b"), "x-b" -> "b"))
        (headerValues(req) should contain).allOf("x-a" -> "a \uD801\uDC1B b", "x-b" -> "b")
      }
      "UTF-8 in cookie fields, which are joined before parsing" in {
        val req = parseExpectOk(request("cookie" -> wire("a=café"), "cookie" -> wire("b=€")))
        headerValues(req) should contain("cookie" -> "a=café; b=€")
      }
    }

    "reject a malformed header field with a bad request rather than accepting or failing the connection" should {
      // RFC 9113 8.2.1: a field name or value carrying NUL, CR or LF makes the message malformed
      def request(extra: (String, String)*): Vector[(String, String)] =
        Vector(":method" -> "GET", ":scheme" -> "https", ":path" -> "/") ++ extra

      "a header value containing CR LF" in {
        // the HTTP/1.1 line parser this is handed to stops at the first CRLF it finds, so without the check the
        // request was accepted with the value silently truncated to `foo`
        val info = parseExpectError(request("x-a" -> "foo\r\nx-b: bar"))
        info.summary should include("header field value must not contain CR, LF or NUL")
      }
      "a header value containing a bare LF" in {
        val info = parseExpectError(request("x-a" -> "foo\nbar"))
        info.summary should include("header field value must not contain CR, LF or NUL")
      }
      "a header value containing NUL" in {
        val info = parseExpectError(request("x-a" -> "foo\u0000bar"))
        info.summary should include("header field value must not contain CR, LF or NUL")
      }
      "a header name containing CR LF" in {
        val info = parseExpectError(request("x-a\r\nx-b" -> "v"))
        info.summary should include("header field name must not contain CR, LF or NUL")
      }
      "a header name containing an uppercase character" in {
        // the HTTP/1.1 parser this is handed to matches names case-insensitively, so without the check the
        // request was accepted as if the name had been lowercase
        for (name <- Seq("X-A", "x-A", "Content-Type"))
          parseExpectError(request(name -> "v")).summary should ===(
            "header field name must not contain control, whitespace, uppercase or non-ASCII characters")
      }
      "a header name containing a control, whitespace or non-ASCII character" in {
        // RFC 9113 8.2.1 also excludes 0x00-0x20 and 0x7f-0xff from field names
        for (name <- Seq("x a", "x\ta", "x\u0001a", "x-a ", "x\u007fa", "x\u0080a", "x\u00ffa", "x\u00e9a"))
          parseExpectError(request(name -> "v")).summary should ===(
            "header field name must not contain control, whitespace, uppercase or non-ASCII characters")
      }
      "a header value with leading or trailing whitespace" in {
        // the HTTP/1.1 parser this is handed to trims it, so without the check the request was accepted with the
        // value silently changed
        for (value <- Seq(" v", "v ", "\tv", "v\t"))
          parseExpectError(request("x-a" -> value)).summary should ===(
            "header field value must not start or end with whitespace")
      }
      "a header value containing another control character" in {
        for (control <- Seq("\u0001", "\u000b", "\u000c")) {
          val info = parseExpectError(request("x-a" -> s"foo${control}bar"))
          info.summary should include("Illegal character")
        }
      }
      "a header value containing DEL" in {
        // RFC 9110, section 5.5: DEL (0x7F) is a control character too, it is neither VCHAR nor obs-text
        for (value <- Seq("foo\u007fbar", "\u007f")) {
          val info = parseExpectError(request("x-a" -> value))
          info.summary should include("Illegal character '\\u007f' in header value")
        }
      }
      "a header name containing ':'" in {
        // the HTTP/1.1 line parser this is handed to splits at the colon, so without the check the request was
        // accepted with a field named `x` carrying `a: v`
        val info = parseExpectError(request("x:a" -> "v"))
        info.summary should include("header field name must not contain ':'")
      }
      "a ':scheme' containing a control character or whitespace" in {
        // without validating it during decompression, `Uri.apply` threw an IllegalUriException that escaped the
        // request parsing stage and failed the whole connection
        for (scheme <- Seq("ht\u000btp", "ht\u000ctp", "ht\ttp", "ht tp", "http\u0001")) {
          val info = parseExpectError(Vector(":method" -> "GET", ":scheme" -> scheme, ":path" -> "/"))
          info.summary should include("Invalid URI scheme")
        }
      }
      "a header value longer than max-header-value-length" in {
        // the HTTP/1.1 parser reports this with its own, internal exception type, which used to escape the
        // decompression stage and fail the whole connection instead of answering the one stream
        val settings = ServerSettings(system)
        val small = settings.withParserSettings(settings.parserSettings.withMaxHeaderValueLength(16))
        val info = parseExpectError(request("x-a" -> ("v" * 17)), settings = small)
        info.summary should include("HTTP header value exceeds the configured limit of 16 characters")
      }
    }

    "follow RFC7540" should {

      // 8.1.2.1.  Pseudo-Header Fields

      // ... pseudo-header fields defined for responses MUST NOT
      // appear in requests.

      "not accept response pseudo-header fields in a request" in {
        val ex = parseExpectProtocolError(
          keyValuePairs = Vector(
            ":scheme" -> "https",
            ":method" -> "GET",
            ":path" -> "/",
            ":status" -> "200"))
        ex.getMessage should ===(
          "Malformed request: Pseudo-header ':status' is for responses only; it cannot appear in a request")
      }

      // All pseudo-header fields MUST appear in the header block before
      // regular header fields.  Any request or response that contains a
      // pseudo-header field that appears in a header block after a regular
      // header field MUST be treated as malformed...

      // The CONNECT method of RFC 9113 section 8.5 is not supported. Pinned here to show why HTTP/2 does not need the
      // CONNECT specific rule in HttpMethods.contentLengthAllowed. The extended CONNECT of RFC 8441, which is tested
      // below, does not need it either: the response that accepts a WebSocket never has a length.
      "refuse a CONNECT request" in {
        parse(Vector(":method" -> "CONNECT", ":authority" -> "www.example.com:443"), Source.empty, Attributes(),
          Uri.ParsingMode.Relaxed, ServerSettings(system)) match {
          case RequestParsing.RefusedRequest(status, info, _, _) =>
            status shouldBe StatusCodes.BadRequest
            info.summary shouldBe "CONNECT requests are not supported"
          case other => fail(s"Expected the request to be refused but got $other")
        }
      }

      "reject a CONNECT request without ':authority' or with ':scheme' or ':path'" in {
        val authority = ":authority" -> "www.example.com:443"
        for (pseudoHeaders <- Seq(
            Vector.empty,
            Vector(":scheme" -> "https", authority),
            Vector(":path" -> "/", authority),
            Vector(":scheme" -> "https", ":path" -> "/", authority)))
          parseExpectError((":method" -> "CONNECT") +: pseudoHeaders).summary should ===(
            "Malformed request: A CONNECT request must have an ':authority' pseudo-header, but no ':scheme' and ':path'")
      }

      // RFC 8441 section 4: the extended CONNECT method
      val acceptWebSockets = ServerSettings("pekko.http.server.http2.accept-websockets = on")
      val webSocketPseudoHeaders = Vector(
        ":method" -> "CONNECT",
        ":protocol" -> "websocket",
        ":scheme" -> "https",
        ":path" -> "/chat?room=1",
        ":authority" -> "www.example.com")
      val webSocketVersion = "sec-websocket-version" -> "13"

      "offer a WebSocket upgrade for an extended CONNECT request if WebSockets are accepted" in {
        for (protocol <- Seq("websocket", "WebSocket")) {
          val request = parseExpectOk(
            webSocketPseudoHeaders.updated(1, ":protocol" -> protocol) ++ Vector(
              webSocketVersion,
              "sec-websocket-protocol" -> "chat, superchat",
              "sec-websocket-protocol" -> "v2",
              "origin" -> "https://www.example.com"),
            data = Source.maybe, settings = acceptWebSockets)

          request.method shouldBe HttpMethods.CONNECT
          request.uri shouldBe Uri("https://www.example.com/chat?room=1")
          request.protocol shouldBe HttpProtocols.`HTTP/2.0`
          request.headers.map(_.lowercaseName) shouldBe
          Seq("sec-websocket-version", "sec-websocket-protocol", "sec-websocket-protocol", "origin")
          request.entity shouldBe HttpEntity.Empty
          request.attribute(AttributeKeys.webSocketUpgrade).get.requestedProtocols shouldBe
          Seq("chat", "superchat", "v2")
        }
      }

      "not offer a WebSocket upgrade for an extended CONNECT request without a supported Sec-WebSocket-Version" in {
        for (version <- Seq(Vector.empty, Vector("sec-websocket-version" -> "8"))) {
          val request =
            parseExpectOk(webSocketPseudoHeaders ++ version, data = Source.maybe, settings = acceptWebSockets)
          request.method shouldBe HttpMethods.CONNECT
          request.attribute(AttributeKeys.webSocketUpgrade) shouldBe None
        }
      }

      "refuse an extended CONNECT request for another protocol" in {
        parse(webSocketPseudoHeaders.updated(1, ":protocol" -> "connect-udp") :+ webSocketVersion, Source.maybe,
          Attributes(), Uri.ParsingMode.Relaxed, acceptWebSockets) match {
          case RequestParsing.RefusedRequest(status, info, _, _) =>
            status shouldBe StatusCodes.NotImplemented
            info.summary shouldBe "The protocol of the CONNECT request is not supported"
          case other => fail(s"Expected the request to be refused but got $other")
        }
      }

      "reject a malformed extended CONNECT request" in {
        def protocolError(headers: Vector[(String, String)]): String =
          parseExpectProtocolError(headers, data = Source.maybe, settings = acceptWebSockets).getMessage

        for (name <- Seq(":scheme", ":path", ":authority"))
          protocolError(webSocketPseudoHeaders.filterNot(_._1 == name) :+ webSocketVersion) shouldBe
          s"Malformed request: Mandatory pseudo-header '$name' missing"

        protocolError(webSocketPseudoHeaders ++ Vector(":protocol" -> "websocket", webSocketVersion)) shouldBe
        "Malformed request: Pseudo-header ':protocol' must not occur more than once"

        protocolError(webSocketPseudoHeaders.patch(1, Nil, 1) ++
          Vector(webSocketVersion, ":protocol" -> "websocket")) shouldBe
        "Malformed request: Pseudo-header field ':protocol' must not appear after a regular header"

        for (method <- Seq("GET", "POST", "FOO"))
          parseExpectError(webSocketPseudoHeaders.updated(0, ":method" -> method) :+ webSocketVersion,
            data = Source.maybe, settings = acceptWebSockets).summary shouldBe
          "Malformed request: The ':protocol' pseudo-header is only allowed in a CONNECT request"

        // the length of the data of a tunnel is not known up front
        for (length <- Seq("0", "42"))
          parseExpectError(webSocketPseudoHeaders ++ Vector(webSocketVersion, "content-length" -> length),
            data = Source.maybe, settings = acceptWebSockets).summary shouldBe
          "Malformed request: A CONNECT request must not have a content-length header"
      }

      "keep refusing a CONNECT request without ':protocol' if WebSockets are accepted" in {
        parse(Vector(":method" -> "CONNECT", ":authority" -> "www.example.com:443"), Source.empty, Attributes(),
          Uri.ParsingMode.Relaxed, acceptWebSockets) match {
          case RequestParsing.RefusedRequest(status, info, _, _) =>
            status shouldBe StatusCodes.BadRequest
            info.summary shouldBe "CONNECT requests are not supported"
          case other => fail(s"Expected the request to be refused but got $other")
        }
      }

      "reject the ':protocol' pseudo-header unless WebSockets are accepted" in {
        parseExpectProtocolError(webSocketPseudoHeaders :+ webSocketVersion).getMessage shouldBe
        "Malformed request: Unexpected pseudo-header ':protocol' in request"
      }

      "not accept pseudo-header fields after regular headers" in {
        val pseudoHeaders = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":path" -> "/")
        forAll(pseudoHeaders.indices: Seq[Int]) { (insertPoint: Int) =>
          // Insert the foo header so it occurs before at least one pseudo-header
          val (before, after) = pseudoHeaders.splitAt(insertPoint)
          val modified = before ++ Vector("foo" -> "bar") ++ after
          parseExpectProtocolError(modified)
        }
      }

      // RFC 9110 section 7.2: the authority of a request is in ':authority' or in a Host header

      "take the authority from the Host header of a request without ':authority'" in {
        def uriFor(host: String, scheme: String = "https"): Uri =
          parseExpectOk(Vector(":method" -> "GET", ":scheme" -> scheme, ":path" -> "/x?q=1", "host" -> host)).uri

        uriFor("example.com") shouldBe Uri("https://example.com/x?q=1")
        uriFor("EXAMPLE.com:8443") shouldBe Uri("https://example.com:8443/x?q=1")
        // an explicit default port is kept as it is for ':authority'
        uriFor("example.com:443") shouldBe parseExpectOk(Vector(
          ":method" -> "GET", ":scheme" -> "https", ":authority" -> "example.com:443", ":path" -> "/x?q=1")).uri
        uriFor("example.com:443").authority shouldBe Uri.Authority(Uri.Host("example.com"), 443)
        uriFor("example.com:8080", scheme = "http") shouldBe Uri("http://example.com:8080/x?q=1")
        uriFor("[2001:db8::1]:8443") shouldBe Uri("https://[2001:db8::1]:8443/x?q=1")
        // an empty port is the same as no port (RFC 3986 section 3.2.3)
        uriFor("example.com:") shouldBe Uri("https://example.com/x?q=1")
      }

      "keep the Host header that supplied the authority in the request headers" in {
        val request =
          parseExpectOk(Vector(":method" -> "GET", ":scheme" -> "https", ":path" -> "/", "host" -> "example.com"))
        request.uri.authority shouldBe Uri.Authority(Uri.Host("example.com"))
        request.header[headers.Host] shouldBe Some(headers.Host("example.com"))
      }

      "accept repeated Host headers without ':authority' only if they name the same host and port" in {
        val base = Vector(":method" -> "GET", ":scheme" -> "https", ":path" -> "/")
        parseExpectOk(base ++ Vector("host" -> "example.com", "host" -> "EXAMPLE.COM:443")).uri shouldBe
        Uri("https://example.com/")
        parseExpectError(base ++ Vector("host" -> "example.com", "host" -> "other.example.com")).summary shouldBe
        "Malformed request: 'host' headers do not name the same host and port"
        // an empty first Host header does not let a later one through
        parseExpectError(base ++ Vector("host" -> "", "host" -> "example.com")).summary shouldBe
        "Malformed request: 'host' headers do not name the same host and port"
      }

      "reject a request without ':authority' whose Host header is not a host and port" in {
        for (host <- Seq("user@example.com", "example.com/path", "exa mple.com"))
          parseExpectError(Vector(":method" -> "GET", ":scheme" -> "https", ":path" -> "/", "host" -> host))
            .summary shouldBe "Malformed request: 'host' header is not a valid host and port"
      }

      "dispatch a request that has neither ':authority' nor a Host header with an empty authority, as before" in {
        for (extra <- Seq(Vector.empty, Vector("host" -> "")))
          parseExpectOk(Vector(":method" -> "GET", ":scheme" -> "https", ":path" -> "/x") ++ extra)
            .uri.authority shouldBe Uri.Authority.Empty
      }

      "not use the Host header when ':authority' is present" in {
        parseExpectOk(Vector(":method" -> "GET", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/",
          "host" -> "example.com:443")).uri shouldBe Uri("https://example.com/")
        // an empty ':authority' is present too: it is neither compared nor replaced
        parseExpectOk(Vector(":method" -> "GET", ":scheme" -> "https", ":authority" -> "", ":path" -> "/",
          "host" -> "example.com")).uri.authority shouldBe Uri.Authority.Empty
      }

      // 8.1.2.2.  Connection-Specific Header Fields

      // ...any message containing connection-specific header fields MUST
      // be treated as malformed...

      "not accept connection-specific headers" in {
        // Add Connection header to indicate that Foo is a connection-specific header
        parseExpectProtocolError(Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":path" -> "/",
          "connection" -> "foo",
          "foo" -> "bar"))
      }

      "treat a request with Keep-Alive, Proxy-Connection or Upgrade as malformed" in {
        for (field <- Seq("keep-alive" -> "timeout=5", "proxy-connection" -> "keep-alive", "upgrade" -> "websocket")) {
          val info = parseExpectError(Vector(
            ":method" -> "GET",
            ":scheme" -> "https",
            ":authority" -> "example.com",
            ":path" -> "/",
            field))
          info.summary shouldBe s"header field '${field._1}' is connection-specific and must not be used with HTTP/2"
        }
      }

      "not accept TE with other values than 'trailers'" in {

        // The only exception to this is the TE header field, which MAY be
        // present in an HTTP/2 request; when it is, it MUST NOT contain any
        // value other than "trailers".
        parseExpectProtocolError(Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":path" -> "/",
          "te" -> "chunked"))

      }

      "accept and model TE with 'trailers' as value" in {
        val request = parseExpectOk(Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "example.com",
          ":path" -> "/",
          "te" -> "trailers"))
        request.header[headers.TE] shouldBe Some(headers.TE(TransferEncodings.trailers))
      }

      // 8.1.2.3.  Request Pseudo-Header Fields

      // The ":method" pseudo-header field includes the HTTP method
      // ...

      "parse the ':method' pseudo-header correctly" in {
        val methods = Seq("GET", "POST", "DELETE", "OPTIONS")
        forAll(methods) { (method: String) =>
          val request: HttpRequest = parseExpectOk(
            keyValuePairs = Vector(
              ":method" -> method,
              ":scheme" -> "https",
              ":path" -> "/"))
          request.method.value should ===(method)
        }
      }

      "distinguish an unregistered extension method from the same method registered by the server" in {
        val fields = Vector(
          ":method" -> "SYNC",
          ":scheme" -> "https",
          ":authority" -> "example.com:8443",
          ":path" -> "/catalog?view=compact")
        val settings = ServerSettings(system)
        val unregistered = parse(fields, Source.empty, Attributes.none, Uri.ParsingMode.Relaxed, settings)
        unregistered shouldBe RequestParsing.MethodNotImplemented(1, HttpEntity.Empty)

        val sync = HttpMethod.custom("SYNC")
        val registered = settings.withParserSettings(settings.parserSettings.withCustomMethods(sync))
        val request = parseExpectOk(fields, settings = registered)
        request.method shouldBe sync
        request.uri.toString shouldBe "https://example.com:8443/catalog?view=compact"
      }

      "reject an empty or non-token ':method' as a bad request rather than 501" in {
        forAll(Seq("", "FO O", "FO/O")) { method =>
          val info = parseExpectError(
            keyValuePairs = Vector(
              ":method" -> method,
              ":scheme" -> "https",
              ":authority" -> "example.com",
              ":path" -> "/"))
          info.summary should ===(s"Malformed request: Unknown HTTP method: '$method'")
        }
      }

      "reject a registered method whose URI fails HttpRequest.verifyUri as a bad request" in {
        val info = parseExpectError(
          keyValuePairs = Vector(
            ":method" -> "GET",
            ":scheme" -> "ftp",
            ":authority" -> "example.com",
            ":path" -> "/"))
        info.summary should ===("""`uri` must have scheme "http", "https", "ws", "wss" or no scheme""")
      }

      "reject an unregistered method whose URI fails HttpRequest.verifyUri as a bad request rather than 501" in {
        val info = parseExpectError(
          keyValuePairs = Vector(
            ":method" -> "SYNC",
            ":scheme" -> "ftp",
            ":authority" -> "example.com",
            ":path" -> "/"))
        info.summary should ===("""`uri` must have scheme "http", "https", "ws", "wss" or no scheme""")
      }

      "reject an unregistered method with an asterisk ':path' as a bad request rather than 501" in {
        val asteriskEnabled = ServerSettings(system).mapHttp2Settings(_.withAcceptAsteriskOptions(true))
        forAll(Seq(ServerSettings(system), asteriskEnabled)) { settings =>
          val info = parseExpectError(
            keyValuePairs = Vector(
              ":method" -> "SYNC",
              ":scheme" -> "https",
              ":authority" -> "example.com",
              ":path" -> "*"),
            settings = settings)
          info.summary should ===("Malformed request: An asterisk request target is only supported for OPTIONS")
        }
      }

      "parse the standard QUERY method without custom registration" in {
        val request = parseExpectOk(
          keyValuePairs = Vector(
            ":method" -> "QUERY",
            ":scheme" -> "https",
            ":authority" -> "example.com",
            ":path" -> "/search",
            "content-type" -> "application/x-www-form-urlencoded"),
          data = Source.single(ByteString("q=cats")))
        request.method shouldBe HttpMethods.QUERY
        request.entity.contentType.mediaType.value shouldBe "application/x-www-form-urlencoded"
      }

      "reject QUERY without a declared content type" in {
        val info = parseExpectError(Vector(
          ":method" -> "QUERY",
          ":scheme" -> "https",
          ":authority" -> "example.com",
          ":path" -> "/search"))

        info.summary shouldBe "Malformed request: QUERY request requires a valid Content-Type header"
      }

      // The ":scheme" pseudo-header field includes the scheme portion of
      // the target URI ([RFC3986], Section 3.1).
      //
      // ":scheme" is not restricted to "http" and "https" schemed URIs.  A
      // proxy or gateway can translate requests for non-HTTP schemes,
      // enabling the use of HTTP to interact with non-HTTP services.

      "parse the ':scheme' pseudo-header correctly" in {
        // ws/wss are not supported in HTTP/2, but they're useful for this test.
        // We're restricted in what we can test because the HttpRequest class
        // can't be constructed with any other schemes.
        val schemes = Seq("http", "https", "ws", "wss")
        forAll(schemes) { (scheme: String) =>
          val request: HttpRequest = parseExpectOk(
            keyValuePairs = Vector(
              ":method" -> "POST",
              ":scheme" -> scheme,
              ":path" -> "/"))
          request.uri.scheme should ===(scheme)
        }
      }

      // The ":authority" pseudo-header field includes the authority
      // portion of the target URI ([RFC3986], Section 3.2).

      "follow RFC3986 for the ':path' pseudo-header" should {

        "parse a valid ':authority' (without userinfo)" in {
          // Examples from RFC3986
          val authorities = Seq(
            ("", "", None),
            ("ftp.is.co.za", "ftp.is.co.za", None),
            ("www.ietf.org", "www.ietf.org", None),
            ("[2001:db8::7]", "2001:db8::7", None),
            ("192.0.2.16:80", "192.0.2.16", Some(80)),
            ("example.com:8042", "example.com", Some(8042)),
            // RFC 3986 section 3.2.3: port = *DIGIT, an empty port is the same as no port
            ("example.com:", "example.com", None),
            ("[2001:db8::7]:", "2001:db8::7", None),
            (":", "", None),
            ("example.com:0008042", "example.com", Some(8042)))
          forAll(authorities) {
            case (authority, host, optPort) =>
              val request: HttpRequest = parseExpectOk(
                keyValuePairs = Vector(
                  ":method" -> "POST",
                  ":scheme" -> "https",
                  ":authority" -> authority,
                  ":path" -> "/"))
              request.uri.authority.host.address should ===(host)
              request.uri.authority.port should ===(optPort.getOrElse(0))
          }
        }

        "reject an invalid ':authority'" in {

          val authorities = Seq("?", " ", "@", "::", "example.com:80:", "example.com:100000")
          forAll(authorities) { authority =>
            val info = parseExpectError(
              keyValuePairs = Vector(
                ":method" -> "POST",
                ":scheme" -> "https",
                ":authority" -> authority,
                ":path" -> "/"))
            // a value that is all whitespace is caught by the RFC 9113 8.2.1 field check before the URI parser
            info.summary should
            (include("http2-authority-pseudo-header").or(
              include("header field value must not start or end with whitespace")))
          }
        }

        "reject an ':authority' with a port above 65535" in {
          forAll(Seq("65536", "99999")) { port =>
            val info = parseExpectError(
              keyValuePairs = Vector(
                ":method" -> "POST",
                ":scheme" -> "https",
                ":authority" -> s"example.com:$port",
                ":path" -> "/"))
            info.summary shouldEqual s"Invalid port $port"
          }
        }
      }

      // ... The authority
      // MUST NOT include the deprecated "userinfo" subcomponent for "http"
      // or "https" schemed URIs.

      // [Can't test any schemes that would allow userinfo, since restrictions
      // on HttpRequest objects mean we can only test http, https, ws and wss schemes,
      // none of which should probably allow userinfo in the authority.]
      "not accept a 'userinfo' value in the :authority pseudo-header for http and https" in {
        // Examples from RFC3986
        val authorities = Seq(
          "@localhost",
          "John.Doe@example.com",
          "cnn.example.com&story=breaking_news@10.0.0.1")
        val schemes = Seq("http", "https")
        forAll(schemes) { (scheme: String) =>
          forAll(authorities) { (authority: String) =>
            val info = parseExpectError(
              keyValuePairs = Vector(
                ":method" -> "POST",
                ":scheme" -> scheme,
                ":authority" -> authority,
                ":path" -> "/"
              ))
            info.summary should startWith("Illegal http2-authority-pseudo-header")
          }
        }
      }

      // The ":path" pseudo-header field includes the path and query parts
      // of the target URI (the "path-absolute" production and optionally a
      // '?' character followed by the "query" production (see Sections 3.3
      // and 3.4 of [RFC3986]).

      "follow RFC3986 for the ':path' pseudo-header" should {

        def parsePath(path: String, uriParsingMode: Uri.ParsingMode = Uri.ParsingMode.Relaxed): Uri = {
          parseExpectOk(Seq(":method" -> "GET", ":scheme" -> "https", ":path" -> path),
            uriParsingMode = uriParsingMode).uri
        }

        def parsePathExpectError(path: String, uriParsingMode: Uri.ParsingMode = Uri.ParsingMode.Relaxed): ErrorInfo =
          parseExpectError(Seq(":method" -> "GET", ":scheme" -> "https", ":path" -> path),
            uriParsingMode = uriParsingMode)

        // sub-delims  = "!" / "$" / "&" / "'" / "(" / ")"
        //             / "*" / "+" / "," / ";" / "="

        // unreserved  = ALPHA / DIGIT / "-" / "." / "_" / "~"

        // path          = path-abempty    ; begins with "/" or is empty
        //               / path-absolute   ; begins with "/" but not "//"
        //               / path-noscheme   ; begins with a non-colon segment
        //               / path-rootless   ; begins with a segment
        //               / path-empty      ; zero characters
        // path-abempty  = *( "/" segment )
        // path-absolute = "/" [ segment-nz *( "/" segment ) ]
        // path-noscheme = segment-nz-nc *( "/" segment )
        // path-rootless = segment-nz *( "/" segment )
        // path-empty    = 0<pchar>
        // segment       = *pchar
        // segment-nz    = 1*pchar
        // segment-nz-nc = 1*( unreserved / pct-encoded / sub-delims / "@" )
        // ; non-zero-length segment without any colon ":"
        // pchar         = unreserved / pct-encoded / sub-delims / ":" / "@"

        val pchar: Seq[Char] = {
          // RFC 3986, 2.3. Unreserved Characters
          // unreserved  = ALPHA / DIGIT / "-" / "." / "_" / "~"
          val alphaDigit = for ((min, max) <- Seq(('a', 'z'), ('A', 'Z'), ('0', '9')); c <- min to max) yield c
          val unreserved = alphaDigit ++ Seq('-', '.', '_', '~')

          // RFC 3986, 2.2. Reserved Characters
          // sub-delims  = "!" / "$" / "&" / "'" / "(" / ")"
          //             / "*" / "+" / "," / ";" / "="
          val subDelims = Seq('!', '$', '&', '\'', '(', ')', '*', '+', ',', ';', '=')

          // RFC 3986, 3.3. Path
          // pchar         = unreserved / pct-encoded / sub-delims / ":" / "@"
          unreserved ++ subDelims ++ Seq(':', '@')
        }

        val absolutePaths = Seq[(String, String)](
          "/" -> "/",
          "/foo" -> "/foo", "/foo/" -> "/foo/", "/foo//" -> "/foo//", "/foo///" -> "/foo///",
          "/foo/bar" -> "/foo/bar", "/foo//bar" -> "/foo//bar", "/foo//bar/" -> "/foo//bar/",
          "/a=b" -> "/a=b", "/%2f" -> "/%2F", "/x:0/y:1" -> "/x:0/y:1") ++ pchar.map {
          case '.' => "/." -> "/"
          case c   => ("/" + c) -> ("/" + c)
        }

        "parse a ':path' containing a 'path-absolute'" in {
          forAll(absolutePaths) {
            case (input, output) =>
              val uri = parsePath(input)
              uri.path.toString should ===(output)
              uri.rawQueryString should ===(None)
          }
        }

        "reject a ':path' that doesn't start with a 'path-absolute'" in {
          val invalidAbsolutePaths = Seq(
            "/ ", "x", "1", "%2f", "-", ".", "_", "~",
            "?", "&", "=", "#", ":", "?", "#", "[", "]", "@", " ",
            "http://localhost/foo")
          forAll(invalidAbsolutePaths) { (absPath: String) =>
            val info = parsePathExpectError(absPath)
            // a value ending in whitespace is caught by the RFC 9113 8.2.1 field check before the URI parser
            info.summary should
            (include("http2-path-pseudo-header").or(
              include("header field value must not start or end with whitespace")))
          }
        }

        "reject a ':path' that doesn't start with a 'path-absolute' (not planning to fix)" in pendingUntilFixed {
          val invalidAbsolutePaths = Seq(
            // Illegal for path-absolute in RFC3986 to start with multiple slashes
            "//", "//x")
          forAll(invalidAbsolutePaths) { (absPath: String) =>
            val info = parsePathExpectError(absPath, uriParsingMode = Uri.ParsingMode.Strict)
            info.summary should include("http2-path-pseudo-header")
          }
        }

        // query       = *( pchar / "/" / "?" )

        "parse a ':path' containing a 'query'" in {
          val queryChar: Seq[Char] = pchar ++ Seq('/', '?')

          val queries: Seq[(String, Option[Uri.Query])] = Seq(
            "" -> None,
            "name=ferret" -> Some(Uri.Query("name" -> "ferret")),
            "name=ferret&color=purple" -> Some(Uri.Query("name" -> "ferret", "color" -> "purple")),
            "field1=value1&field2=value2&field3=value3" -> Some(Uri.Query("field1" -> "value1", "field2" -> "value2",
              "field3" -> "value3")),
            "field1=value1&field1=value2&field2=value3" -> Some(Uri.Query("field1" -> "value1", "field1" -> "value2",
              "field2" -> "value3")),
            "first=this+is+a+field&second=was+it+clear+%28already%29%3F" -> Some(Uri.Query("first" -> "this is a field",
              "second" -> "was it clear (already)?")),
            "e0a72cb2a2c7" -> None) ++ queryChar.map((c: Char) => c.toString -> None)

          forAll(absolutePaths.take(3)) {
            case (inputPath, expectedOutputPath) =>
              forAll(queries) {
                case (rawQueryString, optParsedQuery) =>
                  val uri = parsePath(inputPath + "?" + rawQueryString)
                  uri.path.toString should ===(expectedOutputPath)
                  uri.rawQueryString should ===(Some(rawQueryString))

                  // How form-encoded query strings are parsed is not strictly part of the HTTP/2 and URI RFCs,
                  // but lets do a quick sanity check to ensure that form-encoded query strings are correctly
                  // parsed into values further up the parsing stack.
                  optParsedQuery.foreach { (expectedParsedQuery: Uri.Query) =>
                    uri.query() should contain theSameElementsAs expectedParsedQuery
                  }
              }
          }
        }

        // Regression test for https://github.com/apache/pekko-http/issues/59
        // '%_D' is invalid percent-encoding because '_' is not a hex digit;
        // should return 400 Bad Request instead of terminating the connection
        "reject a ':path' containing invalid percent-encoding" in {
          val info = parsePathExpectError("/?param=%_D")
          info.summary should include("http2-path-pseudo-header")
        }

        "reject a ':path' containing an invalid 'query'" in pendingUntilFixed {
          val invalidQueries: Seq[String] = Seq(
            ":", "/", "?", "#", "[", "]", "@", " ")

          forAll(absolutePaths.take(3)) {
            case (inputPath, _) =>
              forAll(invalidQueries) { (query: String) =>
                parsePathExpectError(inputPath + "?" + query, uriParsingMode = Uri.ParsingMode.Strict)
              }
          }
        }

      }

      def asteriskOptionsSettings: ServerSettings =
        ServerSettings("pekko.http.server.http2.accept-asterisk-options = on")

      "keep server-wide OPTIONS out of application routing by default" in {
        val info = parseExpectError(Vector(
          ":method" -> "OPTIONS",
          ":scheme" -> "https",
          ":authority" -> "example.com",
          ":path" -> "*"))
        info.summary should include("Server-wide OPTIONS is disabled")
      }

      "handle server-wide OPTIONS with an application-visible asterisk target" in {
        val pseudoHeaders = Vector(
          ":method" -> "OPTIONS",
          ":scheme" -> "https",
          ":authority" -> "example.com")
        val asterisk = parseExpectOk(pseudoHeaders :+ (":path" -> "*"), settings = asteriskOptionsSettings)
        asterisk.method shouldBe HttpMethods.OPTIONS
        asterisk.uri shouldBe Uri("https://example.com")
        asterisk.attribute(AttributeKeys.asteriskRequestTarget) shouldBe Some("*")
        asterisk.header[`Raw-Request-URI`] shouldBe None

        val root = parseExpectOk(pseudoHeaders :+ (":path" -> "/"), settings = asteriskOptionsSettings)
        root.uri shouldBe Uri("https://example.com/")
        root.attribute(AttributeKeys.asteriskRequestTarget) shouldBe None
      }

      "preserve a query on an ordinary OPTIONS root target when server-wide OPTIONS is enabled" in {
        val pseudoHeaders = Vector(
          ":method" -> "OPTIONS",
          ":scheme" -> "https",
          ":authority" -> "example.com")

        // RFC 9113 §8.3.1 (see erratum 9175): a present query is not the server-wide target.
        forAll(Seq("", "mode=full")) { query =>
          val request = parseExpectOk(pseudoHeaders :+ (":path" -> s"/?$query"), settings = asteriskOptionsSettings)
          request.method shouldBe HttpMethods.OPTIONS
          request.uri shouldBe Uri(s"https://example.com/?$query")
          request.uri.rawQueryString shouldBe Some(query)
          request.attribute(AttributeKeys.asteriskRequestTarget) shouldBe None
        }
      }

      "handle server-wide OPTIONS with an asterisk and no explicit authority" in {
        val request = parseExpectOk(Vector(
            ":method" -> "OPTIONS",
            ":scheme" -> "http",
            ":path" -> "*"), settings = asteriskOptionsSettings)
        request.uri.scheme shouldBe "http"
        request.uri.authority shouldBe Uri.Authority.Empty
        request.attribute(AttributeKeys.asteriskRequestTarget) shouldBe Some("*")
      }

      "handle server-wide OPTIONS with an asterisk and the authority in a Host header" in {
        val request = parseExpectOk(Vector(
            ":method" -> "OPTIONS",
            ":scheme" -> "http",
            ":path" -> "*",
            "host" -> "example.com"), settings = asteriskOptionsSettings)
        request.uri shouldBe Uri("http://example.com")
        request.attribute(AttributeKeys.asteriskRequestTarget) shouldBe Some("*")
      }

      "reject an asterisk ':path' for methods other than OPTIONS even when server-wide OPTIONS is enabled" in {
        forAll(Seq("GET", "HEAD", "POST", "DELETE")) { method =>
          val info = parseExpectError(Vector(
              ":method" -> method,
              ":scheme" -> "https",
              ":authority" -> "example.com",
              ":path" -> "*"), settings = asteriskOptionsSettings)
          info.summary should include("An asterisk request target is only supported for OPTIONS")
          info.errorHeaderName shouldBe ":path"
        }
      }

      "reject an asterisk ':path' for HEAD when HEAD requests are handled transparently" in {
        // The handler would see a GET here, which must not let the asterisk target through either.
        val settings = asteriskOptionsSettings.withTransparentHeadRequests(true)
        val info = parseExpectError(Vector(
            ":method" -> "HEAD",
            ":scheme" -> "https",
            ":authority" -> "example.com",
            ":path" -> "*"), settings = settings)
        info.summary should include("An asterisk request target is only supported for OPTIONS")
      }

      "reject a ':path' that only starts with an asterisk when server-wide OPTIONS is enabled" in {
        forAll(Seq("*?q", "*?", "*/x", "**", "*/")) { path =>
          val info = parseExpectError(Vector(
              ":method" -> "OPTIONS",
              ":scheme" -> "https",
              ":authority" -> "example.com",
              ":path" -> path), settings = asteriskOptionsSettings)
          info.summary should startWith("Illegal http2-path-pseudo-header")
        }
      }

      "treat an origin-form ':path' containing an asterisk segment as an ordinary path" in {
        forAll(Seq("/*", "/a/../*")) { path =>
          val request = parseExpectOk(Vector(
              ":method" -> "OPTIONS",
              ":scheme" -> "https",
              ":authority" -> "example.com",
              ":path" -> path), settings = asteriskOptionsSettings)
          request.uri shouldBe Uri("https://example.com/*")
          request.attribute(AttributeKeys.asteriskRequestTarget) shouldBe None
        }
      }

      // [The ":path"] pseudo-header field MUST NOT be empty for "http" or "https"
      // URIs...

      "reject empty ':path' pseudo-headers for http and https" in {
        val schemes = Seq("http", "https")
        forAll(schemes) { (scheme: String) =>
          parseExpectProtocolError(
            keyValuePairs = Vector(
              ":method" -> "POST",
              ":scheme" -> scheme,
              ":path" -> ""))
        }
      }

      // An asterisk-form OPTIONS has a :path of '*' (RFC 9113 section 8.3.1).
      // See RFC 9112 section 3.2.4 for the asterisk-form request target.

      // [already tested above]

      // All HTTP/2 requests MUST include exactly one valid value for the
      // ":method", ":scheme", and ":path" pseudo-header fields, unless it is
      // a CONNECT request (Section 8.3).  An HTTP request that omits
      // mandatory pseudo-header fields is malformed

      // [assume CONNECT not supported]

      "reject requests without a mandatory pseudo-headers" in {
        val mandatoryPseudoHeaders = Seq(":method", ":scheme", ":path")
        forAll(mandatoryPseudoHeaders) { (name: String) =>
          val ex = parseExpectProtocolError(
            keyValuePairs = Vector(
              ":scheme" -> "https",
              ":method" -> "GET",
              ":path" -> "/").filter(_._1 != name))
          ex.getMessage should ===(s"Malformed request: Mandatory pseudo-header '$name' missing")
        }
      }

      "reject requests with more than one pseudo-header" in {
        val pseudoHeaders =
          Seq(":method" -> "POST", ":scheme" -> "http", ":path" -> "/other", ":authority" -> "example.org")
        forAll(pseudoHeaders) {
          case (name: String, alternative: String) =>
            val ex = parseExpectProtocolError(
              keyValuePairs = Vector(
                ":scheme" -> "https",
                ":method" -> "GET",
                ":authority" -> "pekko.apache.org",
                ":path" -> "/") :+ (name -> alternative))
            ex.getMessage should ===(s"Malformed request: Pseudo-header '$name' must not occur more than once")
        }
      }

      // 8.1.2.5.  Compressing the Cookie Header Field

      // If there are multiple Cookie header fields after
      // decompression, these MUST be concatenated into a single octet string
      // using the two-octet delimiter of 0x3B, 0x20 (the ASCII string "; ")
      // before being passed into ... a generic HTTP server application.

      "compress multiple 'cookie' headers into one modeled header" in {
        val cookieHeaders: Seq[(Seq[String], String)] = Vector(
          Seq("a=b") -> "a=b",
          Seq("a=b", "c=d") -> "a=b; c=d",
          Seq("a=b", "c=d", "e=f") -> "a=b; c=d; e=f",
          Seq("a=b; c=d", "e=f") -> "a=b; c=d; e=f",
          Seq("a=b", "c=d; e=f") -> "a=b; c=d; e=f")
        forAll(cookieHeaders) {
          case (inValues, outValue) =>
            val httpRequest: HttpRequest = parseExpectOk(
              Vector(
                ":method" -> "GET",
                ":scheme" -> "https",
                ":authority" -> "localhost:8000",
                ":path" -> "/") ++ inValues.map("cookie" -> _))
            val receivedCookieValues: Seq[String] = httpRequest.headers.collect {
              case c @ Cookie(_) => c.value
            }
            receivedCookieValues should contain theSameElementsAs Vector(outValue)
        }
      }

      // 8.1.3.  Examples

      "parse GET example" in {
        val request: HttpRequest = parseExpectOk(
          keyValuePairs = Vector(
            ":method" -> "GET",
            ":scheme" -> "https",
            ":path" -> "/resource",
            "host" -> "example.org",
            "accept" -> "image/jpeg"))

        request.method should ===(HttpMethods.GET)
        request.uri.scheme should ===("https")
        request.uri.authority.host should ===(Uri.Host("example.org"))
        request.uri.path should ===(Uri.Path./("resource"))
        request.uri.authority.port should ===(0)
        request.uri.authority.userinfo should ===("")
        request.attribute(Http2.streamId) should be(Some(1))
        request.headers should contain theSameElementsAs Vector(
          Host(Uri.Host("example.org")),
          Accept(MediaRange(MediaTypes.`image/jpeg`)))
        request.entity should ===(HttpEntity.Empty)
        request.protocol should ===(HttpProtocols.`HTTP/2.0`)
      }

      "parse POST example" in {
        val request: HttpRequest = parseExpectOk(
          keyValuePairs = Vector(
            ":method" -> "POST",
            ":scheme" -> "https",
            ":path" -> "/resource",
            "content-type" -> "image/jpeg",
            "host" -> "example.org",
            "content-length" -> "123"),
          data = Source(Vector(ByteString(Array.fill(123)(0x00.toByte)))))

        request.method should ===(HttpMethods.POST)
        request.uri.scheme should ===("https")
        request.uri.authority.host should ===(Uri.Host("example.org"))
        request.uri.path should ===(Uri.Path./("resource"))
        request.uri.authority.port should ===(0)
        request.uri.authority.userinfo should ===("")
        request.attribute(Http2.streamId) should be(Some(1))
        request.headers should contain theSameElementsAs Vector(
          Host(Uri.Host("example.org")))
        inside(request.entity) {
          case entity: HttpEntity =>
            // FIXME: contentLength is not reported in all cases with HTTP/2
            // see https://github.com/akka/akka-http/issues/3843
            // entity.contentLength should ===(123.toLong)
            entity.contentType should ===(ContentType(MediaTypes.`image/jpeg`))
        }
        request.protocol should ===(HttpProtocols.`HTTP/2.0`)
      }

    }

    // Tests that don't come from an RFC document...

    "parse GET https://localhost:8000/ correctly" in {
      val request: HttpRequest = parseExpectOk(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "localhost:8000",
          ":path" -> "/"))

      request.method should ===(HttpMethods.GET)
      request.uri.scheme should ===("https")
      request.uri.authority.host should ===(Uri.Host("localhost"))
      request.uri.authority.port should ===(8000)
      request.uri.authority.userinfo should ===("")
      request.attribute(Http2.streamId) should be(Some(1))
      request.headers shouldBe empty
      request.entity should ===(HttpEntity.Empty)
      request.protocol should ===(HttpProtocols.`HTTP/2.0`)
    }

    // RFC 9113 section 8.3.1: a Host header that identifies a different entity than :authority makes the request
    // malformed, otherwise request.uri and the Host header would name different authorities
    "accept a 'host' header that matches ':authority'" in {
      val request: HttpRequest = parseExpectOk(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "Example.org:443",
          ":path" -> "/",
          "host" -> "example.org"))

      request.uri.authority.host.address should ===("example.org")
      request.headers should contain(Host(Uri.Host("example.org")))
    }

    "accept a 'host' header that spells the IPv6 address of ':authority' differently" in {
      val request: HttpRequest = parseExpectOk(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "[2001:db8::1]:8443",
          ":path" -> "/",
          "host" -> "[2001:0DB8:0:0:0:0:0:1]:8443"))

      request.uri.authority.host should ===(Uri.Host("[2001:db8::1]"))
      request.uri.authority.port should ===(8443)
    }

    "reject a 'host' header that names another IPv6 address than ':authority'" in {
      val info = parseExpectError(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "[2001:db8::1]",
          ":path" -> "/",
          "host" -> "[2001:db8::2]"))
      info.summary should ===("Malformed request: 'host' header does not match the ':authority' pseudo-header")
    }

    "reject a 'host' header that names another host than ':authority'" in {
      val info = parseExpectError(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "example.org",
          ":path" -> "/",
          "host" -> "other.example"))
      info.summary should ===("Malformed request: 'host' header does not match the ':authority' pseudo-header")
    }

    "reject a 'host' header that names another port than ':authority'" in {
      val info = parseExpectError(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "localhost:8000",
          ":path" -> "/",
          "host" -> "localhost:9000"))
      info.summary should ===("Malformed request: 'host' header does not match the ':authority' pseudo-header")
    }

    "accept a 'host' header with the default port of the scheme when ':authority' has no port" in {
      val request: HttpRequest = parseExpectOk(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "http",
          ":authority" -> "example.org",
          ":path" -> "/",
          "host" -> "example.org:80"))

      request.uri.authority should ===(Uri.Authority(Uri.Host("example.org")))
    }

    "reject a 'host' header whose value cannot be parsed" in {
      val info = parseExpectError(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "example.org",
          ":path" -> "/",
          "host" -> "exa mple.org"))
      info.summary should ===("Malformed request: 'host' header does not match the ':authority' pseudo-header")
    }

    // RFC 9110 section 7.2 with the port of RFC 3986 section 3.2.3: an empty port is valid and means no port.
    "accept a 'host' header with an empty port that matches ':authority'" in {
      val named: HttpRequest = parseExpectOk(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "example.org",
          ":path" -> "/",
          "user-agent" -> "test",
          "host" -> "example.org:",
          "accept" -> "*/*"))
      named.uri.authority should ===(Uri.Authority(Uri.Host("example.org")))
      named.headers.map(_.lowercaseName) should ===(Seq("user-agent", "host", "accept"))
      named.headers should contain(Host("example.org"))

      val defaultPort: HttpRequest = parseExpectOk(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "http",
          ":authority" -> "example.org:80",
          ":path" -> "/",
          "host" -> "Example.ORG:"))
      defaultPort.uri.authority should ===(Uri.Authority(Uri.Host("example.org"), 80))
      defaultPort.headers should contain(Host("example.org"))

      val ipv6: HttpRequest = parseExpectOk(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "[::1]",
          ":path" -> "/",
          "host" -> "[0:0:0:0:0:0:0:1]:"))
      ipv6.uri.authority should ===(Uri.Authority(Uri.Host("[::1]")))
      ipv6.headers should contain(Host(Uri.Host("[0:0:0:0:0:0:0:1]")))
    }

    "reject a 'host' header with an empty port that does not match ':authority', or with a malformed port" in {
      Seq(
        ("http", "example.org:8080", "example.org:"),
        ("https", "[::1]:8443", "[::1]:"),
        ("https", "example.org", "other.example:"),
        ("https", "example.org", ":"),
        ("https", "example.org", "exa mple.org:"),
        ("https", "example.org", "example.org::"),
        ("https", "example.org", "example.org:80:"),
        ("https", "example.org", "example.org:0:"),
        ("https", "example.org", "example.org:abc"),
        ("https", "[::1]", "[::1]:0:"),
        ("https", "[::1]", "::1:")).foreach { case (scheme, authority, host) =>
        withClue(s"host: $host") {
          val info = parseExpectError(
            keyValuePairs = Vector(
              ":method" -> "GET",
              ":scheme" -> scheme,
              ":authority" -> authority,
              ":path" -> "/",
              "host" -> host))
          info.summary should ===("Malformed request: 'host' header does not match the ':authority' pseudo-header")
        }
      }
    }

    "reject a second 'host' header that does not match ':authority'" in {
      val info = parseExpectError(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "example.org",
          ":path" -> "/",
          "host" -> "example.org",
          "accept" -> "*/*",
          "host" -> "other.example"))
      info.summary should ===("Malformed request: 'host' header does not match the ':authority' pseudo-header")
    }

    "keep a 'host' header among the other headers, in the order received" in {
      val request: HttpRequest = parseExpectOk(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "example.org",
          ":path" -> "/",
          "user-agent" -> "test",
          "host" -> "example.org",
          "accept" -> "*/*"))

      request.headers.map(_.lowercaseName) should ===(Seq("user-agent", "host", "accept"))
    }

    "reject requests with multiple content length headers" in {
      val info = parseExpectError(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "localhost:8000",
          ":path" -> "/",
          "content-length" -> "123",
          "content-length" -> "124"))
      info.summary should ===(
        s"Malformed request: HTTP message must not contain more than one content-length header")
    }

    // RFC 9110 section 8.6: Content-Length = 1*DIGIT. The stream handling accounts DATA against the same values.
    "accept a content-length of up to Long.MaxValue, also with leading zeros" in {
      Seq(Long.MaxValue.toString, "0000000000000000000000123").foreach { value =>
        parseExpectOk(
          keyValuePairs = Vector(
            ":method" -> "POST",
            ":scheme" -> "https",
            ":authority" -> "localhost:8000",
            ":path" -> "/",
            "content-length" -> value))
      }
    }

    "reject a content-length that is not plain digits or exceeds Long.MaxValue" in {
      Seq("9223372036854775808", "99999999999999999999", "+5", "-5", "-0", "5a", "0x5", "abc", "").foreach { value =>
        withClue(s"content-length '$value': ") {
          val info = parseExpectError(
            keyValuePairs = Vector(
              ":method" -> "POST",
              ":scheme" -> "https",
              ":authority" -> "localhost:8000",
              ":path" -> "/",
              "content-length" -> value))
          info.summary should ===(
            "Malformed request: content-length must be a non-negative number of at most 9223372036854775807")
        }
      }
    }

    "reject requests with multiple content type headers" in {
      val info = parseExpectError(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "localhost:8000",
          ":path" -> "/",
          "content-type" -> "text/json",
          "content-type" -> "text/json"))
      info.summary should ===(
        s"Malformed request: HTTP message must not contain more than one content-type header")
    }

    "reject requests with too many headers" in {
      val maxHeaderCount = ServerSettings(system).parserSettings.maxHeaderCount
      val info = parseExpectError((0 to (maxHeaderCount + 1)).map(n => s"x-my-header-$n" -> n.toString).toVector)
      info.summary should ===(
        s"Malformed request: HTTP message contains more than the configured limit of $maxHeaderCount headers")
    }

    "add remote address request attribute if enabled" in {
      val theAddress = InetAddress.getByName("127.5.2.1")
      val request: HttpRequest = parseExpectOk(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "localhost:8000",
          ":path" -> "/"), settings = ServerSettings(system).withRemoteAddressAttribute(true),
        attributes = HttpAttributes.remoteAddress(new InetSocketAddress(theAddress, 8080)))
      request.attributes(AttributeKeys.remoteAddress) should equal(RemoteAddress(theAddress, Some(8080)))
    }

    "not apply the HTTP/1 check for an empty header name to a field whose name starts with a colon" in {
      // `parseHeaderPair` puts the field into the form of a header line for the HTTP/1 header parser, which rejects a
      // line that starts with a colon. The client hands the fields of a trailer section over without filtering, so a
      // pseudo-header field in it, such as `:grpc-status`, gets here: it still is parsed as it was before that check.
      val headerParser = HttpHeaderParser(ServerSettings(system).parserSettings, log)
      RequestParsing.parseHeaderPair(headerParser, ":grpc-status", "0") shouldBe RawHeader("", "grpc-status: 0")
      // the second time the header parser finds the line start in its cache
      RequestParsing.parseHeaderPair(headerParser, ":grpc-status", "1") shouldBe RawHeader("", "grpc-status: 1")
    }
  }
}
