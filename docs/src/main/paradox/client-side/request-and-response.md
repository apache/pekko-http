<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# HttpRequest and HttpResponse

All 3 Apache Pekko HTTP Client API levels use the same basic model of @apidoc[HttpRequest] and @apidoc[HttpResponse].

## Creating requests

You can create simple `GET` requests:

Scala
:  @@snip[HttpClientExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/HttpClientExampleSpec.scala){ #create-simple-request }

Java
:  @@snip[ClientSingleRequestExample.java](/docs/src/test/java/docs/http/javadsl/ClientSingleRequestExample.java){ #create-simple-request }

@@@ note
@scala[@apidoc[HttpRequest](HttpRequest) also]@java[@apidoc[HttpRequest]'s method `HttpRequest::withUri()`] takes @apidoc[Uri] as a parameter.
@ref[Query String in URI](../common/uri-model.md#query-string-in-uri) section describes a fluent API for building URIs with query parameters.
@@@ 

Or more complicated ones, like this `POST`:

Scala
:  @@snip[HttpClientExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/HttpClientExampleSpec.scala){ #create-post-request }

Java
:  @@snip[ClientSingleRequestExample.java](/docs/src/test/java/docs/http/javadsl/ClientSingleRequestExample.java){ #create-post-request }

See the API documentation of @apidoc[HttpRequest] for more information on how to customize your requests.

When sending `TE: trailers` on HTTP/1.1, include `TE` as a token in the `Connection` header
([RFC 9110 §10.1.4](https://www.rfc-editor.org/rfc/rfc9110.html#section-10.1.4)). Pekko HTTP does not
add this token automatically. If you send `TE: trailers` over HTTP/2, omit the `Connection` header
([RFC 9113 §8.2.2](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.2.2)).

## Processing responses

When you receive a response, you can use the @ref[Marshalling](../common/marshalling.md) API to convert the response entity into an object:

Scala
:  @@snip[HttpClientExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/HttpClientExampleSpec.scala){ #unmarshal-response-body }

Java
:  @@snip[ClientSingleRequestExample.java](/docs/src/test/java/docs/http/javadsl/ClientSingleRequestExample.java){ #unmarshal-response-body }

### Reading repeated response fields

For list-valued response fields such as `Cache-Control`, `Allow`, and
[`Accept-Query`](https://www.rfc-editor.org/rfc/rfc10008.html#section-3), the HTTP/1.1 client keeps each
successfully modeled field line as a separate header object. The typed lookup
@scala[`response.header[T]`]@java[`response.getHeader(headerClass)`] returns only the first matching header.
Use @scala[`response.headers[T]`]@java[`response.getHeaders(headerClass)`] to read all matching modeled headers in response order.

For `Accept-Query`, use
@scala[the modeled `Accept-Query` type for `T` and read each header's `mediaRanges`, or call `` `Accept-Query`.combinedMediaRanges(response) `` to combine all `Accept-Query` lines in response order with all-or-nothing validation (returning `None` if absent or if any line is invalid)]
@java[`AcceptQuery.class` and read each header's `getMediaRanges()`, or call `AcceptQuery.combinedMediaRanges(response)` to combine all `Accept-Query` lines in response order with all-or-nothing validation (returning an empty `Optional` if absent or if any line is invalid)].

A field line that cannot be parsed into its model may be kept as a `RawHeader` alongside modeled lines of
the same name. Lookups by the modeled header type do not include those raw lines. To see both, filter by
field name in @scala[`response.headers`]@java[`response.getHeaders()`].
This also works for `Accept-Query` when modeled header parsing is disabled.
