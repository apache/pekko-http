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

# 0. Release Notes (2.0.x)

@@@ warning

Pekko HTTP 2.x and Pekko 2.x are not binary compatible with their 1.x releases. Libraries built against
Pekko 1.x or Pekko HTTP 1.x cannot be trusted to work with Pekko HTTP 2.x, and need to be rebuilt and released for
Pekko 2.x. See the @extref:[Pekko 2.0 release notes](pekko-docs:release-notes/releases-2.0.html) for the binary
compatibility changes in the core Pekko modules.

Read the @ref:[migration guide](../migration-guide/migration-guide-1.x-2.x.md) before upgrading from Pekko HTTP 1.x,
and upgrade directly to the latest 2.0.x release.

@@@

## 2.0.2

Release notes for Apache Pekko HTTP 2.0.2. See [GitHub Milestone for 2.0.2](https://github.com/apache/pekko-http/milestone/22?closed=1) for a fuller list of changes.

This is a bug fix release. It is binary compatible with Pekko HTTP 2.0.0 and 2.0.1. It includes further hardening
changes to the HTTP/1 and HTTP/2 message handling. Several of the changes reject input that 2.0.1 accepted; see
the Behavior Changes below.

### Behavior Changes
* HTTP/1.1: the chunked transfer coding now requires CRLF line ends, as specified in
  [RFC 9112 section 7.1](https://www.rfc-editor.org/rfc/rfc9112#section-7.1). A bare LF at the end of a
  chunk-size line, at the end of a chunk extension or after the chunk data is no longer accepted, and nor is a
  control character other than HTAB in a chunk extension. This applies to requests and to responses; a peer
  that sends such a message now gets an entity stream error. The same applies to the trailer section and to
  the empty line that ends the chunked body, including a line break inside a folded trailer value. A bare LF is
  still accepted in the start line and in the header fields of a message
  ([PR1531](https://github.com/apache/pekko-http/pull/1531),
  [PR2298](https://github.com/apache/pekko-http/pull/2298))
* HTTP/1.0: a message with a `Transfer-Encoding` header is now rejected, whether or not it also has a
  `Content-Length` header. HTTP/1.0 has no transfer codings, and such a message was previously framed as
  chunked. The server answers such a request with `400 Bad Request` and closes the connection, and the client
  fails such a response ([PR1532](https://github.com/apache/pekko-http/pull/1532))
* HTTP/2 server: the `content-length` declared by a request is now checked against the DATA frames received.
  If they do not match, the stream is reset with `RST_STREAM(PROTOCOL_ERROR)` and a request entity that has
  already been dispatched fails with an `EntityStreamException`. Other streams on the connection are not
  affected. Previously such a request was delivered with whatever data had arrived
  ([PR1534](https://github.com/apache/pekko-http/pull/1534))
* Client: the target host name of an HTTP(S) proxy `CONNECT` must be non-empty and contain only visible ASCII
  characters. A host name with whitespace, control characters or non-ASCII characters is now rejected with an
  `IllegalArgumentException`, as it would otherwise change the request sent to the proxy. This affects host
  names passed as a `String`, for instance to `ClientTransport.connectTo`; an internationalized domain name
  has to be given in its ASCII (Punycode) form. Host names taken from a parsed `Uri` are not affected
  ([PR1539](https://github.com/apache/pekko-http/pull/1539))
* HTTP/2: a dynamic table size update is only accepted at the start of a header block, as specified in
  [RFC 7541 section 4.2](https://www.rfc-editor.org/rfc/rfc7541#section-4.2). A header block with a size
  update after a header field was previously decoded and is now rejected
  ([PR1425](https://github.com/apache/pekko-http/pull/1425))
* HTTP/2 client: if the connection is closed while a response entity that has already been handed to the
  application is still open, consuming that entity now fails with a connection-aborted
  `IllegalStateException`. Previously the entity could complete normally although not all of its data had
  been delivered. Server request entities are not affected
  ([PR1525](https://github.com/apache/pekko-http/pull/1525))
* HTTP/2 client: the `:authority` pseudo-header is rendered from the host and the optional port only. URI
  userinfo is no longer sent in it, as required by
  [RFC 9113 section 8.3.1](https://www.rfc-editor.org/rfc/rfc9113#section-8.3.1). The request URI model is
  unchanged ([PR1680](https://github.com/apache/pekko-http/pull/1680))
* HTTP/1.0 server: `Expect: 100-continue` is ignored on an HTTP/1.0 request, as required by
  [RFC 9110 section 10.1.1](https://www.rfc-editor.org/rfc/rfc9110#section-10.1.1), so the server no longer
  sends `100 Continue` for it. The header is still present on the request, and HTTP/1.1 requests are not
  affected ([PR1626](https://github.com/apache/pekko-http/pull/1626))
* Reject empty cookie names. Constructing an `HttpCookie` or an `HttpCookiePair` with an empty name now throws
  `IllegalArgumentException`; such a cookie was previously rendered as `Set-Cookie: =value`
  ([PR1677](https://github.com/apache/pekko-http/pull/1677))
* Parsing a `Content-Length` header into the model keeps its exact value. A value of 19 digits or more was
  previously replaced with a smaller number, even when it fitted in a `Long`. A value above `Long.MaxValue`
  is now a parsing error ([PR1913](https://github.com/apache/pekko-http/pull/1913))
* The built-in `deflate` decoder now fails with a `ZipException` at the end of the input if the zlib-wrapped
  member it is decoding has not finished. Such a truncated request or response entity previously completed
  normally with the data decoded so far. Decoded chunks can still be delivered before the failure. Raw DEFLATE
  and `gzip` decoding are unchanged ([PR1916](https://github.com/apache/pekko-http/pull/1916))
* HTTP/1.1: `max-header-value-length` now also applies to the value of a `Content-Length` header. A longer
  value, for instance one padded with leading zeros or whitespace, is rejected like any other header value
  that is too long; the server answers with `431 Request Header Fields Too Large`
  ([PR2291](https://github.com/apache/pekko-http/pull/2291))
* HTTP/1.1: the chunk size of a chunked message is now limited in length. A chunk size whose digits and
  trailing whitespace are longer than 16 + `max-chunk-ext-length` characters (272 by default) fails the entity
  stream. No setting is added ([PR2292](https://github.com/apache/pekko-http/pull/2292))
* A repeated `Content-Length` or `Content-Type` header with the same value as the first one now counts towards
  `max-header-count`, in a message and, for `Content-Type`, in a multipart body part. The repeated header is
  still dropped. A message that was only under the limit because such repeats were not counted is now rejected
  ([PR2293](https://github.com/apache/pekko-http/pull/2293))
* HTTP/1.1: a chunk extension must follow the `chunk-ext` grammar of
  [RFC 9112 section 7.1.1](https://www.rfc-editor.org/rfc/rfc9112#section-7.1.1): any number of `;name`,
  `;name=token` or `;name="quoted string"`, with optional whitespace around `;` and `=`. Anything else, such as
  `;a=`, `;a b`, an unterminated quoted value, an unquoted value containing `/` or `=`, or a trailing `;`, now
  fails the entity stream. In 2.0.1 everything after the `;` up to the line end was accepted. This applies to
  requests and to responses
  ([PR2299](https://github.com/apache/pekko-http/pull/2299))
* HTTP/1 client: the content of a non-2xx response to a `CONNECT` request is now read as its `Content-Length` or
  `Transfer-Encoding` says, and delivered as the entity of that response. Before, every response to `CONNECT` was
  taken to end after its header section, so such content was parsed as the start of the next response. A 2xx
  response still ends after its header section
  ([PR2389](https://github.com/apache/pekko-http/pull/2389))
* HTTP/2 server: a request is rejected with `400 Bad Request` if it has both a non-empty `:authority` and a `Host`
  header that names a different host or port, as recommended by
  [RFC 9113 section 8.3.1](https://www.rfc-editor.org/rfc/rfc9113#section-8.3.1). This includes requests from the
  Pekko HTTP client with an absolute URI and a different explicit `Host` header
  ([PR1535](https://github.com/apache/pekko-http/pull/1535))

### Bug Fixes
* Read a folded header line the same way whether or not its first line is cached. A folded header whose first
  line had been sent earlier on the connection, or matched a predefined value such as `Accept: */*`, was
  rejected with `400 Bad Request` ([PR1536](https://github.com/apache/pekko-http/pull/1536))
* HTTP/2: do not add a header field with a character above `U+00FF` in its name or value to the HPACK
  encoder's dynamic table. Such a field is sent as a literal without indexing, which keeps the encoder's table
  the same as the peer's ([PR1552](https://github.com/apache/pekko-http/pull/1552))
* Generate the default multipart boundary with a `SecureRandom`. The boundary format and length are unchanged,
  and an explicitly supplied boundary or `Random` is still used as given
  ([PR1689](https://github.com/apache/pekko-http/pull/1689))
* HTTP/2: count the name of a header field with an indexed name towards the header size limit using that
  name's own length rather than the length of an earlier name
  ([PR1600](https://github.com/apache/pekko-http/pull/1600))
* HTTP/2: reject an attempt to reparent the root of the priority tree, leaving the tree unchanged
  ([PR1674](https://github.com/apache/pekko-http/pull/1674))
* HTTP/2 server: return connection-level receive window credit when a request entity with buffered data is
  discarded. The credit was previously only returned when a later DATA frame arrived, so the connection could
  stay short of it ([PR1662](https://github.com/apache/pekko-http/pull/1662))
* HTTP/2 client: read the peer's `SETTINGS_MAX_CONCURRENT_STREAMS` as an unsigned 32-bit value. A value of
  2<sup>31</sup> or more was treated as negative and stopped the client from starting new streams
  ([PR1687](https://github.com/apache/pekko-http/pull/1687))
* Release every `Inflater` the `deflate` and `gzip` decoders create, including when decoding stops early or moves
  on to a further concatenated member ([PR1915](https://github.com/apache/pekko-http/pull/1915))
* Range requests: resolve the end of a byte range against the entity length before converting it to an
  exclusive offset, so that a range ending at `Long.MaxValue` no longer overflows
  ([PR1979](https://github.com/apache/pekko-http/pull/1979))
* HTTP/2 server: after answering a malformed request with `400 Bad Request`, reset the stream with
  `RST_STREAM(PROTOCOL_ERROR)` if the client has not finished sending the request. The stream previously stayed
  half-closed, so the client could keep sending DATA for the rejected request. A `400` generated by the
  application is not affected ([PR1663](https://github.com/apache/pekko-http/pull/1663))
* HTTP/2: a frame that is too short for the fields its type and flags require, such as a DATA frame with the
  `PADDED` flag and a length of 0, now ends the connection with `GOAWAY(FRAME_SIZE_ERROR)`. Such a frame
  previously stopped the frame parser, and the frames after it were never processed
  ([PR2061](https://github.com/apache/pekko-http/pull/2061))
* HTTP/1.1 client: a `1xx` response is always treated as an interim response, also when its status code is
  registered as a custom status code. Such a registration could previously make the response look like the
  final one, so that the real final response was matched to the wrong request
  ([PR2004](https://github.com/apache/pekko-http/pull/2004))
* WebSocket: inflate the data of a compressed (`permessage-deflate`) frame as it arrives instead of once the
  frame is complete. `compression.max-allocation` is now applied while the frame is being received, and the
  compressed data of a frame is no longer buffered without a limit
  ([PR2294](https://github.com/apache/pekko-http/pull/2294))
* HTTP/1: the stack depth of the message parser no longer grows with the number of messages in one buffer.
  Enough small pipelined requests on the server, or interim `100 Continue` responses on the client, in a single
  read could make the parse run out of stack ([PR2303](https://github.com/apache/pekko-http/pull/2303))
* HTTP/1.1: the `Content-Type` of an entity is rendered with the same check as other headers, so it is left out
  if it contains a CR, LF or NUL. This covers requests, responses and multipart body parts
  ([PR2381](https://github.com/apache/pekko-http/pull/2381))

### Other Changes
* spray-json: do not copy a `ByteString` that is backed by a single array before parsing it
  ([PR1891](https://github.com/apache/pekko-http/pull/1891))
* Add `pekko-http-jackson3` to the BOM (`pekko-http-bom`), which only managed `pekko-http-jackson`
  ([PR2295](https://github.com/apache/pekko-http/pull/2295))

## 2.0.1

Release notes for Apache Pekko HTTP 2.0.1. See [GitHub Milestone for 2.0.1](https://github.com/apache/pekko-http/milestone/21?closed=1) for a fuller list of changes.

This is a bug fix release. It is binary compatible with Pekko HTTP 2.0.0. A few of the fixes change behavior in
edge cases; see the notes below.

### Bug Fixes
* Validate custom status code reason phrases. Constructing a `StatusCode` whose reason contains a control
  character other than HTAB, DEL, or a character above `U+00FF` now throws `IllegalArgumentException`. When a
  response with an unregistered status code is parsed, such characters are dropped from the received reason
  ([PR1452](https://github.com/apache/pekko-http/pull/1452))
* HTTP/2: decode UTF-8 in header values as HTTP/1.1 does. A value such as `café` was previously surfaced as
  `cafÃ©` ([PR1500](https://github.com/apache/pekko-http/pull/1500))
* Keep the line end after an invalid UTF-8 sequence in a header value, and keep obs-text octets (above `0x7F`)
  in header values instead of rejecting them ([PR1499](https://github.com/apache/pekko-http/pull/1499), [PR1518](https://github.com/apache/pekko-http/pull/1518))
* HTTP/2: drop connection-specific fields (`Connection`, `Keep-Alive`, `Proxy-Connection`, `Transfer-Encoding`
  and `Upgrade`) consistently from outbound headers and trailers, including when set as raw or custom headers.
  They are dropped with a warning ([PR1463](https://github.com/apache/pekko-http/pull/1463))
* Client: handle the framing of empty HTTP/1 `205 Reset Content` responses, so that an empty chunked `205` no
  longer corrupts the next response on a persistent connection. A `205` with a non-empty chunk or a non-zero
  `Content-Length` is rejected ([PR1464](https://github.com/apache/pekko-http/pull/1464))
* WebSocket: terminate empty compressed fragments correctly, and inflate an empty final fragment sent after a
  sync flush ([PR1427](https://github.com/apache/pekko-http/pull/1427))
* WebSocket: accept the registered close codes 1012 to 1014 ([PR1447](https://github.com/apache/pekko-http/pull/1447))

### Dependency Changes

* zstd-jni 1.5.7-28 (optional dependency, only needed for `Coders.Zstd`)

## 2.0.0

@@@ note

Read the binary compatibility warning at the top of this page before upgrading from Pekko HTTP 1.x.

@@@

Release notes for Apache Pekko HTTP 2.0.0. This is the first release of a new major version and includes the changes
from the 2.0.0-M1 and 2.0.0-M2 milestone releases. See the GitHub milestones for
[2.0.0-M1](https://github.com/apache/pekko-http/milestone/11?closed=1),
[2.0.0-M2](https://github.com/apache/pekko-http/milestone/14?closed=1) and
[2.0.0-M3](https://github.com/apache/pekko-http/milestone/17?closed=1) for a fuller list of changes.

Pekko HTTP 2.0.0 is not binary compatible with Pekko HTTP 1.x. Read the
@ref:[migration guide](../migration-guide/migration-guide-1.x-2.x.md) before upgrading. It lists the API, behavior
and configuration changes, including the changed default values.

### Main changes

* Pekko 2.0.0 is the new minimum Pekko version
* Java 17 is the new minimum Java version
* Scala 2.12 support has been dropped
* Deprecated code has been removed, including a number of util classes for Scala version compatibility
* HTTP/2 is enabled by default for servers bound with `Http().newServerAt(...).bind(...)` ([PR928](https://github.com/apache/pekko-http/pull/928))
* The rate of incoming `RST_STREAM` frames, and of empty DATA frames that do not end their stream, is limited by default on HTTP/2 server and client connections ([PR1193](https://github.com/apache/pekko-http/pull/1193), [PR1265](https://github.com/apache/pekko-http/pull/1265), [PR1394](https://github.com/apache/pekko-http/pull/1394)). A connection that exceeds the limit is closed with `GOAWAY(ENHANCE_YOUR_CALM)` ([PR1413](https://github.com/apache/pekko-http/pull/1413))
* `getFromResource` rejects resource names that contain a `..` segment, a backslash or a NUL character by default; set `pekko.http.routing.reject-unsafe-resource-names = off` to restore the 1.x behavior ([PR1406](https://github.com/apache/pekko-http/pull/1406))
* Jackson 3 is supported in the new `pekko-http-jackson3` module ([PR837](https://github.com/apache/pekko-http/pull/837))
* Java DSL methods that returned Scala Durations now return Java Durations ([PR788](https://github.com/apache/pekko-http/pull/788))

### Additions
* `zstd` content coding (`Coders.Zstd`), with a decoder window limited to 8 MB as RFC 9659 requires. It is not part of `Coders.DefaultCoders` and needs the optional `com.github.luben:zstd-jni` dependency (1.5.7-25 or later) ([PR1391](https://github.com/apache/pekko-http/pull/1391))
* `Coders.decodeMessage(message, decoders)` and Java DSL `Coder.decodeResponse` / `Coder.decodeRequest` decode a message with the decoder matching its `Content-Encoding` ([PR1391](https://github.com/apache/pekko-http/pull/1391))
* Server-side WebSocket compression ([PR1114](https://github.com/apache/pekko-http/pull/1114))
* WebSocket `receive-idle-timeout` and `send-idle-timeout` settings ([PR1369](https://github.com/apache/pekko-http/pull/1369))
* `max-connection-age` settings for HTTP/2 server connections ([PR1316](https://github.com/apache/pekko-http/pull/1316))
* Client-side maximum connection age for HTTP/2 managed persistent connections ([PR1320](https://github.com/apache/pekko-http/pull/1320))
* `HttpMessage.header(name)` for case-insensitive header lookup by name ([PR1366](https://github.com/apache/pekko-http/pull/1366))

### Java DSL improvements
* Use `java.time.Duration` in Java DSL `ServerSettings` timeouts ([PR1373](https://github.com/apache/pekko-http/pull/1373))
* Add `onComplete` overloads with a `CompletionStage.handle` style callback ([PR1375](https://github.com/apache/pekko-http/pull/1375))
* Add connection pool flows that emit `HttpResponseResult` instead of `scala.util.Try` ([PR1376](https://github.com/apache/pekko-http/pull/1376))
* `ConnectionPoolSettings.withHostOverrides` takes `japi.Pair` instead of `scala.Tuple2` ([PR1377](https://github.com/apache/pekko-http/pull/1377))
* Add `java.lang.Iterable` overloads to `Trailer.addHeaders` and `withHeaders` ([PR1374](https://github.com/apache/pekko-http/pull/1374))
* Accept wildcard generic types in Java API parameters ([PR1379](https://github.com/apache/pekko-http/pull/1379), [PR1380](https://github.com/apache/pekko-http/pull/1380), [PR1381](https://github.com/apache/pekko-http/pull/1381), [PR1382](https://github.com/apache/pekko-http/pull/1382), [PR1384](https://github.com/apache/pekko-http/pull/1384))
* Remove `@ApiMayChange` from client transport, request/response association and some directive APIs ([PR1364](https://github.com/apache/pekko-http/pull/1364))
* `HttpMessage.attribute` and `ResponseEntity.fromJava` no longer require a private `JavaMapping` implicit ([PR1340](https://github.com/apache/pekko-http/pull/1340))

### Bug Fixes
* Reject control bytes in the request line, and malformed HTTP/2 `:scheme` pseudo-headers and field names ([PR1341](https://github.com/apache/pekko-http/pull/1341))
* HTTP/2: send `:scheme` and `:authority` for a request with a relative URI ([PR1342](https://github.com/apache/pekko-http/pull/1342))
* HTTP/2: reject uppercase field names and field values with surrounding whitespace ([PR1343](https://github.com/apache/pekko-http/pull/1343))
* Drop chunk extensions containing NUL, not only CR or LF ([PR1344](https://github.com/apache/pekko-http/pull/1344))
* Escape control characters in logged parse-error details ([PR1294](https://github.com/apache/pekko-http/pull/1294))
* Close a pool connection after an early response, and abort the upload only if the request was rejected ([PR1350](https://github.com/apache/pekko-http/pull/1350))
* Quote `Link` header parameter values containing a colon ([PR1365](https://github.com/apache/pekko-http/pull/1365))
* HTTP/2: emit a failed response for the triggering request when a persistent connection gives up ([PR1368](https://github.com/apache/pekko-http/pull/1368))
* Accept whitespace before the separator, and empty elements, in HTTP header lists ([PR1395](https://github.com/apache/pekko-http/pull/1395), [PR1407](https://github.com/apache/pekko-http/pull/1407))
* Preserve pending responses during server shutdown ([PR1398](https://github.com/apache/pekko-http/pull/1398), [PR1400](https://github.com/apache/pekko-http/pull/1400))

This release also includes the bug fixes from the Pekko HTTP 1.4.x releases. See the
@ref:[1.4 release notes](releases-1.4.md).

### Performance
* Huffman decode HPACK string literals into reusable scratch arrays ([PR1302](https://github.com/apache/pekko-http/pull/1302))
* Copy ASCII bytes with the bulk `String.getBytes` ([PR1299](https://github.com/apache/pekko-http/pull/1299))

### Dependency Changes

Most of the dependency changes are small patch level upgrades. Some exceptions include:

* Pekko 2.0.0
* Jackson 2.23.0
* Jackson 3.3.0 (new `pekko-http-jackson3` module)
* scala-xml 2.5.0
