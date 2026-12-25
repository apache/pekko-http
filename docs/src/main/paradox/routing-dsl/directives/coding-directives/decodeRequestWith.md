<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# decodeRequestWith

@@@ div { .group-scala }

## Signature

@@signature [CodingDirectives.scala](/http/src/main/scala/org/apache/pekko/http/scaladsl/server/directives/CodingDirectives.scala) { #decodeRequestWith }

@@@

## Description

Decodes the incoming request if it is encoded with one of the given encoders.
If the request encoding doesn't match one of the given encoders the request is rejected with an @apidoc[UnsupportedRequestEncodingRejection].
With no decoders, this directive uses the same defaults (`Gzip`, `Deflate`, `NoCoding`) as @ref[decodeRequest](decodeRequest.md).
Whether selected explicitly or by default, the built-in gzip decoder accepts the legacy name `x-gzip` as the only
coding in a single modeled `Content-Encoding` field.
For a non-empty request using a built-in decoder, multiple content codings are rejected before decoding,
whether they appear in one `Content-Encoding` field or across multiple fields. The default rejection handler returns
`415 Unsupported Media Type`: the decoder arguments are alternatives, not a decoding pipeline. The codings of a
`Content-Encoding` header that reaches the route as a raw header, for example one that an application added to the
request, are counted as well. A raw value that cannot be parsed counts as one coding, a raw value without codings
as none. This does not change direct calls to a decoder or custom decoder behavior.

When an HTTP/1.0 request is decoded, the inner route sees it as an HTTP/1.1 request, because the decoded length is not
known up front and HTTP/1.0 does not support chunked entities. The response is still sent in a form that the HTTP/1.0
client supports.

If the request entity after decoding exceeds `pekko.http.routing.decode-max-size` the stream fails with an
@scala[@scaladoc[EntityStreamSizeException](org.apache.pekko.http.scaladsl.model.EntityStreamSizeException)]@java[@javadoc[EntityStreamSizeException](org.apache.pekko.http.scaladsl.model.EntityStreamSizeException)].


To opt a route into a custom content coding, create a Scala coder with `Coders.fromFlows` and pass it
to `decodeRequestWith`. In Java, create a `FlowCoder` with `FlowCoder.create` and use
`decodeRequestWithFlowCoder`. Neither extends the built-in default coders. The decoder factory is
called for each stream materialization and must honor the requested maximum output chunk size. A custom
coder decodes a single request content coding, not a stack of codings.

## Example

Scala
:  @@snip [CodingDirectivesExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/CodingDirectivesExamplesSpec.scala) { #decodeRequestWith }

Java
:  @@snip [CodingDirectivesExamplesTest.java](/docs/src/test/java/docs/http/javadsl/server/directives/CodingDirectivesExamplesTest.java) { #decodeRequestWith }
