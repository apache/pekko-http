<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# conditional

@@@ div { .group-scala }

## Signature

@@signature [CacheConditionDirectives.scala](/http/src/main/scala/org/apache/pekko/http/scaladsl/server/directives/CacheConditionDirectives.scala) { #conditional }

@@@

## Description

Wraps its inner route with support for [HTTP conditional requests](https://www.rfc-editor.org/rfc/rfc9110.html#section-13).

Depending on the given `eTag` and `lastModified` values this directive immediately responds with
`304 Not Modified` or `412 Precondition Failed` (without calling its inner route) if the request comes with the
respective conditional headers. Otherwise the request is simply passed on to its inner route.

When using @ref[withRangeSupport](../range-directives/withRangeSupport.md), put `conditional` on the outside.
For a GET with a date-form `If-Range` and a known `lastModified`, the date must match exactly to permit a
partial response. A different date leaves the full response intact; previously a later date could permit a
partial response. This change does not establish that a date is a strong validator. Use a strong entity tag
when possible. See [RFC 9110, Section 13.1.5](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.5).

For OPTIONS and TRACE, the directive skips precondition evaluation and calls the inner route. It still adds the
usual default validator headers. See [RFC 9110, Section 13.2.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.2.1).

Evaluation order is based on [RFC 9110, Section 13.2.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.2.2).
If no `eTag` is supplied, the directive skips its `If-Match` check. If no `lastModified` is supplied,
it skips its `If-Unmodified-Since` and `If-Modified-Since` checks.
`If-Match: *` matches any current representation, which a supplied `lastModified` shows to exist, so the
directive then does not evaluate `If-Unmodified-Since`
([RFC 9110, Section 13.1.4](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.4)). A concrete `If-Match`
tag list cannot be evaluated without an `eTag`; `If-Unmodified-Since` is still checked in that case.
Without an `eTag`, a concrete `If-None-Match` tag list cannot match, but for GET, HEAD, and QUERY it still takes
precedence over `If-Modified-Since`. When `If-None-Match: *` is evaluated, a supplied `lastModified`
indicates a current representation, so the directive returns `304 Not Modified` for GET, HEAD, and QUERY or
`412 Precondition Failed` for other methods that evaluate the precondition.

When a GET includes `Range` and a tag-form `If-Range`, a supplied entity tag must strongly match or `conditional`
ignores `Range`. If this call was not supplied the relevant validator (an entity tag for the tag form or a modification
time for the date form), it leaves `Range` unchanged. For example, `conditional(lastModified) { getFromFile(file) }`
still allows the file route to evaluate a tag-form `If-Range` when `pekko.http.routing.file-get-conditional` is enabled.

When `conditional` evaluates a modeled `If-Unmodified-Since` with a known `lastModified`, this
precondition fails only if `lastModified` is later than the supplied date. For example, a `PUT`
with a date ahead of the server clock can proceed to the remaining preconditions.
This does not change the handling of `If-Modified-Since` or `If-Range`.
See [RFC 9110, Section 13.1.4](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.4).

The directive adds the supplied @apidoc[ETag] and `Last-Modified` as default headers on a `304 Not Modified` response
it produces and on responses from the inner route, except for successful `PUT` responses.
On a successful `PUT`, the inner route may supply a validator only if the submitted representation data was saved unchanged
and the validator describes the new representation. See [RFC 9110, Section 9.3.4](https://www.rfc-editor.org/rfc/rfc9110.html#section-9.3.4).

If the corresponding `200 OK` carries `Vary`, `Content-Location`, `Cache-Control` or `Expires`, add those fields
outside `conditional` so they also appear on its `304 Not Modified` response. A header directive inside
`conditional` is skipped when the condition prevents the inner route from running. See
[RFC 9110, Section 15.4.5](https://www.rfc-editor.org/rfc/rfc9110.html#section-15.4.5).

For example, after selecting a language variant based on `Accept-Language`, give an ordinary GET and a matching
conditional GET the same `Vary` field by placing @ref[respondWithHeader](../respond-with-directives/respondWithHeader.md)
outside the condition:

@@@ div { .group-scala }

```scala
respondWithHeader(RawHeader("Vary", "Accept-Language")) {
  conditional(selectedTag) {
    complete(selectedContent)
  }
}
```

@@@

@@@ div { .group-java }

```java
respondWithHeader(
    RawHeader.create("Vary", "Accept-Language"),
    () -> conditional(selectedTag, () -> complete(selectedContent)));
```

@@@

Since this directive requires the @apidoc[EntityTag] and `lastModified` time stamp for the resource as concrete arguments
it is usually used quite deep down in the route structure (i.e. close to the leaf-level), where the exact resource
targeted by the request has already been established and the respective ETag/Last-Modified values can be determined.

The @ref[FileAndResourceDirectives](../file-and-resource-directives/index.md) internally use the `conditional` directive for ETag and Last-Modified support
(if the `pekko.http.routing.file-get-conditional` setting is enabled).

### Conditional entity-tag lists

When the selected representation has an ETag, `conditional` combines repeated `If-Match` or
`If-None-Match` field lines only when all lines for that field are modeled concrete tag lists. Other
shapes retain the existing decision based on the first modeled line, if any.

`If-Match` uses strong comparison and takes precedence over `If-Unmodified-Since`; `If-None-Match` uses
weak comparison and takes precedence over `If-Modified-Since`.
When these preconditions are evaluated, a matching `If-None-Match` returns `304 Not Modified` for GET,
HEAD, and QUERY or `412 Precondition Failed` for other methods. An unsatisfied `If-Match` returns `412 Precondition Failed`.

For QUERY, call `conditional` after selecting the query result. Its ETag must describe that result
after any content negotiation, not the request URI alone. See
[RFC 10008, Section 2.6](https://www.rfc-editor.org/rfc/rfc10008.html#section-2.6).

The directive does not reparse raw conditional headers. For methods whose preconditions are evaluated,
standalone wildcard and unavailable-validator handling are unchanged.

### Repeated date fields

`If-Modified-Since` and `If-Unmodified-Since` carry a single date. When a request has more than one field line
of one of them, the lines form a list, and the directive ignores that field, as it ignores a single line with a
list of dates. See RFC 9110, Sections [13.1.3](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.3)
and [13.1.4](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.4).

## Evaluating preconditions outside a route

A server that does not use the routing DSL can call `SelectedRepresentationConditions.evaluate` from the
@scala[`org.apache.pekko.http.scaladsl.model`]@java[`org.apache.pekko.http.javadsl.model`] package. `conditional` uses
the same code, so the rules on this page apply, with one exception. If the validator that an `If-Range` needs is not
given, `evaluate` returns @scala[`IgnoreRange`]@java[`IGNORE_RANGE`], because
[RFC 9110, Section 13.1.5](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.5) does not allow a partial response
then, while `conditional` leaves `Range` to its inner route. The method only returns a decision, the application creates
the response:

| Decision | Response |
|----------|----------|
| @scala[`Proceed`]@java[`PROCEED`] | the usual response, which may be a partial one for a `Range` |
| @scala[`IgnoreRange`]@java[`IGNORE_RANGE`] | the usual response to a request without `Range` |
| @scala[`NotModified`]@java[`NOT_MODIFIED`] | `304 Not Modified` with the validators and other cache headers of the usual response |
| @scala[`PreconditionFailed`]@java[`PRECONDITION_FAILED`] | `412 Precondition Failed` |

Do not call it if the usual response is a redirect or an error, see
[RFC 9110, Section 13.2.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.2.1).

Scala
:  @@snip [ModelSpec.scala](/docs/src/test/scala/docs/http/scaladsl/ModelSpec.scala) { #evaluate-preconditions }

Java
:  @@snip [ModelDocTest.java](/docs/src/test/java/docs/http/javadsl/ModelDocTest.java) { #evaluate-preconditions }
