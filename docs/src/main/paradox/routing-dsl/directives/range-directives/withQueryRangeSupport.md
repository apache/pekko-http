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

@@@ div { .group-scala }

## Signature

@@signature [RangeDirectives.scala](/http/src/main/scala/org/apache/pekko/http/scaladsl/server/directives/RangeDirectives.scala) { #withQueryRangeSupport }

@@@

## Description

Does for `QUERY` requests what @ref[withRangeSupport](withRangeSupport.md) does for `GET` requests: it adds an
`Accept-Ranges: bytes` header to the response of its inner route and transforms a `200 OK` response into a
`206 Partial Content` response if the client requested only a part of the result with a `Range` header. The ranges
apply to the result of the query, not to the content of the request. The directive is transparent to other methods.

RFC 10008 expects that byte ranges are of little value for most query results. If the query format can limit or page
through the results, prefer that. See [RFC 10008, Section 2.8](https://www.rfc-editor.org/rfc/rfc10008.html#section-2.8).

The `range-coalescing-threshold` and `range-count-limit` settings from the `pekko.http.routing` configuration apply.
A request with more ranges than `range-count-limit` is rejected with a @apidoc[TooManyRangesRejection] before the inner
route runs. A request with only unsatisfiable ranges is rejected with an @apidoc[UnsatisfiableRangeRejection]. A result
of unknown length, for example a chunked response, is sent completely and without an `Accept-Ranges` header.

A `Range` field that is sent as more than one field line is ignored, as by `withRangeSupport`.

### If-Range

A client that already has a part of the result sends `If-Range` to get the missing part only if the result has not
changed. Put @ref[conditional](../cache-condition-directives/conditional.md) with the `ETag` of the selected result
outside `withQueryRangeSupport`. The client gets the requested ranges if both tags are strong and equal. In all other
cases it gets the complete result, also

 * if there is no `conditional` with an `ETag` outside this directive. An `ETag` header that the inner route adds to
   the response is not compared.
 * if `If-Range` has a date. A date can only be used if it is a strong validator
   ([RFC 9110, Section 13.1.5](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.5)), and `conditional` cannot
   know that of the given `lastModified`.

## Example

Scala
:  @@snip [RangeDirectivesExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/RangeDirectivesExamplesSpec.scala) { #withQueryRangeSupport }

Java
:  @@snip [RangeDirectivesExamplesTest.java](/docs/src/test/java/docs/http/javadsl/server/directives/RangeDirectivesExamplesTest.java) { #withQueryRangeSupport }
