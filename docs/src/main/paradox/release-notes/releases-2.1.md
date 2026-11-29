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

### Removed APIs

These removals are source and binary incompatible with Pekko HTTP 2.0. Recompile applications and
libraries that used the removed members against the replacement APIs before upgrading.

* For HTTP 413 and 422, use Scala `ContentTooLarge` and `UnprocessableContent` or Java
  `CONTENT_TOO_LARGE` and `UNPROCESSABLE_CONTENT`. The wire status codes are unchanged.
* Replace the four-argument Scala `HttpMethod.custom` and Java `HttpMethods.custom` factories with
  the five-argument overload. Choose `contentLengthAllowed` for the method explicitly; a fixed Boolean
  is not equivalent to the old status-dependent rule.
* In the Java routing DSL, use the `java.time.Duration` overloads of `withRequestTimeout`,
  `extractStrictEntity` and `toStrictEntity` for finite durations. To disable the timeout, use
  `withoutRequestTimeout`. This does not also install a timeout response handler.
* The legacy Scala coding implementation types (`Gzip`, `Deflate`, `NoCoding`, `StreamDecoder`
  and `Compressor`) are now package-internal. Use `Coders.Gzip`, `Coders.Deflate` and
  `Coders.NoCoding` for built-in codecs, or `Coders.fromFlows` for a custom codec. The Java
  `Coder` enum and its built-in variants are unchanged.

### Behavior Changes

* The `Link` header parser now accepts unquoted `anchor` values that are valid HTTP tokens and URI references,
  such as `anchor=chapter`, as specified by [RFC 8288 §3](https://www.rfc-editor.org/rfc/rfc8288.html#section-3).
  Quoted anchors are still accepted and the renderer still emits quoted anchors.

* The `Accept`, `Accept-Charset`, `Accept-Encoding`, and `Accept-Language` headers now recognize an uppercase
  `Q` parameter as a quality weight, just like lowercase `q`, as specified by [RFC 9110 §12.4.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-12.4.2).

* Server `Accept` negotiation now compares media parameter names case-insensitively, per
  [RFC 9110 §5.6.6](https://www.rfc-editor.org/rfc/rfc9110.html#section-5.6.6). Parameter values are compared as
  before, and the public `MediaRange.matches` method and inbound content-type matching are unchanged.

* For HTTP/1.1 `OPTIONS *`, the server now builds the effective URI from the request's Host field with an empty
  path and query, as specified by [RFC 9112 §3.3](https://www.rfc-editor.org/rfc/rfc9112.html#section-3.3).
  The effective URI host is no longer `*`. Applications that need to distinguish the literal asterisk target
  can enable `pekko.http.server.raw-request-uri-header` and inspect the unchanged `Raw-Request-URI` value.

* A bare `Partitioned` attribute in a parsed `Set-Cookie` header is now stored in the typed
  `HttpCookie.partitioned` field instead of the generic `extension` field. If your code detects
  partitioned cookies by inspecting `extension` (`getExtension()` in Java), use `partitioned`
  (`partitioned()` in Java) instead ([PR1562](https://github.com/apache/pekko-http/pull/1562)).

* Multipart unmarshallers now recognize the `boundary` parameter name in any ASCII letter case.
  The boundary value remains case-sensitive.

* Empty `Accept-Charset` and `Accept-Language` fields now parse as typed headers with empty range lists,
  rather than as raw headers. Scala and Java constructors also accept empty lists. Response selection is
  unchanged: an empty field continues to use the same negotiation defaults as an absent field.

* Explicitly decoding a response with a built-in coder now removes only its matching outermost content coding.
  Selecting a coder that does not match leaves the response unchanged ([#1507](https://github.com/apache/pekko-http/issues/1507)).

* On server WebSocket upgrades, Pekko HTTP renders the generated `Sec-WebSocket-Accept` response
  header exactly once, even if response processing changes the header list. Application changes
  to `Sec-WebSocket-Protocol`, `Sec-WebSocket-Extensions`, and other headers are not affected
  by this change ([PR1608](https://github.com/apache/pekko-http/pull/1608)).

* An HTTP/1.x request with explicit `Connection: close` now closes the connection after the final response,
  even if the application sets `Connection: keep-alive` on that response. If an HTTP/1.0 request lists both
  `close` and `keep-alive`, `close` takes precedence. An implicit HTTP/1.0 close without the `close` option can
  still be overridden as before ([PR1601](https://github.com/apache/pekko-http/pull/1601)).

* The default HTTP/1 response reason-phrase limit (`pekko.http.parsing.max-response-reason-length`) increased
  from 64 to 512 bytes. Explicit overrides still take precedence
  ([PR1647](https://github.com/apache/pekko-http/pull/1647)).
