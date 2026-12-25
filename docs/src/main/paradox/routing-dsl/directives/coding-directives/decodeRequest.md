<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# decodeRequest

@@@ div { .group-scala }

## Signature

@@signature [CodingDirectives.scala](/http/src/main/scala/org/apache/pekko/http/scaladsl/server/directives/CodingDirectives.scala) { #decodeRequest }

@@@

## Description

Decompresses the incoming request if it is `gzip` or `deflate` compressed. It also accepts the legacy name `x-gzip`
as gzip when it is the only coding in a single modeled `Content-Encoding` field. Uncompressed requests are passed
through untouched. A request with an unsupported coding is rejected with an @apidoc[UnsupportedRequestEncodingRejection].
If a zlib-wrapped `deflate` stream ends before its compressed member is complete, decoding fails instead of
reporting successful completion with partial data.
A request body with multiple modeled content codings is rejected rather than partially decoded. See
@ref[decodeRequestWith](decodeRequestWith.md) for the scope of this check.

When an HTTP/1.0 request is decoded, the inner route sees it as an HTTP/1.1 request, because the decoded length is not
known up front and HTTP/1.0 does not support chunked entities. The response is still sent in a form that the HTTP/1.0
client supports.

If the request entity after decoding exceeds `pekko.http.routing.decode-max-size` the stream fails with an
@scala[@scaladoc[EntityStreamSizeException](org.apache.pekko.http.scaladsl.model.EntityStreamSizeException)]@java[@javadoc[EntityStreamSizeException](org.apache.pekko.http.scaladsl.model.EntityStreamSizeException)].


## Example

Scala
:  @@snip [CodingDirectivesExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/CodingDirectivesExamplesSpec.scala) { #decodeRequest }

Java
:  @@snip [CodingDirectivesExamplesTest.java](/docs/src/test/java/docs/http/javadsl/server/directives/CodingDirectivesExamplesTest.java) { #decodeRequest }
