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
@scala[the modeled `Accept-Query` type for `T` and read each header's `mediaRanges`]
@java[`AcceptQuery.class` and read each header's `getMediaRanges()`].

A field line that cannot be parsed into its model may be kept as a `RawHeader` alongside modeled lines of
the same name. Lookups by the modeled header type do not include those raw lines. To see both, filter by
field name in @scala[`response.headers`]@java[`response.getHeaders()`].
This also works for `Accept-Query` when modeled header parsing is disabled.

### Representation length of a HEAD response

A HEAD response has no body, but the peer can advertise the length of the corresponding GET response.
On both HTTP/1.1 and HTTP/2, read the peer's declared value on a final HEAD response with
@scala[`response.attribute(AttributeKeys.representationContentLength)`]@java[`response.getAttribute(AttributeKeys.representationContentLength)`]
using the corresponding DSL's `AttributeKeys`. The result is empty if the field was absent, and present
with value zero if the peer explicitly sent zero. Informational, 204, and 205 responses cannot advertise
a length. The client does not issue a GET to verify the declaration. An adapter can therefore expose
this metadata without reading the entity or manufacturing a zero for an absent field.

This does not change how either protocol exposes the entity. For example, the HTTP/1.1 client can report
a positive entity length with an empty byte stream, while an HTTP/2 response ending with its initial
headers has a known-empty entity. See [RFC 9110 §8.6](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.6).

### Representation length of a 304 response

A `304 Not Modified` response to a conditional request, such as a GET or HEAD with `If-None-Match` or
`If-Modified-Since`, has no body either, but can advertise the length of the corresponding `200 OK`. On both
HTTP/1.1 and HTTP/2, and for every request method, read it with the attribute described above. The entity of a
304 response is empty on both protocols, so the attribute is the only place where this value is available. See
[RFC 9110 §15.4.5](https://www.rfc-editor.org/rfc/rfc9110.html#section-15.4.5).
