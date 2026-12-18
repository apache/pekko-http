<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Client-Side HTTP/2 (Preview)

@@@ warning
Client-Side HTTP/2 support in pekko-http is currently available as a preview.
This means it is ready to be evaluated, but the APIs and behavior are likely to change.
@@@

@@@ note
It is recommended to first read the @ref[Implications of the streaming nature of Request/Response Entities](../implications-of-streaming-http-entity.md) 
and @ref[Host-Level Client-Side API](./host-level.md) sections, as they explain the underlying full-stack streaming 
concepts, tuning the client settings and HTTPS context and how to handle the Request-Response Cycle, which may be 
unexpected when coming from a background with non-"streaming first" HTTP Clients.
@@@

Apache Pekko HTTP's HTTP/2 client disables [server push](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.4) on each connection (`SETTINGS_ENABLE_PUSH = 0`).

Stream limits are directional. `pekko.http.client.http2.max-concurrent-streams` sets the limit the client advertises
for peer-initiated streams. For streams the client initiates, it honors the peer's unsigned
[`SETTINGS_MAX_CONCURRENT_STREAMS`](https://www.rfc-editor.org/rfc/rfc9113.html#section-6.5.2) value. A zero peer
limit prevents the client from starting new streams on that connection.

The client may send requests before the first `SETTINGS` frame of the peer has arrived, when the peer's limit is not
known yet. Until then it starts at most 100 concurrent streams: RFC 9113 recommends that a limit be no smaller than 100,
so streams beyond that are the ones a server following the recommendation could refuse. Once that frame has arrived, the
client follows the limit in it, and if the frame does not set one, the client starts any number of streams, as the RFC
specifies.

## Create the client 

The HTTP/2 builders below return connection-level flows. To reuse an HTTP/2 connection for multiple requests to the
same endpoint, materialize the flow once and send the requests through it. The `managedPersistentHttp2()` and
`managedPersistentHttp2WithPriorKnowledge()` flows reconnect as needed in each materialization; they do not share
connections between materializations. `singleRequest`, `superPool`, `cachedHostConnectionPool`, and
`cachedHostConnectionPoolHttps` use the HTTP/1.x client stack (HTTP/1.1 by default), not HTTP/2.

Apache Pekko HTTP clients support two ways to start an HTTP/2 connection:

 - HTTP/2 over TLS
 - Cleartext HTTP/2 with prior knowledge

The client does not implement the legacy HTTP/1.1 `h2c` Upgrade mechanism, which
[RFC 9113, Section 3.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-3.1) deprecates.

### HTTP/2 over TLS

To create a client, use the `Http()` fluent API to connect and use the `http2()` creator:

Scala
:   @@snip[Http2Spec.scala](/docs/src/test/scala/docs/http/scaladsl/Http2Spec.scala) { #http2Client }

Java
:   @@snip[Http2Test.java](/docs/src/test/java/docs/http/javadsl/Http2Test.java) { #http2Client }

HTTP/2 over TLS needs [Application-Layer Protocol Negotiation (ALPN)](https://en.wikipedia.org/wiki/Application-Layer_Protocol_Negotiation)
to negotiate whether both client and server support HTTP/2.

Apache Pekko HTTP does not currently support protocol negotiation to fall back to HTTP/1.1 for this API. When the server does not support HTTP/2, the stream will fail.
### h2c with Prior Knowledge

With [prior knowledge](https://www.rfc-editor.org/rfc/rfc9113.html#section-3.3), the client starts speaking HTTP/2
immediately. It must already know that the target server supports HTTP/2 over a plain TCP connection. No HTTP/1.1
Upgrade request is sent.

To create a client, use the `Http()` fluent API to connect and use the `http2WithPriorKnowledge()` creator:

Scala
:   @@snip[Http2Spec.scala](/docs/src/test/scala/docs/http/scaladsl/Http2Spec.scala) { #http2ClientWithPriorKnowledge }

Java
:   @@snip[Http2Test.java](/docs/src/test/java/docs/http/javadsl/Http2Test.java) { #http2ClientWithPriorKnowledge }

### HTTP Upgrade mechanism

The Apache Pekko HTTP client doesn't support HTTP/1 to HTTP/2 negotiation over plaintext using the `Upgrade` mechanism.

## Limiting managed persistent connection lifetime

Managed persistent HTTP/2 clients can periodically retire long-lived connections so that later requests establish
fresh connections. This is useful when clients would otherwise remain pinned to the same server instances after
a scale-out or rolling deployment.

Configure the maximum age and optional jitter under the HTTP/2 client settings:

```
pekko.http.client.http2.persistent-connection-max-age = 10m
pekko.http.client.http2.persistent-connection-max-age-jitter = 0.1
```

The setting applies to `managedPersistentHttp2()` and `managedPersistentHttp2WithPriorKnowledge()`. Each
connection gets an independently jittered age; with the default jitter of `0.1`, retirement happens between 90%
and 110% of the configured maximum age. Set the jitter to `0` to disable it.

Retirement is currently **break-before-make**. When a connection reaches its age, the managed client stops
assigning new requests to it and lets requests already in flight drain before closing the connection. New requests
are backpressured until the old connection disconnects, then a replacement connection is established. As a result,
a retiring connection can add its drain time plus TCP/TLS/HTTP2 setup time to new-request latency.

The existing `completion-timeout` bounds the drain period. If that timeout expires, the old connection is closed
even when requests are still in flight, terminating long-lived requests such as streaming responses.

The default maximum age is `infinite`, which disables age-based retirement. The settings can also be changed
programmatically with `Http2ClientSettings.withPersistentConnectionMaxAge` and
`Http2ClientSettings.withPersistentConnectionMaxAgeJitter`.

With either managed persistent HTTP/2 client builder, completing the request source while a connection is
being established or waiting to reconnect leaves a final buffered, not-yet-dispatched request pending.
The client can send that request if a connection is established within the configured retry policy.
This does not replay requests already dispatched to a connection.

## Peer stream concurrency

An HTTP/2 connection stops pulling requests for new streams while it is at the peer's stream limit. If the
connection already pulled a request when capacity became unavailable, it can hold that one request without
opening a stream. No additional requests are pulled while waiting for capacity.

The held request can start when capacity becomes available, for example after an active HTTP/2 stream closes
or the peer raises its stream limit. Response headers alone do not necessarily close a stream.

## Peer-initiated connection retirement

After receiving a `GOAWAY` from the server, the HTTP/2 client stops opening streams on that connection,
whatever the error code of the frame is.
The `Last-Stream-ID` is an upper bound on the IDs of client-initiated streams the server might have processed
or might still process, not an acknowledgement of any individual stream. A later `GOAWAY` can lower this bound.
See [RFC 9113, section 6.8](https://www.rfc-editor.org/rfc/rfc9113.html#section-6.8).

Responses on streams within that bound can take as long as they need. The `GOAWAY` itself does not start a deadline,
so it does not cut off a long download or a gRPC server stream. The connection's `idle-timeout` still applies. Once
all of these responses have been received completely, the client's `completion-timeout` bounds what is left on the old
connection: response bodies that have not been read yet, even after the connection has closed, and uploads that are
still in progress. Whatever is not finished when it expires fails. Completing the request source starts
`completion-timeout` right away, as it does without a `GOAWAY`. So does reaching the
`persistent-connection-max-age` of a managed connection, if one is configured.

After a `GOAWAY` with an error code, the server has to close the connection. Responses that are still arriving then
fail, see [Consuming responses after the peer closes](#consuming-responses-after-the-peer-closes).

The managed client sends new requests on a replacement connection after it has received these responses, even while an
upload on a stream within that bound finishes on the old connection. Until then new requests are backpressured, so a
long response also delays the requests that follow it. The managed client does not replay requests already dispatched
on the old connection: a request left without a response receives the usual `502 Bad Gateway` after the accepted
responses have been received.

On a stream at or below the peer's `Last-Stream-ID`, a complete response does not by itself stop an ongoing upload.
The server can follow the response with `RST_STREAM(NO_ERROR)` to stop the upload without invalidating
the completed response (see [RFC 9113, section 8.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.1)).

On a direct connection, a `GOAWAY` stops new request admission. While admitted responses drain,
the client can keep the request input open so that stopping admission alone does not cut off a coupled
response consumer. A request already pulled from that input but not admitted to an HTTP/2 stream can
be discarded without a response or a request-specific error. The response stream can therefore complete
normally even when a request has no response.

An admitted request left without final headers can still fail the connection's response stream, even if
its initial `HEADERS` were still queued locally when retirement began. An application that couples
entity consumption to the response stream can have its body processing interrupted by the failure.
The drain deadline and explicit cancellation of the response stream or entity still apply.

### Adapting streaming responses

Use a `RequestResponseAssociation` to match each final response to the caller that submitted its request.
Complete the adapter's header result once, then hand off its entity as a separate stream. A body
completion, cancellation, or failure does not deliver a second response. Cancelling an entity stops
consuming it; discarding it instead reads and drops its bytes.

Connection retirement is not a request outcome. For a direct connection, settle any callers still
waiting for final headers when the outer response stream terminates, including on normal completion.
Keep entity consumption separate from that stream if a connection-level failure must not cancel work
that already has a response.
The managed client's `502 Bad Gateway` for a request without a response still carries its request
association. The status alone does not tell you whether the server processed the request.
If the stream ID is above the `Last-Stream-ID` in the server's `GOAWAY`, the server did not process the
request and [RFC 9113, section 8.7](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.7) permits
a retry. At or below that bound, the server might have processed the request. The managed client does
not replay dispatched requests in either case. After a `GOAWAY` with an error code, repeat only requests that are safe
to repeat: a server that fails unexpectedly can report an ID that is too low, and a Pekko HTTP server then reports 0.

## Local stream identifier exhaustion

A connection cannot reuse stream IDs, so it can open at most 2^30 client streams
(see [RFC 9113, section 5.1.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-5.1.1)). After opening the last one,
the client retires the connection in the same way as after a
[`GOAWAY`](#peer-initiated-connection-retirement): responses to the requests on it can take as long as they
need, `completion-timeout` then bounds what is left, and a managed client sends the next requests on a replacement
connection.

On a direct connection, the application opens the next connection itself. A request that it offers after the last
stream has been opened is not sent, and gets neither a response nor a request-specific error.

## Consuming responses after the peer closes

When the client observes clean transport read EOF after a complete HTTP/2 response has arrived, it can still
deliver the already-received body and trailers. Buffered responses are retained for at most the HTTP/2 client
`completion-timeout`, or until an earlier connection completion deadline expires. Consume or discard each
response entity as usual.

For TLS, `pekko.http.client.stream-cancellation-delay` (100 milliseconds by default) gives read completion
time to reach the HTTP/2 client before the TLS layer's cancellation of the write side. If write cancellation
arrives first, such as when the delay is disabled, buffered entities can still fail instead of draining.

A clean read close does not make a response complete on its own: a streamed response body whose HTTP/2 stream
has not ended fails with a connection-aborted `IllegalStateException`. These rules apply to client response
entities, not server request entities. If dispatched requests never received a final response, a direct client reports failure
after delivering already-received responses; a managed client uses its normal disconnect handling and does not
replay dispatched requests.

## Receiving trailers on a zero-length response

An HTTP/2 response that permits content can carry a trailer section even when it declares zero content bytes.
By default, such a response with `Content-Length: 0` is delivered with a known-empty entity and its trailers
are not exposed. Enable the following client setting to receive the trailing fields when the initial headers
leave the response stream open:

```
pekko.http.client.http2.expose-zero-length-response-trailers = on
```

The setting is also available as `Http2ClientSettings.withExposeZeroLengthResponseTrailers` in Scala and Java.
When enabled, consume the chunked entity's chunks and read the trailing fields from the final chunk. Reading
only the data bytes does not expose trailers. An open response uses a chunked entity even when the peer ends
the response without trailing fields. A response ended by its initial headers, a HEAD response, and a response
with a status that disallows content keep their existing entity behavior. The chunked model is not a transfer
coding on HTTP/2. If an application forwards the entity over HTTP/1.1, it can be rendered with chunked transfer
coding instead of `Content-Length: 0`.

## Malformed response trailers

A trailer section must not contain pseudo-header fields such as `:status`, connection-specific fields or fields with
an invalid name or value ([RFC 9113 section 8.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.1)). When a
response ends with a trailer section that has a pseudo-header field, a `Keep-Alive`, `Proxy-Connection`, `Upgrade` or
`TE: trailers` field, or a field with an invalid name or value, the client fails the response entity with an
`EntityStreamException` ("Malformed HTTP/2 response trailer section") and does not deliver any of the trailing
fields. It resets the stream with `PROTOCOL_ERROR` if the request is still being sent. The connection and its other
streams are not affected.

A `Connection` or `Transfer-Encoding` field, and a `TE` field with a value other than `trailers`, are rejected
earlier, when the field block is decoded: the client closes the connection with a `PROTOCOL_ERROR` GOAWAY frame.

A response to a `HEAD` request has no content. The client always delivers it with a known-empty strict entity, even if
the server does not end the stream with the response headers. The fields of a trailer section that follows are dropped.
If that trailer section is malformed, the client resets the stream, but the application does not see a failure because
the entity is already complete.

## HPACK dynamic table insertion

If an outgoing field usually carries a new value, adding it to the HPACK dynamic table can push out entries
that are more useful. To skip new entries for specific names, set the applicable option:

```hocon
pekko.http.client.http2.hpack-no-index-headers = ["x-request-id"]
pekko.http.server.http2.hpack-no-index-headers = ["x-request-id"]
```

The client option affects outgoing requests; the server option affects outgoing responses. Both apply to the
corresponding HTTP/2 header and trailer fields. Each list is empty by default. Use literal HTTP field names or the standard `:method`, `:scheme`, `:authority`, `:path` and `:status`
selectors; matching is case-insensitive and does not change any HTTP/2 field rules. Exact static or dynamic table matches still use
their index, and available name indexes can still be used. This option uses HPACK's
[literal without indexing](https://www.rfc-editor.org/rfc/rfc7541.html#section-6.2.2) representation when
it would otherwise add a new entry. It is a performance option, **not** the HPACK never-indexed
representation or a confidentiality control. It can make field blocks larger, especially if values repeat.
Measure with your own traffic before enabling it.

For a field-value-aware strategy, use the shared Java/Scala `HpackIndexingPolicy` SAM in
`org.apache.pekko.http.javadsl.settings`. Return `true` to skip insertion for that name/value pair.
The encoder invokes the policy only when it would otherwise insert the field. Callbacks must be
non-blocking; a programmatic policy instance can be shared by concurrent connections and must be
thread-safe. Combine decisions in a lambda when needed.

Use `withHpackIndexingPolicy` on the Scala HTTP/2 client or server settings, Java
`Http2ClientSettings`, or Java `Http2ServerSettings`. A programmatic policy replaces that role's configured name list.
On either Java settings type, `getHpackIndexingPolicy` returns the effective policy, including one derived from
configured header names, or an empty `Optional` if neither a policy nor names are configured.
A framework can read this policy once while configuring the HTTP/2 settings, then explicitly combine its own
decision with the user's policy before installing the combined callback.
The field names and values passed to a custom policy are the outbound values; the policy
does not change their representation or normalization.

## Request-response ordering

For HTTP/2 connections the responses are not guaranteed to arrive in the same order that the requests were emitted to
the server, for example a request with a quickly available response may outrun a previous request that the server is
slower to respond to. For HTTP/2 it is therefore important to have a way to correlate the response with the request
it was made for. This can be achieved through a @apidoc[RequestResponseAssociation] set on the request, Apache Pekko HTTP will pass
such association objects on to the response.

In this sample the built-in @scala[`org.apache.pekko.http.scaladsl.model.ResponsePromise`]@java[`org.apache.pekko.http.javadsl.model.ResponseFuture`] `RequestResponseAssociation`  is used to return
a @scala[`Future`]@java[`CompletionStage`] for the response:

Scala
:  @@snip [HttpClientOutgoingConnection.scala](/docs/src/test/scala/docs/http/scaladsl/Http2ClientApp.scala) { #response-future-association }

Java

:  @@snip [HttpClientExampleDocTest.java](/docs/src/test/java/docs/http/javadsl/Http2ClientApp.java) { #response-future-association }

Connection-specific headers set on the model are dropped with a warning when sent over HTTP/2.

The `:authority` pseudo-header carries only the selected host and optional port. [RFC 9113 §8.3.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.3.1)
requires omitting URI userinfo for `http` and `https`. Pekko HTTP applies that rule to every scheme:
requests using other schemes also no longer send URI userinfo in `:authority`. The request URI model is unchanged.

## Per-request results on a direct connection

Use `http2WithResult()` for TLS or `http2WithPriorKnowledgeAndResult()` for cleartext HTTP/2
to correlate responses and the stream failures described below on a multiplexed connection.
Send each request together with a caller-defined context. Each result carries that same context,
even when responses arrive out of order. Scala uses a tuple with a `Try[HttpResponse]` result;
Java uses a `Pair` with an `HttpResponseResult` result.

Admission means the client has opened a stream for the request. Simply submitting a request, or waiting for a
free stream, does not count. Before final response headers, a local or peer stream reset produces a failure with
the original context. An upload-source failure retains the original exception. Informational responses do not
settle the request. While the connection and result outlet remain open, each admitted request that reaches one
of these outcomes or a final response has one result, delivered on demand. Cancelling the outlet stops delivery.

An actual HTTP response, including a non-success status such as `429` or `502`, is still a response result.

A `GOAWAY` from the server does not turn into a synthetic response either. A request that is left without
a response fails with its original context:

 * `GoAwayExcludedStreamException`: the server has not processed the request. Its stream is above the
   `Last-Stream-ID`, or the connection had already pulled the request but had not opened a stream for it. After a
   `GOAWAY` with an error code the reported ID can be too low, so repeat only requests that are safe to repeat.
 * `GoAwayUncertainStreamException`: the stream is within the `Last-Stream-ID`, but the server closed the connection
   before the response could be delivered. The server may have processed the request. The same holds for a request
   without a response after a `GOAWAY` with an error code and the `Last-Stream-ID` 0.

Results for accepted streams are still delivered, as described in
[Peer-initiated connection retirement](#peer-initiated-connection-retirement). Requests that the connection has not
pulled get no result. The result stream completes after the last result. A request source that is not coupled to it is
cancelled shortly afterwards, held back only by `stream-cancellation-delay`.

After a final response, the client does not emit a second result for that request. Read the response entity
separately to observe body completion or failure. A connection-level failure can still fail the flow itself. This
includes a server that closes the connection without a `GOAWAY` while a request has no response.

These methods do not retry requests. A caller that implements retries must decide whether a request can be
safely sent again, including whether its entity can be replayed.

Result flows do not run the legacy client telemetry `BidiFlow`. Existing response-only methods and their
telemetry support are unchanged. See [Result telemetry](#result-telemetry) for opt-in observation.

## Per-request results on a managed connection

Use `managedPersistentHttp2WithResult()` for TLS or `managedPersistentHttp2WithPriorKnowledgeAndResult()`
for cleartext HTTP/2 to keep the same Scala or Java result and context types on a managed connection.
A peer reset before final response headers affects only the matching request; it does not trigger
reconnection or replay. Genuine responses and their entities keep the same contract as on a direct
connection.

If the connection ends, requests already assigned to it that still await their final headers receive a
failure result. The client does not replay those requests. A response already delivered to the caller is
not replaced with a second result. A waiting request keeps the same configured connection attempt budget
and retry backoff until it is first dispatched, including when a connection opens and closes before dispatch.
A server that ends one connection in an orderly way before it takes the waiting request does not use up an attempt.
On exhaustion, the managed flow emits that request's failure result with its original context before failing.
Later requests can use a replacement connection while the managed flow remains open.

When the server retires the connection with a `GOAWAY`, with or without an error code, a request that is assigned to it
and left without a response fails with a `GoAwayExcludedStreamException` or a `GoAwayUncertainStreamException`, as on a
direct connection.
When the connection reaches its maximum age, such a request receives a failure result once no further response can arrive
on it. In both cases responses that still arrive are delivered as results. See
[Peer-initiated connection retirement](#peer-initiated-connection-retirement).

The existing managed response-only methods keep their current outcomes and telemetry support.

## Result telemetry

With no custom telemetry provider, direct and managed result flows work without any additional observation.
A provider configured by `pekko.http.http2-telemetry-class` can additionally implement
`org.apache.pekko.http.telemetry.Http2ClientResultTelemetry`. Configured providers that implement
only the legacy SPI cannot observe result flows: constructing one throws `UnsupportedOperationException`
rather than silently skipping their instrumentation.

The observer receives request metadata before transport admission. When the flow emits a result, the observer
receives either the final response status and protocol or the cause carried by that failure result. It does not
change requests or results, subscribe to request or response entities, or observe individual connection attempts.
Every returned token is released with exactly one terminal callback:
the response or failure callback when the flow emits its result, or `onFailure` with the termination cause
(a `CancellationException` for cancellation or completion without a result) if the flow ends first. A provider
may return a token of its own type for lightweight correlation metadata, or `null` to observe results without a
token. Hooks run synchronously and must not block; the same provider can observe concurrent flows.

## Streams reset by the server before a response

A server can reset a single stream before it sends the final response headers, for example with `REFUSED_STREAM`
when it has reached its limit of concurrent streams. Only that request fails: the connection stays open and other
requests on it are not affected.

`http2()`, `http2WithPriorKnowledge()`, `managedPersistentHttp2()` and `managedPersistentHttp2WithPriorKnowledge()` can
only emit responses, so the client completes the request with a response it generates itself. The response carries the
request's `RequestResponseAssociation` attributes and its status is

* `503 Service Unavailable` if the server reset the stream with `REFUSED_STREAM`. The server has not processed the
  request, so it is safe to send it again.
* `502 Bad Gateway` for any other error code. The server may have processed the request.

Reading the entity of a generated response fails with a `PeerClosedStreamException`, which has the error code. The
entity of a response that the server has sent does not fail in this way unless the stream is reset later. The client
does not retry the request. Use the flows with per-request results described above to get a failure instead of a
generated response.

## Server-wide OPTIONS requests

By default, the HTTP/2 client keeps the existing `/` target for an `OPTIONS` request to an absolute HTTP or HTTPS URI
with no path or query, such as `https://example.com`. Enable server-wide OPTIONS only on connections to peers that
accept the asterisk-form target ([RFC 9113 §8.3.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.3.1)).

With this option enabled, the authority-only `OPTIONS` request uses `*`. An explicit trailing slash still targets
the root resource, and a query component, including an explicitly empty query, is preserved. Other request methods
are unchanged. An explicit `Raw-Request-URI` still takes precedence.

To opt in for one connection, start with an existing `ActorSystem` named `system` (implicit in the Scala example)
and pass the updated client settings to the outgoing connection builder:

**Scala**

```scala
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.settings.ClientConnectionSettings

val defaults = ClientConnectionSettings(system)
val settings = defaults.withHttp2Settings(defaults.http2Settings.withSendAsteriskOptions(true))
val connection = Http().connectionTo("example.com").withClientConnectionSettings(settings).http2()
```

**Java**

```java
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.settings.ClientConnectionSettings;

ClientConnectionSettings defaults = ClientConnectionSettings.create(system);
ClientConnectionSettings settings =
    defaults.withHttp2Settings(defaults.getHttp2Settings().withSendAsteriskOptions(true));
var connection = Http.get(system).connectionTo("example.com")
    .withClientConnectionSettings(settings)
    .http2();
```

The programmatic option affects only the builder it configures. Alternatively, set
`pekko.http.client.http2.send-asterisk-options = on` in the client actor system's configuration to enable it by
default for direct and managed HTTP/2 connections using settings created from that configuration. A framework
that supplies its own client settings must pass the opt-in setting itself.

Neither approach changes HTTP/1.1 or enables server-side handling; the receiving peer must already support
server-wide OPTIONS.
