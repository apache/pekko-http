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

The changes released in Pekko HTTP 2.0.1 are not repeated here. The changes in 2.0.2 are also part of 2.1.0 and
are listed below.

### API Compatibility

* `RangeUnit.create` in Java now returns `RangeUnits.BYTES` for ASCII case variants of `bytes`.
  The built-in unit's Java `name()` and Scala `name` now return `bytes` rather than `Bytes`.
  HTTP header rendering is unchanged ([PR1765](https://github.com/apache/pekko-http/pull/1765)).

### Behavior Changes

* The `Link` header parser now accepts unquoted `anchor` values that are valid HTTP tokens and URI references,
  such as `anchor=chapter`, as specified by [RFC 8288 §3](https://www.rfc-editor.org/rfc/rfc8288.html#section-3).
  Quoted anchors are still accepted and the renderer still emits quoted anchors ([PR1833](https://github.com/apache/pekko-http/pull/1833)).

* The `Accept`, `Accept-Charset`, `Accept-Encoding`, and `Accept-Language` headers now recognize an uppercase
  `Q` parameter as a quality weight, just like lowercase `q`, as specified by [RFC 9110 §12.4.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-12.4.2) ([PR1731](https://github.com/apache/pekko-http/pull/1731)).

* Pekko HTTP now renders modeled `Accept-Encoding` headers in initial HTTP/1.1 and HTTP/2 responses when
  supplied by an application, including when a handler copies the header from the request. The renderer
  does not add this header on its own ([PR1796](https://github.com/apache/pekko-http/pull/1796)).

* Server `Accept` negotiation now compares media parameter names case-insensitively, per
  [RFC 9110 §5.6.6](https://www.rfc-editor.org/rfc/rfc9110.html#section-5.6.6). Parameter values are compared as
  before, and the public `MediaRange.matches` method and inbound content-type matching are unchanged ([PR1734](https://github.com/apache/pekko-http/pull/1734)).

* Rendered `Accept` wildcard media ranges place the quality weight after all media-range parameters, as
  recommended by [RFC 9110 §12.5.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.1).
  Receiving either parameter order remains supported ([PR1926](https://github.com/apache/pekko-http/pull/1926)).

* For HTTP/1.1 `OPTIONS *`, the server now builds the effective URI from the request's Host field with an empty
  path and query, as specified by [RFC 9112 §3.3](https://www.rfc-editor.org/rfc/rfc9112.html#section-3.3).
  The effective URI host is no longer `*`. Applications that need to distinguish the literal asterisk target
  can enable `pekko.http.server.raw-request-uri-header` and inspect the unchanged `Raw-Request-URI` value ([PR1724](https://github.com/apache/pekko-http/pull/1724)).

* Valid `Content-Language` fields are now modeled as Scala `Content-Language` and Java `ContentLanguage` headers when
  modeled header parsing is enabled. Code that previously matched a `RawHeader` can instead match the new type or read
  the header by name. With modeled header parsing disabled, received fields still use `RawHeader`.
  A received field with an ill-formed language tag still falls back to `RawHeader`, but can now log an
  illegal-header warning when `pekko.http.parsing.illegal-header-warnings` is enabled (the default) ([PR1743](https://github.com/apache/pekko-http/pull/1743)).

* A bare `Partitioned` attribute in a parsed `Set-Cookie` header is now stored in the typed
  `HttpCookie.partitioned` field instead of the generic `extension` field. If your code detects
  partitioned cookies by inspecting `extension` (`getExtension()` in Java), use `partitioned`
  (`partitioned()` in Java) instead ([PR1562](https://github.com/apache/pekko-http/pull/1562)).

* Multipart unmarshallers now recognize the `boundary` parameter name in any ASCII letter case.
  The boundary value remains case-sensitive ([PR1722](https://github.com/apache/pekko-http/pull/1722)).

* Empty `Accept-Charset` and `Accept-Language` fields now parse as typed headers with empty range lists,
  rather than as raw headers. Scala and Java constructors also accept empty lists. Response selection is
  unchanged: an empty field continues to use the same negotiation defaults as an absent field ([PR1736](https://github.com/apache/pekko-http/pull/1736)).

* Built-in marshalling of open-charset media types now respects explicit `Accept-Charset` exclusions.
  A higher-quality wildcard can select an unmentioned standard charset, while a named charset wins a tie.
  If an open-charset representation has no acceptable charset, marshalling tries the other acceptable
  representations and can return `406 Not Acceptable` if none is available. See
  @ref[Marshalling](../common/marshalling.md) for application-controlled charset selection ([PR1766](https://github.com/apache/pekko-http/pull/1766)).

* Explicitly decoding a response with a built-in coder now removes only its matching outermost content coding.
  Selecting a coder that does not match leaves the response unchanged ([#1507](https://github.com/apache/pekko-http/issues/1507), [PR1713](https://github.com/apache/pekko-http/pull/1713)).

* On server WebSocket upgrades, Pekko HTTP renders the generated `Sec-WebSocket-Accept` response
  header exactly once, even if response processing changes the header list. Application changes
  to `Sec-WebSocket-Protocol`, `Sec-WebSocket-Extensions`, and other headers are not affected
  by this change ([PR1608](https://github.com/apache/pekko-http/pull/1608)).

* An HTTP/1.x request with explicit `Connection: close` now closes the connection after the final response,
  even if the application sets `Connection: keep-alive` on that response. If an HTTP/1.0 request lists both
  `close` and `keep-alive`, `close` takes precedence. An implicit HTTP/1.0 close without the `close` option can
  still be overridden as before ([PR1601](https://github.com/apache/pekko-http/pull/1601)).

* When an ordinary HTTP/1.1 response closes the connection and renders a typed or raw `Upgrade` advertisement,
  the renderer keeps the application's existing `upgrade` connection option alongside `close`. This
  does not switch protocols or change the existing WebSocket handshake. See [RFC 9110 §7.8](https://www.rfc-editor.org/rfc/rfc9110.html#section-7.8) ([PR1886](https://github.com/apache/pekko-http/pull/1886)).

* For GET routes using `conditional` with range support and a known `Last-Modified`, a date-form `If-Range`
  with a different date now leaves the full response intact. Previously a later date could select a partial
  response. Prefer a strong entity tag for range revalidation.
  See @ref[conditional](../routing-dsl/directives/cache-condition-directives/conditional.md) ([PR1925](https://github.com/apache/pekko-http/pull/1925)).

* The default HTTP/1 response reason-phrase limit (`pekko.http.parsing.max-response-reason-length`) increased
  from 64 to 512 bytes. Explicit overrides still take precedence
  ([PR1647](https://github.com/apache/pekko-http/pull/1647)).

* `HttpHeader.parse` now accepts standard `asctime` dates with a space-padded single-digit day.
  For example, a valid `Expires` date no longer falls back to an already-expired value.
  Cookie expiry parsing and canonical date rendering are unchanged ([PR1723](https://github.com/apache/pekko-http/pull/1723)).

* An incoming HTTP `Date` with a positive UTC leap second is modeled as the preceding representable
  second on the same day (for example, `23:59:60` becomes `23:59:59`). The public `DateTime` type and
  the interpretation of other date-valued fields, including cookie expiry, are unchanged ([PR1771](https://github.com/apache/pekko-http/pull/1771)).

* A received `Cache-Control` field with no directives is retained as a `RawHeader` without a parse warning.
  This includes an empty value or one containing only list delimiters. See [RFC 9111 §5.2](https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2)
  and [RFC 9110 §5.6.1.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-5.6.1.2). The typed model still
  requires a directive, so a raw field does not hide a later modeled field in typed lookup ([PR1747](https://github.com/apache/pekko-http/pull/1747)).

* A received `Content-Encoding` field with no codings is retained as a `RawHeader` without a parse warning.
  The typed `Content-Encoding` header still requires at least one coding ([PR1884](https://github.com/apache/pekko-http/pull/1884)).

* The default rejection handler now returns `415 Unsupported Media Type` instead of `400 Bad Request`
  for an unsupported request content coding. When the route reports supported concrete codings, the
  `Accept-Encoding` response field lists them and adds `identity;q=0` if uncoded requests are not accepted.
  A `415` for an unsupported content type does not add this field. Update clients or tests that expect
  `400` for an unsupported request content coding. Custom rejection handlers still control their own responses ([PR1798](https://github.com/apache/pekko-http/pull/1798)).

* Files with the `.js` and `.mjs` extensions are now served as `text/javascript` rather than
  `application/javascript`, as recommended by [RFC 9239](https://www.rfc-editor.org/rfc/rfc9239.html).
  `application/javascript` is still available for explicit use and is still parsed ([PR1522](https://github.com/apache/pekko-http/pull/1522)).

* HTTP/1.1: the chunked transfer coding now requires CRLF line ends, as specified in
  [RFC 9112 §7.1](https://www.rfc-editor.org/rfc/rfc9112.html#section-7.1). A bare LF at the end of a
  chunk-size line, at the end of a chunk extension or after the chunk data is no longer accepted, and nor is a
  control character other than HTAB in a chunk extension. This applies to requests and to responses; a peer
  that sends such a message now gets an entity stream error. A bare LF is still accepted in the start line, in
  header fields and in trailer fields ([PR1531](https://github.com/apache/pekko-http/pull/1531)).

* HTTP/1.0: a message with a `Transfer-Encoding` header is now rejected, whether or not it also has a
  `Content-Length` header. The server answers such a request with `400 Bad Request` and closes the connection,
  and the client fails such a response ([PR1532](https://github.com/apache/pekko-http/pull/1532)).

* HTTP/1.0: the server now ignores `Expect: 100-continue` on an HTTP/1.0 request and does not send an interim
  `100 Continue` response for it ([PR1626](https://github.com/apache/pekko-http/pull/1626)).

* HTTP/1.1: a `204 No Content` response is now rendered without `Content-Length` and without
  `Transfer-Encoding` ([PR1595](https://github.com/apache/pekko-http/pull/1595), [PR1832](https://github.com/apache/pekko-http/pull/1832)).

* A `416 Range Not Satisfiable` response for a resource of unknown length no longer carries a `Content-Range`
  header with a made-up length ([PR1831](https://github.com/apache/pekko-http/pull/1831)).

* HTTP/2 server: the `content-length` declared by a request is now checked against the DATA frames received.
  If they do not match, the stream is reset with `RST_STREAM(PROTOCOL_ERROR)` and a request entity that has
  already been dispatched fails with an `EntityStreamException`. Other streams on the connection are not
  affected ([PR1534](https://github.com/apache/pekko-http/pull/1534)).

* HTTP/2: stricter validation of what a peer sends. The first frame of a connection has to be a non-ACK
  `SETTINGS` frame ([PR1457](https://github.com/apache/pekko-http/pull/1457)), an HPACK dynamic table size update is only accepted at the start of a header
  block ([PR1425](https://github.com/apache/pekko-http/pull/1425)) and the HPACK Huffman padding rules are enforced ([PR1424](https://github.com/apache/pekko-http/pull/1424)). Violations are connection
  errors.

* HTTP/2: a response to a `HEAD` request no longer gets a synthesized `content-length: 0`, which matches
  HTTP/1.1. A known positive length is still sent ([PR1737](https://github.com/apache/pekko-http/pull/1737)).

* HTTP/2: the names of trailer fields supplied through the trailer attribute are now sent in lowercase
  ([PR1661](https://github.com/apache/pekko-http/pull/1661)).

* `pekko.http.server.http2.max-concurrent-streams = 0` is now rejected when the settings are created, instead
  of failing later with an `ArithmeticException` ([PR1582](https://github.com/apache/pekko-http/pull/1582)).

* Client: the target host name of an HTTP(S) proxy `CONNECT` must be non-empty and contain only visible ASCII
  characters. A host name with whitespace, control characters or non-ASCII characters is now rejected with an
  `IllegalArgumentException`. This affects host names passed as a `String`, for instance to
  `ClientTransport.connectTo`; an internationalized domain name has to be given in its ASCII (Punycode) form.
  Host names taken from a parsed `Uri` are not affected ([PR1539](https://github.com/apache/pekko-http/pull/1539)).

* WebSocket routing now matches subprotocol names exactly, including their case. A request offering `Chat`
  no longer selects a route for `chat` ([PR1469](https://github.com/apache/pekko-http/pull/1469)).

* The default rejection for a WebSocket handshake that offers an unsupported version now includes
  `Sec-WebSocket-Version: 13`. The status is still `400 Bad Request` ([PR1818](https://github.com/apache/pekko-http/pull/1818)).

* Creating an `HttpCookie` or `HttpCookiePair` with an empty name now throws `IllegalArgumentException`
  ([PR1677](https://github.com/apache/pekko-http/pull/1677)).

* The `DateTime` component factory now rejects days that do not exist in the given month, such as 31 April
  ([PR1640](https://github.com/apache/pekko-http/pull/1640)).

* A two-digit year in an RFC 850 date is now interpreted relative to the current year, as required by
  [RFC 9110 §5.6.7](https://www.rfc-editor.org/rfc/rfc9110.html#section-5.6.7): a date that appears to be more
  than 50 years in the future is taken to be in the past century ([PR1555](https://github.com/apache/pekko-http/pull/1555)).

* Content negotiation for response encoding: an explicitly empty `Accept-Encoding` header now selects the
  unencoded response, and `identity` is accepted when no named or wildcard range matches it
  ([PR1467](https://github.com/apache/pekko-http/pull/1467), [PR1717](https://github.com/apache/pekko-http/pull/1717)).

* Encoding a message that already has a `Content-Encoding` header, including a raw one, now leaves the entity
  and the header as they are instead of encoding it a second time ([PR1470](https://github.com/apache/pekko-http/pull/1470), [PR1508](https://github.com/apache/pekko-http/pull/1508)).

* Content coding names are now matched case-insensitively when routing on `Content-Encoding` and when
  selecting a decoder, and `x-gzip` selects the gzip decoder for responses ([PR1587](https://github.com/apache/pekko-http/pull/1587), [PR1738](https://github.com/apache/pekko-http/pull/1738)).

* CORS responses that depend on the request origin now carry `Vary: Origin` ([PR1429](https://github.com/apache/pekko-http/pull/1429)).

* Empty components in URL-encoded form data are now ignored ([PR1443](https://github.com/apache/pekko-http/pull/1443)).

* `ContentRange.Other.isOther()` now returns `true` ([PR1883](https://github.com/apache/pekko-http/pull/1883)).

* HTTP/2 client: a request with a known-empty entity only gets an automatic `content-length: 0` when its method
  expects content, as the HTTP/1.1 renderer already does. Empty `GET`, `HEAD` and `DELETE` requests are sent
  without `content-length`; an empty `POST` still carries it ([PR1888](https://github.com/apache/pekko-http/pull/1888)).

* A range request with a suffix range for a representation that is known to be empty is answered with the
  original empty `200 OK` response, without `Content-Range`, instead of a partial response ([PR2048](https://github.com/apache/pekko-http/pull/2048)).

### Additions

* HTTP/2 server: opt in to receiving server-wide `OPTIONS *` requests with
  `pekko.http.server.http2.accept-asterisk-options`. Such a request carries the `AttributeKeys.asteriskRequestTarget` attribute
  ([PR981](https://github.com/apache/pekko-http/pull/981)).
* HTTP/2 client: opt in to sending server-wide `OPTIONS *` requests with
  `pekko.http.client.http2.send-asterisk-options` ([PR1732](https://github.com/apache/pekko-http/pull/1732)).
* HTTP/2 client: opt in to reading the trailers of a response that declares `Content-Length: 0` with
  `pekko.http.client.http2.expose-zero-length-response-trailers` ([PR1692](https://github.com/apache/pekko-http/pull/1692)).
* HTTP/2: `hpack-no-index-headers` (server and client) names outbound header fields that should not be added
  to the HPACK dynamic table. A policy can also be set programmatically ([PR1556](https://github.com/apache/pekko-http/pull/1556)).
* WebSocket client: opt in to `permessage-deflate` compression with
  `pekko.http.client.websocket.compression.enabled` ([PR1551](https://github.com/apache/pekko-http/pull/1551)).
* WebSocket client: `pekko.http.client.websocket.opening-timeout` bounds the wait for the opening handshake
  response. The default is `infinite` ([PR1549](https://github.com/apache/pekko-http/pull/1549)).
* WebSocket: the `close-timeout` setting (server and client) configures the wait for a graceful close, which
  was fixed at 3 seconds ([PR1486](https://github.com/apache/pekko-http/pull/1486)).
* WebSocket server: the close code and reason sent when the handler completes can be customized
  ([PR1636](https://github.com/apache/pekko-http/pull/1636)).
* WebSocket client: the close code and reason sent when the outgoing messages complete normally can be set
  with `WebSocketSettings.withClientCompletionClose`. The default stays `1000` without a reason ([PR1830](https://github.com/apache/pekko-http/pull/1830)).
* A typed `partitioned` flag on `HttpCookie` for cookies with the `Partitioned` attribute ([PR1562](https://github.com/apache/pekko-http/pull/1562)).
* A typed `Content-Language` header model ([PR1743](https://github.com/apache/pekko-http/pull/1743)).
* `ContentTypeResolver.withExtensions` maps additional file extensions to media types for the file and
  resource directives ([PR1528](https://github.com/apache/pekko-http/pull/1528)).
* Route-local HTTP coders can be built from a pair of flows, so that a third-party content coding can be used
  with the coding directives ([PR1554](https://github.com/apache/pekko-http/pull/1554)).
* Multipart form data: the encoding of a non-ASCII `filename` can be selected when rendering (`Extended`,
  `Ascii` or `PercentEncoded`) and a percent-encoded filename can be read with `percentDecodedFilename`
  (`getPercentDecodedFilename` in Java) ([PR1494](https://github.com/apache/pekko-http/pull/1494), [PR1497](https://github.com/apache/pekko-http/pull/1497)).
* Java route testkit: `defaultAwaitTimeout` and `awaitTimeout` use `java.time.Duration` ([PR1480](https://github.com/apache/pekko-http/pull/1480)).
* New media types: `application/wasm`, `image/avif`, `application/zstd`, `application/manifest+json` and
  `audio/aac` ([PR1437](https://github.com/apache/pekko-http/pull/1437), [PR1454](https://github.com/apache/pekko-http/pull/1454), [PR1523](https://github.com/apache/pekko-http/pull/1523), [PR1524](https://github.com/apache/pekko-http/pull/1524)).

### Bug Fixes

#### HTTP/1.1

* Read a folded header line the same way whether or not its first line is cached. A folded header whose first
  line had been sent earlier on the connection, or matched a predefined value such as `Accept: */*`, was
  rejected with `400 Bad Request` ([PR1536](https://github.com/apache/pekko-http/pull/1536)).
* Recognize the `QUERY` method in the request parser ([PR1477](https://github.com/apache/pekko-http/pull/1477)).
* Keep received trailer fields in the order in which they were received ([PR1620](https://github.com/apache/pekko-http/pull/1620)).
* Use the root path for a request whose target has a query but no path ([PR1740](https://github.com/apache/pekko-http/pull/1740)).
* Render a modeled `Content-Location` header on requests, and an explicitly supplied `Accept` header on
  responses ([PR1741](https://github.com/apache/pekko-http/pull/1741), [PR1806](https://github.com/apache/pekko-http/pull/1806)).
* Render the `CONNECT` authority for an HTTP(S) proxy consistently, including for IPv6 targets and the default
  ports ([PR1530](https://github.com/apache/pekko-http/pull/1530)).
* Do not render an automatic `Date` that is earlier than the `Last-Modified` of the response ([PR1827](https://github.com/apache/pekko-http/pull/1827)).
* Parse a modeled `Content-Length` exactly instead of silently replacing a 19-digit value with a smaller one
  ([PR1913](https://github.com/apache/pekko-http/pull/1913)).

#### HTTP/2

* Do not add a header field with a character above `U+00FF` in its name or value to the HPACK encoder's
  dynamic table, which keeps the encoder's table the same as the peer's ([PR1552](https://github.com/apache/pekko-http/pull/1552)).
* Further HPACK fixes: keep indexing when the dynamic table is at full capacity, and use the length of the
  name actually resolved from the table when checking a value ([PR1421](https://github.com/apache/pekko-http/pull/1421), [PR1600](https://github.com/apache/pekko-http/pull/1600)).
* Apply `SETTINGS_INITIAL_WINDOW_SIZE` changes to stream windows as specified in RFC 9113 §6.9.2, and
  acknowledge a `SETTINGS` frame before sending DATA that it newly allows ([PR1422](https://github.com/apache/pekko-http/pull/1422), [PR1594](https://github.com/apache/pekko-http/pull/1594)).
* Client: deliver the final response after interim `1xx` responses, and accept a content-free response that
  ends with an empty DATA frame ([PR1450](https://github.com/apache/pekko-http/pull/1450), [PR1449](https://github.com/apache/pekko-http/pull/1449)).
* Client: hold requests back while the peer's concurrent stream limit is reached, honor limits above
  `Int.MaxValue`, and keep buffered requests while reconnecting ([PR1673](https://github.com/apache/pekko-http/pull/1673), [PR1687](https://github.com/apache/pekko-http/pull/1687), [PR1682](https://github.com/apache/pekko-http/pull/1682)).
* Client: fail a response entity that is cut short by the end of the transport, and fail the response stream
  when the network side cancels. Entities that were already complete stay readable after a clean close
  ([PR1525](https://github.com/apache/pekko-http/pull/1525), [PR1479](https://github.com/apache/pekko-http/pull/1479), [PR1440](https://github.com/apache/pekko-http/pull/1440)).
* Client: render the `:authority` pseudo-header from the host and port only, without userinfo ([PR1680](https://github.com/apache/pekko-http/pull/1680)).
* Server: send `100 Continue` before waiting for the request body ([PR1545](https://github.com/apache/pekko-http/pull/1545)).
* Server: send response trailers when the response entity is empty ([PR1678](https://github.com/apache/pekko-http/pull/1678)).
* Free stream capacity as soon as an entity is cancelled, send `RST_STREAM` before a reset stream is closed,
  and write the final response bytes before the connection completes ([PR1423](https://github.com/apache/pekko-http/pull/1423), [PR1540](https://github.com/apache/pekko-http/pull/1540), [PR1455](https://github.com/apache/pekko-http/pull/1455)).
* Measure the ping timeout with elapsed time rather than by counting timer callbacks ([PR1462](https://github.com/apache/pekko-http/pull/1462)).
* Server: return connection-level receive window credit when a request entity with buffered data is discarded,
  instead of waiting for a later DATA frame ([PR1662](https://github.com/apache/pekko-http/pull/1662)).
* Reject an attempt to reparent the root of the priority tree, leaving the tree unchanged ([PR1674](https://github.com/apache/pekko-http/pull/1674)).

#### WebSocket

* Complete or fail the upgrade result when the opening handshake stops or the peer closes early, instead of
  leaving it pending ([PR1461](https://github.com/apache/pekko-http/pull/1461), [PR1672](https://github.com/apache/pekko-http/pull/1672)).
* Client: accept a `Connection` header with a list of tokens, accept the selection of a subprotocol that was
  offered through an extra request header, and leave an empty query out of the handshake request target
  ([PR1428](https://github.com/apache/pekko-http/pull/1428), [PR1822](https://github.com/apache/pekko-http/pull/1822), [PR1754](https://github.com/apache/pekko-http/pull/1754)).
* Client: ignore `Sec-WebSocket-Key` and `Sec-WebSocket-Version` headers supplied as extra request headers,
  so that the generated ones are sent exactly once ([PR1606](https://github.com/apache/pekko-http/pull/1606)).
* Client: reject a handshake response that selects an extension the client did not offer ([PR1436](https://github.com/apache/pekko-http/pull/1436)).
* Server: collect subprotocol offers that are split over several `Sec-WebSocket-Protocol` headers, and decline
  a `permessage-deflate` offer with a non-canonical window size ([PR1609](https://github.com/apache/pekko-http/pull/1609), [PR1686](https://github.com/apache/pekko-http/pull/1686)).
* Render empty streamed messages ([PR1484](https://github.com/apache/pekko-http/pull/1484)).

#### Headers and model

* Keep whitespace inside quoted strings when parsing modeled headers, for instance in a `filename` or a
  multipart `boundary` ([PR1753](https://github.com/apache/pekko-http/pull/1753)).
* `Content-Type` and `Accept`: accept empty parameter slots between semicolons ([PR1471](https://github.com/apache/pekko-http/pull/1471)).
* `Content-Disposition`: match complete disposition type tokens, match the form-data `name` parameter name
  case-insensitively and accept whitespace after an extended `filename*` ([PR1777](https://github.com/apache/pekko-http/pull/1777), [PR1726](https://github.com/apache/pekko-http/pull/1726), [PR1783](https://github.com/apache/pekko-http/pull/1783)).
* `Cache-Control`: parse directive names case-insensitively and accept quoted decimal arguments
  ([PR1733](https://github.com/apache/pekko-http/pull/1733), [PR1744](https://github.com/apache/pekko-http/pull/1744)).
* `Link`: parse parameter names case-insensitively and accept a quoted `hreflang` ([PR1755](https://github.com/apache/pekko-http/pull/1755)).
* `Link`: escape quotes and backslashes in a rendered `title`, and quote a `media` value that is not a token
  ([PR1897](https://github.com/apache/pekko-http/pull/1897)).
* `TE`: keep the weight of a transfer coding ([PR1767](https://github.com/apache/pekko-http/pull/1767)).
* `Retry-After`: parse a zero-padded number of seconds ([PR1721](https://github.com/apache/pekko-http/pull/1721)).
* Range units: recognize `bytes` and `none` case-insensitively ([PR1739](https://github.com/apache/pekko-http/pull/1739)).
* Entity tags: keep literal backslashes ([PR1742](https://github.com/apache/pekko-http/pull/1742)).
* Cookies: accept `Expires` dates with a `-0000` offset, single-digit time components and full English month
  names ([PR1493](https://github.com/apache/pekko-http/pull/1493), [PR1458](https://github.com/apache/pekko-http/pull/1458), [PR1639](https://github.com/apache/pekko-http/pull/1639)).
* `Uri`: keep the characters that follow an unpaired surrogate when encoding, and normalize the default port
  of a scheme given in mixed case ([PR1426](https://github.com/apache/pekko-http/pull/1426), [PR1745](https://github.com/apache/pekko-http/pull/1745)).
* Multipart: generate the default boundary with a `SecureRandom`, and render the boundaries of a strict
  entity by position ([PR1689](https://github.com/apache/pekko-http/pull/1689), [PR1482](https://github.com/apache/pekko-http/pull/1482)).

#### Routing and coding

* `conditional` with only a `Last-Modified`: an `If-None-Match` header now takes precedence over
  `If-Modified-Since`, as specified by RFC 9110 §13.2.2 ([PR1868](https://github.com/apache/pekko-http/pull/1868), [PR1881](https://github.com/apache/pekko-http/pull/1881)).
* Release every inflater when a deflate or gzip decoding stream stops ([PR1915](https://github.com/apache/pekko-http/pull/1915)).
* Range requests: resolve the end of a byte range against the entity length before converting it to an
  exclusive offset, so that a range ending at `Long.MaxValue` no longer overflows ([PR1979](https://github.com/apache/pekko-http/pull/1979)).
* Java server builder: a route bound with a custom materializer now runs with that materializer rather than
  the system materializer ([PR1940](https://github.com/apache/pekko-http/pull/1940)).
* Report an out-of-range WebSocket `close-timeout` as a `ConfigurationException` that names the setting
  ([PR1486](https://github.com/apache/pekko-http/pull/1486)).

### Performance

* Reuse the output buffer in the gzip and deflate decoders ([PR1509](https://github.com/apache/pekko-http/pull/1509)).
* Mask WebSocket payloads eight bytes at a time and allocate less for the accept hash
  ([PR1547](https://github.com/apache/pekko-http/pull/1547), [PR1439](https://github.com/apache/pekko-http/pull/1439)).
* HPACK: shorter static table lookups and coalesced table size updates ([PR1550](https://github.com/apache/pekko-http/pull/1550), [PR1438](https://github.com/apache/pekko-http/pull/1438)).
* Avoid list copies when aggregating repeated query parameters ([PR1444](https://github.com/apache/pekko-http/pull/1444)).
* spray-json: avoid a `ByteString` copy when parsing ([PR1891](https://github.com/apache/pekko-http/pull/1891)).
* XML unmarshalling: decode the entity without first copying its bytes into an array ([PR1936](https://github.com/apache/pekko-http/pull/1936)).
* HTTP/1.1: do not reserve buffer space for the payload when rendering a chunk ([PR1938](https://github.com/apache/pekko-http/pull/1938)).
* HTTP/2 server: avoid an extra dispatch when the handler's response `Future` is already completed
  ([PR1081](https://github.com/apache/pekko-http/pull/1081)).
* `Uri`: parse a raw query string once when it is replaced on an existing `Uri` ([PR1935](https://github.com/apache/pekko-http/pull/1935)).

### Dependency Changes

* zstd-jni 1.6.0-1 (optional dependency, only needed for `Coders.Zstd`)
