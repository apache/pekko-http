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

Evaluation order is based on [RFC 9110, Section 13.2.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.2.2).
If no `eTag` is supplied, the directive skips its `If-Match` check. If no `lastModified` is supplied,
it skips its `If-Unmodified-Since` and `If-Modified-Since` checks.

When a GET includes `Range` and a tag-form `If-Range`, a supplied entity tag must strongly match or `conditional`
ignores `Range`. If this call was not supplied the relevant validator (an entity tag for the tag form or a modification
time for the date form), it leaves `Range` unchanged. For example, `conditional(lastModified) { getFromFile(file) }`
still allows the file route to evaluate a tag-form `If-Range` when `pekko.http.routing.file-get-conditional` is enabled.

The directive adds the supplied @apidoc[ETag] and `Last-Modified` as default headers on a `304 Not Modified` response
it produces and on responses from the inner route.

The overloads accept an @apidoc[EntityTag], a `lastModified` timestamp, or both.
Use the directive near the leaf of the route, once the selected representation and its available validators are known.

The @ref[FileAndResourceDirectives](../file-and-resource-directives/index.md) internally use the `conditional` directive for ETag and Last-Modified support
(if the `pekko.http.routing.file-get-conditional` setting is enabled).
