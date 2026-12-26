<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  contributor license agreements. See the NOTICE file distributed with
  this work for additional information regarding copyright ownership.
  The ASF licenses this file to You under the Apache License, Version 2.0
  (the "License"); you may not use this file except in compliance with
  the License. You may obtain a copy of the License at

     http://www.apache.org/licenses/LICENSE-2.0

  Unless required by applicable law or agreed to in writing, software
  distributed under the License is distributed on an "AS IS" BASIS,
  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  See the License for the specific language governing permissions and
  limitations under the License.
-->


# 0. Release Notes (2.1.x)

## 2.1.0

Pekko HTTP 2.1.0 has not been released yet. These notes list the changes merged so far.

### API Compatibility

* `RangeUnit.create` in Java now returns `RangeUnits.BYTES` for ASCII case variants of `bytes`.
  The built-in unit's Java `name()` and Scala `name` now return `bytes` rather than `Bytes`.
  HTTP header rendering is unchanged ([PR1765](https://github.com/apache/pekko-http/pull/1765)).

### Behavior Changes

* The configured `max-content-length` now applies to an HTTP/2 request or response entity that declares a
  `content-length`, as it does for HTTP/1.1. Before, HTTP/2 entities were not limited. A request whose declared length
  is over the limit fails its entity with an `EntityStreamSizeException` when the entity is first read, and the
  server can still send the `413 Content Too Large` response, after which the stream is reset with `NO_ERROR`. An
  HTTP/2 entity without a `content-length`, like a gRPC stream, is not limited unless the application calls
  `withSizeLimit`; `withoutSizeLimit` lifts the limit
  ([PR2301](https://github.com/apache/pekko-http/pull/2301)).
* HTTP/2 `WINDOW_UPDATE` frames that arrive for a stream before its response has started, and together take the
  stream's flow-control window above 2^31-1, now reset the stream with `FLOW_CONTROL_ERROR` when the overflowing frame
  arrives, see [RFC 9113 §6.9.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-6.9.1). Before, the sum of two
  large increments could wrap to a negative window, so that the response data was never sent and no error was reported
  ([#2234](https://github.com/apache/pekko-http/issues/2234)).
* `pekko.http.server.parsing.max-uri-length` now also applies to the `:path` pseudo-header of an HTTP/2 request.
  A request with a longer `:path` is answered with `414 URI Too Long` on its stream, as an HTTP/1.1 request with an
  over-long request target is; before, the limit was not applied to HTTP/2
  ([PR2304](https://github.com/apache/pekko-http/pull/2304)).

* The HTTP/1 server now rejects a request line without a request target, such as `GET  HTTP/1.1` with two spaces,
  with `400 Bad Request`. Before, the empty target was accepted and the request was dispatched as a request for the
  root path. No form of the request target is empty
  ([RFC 9112 §3.2](https://www.rfc-editor.org/rfc/rfc9112.html#section-3.2),
  [#2248](https://github.com/apache/pekko-http/issues/2248)).
* The HTTP/1 parser now requires CRLF line ends in the start-line (request-line or status-line) and the header
  section. A message with a bare LF line end there is rejected: the server answers such a request with
  `400 Bad Request`, and the client fails such a response. Bare LF line ends were accepted before, as RFC 9112
  section 2.2 permits, but a peer or intermediary that only recognizes CRLF can then disagree about where a header
  line or the header section ends. Set `pekko.http.parsing.strict-line-parsing = off` to restore the previous
  behavior ([PR2371](https://github.com/apache/pekko-http/pull/2371)).

* An HTTP/2 request or response with a `Keep-Alive`, `Proxy-Connection` or `Upgrade` header is now treated as
  malformed, as [RFC 9113 §8.2.2](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.2.2) requires for
  connection-specific header fields: the server answers such a request with `400 Bad Request` on its stream, and the
  client fails the connection with a `GOAWAY` frame of type `PROTOCOL_ERROR`, as it does for other malformed response
  header fields. Before, only `Connection`, `Transfer-Encoding` and a `TE` other than `trailers` were rejected
  ([#2233](https://github.com/apache/pekko-http/issues/2233)).

* A received `Age` field with a list-based value, such as `Age: 5, 10`, is now modeled as `Age` with its first member.
  The other members are discarded, as [RFC 9111 §5.1](https://www.rfc-editor.org/rfc/rfc9111.html#section-5.1)
  recommends for a cache. Before, such a field was kept as a `RawHeader`
  ([#2236](https://github.com/apache/pekko-http/issues/2236)).

* The HTTP/1 renderers now also leave out a header whose rendered name or value contains a control character other
  than HTAB, or DEL, and a `RawHeader` or custom header whose name is empty or not a token. Before, only CR, LF and NUL
  were checked. A warning is logged as for those. A chunk extension with such a character is left out as well
  ([PR2391](https://github.com/apache/pekko-http/pull/2391)).

* The names of days and months and the `GMT` zone in a received HTTP-date are now matched without regard to ASCII
  case, as [RFC 9111 §4.2](https://www.rfc-editor.org/rfc/rfc9111.html#section-4.2) recommends for cache recipients.
  Before, `Date: wed, 13 jul 2011 08:12:31 gmt` was kept as a `RawHeader`, and the same value in `Expires` was modeled
  as already expired. Rendered dates are unchanged ([#2238](https://github.com/apache/pekko-http/issues/2238)).

* HTTP/1 and HTTP/2 servers now reject `QUERY` requests without a usable `Content-Type` with `400 Bad Request`.
  This happens before routing and does not require a directive or setting. Client request construction is unchanged;
  supply an entity with the media type of the query instead of using an untyped request. See the
  @ref[QUERY guide](../routing-dsl/directives/method-directives/query.md).

* The HTTP/2 client now completes a request whose stream the server resets before the response headers, with a
  generated `503 Service Unavailable` response for `REFUSED_STREAM` and `502 Bad Gateway` for other error codes.
  Before, such a reset closed the whole connection if the request had been sent completely, and otherwise the request
  never completed. See the @ref[HTTP/2 client documentation](../client-side/http2.md)
  ([#2282](https://github.com/apache/pekko-http/issues/2282)).

* The `conditional` directive now ignores `If-Modified-Since` and `If-Unmodified-Since` when the request has more
  than one field line of that name, as it already ignores a single line with a list of dates, per RFC 9110
  [§13.1.3](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.3) and
  [§13.1.4](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.4). Before, the first field line decided
  ([#2240](https://github.com/apache/pekko-http/issues/2240)).

* The HTTP/2 client now releases the stream of a response with `Content-Length: 0` that ends with trailers. Before,
  the stream counted towards the server's limit of concurrent streams until the connection closed.

* A quality value that is neither 0 nor 1 is no longer rendered as `0.0` or `1.0`. A weight below `0.0005`, such as
  a parsed `q=0.0004`, now renders as `0.001`, and a weight of `0.9995` or more as `0.999`. Before, rounding to three
  decimals changed such a weight to "not acceptable" or to the default. Other weights render as before
  ([#2242](https://github.com/apache/pekko-http/issues/2242)).

* An HTTP/2 `HEADERS` frame that opens a stream which the peer cannot open now fails the connection with a `GOAWAY`
  frame of type `PROTOCOL_ERROR`, as [RFC 9113 §5.1.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-5.1.1)
  requires for an unexpected stream identifier. Before, the server handled a request on an even-numbered stream, and
  the client emitted a response for a stream that it had not opened
  ([#2231](https://github.com/apache/pekko-http/issues/2231)).

* The HTTP/2 server now closes a connection gracefully when the client sends a `GOAWAY` frame: it sends its own
  `GOAWAY`, refuses streams that the client opens afterwards, and closes the connection once the requests in flight
  have completed. Before, the frame was ignored and new streams were still served. See the
  @ref[HTTP/2 server documentation](../server-side/http2.md)
  ([PR1669](https://github.com/apache/pekko-http/pull/1669)).

* The HTTP/1 parser now rejects a header line with an empty field name, such as `: value`, like a header name with
  an illegal character: a request is answered with `400 Bad Request`, a response fails, and a trailer fails the entity
  stream. This also applies to the headers of a multipart body part. Before, such a line became a `RawHeader` with an
  empty name. Set `pekko.http.parsing.illegal-response-header-name-processing-mode` to `warn` or `ignore` to keep it.
  HTTP/2 fields are not affected ([#2246](https://github.com/apache/pekko-http/issues/2246)).

* An HTTP/2 `DATA` or `PRIORITY` frame with a stream identifier of 0 now fails the connection with a `GOAWAY` frame
  of type `PROTOCOL_ERROR`, on the server and on the client, as [RFC 9113 §6.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-6.1)
  and [§6.3](https://www.rfc-editor.org/rfc/rfc9113.html#section-6.3) require. Before, such a `DATA` frame was dropped
  and such a `PRIORITY` frame was handed to the prioritizer
  ([#2232](https://github.com/apache/pekko-http/issues/2232)).

* The HTTP/1 server now ignores one empty line (CRLF) before a request line, as
  [RFC 9112 §2.2](https://www.rfc-editor.org/rfc/rfc9112.html#section-2.2) recommends for clients that send an extra
  CRLF after a request body. Before, such a request was answered with `501 Not Implemented`. More than one empty
  line is still rejected, and a bare LF counts as the empty line only with `strict-line-parsing = off`
  ([#2247](https://github.com/apache/pekko-http/issues/2247)).

* The HTTP/2 client now stops sending requests on a connection when the server sends a graceful `GOAWAY` frame.
  Responses that the server still delivers can finish. A managed client sends later requests on a new connection,
  once these responses have been received. Before, the frame was ignored. See the
  @ref[HTTP/2 client documentation](../client-side/http2.md#peer-initiated-connection-retirement)
  ([PR1445](https://github.com/apache/pekko-http/pull/1445)).

* A port above 65535 is now rejected with an `IllegalUriException` by `Uri.parseAbsolute`, `Uri.parseAndResolve`,
  `Uri.Authority.parse` and `Uri.parseHttpRequestTarget`, as it already was by `Uri.apply`. A request with such a
  port in an absolute-form HTTP/1 request target, in an authority-form one with an IP address as host, or in an
  HTTP/2 `:authority` is answered with `400 Bad Request`. `Uri.parseAbsolute` and `Uri.parseAndResolve` now also
  remove the default port of the scheme, as `Uri.apply` does, so `Uri.parseAbsolute("http://example.com:80/")` equals
  `Uri("http://example.com:80/")` and its `authority.port` is `0`; use `effectivePort` to get `80`. A network-path
  reference such as `//example.com:80/x` takes the scheme of the base URI, so `Uri.parseAndResolve` and
  `Uri.resolvedAgainst` now remove the default port of that scheme. The port of a received request target or
  `:authority` is kept as it was sent ([#2251](https://github.com/apache/pekko-http/issues/2251)).

* An HTTP/2 frame of an unknown type that arrives between the frames of a field block (after a `HEADERS`,
  `PUSH_PROMISE` or `CONTINUATION` frame without `END_HEADERS`) now fails the connection with a `GOAWAY` frame of type
  `PROTOCOL_ERROR`, as [RFC 9113 §5.5](https://www.rfc-editor.org/rfc/rfc9113.html#section-5.5) requires. Before, the
  frame was ignored there, as it still is everywhere else
  ([#2330](https://github.com/apache/pekko-http/issues/2330)).

* The HTTP/1 client now reads the content of a non-2xx response to a `CONNECT` request as its `Content-Length` or
  `Transfer-Encoding` says, and delivers it as the entity of that response. Before, every response to `CONNECT` was
  taken to end after its header section. A 2xx response still does
  ([PR2389](https://github.com/apache/pekko-http/pull/2389)).

* A received `Set-Cookie` header with a negative `Max-Age`, such as `Max-Age=-1`, is now modeled, with the negative
  value in `HttpCookie.maxAge`. A `Max-Age` that is not a number is ignored and the other attributes are kept. Both
  follow [RFC 6265 §5.2.2](https://www.rfc-editor.org/rfc/rfc6265.html#section-5.2.2). Before, the whole header
  was kept as a `RawHeader` ([#2254](https://github.com/apache/pekko-http/issues/2254)).

* The `Link` header parser now accepts unquoted `anchor` values that are valid HTTP tokens and URI references,
  such as `anchor=chapter`, as specified by [RFC 8288 §3](https://www.rfc-editor.org/rfc/rfc8288.html#section-3).
  Quoted anchors are still accepted and the renderer still emits quoted anchors.

* `Uri.addPathSegment` in Java and `Uri.Path.?/` in Scala now always take the string as one literal path segment.
  Before, if the path ended with a slash, the string was parsed as an encoded path, so `a/b` added two segments and
  `100%` failed with an `IllegalUriException`. Pass the segment decoded, and call the method once per segment. In
  Scala, `Path.+` still appends an encoded path
  ([#2448](https://github.com/apache/pekko-http/issues/2448)).

* A carriage return in the `data` of a `ServerSentEvent` now ends a data line when the event is sent, like a line
  feed does, and a carriage return followed by a line feed ends one line. Before, a lone carriage return was sent as it
  is, and the receiver took the text after it for a new line of the event
  ([PR2384](https://github.com/apache/pekko-http/pull/2384)).

* The `Accept`, `Accept-Charset`, `Accept-Encoding`, and `Accept-Language` headers now recognize an uppercase
  `Q` parameter as a quality weight, just like lowercase `q`, as specified by [RFC 9110 §12.4.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-12.4.2).

* The server no longer performs the legacy `h2c` Upgrade for a request that has a body. Such a request is handled as
  a regular HTTP/1.1 request, with the `Upgrade` header field ignored. Before, the connection was switched to HTTP/2
  while the request body was still arriving, so the body did not reach the handler and could be read as HTTP/2
  frames. Requests without a body are upgraded as before
  ([PR2376](https://github.com/apache/pekko-http/pull/2376)).

* `withRangeSupport` now ignores a `Range` field that is sent as more than one field line and sends the full
  response, as it does for a single line with the combined value. Before, the first field line was applied.
  [RFC 9110 §14.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-14.2) allows a server to ignore the field
  ([#2260](https://github.com/apache/pekko-http/issues/2260)).

* The HTTP/1.1 server now sends a `100 Continue` response in front of a `101 Switching Protocols` response when the
  upgrade request carried `Expect: 100-continue` and its entity was not streamed, as RFC 9110 section 7.8 requires.
  Before, such a request was answered with the 101 response alone. A declined upgrade still gets only its final
  response.

* Pekko HTTP now renders modeled `Accept-Encoding` headers in initial HTTP/1.1 and HTTP/2 responses when
  supplied by an application, including when a handler copies the header from the request. The renderer
  does not add this header on its own.

* The HTTP/1 and HTTP/2 renderers no longer send a trailer field named `Content-Length`, `Transfer-Encoding`, `Host`,
  `Connection`, `Keep-Alive`, `Proxy-Connection`, `TE`, `Upgrade`, `Trailer`, `Content-Type`, `Content-Encoding` or
  `Content-Range`. Such a field is left out with a warning. Before, HTTP/1 sent any trailer of a `LastChunk`, and
  HTTP/2 sent `Host`, `Trailer`, `Content-Encoding` and `Content-Range` trailers
  ([#2249](https://github.com/apache/pekko-http/issues/2249)).

* Server `Accept` negotiation now compares media parameter names case-insensitively, per
  [RFC 9110 §5.6.6](https://www.rfc-editor.org/rfc/rfc9110.html#section-5.6.6). Parameter values are compared as
  before, and the public `MediaRange.matches` method and inbound content-type matching are unchanged.

* Rendered `Accept` wildcard media ranges place the quality weight after all media-range parameters, as
  recommended by [RFC 9110 §12.5.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.1).
  Receiving either parameter order remains supported.

* For HTTP/1.1 `OPTIONS *`, the server now builds the effective URI from the request's Host field with an empty
  path and query, as specified by [RFC 9112 §3.3](https://www.rfc-editor.org/rfc/rfc9112.html#section-3.3).
  The effective URI host is no longer `*`. Applications that need to distinguish the literal asterisk target
  can enable `pekko.http.server.raw-request-uri-header` and inspect the unchanged `Raw-Request-URI` value.

* The HTTP/2 client now fails the entity of a response whose trailer section has a pseudo-header field, a
  `Keep-Alive`, `Proxy-Connection`, `Upgrade` or `TE: trailers` field or a field with an invalid name or value, and
  resets the stream with `PROTOCOL_ERROR` if it is still open. Before, a pseudo-header field was delivered as a
  trailer field or failed inside the client, `TE: trailers` was delivered, and in the other cases the response ended
  with a `LastChunk` without any trailer fields. See the
  @ref[HTTP/2 client documentation](../client-side/http2.md#malformed-response-trailers)
  ([#2274](https://github.com/apache/pekko-http/issues/2274)).

* The HTTP/2 server now takes the URI authority of a request without an `:authority` pseudo-header from its `Host`
  header, as a request translated from HTTP/1.1 may only have that header. Before, such a request was dispatched with
  an empty authority, like `https:///path`. A `Host` header that cannot be parsed, or several that name different
  hosts or ports, are answered with `400 Bad Request` in that case. See the
  @ref[HTTP/2 server documentation](../server-side/http2.md)
  ([#2398](https://github.com/apache/pekko-http/issues/2398)).

* `decodeRequest` and `decodeRequestWith` with a built-in decoder now also count the codings of a raw
  `Content-Encoding` header when they reject a request with more than one content coding. Such a request is
  rejected (`415 Unsupported Media Type` by default) instead of being decoded once with every `Content-Encoding`
  header removed. A raw `Content-Encoding` header reaches a route when an application adds it, or when a received
  value could not be parsed. A raw value without codings is not counted.

* Valid `Content-Language` fields are now modeled as Scala `Content-Language` and Java `ContentLanguage` headers when
  modeled header parsing is enabled. Code that previously matched a `RawHeader` can instead match the new type or read
  the header by name. With modeled header parsing disabled, received fields still use `RawHeader`.
  A received field with an ill-formed language tag still falls back to `RawHeader`, but can now log an
  illegal-header warning when `pekko.http.parsing.illegal-header-warnings` is enabled (the default).

* A `Transfer-Encoding` or `TE` value with a coding that starts with the name of a built-in coding, such as `gzipx`,
  or that adds parameters to one, such as `gzip;x=1`, is now modeled as `TransferEncodings.Extension`. Before, such a
  value failed to parse as a modeled header. An HTTP/1 message with such a `Transfer-Encoding` is still rejected
  with `400 Bad Request`; only the error text differs
  ([#2356](https://github.com/apache/pekko-http/issues/2356)).

* The server no longer performs the legacy `h2c` Upgrade for a request whose `HTTP2-Settings` header field has a
  setting with a value outside the range that
  [RFC 9113 §6.5.2](https://www.rfc-editor.org/rfc/rfc9113.html#section-6.5.2) allows, such as
  `SETTINGS_ENABLE_PUSH = 2` or `SETTINGS_MAX_FRAME_SIZE = 100`. Such a request is handled as a regular HTTP/1.1
  request. Before, it was answered with `101 Switching Protocols`
  ([#2284](https://github.com/apache/pekko-http/issues/2284)).

* A bare `Partitioned` attribute in a parsed `Set-Cookie` header is now stored in the typed
  `HttpCookie.partitioned` field instead of the generic `extension` field. If your code detects
  partitioned cookies by inspecting `extension` (`getExtension()` in Java), use `partitioned`
  (`partitioned()` in Java) instead ([PR1562](https://github.com/apache/pekko-http/pull/1562)).

* The `Secure` and `HttpOnly` attributes of a received `Set-Cookie` header are now matched as whole attribute names.
  An attribute with a longer name, such as `Secure-Foo`, is kept as the cookie's `extension`, and `Secure=true` or
  `HttpOnly=1` sets the flag, as [RFC 6265 §5.2.5](https://www.rfc-editor.org/rfc/rfc6265.html#section-5.2.5) and
  §5.2.6 describe. Before, such a header was kept as a `RawHeader`
  ([#2346](https://github.com/apache/pekko-http/issues/2346)).

* When the connection closes or fails before the WebSocket client opening handshake completes,
  the upgrade result now fails with `WebSocketUpgradeConnectionException` (a `RuntimeException`
  subtype), with any underlying transport failure preserved as its cause
  ([PR1964](https://github.com/apache/pekko-http/pull/1964)). See @ref[Client-Side WebSocket Support](../client-side/websocket-support.md).

* When the peer closes the connection in the middle of a WebSocket message without sending a close frame, the stream of
  that message and the incoming message stream now fail, and the close frame has code 1002 (protocol error). Previously
  the truncated message was completed as if it had been received in full. A connection that is closed in the middle of a
  control frame is handled in the same way
  ([#2380](https://github.com/apache/pekko-http/issues/2380)).

* Multipart unmarshallers now recognize the `boundary` parameter name in any ASCII letter case.
  The boundary value remains case-sensitive.

* The WebSocket client now rejects an upgrade response that has more than one `Sec-WebSocket-Protocol` field, or a
  field that lists more than one subprotocol, with an `InvalidUpgradeResponse`. Before, the first subprotocol of the
  first field was taken and the rest was ignored. See
  [RFC 6455 §4.1](https://www.rfc-editor.org/rfc/rfc6455.html#section-4.1) and
  @ref[Client-Side WebSocket Support](../client-side/websocket-support.md#opening-handshake-headers)
  ([#2325](https://github.com/apache/pekko-http/issues/2325)).

* Unmarshalling a strict multipart entity that ends inside a part now always fails with
  `ParsingException: Unexpected end of multipart entity`, as a streamed entity does. Before, it failed with an
  `IllegalStateException` if the rest of the entity was longer than a boundary line
  ([#2369](https://github.com/apache/pekko-http/issues/2369)).

* Empty `Accept-Charset` and `Accept-Language` fields now parse as typed headers with empty range lists,
  rather than as raw headers. Scala and Java constructors also accept empty lists. Response selection is
  unchanged: an empty field continues to use the same negotiation defaults as an absent field.

* The HTTP/1 server now rejects a request whose request target is `*` and whose method is not `OPTIONS` with
  `400 Bad Request`, as the HTTP/2 server already does. Before, the asterisk was read as an authority, and the request
  was dispatched with the URI `//*`. The asterisk-form is only used for a server-wide `OPTIONS` request
  ([RFC 9112 §3.2.4](https://www.rfc-editor.org/rfc/rfc9112.html#section-3.2.4),
  [#2331](https://github.com/apache/pekko-http/issues/2331)).

* The `Basic` and `Bearer` schemes of a received `Authorization` or `Proxy-Authorization` header are now matched as
  whole scheme names that are followed by whitespace, as the `credentials` grammar of
  [RFC 9110 §11.4](https://www.rfc-editor.org/rfc/rfc9110.html#section-11.4) requires. `BearerX` is now modeled as
  `GenericHttpCredentials` with the scheme `BearerX`; before, it was an `OAuth2BearerToken` with the token `X`. A value
  without whitespace after `Basic` or `Bearer` is no longer modeled as Basic or Bearer credentials
  ([#2347](https://github.com/apache/pekko-http/issues/2347)).

* An HTTP/1.1 message with a `Transfer-Encoding` header that the application set, such as `Transfer-Encoding: gzip`,
  is now sent without `Content-Length`, also when its entity has a known length: `chunked` is added as the final
  coding and the body is sent in chunks. Before, both `Transfer-Encoding` and `Content-Length` were rendered, which
  [RFC 9112 §6.2](https://www.rfc-editor.org/rfc/rfc9112.html#section-6.2) forbids. A response with such a header
  and a chunked entity that is known to be empty is framed in the same way; before, it had the header without
  `chunked` and no body. Messages without such a header and HTTP/1.0 exchanges are unchanged
  ([#2334](https://github.com/apache/pekko-http/issues/2334)).

* Built-in marshalling of open-charset media types now respects explicit `Accept-Charset` exclusions.
  A higher-quality wildcard can select an unmentioned standard charset, while a named charset wins a tie.
  If an open-charset representation has no acceptable charset, marshalling tries the other acceptable
  representations and can return `406 Not Acceptable` if none is available. See
  @ref[Marshalling](../common/marshalling.md) for application-controlled charset selection.

* Explicitly decoding a request or response with a built-in coder now removes only its matching outermost content coding.
  Selecting a coder that does not match leaves the message unchanged ([#1507](https://github.com/apache/pekko-http/issues/1507)).

* The HTTP/1 response renderer no longer adds `Content-Length: 0` to an empty 1xx or 304 response. This only changes
  responses to `CONNECT` and to custom methods created without a `contentLengthAllowed` rule; for the other methods
  these responses already had no `Content-Length`. See
  [RFC 9110 §8.6](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.6)
  ([#2337](https://github.com/apache/pekko-http/issues/2337)).

* The built-in `deflate` decoder now fails with `ZipException` at end of input if the active
  zlib-wrapped member has not finished. This applies when decoding requests or responses.
  The stream may already have delivered decoded chunks before this terminal failure. Raw DEFLATE
  and `gzip` decoding are unchanged by this check ([PR1916](https://github.com/apache/pekko-http/pull/1916)).

* A status code can now only be constructed with a value from 100 to 999, the three digits that the status line
  requires ([RFC 9112 §4](https://www.rfc-editor.org/rfc/rfc9112.html#section-4)). The five-argument
  `StatusCodes.custom` factory accepted any integer before, and a response with such a status rendered a status line
  that a recipient cannot parse. Other values now throw an `IllegalArgumentException`
  ([#2338](https://github.com/apache/pekko-http/issues/2338)).

* On server WebSocket upgrades, Pekko HTTP renders the generated `Sec-WebSocket-Accept` response
  header exactly once, even if response processing changes the header list. Application changes
  to `Sec-WebSocket-Protocol`, `Sec-WebSocket-Extensions`, and other headers are not affected
  by this change ([PR1608](https://github.com/apache/pekko-http/pull/1608)).

* A streamed WebSocket text message that contains an unpaired U+DFFF now fails its stream with an
  `IllegalArgumentException`, as the other unpaired low surrogates already did. It was sent as the bytes
  `ED BF BF`, which are not valid UTF-8.

* The server no longer treats a request as a WebSocket opening handshake when one of the required
  `Upgrade: websocket`, `Connection: Upgrade` and `Sec-WebSocket-Version: 13` headers is missing and another one
  of them is repeated. Previously a repeated header made up for a missing one. Such a request now has no
  WebSocket upgrade attribute, like any other incomplete handshake.

* Valid repeated `Connection` field lines in an HTTP/1.1 request or response now appear as one modeled
  header with all options in received order. Previously applications could see only the first modeled field line.
  Connection lifetime is unchanged. HTTP/1.0 still exposes the first modeled field line, while its
  connection handling continues to use all the received options. Other HTTP versions are unchanged.

* Periodic WebSocket keep-alive data (`WebSocketSettings.withPeriodicKeepAliveData`) of more than 125 bytes, the
  payload limit of control frames in RFC 6455 section 5.5, now fails the WebSocket stream with an
  `IllegalArgumentException` when the keep-alive frame is due. Before, the over-long Ping or Pong frame was sent.

* An HTTP/1.x request with explicit `Connection: close` now closes the connection after the final response,
  even if the application sets `Connection: keep-alive` on that response. If an HTTP/1.0 request lists both
  `close` and `keep-alive`, `close` takes precedence. An implicit HTTP/1.0 close without the `close` option can
  still be overridden as before ([PR1601](https://github.com/apache/pekko-http/pull/1601)).

* An empty port and a port with leading zeros are now accepted wherever a URI authority is parsed, as the grammar of
  [RFC 3986 §3.2.3](https://www.rfc-editor.org/rfc/rfc3986.html#section-3.2.3) allows: `Uri("http://example.com:/")`
  no longer throws, and `Host: example.com:` is modeled as `Host(example.com)`. An empty port means no port. Before,
  an HTTP/1 request with such a `Host` header was rejected with `400 Bad Request`, and an HTTP/2 request passed it on
  as a `RawHeader`. An HTTP/2 `:authority` of `:` is now handled like an empty one
  ([#2344](https://github.com/apache/pekko-http/issues/2344)).

* The HTTP/1 server now closes the connection after a response with a strict or default entity when the request's
  custom method does not allow `Content-Length` for the response status, and renders `Connection: close` on it.
  Before, such a response, for example a 205 to a method created with the deprecated `HttpMethod.custom` overload,
  was sent without `Content-Length`, `Transfer-Encoding` or `Connection: close` on a connection that stayed open, so
  the client could not tell where it ended
  ([#2355](https://github.com/apache/pekko-http/issues/2355)).

* Leading zeros no longer change the numbers of a received `Range` or `Content-Range` header either. Before, a
  number with more than 18 digits including the zeros, such as a suffix length of `0000000000000000000005`, was read
  as `999999999999999999` ([#2345](https://github.com/apache/pekko-http/issues/2345)).

* When an ordinary HTTP/1.1 response closes the connection and renders a typed or raw `Upgrade` advertisement,
  the renderer keeps the application's existing `upgrade` connection option alongside `close`. This
  does not switch protocols or change the existing WebSocket handshake. See [RFC 9110 §7.8](https://www.rfc-editor.org/rfc/rfc9110.html#section-7.8).

* The HTTP/1 response renderer now leaves a `Transfer-Encoding` header out of a 1xx response without an entity, as
  it already does for a 204 response, and logs the usual warning for a header that the application set. See
  [RFC 9112 §6.1](https://www.rfc-editor.org/rfc/rfc9112.html#section-6.1)
  ([#2336](https://github.com/apache/pekko-http/issues/2336)).

* The `conditional` directive no longer evaluates `If-Unmodified-Since` for a request with `If-Match: *` when it is
  given a `lastModified` but no `eTag`, per
  [RFC 9110 §13.1.4](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.4). Before, such a request could be
  answered with `412 Precondition Failed` because of the date. A concrete `If-Match` tag list without an `eTag` is
  handled as before ([#2348](https://github.com/apache/pekko-http/issues/2348)).

* HTTP/2 servers now answer otherwise valid requests whose `:method` is a valid HTTP token that is neither
  built in nor registered in the server's parser settings with `501 Not Implemented` instead of
  `400 Bad Request`, as described in [RFC 9110 §9.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-9.1).
  Malformed methods and invalid request targets still receive `400 Bad Request`, HTTP/1.1 behavior is
  unchanged, and recognized methods unsupported by a route continue to use normal routing rejections.
  See @ref[Request methods](../server-side/http2.md#request-methods).

* The SSE event stream parser no longer drops the `id` and `retry` fields of an event that is not dispatched (an
  event without `data`, a heartbeat that is filtered, or an oversized event that is skipped with `log-and-skip` or
  `dead-letter`). They are reported with the next dispatched event, unless that event has such a field itself, and
  do not count towards its `max-event-size`. Before, a block such as `id: 42` or `retry: 3000` on its own was lost.

* For GET routes using `conditional` with range support and a known `Last-Modified`, a date-form `If-Range`
  with a different date now leaves the full response intact. Previously a later date could select a partial
  response. Prefer a strong entity tag for range revalidation.
  See @ref[conditional](../routing-dsl/directives/cache-condition-directives/conditional.md).

* The multipart parser now takes the line end in use (CRLF or LF) from the first boundary line only, that is `--` and
  the boundary at the start of a line. Before, the boundary string anywhere in the preamble decided it, so a preamble
  line that ended in the boundary string with the other line end made the entity fail or unmarshal to zero parts
  ([#2350](https://github.com/apache/pekko-http/issues/2350)).

* `0` is no longer modeled as a date in `If-Modified-Since`, `If-Unmodified-Since`, `Last-Modified` and `Date`. Such
  a field is now a `RawHeader`, like any other value that is not an HTTP-date, so the `conditional` directive ignores
  `If-Unmodified-Since: 0` as [RFC 9110 §13.1.4](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.4) requires.
  Before, it was modeled as `DateTime.MinValue` and the directive answered `412 Precondition Failed`. `Expires: 0`,
  a cookie's `Expires=0` and `If-Range: 0` are modeled as before
  ([#2237](https://github.com/apache/pekko-http/issues/2237)).

* The default HTTP/1 response reason-phrase limit (`pekko.http.parsing.max-response-reason-length`) increased
  from 64 to 512 bytes. Explicit overrides still take precedence
  ([PR1647](https://github.com/apache/pekko-http/pull/1647)).

* `HttpHeader.parse` now accepts standard `asctime` dates with a space-padded single-digit day.
  For example, a valid `Expires` date no longer falls back to an already-expired value.
  Cookie expiry parsing and canonical date rendering are unchanged.

* A received `Link` header with a link-value that has no parameters, such as `Link: <http://example.com/>`, is now
  modeled, as the grammar of [RFC 8288 §3](https://www.rfc-editor.org/rfc/rfc8288.html#section-3) allows. Before,
  the whole header was kept as a `RawHeader`, including its other link-values. The model could already create and
  render such a value ([#2359](https://github.com/apache/pekko-http/issues/2359)).

* An incoming HTTP `Date` with a positive UTC leap second is modeled as the preceding representable
  second on the same day (for example, `23:59:60` becomes `23:59:59`).

* For an absolute `Retry-After`, the parser accepts `23:59:60` on the last day of any calendar
  month from 1972 onward, without checking whether a leap second occurred. It validates the
  original date and weekday, then uses midnight on the following day to avoid shortening the
  requested wait. If rounding would move the deadline into year 10000, the absolute date cannot
  be modeled. As with ordinary HTTP dates, the calendar result can exceed `DateTime.MaxValue`
  (`2199-12-31T23:59:59Z`). `DateTime.plus` and `DateTime.minus` throw `IllegalArgumentException`
  if their calculated epoch millisecond value falls outside the narrower range from
  `DateTime.MinValue` through `DateTime.MaxValue`. Numeric delays and the public `DateTime` type
  are unchanged.

* An incoming `Expires` HTTP-date with a leap-second label accepted by the HTTP-date parser is
  modeled as the preceding representable UTC second, so normalization does not extend the stated
  expiry deadline. `Expires: 0` retains the existing already-expired value. Conditional validators
  and cookie expiry are unchanged.

* A received `Cache-Control` field with no directives is retained as a `RawHeader` without a parse warning.
  This includes an empty value or one containing only list delimiters. See [RFC 9111 §5.2](https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2)
  and [RFC 9110 §5.6.1.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-5.6.1.2). The typed model still
  requires a directive, so a raw field does not hide a later modeled field in typed lookup.

* A received `Content-Encoding` field with no codings is retained as a `RawHeader` without a parse warning.
  The typed `Content-Encoding` header still requires at least one coding.

* The `unknown` placeholder in a received `X-Forwarded-For` header is now matched without regard to case. Before,
  a member such as `Unknown` made the whole header a `RawHeader`, so `extractClientIP` skipped the header and used
  the next source. Now it uses the first member, which is `unknown` if the header starts with the placeholder, as for
  the lowercase spelling ([#2374](https://github.com/apache/pekko-http/issues/2374)).

* Leading zeros no longer change the modeled duration in `Age`, `Cache-Control`, `Access-Control-Max-Age`,
  `Strict-Transport-Security` `max-age`, or a parsed `Set-Cookie` `Max-Age`. The existing upper bound and
  `Retry-After` handling are unchanged.

* `LfuCache` now keeps the sub-millisecond part of `time-to-live` and `time-to-idle`. Before, the durations were
  cut to whole milliseconds, so a duration below one millisecond expired every entry at once.

* A received `Strict-Transport-Security` header with a directive whose name only starts with `includeSubDomains`,
  such as `includeSubDomainsX`, is now modeled, and that directive is ignored like any other unrecognized directive
  ([RFC 6797 §6.1](https://www.rfc-editor.org/rfc/rfc6797.html#section-6.1)). Before, the header was kept as a
  `RawHeader` ([#2362](https://github.com/apache/pekko-http/issues/2362)).

* The default rejection handler now returns `415 Unsupported Media Type` instead of `400 Bad Request`
  for an unsupported request content coding. When the route reports supported concrete codings, the
  `Accept-Encoding` response field lists them and adds `identity;q=0` if uncoded requests are not accepted.
  A `415` for an unsupported content type does not add this field. Update clients or tests that expect
  `400` for an unsupported request content coding. Custom rejection handlers still control their own responses.

* A `Link` header with an extension attribute such as `as=style` now parses to the `Link` model instead of a
  raw header. Scala and Java can also create extension attributes with `LinkParams.extension`.
  The untyped value accessor is non-null. Use the typed optional accessor to distinguish a bare extension
  from an explicitly empty value. Scala callers that exhaustively match the original variants should also
  handle `LinkParams.Extension` when reading modeled headers.
  In a modeled `Link` value, the renderer quotes a `type` hint when another attribute in the same
  value follows it. A `type` hint in the last position renders as before.

* The HTTPS proxy client transport now ignores interim 1xx responses, such as `103 Early Hints`, that a proxy sends
  before its final response to `CONNECT`, as [RFC 9110 §15.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-15.2)
  requires of a client. Before, such a response failed the connection with a `ProxyConnectionFailedException`. A final
  response that is not 2xx still does ([#2383](https://github.com/apache/pekko-http/issues/2383)).

* The default directory listing (`listDirectoryContents`, `getFromBrowseableDirectory`) now percent-encodes file
  names and the listing path in its links. Before, they were only HTML-escaped, so the link of a file or directory
  whose name contains `#`, `?` or `%` led to another resource. The displayed names are unchanged.
* `ServerSentEvent` now allows a `retry` of zero, which the
  [WHATWG Server-Sent Events specification](https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation)
  permits. Before, `retry: 0` in a received event stream failed the stream. The parser now also ignores a `retry` value
  that has anything but ASCII digits, such as `+512`.
* The SSE event stream parser now preserves empty `data:` and bare `data` fields during event assembly
  and counts them toward `pekko.http.sse.max-event-size`, per the
  [WHATWG Server-Sent Events specification](https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation).
  Multiline payloads retain leading, internal, and trailing blank lines, and events with two or more empty
  `data` fields are emitted as newlines even when `pekko.http.sse.emit-empty-events` is `off`. A single
  empty `data` or `data:` field is still treated as a heartbeat and filtered by default unless
  `emit-empty-events` is enabled; partial events produced by `oversized-event-handling = "truncate"` are
  unchanged. See @ref[Server-Sent Events Support](../common/sse-support.md).

* An informational (1xx) response that a request handler returns for an HTTP/2 request is now answered with
  `500 Internal Server Error`, and an error is logged. Before, it was sent as the final `HEADERS` frame of the stream,
  which [RFC 9113 §8.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.1) defines as malformed. See the
  @ref[HTTP/2 server documentation](../server-side/http2.md)
  ([#2397](https://github.com/apache/pekko-http/issues/2397)).
* The SSE event stream parser now ignores an `id` field whose value contains U+0000 NULL, and an `event` field
  with an empty value now resets the event type that was set earlier in the same event, as the
  [WHATWG Server-Sent Events specification](https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation)
  describes. Before, such an id was reported and the empty `event` field was ignored.
* The Java `formFieldList` directive with an unmarshaller now extracts all the values of a repeated form field, as
  `parameterList` does. Before, it only extracted the first one. A request is now rejected if any of the values is
  malformed, or is empty and the unmarshaller does not accept an empty value.

* The server no longer performs the legacy `h2c` Upgrade for a request whose `Connection` header fields do not list
  both the `Upgrade` and the `HTTP2-Settings` connection option, which
  [RFC 7540 §3.2.1](https://www.rfc-editor.org/rfc/rfc7540.html#section-3.2.1) requires the client to send. Such a
  request is handled as a regular HTTP/1.1 request. Before, the `Connection` header was not looked at
  ([#2418](https://github.com/apache/pekko-http/issues/2418)).
* The `conditional` directive no longer adds default `ETag` or `Last-Modified` headers to successful
  (`2xx`) `PUT` responses. Headers supplied explicitly by the route are still preserved. Send validators only
  when the submitted representation data was saved unchanged and the validators describe the new representation,
  as required by [RFC 9110 §9.3.4](https://www.rfc-editor.org/rfc/rfc9110.html#section-9.3.4).
  See @ref[conditional](../routing-dsl/directives/cache-condition-directives/conditional.md).

* The `conditional` directive now skips request precondition evaluation for `OPTIONS` and `TRACE` requests,
  calling the inner route and adding default validator headers instead of returning `412 Precondition Failed`,
  per [RFC 9110 §13.2.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.2.1).
  See @ref[conditional](../routing-dsl/directives/cache-condition-directives/conditional.md).
* The HTTP/2 server now rejects a request with `400 Bad Request` if it has both a non-empty `:authority` and a `Host`
  header that names a different host or port, as recommended by
  [RFC 9113 §8.3.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.3.1). This includes requests from the Pekko
  HTTP client with an absolute URI and a different explicit `Host` header. See
  @ref[HTTP/2](../server-side/http2.md)
  ([PR1535](https://github.com/apache/pekko-http/pull/1535)).

* A `DateTime` created from a millisecond timestamp before 1970 is now rounded down to the full second, as documented.
  Before, it was rounded towards 1970, so `DateTime(-1L)` was `1970-01-01T00:00:00` and not `1969-12-31T23:59:59`.
  The same applies to the results of `plus` and `minus`. Timestamps from 1970 on are unchanged
  ([#2449](https://github.com/apache/pekko-http/issues/2449)).

* The HTTP/1 server now rejects a request with `400 Bad Request` if any of its `Host` headers has a value that cannot
  be parsed, as required by [RFC 9112 §3.2](https://www.rfc-editor.org/rfc/rfc9112.html#section-3.2). Before, such a
  header was passed on as a `RawHeader` if the request also had a valid `Host` header or used HTTP/1.0.
