<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# query

Matches requests with HTTP method `QUERY` (RFC 10008).

@@@ div { .group-scala }

## Signature

@@signature [MethodDirectives.scala](/http/src/main/scala/org/apache/pekko/http/scaladsl/server/directives/MethodDirectives.scala) { #query }

@@@

## Description

This directive filters the incoming request by its HTTP method. Only requests with
method `QUERY` are passed on to the inner route. All others are rejected with a
@apidoc[MethodRejection], which is translated into a `405 Method Not Allowed` response
by the default @ref[RejectionHandler](../../rejections.md#the-rejectionhandler).

The `QUERY` method is defined in [RFC 10008](https://www.rfc-editor.org/rfc/rfc10008).
It is a safe and idempotent method that requests the target resource to process the
enclosed content and respond with the result. Unlike `GET`, the `QUERY` method expects
a request body containing the query payload. An HTTP/1 or HTTP/2 Pekko HTTP server returns `400 Bad Request`
before routing if the request has no usable `Content-Type`. Client request construction is unchanged;
set the content type on the request entity. If the target's query format defines an empty representation,
use @scala[`HttpEntity.empty(contentType)`]@java[`HttpEntities.create(contentType, ByteString.emptyByteString())`]
to supply a type without sending content.

The route decodes the payload according to its declared media type. It can return `415 Unsupported Media Type`
for a type the resource does not support and use `Accept-Query` to advertise its supported formats.
See [RFC 10008 §§2–2.1](https://www.rfc-editor.org/rfc/rfc10008.html#section-2).

Direct route tests (`~>` in Scala and `TestRoute.run` in Java) start with a constructed request and
do not run the server parser. For a local client/server exchange, use `~!>` in Scala
(see @ref[Integration Testing Routes](../../testkit.md#integration-testing-routes)) or `TestRoute.runClientServer`
in Java.

## Conditional QUERY requests

Use @ref[conditional](../cache-condition-directives/conditional.md) with the validators of the result selected
for the query payload and negotiated representation. The directive does not select the result or compute its
`ETag` or last modification date.

Like `GET` and `HEAD`, a matching `If-None-Match` (or `If-Modified-Since` when `If-None-Match` is absent
and a last modification date is supplied) produces a `304 Not Modified` response for `QUERY`, as
described in [RFC 10008 §2.6](https://www.rfc-editor.org/rfc/rfc10008.html#section-2.6) and
[Appendix A.5](https://www.rfc-editor.org/rfc/rfc10008.html#appendix-A.5).

## Range requests

@ref[withRangeSupport](../range-directives/withRangeSupport.md) applies only to `GET`. Use
@ref[withQueryRangeSupport](../range-directives/withQueryRangeSupport.md) to serve byte ranges of a query result.

## Example

Scala
:  @@snip [MethodDirectivesExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/MethodDirectivesExamplesSpec.scala) { #query-method }

Java
:  @@snip [MethodDirectivesExamplesTest.java](/docs/src/test/java/docs/http/javadsl/server/directives/MethodDirectivesExamplesTest.java) { #query }
