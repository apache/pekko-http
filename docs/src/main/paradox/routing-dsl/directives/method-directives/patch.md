<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# patch

Matches requests with HTTP method `PATCH`.

@@@ div { .group-scala }

## Signature

@@signature [MethodDirectives.scala](/http/src/main/scala/org/apache/pekko/http/scaladsl/server/directives/MethodDirectives.scala) { #patch }

@@@

## Description

This directive filters the incoming request by its HTTP method. Only requests with
method `PATCH` are passed on to the inner route. All others are rejected with a
@apidoc[MethodRejection], which is translated into a `405 Method Not Allowed` response
by the default @ref[RejectionHandler](../../rejections.md#the-rejectionhandler).

When a `PATCH` request is rejected with an @apidoc[UnsupportedRequestContentTypeRejection], for example by the
@ref[entity](../marshalling-directives/entity.md) directive, the `415 Unsupported Media Type` response of the default
`RejectionHandler` lists the supported media types in an `Accept-Patch` header, as recommended by
[RFC 5789, Section 2.2](https://www.rfc-editor.org/rfc/rfc5789.html#section-2.2). Supported media ranges such as
`application/*` are not listed, because `Accept-Patch` takes media types only. The header is left out when no
supported media type is known. It lists the types of every `entity` directive that has rejected the request, so put
`patch` outside `entity`: the types of the routes for other methods are then not among them. Responses to `OPTIONS` requests do not get the header automatically; add
@scala[`Accept-Patch`]@java[`AcceptPatch`] to them yourself where a resource supports `PATCH`.

## Example

Scala
:  @@snip [MethodDirectivesExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/MethodDirectivesExamplesSpec.scala) { #patch-method }

Java
:  @@snip [MethodDirectivesExamplesTest.java](/docs/src/test/java/docs/http/javadsl/server/directives/MethodDirectivesExamplesTest.java) { #patch }
