<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Request-Level Client-Side API

The request-level API is the recommended and most convenient way of using Apache Pekko HTTP's client-side functionality. It internally builds upon the
@ref[Host-Level Client-Side API](host-level.md) to provide you with a simple and easy-to-use way of retrieving HTTP responses from remote servers.
Depending on your preference you can pick the [Future-based variant](#future-based-variant) or [Flow-based variant](#flow-based-variant).

@@@ note
It is recommended to first read the @ref[Implications of the streaming nature of Request/Response Entities](../implications-of-streaming-http-entity.md) section,
as it explains the underlying full-stack streaming concepts, which may be unexpected when coming
from a background with non-"streaming first" HTTP Clients.
@@@

@@@ note
The default request-level API is implemented on top of a connection pool that is shared inside the actor system. A consequence of
using a pool is that long-running requests block a connection while running and starve other requests. Make sure not to use
the request-level API for long-running requests like long-polling GET requests. Use the @ref[Connection-Level Client-Side API](connection-level.md)
or an extra pool just for the long-running connection instead.
@@@

## Future-Based Variant

Most often, your HTTP client needs are very basic. You need the HTTP response for a certain request and don't
want to bother with setting up a full-blown streaming infrastructure.

For these cases Apache Pekko HTTP offers the @scala[`Http().singleRequest(...)`]@java[`Http.get(system).singleRequest(...)`] method, which turns an @apidoc[HttpRequest] instance
into @scala[`Future[HttpResponse]`]@java[`CompletionStage<HttpResponse>`]. Internally the request is dispatched across the (cached) host connection pool for the
request's effective URI.

The request must have either an absolute URI or a valid
`Host` header, otherwise the returned future will be completed with an error.

### Example

Scala
:   @@snip [HttpClientSingleRequest.scala](/docs/src/test/scala/docs/http/scaladsl/HttpClientSingleRequest.scala)

Java
:   @@snip [HttpClientExampleDocTest.java](/docs/src/test/java/docs/http/javadsl/HttpClientExampleDocTest.java) { #single-request-example }

### Opting in to HTTP/1.1 Expect recovery

Use `singleRequestWithExpectContinueRetry` to create a reusable request function for one
retry origin (scheme, host and effective port). This does not modify `singleRequest`, other
request functions or connection-level flows.

The function uses dedicated connections for eligible idempotent requests with a nonempty strict
entity and exactly one modeled `Expect: 100-continue` field. It does not add that field. If the
request's first attempt receives a final `417 Expectation Failed` before releasing the entity
and the configured policy permits retrying, the function consumes the first response and can
retry once on a fresh connection to the same origin without the Expect field. A request can
veto the retry, for example if a request signature covers the Expect field.

Recovery is not used for other origins, streamed request entities, non-idempotent methods,
or requests that supply their own Host or raw request target. They follow the usual
`singleRequest` path. A request may also take that path when it uses another spelling of the
same IPv6 address: the origin check compares the host values stored in the two URIs. When a
retry is not selected, the original response is returned without consuming its entity. The
positive retry budget bounds the wait for the first dedicated attempt's
final response to become available, even if no retry is attempted. If a retry is selected, the
remaining budget also covers disposal of the first response and the wait for the second attempt's
final response to become available. The budget does not limit consumption of the response entity
returned to the caller. If disposal or the second attempt fails, the request function fails
instead of returning a partially consumed response or issuing another attempt. As with
`singleRequest`, the caller must consume or discard the returned entity.

Dedicated attempts still use the effective client connection settings for the origin. They bypass
the pool's `max-connections`, `max-open-requests`, `max-retries` and
`response-entity-subscription-timeout`. Instrumentation attached to `singleRequest` or pooled
request dispatch does not observe the dedicated attempts. Limit the number of concurrent requests
at the caller and consume or discard each returned entity promptly. Requests delegated to
`singleRequest` still use the usual pool settings and instrumentation.

Scala
:   @@snip [HttpClientExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/HttpClientExampleSpec.scala) { #expect-continue-retry-example }

Java
:   @@snip [HttpClientExampleDocTest.java](/docs/src/test/java/docs/http/javadsl/HttpClientExampleDocTest.java) { #expect-continue-retry-example }

### Using the Future-Based API in Actors

When using the @scala[`Future`]@java[`CompletionStage`] based API from inside a classic Apache Pekko @apidoc[Actor], all the usual caveats apply to how one should deal
with the futures completion. For example, you should not access the actor's state from within the @scala[`Future`]@java[`CompletionStage`]'s callbacks
(such as `map`, `onComplete`, ...) and, instead, you should use the @scala[`pipeTo`]@java[`pipe`] pattern to pipe the result back
to the actor as a message:

Scala
:   @@snip [HttpClientExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/HttpClientExampleSpec.scala) { #single-request-in-actor-example }

Java
:   @@snip [HttpClientExampleDocTest.java](/docs/src/test/java/docs/http/javadsl/HttpClientExampleDocTest.java) { #single-request-in-actor-example }

@@@ warning

Always make sure you consume the response entity streams (of type @scala[@apidoc[Source[ByteString,Unit]]]@java[@apidoc[Source[ByteString, Object]]]).
Connect the response entity `Source` to a @apidoc[Sink], or call @scala[`response.discardEntityBytes()`]@java[`response.discardEntityBytes(Materializer)`] 
if you don't care about the response entity. 

Read the @ref[Implications of the streaming nature of Request/Response Entities](../implications-of-streaming-http-entity.md) section for more details.

For pooled responses, if the application doesn't subscribe to the response entity within
`pekko.http.host-connection-pool.response-entity-subscription-timeout`, the stream will fail with a 
`TimeoutException: Response entity was not subscribed after ...`.
@@@

## Flow-Based Variant

The Flow-based variant of the request-level client-side API is presented by the @scala[`Http().superPool(...)`]@java[`Http.get(system).superPool(...)`] method.
It creates a new "super connection pool flow", which routes incoming requests to a (cached) host connection pool
depending on their respective effective URIs.

The @apidoc[Flow] returned by @scala[`Http().superPool(...)`]@java[`Http.get(system).superPool(...)`] is very similar to the one from the @ref[Host-Level Client-Side API](host-level.md), so the section on 
@ref[Using a Host Connection Pool](host-level.md#using-a-host-connection-pool) also applies here.

However, there is one notable difference between a "host connection pool client flow" for the Host-Level API and a
"super-pool flow" from the Request-Level API:

* In a "host connection pool client flow" the flow has an implicit target host context. Therefore, the requests it 
takes don't need to have absolute URIs or a valid `Host` header because the host connection pool will automatically 
add a `Host` header if required.

For a "super-pool flow" in the Request-Level API this is not the case. All requests to a super-pool must either 
have an absolute URI or a valid `Host` header, because otherwise it'd be impossible to find out which target endpoint 
to direct the request to.


## Collecting headers from a server response

Sometimes we would like to get only headers of specific type which are sent from a server. In order to collect headers in a type safe way Apache Pekko HTTP API provides a type for each HTTP header. Here is an example for getting all cookies set by a server (`Set-Cookie` header):

Scala
:   @@snip [HttpClientExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/HttpClientCollectingHeaders.scala)

Java
:   @@snip [HttpClientExampleDocTest.java](/docs/src/test/java/docs/http/javadsl/HttpClientExampleDocTest.java) { #collecting-headers-example }
