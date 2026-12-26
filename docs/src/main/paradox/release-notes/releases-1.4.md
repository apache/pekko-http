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

# 0. Release Notes (1.4.x)

## 1.4.2

Release notes for Apache Pekko HTTP 1.4.2. See [GitHub Milestone for 1.4.2](https://github.com/apache/pekko-http/milestone/18?closed=1) for a fuller list of changes.

This is a bug fix release that includes fixes for two security issues. Users are recommended to upgrade. It also includes further hardening changes to the HTTP parsing, HTTP/2 and directive code.

### Security Fixes
* Reject whitespace between chunk-size digits ([PR1257](https://github.com/apache/pekko-http/pull/1257), [PR1290](https://github.com/apache/pekko-http/pull/1290)) ([CVE-2026-152014](https://nvd.nist.gov/vuln/detail/CVE-2026-152014))
* Reject a message whose `Transfer-Encoding` value cannot be parsed ([PR1267](https://github.com/apache/pekko-http/pull/1267), [PR1291](https://github.com/apache/pekko-http/pull/1291)) ([CVE-2026-152008](https://nvd.nist.gov/vuln/detail/CVE-2026-152008))

### Bug Fixes
* Escape HTML in `FileAndResourceDirectives` directory listings ([PR1191](https://github.com/apache/pekko-http/pull/1191))
* HTTP/2: release connection-level buffered data accounting when data is discarded ([PR1259](https://github.com/apache/pekko-http/pull/1259), [PR1281](https://github.com/apache/pekko-http/pull/1281))
* CORS: require every `Origin` to be allowed on a request ([PR1262](https://github.com/apache/pekko-http/pull/1262))
* Start each multipart part with its own header state ([PR1279](https://github.com/apache/pekko-http/pull/1279))
* HTTP/2: reject a header field carrying CR, LF or NUL ([PR1297](https://github.com/apache/pekko-http/pull/1297))

### Dependency Changes

There are no dependency changes in this release.

## 1.4.1

Release notes for Apache Pekko HTTP 1.4.1. See [GitHub Milestone for 1.4.1](https://github.com/apache/pekko-http/milestone/16?closed=1) for a fuller list of changes.

This is a bug fix release. It includes a number of hardening changes to the HTTP parsing and rendering code.

### Bug Fixes
* SSE: allow Unicode line terminators ([PR1186](https://github.com/apache/pekko-http/pull/1186))
* Use `Locale.ROOT` for `toLowerCase`/`toUpperCase` and in the `RouteTest` header lookup ([PR1224](https://github.com/apache/pekko-http/pull/1224))
* Parse `Content-Length` as digits with surrounding whitespace only ([PR1243](https://github.com/apache/pekko-http/pull/1243))
* Render `Content-Length` for HEAD responses with a declared length ([PR1244](https://github.com/apache/pekko-http/pull/1244))
* HTTP/2: bound incoming header blocks with `max-header-list-size` ([PR1247](https://github.com/apache/pekko-http/pull/1247))
* Count repeated `Connection` headers towards `max-header-count` ([PR1268](https://github.com/apache/pekko-http/pull/1268))
* Compare path elements when checking that a served file is below the base directory ([PR1269](https://github.com/apache/pekko-http/pull/1269))
* Prevent CRLF injection through chunk trailers and extensions ([PR1270](https://github.com/apache/pekko-http/pull/1270))
* HTTP/2: drop header fields containing CR, LF or NUL ([PR1271](https://github.com/apache/pekko-http/pull/1271))
* Drop rendered headers containing NUL as well as CR and LF ([PR1272](https://github.com/apache/pekko-http/pull/1272))

### Dependency Changes

There are no dependency changes in this release.

## 1.4.0

Release notes for Apache Pekko HTTP 1.4.0. See [GitHub Milestone for 1.4.0](https://github.com/apache/pekko-http/milestone/13?closed=1) for a fuller list of changes.

It is strongly recommended that you avoid using Pekko 1.0.x jars with this release, you should use Pekko 1.1.x jars (or later 1.x releases) where possible. We don't expect there to be problems running with Pekko 1.0.x jars but Pekko HTTP 1.4 jars are built with Pekko 1.1 jars.

### Changes
* Don't rely on Pekko Core ccompat ([PR890](https://github.com/apache/pekko-http/pull/890))
* Correct Content-Length rendering based on method+status ([PR968](https://github.com/apache/pekko-http/pull/968))
* Ensure end() is called on Inflaters and Deflaters to allow earlier tidy up of resources ([#1133](https://github.com/apache/pekko-http/issues/1133))

### Dependency Changes

Most of the dependency changes are small patch level upgrades. Some exceptions include:

* Jackson 2.21.5
