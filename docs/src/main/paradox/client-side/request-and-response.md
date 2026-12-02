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

## Processing responses

When you receive a response, you can use the @ref[Marshalling](../common/marshalling.md) API to convert the response entity into an object:

Scala
:  @@snip[HttpClientExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/HttpClientExampleSpec.scala){ #unmarshal-response-body }

Java
:  @@snip[ClientSingleRequestExample.java](/docs/src/test/java/docs/http/javadsl/ClientSingleRequestExample.java){ #unmarshal-response-body }

### Reading repeated response fields

A response can advertise several query formats in repeated
[`Accept-Query`](https://www.rfc-editor.org/rfc/rfc10008.html#section-3) field lines.
With modeled header parsing enabled, use
@scala[`response.headers[T]`, with the modeled `Accept-Query` as the type, and read each header's `mediaRanges`]
@java[`response.getHeaders(AcceptQuery.class)` and read each header's `getMediaRanges()`].
Read the returned ranges in order. The singular lookup returns only the first matching modeled header.

To inspect raw values also, match the field name in
@scala[`response.headers`]@java[`response.getHeaders()`]. This also works when modeled parsing is disabled.
If a matching raw header remains, do not assume the typed headers describe the entire advertisement.
