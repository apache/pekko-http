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

# getFromRangeResource

@@@ div { .group-scala }

## Signature

@@signature [RangeDirectives.scala](/http/src/main/scala/org/apache/pekko/http/scaladsl/server/directives/RangeDirectives.scala) { #getFromRangeResource }

@@@

## Description

Completes `GET` requests with a resource whose bytes can be read by position, for example an object in remote storage or
an entry of an archive. A `Range` request reads only the selected ranges. @ref[withRangeSupport](withRangeSupport.md)
also works with such a resource, but it runs the stream of the response entity from the start and drops the bytes in
front of the range. Use @ref[getFromFile](../file-and-resource-directives/getFromFile.md) for a file.

A @apidoc[RangeResource] has a content type, a length and a function that opens a `RangeResource.Reader`. Every response
body opens one reader when it starts to stream. `read(offset, length)` returns the source of one range. The ranges of a
`multipart/byteranges` response are read one after the other from the same reader. `close()` is called once when the body
was sent, failed or was cancelled. The source that was read last may see its cancellation only after that call.

A source has to supply `length` bytes and is cancelled after the last of them. The response stream fails if the source
completes earlier or if a chunk goes past the last requested byte. All readers of a resource have to supply the bytes
that its length and validators describe, also when the stored content is replaced in the meantime.

The functions are called on the dispatcher for blocking I/O (`pekko.stream.materializer.blocking-io-dispatcher`), so
they may block.

`withEntityTag` and `withLastModified` set the validators for conditional requests, which are evaluated as described for
@ref[conditional](../cache-condition-directives/conditional.md). A request with an `If-Range` header gets a partial
response only if the resource has that validator and it matches.

The range limit, coalescing, the order of the parts and the rejections are those of
@ref[withRangeSupport](withRangeSupport.md), with the same settings. In contrast to other streamed entities,
`pekko.http.routing.preserve-range-request-order` also applies to a `RangeResource`.

## Example

The example reads from a string in memory. A reader for a storage service would send a request for the given range in
`read`.

Scala
:  @@snip [RangeDirectivesExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/RangeDirectivesExamplesSpec.scala) { #getFromRangeResource }

Java
:  @@snip [RangeDirectivesExamplesTest.java](/docs/src/test/java/docs/http/javadsl/server/directives/RangeDirectivesExamplesTest.java) { #getFromRangeResource }
