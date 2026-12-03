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

# withQueryRangeSupport

## Signature

@@@ div { .group-scala }

```scala
def withQueryRangeSupport(lastModifiedIsStrong: Boolean = false): Directive0
```

@@@

@@@ div { .group-java }

```java
Route withQueryRangeSupport(Supplier<? extends Route> inner)
Route withQueryRangeSupport(boolean lastModifiedIsStrong, Supplier<? extends Route> inner)
```

@@@

## Description

Opts a resource into byte-range handling for its selected `QUERY` response, not for the query payload.
It leaves other request methods unchanged. For a successful result with a known length, an applicable
byte-range request can produce `206 Partial Content`. The directive uses the `range-count-limit` and
`range-coalescing-threshold` settings under `pekko.http.routing`.

Wrap this directive in @ref[`conditional`](../cache-condition-directives/conditional.md) so preconditions run first.
An explicit result validator on the response takes precedence over the validator supplied by the outer directive.
With `If-Range`, the default requires a matching strong ETag. To allow a date validator, set `lastModifiedIsStrong`
only when the resource can guarantee that `Last-Modified` is strong. The date must match exactly. If `If-Range`
cannot be verified, the full successful response is left intact.

The range-count check runs on a successful response after the inner route has selected the result, and only when
`Range` applies. It can reject with @apidoc[TooManyRangesRejection] even if the result length is unknown. Within
that limit an unknown-length response stays complete. The check does not replace an inner rejection or a
precondition response with a range rejection.

See the @ref[QUERY guide](../method-directives/query.md) and
[RFC 10008 §2.8](https://www.rfc-editor.org/rfc/rfc10008.html#section-2.8).
