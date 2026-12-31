<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# withRangeSupport

@@@ div { .group-scala }
## Signature

```scala
def withRangeSupport(): Directive0
def withRangeSupport(rangeCountLimit: Int, rangeCoalescingThreshold:Long): Directive0
```

The signature shown is simplified, the real signature uses magnets. <a id="^1" href="#1">[1]</a>

> <a id="1" href="#^1">[1]</a> See [The Magnet Pattern](https://web.archive.org/web/20240311111722/http://spray.io/blog/2012-12-13-the-magnet-pattern/) for an explanation of magnet-based overloading.

@@@

## Description

Transforms the response from its inner route into a `206 Partial Content`
response if the client requested only part of the resource with a `Range` header.

Augments responses to `GET` requests with an `Accept-Ranges: bytes` header and converts them into partial responses
if the request contains a valid `Range` request header. The requested byte-ranges are coalesced (merged) if they
lie closer together than the specified `rangeCoalescingThreshold` argument.

In order to prevent the server from becoming overloaded with trying to prepare `multipart/byteranges` responses for
high numbers of potentially very small ranges the directive rejects requests requesting more than `rangeCountLimit`
ranges with a @apidoc[TooManyRangesRejection].
Requests with unsatisfiable ranges are rejected with an @apidoc[UnsatisfiableRangeRejection].
The default `416 Range Not Satisfiable` response includes `Content-Range` only when the complete
length of the selected representation is known.

If the response entity from the inner route has no known length (`HttpEntity.Chunked` or
`HttpEntity.CloseDelimited`), the directive cannot tell where a range ends or whether it is satisfiable.
It then ignores the `Range` header and passes the full `200 OK` response on, which
[RFC 9110, Section 14.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-14.2) allows. It adds no
`Accept-Ranges` header to such a response, with or without a `Range` header in the request. Use an entity with a
known length (`HttpEntity.Strict` or `HttpEntity.Default`) to get partial responses.

The `withRangeSupport()` form (without parameters) uses the `range-coalescing-threshold` and `range-count-limit`
settings from the `pekko.http.routing` configuration.

By default, multipart response parts are sent in ascending byte-offset order. Set
`pekko.http.routing.preserve-range-request-order = on` or use
`RoutingSettings.withPreserveRangeRequestOrder(true)` in Scala or Java to send the surviving parts in the
requested order when the inner route returns an already strict in-memory entity. A coalesced part in this mode is
ordered by the position of the last requested range that contributed to it.
@ref[getFromFile](../file-and-resource-directives/getFromFile.md) follows the same setting. With the setting enabled,
it reads the selected ranges by position through one file handle. @ref[getFromRangeResource](getFromRangeResource.md) always reads
by position and follows the setting too. Other streamed entities still send multipart parts in ascending byte-offset
order and are read only once.
This setting does not change which ranges are selected or coalesced.

This directive is transparent to non-`GET` requests. When a listener dispatches a `HEAD` request as a
`GET`, the route still sees the original `Range` and `If-Range` headers, but the built-in directives do
not apply them. A `HEAD` that would otherwise get `200 OK` does not become a `206 Partial Content` response.

A `Range` field that is sent as more than one field line is ignored, like a single line with the combined value:
the full response is sent. This also holds when only one of the lines names a range unit other than `bytes`.

Pekko HTTP recognizes the `bytes` range unit case-insensitively in `Range`, `Accept-Ranges`, and
`Content-Range`. It also recognizes the reserved `none` value in `Accept-Ranges` case-insensitively.
Modeled values render the recognized names in lowercase.

See also: [RFC 9110, Section 14](https://www.rfc-editor.org/rfc/rfc9110.html#section-14) and
[Section 15.3.7.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-15.3.7.2).

## Example

Scala
:  @@snip [RangeDirectivesExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/RangeDirectivesExamplesSpec.scala) { #withRangeSupport }

Java
:  @@snip [RangeDirectivesExamplesTest.java](/docs/src/test/java/docs/http/javadsl/server/directives/RangeDirectivesExamplesTest.java) { #withRangeSupport }
