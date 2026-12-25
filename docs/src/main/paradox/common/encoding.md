<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Encoding / Decoding

The [`Content-Encoding` header](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.4) identifies the content
codings applied to a representation. Most commonly, these are compression algorithms.

Currently, Apache Pekko HTTP supports the compression and decompression of HTTP requests and responses with the `gzip`,
`deflate` or `zstd` encodings.

`zstd` support needs the optional `com.github.luben:zstd-jni` dependency (1.5.7-25 or later) on the classpath, so it is
not one of the default encodings and has to be requested explicitly, for example with
@ref[encodeResponseWith](../routing-dsl/directives/coding-directives/encodeResponseWith.md) and
@ref[decodeRequestWith](../routing-dsl/directives/coding-directives/decodeRequestWith.md). Compression dictionaries are not
supported. As required by [RFC 9659](https://www.rfc-editor.org/rfc/rfc9659), `zstd` does not compress with a window larger
than 8 MB, and by default does not decode messages that need a larger window.
The core logic for this lives in the @scala[@scaladoc[org.apache.pekko.http.scaladsl.coding](org.apache.pekko.http.scaladsl.coding.index) package.]@java[@javadoc[org.apache.pekko.http.javadsl.coding.Coder](org.apache.pekko.http.javadsl.coding.Coder) enum class.]

## Server side

The support is not enabled automatically, but must be explicitly requested.
For enabling message encoding/decoding with @ref[Routing DSL](../routing-dsl/index.md) see the @ref[CodingDirectives](../routing-dsl/directives/coding-directives/index.md).

Usually, it suffices to surround routes that should support response encoding by the @ref[encodeResponse](../routing-dsl/directives/coding-directives/encodeResponse.md) directive,
and routes that should support request decoding by the @ref[decodeRequest](../routing-dsl/directives/coding-directives/decodeRequest.md) directive. Those directives will automatically
and transparently enable support for encodings and negotiating which encoding to use out of the default encodings supported. The set of predefined @apidoc[MediaTypes$] contains
a hint whether content of a given media type would benefit from compression.

The response encoding directives do not add a [`Vary` header](https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.5) automatically.
If the selected coding for a cacheable response depends on `Accept-Encoding`, include `Accept-Encoding` in
`Vary` on both the compressed and uncompressed responses, including when the request omits
`Accept-Encoding`. Preserve any other field names already listed and leave `Vary: *` unchanged.

## Client side

Responses are not decoded automatically on the client-side.

Built-in and flow-based decoders leave responses unchanged when the status code forbids a body.
For example, a `304 Not Modified` response can carry a `Content-Encoding` header describing the cached
representation, so the decoder preserves that header.

@scala[`Coders.decodeMessage`]@java[`Coder.decodeResponse`] decodes a response with the coder that matches its `Content-Encoding`
header. Coding names are matched case-insensitively. For a single `x-gzip` response coding, a supplied decoder named
`x-gzip` takes precedence over the fallback to a supplied `gzip` decoder. Both `gzip` and `x-gzip` can also be selected
from a single application-supplied raw response field ([RFC 9110 §8.4.1.3](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.4.1.3)).
This compatibility fallback does not change request decoding. A response with an unsupported encoding or with more
than one field or coding is returned unchanged, with its `Content-Encoding` headers kept:

Scala
:   @@snip [HttpClientDecodingExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/HttpClientDecodingExampleSpec.scala) { #single-request-decoding-example }

Java
:   @@snip [HttpClientDecodingExampleTest.java](/docs/src/test/java/docs/http/javadsl/HttpClientDecodingExampleTest.java) { #single-request-decoding-example }

To decode one layer explicitly, call @scala[`Coders.Gzip.decodeMessage(response)`]@java[`Coder.Gzip.decodeMessage(response)`]
or use another built-in coder. The chosen coder must match the last coding listed in `Content-Encoding`,
which is the outermost layer. Decoding removes that coding only. If another coding remains, the body is still
encoded and the remaining `Content-Encoding` values are preserved, whether they arrived in one field or several.
If the chosen coder does not match, the response is returned unchanged.

When a built-in or flow-based decoder decodes a request or response, it removes any explicitly supplied
`Content-Length` header because that length describes the encoded entity. The decoded length may be unknown
until the stream completes. In the same way, an encoder removes an explicitly supplied `Content-Length` header from
a request or response that it encodes.

HTTP/1.0 does not support chunked entities, so decoding an HTTP/1.0 message that has a known length changes how it is
represented: a decoded request becomes an HTTP/1.1 request, and a decoded response becomes close-delimited.
