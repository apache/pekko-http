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
Without an `eTag`, a concrete `If-None-Match` tag list cannot match, but for GET and HEAD it still takes
precedence over `If-Modified-Since`. When `If-None-Match: *` is evaluated, a supplied `lastModified`
indicates a current representation, so the directive returns `304 Not Modified` for GET and HEAD or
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
When these preconditions are evaluated, a matching `If-None-Match` returns `304 Not Modified` for GET
and HEAD or `412 Precondition Failed` for other methods. An unsatisfied `If-Match` returns `412 Precondition Failed`.

For QUERY, call `conditional` after selecting the query result. Its ETag must describe that result
after any content negotiation, not the request URI alone. See
[RFC 10008, Section 2.6](https://www.rfc-editor.org/rfc/rfc10008.html#section-2.6).

The directive does not reparse raw conditional headers. For methods whose preconditions are evaluated,
standalone wildcard and unavailable-validator handling are unchanged.

## Evaluating conditions outside a route

An application or framework that selects the representation itself can use `SelectedRepresentationConditions.evaluate`
from the Scala or Java model API. Call it after normal request checks, only when the original GET or HEAD would otherwise
return 200 (OK) for an existing selected representation. Leave redirects and failures unchanged. A cache must first
determine that it can serve the selected stored response and apply its own cache rules. A forwarding intermediary that
cannot serve the representation must not evaluate the preconditions and must pass them on if it forwards the request. See
[RFC 9110 §13.2.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.2.1) and
[RFC 9111 §4.3.2](https://www.rfc-editor.org/rfc/rfc9111.html#section-4.3.2).

Pass the original method and the validators for the selected representation, not a different coding's validators.
An absent ETag still permits `If-None-Match: *` to match that existing representation. For `If-Range`, a date must be
known to be strong and match the selected representation's date exactly; tag comparison is strong. See
[RFC 9110 §8.8.2.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.8.2.2) and
[RFC 9110 §13.1.5](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.5).

The evaluator does not read an entity or build a response. On @scala[`NotModified`]@java[`NOT_MODIFIED`],
send a 304 with the applicable cache metadata for the same representation (including any `Vary` the 200 would include)
and no body. @scala[`EvaluateRange`]@java[`EVALUATE_RANGE`] permits the caller to consider a modeled Range but
does not make it satisfiable or turn it into a 206 response. If @scala[`Delegate`]@java[`DELEGATE`] is returned,
retain the request's preconditions and use the caller's existing handling.

The routing directive was refactored to share the `If-Modified-Since` comparison with the standalone
evaluator, with no intended change to routing behavior. The directive still requires the header date to
be strictly before the origin's current time. The standalone evaluator does not consult a clock.
