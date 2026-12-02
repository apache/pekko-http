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
if the `Content-Type` is missing or does not supply a usable media type. The generic client request constructor
still allows an untyped request; set the content type on the `HttpEntity` that carries your query. The route
is responsible for decoding the payload according to its declared media type, without guessing the type
from the content. A resource that does not support a declared type can return `415 Unsupported Media Type`
and use `Accept-Query` to advertise its supported query formats. See
[RFC 10008 §§2–2.1](https://www.rfc-editor.org/rfc/rfc10008.html#section-2).

Direct route tests (`~>` in Scala and `TestRoute.run` in Java) start with a constructed request and
do not run the server parser. Supply a typed entity in these tests too. For a local client/server
exchange, use `~!>` in Scala (see @ref[Integration Testing Routes](../../testkit.md#integration-testing-routes))
or `TestRoute.runClientServer` in Java.

`Accept-Query` encodes media ranges as Structured Field Strings or Tokens. Media type parameter
values also use only Strings or Tokens, with the same meaning in either form. See
[RFC 10008 §3](https://www.rfc-editor.org/rfc/rfc10008.html#section-3).

When constructing `Accept-Query` in Scala or Java, use media-parameter names representable as
[Structured Field keys](https://www.rfc-editor.org/rfc/rfc9651.html#section-3.1.2), distinct ignoring case,
and printable ASCII parameter values. Construction throws `IllegalArgumentException` for parameters that
do not meet these requirements.

When modeled header parsing is enabled, the client combines `Accept-Query` field lines separately within
each received response header section or trailer section. If the combined value cannot be parsed, the field
is omitted for that section rather than exposing a partial advertisement, as described in
[RFC 9651 §4.2](https://www.rfc-editor.org/rfc/rfc9651.html#section-4.2). Exposed trailers remain in the
last entity chunk, separate from the initial response headers. Disabled modeling is unchanged. This
receive-side behavior does not change outbound support or imply permission to send `Accept-Query` as a
trailer ([RFC 9110 §6.5.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-6.5.1)).

For date-based revalidation with `If-Modified-Since`, use
@ref[`conditional`](../cache-condition-directives/conditional.md) after the application has
selected the query result. Supply the last-modified time of that result, not of the target URI
alone. When the result is unchanged, the directive can return a bodyless `304 Not Modified`,
as shown in [RFC 10008, Appendix A.5](https://www.rfc-editor.org/rfc/rfc10008.html#appendix-A.5).
Supply the selected result's ETag if it has one. `If-Match` takes precedence
over `If-Unmodified-Since`. A specific `If-Match` tag cannot match a result with only a
last-modified date. QUERY compares valid date preconditions directly with the result's
last-modified time, including when the supplied date is in the future. The existing
GET/HEAD wall-clock check is unchanged for compatibility.

For wildcard preconditions, `conditional` infers that the selected representation exists
from either a supplied ETag or a supplied last-modified time. If you supply neither, handle
wildcard `If-Match` and `If-None-Match` in the application according to whether that
representation actually exists.

On QUERY, a matching `If-None-Match` returns `412 Precondition Failed`.
[RFC 10008 §2.6](https://www.rfc-editor.org/rfc/rfc10008.html#section-2.6) identifies the selected representation
but does not change the rule in [RFC 9110 §13.1.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.2):
for `If-None-Match`, `304 Not Modified` applies only to GET and HEAD. The QUERY date example above uses
`If-Modified-Since` without `If-None-Match`.

For discovery, an application may advertise `QUERY` in `Allow` on an OPTIONS response and its formats in
`Accept-Query` on a HEAD response.

The application may use `Content-Location` to identify the result just returned, or
`Location` to identify a resource that can repeat the query with GET.
A caller following a redirect repeats QUERY for 301, 302, 307, and 308, and uses GET for
303. Pekko HTTP does not follow these redirects automatically.
See [RFC 10008 §§2.3–2.5](https://www.rfc-editor.org/rfc/rfc10008.html#section-2.3).

If the application caches QUERY results, the key must include the request content and its
representation metadata, not just the URI. For example, an application can cache a
bounded result after parsing the request and identifying the representation; it should not
apply a URI-only GET cache to QUERY.

For a resource that supports byte ranges, opt in with
@ref[`withQueryRangeSupport`](../range-directives/withQueryRangeSupport.md) in Scala or Java.
It applies to the selected response, not the query payload. Put
`conditional` outside it to evaluate preconditions first. For ETag-based `If-Range`,
supply the result's strong tag to the outer `conditional` or include it on the
response. The outer directive passes its validator to range selection before adding it
as a response header. A validator already present on the response takes precedence,
including one added by an inner route.
A date-based `If-Range` requires an exact match and an explicit `lastModifiedIsStrong` opt-in
by the resource; leave it off unless distinct versions are distinguishable at HTTP-date
precision. If the validator cannot be verified, the directive leaves the whole response intact. Normal `withRangeSupport` remains GET-only.
A query format can provide pagination instead.
QUERY is not CORS-safelisted; browser clients may need preflight approval for this method.

## Example

Scala
:  @@snip [MethodDirectivesExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/MethodDirectivesExamplesSpec.scala) { #query-method }

Java
:  @@snip [MethodDirectivesExamplesTest.java](/docs/src/test/java/docs/http/javadsl/server/directives/MethodDirectivesExamplesTest.java) { #query }
