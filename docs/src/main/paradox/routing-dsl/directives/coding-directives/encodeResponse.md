<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# encodeResponse

@@@ div { .group-scala }

## Signature

@@signature [CodingDirectives.scala](/http/src/main/scala/org/apache/pekko/http/scaladsl/server/directives/CodingDirectives.scala) { #encodeResponse }

@@@

## Description

Uses the request's [`Accept-Encoding` header](https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.3) to choose
from `identity` (no coding), `gzip`, and `deflate`.

If the header is absent or empty, the directive does not apply a content coding. It also does not apply one if no
supported coding is acceptable, unless the request excludes `identity`. If no available option is acceptable, it
rejects the request with an `UnacceptedResponseEncodingRejection(supportedEncodings)`.

When a response can be encoded, the directive adds `Accept-Encoding` to
[`Vary`](https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.5), including for an unencoded response
or when the request did not include the selecting header. Existing `Vary` field lines are preserved; if
`Accept-Encoding` or `*` is already listed, no new line is added. An already encoded response is unchanged.
A standalone `304 Not Modified` does not describe the corresponding `200 OK` here, so the directive preserves
any existing `Vary` without adding to it. The application that constructs the `304` must include the `Vary` it
would send on the corresponding `200` ([RFC 9110 §15.4.5](https://www.rfc-editor.org/rfc/rfc9110.html#section-15.4.5)).

## Example

Scala
:  @@snip [CodingDirectivesExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/CodingDirectivesExamplesSpec.scala) { #encodeResponse }

Java
:  @@snip [CodingDirectivesExamplesTest.java](/docs/src/test/java/docs/http/javadsl/server/directives/CodingDirectivesExamplesTest.java) { #encodeResponse }
