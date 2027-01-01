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

# Migration from Apache Pekko HTTP 2.0.x to 2.1.x

Apache Pekko HTTP 2.1.x is binary compatible with 2.0.x and needs no source changes in most applications.
It does change behavior in a number of edge cases. This guide lists the changes that are most likely to need
attention when upgrading. The @ref:[2.1 release notes](../release-notes/releases-2.1.md) have the complete list.

The comparison is with Pekko HTTP 2.0.1. Some of these changes have also been backported to the 2.0.x branch,
so a 2.0.x release later than 2.0.1 may already include them; the
@ref:[2.0 release notes](../release-notes/releases-2.0.md) say which.

## Dependencies

Pekko HTTP 2.1.x requires Pekko 2.1.0 or later. Upgrade Pekko together with Pekko HTTP
([PR2445](https://github.com/apache/pekko-http/pull/2445)).

## API changes

* The built-in `bytes` range unit is now named `bytes` rather than `Bytes` (Java `name()`, Scala `name`), and
  the Java `RangeUnit.create` returns `RangeUnits.BYTES` for any ASCII case variant of `bytes`. Code that
  compares the name with `"Bytes"` has to be changed. The rendered headers are unchanged
  ([PR1765](https://github.com/apache/pekko-http/pull/1765)).
* A `Partitioned` attribute in a parsed `Set-Cookie` header is now found in `HttpCookie.partitioned`
  (`partitioned()` in Java) and no longer in `extension` (`getExtension()` in Java)
  ([PR1562](https://github.com/apache/pekko-http/pull/1562)).
* A valid `Content-Language` header is now parsed into the Scala `Content-Language` or Java `ContentLanguage`
  model when `pekko.http.parsing.modeled-header-parsing` is enabled (the default). Code that matched it as a
  `RawHeader` has to match the new type or look the header up by name. With modeled header parsing disabled
  the header is still a `RawHeader` and nothing has to change
  ([PR1743](https://github.com/apache/pekko-http/pull/1743)).
* A `Link` header with an extension attribute such as `as=style` is now parsed into the `Link` model instead
  of a `RawHeader`. Scala code that matches exhaustively on the `LinkParam` variants also has to handle
  `LinkParams.Extension` ([PR1728](https://github.com/apache/pekko-http/pull/1728)).
* Empty `Accept-Charset` and `Accept-Language` headers are now parsed into their typed models with an empty
  list of ranges, rather than into a `RawHeader` ([PR1736](https://github.com/apache/pekko-http/pull/1736)).
* Creating an `HttpCookie` or `HttpCookiePair` with an empty name, or a `DateTime` from a day that does not
  exist in its month, now throws `IllegalArgumentException` ([PR1677](https://github.com/apache/pekko-http/pull/1677), [PR1640](https://github.com/apache/pekko-http/pull/1640)).
* `Uri.addPathSegment` in Java and `Uri.Path.?/` in Scala always add one literal segment. Code that passes an encoded
  segment, or several segments at once, to a path that ends with a slash has to pass them decoded and one at a time
  ([PR2451](https://github.com/apache/pekko-http/pull/2451)).
* A `DateTime` created from a timestamp before 1970 that is not a full second is one second earlier than before
  ([PR2450](https://github.com/apache/pekko-http/pull/2450)).
* `ServerSentEvent.retry` can now be zero ([PR2456](https://github.com/apache/pekko-http/pull/2456)).
* Some received header values are modeled differently. An `Authorization` or `Proxy-Authorization` value whose scheme
  only starts with `Basic` or `Bearer`, such as `BearerX`, is `GenericHttpCredentials` and no longer Basic or Bearer
  credentials. So is a `Basic` value that decodes to a text without a colon, which was a user with an empty password
  before, and one with parameters such as `Basic realm="x"`, which was a `RawHeader`
  ([#2261](https://github.com/apache/pekko-http/issues/2261)).
  `0` in `If-Modified-Since`, `If-Unmodified-Since`, `Last-Modified` and `Date` gives a `RawHeader` and no longer a
  date. A `Set-Cookie` header with `Secure=true` or an attribute like `Secure-Foo`, and a
  `Strict-Transport-Security` header with a directive like `includeSubDomainsX`, are modeled and no longer a
  `RawHeader` ([PR2505](https://github.com/apache/pekko-http/pull/2505), [PR2483](https://github.com/apache/pekko-http/pull/2483),
  [PR2488](https://github.com/apache/pekko-http/pull/2488), [PR2506](https://github.com/apache/pekko-http/pull/2506)).
* More received header values are modeled and no longer a `RawHeader`: a `Set-Cookie` header with a negative
  `Max-Age`, a `Link` header with a link-value without parameters, an `X-Forwarded-For` header with `unknown` in
  another case such as `Unknown`, a `Host` header with an empty port such as `example.com:`, an `Age` header with
  a list of values, which is modeled with the first one, and an HTTP-date with day, month or `GMT` in another case
  ([PR2487](https://github.com/apache/pekko-http/pull/2487), [PR2548](https://github.com/apache/pekko-http/pull/2548),
  [PR2551](https://github.com/apache/pekko-http/pull/2551), [PR2503](https://github.com/apache/pekko-http/pull/2503),
  [PR2524](https://github.com/apache/pekko-http/pull/2524), [PR2525](https://github.com/apache/pekko-http/pull/2525)).
* A status code can only be created with a value from 100 to 999. `StatusCodes.custom` throws an
  `IllegalArgumentException` for other values ([PR2544](https://github.com/apache/pekko-http/pull/2544)).
* `Uri.parseAbsolute` and `Uri.parseAndResolve` remove the default port of the scheme, as `Uri.apply` does, so
  `authority.port` is `0` for `http://example.com:80/`; use `effectivePort` to get `80`. They also reject a port
  above 65535 with an `IllegalUriException` ([PR2502](https://github.com/apache/pekko-http/pull/2502)).
* `Uri.IPv4Host(address)` throws an `IllegalArgumentException` for an address with an octet above 255, such as
  `192.0.2.256`. Before, the octet was wrapped to a byte, which gave the host `192.0.2.0`. Parsed URIs and `Host`
  headers are not affected ([PR2572](https://github.com/apache/pekko-http/pull/2572)).
* `Uri.withPort`, `Uri.withAuthority` and `Uri.Authority` throw an `IllegalUriException` for a port that is not between
  0 and 65535. This includes the `-1` that `Uri.effectivePort` returns for a scheme without a known default port, so
  check for it before passing that value on ([PR2623](https://github.com/apache/pekko-http/pull/2623)).

## Behavior changes

### Server

* A `QUERY` request without a usable `Content-Type` is answered with `400 Bad Request` before routing
  ([PR2056](https://github.com/apache/pekko-http/pull/2056)).
* The HTTP/2 server answers a request whose method is a valid token but is neither built in nor registered in
  the parser settings with `501 Not Implemented` instead of `400 Bad Request` ([PR1813](https://github.com/apache/pekko-http/pull/1813)).
* `conditional` no longer adds its `ETag` and `Last-Modified` to a successful `PUT` response; set them in the
  route where they describe the stored representation. `If-Unmodified-Since` is compared with `Last-Modified`
  only, so a `PUT` with a date ahead of the server clock is no longer answered with `412` for that reason
  ([PR1921](https://github.com/apache/pekko-http/pull/1921), [PR2184](https://github.com/apache/pekko-http/pull/2184)).
* The default rejection handler answers an unsupported request content coding with
  `415 Unsupported Media Type` instead of `400 Bad Request`. Update clients and tests that expect `400`
  ([PR1798](https://github.com/apache/pekko-http/pull/1798)).
* `decodeRequest` and `decodeRequestWith` reject a non-empty request with more than one content
  coding before a built-in decoder is applied; the default rejection handler answers `415` ([PR2008](https://github.com/apache/pekko-http/pull/2008)).
* Explicitly decoding a request or a response with a built-in coder removes only the matching outermost
  content coding, and leaves the message unchanged when the coder does not match ([PR1713](https://github.com/apache/pekko-http/pull/1713), [PR2221](https://github.com/apache/pekko-http/pull/2221)).
* The server-sent events parser keeps empty `data` fields, so multiline event data keeps its blank lines and an
  event with two or more empty `data` fields is emitted even with `pekko.http.sse.emit-empty-events = off`
  ([PR1997](https://github.com/apache/pekko-http/pull/1997)).
* `.js` and `.mjs` files are served as `text/javascript` instead of `application/javascript`. To keep the old
  media type, use a `ContentTypeResolver` created with `ContentTypeResolver.withExtensions`
  ([PR1522](https://github.com/apache/pekko-http/pull/1522), [PR1528](https://github.com/apache/pekko-http/pull/1528)).
* For an HTTP/1.1 `OPTIONS *` request, the host of the effective request URI is taken from the `Host` header
  and is no longer `*`. Enable `pekko.http.server.raw-request-uri-header` to see the literal target
  ([PR1724](https://github.com/apache/pekko-http/pull/1724)).
* WebSocket routes match subprotocol names exactly, including their case ([PR1469](https://github.com/apache/pekko-http/pull/1469)).
* A request with `Connection: close` closes the connection after the response, even when the application sets
  `Connection: keep-alive` on the response ([PR1601](https://github.com/apache/pekko-http/pull/1601)).
* A `204 No Content` response is rendered without `Content-Length` and `Transfer-Encoding`, and an HTTP/2
  response to `HEAD` no longer gets a synthesized `content-length: 0`
  ([PR1595](https://github.com/apache/pekko-http/pull/1595), [PR1832](https://github.com/apache/pekko-http/pull/1832), [PR1737](https://github.com/apache/pekko-http/pull/1737)).
* Marshalling honors `Accept-Charset` exclusions and can now answer `406 Not Acceptable` where it used to
  pick an excluded charset ([PR1766](https://github.com/apache/pekko-http/pull/1766)).
* With `conditional` and range support, a date-form `If-Range` has to match `Last-Modified` exactly for a
  partial response ([PR1925](https://github.com/apache/pekko-http/pull/1925)).
* A suffix range request for a representation that is known to be empty gets the empty `200 OK` response
  instead of a partial response ([PR2048](https://github.com/apache/pekko-http/pull/2048)).
* `conditional` no longer evaluates request preconditions for `OPTIONS` and `TRACE`, so such a request reaches
  the inner route instead of getting `412 Precondition Failed` ([PR2007](https://github.com/apache/pekko-http/pull/2007)).
* The HTTP/2 server keeps the stream of a request whose entity the application cancelled until the response has
  been sent, then resets it with `RST_STREAM(NO_ERROR)` if the client is still sending. Before, the stream was
  reset with `CANCEL` and the response was dropped. Such streams count against `max-concurrent-streams` until
  they are answered, and graceful shutdown waits for their responses ([PR2365](https://github.com/apache/pekko-http/pull/2365), [PR2358](https://github.com/apache/pekko-http/pull/2358)).
* The HTTP/2 server ends a request whose entity has not been subscribed to within
  `pekko.stream.materializer.subscription-timeout.timeout` (5 seconds by default) after the response was sent. An
  application that answers first and reads the request entity later has to subscribe to it within that time
  ([PR2368](https://github.com/apache/pekko-http/pull/2368)).
* A request with a body is no longer upgraded to HTTP/2 with `Upgrade: h2c`; it is handled as an HTTP/1.1
  request ([PR2376](https://github.com/apache/pekko-http/pull/2376)).
* The HTTP/1 renderers leave out a header whose name or value has a control character other than HTAB, or DEL,
  and a `RawHeader` or custom header whose name is not a token, with a warning. Before, only CR, LF and NUL were
  checked ([PR2391](https://github.com/apache/pekko-http/pull/2391)).
* A carriage return in the `data` of a `ServerSentEvent` now ends a line when the event is sent
  ([PR2384](https://github.com/apache/pekko-http/pull/2384)).
* `max-content-length` (`8m` by default) now applies to HTTP/2 requests that declare a `content-length`. If your
  application takes larger uploads over HTTP/2, raise the limit or use `withSizeLimit` or `withoutSizeLimit`
  ([PR2301](https://github.com/apache/pekko-http/pull/2301)).
* When a client sends a `GOAWAY`, the HTTP/2 server refuses new streams on that connection and closes it after the
  requests in flight ([PR1669](https://github.com/apache/pekko-http/pull/1669)).
* The Java `formFieldList` directive with an unmarshaller extracts all the values of a repeated field, not only the
  first one, and rejects the request if any of them is malformed ([PR2455](https://github.com/apache/pekko-http/pull/2455)).
* XML entities without a charset in their `Content-Type` are decoded according to their byte order mark or XML
  declaration instead of always as UTF-8 ([PR2452](https://github.com/apache/pekko-http/pull/2452)).
* An unmarshaller that decodes an entity without a charset in its `Content-Type` as UTF-8, such as the one for `String`,
  rejects such an entity with `415` if `forContentTypes` limits it to other charsets; add a range for UTF-8 to accept it
  ([PR2636](https://github.com/apache/pekko-http/pull/2636)).
* The handler of an HTTP/2 server binding runs on the dispatcher of the materializer that the binding was made with,
  as an HTTP/1.1 handler does, and no longer on the default dispatcher. This matters if the binding uses a
  materializer with its own dispatcher or if `pekko.stream.materializer.dispatcher` is set
  ([PR2470](https://github.com/apache/pekko-http/pull/2470)).
* Trailer fields named `Content-Length`, `Transfer-Encoding`, `Host`, `Connection`, `Keep-Alive`, `Proxy-Connection`,
  `TE`, `Upgrade`, `Trailer`, `Content-Type`, `Content-Encoding` or `Content-Range` are no longer sent. They are left
  out with a warning ([PR2500](https://github.com/apache/pekko-http/pull/2500)).
* A WebSocket message that is cut short because the peer closes the connection without a close frame now fails, on
  the server and on the client. Before, it was completed as if it had been received in full
  ([PR2461](https://github.com/apache/pekko-http/pull/2461)).
* An HTTP/2 request without `:authority` gets the authority of its URI from the `Host` header. Before, the
  authority was empty ([PR2499](https://github.com/apache/pekko-http/pull/2499)).
* `decodeRequest` and `decodeRequestWith` pass a decoded HTTP/1.0 request on as an HTTP/1.1 request. Before, such a
  request was answered with `500 Internal Server Error` ([PR2465](https://github.com/apache/pekko-http/pull/2465)).
* An HTTP/1.1 message with a `Transfer-Encoding` header that the application set, such as `Transfer-Encoding: gzip`,
  is sent chunked and without `Content-Length`, also when its entity has a known length
  ([PR2480](https://github.com/apache/pekko-http/pull/2480)).
* The server only performs the legacy `h2c` Upgrade if the `Connection` header fields list both `Upgrade` and
  `HTTP2-Settings` and every setting in `HTTP2-Settings` has a valid value. Other requests are handled as regular
  HTTP/1.1 requests ([PR2496](https://github.com/apache/pekko-http/pull/2496), [PR2558](https://github.com/apache/pekko-http/pull/2558)).
* An informational (1xx) response that a handler returns for an HTTP/2 request is answered with
  `500 Internal Server Error` ([PR2556](https://github.com/apache/pekko-http/pull/2556)).
* `conditional` ignores `If-Modified-Since` and `If-Unmodified-Since`, and `withRangeSupport` ignores `Range`, when
  the field is sent as more than one field line. Before, the first field line was used
  ([PR2484](https://github.com/apache/pekko-http/pull/2484), [PR2533](https://github.com/apache/pekko-http/pull/2533)).
* `decodeRequest` and `decodeRequestWith` also count the codings of a raw `Content-Encoding` header when they reject
  a request with more than one content coding ([PR2536](https://github.com/apache/pekko-http/pull/2536)).
* The optional authentication directives answer `401 Unauthorized` when the `Authorization` header names their scheme
  without credentials they can use, or does not start with a scheme name. Before, such a request was passed on as
  anonymous ([#2258](https://github.com/apache/pekko-http/issues/2258)).
* Periodic WebSocket keep-alive data of more than 125 bytes fails the WebSocket stream when the keep-alive frame is
  due. Before, the over-long frame was sent ([PR2546](https://github.com/apache/pekko-http/pull/2546)).
* `.optional` and `.withAnonymousUser` of an `AuthenticationDirective` that combines alternatives (`a | b`) reject a
  request that no alternative accepts if any of them rejects its credentials. Before, only the first rejection counted,
  and such a request could be passed on as anonymous. The default `401` text of combined authentication directives
  says in this case that the authentication is invalid, whatever their order
  ([PR2617](https://github.com/apache/pekko-http/pull/2617)).
* The Java `headerValueByType` directive passes only the value of the received header to the
  `ModeledCustomHeaderCompanion` of a custom header class, as the Scala directive does. Before, the companion got the
  whole line, such as `X-Token: abc`, so a `parse` method that worked around that has to be changed. The
  `MissingHeaderRejection` names the header and no longer its class
  ([PR2596](https://github.com/apache/pekko-http/pull/2596)).

### Java route testkit

* `TestRouteResult` applies rejection transformations, as the Scala testkit does: cancelled rejections no longer
  appear and identical rejections are reported only once. Java tests that assert the same rejection more than once
  with `assertRejections` have to expect it once ([PR2439](https://github.com/apache/pekko-http/pull/2439)).

### Stricter input validation

Peers that send the following now get an error where 2.0.1 accepted the message:

* HTTP/1 messages with a bare LF instead of CRLF at the end of a line of the start-line or the header section.
  Set `pekko.http.parsing.strict-line-parsing = off` if you have to accept them ([PR2371](https://github.com/apache/pekko-http/pull/2371)).
* HTTP/1.1 chunked messages with a bare LF instead of CRLF in the chunk framing or in the trailer section
  ([PR1531](https://github.com/apache/pekko-http/pull/1531), [PR2298](https://github.com/apache/pekko-http/pull/2298)).
* HTTP/1.1 chunked messages with a chunk extension that does not follow the `chunk-ext` grammar, or with a
  chunk size padded beyond 16 + `max-chunk-ext-length` characters ([PR2299](https://github.com/apache/pekko-http/pull/2299), [PR2292](https://github.com/apache/pekko-http/pull/2292)).
* Header values that contain DEL (`0x7F`), and `Content-Length` values longer than `max-header-value-length`
  ([PR2302](https://github.com/apache/pekko-http/pull/2302), [PR2291](https://github.com/apache/pekko-http/pull/2291)).
* Messages that only stayed under `max-header-count` because repeated identical `Content-Length` or
  `Content-Type` headers were not counted ([PR2293](https://github.com/apache/pekko-http/pull/2293)).
* HTTP/1.0 messages with a `Transfer-Encoding` header ([PR1532](https://github.com/apache/pekko-http/pull/1532)).
* HTTP/2 requests and responses whose `content-length` does not match the DATA received. On the client, the
  response entity fails ([PR1534](https://github.com/apache/pekko-http/pull/1534),
  [PR2411](https://github.com/apache/pekko-http/pull/2411)).
* HTTP/2 connections that do not start with a non-ACK `SETTINGS` frame, HPACK table size updates after a
  header field, invalid HPACK Huffman padding, and `WINDOW_UPDATE` frames longer than 4 octets
  ([PR1457](https://github.com/apache/pekko-http/pull/1457), [PR1425](https://github.com/apache/pekko-http/pull/1425), [PR1424](https://github.com/apache/pekko-http/pull/1424), [PR2300](https://github.com/apache/pekko-http/pull/2300)). The same goes for
  `HEADERS` and `PUSH_PROMISE` frames whose padding exceeds their payload ([PR2343](https://github.com/apache/pekko-http/pull/2343)).
* HTTP/2 requests whose `host` header names another host or port than `:authority`, which get a `400`, and
  `:path` values longer than `pekko.http.server.parsing.max-uri-length`, which get a `414`
  ([PR1535](https://github.com/apache/pekko-http/pull/1535), [PR2304](https://github.com/apache/pekko-http/pull/2304)).
* `deflate` encoded requests and responses whose zlib-wrapped data ends before the member is finished. The
  decoded stream fails with a `ZipException`, possibly after it has delivered decoded chunks ([PR1916](https://github.com/apache/pekko-http/pull/1916)).
* HTTP/1 requests with a `Host` header that cannot be parsed, also next to a valid one, and requests with an empty
  request target. Both get a `400` ([PR2453](https://github.com/apache/pekko-http/pull/2453),
  [PR2478](https://github.com/apache/pekko-http/pull/2478)).
* HTTP/2 messages with a `Keep-Alive`, `Proxy-Connection` or `Upgrade` header. The server answers with a `400`, and
  the client fails the connection ([PR2474](https://github.com/apache/pekko-http/pull/2474)).
* HTTP/2 responses with a `TE` header, also with the value `trailers`. The client fails the connection
  ([PR2579](https://github.com/apache/pekko-http/pull/2579)).
* HTTP/2 `HEADERS` frames that open a stream which the peer cannot open, `DATA` and `PRIORITY` frames on stream 0,
  and frames of an unknown type in the middle of a field block. These are connection errors
  ([PR2472](https://github.com/apache/pekko-http/pull/2472), [PR2473](https://github.com/apache/pekko-http/pull/2473),
  [PR2497](https://github.com/apache/pekko-http/pull/2497)).
* HTTP/1 header lines with an empty field name, such as `: value`, and HTTP/1 requests with the request target `*`
  and a method other than `OPTIONS`. Requests get a `400`. For the empty name, set
  `pekko.http.parsing.illegal-response-header-name-processing-mode` to `warn` or `ignore` to accept the line
  ([PR2477](https://github.com/apache/pekko-http/pull/2477), [PR2479](https://github.com/apache/pekko-http/pull/2479)).
* HTTP/1 requests whose request target is only an authority, such as `GET 127.0.0.1:80`, and whose method is not
  `CONNECT`. They get a `400` ([PR2657](https://github.com/apache/pekko-http/pull/2657)).
* Requests with a port above 65535 in an absolute-form request target or in an HTTP/2 `:authority`, which get a
  `400` ([PR2502](https://github.com/apache/pekko-http/pull/2502)).

### Client

* The target host name passed for an HTTP(S) proxy `CONNECT`, for instance to `ClientTransport.connectTo`,
  must be non-empty and contain only visible ASCII characters. Give an internationalized domain name in its
  ASCII (Punycode) form ([PR1539](https://github.com/apache/pekko-http/pull/1539)).
* When the connection closes or fails before the WebSocket opening handshake completes, the upgrade result
  fails with a `WebSocketUpgradeConnectionException`, a `RuntimeException` subtype that has any transport
  failure as its cause. Code that recognized this failure by the message of a plain `RuntimeException` can
  match the type instead ([PR1964](https://github.com/apache/pekko-http/pull/1964)).
* The HTTP/2 client no longer adds `content-length: 0` to an empty `GET`, `HEAD` or `DELETE` request, as is
  already the case for HTTP/1.1 ([PR1888](https://github.com/apache/pekko-http/pull/1888)).
* The HTTP/1 client reads the content of a non-2xx response to `CONNECT` as that response's entity. Before,
  the response was taken to end after its headers ([PR2389](https://github.com/apache/pekko-http/pull/2389)).
* The HTTP/2 client opens at most 100 concurrent streams on a new connection until the server's first
  `SETTINGS` frame arrives ([PR2414](https://github.com/apache/pekko-http/pull/2414)).
* After an HTTP/2 connection error the connection is closed, on the server and on the client, and client requests
  in flight fail with the protocol exception. Before, most connection errors only sent a `GOAWAY`
  ([PR2097](https://github.com/apache/pekko-http/pull/2097)).
* The HTTP/2 client completes a request whose stream is reset before the response headers with a generated `503`
  (`REFUSED_STREAM`) or `502` response. Before, the reset was treated as a connection error or the request never completed
  ([PR2440](https://github.com/apache/pekko-http/pull/2440)).
* A client `max-content-length`, if one is configured, now also applies to HTTP/2 responses that declare a
  `content-length` ([PR2301](https://github.com/apache/pekko-http/pull/2301)).
* The HTTP/2 client stops sending requests on a connection after a `GOAWAY` from the server, or when the
  stream identifiers of the connection run out. A managed client goes on with a new connection; a direct connection
  ends after the responses to the requests it has sent. Before, the `GOAWAY` was ignored
  ([PR1445](https://github.com/apache/pekko-http/pull/1445), [PR1667](https://github.com/apache/pekko-http/pull/1667),
  [PR2566](https://github.com/apache/pekko-http/pull/2566)).
* The HTTP/2 client fails the entity of a response whose trailer section has a pseudo-header field, a `Keep-Alive`,
  `Proxy-Connection`, `Upgrade` or `TE` field or a field with an invalid name or value, and resets the stream
  ([PR2495](https://github.com/apache/pekko-http/pull/2495)).
* The WebSocket client rejects an upgrade response that selects more than one subprotocol with an
  `InvalidUpgradeResponse`. Before, the first one was taken ([PR2490](https://github.com/apache/pekko-http/pull/2490)).

## Configuration changes

### Changed default values

| Setting | 2.0.x | 2.1.x |
|---------|-------|-------|
| `pekko.http.parsing.max-response-reason-length` | `64` | `512` |

`pekko.http.server.http2.max-concurrent-streams` now has to be greater than zero ([PR1582](https://github.com/apache/pekko-http/pull/1582)).

### New configuration

All of the new settings except `pekko.http.parsing.strict-line-parsing` default to the 2.0.x behavior.

| Setting | Default | Purpose |
|---------|---------|---------|
| `pekko.http.parsing.strict-line-parsing` | `on` | Reject bare LF line ends in the HTTP/1 start-line and header section; `off` restores the 2.0.x behavior |
| `pekko.http.server.http2.accept-asterisk-options` | `off` | Accept server-wide `OPTIONS *` requests |
| `pekko.http.client.http2.send-asterisk-options` | `off` | Send `OPTIONS *` for an `OPTIONS` URI without path or query |
| `pekko.http.server.http2.hpack-no-index-headers`, `pekko.http.client.http2.hpack-no-index-headers` | `[]` | Header names that are not added to the HPACK dynamic table |
| `pekko.http.client.http2.expose-zero-length-response-trailers` | `off` | Expose trailers of responses with `Content-Length: 0` |
| `pekko.http.server.websocket.close-timeout`, `pekko.http.client.websocket.close-timeout` | `3s` | Wait for a graceful WebSocket close |
| `pekko.http.client.websocket.opening-timeout` | `infinite` | Wait for the opening handshake response |
| `pekko.http.client.websocket.compression.enabled` | `false` | Offer `permessage-deflate` |
| `pekko.http.client.websocket.compression.max-allocation` | `256k` | Maximum size of a decompressed incoming message |
| `pekko.http.client.websocket.compression.permessage-deflate.compression-level` | `6` | DEFLATE level for outgoing messages |
