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

Release notes for Apache Pekko HTTP 2.1.0. See [GitHub Milestone for 2.1.0](https://github.com/apache/pekko-http/milestone/20?closed=1) for a fuller list of changes.

This release is binary compatible with Pekko HTTP 2.0.x. It adds a number of opt-in features and settings, and
brings the handling of many HTTP/1.1, HTTP/2 and WebSocket edge cases in line with the current RFCs. Several of
these changes alter what Pekko HTTP accepts or renders; see the Behavior Changes below and the
@ref:[migration guide](../migration-guide/migration-guide-2.0.x-2.1.x.md) before upgrading from 2.0.x.

The changes released in Pekko HTTP 2.0.1 are not repeated here. Everything else is listed below, including the
changes that have also been backported to the 2.0.x branch since 2.0.1.

### API Compatibility

* `RangeUnit.create` in Java now returns `RangeUnits.BYTES` for ASCII case variants of `bytes`.
  The built-in unit's Java `name()` and Scala `name` now return `bytes` rather than `Bytes`.
  HTTP header rendering is unchanged ([PR1765](https://github.com/apache/pekko-http/pull/1765)).

### Behavior Changes

#### HTTP/1.1 and HTTP/2 changes

* Pekko HTTP now renders modeled `Accept-Encoding` headers in initial HTTP/1.1 and HTTP/2 responses when
  supplied by an application, including when a handler copies the header from the request. The renderer
  does not add this header on its own ([PR1796](https://github.com/apache/pekko-http/pull/1796)).

* HTTP/1 and HTTP/2 servers now reject `QUERY` requests without a usable `Content-Type` with `400 Bad Request`.
  This happens before routing and does not require a directive or setting. Client request construction is unchanged;
  supply an entity with the media type of the query instead of using an untyped request. See the
  @ref[QUERY guide](../routing-dsl/directives/method-directives/query.md) ([PR2056](https://github.com/apache/pekko-http/pull/2056)).

* A header value that contains DEL (`0x7F`) is now rejected. The server answers such an HTTP/1.1 request with
  `400 Bad Request`, and such an HTTP/2 request with a `400` on its stream ([PR2302](https://github.com/apache/pekko-http/pull/2302)).

* The HTTP/1 and HTTP/2 renderers no longer send a trailer field named `Content-Length`, `Transfer-Encoding`, `Host`,
  `Connection`, `Keep-Alive`, `Proxy-Connection`, `TE`, `Upgrade`, `Trailer`, `Content-Type`, `Content-Encoding` or
  `Content-Range`. Such a field is left out with a warning. Before, HTTP/1 sent any trailer of a `LastChunk`, and
  HTTP/2 sent `Host`, `Trailer`, `Content-Encoding` and `Content-Range` trailers
  ([#2249](https://github.com/apache/pekko-http/issues/2249), [PR2500](https://github.com/apache/pekko-http/pull/2500)).

#### HTTP/1.1 changes

* HTTP/1.1: the chunked transfer coding now requires CRLF line ends, as specified in
  [RFC 9112 §7.1](https://www.rfc-editor.org/rfc/rfc9112.html#section-7.1). A bare LF at the end of a
  chunk-size line, at the end of a chunk extension or after the chunk data is no longer accepted. The same
  applies to the trailer section and to the empty line that ends the chunked body, including a line break inside
  a folded trailer value. This applies to requests and to responses; a peer that sends such a message now gets
  an entity stream error ([PR1531](https://github.com/apache/pekko-http/pull/1531), [PR2298](https://github.com/apache/pekko-http/pull/2298)). Bare LF line ends in the start line and the
  header section are rejected as well, see `strict-line-parsing` below.

* HTTP/1.0: a message with a `Transfer-Encoding` header is now rejected, whether or not it also has a
  `Content-Length` header. The server answers such a request with `400 Bad Request` and closes the connection,
  and the client fails such a response ([PR1532](https://github.com/apache/pekko-http/pull/1532)).

* Client: the target host name of an HTTP(S) proxy `CONNECT` must be non-empty and contain only visible ASCII
  characters. A host name with whitespace, control characters or non-ASCII characters is now rejected with an
  `IllegalArgumentException`. This affects host names passed as a `String`, for instance to
  `ClientTransport.connectTo`; an internationalized domain name has to be given in its ASCII (Punycode) form.
  Host names taken from a parsed `Uri` are not affected ([PR1539](https://github.com/apache/pekko-http/pull/1539)).

* HTTP/1.1: a `204 No Content` response is now rendered without `Content-Length` and without
  `Transfer-Encoding` ([PR1595](https://github.com/apache/pekko-http/pull/1595), [PR1832](https://github.com/apache/pekko-http/pull/1832)).

* An HTTP/1.x request with explicit `Connection: close` now closes the connection after the final response,
  even if the application sets `Connection: keep-alive` on that response. If an HTTP/1.0 request lists both
  `close` and `keep-alive`, `close` takes precedence. An implicit HTTP/1.0 close without the `close` option can
  still be overridden as before ([PR1601](https://github.com/apache/pekko-http/pull/1601)).

* HTTP/1.0: the server now ignores `Expect: 100-continue` on an HTTP/1.0 request and does not send an interim
  `100 Continue` response for it ([PR1626](https://github.com/apache/pekko-http/pull/1626)).

* The default HTTP/1 response reason-phrase limit (`pekko.http.parsing.max-response-reason-length`) increased
  from 64 to 512 bytes. Explicit overrides still take precedence
  ([PR1647](https://github.com/apache/pekko-http/pull/1647)).

* For HTTP/1.1 `OPTIONS *`, the server now builds the effective URI from the request's Host field with an empty
  path and query, as specified by [RFC 9112 §3.3](https://www.rfc-editor.org/rfc/rfc9112.html#section-3.3).
  The effective URI host is no longer `*`. Applications that need to distinguish the literal asterisk target
  can enable `pekko.http.server.raw-request-uri-header` and inspect the unchanged `Raw-Request-URI` value ([PR1724](https://github.com/apache/pekko-http/pull/1724)).

* Valid repeated `Connection` field lines in an HTTP/1.1 request or response now appear as one modeled
  header with all options in received order. Previously applications could see only the first modeled field line.
  Connection lifetime is unchanged. HTTP/1.0 still exposes the first modeled field line, while its
  connection handling continues to use all the received options. Other HTTP versions are unchanged ([PR1805](https://github.com/apache/pekko-http/pull/1805)).

* When an ordinary HTTP/1.1 response closes the connection and renders a typed or raw `Upgrade` advertisement,
  the renderer keeps the application's existing `upgrade` connection option alongside `close`. This
  does not switch protocols or change the existing WebSocket handshake. See [RFC 9110 §7.8](https://www.rfc-editor.org/rfc/rfc9110.html#section-7.8) ([PR1886](https://github.com/apache/pekko-http/pull/1886)).

* HTTP/1.1: `max-header-value-length` now also applies to the value of a `Content-Length` header. A longer
  value, for instance one padded with leading zeros or whitespace, is rejected like any other header value
  that is too long; the server answers with `431 Request Header Fields Too Large` ([PR2291](https://github.com/apache/pekko-http/pull/2291)).

* HTTP/1.1: the chunk size of a chunked message is now limited in length. A chunk size whose digits and
  trailing whitespace are longer than 16 + `max-chunk-ext-length` characters (272 by default) fails the entity
  stream. No setting is added ([PR2292](https://github.com/apache/pekko-http/pull/2292)).

* A repeated `Content-Length` or `Content-Type` header with the same value as the first one now counts towards
  `max-header-count`, in a message and, for `Content-Type`, in a multipart body part. The repeated header is
  still dropped. A message that was only under the limit because such repeats were not counted is now rejected
  ([PR2293](https://github.com/apache/pekko-http/pull/2293)).

* HTTP/1.1: chunk extensions are now checked against the `chunk-ext` grammar of
  [RFC 9112 §7.1.1](https://www.rfc-editor.org/rfc/rfc9112.html#section-7.1.1). An extension that does not
  follow it, such as `;a=`, `;a b`, an unterminated quoted value, an unquoted value containing `/` or `=`, or a
  trailing `;`, fails the entity stream. Previously everything after the `;` up to the line end was accepted
  ([PR2299](https://github.com/apache/pekko-http/pull/2299)).

* The HTTP/1 parser now requires CRLF line ends in the start-line (request-line or status-line) and the header
  section. A message with a bare LF line end there is rejected: the server answers such a request with
  `400 Bad Request`, and the client fails such a response. Bare LF line ends were accepted before, as RFC 9112
  section 2.2 permits, but a peer or intermediary that only recognizes CRLF can then disagree about where a header
  line or the header section ends. Set `pekko.http.parsing.strict-line-parsing = off` to restore the previous
  behavior ([PR2371](https://github.com/apache/pekko-http/pull/2371)).

* The HTTP/1 client now reads the content of a non-2xx response to a `CONNECT` request as its `Content-Length` or
  `Transfer-Encoding` says, and delivers it as the entity of that response. Before, every response to `CONNECT` was
  taken to end after its header section. A 2xx response still does
  ([PR2389](https://github.com/apache/pekko-http/pull/2389)).

* The HTTP/1 renderers now also leave out a header whose rendered name or value contains a control character other
  than HTAB, or DEL, and a `RawHeader` or custom header whose name is empty or not a token. Before, only CR, LF and NUL
  were checked. A warning is logged as for those. A chunk extension with such a character is left out as well
  ([PR2391](https://github.com/apache/pekko-http/pull/2391)).

* The HTTP/1 server now rejects a request with `400 Bad Request` if any of its `Host` headers has a value that cannot
  be parsed, as required by [RFC 9112 §3.2](https://www.rfc-editor.org/rfc/rfc9112.html#section-3.2). Before, such a
  header was passed on as a `RawHeader` if the request also had a valid `Host` header or used HTTP/1.0
  ([PR2453](https://github.com/apache/pekko-http/pull/2453)).

* The HTTP/1 parser now rejects a header line with an empty field name, such as `: value`, like a header name with
  an illegal character: a request is answered with `400 Bad Request`, a response fails, and a trailer fails the entity
  stream. This also applies to the headers of a multipart body part. Before, such a line became a `RawHeader` with an
  empty name. Set `pekko.http.parsing.illegal-response-header-name-processing-mode` to `warn` or `ignore` to keep it.
  HTTP/2 fields are not affected ([#2246](https://github.com/apache/pekko-http/issues/2246),
  [PR2477](https://github.com/apache/pekko-http/pull/2477)).

* `HttpHeader.parse` now returns an error for an empty header name (and throws an `IllegalHeaderException` in Java), as
  for a name with an illegal character. Before, it returned a `RawHeader` with an empty name. The `addHeader` request
  building helper that takes a name and a value fails for such a name as well
  ([PR2624](https://github.com/apache/pekko-http/pull/2624)).

* The HTTP/1 server now rejects a request line without a request target, such as `GET  HTTP/1.1` with two spaces,
  with `400 Bad Request`. Before, the empty target was accepted and the request was dispatched as a request for the
  root path. No form of the request target is empty
  ([RFC 9112 §3.2](https://www.rfc-editor.org/rfc/rfc9112.html#section-3.2),
  [#2248](https://github.com/apache/pekko-http/issues/2248), [PR2478](https://github.com/apache/pekko-http/pull/2478)).

* The HTTP/1 server now rejects a request whose request target is `*` and whose method is not `OPTIONS` with
  `400 Bad Request`, as the HTTP/2 server already does. Before, the asterisk was read as an authority, and the request
  was dispatched with the URI `//*`. The asterisk-form is only used for a server-wide `OPTIONS` request
  ([RFC 9112 §3.2.4](https://www.rfc-editor.org/rfc/rfc9112.html#section-3.2.4),
  [#2331](https://github.com/apache/pekko-http/issues/2331), [PR2479](https://github.com/apache/pekko-http/pull/2479)).

* The HTTP/1 server now rejects a request whose request target is only an authority, such as `GET 127.0.0.1:80`, and
  whose method is not `CONNECT` with `400 Bad Request`. Before, an IP address or a host name without a port was accepted
  and became the authority of the request URI. The authority-form is only used for `CONNECT` requests ([RFC 9112 §3.2.3](https://www.rfc-editor.org/rfc/rfc9112.html#section-3.2.3),
  [PR2657](https://github.com/apache/pekko-http/pull/2657)).

* An HTTP/1.1 message with a `Transfer-Encoding` header that the application set, such as `Transfer-Encoding: gzip`,
  is now sent without `Content-Length`, also when its entity has a known length: `chunked` is added as the final
  coding and the body is sent in chunks. Before, both `Transfer-Encoding` and `Content-Length` were rendered, which
  [RFC 9112 §6.2](https://www.rfc-editor.org/rfc/rfc9112.html#section-6.2) forbids. A response with such a header
  and a chunked entity that is known to be empty is framed in the same way; before, it had the header without
  `chunked` and no body. Messages without such a header and HTTP/1.0 exchanges are unchanged
  ([#2334](https://github.com/apache/pekko-http/issues/2334), [PR2480](https://github.com/apache/pekko-http/pull/2480)).

* The HTTP/1 response renderer now leaves a `Transfer-Encoding` header out of a 1xx response without an entity, as
  it already does for a 204 response, and logs the usual warning for a header that the application set. See
  [RFC 9112 §6.1](https://www.rfc-editor.org/rfc/rfc9112.html#section-6.1)
  ([#2336](https://github.com/apache/pekko-http/issues/2336), [PR2481](https://github.com/apache/pekko-http/pull/2481)).

* The HTTP/1 server now closes the connection after a response with a strict or default entity when the request's
  custom method does not allow `Content-Length` for the response status, and renders `Connection: close` on it.
  Before, such a response, for example a 205 to a method created with the deprecated `HttpMethod.custom` overload,
  was sent without `Content-Length`, `Transfer-Encoding` or `Connection: close` on a connection that stayed open, so
  the client could not tell where it ended
  ([#2355](https://github.com/apache/pekko-http/issues/2355), [PR2482](https://github.com/apache/pekko-http/pull/2482)).

* The HTTPS proxy client transport now ignores interim 1xx responses, such as `103 Early Hints`, that a proxy sends
  before its final response to `CONNECT`, as [RFC 9110 §15.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-15.2)
  requires of a client. Before, such a response failed the connection with a `ProxyConnectionFailedException`. A final
  response that is not 2xx still does ([#2383](https://github.com/apache/pekko-http/issues/2383),
  [PR2512](https://github.com/apache/pekko-http/pull/2512)).

* The HTTP/1.1 server now sends a `100 Continue` response in front of a `101 Switching Protocols` response when the
  upgrade request carried `Expect: 100-continue` and its entity was not streamed, as RFC 9110 section 7.8 requires.
  Before, such a request was answered with the 101 response alone. A declined upgrade still gets only its final
  response ([PR2514](https://github.com/apache/pekko-http/pull/2514)).

* The HTTP/1 server now ignores one empty line (CRLF) before a request line, as
  [RFC 9112 §2.2](https://www.rfc-editor.org/rfc/rfc9112.html#section-2.2) recommends for clients that send an extra
  CRLF after a request body. Before, such a request was answered with `501 Not Implemented`. More than one empty
  line is still rejected, and a bare LF counts as the empty line only with `strict-line-parsing = off`
  ([#2247](https://github.com/apache/pekko-http/issues/2247), [PR2529](https://github.com/apache/pekko-http/pull/2529)).

* The HTTP/1 renderers now leave out a chunk extension (`HttpEntity.Chunk(data, extension)`, `LastChunk(extension)`)
  that does not match the `chunk-ext` grammar of
  [RFC 9112 §7.1.1](https://www.rfc-editor.org/rfc/rfc9112.html#section-7.1.1), which is `name` or `name=value`,
  separated by `;`. Free text such as `Chunk(data, "some note")` was sent before and is now left out. The chunk itself
  is still sent, and a warning with the first extension that is left out is logged for each message. Before, only
  extensions with a control character or DEL were left out, without a warning
  ([#2335](https://github.com/apache/pekko-http/issues/2335), [PR2542](https://github.com/apache/pekko-http/pull/2542)).

* The HTTP/1 response renderer no longer adds `Content-Length: 0` to an empty 1xx or 304 response. This only changes
  responses to `CONNECT` and to custom methods created without a `contentLengthAllowed` rule; for the other methods
  these responses already had no `Content-Length`. See
  [RFC 9110 §8.6](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.6)
  ([#2337](https://github.com/apache/pekko-http/issues/2337), [PR2543](https://github.com/apache/pekko-http/pull/2543)).

* The HTTP/1.1 client now fails a request that is answered with `101 Switching Protocols` at once, with an error that
  says so. Before, the client skipped the 101 response and waited for another one, so the request failed only when the
  connection was closed or timed out, or with an error about the first bytes of the new protocol. The client-side
  WebSocket API is not affected
  ([#2382](https://github.com/apache/pekko-http/issues/2382), [PR2553](https://github.com/apache/pekko-http/pull/2553)).

* The HTTP/1.1 client now accepts a response whose status code is an unregistered value from 600 to 999. The
  response keeps its code and is delivered as a failure that can carry content, as
  [RFC 9110 §15](https://www.rfc-editor.org/rfc/rfc9110.html#section-15) recommends for an invalid status code.
  Before, such a response failed the request with "Illegal response status code". Codes below 100 are still rejected,
  and HTTP/2 is unchanged
  ([#2417](https://github.com/apache/pekko-http/issues/2417), [PR2557](https://github.com/apache/pekko-http/pull/2557)).

* The HTTP/1 renderers now render several `Transfer-Encoding` headers that the application set as one field, and add
  `chunked` to it once, as the final coding. Before, `chunked` was added to each of these headers, but
  [RFC 9112 §6.1](https://www.rfc-editor.org/rfc/rfc9112.html#section-6.1) allows it only once. A message whose
  transfer coding is left out, because its name is not allowed in a header, is now framed as without the coding
  ([#2354](https://github.com/apache/pekko-http/issues/2354), [PR2564](https://github.com/apache/pekko-http/pull/2564)).

#### HTTP/2 changes

* The HTTP/2 client now stops sending requests on a connection when the server sends a graceful `GOAWAY` frame.
  Responses that the server still delivers can finish. A managed client sends later requests on a new connection,
  once these responses have been received. Before, the frame was ignored. See the
  @ref[HTTP/2 client documentation](../client-side/http2.md#peer-initiated-connection-retirement)
  ([PR1445](https://github.com/apache/pekko-http/pull/1445)).

* HTTP/2: stricter validation of what a peer sends. The first frame of a connection has to be a non-ACK
  `SETTINGS` frame ([PR1457](https://github.com/apache/pekko-http/pull/1457)), an HPACK dynamic table size update is only accepted at the start of a header
  block ([PR1425](https://github.com/apache/pekko-http/pull/1425)), the HPACK Huffman padding rules are enforced ([PR1424](https://github.com/apache/pekko-http/pull/1424)) and a
  `WINDOW_UPDATE` frame longer than 4 octets is rejected ([PR2300](https://github.com/apache/pekko-http/pull/2300)), as is a `HEADERS` or `PUSH_PROMISE` frame whose
  padding exceeds its payload ([PR2343](https://github.com/apache/pekko-http/pull/2343)). Violations are connection errors.

* HTTP/2 server: the `content-length` declared by a request is now checked against the DATA frames received.
  If they do not match, the stream is reset with `RST_STREAM(PROTOCOL_ERROR)` and a request entity that has
  already been dispatched fails with an `EntityStreamException`. Other streams on the connection are not
  affected ([PR1534](https://github.com/apache/pekko-http/pull/1534)). The client now checks responses in the same way: a response with less or
  more content than its `content-length` announces has an entity that fails, instead of being delivered as a
  complete response ([PR2411](https://github.com/apache/pekko-http/pull/2411)).

* The HTTP/2 server now rejects a request with `400 Bad Request` if it has both a non-empty `:authority` and a `Host`
  header that names a different host or port, as recommended by
  [RFC 9113 §8.3.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.3.1). This includes requests from the Pekko
  HTTP client with an absolute URI and a different explicit `Host` header. See
  @ref[HTTP/2](../server-side/http2.md)
  ([PR1535](https://github.com/apache/pekko-http/pull/1535)).

* `pekko.http.server.http2.max-concurrent-streams = 0` is now rejected when the settings are created, instead
  of failing later with an `ArithmeticException` ([PR1582](https://github.com/apache/pekko-http/pull/1582)).

* HTTP/2: the names of trailer fields supplied through the trailer attribute are now sent in lowercase
  ([PR1661](https://github.com/apache/pekko-http/pull/1661)).

* The HTTP/2 server now closes a connection gracefully when the client sends a `GOAWAY` frame: it sends its own
  `GOAWAY`, refuses streams that the client opens afterwards, and closes the connection once the requests in flight
  have completed. Before, the frame was ignored and new streams were still served. See the
  @ref[HTTP/2 server documentation](../server-side/http2.md)
  ([PR1669](https://github.com/apache/pekko-http/pull/1669)).

* HTTP/2: a response to a `HEAD` request no longer gets a synthesized `content-length: 0`, which matches
  HTTP/1.1. A known positive length is still sent ([PR1737](https://github.com/apache/pekko-http/pull/1737)).

* HTTP/2: the response to a `HEAD` request that upgrades the connection with the legacy `h2c` Upgrade no longer has
  content. Before, the server sent the entity of the response in `DATA` frames, which
  [RFC 9110 §9.3.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-9.3.2) does not allow
  ([PR2608](https://github.com/apache/pekko-http/pull/2608)).

* HTTP/2 servers now answer otherwise valid requests whose `:method` is a valid HTTP token that is neither
  built in nor registered in the server's parser settings with `501 Not Implemented` instead of
  `400 Bad Request`, as described in [RFC 9110 §9.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-9.1).
  Malformed methods and invalid request targets still receive `400 Bad Request`, HTTP/1.1 behavior is
  unchanged, and recognized methods unsupported by a route continue to use normal routing rejections.
  See @ref[Request methods](../server-side/http2.md#request-methods) ([PR1813](https://github.com/apache/pekko-http/pull/1813)).

* HTTP/2 servers now answer a `CONNECT` request with `400 Bad Request` on its stream, as HTTP/1.1 servers do. Before, a
  well-formed one, which has no `:scheme` and `:path`
  ([RFC 9113 §8.5](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.5)), closed the connection and failed the
  other requests on it, and a malformed one with `:scheme` and `:path` was passed on to the application. `CONNECT` is
  still not supported ([#2392](https://github.com/apache/pekko-http/issues/2392),
  [PR2620](https://github.com/apache/pekko-http/pull/2620)).

* HTTP/2 client: a request with a known-empty entity only gets an automatic `content-length: 0` when its method
  expects content, as the HTTP/1.1 renderer already does. Empty `GET`, `HEAD` and `DELETE` requests are sent
  without `content-length`; an empty `POST` still carries it ([PR1888](https://github.com/apache/pekko-http/pull/1888)).

* The configured `max-content-length` now applies to an HTTP/2 request or response entity that declares a
  `content-length`, as it does for HTTP/1.1. Before, HTTP/2 entities were not limited. A request whose declared length
  is over the limit fails its entity with an `EntityStreamSizeException` when the entity is first read, and the
  server can still send the `413 Content Too Large` response, after which the stream is reset with `NO_ERROR`. An
  HTTP/2 entity without a `content-length`, like a gRPC stream, is not limited unless the application calls
  `withSizeLimit`; `withoutSizeLimit` lifts the limit
  ([PR2301](https://github.com/apache/pekko-http/pull/2301)).

* `pekko.http.server.parsing.max-uri-length` now also applies to the `:path` pseudo-header of an HTTP/2 request.
  A request with a longer `:path` is answered with `414 URI Too Long` on its stream, as an HTTP/1.1 request with an
  over-long request target is; before, the limit was not applied to HTTP/2
  ([PR2304](https://github.com/apache/pekko-http/pull/2304)).

* HTTP/2 server: cancelling the request entity after the response has been sent now resets the stream with
  `RST_STREAM(NO_ERROR)` instead of `CANCEL`, which tells the client that the response it got stands
  ([PR2358](https://github.com/apache/pekko-http/pull/2358)).

* HTTP/2 server: when the application cancels the entity of a request before its response has ended, the stream
  is kept for the response instead of being reset with `RST_STREAM(CANCEL)`, which dropped the response. This
  includes the `413` for an entity over its size limit. Data the client still sends is dropped, and once the
  response has been sent the stream is reset with `RST_STREAM(NO_ERROR)` unless the client has ended the request.
  Such a stream now counts against `max-concurrent-streams` until it is answered, and graceful shutdown waits for
  its response ([PR2365](https://github.com/apache/pekko-http/pull/2365)).

* HTTP/2 server: when a request is answered without its entity being read, the stream is now ended once the stream
  subscription timeout (`pekko.stream.materializer.subscription-timeout.timeout`, 5 seconds by default) has passed
  after the response. It is reset with `RST_STREAM(NO_ERROR)` unless the client has ended the request. Before, such a
  stream could stay open and count against `max-concurrent-streams` for as long as the connection lived. An
  application that reads the request entity after it has sent the response has to subscribe to the entity within
  that time, otherwise the entity fails. This applies when the subscription timeout `mode` is `cancel`, the default.
  See @ref[Implications of the streaming nature of Request/Response Entities](../implications-of-streaming-http-entity.md)
  ([PR2368](https://github.com/apache/pekko-http/pull/2368)).

* The server no longer performs the legacy `h2c` Upgrade for a request that has a body. Such a request is handled as
  a regular HTTP/1.1 request, with the `Upgrade` header field ignored. Before, the connection was switched to HTTP/2
  while the request body was still arriving, so the body did not reach the handler and could be read as HTTP/2
  frames. Requests without a body are upgraded as before
  ([PR2376](https://github.com/apache/pekko-http/pull/2376)).

* The HTTP/2 client now delivers every final response to a `HEAD` request with a known-empty strict entity. Before, a
  response whose `HEADERS` frame did not end the stream had a chunked entity, with the fields of a trailer section in
  its `LastChunk`. Such trailer fields are now dropped, and `DATA` with content after a `HEAD` response resets the
  stream with `PROTOCOL_ERROR`. The client also rejects a `:status` pseudo-header that follows `content-type` or
  `content-length`, as it already did after any other header field. See the
  @ref[HTTP/2 client documentation](../client-side/http2.md#malformed-response-trailers)
  ([PR2426](https://github.com/apache/pekko-http/pull/2426)).

* The HTTP/2 client now completes a request whose stream the server resets before the response headers, with a
  generated `503 Service Unavailable` response for `REFUSED_STREAM` and `502 Bad Gateway` for other error codes.
  Before, such a reset was treated as a connection error (`GOAWAY(PROTOCOL_ERROR)`) if the request had been sent
  completely, and otherwise the request never completed. See the @ref[HTTP/2 client documentation](../client-side/http2.md)
  ([#2282](https://github.com/apache/pekko-http/issues/2282), [PR2440](https://github.com/apache/pekko-http/pull/2440)).

* The HTTP/2 client now releases the stream of a response with `Content-Length: 0` that ends with trailers. Before,
  the stream counted towards the server's limit of concurrent streams until the connection closed
  ([PR2440](https://github.com/apache/pekko-http/pull/2440)).

* The handler of an HTTP/2 server binding now runs on the dispatcher of the materializer that the binding was made
  with, as an HTTP/1.1 handler does. Before, it ran on the default dispatcher of the actor system. This moves HTTP/2
  handlers to another dispatcher for bindings with a materializer on its own dispatcher, and for applications that
  set `pekko.stream.materializer.dispatcher`. Nothing changes for bindings that use the system materializer while
  that setting has its default value ([PR2470](https://github.com/apache/pekko-http/pull/2470)).

* A received HTTP/2 `SETTINGS_MAX_FRAME_SIZE` outside of 2^14 to 2^24-1, or a `SETTINGS_ENABLE_PUSH` other than 0 or 1,
  now fails the connection with a `GOAWAY` frame of type `PROTOCOL_ERROR` instead of being acknowledged, as
  [RFC 9113 §6.5.2](https://www.rfc-editor.org/rfc/rfc9113.html#section-6.5.2) requires. A client also does this when
  a server sends `SETTINGS_ENABLE_PUSH` with the value 1. Before, an out-of-range frame size was used for outgoing
  frames
  ([#2229](https://github.com/apache/pekko-http/issues/2229), [PR2471](https://github.com/apache/pekko-http/pull/2471)).

* An HTTP/2 `HEADERS` frame that opens a stream which the peer cannot open now fails the connection with a `GOAWAY`
  frame of type `PROTOCOL_ERROR`, as [RFC 9113 §5.1.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-5.1.1)
  requires for an unexpected stream identifier. Before, the server handled a request on an even-numbered stream, and
  the client emitted a response for a stream that it had not opened
  ([#2231](https://github.com/apache/pekko-http/issues/2231), [PR2472](https://github.com/apache/pekko-http/pull/2472)).

* An HTTP/2 `DATA` or `PRIORITY` frame with a stream identifier of 0 now fails the connection with a `GOAWAY` frame
  of type `PROTOCOL_ERROR`, on the server and on the client, as [RFC 9113 §6.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-6.1)
  and [§6.3](https://www.rfc-editor.org/rfc/rfc9113.html#section-6.3) require. Before, such a `DATA` frame was dropped
  and such a `PRIORITY` frame was handed to the prioritizer
  ([#2232](https://github.com/apache/pekko-http/issues/2232), [PR2473](https://github.com/apache/pekko-http/pull/2473)).

* An HTTP/2 request or response with a `Keep-Alive`, `Proxy-Connection` or `Upgrade` header is now treated as
  malformed, as [RFC 9113 §8.2.2](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.2.2) requires for
  connection-specific header fields: the server answers such a request with `400 Bad Request` on its stream, and the
  client fails the connection with a `GOAWAY` frame of type `PROTOCOL_ERROR`, as it does for other malformed response
  header fields. Before, only `Connection`, `Transfer-Encoding` and a `TE` other than `trailers` were rejected
  ([#2233](https://github.com/apache/pekko-http/issues/2233), [PR2474](https://github.com/apache/pekko-http/pull/2474)).

* The HTTP/2 client now also treats a response with a `TE: trailers` header as malformed and fails the connection with
  a `GOAWAY` frame of type `PROTOCOL_ERROR`, as it does for any other `TE` value. Only a request may have a `TE`
  header, see [RFC 9113 §8.2.2](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.2.2). Before, the header was
  passed on to the application ([PR2579](https://github.com/apache/pekko-http/pull/2579)).

* HTTP/2 `WINDOW_UPDATE` frames that arrive for a stream before its response has started, and together take the
  stream's flow-control window above 2^31-1, now reset the stream with `FLOW_CONTROL_ERROR` when the overflowing frame
  arrives, see [RFC 9113 §6.9.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-6.9.1). Before, the sum of two
  large increments could wrap to a negative window, so that the response data was never sent and no error was reported
  ([#2234](https://github.com/apache/pekko-http/issues/2234), [PR2475](https://github.com/apache/pekko-http/pull/2475)).

* `pekko.http.server.http2.frame-type-throttle` with the frame type `reset`, which is the default, now also limits how
  many streams the server resets itself because of a stream error of the client, for example a `content-length` that does
  not match the request body. Requests that the server answers with an error response, such as `400 Bad Request`, are not
  counted. The streams that are counted have a budget of their own, with the same cost, burst and interval. When it is
  exceeded, the connection is closed with `GOAWAY(ENHANCE_YOUR_CALM)`. Before, only the `RST_STREAM` frames of the client
  were counted ([PR2630](https://github.com/apache/pekko-http/pull/2630)).

* The HTTP/2 client now fails the entity of a response whose trailer section has a pseudo-header field, a
  `Keep-Alive`, `Proxy-Connection`, `Upgrade` or `TE: trailers` field or a field with an invalid name or value, and
  resets the stream with `PROTOCOL_ERROR` if it is still open. Before, a pseudo-header field was delivered as a
  trailer field or failed inside the client, `TE: trailers` was delivered, and in the other cases the response ended
  with a `LastChunk` without any trailer fields. See the
  @ref[HTTP/2 client documentation](../client-side/http2.md#malformed-response-trailers)
  ([#2274](https://github.com/apache/pekko-http/issues/2274), [PR2495](https://github.com/apache/pekko-http/pull/2495)).

* The server no longer performs the legacy `h2c` Upgrade for a request whose `HTTP2-Settings` header field has a
  setting with a value outside the range that
  [RFC 9113 §6.5.2](https://www.rfc-editor.org/rfc/rfc9113.html#section-6.5.2) allows, such as
  `SETTINGS_ENABLE_PUSH = 2` or `SETTINGS_MAX_FRAME_SIZE = 100`. Such a request is handled as a regular HTTP/1.1
  request. Before, it was answered with `101 Switching Protocols`
  ([#2284](https://github.com/apache/pekko-http/issues/2284), [PR2496](https://github.com/apache/pekko-http/pull/2496)).

* The server no longer performs the legacy `h2c` Upgrade for a request whose `Connection` header fields list the
  `close` connection option, since the connection has to be closed after the response to such a request. The request is
  handled as a regular HTTP/1.1 request. Before, the server sent `101 Switching Protocols` and closed the connection
  without a response to the request
  ([PR2609](https://github.com/apache/pekko-http/pull/2609)).

* An HTTP/2 frame of an unknown type that arrives between the frames of a field block (after a `HEADERS`,
  `PUSH_PROMISE` or `CONTINUATION` frame without `END_HEADERS`) now fails the connection with a `GOAWAY` frame of type
  `PROTOCOL_ERROR`, as [RFC 9113 §5.5](https://www.rfc-editor.org/rfc/rfc9113.html#section-5.5) requires. Before, the
  frame was ignored there, as it still is everywhere else
  ([#2330](https://github.com/apache/pekko-http/issues/2330), [PR2497](https://github.com/apache/pekko-http/pull/2497)).

* The HTTP/2 server now takes the URI authority of a request without an `:authority` pseudo-header from its `Host`
  header, as a request translated from HTTP/1.1 may only have that header. Before, such a request was dispatched with
  an empty authority, like `https:///path`. A `Host` header that cannot be parsed, or several that name different
  hosts or ports, are answered with `400 Bad Request` in that case. See the
  @ref[HTTP/2 server documentation](../server-side/http2.md)
  ([#2398](https://github.com/apache/pekko-http/issues/2398), [PR2499](https://github.com/apache/pekko-http/pull/2499)).

* An informational (1xx) response that a request handler returns for an HTTP/2 request is now answered with
  `500 Internal Server Error`, and an error is logged. Before, it was sent as the final `HEADERS` frame of the stream,
  which [RFC 9113 §8.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.1) defines as malformed. See the
  @ref[HTTP/2 server documentation](../server-side/http2.md)
  ([#2397](https://github.com/apache/pekko-http/issues/2397), [PR2556](https://github.com/apache/pekko-http/pull/2556)).

* HTTP/2: when an entity fails because its connection was shut down, the exception now has the reason as its cause, if
  the reason is known: a `TimeoutException` for a deadline like the `completion-timeout` of the client or the one
  passed to `ServerBinding.terminate()`, or the failure with which the network side was cancelled. The type
  (`IllegalStateException`) and the message are unchanged
  ([#1502](https://github.com/apache/pekko-http/issues/1502))
  ([PR2584](https://github.com/apache/pekko-http/pull/2584)).

* HTTP/2 server: when the client closes the connection before the application has read the complete request, the request
  entity now fails with an `IllegalStateException`. Before, it completed, so that an upload that was cut off looked
  complete, as it already did not over HTTP/1.1 and for a response entity of the HTTP/2 client. This also applies to a
  request that was received completely but was not read yet: before, the part that was not read was lost without an error
  ([PR2621](https://github.com/apache/pekko-http/pull/2621)).

* The server no longer performs the legacy `h2c` Upgrade for a request whose `Connection` header fields do not list
  both the `Upgrade` and the `HTTP2-Settings` connection option, which
  [RFC 7540 §3.2.1](https://www.rfc-editor.org/rfc/rfc7540.html#section-3.2.1) requires the client to send. Such a
  request is handled as a regular HTTP/1.1 request. Before, the `Connection` header was not looked at
  ([#2418](https://github.com/apache/pekko-http/issues/2418), [PR2558](https://github.com/apache/pekko-http/pull/2558)).

* After an `h2c` Upgrade, the server no longer drops the response to the upgrade request when the client sends a later
  request or a `GOAWAY` frame, or when `max-connection-age` is reached, before that response has started. Before, a
  later request left the upgrade request without a response, and a graceful shutdown closed the connection at once
  ([PR2583](https://github.com/apache/pekko-http/pull/2583)).

* `ServerBinding.terminate()` now also terminates connections that were switched to HTTP/2 with an `h2c` Upgrade, like
  all other HTTP/2 connections: the server sends a `GOAWAY` frame, refuses new requests and closes the connection once
  the requests in flight are answered, or at the deadline. Before, such connections stayed open and served further
  requests after the termination had completed
  ([#638](https://github.com/apache/pekko-http/issues/638))
  ([PR2604](https://github.com/apache/pekko-http/pull/2604)).

* The HPACK encoder now uses a dynamic table of at most 4096 octets, the default size, also when the peer announces a
  larger `SETTINGS_HEADER_TABLE_SIZE`. The setting is only an upper limit, and the encoder may use a smaller table
  ([RFC 7541 §4.2](https://www.rfc-editor.org/rfc/rfc7541.html#section-4.2)). Before, the encoder used the size that
  the peer announced, whatever it was. A smaller limit of the peer is applied as before
  ([PR2656](https://github.com/apache/pekko-http/pull/2656)).

#### WebSocket changes

* WebSocket routing now matches subprotocol names exactly, including their case. A request offering `Chat`
  no longer selects a route for `chat` ([PR1469](https://github.com/apache/pekko-http/pull/1469)).

* On server WebSocket upgrades, Pekko HTTP renders the generated `Sec-WebSocket-Accept` response
  header exactly once, even if response processing changes the header list. Application changes
  to `Sec-WebSocket-Protocol`, `Sec-WebSocket-Extensions`, and other headers are not affected
  by this change ([PR1608](https://github.com/apache/pekko-http/pull/1608)).

* The default rejection for a WebSocket handshake that offers an unsupported version now includes
  `Sec-WebSocket-Version: 13`. The status is still `400 Bad Request` ([PR1818](https://github.com/apache/pekko-http/pull/1818)).

* When the connection closes or fails before the WebSocket client opening handshake completes,
  the upgrade result now fails with `WebSocketUpgradeConnectionException` (a `RuntimeException`
  subtype), with any underlying transport failure preserved as its cause
  ([PR1964](https://github.com/apache/pekko-http/pull/1964)). See @ref[Client-Side WebSocket Support](../client-side/websocket-support.md).

* When the peer closes the connection in the middle of a WebSocket message without sending a close frame, the stream of
  that message and the incoming message stream now fail, and the close frame has code 1002 (protocol error). Previously
  the truncated message was completed as if it had been received in full. A connection that is closed in the middle of a
  control frame is handled in the same way
  ([#2380](https://github.com/apache/pekko-http/issues/2380), [PR2461](https://github.com/apache/pekko-http/pull/2461)).

* The server no longer treats a request as a WebSocket opening handshake when one of the required
  `Upgrade: websocket`, `Connection: Upgrade` and `Sec-WebSocket-Version: 13` headers is missing and another one
  of them is repeated. Previously a repeated header made up for a missing one. Such a request now has no
  WebSocket upgrade attribute, like any other incomplete handshake ([PR2489](https://github.com/apache/pekko-http/pull/2489)).

* The WebSocket client now rejects an upgrade response that has more than one `Sec-WebSocket-Protocol` field, or a
  field that lists more than one subprotocol, with an `InvalidUpgradeResponse`. Before, the first subprotocol of the
  first field was taken and the rest was ignored. See
  [RFC 6455 §4.1](https://www.rfc-editor.org/rfc/rfc6455.html#section-4.1) and
  @ref[Client-Side WebSocket Support](../client-side/websocket-support.md#opening-handshake-headers)
  ([#2325](https://github.com/apache/pekko-http/issues/2325), [PR2490](https://github.com/apache/pekko-http/pull/2490)).

* A streamed WebSocket text message that contains an unpaired U+DFFF now fails its stream with an
  `IllegalArgumentException`, as the other unpaired low surrogates already did. It was sent as the bytes
  `ED BF BF`, which are not valid UTF-8 ([PR2491](https://github.com/apache/pekko-http/pull/2491)).

* A WebSocket frame whose payload length is not encoded in the minimal number of bytes, as
  [RFC 6455 §5.2](https://www.rfc-editor.org/rfc/rfc6455.html#section-5.2) requires, is now rejected with status code
  1002. Before, such a frame was accepted
  ([#2255](https://github.com/apache/pekko-http/issues/2255), [PR2530](https://github.com/apache/pekko-http/pull/2530)).

* The server no longer offers a WebSocket upgrade for an HTTP/1.0 request
  ([RFC 6455 §4.2.1](https://www.rfc-editor.org/rfc/rfc6455.html#section-4.2.1) requires HTTP/1.1 or higher and a
  `Host` header). Before, a WebSocket route answered such a request with `101 Switching Protocols` but the connection
  was not switched to WebSocket. Now it is an ordinary request, which `handleWebSocketMessages` rejects with
  `400 Bad Request`. A reverse proxy has to forward WebSocket handshakes with HTTP/1.1; for nginx before 1.29.7 this
  needs `proxy_http_version 1.1` ([PR2540](https://github.com/apache/pekko-http/pull/2540)).

* The server no longer offers a WebSocket upgrade for a request whose `Connection` header fields list the `close`
  connection option. Such an upgrade never worked: the server answered with `101 Switching Protocols` and
  `Connection: close` and then closed the connection. Now it is an ordinary request, which `handleWebSocketMessages`
  rejects with `400 Bad Request`. A proxy must not add `close` to a WebSocket handshake that it forwards
  ([PR2625](https://github.com/apache/pekko-http/pull/2625)).

* Periodic WebSocket keep-alive data (`WebSocketSettings.withPeriodicKeepAliveData`) of more than 125 bytes, the
  payload limit of control frames in RFC 6455 section 5.5, now fails the WebSocket stream with an
  `IllegalArgumentException` when the keep-alive frame is due. Before, the over-long Ping or Pong frame was sent
  ([PR2546](https://github.com/apache/pekko-http/pull/2546)).

* `ServerBinding.terminate()` now also terminates connections that were switched to WebSocket: they are closed when the
  deadline is reached, and the termination completes only once all of them are closed. Before, it completed at once while
  they stayed open. The termination of a server with open WebSocket connections therefore takes up to the deadline now,
  unless the application closes them when `ServerBinding.whenTerminationSignalIssued` completes. A WebSocket handshake that
  is accepted during the termination now also opens the connection until the deadline. See @ref[Graceful termination](../server-side/graceful-termination.md)
  ([PR2631](https://github.com/apache/pekko-http/pull/2631)).

#### Header and model changes

* A two-digit year in an RFC 850 date is now interpreted relative to the current year, as required by
  [RFC 9110 §5.6.7](https://www.rfc-editor.org/rfc/rfc9110.html#section-5.6.7): a date that appears to be more
  than 50 years in the future is taken to be in the past century ([PR1555](https://github.com/apache/pekko-http/pull/1555)).

* A bare `Partitioned` attribute in a parsed `Set-Cookie` header is now stored in the typed
  `HttpCookie.partitioned` field instead of the generic `extension` field. If your code detects
  partitioned cookies by inspecting `extension` (`getExtension()` in Java), use `partitioned`
  (`partitioned()` in Java) instead ([PR1562](https://github.com/apache/pekko-http/pull/1562)).

* The `DateTime` component factory now rejects days that do not exist in the given month, such as 31 April
  ([PR1640](https://github.com/apache/pekko-http/pull/1640)).

* Creating an `HttpCookie` or `HttpCookiePair` with an empty name now throws `IllegalArgumentException`
  ([PR1677](https://github.com/apache/pekko-http/pull/1677)).

* Multipart unmarshallers now recognize the `boundary` parameter name in any ASCII letter case.
  The boundary value remains case-sensitive ([PR1722](https://github.com/apache/pekko-http/pull/1722)).

* `HttpHeader.parse` now accepts standard `asctime` dates with a space-padded single-digit day.
  For example, a valid `Expires` date no longer falls back to an already-expired value.
  Cookie expiry parsing and canonical date rendering are unchanged ([PR1723](https://github.com/apache/pekko-http/pull/1723)).

* A `Link` header with an extension attribute such as `as=style` now parses to the `Link` model instead of a
  raw header. Scala and Java can also create extension attributes with `LinkParams.extension`.
  The untyped value accessor is non-null. Use the typed optional accessor to distinguish a bare extension
  from an explicitly empty value. Scala callers that exhaustively match the original variants should also
  handle `LinkParams.Extension` when reading modeled headers.
  In a modeled `Link` value, the renderer quotes a `type` hint when another attribute in the same
  value follows it. A `type` hint in the last position renders as before ([PR1728](https://github.com/apache/pekko-http/pull/1728), [PR2182](https://github.com/apache/pekko-http/pull/2182)).

* The `Accept`, `Accept-Charset`, `Accept-Encoding`, and `Accept-Language` headers now recognize an uppercase
  `Q` parameter as a quality weight, just like lowercase `q`, as specified by [RFC 9110 §12.4.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-12.4.2) ([PR1731](https://github.com/apache/pekko-http/pull/1731)).

* Empty `Accept-Charset` and `Accept-Language` fields now parse as typed headers with empty range lists,
  rather than as raw headers. Scala and Java constructors also accept empty lists. Response selection is
  unchanged: an empty field continues to use the same negotiation defaults as an absent field ([PR1736](https://github.com/apache/pekko-http/pull/1736)).

* Valid `Content-Language` fields are now modeled as Scala `Content-Language` and Java `ContentLanguage` headers when
  modeled header parsing is enabled. Code that previously matched a `RawHeader` can instead match the new type or read
  the header by name. With modeled header parsing disabled, received fields still use `RawHeader`.
  A received field with an ill-formed language tag still falls back to `RawHeader`, but can now log an
  illegal-header warning when `pekko.http.parsing.illegal-header-warnings` is enabled (the default) ([PR1743](https://github.com/apache/pekko-http/pull/1743)).

* A received `Cache-Control` field with no directives is retained as a `RawHeader` without a parse warning.
  This includes an empty value or one containing only list delimiters. See [RFC 9111 §5.2](https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2)
  and [RFC 9110 §5.6.1.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-5.6.1.2). The typed model still
  requires a directive, so a raw field does not hide a later modeled field in typed lookup ([PR1747](https://github.com/apache/pekko-http/pull/1747)).

* An incoming HTTP `Date` with a positive UTC leap second is modeled as the preceding representable
  second on the same day (for example, `23:59:60` becomes `23:59:59`) ([PR1771](https://github.com/apache/pekko-http/pull/1771)).

* An incoming `Expires` HTTP-date with a leap-second label accepted by the HTTP-date parser is
  modeled as the preceding representable UTC second, so normalization does not extend the stated
  expiry deadline. `Expires: 0` retains the existing already-expired value. Conditional validators
  and cookie expiry are unchanged ([PR1773](https://github.com/apache/pekko-http/pull/1773)).

* For an absolute `Retry-After`, the parser accepts `23:59:60` on the last day of any calendar
  month from 1972 onward, without checking whether a leap second occurred. It validates the
  original date and weekday, then uses midnight on the following day to avoid shortening the
  requested wait. If rounding would move the deadline into year 10000, the absolute date cannot
  be modeled. As with ordinary HTTP dates, the calendar result can exceed `DateTime.MaxValue`
  (`2199-12-31T23:59:59Z`). `DateTime.plus` and `DateTime.minus` throw `IllegalArgumentException`
  if their calculated epoch millisecond value falls outside the narrower range from
  `DateTime.MinValue` through `DateTime.MaxValue`. Numeric delays and the public `DateTime` type
  are unchanged ([PR1785](https://github.com/apache/pekko-http/pull/1785)).

* The `Link` header parser now accepts unquoted `anchor` values that are valid HTTP tokens and URI references,
  such as `anchor=chapter`, as specified by [RFC 8288 §3](https://www.rfc-editor.org/rfc/rfc8288.html#section-3).
  Quoted anchors are still accepted and the renderer still emits quoted anchors ([PR1833](https://github.com/apache/pekko-http/pull/1833)).

* `ContentRange.Other.isOther()` now returns `true` ([PR1883](https://github.com/apache/pekko-http/pull/1883)).

* A received `Content-Encoding` field with no codings is retained as a `RawHeader` without a parse warning.
  The typed `Content-Encoding` header still requires at least one coding ([PR1884](https://github.com/apache/pekko-http/pull/1884)).

* Rendered `Accept` wildcard media ranges place the quality weight after all media-range parameters, as
  recommended by [RFC 9110 §12.5.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.1).
  Receiving either parameter order remains supported ([PR1926](https://github.com/apache/pekko-http/pull/1926)).

* A `Content-Disposition` header is now rendered with the parameter names `filename` and `filename*` in lower case,
  also in a multipart part. Before, a name in another case, such as `FILENAME` in a map that the application created, was
  rendered without the encoding for non-ASCII characters, which corrupted such a filename. If the map has several
  spellings of one of the names, only one is now rendered: the lower-case one, or else the first one. The `filename`
  method of a form data part (`getFilename` in Java) finds the name in any case as well
  ([PR2050](https://github.com/apache/pekko-http/pull/2050), [PR2662](https://github.com/apache/pekko-http/pull/2662)).

* Leading zeros no longer change the modeled duration in `Age`, `Cache-Control`, `Access-Control-Max-Age`,
  `Strict-Transport-Security` `max-age`, or a parsed `Set-Cookie` `Max-Age`. The existing upper bound and
  `Retry-After` handling are unchanged ([PR2011](https://github.com/apache/pekko-http/pull/2011)).

* A `DateTime` created from a millisecond timestamp before 1970 is now rounded down to the full second, as documented.
  Before, it was rounded towards 1970, so `DateTime(-1L)` was `1970-01-01T00:00:00` and not `1969-12-31T23:59:59`.
  The same applies to the results of `plus` and `minus`. Timestamps from 1970 on are unchanged
  ([#2449](https://github.com/apache/pekko-http/issues/2449), [PR2450](https://github.com/apache/pekko-http/pull/2450)).

* `Uri.addPathSegment` in Java and `Uri.Path.?/` in Scala now always take the string as one literal path segment.
  Before, if the path ended with a slash, the string was parsed as an encoded path, so `a/b` added two segments and
  `100%` failed with an `IllegalUriException`. Pass the segment decoded, and call the method once per segment. In
  Scala, `Path.+` still appends an encoded path
  ([#2448](https://github.com/apache/pekko-http/issues/2448), [PR2451](https://github.com/apache/pekko-http/pull/2451)).

* `0` is no longer modeled as a date in `If-Modified-Since`, `If-Unmodified-Since`, `Last-Modified` and `Date`. Such
  a field is now a `RawHeader`, like any other value that is not an HTTP-date, so the `conditional` directive ignores
  `If-Unmodified-Since: 0` as [RFC 9110 §13.1.4](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.4) requires.
  Before, it was modeled as `DateTime.MinValue` and the directive answered `412 Precondition Failed`. `Expires: 0`,
  a cookie's `Expires=0` and `If-Range: 0` are modeled as before
  ([#2237](https://github.com/apache/pekko-http/issues/2237), [PR2483](https://github.com/apache/pekko-http/pull/2483)).

* The `Expires` attribute of a received `Set-Cookie` header is now read with the cookie-date algorithm of
  [RFC 6265 §5.1.1](https://www.rfc-editor.org/rfc/rfc6265.html#section-5.1.1), which does not look at the day name or
  the time zone: a date without a day name or with a wrong one, with other delimiters or with further tokens gets its
  date, and the attributes after `Expires` are parsed. Before, such a cookie got `DateTime.MinValue` as its expiry and
  lost the attributes after `Expires`, or the header was kept as a `RawHeader`. A value without a date gives
  `DateTime.MinValue` as before, and now also a date or time that does not exist, such as `31 Feb` or the hour 24, for
  which the header was a `RawHeader`. As the attributes after it are parsed now, a header with a value without a date
  and a later attribute that is not valid, like `Domain=exa_mple.com`, is a `RawHeader`, as it is without `Expires`;
  before, it was modeled as an expired cookie
  ([#2252](https://github.com/apache/pekko-http/issues/2252), [#2370](https://github.com/apache/pekko-http/issues/2370),
  [PR2486](https://github.com/apache/pekko-http/pull/2486), [PR2511](https://github.com/apache/pekko-http/pull/2511)).

* A received `Set-Cookie` header with a negative `Max-Age`, such as `Max-Age=-1`, is now modeled, with the negative
  value in `HttpCookie.maxAge`. A `Max-Age` that is not a number is ignored and the other attributes are kept. Both
  follow [RFC 6265 §5.2.2](https://www.rfc-editor.org/rfc/rfc6265.html#section-5.2.2). Before, the whole header
  was kept as a `RawHeader` ([#2254](https://github.com/apache/pekko-http/issues/2254),
  [PR2487](https://github.com/apache/pekko-http/pull/2487)).

* The `Secure` and `HttpOnly` attributes of a received `Set-Cookie` header are now matched as whole attribute names.
  An attribute with a longer name, such as `Secure-Foo`, is kept as the cookie's `extension`, and `Secure=true` or
  `HttpOnly=1` sets the flag, as [RFC 6265 §5.2.5](https://www.rfc-editor.org/rfc/rfc6265.html#section-5.2.5) and
  §5.2.6 describe. Before, such a header was kept as a `RawHeader`
  ([#2346](https://github.com/apache/pekko-http/issues/2346), [PR2488](https://github.com/apache/pekko-http/pull/2488)).

* The multipart parser now accepts spaces and tabs between the boundary and the line end of a delimiter line, the
  transport padding of [RFC 2046 §5.1.1](https://www.rfc-editor.org/rfc/rfc2046.html#section-5.1.1), up to 78 bytes.
  Before, a padded first delimiter line was read as preamble, so that the entity failed or had no parts, and a padded
  delimiter line after a part became content of that part
  ([#2267](https://github.com/apache/pekko-http/issues/2267), [PR2492](https://github.com/apache/pekko-http/pull/2492)).

* The multipart parser now takes the line end in use (CRLF or LF) from the first boundary line only, that is `--` and
  the boundary at the start of a line. Before, the boundary string anywhere in the preamble decided it, so a preamble
  line that ended in the boundary string with the other line end made the entity fail or unmarshal to zero parts
  ([#2350](https://github.com/apache/pekko-http/issues/2350), [PR2493](https://github.com/apache/pekko-http/pull/2493)).

* Unmarshalling a strict multipart entity that ends inside a part now always fails with
  `ParsingException: Unexpected end of multipart entity`, as a streamed entity does. Before, it failed with an
  `IllegalStateException` if the rest of the entity was longer than a boundary line
  ([#2369](https://github.com/apache/pekko-http/issues/2369), [PR2494](https://github.com/apache/pekko-http/pull/2494)).

* A port above 65535 is now rejected with an `IllegalUriException` by `Uri.parseAbsolute`, `Uri.parseAndResolve`,
  `Uri.Authority.parse` and `Uri.parseHttpRequestTarget`, as it already was by `Uri.apply`. A request with such a
  port in an absolute-form HTTP/1 request target, in an authority-form one with an IP address as host, or in an
  HTTP/2 `:authority` is answered with `400 Bad Request`. `Uri.parseAbsolute` and `Uri.parseAndResolve` now also
  remove the default port of the scheme, as `Uri.apply` does, so `Uri.parseAbsolute("http://example.com:80/")` equals
  `Uri("http://example.com:80/")` and its `authority.port` is `0`; use `effectivePort` to get `80`. A network-path
  reference such as `//example.com:80/x` takes the scheme of the base URI, so `Uri.parseAndResolve` and
  `Uri.resolvedAgainst` now remove the default port of that scheme. The port of a received request target or
  `:authority` is kept as it was sent ([#2251](https://github.com/apache/pekko-http/issues/2251),
  [PR2502](https://github.com/apache/pekko-http/pull/2502)).

* `Uri.withPort`, `Uri.withAuthority` and `Uri.Authority` now reject a port that is not between 0 and 65535 with an
  `IllegalUriException`, as `Uri.apply` and `Uri.from` do. This includes the `-1` that `Uri.effectivePort` returns for a
  scheme without a known default port. Before, `Uri("http://example.com/").withPort(70000)` returned a URI that
  `Uri.apply` cannot parse ([#2251](https://github.com/apache/pekko-http/issues/2251),
  [PR2623](https://github.com/apache/pekko-http/pull/2623)).

* An empty port and a port with leading zeros are now accepted wherever a URI authority is parsed, as the grammar of
  [RFC 3986 §3.2.3](https://www.rfc-editor.org/rfc/rfc3986.html#section-3.2.3) allows: `Uri("http://example.com:/")`
  no longer throws, and `Host: example.com:` is modeled as `Host(example.com)`. An empty port means no port. Before,
  an HTTP/1 request with such a `Host` header was rejected with `400 Bad Request`, and an HTTP/2 request passed it on
  as a `RawHeader`. An HTTP/2 `:authority` of `:` is now handled like an empty one
  ([#2344](https://github.com/apache/pekko-http/issues/2344), [PR2503](https://github.com/apache/pekko-http/pull/2503)).

* Leading zeros no longer change the numbers of a received `Range` or `Content-Range` header either. Before, a
  number with more than 18 digits including the zeros, such as a suffix length of `0000000000000000000005`, was read
  as `999999999999999999` ([#2345](https://github.com/apache/pekko-http/issues/2345),
  [PR2504](https://github.com/apache/pekko-http/pull/2504)).

* The `Basic` and `Bearer` schemes of a received `Authorization` or `Proxy-Authorization` header are now matched as
  whole scheme names that are followed by whitespace, as the `credentials` grammar of
  [RFC 9110 §11.4](https://www.rfc-editor.org/rfc/rfc9110.html#section-11.4) requires. `BearerX` is now modeled as
  `GenericHttpCredentials` with the scheme `BearerX`; before, it was an `OAuth2BearerToken` with the token `X`. A value
  without whitespace after `Basic` or `Bearer` is no longer modeled as Basic or Bearer credentials
  ([#2347](https://github.com/apache/pekko-http/issues/2347), [PR2505](https://github.com/apache/pekko-http/pull/2505)).

* Received `Basic` credentials whose decoded value has no colon are no longer modeled as `BasicHttpCredentials` with an
  empty password, but as `GenericHttpCredentials` with the scheme `Basic`.
  [RFC 7617 §2](https://www.rfc-editor.org/rfc/rfc7617.html#section-2) builds the value from the user-id, a colon and
  the password, so `user:` is the form for an empty password. `authenticateBasic` therefore no longer passes such a
  value to the authenticator. `BasicHttpCredentials.apply(String)` is unchanged
  ([#2261](https://github.com/apache/pekko-http/issues/2261),
  [PR2616](https://github.com/apache/pekko-http/pull/2616)).

* A received `Strict-Transport-Security` header with a directive whose name only starts with `includeSubDomains`,
  such as `includeSubDomainsX`, is now modeled, and that directive is ignored like any other unrecognized directive
  ([RFC 6797 §6.1](https://www.rfc-editor.org/rfc/rfc6797.html#section-6.1)). Before, the header was kept as a
  `RawHeader` ([#2362](https://github.com/apache/pekko-http/issues/2362), [PR2506](https://github.com/apache/pekko-http/pull/2506)).

* A `Transfer-Encoding` or `TE` value with a coding that starts with the name of a built-in coding, such as `gzipx`,
  or that adds parameters to one, such as `gzip;x=1`, is now modeled as `TransferEncodings.Extension`. Before, such a
  value failed to parse as a modeled header. An HTTP/1 message with such a `Transfer-Encoding` is still rejected
  with `400 Bad Request`; only the error text differs
  ([#2356](https://github.com/apache/pekko-http/issues/2356), [PR2507](https://github.com/apache/pekko-http/pull/2507)).

* A received `Age` field with a list-based value, such as `Age: 5, 10`, is now modeled as `Age` with its first member.
  The other members are discarded, as [RFC 9111 §5.1](https://www.rfc-editor.org/rfc/rfc9111.html#section-5.1)
  recommends for a cache. Before, such a field was kept as a `RawHeader`
  ([#2236](https://github.com/apache/pekko-http/issues/2236), [PR2524](https://github.com/apache/pekko-http/pull/2524)).

* The names of days and months and the `GMT` zone in a received HTTP-date are now matched without regard to ASCII
  case, as [RFC 9111 §4.2](https://www.rfc-editor.org/rfc/rfc9111.html#section-4.2) recommends for cache recipients.
  Before, `Date: wed, 13 jul 2011 08:12:31 gmt` was kept as a `RawHeader`, and the same value in `Expires` was modeled
  as already expired. Rendered dates are unchanged ([#2238](https://github.com/apache/pekko-http/issues/2238),
  [PR2525](https://github.com/apache/pekko-http/pull/2525)).

* A quality value that is neither 0 nor 1 is no longer rendered as `0.0` or `1.0`. A weight below `0.0005`, such as
  a parsed `q=0.0004`, now renders as `0.001`, and a weight of `0.9995` or more as `0.999`. Before, rounding to three
  decimals changed such a weight to "not acceptable" or to the default. Other weights render as before
  ([#2242](https://github.com/apache/pekko-http/issues/2242), [PR2527](https://github.com/apache/pekko-http/pull/2527)).

* All `Multipart.toEntity` methods with a `boundary` parameter, in the Scala and the Java API, now throw an
  `IllegalArgumentException` for a boundary that
  [RFC 2046 §5.1.1](https://www.rfc-editor.org/rfc/rfc2046.html#section-5.1.1) does not allow. That is a boundary
  that is empty, has more than 70 characters, ends with a space, or contains a character other than ASCII letters,
  digits, spaces and `'()+_,-./:=?`. Before, the boundary was written to the delimiter lines as it was, so
  `toEntity("some*boundary")` worked with receivers that are lenient. Marshalling fails in the same way if
  `MultipartMarshallers.randomBoundary()` is overridden and returns such a boundary. An overridden
  `multipartBoundaryLength` of more than 51 bytes is now treated as 51, which gives a boundary of 68 characters.
  Multipart entities that are received with a longer boundary are parsed as before
  ([#2256](https://github.com/apache/pekko-http/issues/2256), [#2264](https://github.com/apache/pekko-http/issues/2264), [PR2535](https://github.com/apache/pekko-http/pull/2535)).

* A status code can now only be constructed with a value from 100 to 999, the three digits that the status line
  requires ([RFC 9112 §4](https://www.rfc-editor.org/rfc/rfc9112.html#section-4)). The five-argument
  `StatusCodes.custom` factory accepted any integer before, and a response with such a status rendered a status line
  that a recipient cannot parse. Other values now throw an `IllegalArgumentException`
  ([#2338](https://github.com/apache/pekko-http/issues/2338), [PR2544](https://github.com/apache/pekko-http/pull/2544)).

* A received `Link` header with a link-value that has no parameters, such as `Link: <http://example.com/>`, is now
  modeled, as the grammar of [RFC 8288 §3](https://www.rfc-editor.org/rfc/rfc8288.html#section-3) allows. Before,
  the whole header was kept as a `RawHeader`, including its other link-values. The model could already create and
  render such a value ([#2359](https://github.com/apache/pekko-http/issues/2359),
  [PR2548](https://github.com/apache/pekko-http/pull/2548)).

* Unmarshalling a multipart entity whose `Content-Type` has no `boundary` parameter now fails with a
  `ParsingException`, like other malformed multipart input. Before, it failed with a plain `RuntimeException` with
  the same message
  ([#2373](https://github.com/apache/pekko-http/issues/2373), [PR2550](https://github.com/apache/pekko-http/pull/2550)).

* The `unknown` placeholder in a received `X-Forwarded-For` header is now matched without regard to case. Before,
  a member such as `Unknown` made the whole header a `RawHeader`, so `extractClientIP` skipped the header and used
  the next source. Now it uses the first member, which is `unknown` if the header starts with the placeholder, as for
  the lowercase spelling ([#2374](https://github.com/apache/pekko-http/issues/2374),
  [PR2551](https://github.com/apache/pekko-http/pull/2551)).

* An unknown `SameSite` value, such as `SameSite=Wrong`, and an empty `Domain` value in a received `Set-Cookie`
  header are now ignored, and the other attributes of the cookie are kept. Before, the whole header was kept as a
  `RawHeader`. If one of these attributes is there more than once, the last one counts, so an unknown or empty value
  there means no such attribute ([#2346](https://github.com/apache/pekko-http/issues/2346),
  [PR2565](https://github.com/apache/pekko-http/pull/2565)).

* `Uri.IPv4Host(address)` now throws an `IllegalArgumentException` for an address with an octet that is not
  in the range 0 to 255. Before, the octet was wrapped to a byte, so `IPv4Host("192.0.2.256")` was the host
  `192.0.2.0`. Parsed URIs and `Host` headers are not affected, as their parser never read such an address as
  an IPv4 host ([#2513](https://github.com/apache/pekko-http/issues/2513),
  [PR2572](https://github.com/apache/pekko-http/pull/2572)).

#### Routing and coding changes

* CORS responses that depend on the request origin now carry `Vary: Origin` ([PR1429](https://github.com/apache/pekko-http/pull/1429)).

* Empty components in URL-encoded form data are now ignored ([PR1443](https://github.com/apache/pekko-http/pull/1443)).

* Content negotiation for response encoding: an explicitly empty `Accept-Encoding` header now selects the
  unencoded response, and `identity` is accepted when no named or wildcard range matches it
  ([PR1467](https://github.com/apache/pekko-http/pull/1467), [PR1717](https://github.com/apache/pekko-http/pull/1717)).

* Encoding a message that already has a `Content-Encoding` header, including a raw one, now leaves the entity
  and the header as they are instead of encoding it a second time ([PR1470](https://github.com/apache/pekko-http/pull/1470), [PR1508](https://github.com/apache/pekko-http/pull/1508)).

* Files with the `.js` and `.mjs` extensions are now served as `text/javascript` rather than
  `application/javascript`, as recommended by [RFC 9239](https://www.rfc-editor.org/rfc/rfc9239.html).
  `application/javascript` is still available for explicit use and is still parsed ([PR1522](https://github.com/apache/pekko-http/pull/1522)).

* Content coding names are now matched case-insensitively when routing on `Content-Encoding` and when
  selecting a decoder, and `x-gzip` selects the gzip decoder for responses and, in `decodeRequest` and
  `decodeRequestWith`, for requests ([PR1587](https://github.com/apache/pekko-http/pull/1587), [PR1738](https://github.com/apache/pekko-http/pull/1738), [PR2055](https://github.com/apache/pekko-http/pull/2055)).

* Explicitly decoding a request or response with a built-in coder now removes only its matching outermost content coding.
  Selecting a coder that does not match leaves the message unchanged ([#1507](https://github.com/apache/pekko-http/issues/1507), [PR1713](https://github.com/apache/pekko-http/pull/1713), [PR2221](https://github.com/apache/pekko-http/pull/2221)).

* Server `Accept` negotiation now compares media parameter names case-insensitively, per
  [RFC 9110 §5.6.6](https://www.rfc-editor.org/rfc/rfc9110.html#section-5.6.6). Parameter values are compared as
  before, and the public `MediaRange.matches` method and inbound content-type matching are unchanged ([PR1734](https://github.com/apache/pekko-http/pull/1734)).

* Built-in marshalling of open-charset media types now respects explicit `Accept-Charset` exclusions.
  A higher-quality wildcard can select an unmentioned standard charset, while a named charset wins a tie.
  If an open-charset representation has no acceptable charset, marshalling tries the other acceptable
  representations and can return `406 Not Acceptable` if none is available. See
  @ref[Marshalling](../common/marshalling.md) for application-controlled charset selection ([PR1766](https://github.com/apache/pekko-http/pull/1766)).

* A marshaller that is created with `Marshaller.wrap`, like the one for XML `NodeSeq` values, now uses UTF-8 if the
  request only accepts a charset that the JVM does not support, as the `String` marshaller already did. Before, the
  body was encoded with UTF-8 but the `Content-Type` named the unsupported charset
  ([#585](https://github.com/apache/pekko-http/issues/585))
  ([PR2585](https://github.com/apache/pekko-http/pull/2585)).

* The default rejection handler now returns `415 Unsupported Media Type` instead of `400 Bad Request`
  for an unsupported request content coding. When the route reports supported concrete codings, the
  `Accept-Encoding` response field lists them and adds `identity;q=0` if uncoded requests are not accepted.
  A `415` for an unsupported content type does not add this field. Update clients or tests that expect
  `400` for an unsupported request content coding. Custom rejection handlers still control their own responses ([PR1798](https://github.com/apache/pekko-http/pull/1798)).

* A `416 Range Not Satisfiable` response for a resource of unknown length no longer carries a `Content-Range`
  header with a made-up length ([PR1831](https://github.com/apache/pekko-http/pull/1831)).

* The built-in `deflate` decoder now fails with `ZipException` at end of input if the active
  zlib-wrapped member has not finished. This applies when decoding requests or responses.
  The stream may already have delivered decoded chunks before this terminal failure. Raw DEFLATE
  and `gzip` decoding are unchanged by this check ([PR1916](https://github.com/apache/pekko-http/pull/1916)).

* The `conditional` directive no longer adds default `ETag` or `Last-Modified` headers to successful
  (`2xx`) `PUT` responses. Headers supplied explicitly by the route are still preserved. Send validators only
  when the submitted representation data was saved unchanged and the validators describe the new representation,
  as required by [RFC 9110 §9.3.4](https://www.rfc-editor.org/rfc/rfc9110.html#section-9.3.4).
  See @ref[conditional](../routing-dsl/directives/cache-condition-directives/conditional.md) ([PR1921](https://github.com/apache/pekko-http/pull/1921)).

* For GET routes using `conditional` with range support and a known `Last-Modified`, a date-form `If-Range`
  with a different date now leaves the full response intact. Previously a later date could select a partial
  response. Prefer a strong entity tag for range revalidation.
  See @ref[conditional](../routing-dsl/directives/cache-condition-directives/conditional.md) ([PR1925](https://github.com/apache/pekko-http/pull/1925)).

* The SSE event stream parser now preserves empty `data:` and bare `data` fields during event assembly
  and counts them toward `pekko.http.sse.max-event-size`, per the
  [WHATWG Server-Sent Events specification](https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation).
  Multiline payloads retain leading, internal, and trailing blank lines, and events with two or more empty
  `data` fields are emitted as newlines even when `pekko.http.sse.emit-empty-events` is `off`. A single
  empty `data` or `data:` field is still treated as a heartbeat and filtered by default unless
  `emit-empty-events` is enabled; partial events produced by `oversized-event-handling = "truncate"` are
  unchanged. See @ref[Server-Sent Events Support](../common/sse-support.md) ([PR1997](https://github.com/apache/pekko-http/pull/1997)).

* The `conditional` directive now skips request precondition evaluation for `OPTIONS` and `TRACE` requests,
  calling the inner route and adding default validator headers instead of returning `412 Precondition Failed`,
  per [RFC 9110 §13.2.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.2.1).
  See @ref[conditional](../routing-dsl/directives/cache-condition-directives/conditional.md)
  ([PR2007](https://github.com/apache/pekko-http/pull/2007)).

* A non-empty request with more than one content coding is now rejected before a built-in decoder
  is applied by `decodeRequest` or `decodeRequestWith`, whether the codings appear in one `Content-Encoding`
  field or in several. The default rejection handler returns `415 Unsupported Media Type`. Previously one
  coding was removed and the `Content-Encoding` header was dropped. Direct calls to a decoder and custom
  decoders are not affected ([PR2008](https://github.com/apache/pekko-http/pull/2008)).

* With transparent HEAD enabled, `withRangeSupport` and `conditional` ignore range semantics
  for a wire `HEAD` without removing `Range` or `If-Range` from the request. A ranged `GET` on the same
  listener is unchanged ([RFC 9110 §14.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-14.2))
  ([PR2025](https://github.com/apache/pekko-http/pull/2025)).

* A range request with a suffix range for a representation that is known to be empty is answered with the
  original empty `200 OK` response, without `Content-Range`, instead of a partial response ([PR2048](https://github.com/apache/pekko-http/pull/2048)).

* The `conditional` directive now revalidates the selected result of a `QUERY` request as for `GET` and `HEAD`:
  a matching `If-None-Match` returns `304 Not Modified` instead of `412 Precondition Failed`, and
  `If-Modified-Since` is now evaluated, per
  [RFC 10008 §2.6](https://www.rfc-editor.org/rfc/rfc10008.html#section-2.6). `If-Match` and
  `If-Unmodified-Since` are evaluated as before.
  See @ref[conditional](../routing-dsl/directives/cache-condition-directives/conditional.md)
  ([PR2059](https://github.com/apache/pekko-http/pull/2059)).

* `conditional`: `If-Unmodified-Since` is now compared with `Last-Modified` only. A date that is ahead of the
  server clock no longer fails the precondition by itself, so a `PUT` that used to be answered with
  `412 Precondition Failed` can now reach its handler ([PR2184](https://github.com/apache/pekko-http/pull/2184)).

* A carriage return in the `data` of a `ServerSentEvent` now ends a data line when the event is sent, like a line
  feed does, and a carriage return followed by a line feed ends one line. Before, a lone carriage return was sent as it
  is, and the receiver took the text after it for a new line of the event
  ([PR2384](https://github.com/apache/pekko-http/pull/2384)).

* Java route testkit: `TestRouteResult` now applies rejection transformations before it reports rejections, as the
  Scala testkit does. Rejections that the route cancels with `cancelRejection` or `cancelRejections` no longer appear,
  and identical rejections are reported only once. A test that passes the same rejection to `assertRejections` more
  than once, for instance because two route alternatives require the same query parameter, now has to expect it once
  ([PR2439](https://github.com/apache/pekko-http/pull/2439)).

* The Java `formFieldList` directive with an unmarshaller now extracts all the values of a repeated form field, as
  `parameterList` does. Before, it only extracted the first one. A request is now rejected if any of the values is
  malformed, or is empty and the unmarshaller does not accept an empty value ([PR2455](https://github.com/apache/pekko-http/pull/2455)).

* `ServerSentEvent` now allows a `retry` of zero, which the
  [WHATWG Server-Sent Events specification](https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation)
  permits. Before, `retry: 0` in a received event stream failed the stream. The parser now also ignores a `retry` value
  that has anything but ASCII digits, such as `+512` ([PR2456](https://github.com/apache/pekko-http/pull/2456)).

* The `conditional` directive now ignores `If-Modified-Since` and `If-Unmodified-Since` when the request has more
  than one field line of that name, as it already ignores a single line with a list of dates, per RFC 9110
  [§13.1.3](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.3) and
  [§13.1.4](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.4). Before, the first field line decided
  ([#2240](https://github.com/apache/pekko-http/issues/2240), [PR2484](https://github.com/apache/pekko-http/pull/2484)).

* The `conditional` directive no longer evaluates `If-Unmodified-Since` for a request with `If-Match: *` when it is
  given a `lastModified` but no `eTag`, per
  [RFC 9110 §13.1.4](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.4). Before, such a request could be
  answered with `412 Precondition Failed` because of the date. A concrete `If-Match` tag list without an `eTag` is
  handled as before ([#2348](https://github.com/apache/pekko-http/issues/2348),
  [PR2485](https://github.com/apache/pekko-http/pull/2485)).

* The SSE event stream parser now ignores an `id` field whose value contains U+0000 NULL, and an `event` field
  with an empty value now resets the event type that was set earlier in the same event, as the
  [WHATWG Server-Sent Events specification](https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation)
  describes. Before, such an id was reported and the empty `event` field was ignored ([PR2508](https://github.com/apache/pekko-http/pull/2508)).

* The SSE event stream parser no longer drops the `id` and `retry` fields of an event that is not dispatched (an
  event without `data`, a heartbeat that is filtered, or an oversized event that is skipped with `log-and-skip` or
  `dead-letter`). They are reported with the next dispatched event, unless that event has such a field itself, and
  do not count towards its `max-event-size`. Before, a block such as `id: 42` or `retry: 3000` on its own was lost
  ([PR2509](https://github.com/apache/pekko-http/pull/2509)).

* The default directory listing (`listDirectoryContents`, `getFromBrowseableDirectory`) now percent-encodes file
  names and the listing path in its links. Before, they were only HTML-escaped, so the link of a file or directory
  whose name contains `#`, `?` or `%` led to another resource. The displayed names are unchanged
  ([PR2510](https://github.com/apache/pekko-http/pull/2510)).

* `LfuCache` now keeps the sub-millisecond part of `time-to-live` and `time-to-idle`. Before, the durations were
  cut to whole milliseconds, so a duration below one millisecond expired every entry at once
  ([PR2515](https://github.com/apache/pekko-http/pull/2515)).

* `LfuCache` no longer returns a future from the cache that has already failed. Before, a failed entry stayed in the cache
  for a short time after its future had failed, so a caller that retried at once, for example in `recoverWith`, could
  get the old failure again instead of a new load. The failure is still passed to every caller that was waiting for
  this load ([#2377](https://github.com/apache/pekko-http/issues/2377),
  [PR2574](https://github.com/apache/pekko-http/pull/2574)).

* `withRangeSupport` now ignores the `Range` header when the response entity has no known length (chunked or
  close-delimited) and passes the full `200 OK` response on, which
  [RFC 9110 §14.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-14.2) allows. Before, such a request was
  rejected with `416 Range Not Satisfiable`, although the directive cannot know whether the range is satisfiable.
  As no ranges are served for these entities, the response to a `GET` request no longer has an
  `Accept-Ranges: bytes` header then, also when the request has no `Range` header
  ([#2243](https://github.com/apache/pekko-http/issues/2243), [PR2528](https://github.com/apache/pekko-http/pull/2528)).

* `authenticateBasic`, `authenticateOAuth2` and their variants now reject a request with `CredentialsRejected` and not
  `CredentialsMissing` if its `Authorization` header names the scheme of the directive without credentials it can
  use, such as `Basic` with a value that cannot be parsed, or does not start with a scheme name. The optional variants
  (`.optional`, `.withAnonymousUser`, the Java `...Optional` directives) therefore answer such a request with
  `401 Unauthorized` and no longer pass it on as anonymous, and the default `401` text of the other variants changes to
  "The supplied authentication is invalid". Credentials of another scheme still count as missing. The causes that
  `authenticateOrRejectWithChallenge` gives change in the same way. With `modeled-header-parsing = off`, no credentials
  can be used, so the rule applies to every request that names the scheme of the directive
  ([#2258](https://github.com/apache/pekko-http/issues/2258),
  [PR2615](https://github.com/apache/pekko-http/pull/2615)).

* `withRangeSupport` now ignores a `Range` field that is sent as more than one field line and sends the full
  response, as it does for a single line with the combined value. Before, the first field line was applied.
  [RFC 9110 §14.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-14.2) allows a server to ignore the field
  ([#2260](https://github.com/apache/pekko-http/issues/2260), [PR2533](https://github.com/apache/pekko-http/pull/2533)).

* `decodeRequest` and `decodeRequestWith` with a built-in decoder now also count the codings of a raw
  `Content-Encoding` header when they reject a request with more than one content coding. Such a request is
  rejected (`415 Unsupported Media Type` by default) instead of being decoded once with every `Content-Encoding`
  header removed. A raw `Content-Encoding` header reaches a route when an application adds it, or when a received
  value could not be parsed. A raw value without codings is not counted
  ([PR2536](https://github.com/apache/pekko-http/pull/2536)).

* `.optional` and `.withAnonymousUser` of an `AuthenticationDirective` that combines alternatives, such as
  `val auth: AuthenticationDirective[User] = authenticateBasic(...) | authenticateOAuth2(...)`, now reject a request that
  no alternative accepts if any of them rejects its credentials. Before, only the first rejection was looked at, so a
  request with a wrong bearer token was passed on as anonymous when the first alternative was for Basic credentials.
  The default `401` text is now "The supplied authentication is invalid" whenever any of the authentication
  rejections has the cause `CredentialsRejected`, also without `.optional`; before, the first one decided
  ([#2258](https://github.com/apache/pekko-http/issues/2258),
  [PR2617](https://github.com/apache/pekko-http/pull/2617)).

* The `cors` directive now rejects an `OPTIONS` request with an `Origin` header as malformed when its
  `Access-Control-Request-Method` or `Access-Control-Request-Headers` value cannot be parsed. Before, such a
  request reached the inner route, or was answered as a successful preflight
  ([#2351](https://github.com/apache/pekko-http/issues/2351), [PR2547](https://github.com/apache/pekko-http/pull/2547)).

* Java DSL: `headerValueByType` for a custom header class with a `ModeledCustomHeaderCompanion` now parses the value of
  the received header, as the Scala directive does. Before, the companion got the whole line, such as
  `X-Token: abc` instead of `abc`. The `MissingHeaderRejection` now names the header and not its class
  ([PR2596](https://github.com/apache/pekko-http/pull/2596)).

* An unmarshaller for `String` or `Array[Char]` that `forContentTypes` limits to charsets other than UTF-8 now rejects
  an entity without a charset in its `Content-Type` (`415 Unsupported Media Type` by default), as it already did for an
  explicit `charset=UTF-8`. Before, it decoded the entity as UTF-8, although no range included that charset. This also
  applies to unmarshallers that are derived from these or made with `mapWithCharset`. Add a range for UTF-8 where such
  entities have to be accepted. Unmarshallers that do not assume a charset, such as the XML one, which reads the
  encoding from the document, accept them as before
  ([#2281](https://github.com/apache/pekko-http/issues/2281), [PR2636](https://github.com/apache/pekko-http/pull/2636)).

### Additions

* HTTP/2 server: opt in to receiving server-wide `OPTIONS *` requests with
  `pekko.http.server.http2.accept-asterisk-options`. Such a request carries the `AttributeKeys.asteriskRequestTarget` attribute
  ([PR981](https://github.com/apache/pekko-http/pull/981)).
* New media types: `application/wasm`, `image/avif`, `application/zstd`, `application/manifest+json` and
  `audio/aac` ([PR1437](https://github.com/apache/pekko-http/pull/1437), [PR1454](https://github.com/apache/pekko-http/pull/1454), [PR1523](https://github.com/apache/pekko-http/pull/1523), [PR1524](https://github.com/apache/pekko-http/pull/1524)).
* Java route testkit: `defaultAwaitTimeout` and `awaitTimeout` use `java.time.Duration` ([PR1480](https://github.com/apache/pekko-http/pull/1480)).
* WebSocket: the `close-timeout` setting (server and client) configures the wait for a graceful close, which
  was fixed at 3 seconds ([PR1486](https://github.com/apache/pekko-http/pull/1486)).
* Multipart form data: the encoding of a non-ASCII `filename` can be selected when rendering (`Extended`,
  `Ascii` or `PercentEncoded`) and a percent-encoded filename can be read with `percentDecodedFilename`
  (`getPercentDecodedFilename` in Java) ([PR1494](https://github.com/apache/pekko-http/pull/1494), [PR1497](https://github.com/apache/pekko-http/pull/1497)).
* `ContentTypeResolver.withExtensions` maps additional file extensions to media types for the file and
  resource directives ([PR1528](https://github.com/apache/pekko-http/pull/1528)).
* WebSocket client: `pekko.http.client.websocket.opening-timeout` bounds the wait for the opening handshake
  response. The default is `infinite` ([PR1549](https://github.com/apache/pekko-http/pull/1549)).
* WebSocket client: opt in to `permessage-deflate` compression with
  `pekko.http.client.websocket.compression.enabled` ([PR1551](https://github.com/apache/pekko-http/pull/1551)).
* Route-local HTTP coders can be built from a pair of flows, so that a third-party content coding can be used
  with the coding directives ([PR1554](https://github.com/apache/pekko-http/pull/1554)).
* HTTP/2: `hpack-no-index-headers` (server and client) names outbound header fields that should not be added
  to the HPACK dynamic table. A policy can also be set programmatically ([PR1556](https://github.com/apache/pekko-http/pull/1556)).
* A typed `partitioned` flag on `HttpCookie` for cookies with the `Partitioned` attribute ([PR1562](https://github.com/apache/pekko-http/pull/1562)).
* WebSocket server: the close code and reason sent when the handler completes can be customized
  ([PR1636](https://github.com/apache/pekko-http/pull/1636)).
* HTTP/2 client: opt in to reading the trailers of a response that declares `Content-Length: 0` with
  `pekko.http.client.http2.expose-zero-length-response-trailers` ([PR1692](https://github.com/apache/pekko-http/pull/1692)).
* HTTP/2 client: opt in to sending server-wide `OPTIONS *` requests with
  `pekko.http.client.http2.send-asterisk-options` ([PR1732](https://github.com/apache/pekko-http/pull/1732)).
* A typed `Content-Language` header model ([PR1743](https://github.com/apache/pekko-http/pull/1743)).
* WebSocket client: the close code and reason sent when the outgoing messages complete normally can be set
  with `WebSocketSettings.withClientCompletionClose`. The default stays `1000` without a reason ([PR1830](https://github.com/apache/pekko-http/pull/1830)).
* HTTP/2 client: `http2WithResult()` and `http2WithPriorKnowledgeAndResult()` on `OutgoingConnectionBuilder`
  give a direct connection a result per request, paired with a caller-defined context. A stream reset or
  upload failure before the response headers is reported as the failure of that request only. These
  methods are `@ApiMayChange` and do not support a custom HTTP telemetry implementation
  ([PR1967](https://github.com/apache/pekko-http/pull/1967)).
* HTTP/2 client: after a `GOAWAY`, the flows with per-request results above fail each request that is left
  without a response on its own. `GoAwayExcludedStreamException` means that the server has not processed the
  request, `GoAwayUncertainStreamException` that it may have. See the
  @ref[HTTP/2 client documentation](../client-side/http2.md)
  ([PR2076](https://github.com/apache/pekko-http/pull/2076), [PR2566](https://github.com/apache/pekko-http/pull/2566)).
* Jackson: the features of the default mapper can be set in the config of `pekko-http-jackson` and
  `pekko-http-jackson3`, and `Jackson.mapperBuilder()` returns a builder with the setup of the module
  ([PR2560](https://github.com/apache/pekko-http/pull/2560)).
* Java API: the `Expect`, `If-Range` and `Upgrade` headers have classes in `javadsl.model.headers` (`Expect`,
  `IfRange`, `Upgrade` and `UpgradeProtocol`), so Java code can create them and read them by type
  ([PR2538](https://github.com/apache/pekko-http/pull/2538)).
* The `dcz` content coding of [RFC 9842](https://www.rfc-editor.org/rfc/rfc9842), which compresses with a
  dictionary that both sides have: the `encodeResponseWithDictionary` directive, `Coders.Dcz` (`DictionaryCoder`
  in Java) and typed `Available-Dictionary`, `Dictionary-ID` and `Use-As-Dictionary` headers. It needs the
  optional `zstd-jni` dependency, 1.5.7-26 or later. See
  @ref[Compression dictionaries](../common/encoding.md#compression-dictionaries)
  ([PR1402](https://github.com/apache/pekko-http/pull/1402)).

### Bug Fixes

#### HTTP/1.1

* Recognize the `QUERY` method in the request parser ([PR1477](https://github.com/apache/pekko-http/pull/1477)).
* Render the `CONNECT` authority for an HTTP(S) proxy consistently, including for IPv6 targets and the default
  ports ([PR1530](https://github.com/apache/pekko-http/pull/1530)).
* Read a folded header line the same way whether or not its first line is cached. A folded header whose first
  line had been sent earlier on the connection, or matched a predefined value such as `Accept: */*`, was
  rejected with `400 Bad Request` ([PR1536](https://github.com/apache/pekko-http/pull/1536)).
* Keep received trailer fields in the order in which they were received ([PR1620](https://github.com/apache/pekko-http/pull/1620)).
* Use the root path for a request whose target has a query but no path ([PR1740](https://github.com/apache/pekko-http/pull/1740)).
* Render a modeled `Content-Location` header on requests, and an explicitly supplied `Accept` header on
  responses ([PR1741](https://github.com/apache/pekko-http/pull/1741), [PR1806](https://github.com/apache/pekko-http/pull/1806)).
* Do not render an automatic `Date` that is earlier than the `Last-Modified` of the response ([PR1827](https://github.com/apache/pekko-http/pull/1827)).
* Parse a modeled `Content-Length` exactly instead of silently replacing a 19-digit value with a smaller one
  ([PR1913](https://github.com/apache/pekko-http/pull/1913)).
* Client: deliver the whole response when an HTTPS server closes the connection while the application is still reading
  the response entity. The entity could fail with `SubscriptionWithCancelException$NoMoreElementsNeeded` after
  `stream-cancellation-delay`
  ([PR2586](https://github.com/apache/pekko-http/pull/2586)).
* Client: treat every `1xx` response as an interim response, also when its status code is registered as a
  custom status code, so that it is not taken for the final response ([PR2004](https://github.com/apache/pekko-http/pull/2004)).
* Client: fail the request with an `UnexpectedConnectionClosureException` when the server closes the connection after an
  interim `1xx` response and before the final response. It failed with an `IllegalStateException` about an unexpected
  parser state, which was logged as an error as well
  ([PR2589](https://github.com/apache/pekko-http/pull/2589)).
* Server: keep the empty framing of a `204`, `205` or `304` response whose entity is a chunked entity with an
  empty source. A `205 Reset Content` is sent with a single `Content-Length: 0` and without a chunk terminator
  ([PR2049](https://github.com/apache/pekko-http/pull/2049)).
* Server: pass the request target as it was received to the parsing error handler. An authority-form target
  was reported with a leading `//` ([PR2112](https://github.com/apache/pekko-http/pull/2112)).
* Server: apply the hard deadline of `ServerBinding.terminate` also to a response that starts during the
  termination. Before, the termination completed as soon as such a response had started, and its connection
  stayed open until the response had ended
  ([PR2614](https://github.com/apache/pekko-http/pull/2614)).
* Keep the stack depth of the message parser independent of the number of messages in one buffer. A read with
  very many small pipelined requests, or interim `100 Continue` responses on the client side, could make the
  parser run out of stack ([PR2303](https://github.com/apache/pekko-http/pull/2303)).
* Do not close the connection when the consumer of a received chunked entity stops at its last chunk, as the
  rendering does when an application relays the entity in another message. Before, a server that relayed a chunked
  request closed the connection without a response when the response took about a second or longer, or else after the
  response, and a client did not reuse the connection of a chunked response that was relayed
  ([PR2591](https://github.com/apache/pekko-http/pull/2591)).
* Reject a chunk size so large that the end of the chunk cannot be indexed as an entity stream error, rather
  than failing the connection with an exception. This needs a `max-chunk-size` raised close to `Int.MaxValue`
  ([PR2333](https://github.com/apache/pekko-http/pull/2333)).
* Server: `ServerBinding.terminate` keeps the hard deadline when a pipelined request still waits for its reply
  behind an unfinished response and at least one more response queued after it. Before, the termination waited
  until the unfinished response had ended
  ([PR2613](https://github.com/apache/pekko-http/pull/2613)).
* Server: with `pekko.http.server.enable-http2 = on`, `ServerBinding.terminate` also closes connections on which the
  client has not sent anything yet, including TLS connections without a request. Before, such a connection stayed
  open until the idle timeout ([PR2640](https://github.com/apache/pekko-http/pull/2640)).
* Server: `ServerBinding.terminate` now also terminates the connections of a server that was started with
  `connectionSource()`. Before, it only unbound the port and completed at once, while open connections were still
  served. Each materialization of the source is terminated on its own
  ([PR2641](https://github.com/apache/pekko-http/pull/2641)).
* Server: `ServerBinding.terminate` lets HTTP/1.1 responses that are being sent complete until the hard deadline, as
  documented. Before, a connection was closed at once in the middle of such a response unless another request was still
  with the handler, or, with `pekko.http.server.stream-cancellation-delay = 0`, the response was not ended at the
  deadline. With `pekko.http.server.pipelining-limit` above 1, all requests that are with the handler now get their
  responses, and a request that arrives during the termination no longer takes the place of one of them: it is dropped.
  Idle connections are still closed at once, now without a connection reset if they were used before
  ([PR2655](https://github.com/apache/pekko-http/pull/2655)).
* Apply the check for CR, LF and NUL to the `Content-Type` line of an entity, as for the other rendered
  headers ([PR2381](https://github.com/apache/pekko-http/pull/2381)).
* Server: send `Content-Length: 0` for a response with a custom status code that does not allow an entity and an
  empty chunked entity. Before, the server failed the connection instead of sending such a response
  ([PR2454](https://github.com/apache/pekko-http/pull/2454)).
* Server: do not pass another request to the application after a response that closes the connection, such as one with
  `Connection: close`, as [RFC 9112, section 9.6](https://www.rfc-editor.org/rfc/rfc9112.html#section-9.6) requires.
  Before, a pipelined request was still processed although its response could not be sent. If the entity stream of such
  a response cannot be started, the server now closes the connection after the `500 Internal Server Error` response, and
  if the response keeps the connection open, the response to a pipelined request no longer fails the connection
  ([PR2612](https://github.com/apache/pekko-http/pull/2612)).
* Server: ignore everything that a client sends after a request with `Connection: close`, as
  [RFC 9112, section 9.6](https://www.rfc-editor.org/rfc/rfc9112.html#section-9.6) requires. Before, a request that
  was pipelined after one without an entity or with a strict entity was still passed to the application, although its
  response could not be sent
  ([PR2592](https://github.com/apache/pekko-http/pull/2592)).
* Server: keep reading from the client while the response to a request with `Connection: close` is sent, when the
  entity of that request was streamed, that is when it came after the request header or was chunked. Before, the
  requests of the connection completed as soon as the response was started, and the connection was closed after the
  `linger-timeout`, which cut off a streamed response that took longer. The same applies to an HTTP/1.0 request without
  `Connection: keep-alive`, and the connection can now be used for further requests after such a request when the
  application answers it with `Connection: Keep-Alive`, as it already could when the entity came with the header
  ([PR2619](https://github.com/apache/pekko-http/pull/2619)).
* Server: with `pekko.http.server.enable-http2 = on`, an HTTP/1.1 connection now ends in the same way as without HTTP/2.
  A client that finishes sending after its request (TCP half-close) without TLS still gets the response. Before, the
  connection was closed at once. Over HTTPS, the last response of a connection, such as one with `Connection: close`,
  is no longer cut off when the client reads it slowly, within the `linger-timeout`. As without HTTP/2, the server now
  only notices that a client without TLS has closed the connection while a response is pending when it sends data or when
  a timeout expires
  ([PR2639](https://github.com/apache/pekko-http/pull/2639)).
* Client: when a connection pool stops unexpectedly, for example because its materializer was stopped, the requests
  that are in progress or wait for a retry now fail. Before, they were never completed
  ([PR2577](https://github.com/apache/pekko-http/pull/2577)).
* Client: a connection pool stops when it is idle, and can be shut down, after a response whose entity the application
  did not read, once `response-entity-subscription-timeout` has passed. A `HEAD` response with a `Content-Length` does
  not need to be read at all. Before, `Http().shutdownAllConnectionPools()` never completed after such a response
  ([PR2587](https://github.com/apache/pekko-http/pull/2587)).
* Client: when a custom `ClientTransport` throws an exception while a pooled connection is opened, handle it like any
  other failed connection attempt: the request is retried or fails, and further attempts back off. Before, the pool
  never became idle afterwards, so that shutting it down did not complete
  ([PR2577](https://github.com/apache/pekko-http/pull/2577)).
* Client: do not reuse a pooled connection after a request with `Connection: close`, also when the server's
  response does not have that header ([PR2460](https://github.com/apache/pekko-http/pull/2460)).
* Client: a connection pool that rejected a request because `max-open-requests` was reached can shut down again, and
  stops when it is idle. Before, `Http().shutdownAllConnectionPools()` never completed after such a rejection
  ([PR2578](https://github.com/apache/pekko-http/pull/2578)).
* Client: a request that waits for the shutdown of its connection pool is now also sent if the shutdown fails, for
  example because the materializer of the pool was stopped. Such a request was never completed
  ([PR2576](https://github.com/apache/pekko-http/pull/2576)).
* Client: do not send another request on a connection after an error response to a request with
  `Expect: 100-continue`. The server could take its first bytes for the entity that was announced and not sent
  ([PR2462](https://github.com/apache/pekko-http/pull/2462)).
* Client: do not reuse a pooled connection after an error response to a request with `Expect: 100-continue`, which
  the client closes. The next request could be sent to the closing connection and fail with `Connection was shutdown.`
  ([PR2463](https://github.com/apache/pekko-http/pull/2463)).
* Client: fail the request when its connection pool cannot be started, for example because a custom `ClientTransport`
  throws an exception. The request was never completed, and the client lost track of all other running pools
  ([PR2575](https://github.com/apache/pekko-http/pull/2575)).
* Client: a request that reaches a connection pool just after the materializer of the pool was stopped is sent to a new
  pool, which uses the materializer of the request. Before, the request was never completed
  ([PR2590](https://github.com/apache/pekko-http/pull/2590)).
* Client: do not send the next request on a pooled connection that closes because the application cancelled the entity
  of the previous response. The request failed with `SubscriptionWithCancelException$NoMoreElementsNeeded` or with the
  exception that the application had thrown while it was reading that entity
  ([PR2588](https://github.com/apache/pekko-http/pull/2588)).
* Client: a pooled request now fails with the actual failure of its connection, for example an `SSLException`, an
  `IllegalResponseException` or an `IOException` of a custom `ClientTransport`, also when that failure only reaches the
  pool as a cancellation. Before, it could fail with a `StreamTcpException` that only said "Connection was cancelled
  (caused by a failure of the underlying HTTP connection)", most often with
  `pekko.http.client.stream-cancellation-delay = 0`. A connection that is cancelled without a failure is still reported
  in that way. On a direct connection, the source of the requests is cancelled with that failure as well
  ([PR2642](https://github.com/apache/pekko-http/pull/2642)).
* Client: a connection pool now also backs off after a failed connection attempt with
  `pekko.http.client.stream-cancellation-delay = 0`. Before, `base-connection-backoff` was ignored then, for example
  when the server refused the connection, and all retries were used up at once
  ([PR2642](https://github.com/apache/pekko-http/pull/2642)).
* When a failure ends the sending of an entity early, the stream of that entity is now cancelled with this failure: the
  failure of the connection, for example a reset or the `idle-timeout`, or for HTTP/2 also a `PeerClosedStreamException`
  when the peer resets the stream with a code other than `NO_ERROR` or `CANCEL`. Before, the response entity of an
  HTTP/1.1 server and, in most cases, an entity sent over HTTP/2 were cancelled as if the rest was not needed any more,
  so the application could not tell the difference. A materialized value of that stream, such as the `Future[IOResult]`
  of `FileIO.fromPath`, now fails too in this case
  ([PR2643](https://github.com/apache/pekko-http/pull/2643)).

#### HTTP/2

* HPACK: keep indexing when the dynamic table is at full capacity, and use the length of the
  name actually resolved from the table when checking a value ([PR1421](https://github.com/apache/pekko-http/pull/1421), [PR1600](https://github.com/apache/pekko-http/pull/1600)).
* Apply `SETTINGS_INITIAL_WINDOW_SIZE` changes to stream windows as specified in RFC 9113 §6.9.2, and
  acknowledge a `SETTINGS` frame before sending DATA that it newly allows ([PR1422](https://github.com/apache/pekko-http/pull/1422), [PR1594](https://github.com/apache/pekko-http/pull/1594)).
* Free stream capacity as soon as an entity is cancelled, send `RST_STREAM` before a reset stream is closed,
  and write the final response bytes before the connection completes ([PR1423](https://github.com/apache/pekko-http/pull/1423), [PR1540](https://github.com/apache/pekko-http/pull/1540), [PR1455](https://github.com/apache/pekko-http/pull/1455)).
* Client: deliver the final response after interim `1xx` responses, and accept a content-free response that
  ends with an empty DATA frame ([PR1450](https://github.com/apache/pekko-http/pull/1450), [PR1449](https://github.com/apache/pekko-http/pull/1449)).
* Measure the ping timeout with elapsed time rather than by counting timer callbacks ([PR1462](https://github.com/apache/pekko-http/pull/1462)).
* Client: fail a response entity that is cut short by the end of the transport, and fail the response stream
  when the network side cancels. Entities that were already complete stay readable after a clean close
  ([PR1525](https://github.com/apache/pekko-http/pull/1525), [PR1479](https://github.com/apache/pekko-http/pull/1479), [PR1440](https://github.com/apache/pekko-http/pull/1440)).
* Server: send `100 Continue` before waiting for the request body ([PR1545](https://github.com/apache/pekko-http/pull/1545)).
* Do not add a header field with a character above `U+00FF` in its name or value to the HPACK encoder's
  dynamic table, which keeps the encoder's table the same as the peer's ([PR1552](https://github.com/apache/pekko-http/pull/1552)).
* Client: keep a response status code that is not predefined or registered, and handle it according to its
  class, instead of rejecting the response ([PR1586](https://github.com/apache/pekko-http/pull/1586)).
* Server: return connection-level receive window credit when a request entity with buffered data is discarded,
  instead of waiting for a later DATA frame ([PR1662](https://github.com/apache/pekko-http/pull/1662)).
* Server: after the `400 Bad Request` for a malformed request whose body the client is still sending, reset
  the stream with `RST_STREAM(PROTOCOL_ERROR)`. Other streams on the connection are not affected ([PR1663](https://github.com/apache/pekko-http/pull/1663)).
* Count the padding of a DATA frame against the connection and stream receive windows. The padding is not
  exposed to the application and does not count towards `content-length` ([PR1666](https://github.com/apache/pekko-http/pull/1666)).
* Client: retire a connection when its stream identifiers run out, in the same way as after a graceful `GOAWAY`.
  The next identifier would have overflowed. A managed client sends the next request on a new connection; a direct
  connection delivers the responses to the requests it has sent and then ends. See the
  @ref[HTTP/2 client documentation](../client-side/http2.md#local-stream-identifier-exhaustion)
  ([PR1667](https://github.com/apache/pekko-http/pull/1667)).
* Count DATA that is discarded because its stream is already closed, or was refused during a graceful
  shutdown, against the connection receive window, and return the credit. Such DATA could previously use up the
  connection window and stall the other streams ([PR1668](https://github.com/apache/pekko-http/pull/1668), [PR2222](https://github.com/apache/pekko-http/pull/2222)).
* Client: hold requests back while the peer's concurrent stream limit is reached, honor limits above
  `Int.MaxValue`, and keep buffered requests while reconnecting ([PR1673](https://github.com/apache/pekko-http/pull/1673), [PR1687](https://github.com/apache/pekko-http/pull/1687), [PR1682](https://github.com/apache/pekko-http/pull/1682)).
* Reject an attempt to reparent the root of the priority tree, leaving the tree unchanged ([PR1674](https://github.com/apache/pekko-http/pull/1674)).
* Server: send response trailers when the response entity is empty ([PR1678](https://github.com/apache/pekko-http/pull/1678)).
* Client: render the `:authority` pseudo-header from the host and port only, without userinfo ([PR1680](https://github.com/apache/pekko-http/pull/1680)).
* Client: a raw `User-Agent` header on a request now overrides the configured value, as for HTTP/1.1. A value
  that fails the HTTP/2 field-value checks is not sent; a warning is logged and the configured value is used
  ([PR2052](https://github.com/apache/pekko-http/pull/2052)).
* Answer a frame that is too short for the fields its type and flags require, such as a padded DATA frame of
  length 0, with `GOAWAY(FRAME_SIZE_ERROR)`. Such a frame stalled the connection ([PR2061](https://github.com/apache/pekko-http/pull/2061)).
* Server: with `incoming-strict-entity-data-collection-threshold` enabled, dispatch a collected request when
  its stream ends with a trailer section rather than with a DATA frame ([PR2079](https://github.com/apache/pekko-http/pull/2079)).
* Close the connection after a connection error. Most connection errors only queued a `GOAWAY` and kept the
  connection open, which RFC 9113 §5.4.1 does not allow. A `PING` acknowledgement that matches no ping is now
  ignored ([PR2097](https://github.com/apache/pekko-http/pull/2097)).
* Client: deliver a response that is already complete when the server then asks the client to stop uploading
  the request body ([PR2178](https://github.com/apache/pekko-http/pull/2178)).
* Ignore the reserved bit of the `Last-Stream-ID` in a `GOAWAY` frame ([PR2227](https://github.com/apache/pekko-http/pull/2227)).
* Accept an `RST_STREAM` or `GOAWAY` error code with the high bit set as an unknown code. It failed the
  connection with an exception ([PR2352](https://github.com/apache/pekko-http/pull/2352)).
* Close a stream that is reset with `FLOW_CONTROL_ERROR` for exceeding its stream-level window. A response was
  still sent on it, or kept its entity source running and counted against `max-concurrent-streams`
  ([PR2357](https://github.com/apache/pekko-http/pull/2357)).
* Client: open at most 100 concurrent streams until the server's first `SETTINGS` frame has arrived, the
  smallest limit RFC 9113 §6.5.2 recommends. Before, a burst of requests on a new connection could open more
  streams than the server allows ([PR2414](https://github.com/apache/pekko-http/pull/2414)).
* Managed client: when a connection fails with several requests in flight, answer each of them with the generated
  `502` response and go on with a new connection. If the next request arrived before the application had taken all of
  these responses, the rest of them were lost and the client could fail with `cannot pull port twice`
  ([PR2466](https://github.com/apache/pekko-http/pull/2466)).
* Client: deliver the responses that an HTTP/2 connection has received in full when the connection ends while its
  cancellation is held back by `stream-cancellation-delay`. Such responses were lost, and an unread response entity
  ended early without an error ([PR2468](https://github.com/apache/pekko-http/pull/2468)).
* When a stream is reset because the entity being sent on it failed, fail the incoming entity of that stream as
  well. On a server, and on a direct client connection, a consumer of that entity was not notified, and reading its
  buffered data after the reset failed the whole connection with all its other streams. A client response that has
  been received completely stays readable ([PR2467](https://github.com/apache/pekko-http/pull/2467)).
* Server: apply the `SETTINGS_HEADER_TABLE_SIZE` that a client announces in the `HTTP2-Settings` field of an `h2c`
  upgrade request to the HPACK encoder. The first response was encoded against the default table size
  ([PR2476](https://github.com/apache/pekko-http/pull/2476)).
* Send all the `CONTINUATION` frames of a header block that is larger than the frame size, also when no more frames
  follow it. The peer could get a header block without `END_HEADERS` ([PR2498](https://github.com/apache/pekko-http/pull/2498)).

* Ignore the reserved bit of the window size increment in an HTTP/2 `WINDOW_UPDATE` frame, as RFC 9113 section 6.9
  requires. A positive increment with that bit set was read as a negative number and rejected, with a `GOAWAY` on
  stream 0 and a `RST_STREAM` on other streams ([PR2523](https://github.com/apache/pekko-http/pull/2523)).
* Close the connection with `GOAWAY(PROTOCOL_ERROR)` right after a `WINDOW_UPDATE` frame with a zero increment on a
  stream. Before, only the stream was reset, although no further frame was read, and the connection ended only later
  ([PR2629](https://github.com/apache/pekko-http/pull/2629)).
* Client: treat a `GOAWAY` with an error code like a graceful one. The client stops sending requests on that
  connection, fails the requests above the `Last-Stream-ID` that have no complete response yet, and closes the
  connection once the others have ended.
  Before, the frame was ignored, and requests sent after it were lost when the server closed the connection. A late
  response to a request above the `Last-Stream-ID` is now ignored. After a graceful `GOAWAY` it failed the whole
  connection before. See the
  @ref[HTTP/2 client documentation](../client-side/http2.md#peer-initiated-connection-retirement)
  ([PR2566](https://github.com/apache/pekko-http/pull/2566)).
* Client: cancel the request entity when the application cancels the entity of a response that arrives while the request
  is still being sent. Only the stream was reset before. The source of the request was left open, and as soon as it had
  more data, the whole connection failed ([PR2644](https://github.com/apache/pekko-http/pull/2644)).
* Server: fail the request entity with a `LocallyResetStreamException` when the stream is reset because a
  `WINDOW_UPDATE` frame took its flow-control window above 2^31-1. Before, the entity was left open if the response had
  already been started, and reading it further failed the whole connection with `INTERNAL_ERROR`. Server and client: also
  give back the connection-level window that the unread data of such a stream takes up
  ([PR2630](https://github.com/apache/pekko-http/pull/2630)).

#### WebSocket

* Client: accept a `Connection` header with a list of tokens, accept the selection of a subprotocol that was
  offered through an extra request header, and leave an empty query out of the handshake request target
  ([PR1428](https://github.com/apache/pekko-http/pull/1428), [PR1822](https://github.com/apache/pekko-http/pull/1822), [PR1754](https://github.com/apache/pekko-http/pull/1754)).
* Client: reject a handshake response that selects an extension the client did not offer ([PR1436](https://github.com/apache/pekko-http/pull/1436)).
* Complete or fail the upgrade result when the opening handshake stops or the peer closes early, instead of
  leaving it pending ([PR1461](https://github.com/apache/pekko-http/pull/1461), [PR1672](https://github.com/apache/pekko-http/pull/1672)).
* Render empty streamed messages ([PR1484](https://github.com/apache/pekko-http/pull/1484)).
* Client: ignore `Sec-WebSocket-Key` and `Sec-WebSocket-Version` headers supplied as extra request headers,
  so that the generated ones are sent exactly once ([PR1606](https://github.com/apache/pekko-http/pull/1606)).
* Server: collect subprotocol offers that are split over several `Sec-WebSocket-Protocol` headers, and decline
  a `permessage-deflate` offer with a non-canonical window size ([PR1609](https://github.com/apache/pekko-http/pull/1609), [PR1686](https://github.com/apache/pekko-http/pull/1686)).
* Client: accept an interim `1xx` response before the `101 Switching Protocols` of the opening handshake
  instead of failing the upgrade ([PR2142](https://github.com/apache/pekko-http/pull/2142)).
* Inflate the data of a compressed (`permessage-deflate`) frame as it arrives instead of once the frame is
  complete. `compression.max-allocation` is now applied while the frame is being received, and the compressed
  data of a frame is no longer buffered without a limit ([PR2294](https://github.com/apache/pekko-http/pull/2294)).
* Keep reading frames after the application has cancelled the incoming message stream, for example with
  `Sink.cancelled` or `Sink.head`. Before, the next message of the peer stopped the connection from reading, so that
  a later Ping was not answered and a Close was not seen ([PR2469](https://github.com/apache/pekko-http/pull/2469)).
* `Sec-WebSocket-Key.isValid` returns `false` for a key that is not valid Base64, instead of throwing a
  `NullPointerException` or accepting a key with characters outside the Base64 alphabet. Keys received over
  HTTP/1.1 were not affected, as the header parser only models well-formed values
  ([PR2554](https://github.com/apache/pekko-http/pull/2554)).
* Inflate the data that follows a final DEFLATE block (`BFINAL` = 1) in a connection with `permessage-deflate`, which
  [RFC 7692, section 7.2.3.4](https://www.rfc-editor.org/rfc/rfc7692.html#section-7.2.3.4) allows a sender to use.
  Before, the first message with such a block was received, but every compressed message after it was delivered empty
  ([PR2599](https://github.com/apache/pekko-http/pull/2599)).
* Client: accept a valid opening handshake with `modeled-header-parsing = off`. Before, every upgrade failed with
  "invalid `Sec-WebSocket-Accept` header" ([PR2637](https://github.com/apache/pekko-http/pull/2637)).

#### Headers and model

* `Uri`: keep the characters that follow an unpaired surrogate when encoding, and normalize the default port
  of a scheme given in mixed case ([PR1426](https://github.com/apache/pekko-http/pull/1426), [PR1745](https://github.com/apache/pekko-http/pull/1745)).
* `Content-Type` and `Accept`: accept empty parameter slots between semicolons ([PR1471](https://github.com/apache/pekko-http/pull/1471)).
* Cookies: accept `Expires` dates with a `-0000` offset, single-digit time components and full English month
  names ([PR1493](https://github.com/apache/pekko-http/pull/1493), [PR1458](https://github.com/apache/pekko-http/pull/1458), [PR1639](https://github.com/apache/pekko-http/pull/1639)).
* Multipart: generate the default boundary with a `SecureRandom`, and render the boundaries of a strict
  entity by position ([PR1689](https://github.com/apache/pekko-http/pull/1689), [PR1482](https://github.com/apache/pekko-http/pull/1482)).
* `Retry-After`: parse a zero-padded number of seconds ([PR1721](https://github.com/apache/pekko-http/pull/1721)).
* `Cache-Control`: parse directive names case-insensitively and accept quoted decimal arguments
  ([PR1733](https://github.com/apache/pekko-http/pull/1733), [PR1744](https://github.com/apache/pekko-http/pull/1744)).
* Range units: recognize `bytes` and `none` case-insensitively ([PR1739](https://github.com/apache/pekko-http/pull/1739)).
* Entity tags: keep literal backslashes ([PR1742](https://github.com/apache/pekko-http/pull/1742)).
* Keep whitespace inside quoted strings when parsing modeled headers, for instance in a `filename` or a
  multipart `boundary` ([PR1753](https://github.com/apache/pekko-http/pull/1753)).
* `Link`: parse parameter names case-insensitively and accept a quoted `hreflang` ([PR1755](https://github.com/apache/pekko-http/pull/1755)).
* `TE`: keep the weight of a transfer coding ([PR1767](https://github.com/apache/pekko-http/pull/1767)).
* `Content-Disposition`: match complete disposition type tokens, match the form-data `name` parameter name
  case-insensitively and accept whitespace after an extended `filename*` ([PR1777](https://github.com/apache/pekko-http/pull/1777), [PR1726](https://github.com/apache/pekko-http/pull/1726), [PR1783](https://github.com/apache/pekko-http/pull/1783)).
* `Link`: escape quotes and backslashes in a rendered `title`, and quote a `media` value that is not a token
  ([PR1897](https://github.com/apache/pekko-http/pull/1897)).
* Cookies: accept a month given as a longer prefix of its name, such as `Sept`, in an `Expires` date. Such a
  cookie was read as already expired ([PR2169](https://github.com/apache/pekko-http/pull/2169)).
* Multipart: read all parts of an entity in which a boundary line directly follows the headers of a part, without an
  empty line in between. Depending on how the content was split into reads, the parser failed with an
  `IllegalStateException` or the parts after it did not arrive ([PR2413](https://github.com/apache/pekko-http/pull/2413)).
* Multipart: render a streamed message without any parts with only the closing boundary, as a strict one. The entity
  was empty, or never completed ([PR2457](https://github.com/apache/pekko-http/pull/2457)).
* Multipart: read the `Content-Disposition` and `Content-Range` headers of body parts even with
  `modeled-header-parsing = off`. With that setting, unmarshalling `multipart/form-data` and `multipart/byteranges`
  entities failed, and so did form fields and file uploads. The parts of a `Multipart.General` now also contain the
  models of these two headers instead of a `RawHeader` ([PR2638](https://github.com/apache/pekko-http/pull/2638)).
* `Age` and the `max-age`, `max-stale`, `min-fresh` and `s-maxage` cache directives: render a negative number of
  seconds, such as a computed lifetime that has already ended, as `0` and not as a value like `-1` that is not
  allowed there. The model keeps the value that the application set
  ([PR2526](https://github.com/apache/pekko-http/pull/2526)).
* `Uri`: recognize an IPv4 address that is directly followed by a query or a fragment, as in
  `http://192.0.2.1?x=y`, as an IPv4 host. It was read as a named host, so the HTTP/1.1 server answered an
  absolute-form request with such a target and a matching `Host` header with `400 Bad Request`
  ([PR2571](https://github.com/apache/pekko-http/pull/2571)).
* `Uri.IPv6Host`: create the host from the 16 bytes of an IPv4-mapped IPv6 address, such as
  `::ffff:192.0.2.1`. It failed with a `ClassCastException`
  ([PR2573](https://github.com/apache/pekko-http/pull/2573)).
* `HttpEntity.Chunked.transformDataBytes`: skip an empty `ByteString` that the transformer emits. It failed
  the entity stream with an `IllegalArgumentException`, while `Strict` and `Default` entities accepted the
  same transformer ([#2569](https://github.com/apache/pekko-http/issues/2569),
  [PR2581](https://github.com/apache/pekko-http/pull/2581)).
* `HttpCookie`, `ErrorInfo` and the `HostConnectionPool` of the Scala DSL now have a hash code that is consistent with
  `equals`. Equal instances were kept twice in a set, for example, and so were equal `Set-Cookie` headers
  ([#2603](https://github.com/apache/pekko-http/issues/2603), [PR2607](https://github.com/apache/pekko-http/pull/2607)).
* `MediaRange.withParams`: take the weight of a range for a single media type from a `q` parameter, as documented and as
  for the wildcard ranges. It was added to the media type as an ordinary parameter, so the weight did not change and the
  range no longer matched its own media type ([#2649](https://github.com/apache/pekko-http/issues/2649),
  [PR2651](https://github.com/apache/pekko-http/pull/2651)).
* `HttpEntity.withContentType` now always applies the given content type. Before, it ignored a multipart boundary that only
  differed in case, for example, so that the entity could not be parsed. Media types with such boundaries are no longer
  equal, because boundaries are case-sensitive
  ([#2648](https://github.com/apache/pekko-http/issues/2648), [PR2652](https://github.com/apache/pekko-http/pull/2652)).
* `Uri.Path`: keep the stack depth of the path operations, such as `length`, `++`, `startsWith`, `equals` and `hashCode`,
  independent of the number of segments and slashes in the path. They could run out of stack for a very long path. The
  same applies to resolving a relative URI and to `pathSegments` in Java
  ([PR2654](https://github.com/apache/pekko-http/pull/2654)).
* Match the names in header values, such as the authentication scheme `Basic`, the attributes of a cookie and the
  disposition types, only with ASCII letters, in any case. Two other characters whose lower case is an ASCII letter were
  taken for that letter
  ([PR2658](https://github.com/apache/pekko-http/pull/2658)).
* `Uri`: a `..` segment now also removes the segment before it if that one is empty, as specified by RFC 3986, so that
  `/a//../b` is normalized to `/a/b`. The `..` was dropped without any effect, which gave `/a//b`
  ([PR2660](https://github.com/apache/pekko-http/pull/2660)).

#### Routing and coding

* Report an out-of-range WebSocket `close-timeout` as a `ConfigurationException` that names the setting
  ([PR1486](https://github.com/apache/pekko-http/pull/1486)).
* `conditional` with only a `Last-Modified`: an `If-None-Match` header now takes precedence over
  `If-Modified-Since`, as specified by RFC 9110 §13.2.2 ([PR1868](https://github.com/apache/pekko-http/pull/1868), [PR1881](https://github.com/apache/pekko-http/pull/1881)).
* Release every inflater when a deflate or gzip decoding stream stops ([PR1915](https://github.com/apache/pekko-http/pull/1915)).
* `gzip` and `deflate` encoding: flush the whole chunk of a streamed entity. For data that does not compress well, the end
  of a chunk of more than about 1000 bytes was only sent together with the next chunk
  ([PR2595](https://github.com/apache/pekko-http/pull/2595)).
* Java server builder: a route bound with a custom materializer now runs with that materializer rather than
  the system materializer ([PR1940](https://github.com/apache/pekko-http/pull/1940)).
* Java DSL: the `cache` and `alwaysCache` directives now bypass the cache for a request that the keyer is not defined
  for, as documented and as in the Scala DSL. Such a request was answered with `500 Internal Server Error`
  ([PR2593](https://github.com/apache/pekko-http/pull/2593)).
* `conditional`: evaluate `If-Match` and `If-None-Match` entity tags that are spread over several header
  lines, not only those on the first line ([PR1974](https://github.com/apache/pekko-http/pull/1974)).
* Range requests: resolve the end of a byte range against the entity length before converting it to an
  exclusive offset, so that a range ending at `Long.MaxValue` no longer overflows ([PR1979](https://github.com/apache/pekko-http/pull/1979)).
* `Unmarshaller.UnsupportedContentTypeException`: two exceptions are now equal only when their content types are, also
  when one of them is from the Java DSL. In the Scala DSL any two were equal. This exception and
  `UnsupportedRequestContentTypeRejection` now have a hash code that is consistent with `equals`
  ([#2601](https://github.com/apache/pekko-http/issues/2601),
  [#2602](https://github.com/apache/pekko-http/issues/2602),
  [PR2597](https://github.com/apache/pekko-http/pull/2597)).
* The default messages for `415 Unsupported Media Type` and `406 Not Acceptable` now list each supported value only once
  ([#2602](https://github.com/apache/pekko-http/issues/2602),
  [PR2597](https://github.com/apache/pekko-http/pull/2597)).
* The generated `405 Method Not Allowed` response lists `HEAD` in `Allow` for `GET` routes when
  `transparent-head-requests` is enabled ([PR2022](https://github.com/apache/pekko-http/pull/2022)).
* Use the marshaller that content negotiation selected when two candidates have content types that differ
  only in the case of a parameter value, such as a multipart boundary ([PR2053](https://github.com/apache/pekko-http/pull/2053)).
* `conditional`: a wildcard `If-Match: *` now matches whenever the resource has an entity tag, including a
  weak one, instead of answering `412 Precondition Failed` ([PR2077](https://github.com/apache/pekko-http/pull/2077)).
* Server-sent events: ignore one leading UTF-8 byte order mark when unmarshalling an event stream, so that
  the first event is not lost ([PR2082](https://github.com/apache/pekko-http/pull/2082)).
* Keep a leading space in the data lines, the type and the id of a `ServerSentEvent` when the event is sent. The
  receiver removes one space after the colon, so such a value lost its first space, and an event with a single space
  as data was taken for a heartbeat ([#2600](https://github.com/apache/pekko-http/issues/2600),
  [PR2606](https://github.com/apache/pekko-http/pull/2606)).
* Java file listing directives: accept a `DirectoryRenderer` that is given as a lambda. The route failed
  unless the renderer also implemented the Scala interface ([PR2208](https://github.com/apache/pekko-http/pull/2208)).
* Java DSL: `mapRouteResultPF` and `mapRouteResultWithPF` now pass a route result on unchanged when the partial function
  is not defined for it, as in the Scala DSL. Such a request was answered with `500 Internal Server Error`
  ([PR2594](https://github.com/apache/pekko-http/pull/2594)).
* `EncodingNegotiator.pickEncoding` returns `identity` when it is the only coding on offer and the request
  accepts it, also when `Accept-Encoding` names other codings only ([PR2220](https://github.com/apache/pekko-http/pull/2220)).
* XML unmarshalling: detect the encoding from the byte order mark or the XML declaration when the `Content-Type`
  has no charset. Such an entity was always decoded as UTF-8. Bytes that are invalid in the detected encoding now
  fail the unmarshalling instead of being replaced ([PR2452](https://github.com/apache/pekko-http/pull/2452)).
* Java DSL: failures of a `CompletionStage` no longer reach routes as a `CompletionException` when it is returned from
  `handle`, `completeOrRecoverWith`, an asynchronous authenticator, `Unmarshaller.async`, `Unmarshaller.flatMap`,
  `mapRouteResultFuture`, `mapRouteResultWith` or `recoverRejectionsWith`. An `ExceptionHandler` now sees the original
  exception, and a path segment or an entity that an asynchronous unmarshaller refuses with an
  `IllegalArgumentException` is rejected as it is by a synchronous one. A request is now also answered when
  a stage passed to `onSuccess`, `onComplete` or `complete` fails with a fatal error such as a `NoClassDefFoundError`
  ([PR2598](https://github.com/apache/pekko-http/pull/2598)).
* Accept a typed form field in a multipart part whose `Content-Type` has no charset, such as a plain `text/plain`.
  The request was rejected with `400 Bad Request` ([PR2459](https://github.com/apache/pekko-http/pull/2459)).
* Leave an HTTP/1.0 message with a strict or other known-length entity unencoded. Encoding it failed with an
  `IllegalArgumentException`, because the encoded entity is chunked, which HTTP/1.0 does not allow. A close-delimited
  HTTP/1.0 response is encoded as before ([PR2428](https://github.com/apache/pekko-http/pull/2428)).
* Return a response whose status code does not allow an entity, such as `204` or `304`, unchanged when it is decoded.
  With a `Content-Encoding` header, decoding it failed with an `IllegalArgumentException`
  ([PR2429](https://github.com/apache/pekko-http/pull/2429)).
* Remove an explicit `Content-Length` header, modeled or raw, from a message that is decoded or encoded. It kept the
  length of the original entity. This only concerns the message model: the renderers take the length from the entity
  and did not send such a header ([PR2432](https://github.com/apache/pekko-http/pull/2432), [PR2464](https://github.com/apache/pekko-http/pull/2464)).
* Decode an HTTP/1.0 message with a compressed entity of known length. Decoding it failed with an
  `IllegalArgumentException`, so that `decodeRequest` and `decodeRequestWith` answered such a request with
  `500 Internal Server Error`. The inner route gets the decoded request as an HTTP/1.1 request, while the response is
  still sent as HTTP/1.0; a decoded response stays HTTP/1.0 with a close-delimited entity
  ([PR2465](https://github.com/apache/pekko-http/pull/2465)).
* `formFieldMap`, `formFieldMultiMap` and `formFieldSeq` (`formFieldList` in Java): give the inner route the form as a
  strict entity, so that it can read the form again, for instance with `formField`. If the request entity was streamed,
  such a request was answered with `400 Bad Request` or `500 Internal Server Error`
  ([PR2611](https://github.com/apache/pekko-http/pull/2611)).
* `formField` and `formFields`: do not read the entity of a request that is not a form. Such a request is rejected because
  of its content type, but if its entity was streamed, a route alternative that can handle it, for instance with
  `entity(as[String])`, could not read the entity any more, and the request was answered with `400 Bad Request` or
  `500 Internal Server Error`. If nothing reads the entity, the server now sends the response, for instance
  `415 Unsupported Media Type`, before the entity has arrived, and may close the connection after it
  ([PR2622](https://github.com/apache/pekko-http/pull/2622)).
* `ContentTypeResolver`: recognize the `.gz` suffix of a precompressed file in any case. A file such as `bundle.js.GZ`
  was served as `application/x-compressed` without a `Content-Encoding` header
  ([#2650](https://github.com/apache/pekko-http/issues/2650), [PR2653](https://github.com/apache/pekko-http/pull/2653)).
* The default directory listing (`listDirectoryContents`, `getFromBrowseableDirectory`): do not render links that start
  with `//`, which name another host. The path of the listing no longer gets a second slash if the matched path ends with
  a slash, as with `pathSingleSlash`. If the request path itself starts with `//`, the links start with `/.//`. A custom
  `DirectoryRenderer` has to do the same with a path that starts with `//` ([PR2661](https://github.com/apache/pekko-http/pull/2661)).

#### Build

* Add `pekko-http-jackson3` to the BOM (`pekko-http-bom`), which only managed `pekko-http-jackson` ([PR2295](https://github.com/apache/pekko-http/pull/2295)).

### Performance

* HTTP/2 server: avoid an extra dispatch when the handler's response `Future` is already completed
  ([PR1081](https://github.com/apache/pekko-http/pull/1081)).
* Avoid list copies when aggregating repeated query parameters ([PR1444](https://github.com/apache/pekko-http/pull/1444)).
* Reuse the output buffer in the gzip and deflate decoders ([PR1509](https://github.com/apache/pekko-http/pull/1509)).
* Mask WebSocket payloads eight bytes at a time and allocate less for the accept hash
  ([PR1547](https://github.com/apache/pekko-http/pull/1547), [PR1439](https://github.com/apache/pekko-http/pull/1439)).
* HPACK: shorter static table lookups and coalesced table size updates ([PR1550](https://github.com/apache/pekko-http/pull/1550), [PR1438](https://github.com/apache/pekko-http/pull/1438)).
* spray-json: avoid a `ByteString` copy when parsing ([PR1891](https://github.com/apache/pekko-http/pull/1891)).
* `Uri`: parse a raw query string once when it is replaced on an existing `Uri` ([PR1935](https://github.com/apache/pekko-http/pull/1935)).
* XML unmarshalling: decode the entity without first copying its bytes into an array ([PR1936](https://github.com/apache/pekko-http/pull/1936)).
* HTTP/1.1: do not reserve buffer space for the payload when rendering a chunk ([PR1938](https://github.com/apache/pekko-http/pull/1938)).
* File upload directives: drop a redundant check of the file write result ([PR2102](https://github.com/apache/pekko-http/pull/2102)).
* HTTP/1.1: parse a chunk line and the trailer section only once while a chunk arrives, rather than again from
  their start on every read ([PR2412](https://github.com/apache/pekko-http/pull/2412)).
* Parse a long HTTP/1.1 request target, header line or trailer line, and the preamble and part headers of multipart
  content, without starting again at their beginning on every read ([PR2413](https://github.com/apache/pekko-http/pull/2413)).
* Multipart: encode the boundary once when detecting the line end in use, and search for it as a byte array
  ([PR2442](https://github.com/apache/pekko-http/pull/2442)).

### Dependency Changes

* Pekko 2.1.0, which is now the minimum Pekko version ([PR2445](https://github.com/apache/pekko-http/pull/2445))
* zstd-jni 1.6.0-3 (optional dependency, only needed for `Coders.Zstd` and `Coders.Dcz`)
* jackson-databind 2.23.1
* jackson-databind 3.3.1 (`pekko-http-jackson3`)
