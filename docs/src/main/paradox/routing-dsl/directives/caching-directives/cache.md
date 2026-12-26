<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# cache

@@@ div { .group-scala }

## Signature

@@signature [CachingDirectives.scala](/http-caching/src/main/scala/org/apache/pekko/http/scaladsl/server/directives/CachingDirectives.scala) { #cache }

@@@

## Description

Wraps its inner Route with caching support using the given @apidoc[Cache] implementation and the provided keyer function.

For a request that matches the keyer and does not bypass the cache, the directive looks up
the route result by key and runs the inner route on a cache miss. Use `routeCache` to create
a default cache.

The directive uses @ref[cachingProhibited](cachingProhibited.md) and @ref[alwaysCache](alwaysCache.md).
It bypasses both lookup and storage in the route cache when a modeled `Cache-Control` request
header contains `no-cache` or `max-age=0`. Other directives, including `no-store`, do not
trigger this bypass. Bypassing the cache runs the inner route, which may be costly. Use
@ref[alwaysCache](alwaysCache.md) to disregard the request's `Cache-Control` header for
requests matched by the keyer.

This directive memoizes route results. It is not a general-purpose HTTP cache and does not
perform HTTP freshness evaluation or revalidation as specified in
[RFC 9111](https://www.rfc-editor.org/rfc/rfc9111.html). Use a custom cache policy if you
need to honor additional directives or validate a stored response.

The result of the inner route, a response or a rejection, is stored as it is and is replayed for
every later request with the same key. The headers of the response are not interpreted: a response
with `Cache-Control: no-store`, `no-cache` or `private`, a response with a `Set-Cookie` header and
an error response are stored and replayed like any other. Let the keyer skip requests whose
responses must not be shared between clients, for example requests with credentials, or keep such
routes outside of this directive.

The entity of a stored response is read again for each request it is replayed to. Routes producing
streaming responses whose entity can be read only once cannot be wrapped with this directive.

## Example

Scala
:  @@snip [CachingDirectivesExamplesSpec.scala]($root$/src/test/scala/docs/http/scaladsl/server/directives/CachingDirectivesExamplesSpec.scala) { #cache }

Java
:  @@snip [CachingDirectivesExamplesTest.java]($root$/src/test/java/docs/http/javadsl/server/directives/CachingDirectivesExamplesTest.java) { #cache }
