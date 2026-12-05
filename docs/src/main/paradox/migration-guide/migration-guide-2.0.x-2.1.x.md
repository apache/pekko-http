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

## API changes

* The built-in `bytes` range unit is now named `bytes` rather than `Bytes` (Java `name()`, Scala `name`), and
  the Java `RangeUnit.create` returns `RangeUnits.BYTES` for any ASCII case variant of `bytes`. Code that
  compares the name with `"Bytes"` has to be changed. The rendered headers are unchanged
  ([PR1765](https://github.com/apache/pekko-http/pull/1765)).
* A `Partitioned` attribute in a parsed `Set-Cookie` header is now found in `HttpCookie.partitioned`
  (`partitioned()` in Java) and no longer in `extension` (`getExtension()` in Java)
  ([PR1562](https://github.com/apache/pekko-http/pull/1562)).
* A valid `Content-Language` header is now parsed into the Scala `Content-Language` or Java `ContentLanguage`
  model. Code that matched it as a `RawHeader` has to match the new type or look the header up by name
  ([PR1743](https://github.com/apache/pekko-http/pull/1743)).
* Empty `Accept-Charset` and `Accept-Language` headers are now parsed into their typed models with an empty
  list of ranges, rather than into a `RawHeader` ([PR1736](https://github.com/apache/pekko-http/pull/1736)).
* Creating an `HttpCookie` or `HttpCookiePair` with an empty name, or a `DateTime` from a day that does not
  exist in its month, now throws `IllegalArgumentException` ([PR1677](https://github.com/apache/pekko-http/pull/1677), [PR1640](https://github.com/apache/pekko-http/pull/1640)).

## Behavior changes

### Server

* The default rejection handler answers an unsupported request content coding with
  `415 Unsupported Media Type` instead of `400 Bad Request`. Update clients and tests that expect `400`
  ([PR1798](https://github.com/apache/pekko-http/pull/1798)).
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

### Stricter input validation

Peers that send the following now get an error where 2.0.x accepted the message:

* HTTP/1.1 chunked messages with a bare LF instead of CRLF in the chunk framing ([PR1531](https://github.com/apache/pekko-http/pull/1531)).
* HTTP/1.0 messages with a `Transfer-Encoding` header ([PR1532](https://github.com/apache/pekko-http/pull/1532)).
* HTTP/2 requests whose `content-length` does not match the DATA received ([PR1534](https://github.com/apache/pekko-http/pull/1534)).
* HTTP/2 connections that do not start with a non-ACK `SETTINGS` frame, HPACK table size updates after a
  header field, and invalid HPACK Huffman padding ([PR1457](https://github.com/apache/pekko-http/pull/1457), [PR1425](https://github.com/apache/pekko-http/pull/1425), [PR1424](https://github.com/apache/pekko-http/pull/1424)).

### Client

* The target host name passed for an HTTP(S) proxy `CONNECT`, for instance to `ClientTransport.connectTo`,
  must be non-empty and contain only visible ASCII characters. Give an internationalized domain name in its
  ASCII (Punycode) form ([PR1539](https://github.com/apache/pekko-http/pull/1539)).
* Explicitly decoding a response with a built-in coder removes only the matching outermost content coding, and
  leaves the response unchanged when the coder does not match ([PR1713](https://github.com/apache/pekko-http/pull/1713)).
* The HTTP/2 client no longer adds `content-length: 0` to an empty `GET`, `HEAD` or `DELETE` request, as is
  already the case for HTTP/1.1 ([PR1888](https://github.com/apache/pekko-http/pull/1888)).

## Configuration changes

### Changed default values

| Setting | 2.0.x | 2.1.x |
|---------|-------|-------|
| `pekko.http.parsing.max-response-reason-length` | `64` | `512` |

`pekko.http.server.http2.max-concurrent-streams` now has to be greater than zero ([PR1582](https://github.com/apache/pekko-http/pull/1582)).

### New configuration

All of the new settings default to the 2.0.x behavior.

| Setting | Default | Purpose |
|---------|---------|---------|
| `pekko.http.server.http2.accept-asterisk-options` | `off` | Accept server-wide `OPTIONS *` requests |
| `pekko.http.client.http2.send-asterisk-options` | `off` | Send `OPTIONS *` for an `OPTIONS` URI without path or query |
| `pekko.http.server.http2.hpack-no-index-headers`, `pekko.http.client.http2.hpack-no-index-headers` | `[]` | Header names that are not added to the HPACK dynamic table |
| `pekko.http.client.http2.expose-zero-length-response-trailers` | `off` | Expose trailers of responses with `Content-Length: 0` |
| `pekko.http.server.websocket.close-timeout`, `pekko.http.client.websocket.close-timeout` | `3s` | Wait for a graceful WebSocket close |
| `pekko.http.client.websocket.opening-timeout` | `infinite` | Wait for the opening handshake response |
| `pekko.http.client.websocket.compression.enabled` | `false` | Offer `permessage-deflate` |
| `pekko.http.client.websocket.compression.max-allocation` | `256k` | Maximum size of a decompressed incoming message |
| `pekko.http.client.websocket.compression.permessage-deflate.compression-level` | `6` | DEFLATE level for outgoing messages |
