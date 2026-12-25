<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Server-Side HTTP/2

## Enable HTTP/2 support

HTTP/2 is enabled through configuration:

```
pekko.http.server.enable-http2 = on
```

Since Pekko HTTP 2.0.0, this defaults to `on`.

## Requests using `Expect: 100-continue`

For an HTTP/2 request with a body and `Expect: 100-continue`, the server can send an interim
`100 Continue` after accepting the request headers, before the application pulls the request entity.
This lets a client start sending the body even when the server is configured to collect a small
entity before dispatching the request. Unlike HTTP/1.1, the application can send its final response
without reading the entity and the client may already have received the interim response.

## Informational (1xx) responses from a handler

The response that a request handler returns is the final response of its HTTP/2 stream. An informational (1xx)
status such as `103 Early Hints` is interim and cannot be the final response
([RFC 9110, Section 15.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-15.2)), and a handler cannot return
a second response for the same request. If a handler completes an HTTP/2 request with a 1xx response, the server
logs an error and sends `500 Internal Server Error` instead.

## Representation length in HEAD responses

A `HEAD` response has no body. Its `Content-Length`, when present, describes the representation that a `GET`
would return ([RFC 9110, Section 8.6](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.6)).
As with HTTP/1.1, Pekko HTTP omits a synthesized zero `Content-Length` for `HEAD`, even if the empty entity has a
content type. A positive representation length is still sent when the response status permits it.

## Use `newServerAt(...).bind()` and HTTPS

HTTP/2 is primarily used over a secure HTTPS connection which takes care of protocol negotiation and falling back to HTTP/1.1 over TLS when the client does not support HTTP/2.
See the @ref[HTTPS section](server-https-support.md) for how to set up HTTPS.

You can use @scala[@scaladoc[Http().newServerAt(...).bind()](org.apache.pekko.http.scaladsl.ServerBuilder)]@java[@javadoc[Http().get(system).newServerAt(...).bind()](org.apache.pekko.http.javadsl.ServerBuilder)] as long as you followed the above steps:

Scala
:   @@snip[Http2Spec.scala](/docs/src/test/scala/docs/http/scaladsl/Http2Spec.scala) { #bindAndHandleSecure }

Java
:   @@snip[Http2Test.java](/docs/src/test/java/docs/http/javadsl/Http2Test.java) { #bindAndHandleSecure }

Note that currently only `newServerAt(...).bind` and `newServerAt(...).bindSync`
support HTTP/2 but not `bindFlow` or `connectionSource(): Source`.
The server-side APIs do not expose a way for applications to initiate HTTP/2 server push.

HTTP/2 over TLS uses [Application-Layer Protocol Negotiation (ALPN)](https://www.rfc-editor.org/rfc/rfc7301.html)
to negotiate whether both client and server support HTTP/2. ALPN support is included in the Java versions supported by
Apache Pekko HTTP and does not require a separate provider or boot classpath configuration.

### HTTP/2 without HTTPS

HTTP/2 without TLS should only be used on a trusted network or when TLS is terminated by a trusted proxy. Most public
clients use HTTP/2 over TLS.

Apache Pekko HTTP supports starting a cleartext HTTP/2 connection with
[Prior Knowledge](https://www.rfc-editor.org/rfc/rfc9113.html#section-3.3). For compatibility with older clients, it
also supports the legacy HTTP/1.1 `h2c` Upgrade mechanism defined in the obsolete
[RFC 7540, Section 3.2](https://www.rfc-editor.org/rfc/rfc7540.html#section-3.2).

Both approaches are supported transparently on the same port and are automatically enabled when HTTP/2 is enabled:

Scala
:   @@snip[Http2Spec.scala](/docs/src/test/scala/docs/http/scaladsl/Http2Spec.scala) { #bindAndHandlePlain }

Java
:   @@snip[Http2Test.java](/docs/src/test/java/docs/http/javadsl/Http2Test.java) { #bindAndHandlePlain }

#### h2c Upgrade

@@@ warning

The HTTP/1.1 Upgrade mechanism and the `h2c` upgrade token are obsolete in
[RFC 9113](https://www.rfc-editor.org/rfc/rfc9113.html#section-11.2). Use this mode only when compatibility with an
older client requires it. New cleartext HTTP/2 clients should use Prior Knowledge.

@@@

The legacy Upgrade mechanism allows HTTP/1.1 and HTTP/2 clients to connect to the same port without knowing beforehand
which protocol the server supports.

The disadvantage is that relatively few clients support switching to HTTP/2
in this way. Additionally, a request that has a body is never upgraded: the
server ignores the `Upgrade` header field and handles it as a regular HTTP/1.1
request. A client therefore has to start with a request without a body (for
example, an empty `OPTIONS` request) to switch to HTTP/2 before sending a
request with a body, at the cost of a roundtrip.

A request is not upgraded either, and is handled as a regular HTTP/1.1 request,
unless it has exactly one `HTTP2-Settings` header field that can be decoded and
whose settings have valid values
([RFC 9113, Section 6.5.2](https://www.rfc-editor.org/rfc/rfc9113.html#section-6.5.2)),
for example a `SETTINGS_MAX_FRAME_SIZE` between 16384 and 16777215.

The same applies to a request whose `Connection` header fields do not list both
the `Upgrade` and the `HTTP2-Settings` connection option, which
[RFC 7540, Section 3.2.1](https://www.rfc-editor.org/rfc/rfc7540.html#section-3.2.1)
requires the client to send: it is handled as a regular HTTP/1.1 request.
A request that lists the `close` connection option is not upgraded either, since
the connection is closed after its response.

#### Cleartext HTTP/2 with Prior Knowledge

The other option is to connect and start communicating in HTTP/2 immediately.
The downside of this approach is the client must know beforehand that the
server supports HTTP/2.
For this reason the approach is known as HTTP/2 with
[Prior Knowledge](https://www.rfc-editor.org/rfc/rfc9113.html#section-3.3).

For the optional response compression policy, see
@ref[HPACK dynamic table insertion](../client-side/http2.md#hpack-dynamic-table-insertion).

## Malformed requests

A request that is malformed, for example because a header field value contains a character that is not allowed,
because it has more than one `content-length` header or because it has a `Keep-Alive`, `Proxy-Connection` or
`Upgrade` header, is answered with a `400 Bad Request` response on its stream.
The connection and its other streams are not affected. If the client has not finished sending the request by the time
that response has been sent, the server then resets the stream with an `RST_STREAM` frame of type `PROTOCOL_ERROR`, as
described in [RFC 9113 section 8.1.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.1.1), so that the client
stops sending the rest of the request. Request data that was received but not read is discarded in either case, and
it no longer counts against the connection-level flow-control window.

## Request methods

An otherwise valid request whose method is neither built in nor registered in the server's parser settings
receives `501 Not Implemented`, as described in [RFC 9110 §9.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-9.1).
The server does not dispatch this request to the application. It discards the request body without waiting for
a streamed upload to finish before sending the response.

Built-in and registered methods still have to pass HTTP/2 request parsing and request-target validation
before the request reaches the application. If the selected resource does not support a recognized method,
the default routing rejection handler can return `405 Method Not Allowed` with an `Allow` header.

`CONNECT` requests are not supported. As over HTTP/1.1, the server answers them with `400 Bad Request` and does not
dispatch them to the application. An extended `CONNECT` request, which has a `:protocol` pseudo-header, still closes the
connection. The server does not announce support for it, so clients should not send one.

## Requests with both `:authority` and `Host`

The URI of an HTTP/2 request is built from the `:authority` pseudo-header. If a request has both a non-empty
`:authority` and a `Host` header, the two are compared before the request is dispatched, and the request is rejected
with a `400 Bad Request` response if the `Host` header names a different host or port, as recommended by
[RFC 9113 section 8.3.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.3.1). Host names are compared ignoring
case, IP addresses by value, and an empty port (as in `example.com:`) or a port equal to the default port of the scheme
is the same as no port. A `Host` header whose value cannot be parsed is rejected as well. A `Host` header
that passes the comparison remains available to the application in the request headers as a modeled `Host` header;
it is not replaced with the value of `:authority`.
A request with an empty `:authority` is not compared.

This can affect clients that worked before. The Pekko HTTP client, for example, takes `:authority` from an absolute
request URI and sends an explicit `Host` header unchanged next to it, so a request whose explicit `Host` header names
a different host or port than its URI is now rejected.

## Requests without `:authority`

A request conveys its authority either in `:authority` or in a `Host` header
([RFC 9110 section 7.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-7.2)); a request that an intermediary
translated from HTTP/1.1 may only have the `Host` header. For a request without `:authority`, the URI is built from the
`Host` header, which also stays in the request headers. A `Host` value that is not a host with an optional port, or
several `Host` headers that name different hosts or ports, are rejected with a `400 Bad Request` response.

A request that has neither `:authority` nor a non-empty `Host` header is dispatched with an empty URI authority.

## Flow-control window updates

Changes to a peer's `SETTINGS_INITIAL_WINDOW_SIZE` apply to existing HTTP/2 streams, including decreases.
If a decrease leaves a stream's send window negative, no DATA payload is sent until subsequent window updates
restore a positive window. A settings change that makes any stream window exceed `2^31 - 1` closes the
connection with `FLOW_CONTROL_ERROR`, as required by [RFC 9113 section 6.9.2](https://www.rfc-editor.org/rfc/rfc9113.html#section-6.9.2).
An overflow caused by a stream-specific `WINDOW_UPDATE` still affects only that stream. These rules also
apply to the HTTP/2 client and do not change HTTP/1.1 fallback behavior.

On receive, both the application data and any padding in a DATA frame count toward its HTTP/2 flow-control
windows. Padding and its length field are discarded before delivering the entity and do not count toward
the HTTP Content-Length. See [RFC 9113 §6.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-6.1).

Discarding padding can cause Pekko HTTP to check for a window update before the application consumes any entity
bytes. Connection and stream updates use their respective configured buffer sizes as targets. The existing policy
replenishes credit only when outstanding credit plus buffered entity bytes is below half the target. When it does,
it raises that sum to the target rather than refunding the exact number of discarded padding bytes.

DATA frames that arrive for a stream that is already closed, for example because the request entity was cancelled
and the stream reset while the peer was still sending, are discarded. Their full size, padding included, still counts
once toward the connection-level flow-control window, as described in
[RFC 9113 §5.1](https://www.rfc-editor.org/rfc/rfc9113.html#section-5.1). No entity bytes are retained and no
stream-level credit is granted for the closed stream; the connection-level policy above decides when to send a
connection `WINDOW_UPDATE`. If such a frame exceeds the remaining connection window, the connection is closed with
`FLOW_CONTROL_ERROR`, just as for an open stream. This applies to the HTTP/2 client as well.

The same accounting applies to DATA for a stream the server refused with `REFUSED_STREAM` during a graceful shutdown,
so a refused upload does not use up the connection window that the requests still in flight depend on.

## Limiting the lifetime of connections

Long-lived HTTP/2 connections, for example those used by gRPC, can lead to an uneven load distribution across
server instances: clients stay connected to the instances they found at connect time, and instances added later
(after a scale-out or a rolling deploy) receive no share of the existing traffic.

To rebalance connections regularly, set a maximum connection age:

```
pekko.http.server.http2.max-connection-age = 120s
```

When the age of a connection exceeds the configured value, the server sends a GOAWAY frame, lets requests that
are already in flight complete, and then closes the connection. By default, streams above the announced GOAWAY
boundary are refused, allowing clients such as grpc-java to retry those requests on a new connection.

The setting applies to HTTP/2 connections only: HTTP/1.1 connections accepted on the same port are not
age-limited.

If the connection is already being terminated when its age expires, for example because the server binding is
being terminated, the expiry has no effect and the termination in progress keeps its own deadline. Conversely,
terminating the server binding with an earlier deadline shortens a drain that the age started.

Requests that are still in flight when the age expires are given a grace period to complete, after which the
connection is closed even if they have not completed:

```
pekko.http.server.http2.max-connection-age-grace = 30s
```

The default grace period is 30 seconds. Set it to `infinite` to wait for all requests in flight to complete,
however long they take.

A jitter is applied to the configured value for each connection (by default +/- 10%, configurable via
`pekko.http.server.http2.max-connection-age-jitter`), so that connections that were opened together are not
all closed at the same time.

If a client sends an HTTP/2 `GOAWAY` while the server is not already draining, the server starts a drain
and sends its own `GOAWAY` with the highest incoming client stream ID recorded by that connection. This is an
upper bound on the streams the server might have processed, not confirmation of application acceptance.
Requests already accepted can finish their uploads and receive their complete responses before the connection closes.
This drain has no time limit of its own. If `max-connection-age` is configured, the age and its grace period still
apply to the connection, as does the deadline when the server binding is terminated.
A client `GOAWAY` received during a drain neither triggers another `GOAWAY` nor restarts the drain.

### Giving in-flight requests time to arrive

By default, graceful shutdown sends a single GOAWAY that sets the final stream boundary. During a rolling
shutdown, this can make a client retry a request it sent before seeing the GOAWAY if the server hasn't
received the request yet.
To give in-flight requests a chance to reach the server before it sets the boundary, enable two-phase
graceful shutdown for binding termination and maximum connection age:

```
pekko.http.server.http2.graceful-shutdown-advisory-timeout = 1s
```

The timeout can also be set programmatically on the HTTP/2 server settings:

@scala[`settings.withHttp2Settings(settings.http2Settings.withGracefulShutdownAdvisoryTimeout(1.second))`]
@java[`settings.withHttp2Settings(settings.getHttp2Settings().withGracefulShutdownAdvisoryTimeout(Duration.ofSeconds(1)))`]

The server sends an advisory GOAWAY with the maximum stream ID and `NO_ERROR`, followed by a PING.
Once the acknowledgment arrives, the server sends the final GOAWAY with the last stream ID it may have
processed, as described in [RFC 9113 §6.8](https://www.rfc-editor.org/rfc/rfc9113.html#section-6.8).
It continues draining accepted streams but refuses streams above that final boundary.

The timeout covers sending the PING and waiting for its acknowledgment together. If it expires, the server
fixes the boundary without waiting for an acknowledgment. If the hard termination deadline would expire
before or at the end of the advisory, the server fixes the boundary immediately so it can drain within the
remaining time. The hard deadline still wins if the transport cannot write the final GOAWAY in time.
A drain that a client `GOAWAY` starts doesn't use the advisory, because all requests that the client sent
before its `GOAWAY` have already arrived.
With this option enabled, a connection-error GOAWAY sent before or during graceful shutdown also
reports the last admitted stream ID rather than the advisory maximum before closing the connection, so
the peer never receives a narrower retry boundary than what the server could have admitted.

The advisory timeout must be finite and non-negative, unlike `max-connection-age-grace`, which also accepts
`infinite`. Set the advisory timeout to `0s` (the default) to keep single-phase shutdown. This setting applies
only to HTTP/2.

## Trailing headers

Like [HTTP/1.1 chunked transfer coding](https://www.rfc-editor.org/rfc/rfc9112.html#section-7.1.2),
[HTTP/2](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.1) can carry trailing fields after the message content.
HTTP/2 sends trailers in a separate field block, not with `Transfer-Encoding: chunked`.

Apache Pekko HTTP currently doesn't expose the trailing headers of the request. For the response, you can either
model the trailing headers as the @scala[@scaladoc[HttpEntity.LastChunk](org.apache.pekko.http.scaladsl.model.HttpEntity.LastChunk)]@java[last chunk]
of a @scala[@scaladoc[HttpEntity.Chunked](org.apache.pekko.http.scaladsl.model.HttpEntity.Chunked)]@java[chunked] response entity, or use the
@apidoc[trailer](AttributeKeys$) attribute:

Scala
:   @@snip[Http2Spec.scala](/docs/src/test/scala/docs/http/scaladsl/Http2Spec.scala) { #trailingHeaders }

Java
:   @@snip[Http2Test.java](/docs/src/test/java/docs/http/javadsl/Http2Test.java) { #trailingHeaders }

For a response that permits content, the attribute also works with an empty entity: the server sends the
trailers directly after the initial headers, without a DATA frame. Responses to HEAD requests still end
with their initial headers.

Pekko HTTP renders outgoing HTTP/2 trailer field names in lowercase, as required by
[RFC 9113, Section 8.2](https://www.rfc-editor.org/rfc/rfc9113.html#section-8.2). Field values are unchanged.
Fields that are not allowed in a trailer section, such as `Content-Length` or `Host`, are not sent; see
@ref[HttpEntity.Chunked](../common/http-model.md#httpentity).

Having both a `trailingHeaders` attribute and a `LastChunk` element is not supported.

## Testing with cURL

At this point you should be able to connect, but HTTP/2 may still not be available.

You'll need a recent version of [cURL](https://curl.haxx.se/) compiled with HTTP/2 support (for OSX see [this article](https://simonecarletti.com/blog/2016/01/http2-curl-macosx/)). You can check whether your version supports HTTP2 with `curl  --version`, look for the nghttp2 extension and the HTTP2 feature:

```
curl 7.52.1 (x86_64-pc-linux-gnu) libcurl/7.52.1 OpenSSL/1.0.2l zlib/1.2.8 libidn2/0.16 libpsl/0.17.0 (+libidn2/0.16) libssh2/1.8.0 nghttp2/1.23.1 librtmp/2.3
Protocols: dict file ftp ftps gopher http https imap imaps ldap ldaps pop3 pop3s rtmp rtsp scp sftp smb smbs smtp smtps telnet tftp
Features: AsynchDNS IDN IPv6 Largefile GSS-API Kerberos SPNEGO NTLM NTLM_WB SSL libz TLS-SRP HTTP2 UnixSockets HTTPS-proxy PSL
```

When you connect to your service you may now see something like:

```
$ curl -k -v https://localhost:8443
(...)
* ALPN, offering h2
* ALPN, offering http/1.1
(...)
* ALPN, server accepted to use h2
(...)
> GET / HTTP/1.1
(...)
< HTTP/2 200
(...)
```

If your curl output looks like above, you have successfully configured HTTP/2.

Connection-specific headers set on the model are dropped with a warning when sent over HTTP/2.
