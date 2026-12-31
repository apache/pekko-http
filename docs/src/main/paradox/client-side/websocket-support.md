<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Client-Side WebSocket Support

Client-side WebSocket support is available through @scala[`Http().singleWebSocketRequest`]@java[`Http.get(system).singleWebSocketRequest`],
@scala[`Http().webSocketClientFlow`]@java[`Http.get(system).webSocketClientFlow`] and @scala[`Http().webSocketClientLayer`]@java[`Http.get(system).webSocketClientLayer`].

A WebSocket consists of two streams of messages, incoming messages (a @apidoc[Sink]) and outgoing messages
(a @apidoc[Source]) where either may be signalled first; or even be the only direction in which messages flow during
the lifetime of the connection. Therefore a WebSocket connection is modelled as either something you connect a
@apidoc[Flow[Message, Message, Mat]] to or a @apidoc[Flow[Message, Message, Mat]] that you connect a @apidoc[Source[Message, Mat]] and
a @apidoc[Sink[Message, Mat]] to.

@@@ note
Client-side [RFC 7692](https://www.rfc-editor.org/rfc/rfc7692.html) `permessage-deflate` is off by
default. Set `pekko.http.client.websocket.compression.enabled = on` to offer it from Scala or Java
clients, or use `WebSocketSettings.withClientCompressionEnabled(true)` and pass the settings to
`ClientConnectionSettings.withWebsocketSettings`. If the peer declines, messages are sent uncompressed. The client accepts the negotiated
context-takeover parameters and can receive valid server streams that use a smaller window. It does
not offer a reduced client window, which the JDK compressor cannot configure. Managed client compression
limits each decompressed incoming message to 256 KiB by default; change this with
`pekko.http.client.websocket.compression.max-allocation` (0 disables the limit). Set
`pekko.http.client.websocket.compression.permessage-deflate.compression-level` (0-9, default 6) to
adjust compression of outgoing messages. In Scala or Java, call
`WebSocketSettings.withClientCompressionSettings(maxAllocation, compressionLevel)` to set both values in code.
Read them back with Scala `clientCompressionMaxAllocation` / `clientCompressionLevel` or Java
`getClientCompressionMaxAllocation()` / `getClientCompressionLevel()`. Pass the updated WebSocket settings
to the existing `ClientConnectionSettings.withWebsocketSettings` method to apply them to a client. This does
not turn on managed compression or change any server setting.

The client compression level applies to outgoing messages on a connection; it does not select which ones to compress.
Only the server API offers a @ref[per-message compression filter](../server-side/websocket-support.md#websocket-compression)
for its outgoing messages.

If `WebSocketRequest.extraHeaders` already offers `permessage-deflate`, Pekko HTTP leaves that offer
unchanged and does not manage compression for that request. This preserves the existing behavior of
caller-supplied extension headers. Omit the manual offer to use built-in compression. The client
rejects a response that selects an extension it did not offer.

Avoid enabling compression for connections that combine confidential and untrusted data.
@@@

The client starts with an [HTTP/1.1 opening handshake](https://www.rfc-editor.org/rfc/rfc6455.html#section-4.1)
containing an `Upgrade` header. The initial response from the server is modeled by @apidoc[WebSocketUpgradeResponse].
The `ws` and `wss` URI syntax is defined in [RFC 6455 section 3](https://www.rfc-editor.org/rfc/rfc6455.html#section-3).
[RFC 8307](https://www.rfc-editor.org/rfc/rfc8307.html#section-1) extends the well-known URI convention to these schemes.

The client API performs the opening handshake when the WebSocket stream is materialized and connects
the message stream once the upgrade succeeds.

If the client receives an HTTP response that does not establish a valid WebSocket upgrade, the result is
@scala[@scaladoc[InvalidUpgradeResponse](org.apache.pekko.http.scaladsl.model.ws.InvalidUpgradeResponse)]@java[a @javadoc[WebSocketUpgradeResponse](org.apache.pekko.http.javadsl.model.ws.WebSocketUpgradeResponse) whose `isValid()` returns `false`].
This includes both a `404 Not Found` response and a `101 Switching Protocols` response that fails handshake validation.
Use @scala[`WebSocketUpgradeResponse.response`]@java[`WebSocketUpgradeResponse.response()`] to inspect the status and
parsed headers. The response entity is empty even if the server sent a body.

If the connection closes or fails before a complete upgrade response arrives, the upgrade result fails with
@scala[@scaladoc[WebSocketUpgradeConnectionException](org.apache.pekko.http.scaladsl.model.ws.WebSocketUpgradeConnectionException)]@java[@javadoc[WebSocketUpgradeConnectionException](org.apache.pekko.http.scaladsl.model.ws.WebSocketUpgradeConnectionException)].
A transport failure is available as the exception's cause.

@@@ note
Make sure to read and understand the section about [Half-Closed WebSockets](#half-closed-client-websockets) as the behavior
when using WebSockets for one-way communication may not be what you would expect.
@@@

## Opening handshake headers

Use @scala[`WebSocketRequest.extraHeaders`]@java[`WebSocketRequest.addHeader`] to add application headers such as
`Authorization` or `Origin`. Pekko HTTP generates `Sec-WebSocket-Key` and `Sec-WebSocket-Version` for the opening
handshake; caller-supplied headers with either of these names are not sent, regardless of name casing.

Pekko HTTP also checks the `Sec-WebSocket-Accept` header of the upgrade response against the generated key, and offers
compression in a `Sec-WebSocket-Extensions` header if client compression is enabled. The types of these four headers are
internal; there is no public type for them in the Scala or the Java DSL. To offer an extension manually (see the note on
compression at the top of this page), use a @apidoc[RawHeader]. To read one of the headers from the upgrade response,
look it up by name, for example with
@scala[`upgradeResponse.response.header("Sec-WebSocket-Extensions")`]@java[`upgradeResponse.response().getHeader("Sec-WebSocket-Extensions")`].

Use @scala[`WebSocketRequest.subprotocol`]@java[`WebSocketRequest.requestSubprotocol`] to require the server to
select one of the explicitly requested subprotocols. Additional `Sec-WebSocket-Protocol` fields that can be
rendered in requests are still sent, but a choice offered only in those fields does not satisfy the requirement.

To offer optional alternatives, leave the explicit requirement unset and put all choices in additional
`Sec-WebSocket-Protocol` request fields. Use valid comma-separated lists of subprotocol names for raw header
values (see [RFC 6455 section 4.1](https://www.rfc-editor.org/rfc/rfc6455.html#section-4.1)). Pekko HTTP counts
only offers from fields that are sent and parse as valid lists. The server can select one of those case-sensitive
offers or select none. If the client rejects the server's subprotocol choice, the error lists the recognized
offers, not the raw request header values.

The server selects a subprotocol with one `Sec-WebSocket-Protocol` response field that names one subprotocol. The
client rejects an upgrade response that has more than one `Sec-WebSocket-Protocol` field, or one field that lists
more than one subprotocol, even if all of them were offered.

## Opening handshake timeout

Set `pekko.http.client.websocket.opening-timeout` to bound how long the client waits for a complete upgrade
response after the WebSocket layer hands the opening request downstream, not after the request is written to
the socket. It must be a positive duration of at most one hour,
or `infinite` (the default) to leave the wait unbounded. If the deadline is exceeded, the upgrade result and
the WebSocket stream fail with a `java.util.concurrent.TimeoutException`. If the client parses a response before the
deadline but cannot accept it as a WebSocket upgrade, the status and parsed headers are still available through the
upgrade result's @scala[`response`]@java[`response()`].

If the opening handshake is cancelled or its stream stops before completion, the upgrade result fails even
when the timeout is disabled.

The deadline may overlap transport setup, but does not replace the TCP connection or TLS timeouts. It stops
on a successful upgrade and is independent of idle timeouts and the WebSocket close handshake. It can also be
configured through `ClientConnectionSettings` and `WebSocketSettings.withOpeningTimeout`.

## Message

Messages sent and received over a WebSocket can be either @apidoc[TextMessage] s or @apidoc[BinaryMessage] s. Each can
be `Strict` (all data is already available) or `Streamed`. These types describe how the application accesses the payload.
On the wire, a message can span multiple frames as described in [RFC 6455 section 5.4](https://www.rfc-editor.org/rfc/rfc6455.html#section-5.4).

The strict text is available from @scala[`TextMessage.Strict`]@java[`TextMessage.getStrictText`] and strict binary data from
@scala[`BinaryMessage.Strict`]@java[`BinaryMessage.getStrictData`].

For streamed messages @scala[`BinaryMessage.Streamed`]@java[`BinaryMessage.getStreamedData`] and @scala[`TextMessage.Streamed`]@java[`TextMessage.getStreamedText`] will be used.
In these cases the data is provided as a @apidoc[Source[ByteString, \_]] for binary and @apidoc[Source[String, \_]] for text messages.

The data of each incoming message has to be consumed to make place for new messages. If the source of a streamed
message is not run, the messages that follow it are not delivered. To ignore a message, drain its data, for example
with @scala[`Sink.ignore`]@java[`Sink.ignore()`].

## singleWebSocketRequest

`singleWebSocketRequest` takes a @apidoc[WebSocketRequest] and a flow it will connect to the source and
sink of the WebSocket connection. It will trigger the request right away and returns a tuple containing the
@scala[`Future[WebSocketUpgradeResponse]`]@java[`CompletionStage<WebSocketUpgradeResponse>`] and the materialized value from the flow passed to the method.

The future will succeed when the WebSocket connection has been established or the server returned a regular
HTTP response, or fail if the connection fails with an exception.

Simple example sending a message and printing any incoming message:

Scala
:   @@snip [WebSocketClientExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/SingleWebSocketRequest.scala)

Java
:   @@snip [WebSocketClientExampleTest.java](/docs/src/test/java/docs/http/javadsl/WebSocketClientExampleTest.java) { #single-WebSocket-request }

The websocket request may also include additional headers, like in this example, HTTP Basic Auth:

Scala
:   @@snip [WebSocketClientExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/WebSocketClientExampleSpec.scala) { #authorized-single-WebSocket-request }

Java
:   @@snip [WebSocketClientExampleTest.java](/docs/src/test/java/docs/http/javadsl/WebSocketClientExampleTest.java) { #authorized-single-WebSocket-request }

## webSocketClientFlow

`webSocketClientFlow` takes a request, and returns a @scala[@apidoc[Flow[Message, Message, Future[WebSocketUpgradeResponse]]]]@java[@apidoc[Flow[Message, Message, CompletionStage[WebSocketUpgradeResponse]]]].

The future that is materialized from the flow will succeed when the WebSocket connection has been established or
the server returned a regular HTTP response, or fail if the connection fails with an exception.

@@@ note
The @apidoc[Flow] that is returned by this method can only be materialized once. For each request a new
flow must be acquired by calling the method again.
@@@

Simple example sending a message and printing any incoming message:

Scala
:   @@snip [WebSocketClientFlow.scala](/docs/src/test/scala/docs/http/scaladsl/WebSocketClientFlow.scala)

Java
:   @@snip [WebSocketClientExampleTest.java](/docs/src/test/java/docs/http/javadsl/WebSocketClientExampleTest.java) { #WebSocket-client-flow }

## Choosing a client completion Close

By default a client that initiates a Close after its outgoing message stream completes normally sends
status 1000 (normal closure) with no reason. To choose a different status and optional reason, use
`withClientCompletionClose` on that connection's `WebSocketSettings`.

Scala
:   ```scala
    val connection = ClientConnectionSettings(system)
    val websocket = connection.websocketSettings.withClientCompletionClose(1001, "leaving")
    val settings = connection.withWebsocketSettings(websocket)
    Http().webSocketClientFlow(request, settings = settings)
    ```

Java
:   ```java
    ClientConnectionSettings connection = ClientConnectionSettings.create(system);
    ClientConnectionSettings settings = connection.withWebsocketSettings(
        connection.getWebsocketSettings().withClientCompletionClose(1001, "leaving"));
    Http.get(system).webSocketClientLayer(request, settings);
    ```

Pass the settings to the existing `webSocketClientFlow`, `singleWebSocketRequest`, or
`webSocketClientLayer` methods. The option applies to the native connection, not the application handler.
Use an empty string for no reason. The reason must fit in 123 UTF-8 bytes. Use
`withoutClientCompletionClose()` to restore the default. Peer-initiated Close replies, failures
and the close-handshake timeout are unchanged.
See [RFC 6455 §5.5.1](https://www.rfc-editor.org/rfc/rfc6455.html#section-5.5.1).

## Controlling a client session

The optional `webSocketClientSessionFlow` emits the usual inbound messages and accepts
`WebSocketCommand.message` and `WebSocketCommand.close` on its outbound input. Use it when an application
chooses a Close status and reason during the session rather than when building its connection settings.
A Close command follows any earlier messages on the same stream, including all parts of an earlier streamed
message. It ends application sending; later commands are not sent. If the command stream completes without
a Close command, ordinary completion settings still apply. Use `WebSocketCommand.close()` to explicitly
send a Close without a code or reason. While gracefully waiting for the peer's Close, the client
replies to incoming Ping frames with Pong within the existing close timeout. Sending a Pong
does not extend that timeout.

The materialized session exposes the HTTP upgrade result separately from the first valid Close received
from the peer. An absent peer result means that no valid Close was observed before the receiving side
terminated. A Close with no status code is still an observed Close. The protocol-failure shutdown
path does not report a peer Close. This is not a transport-termination signal and does not turn a
normal message-stream completion into an exception.

## webSocketClientLayer

Just like the @ref[Stand-Alone HTTP Layer Usage](connection-level.md#http-client-layer) for regular HTTP requests, the WebSocket layer can be used fully detached from the
underlying TCP interface. The same scenarios as described for regular HTTP requests apply here.

The returned layer forms a @scala[@apidoc[BidiFlow[Message, SslTlsOutbound, SslTlsInbound, Message, Future[WebSocketUpgradeResponse]]]]@java[@apidoc[BidiFlow[Message, SslTlsOutbound, SslTlsInbound, Message, CompletionStage[WebSocketUpgradeResponse]]]].

<a id="half-closed-client-websockets"></a>
## Half-Closed WebSockets

The Apache Pekko HTTP WebSocket API does not support half-closed connections which means that if either stream completes the
entire connection is closed. After sending its Close frame, the client waits for the closing handshake and for
the peer to close the underlying connection, up to `pekko.http.client.websocket.close-timeout` (3 seconds by
default). The scheduler can make the observed wait slightly longer.
This may lead to unexpected behavior, for example if we are trying to only consume messages coming from the server,
like this:

Scala
:   @@snip [WebSocketClientExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/WebSocketClientExampleSpec.scala) { #half-closed-WebSocket-closing-example }

Java
:   @@snip [WebSocketClientExampleTest.java](/docs/src/test/java/docs/http/javadsl/WebSocketClientExampleTest.java) { #half-closed-WebSocket-closing }

This will in fact quickly close the connection because of the @scala[`Source.empty`]@java[`Source.empty()`] being completed immediately when the
stream is materialized. To solve this you can make sure to not complete the outgoing source by using for example
@scala[`Source.maybe`]@java[`Source.maybe()`] like this:

Scala
:   @@snip [WebSocketClientExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/WebSocketClientExampleSpec.scala) { #half-closed-WebSocket-working-example }

Java
:   @@snip [WebSocketClientExampleTest.java](/docs/src/test/java/docs/http/javadsl/WebSocketClientExampleTest.java) { #half-closed-WebSocket-working }

This will keep the outgoing source from completing, but without emitting any elements until the @scala[`Promise`]@java[`CompletableFuture`] is manually
completed which makes the @apidoc[Source] complete and the connection to close.

The same problem holds true if emitting a finite number of elements, as soon as the last element is reached the @apidoc[Source]
will close and cause the connection to close. To avoid that you can concatenate @scala[`Source.maybe`]@java[`Source.maybe()`] to the finite stream:

Scala
:   @@snip [WebSocketClientExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/WebSocketClientExampleSpec.scala) { #half-closed-WebSocket-finite-working-example }

Java
:   @@snip [WebSocketClientExampleTest.java](/docs/src/test/java/docs/http/javadsl/WebSocketClientExampleTest.java) { #half-closed-WebSocket-finite }

Scenarios that exist with the two streams in a WebSocket and possible ways to deal with it:

|Scenario                              | Possible solution                                                                                                    |
|--------------------------------------|----------------------------------------------------------------------------------------------------------------------|
|Two-way communication                 | `Flow.fromSinkAndSource`, or `Flow.map` for a request-response protocol                                              |
|Infinite incoming stream, no outgoing | @scala[`Flow.fromSinkAndSource(someSink, Source.maybe)`]@java[`Flow.fromSinkAndSource(someSink, Source.maybe())`]    |
|Infinite outgoing stream, no incoming | @scala[`Flow.fromSinkAndSource(Sink.ignore, yourSource)`]@java[`Flow.fromSinkAndSource(Sink.ignore(), yourSource)`]|

<a id="keep-alive-ping"></a>

## Automatic keep-alive Ping support

Similar to the @ref[server-side kee-alive Ping support](../server-side/websocket-support.md#keep-alive-ping),
it is possible to configure the client-side to perform automatic keep-alive using Ping (or Pong) frames.

This is supported in a transparent way via configuration by setting the: 
`pekko.http.client.websocket.periodic-keep-alive-max-idle = 1 second` to a specified max idle timeout. The keep-alive triggers
when no other messages are in-flight during the such configured period. Apache Pekko HTTP will then automatically send
a [`Ping` frame](https://www.rfc-editor.org/rfc/rfc6455.html#section-5.5.2) for each of such idle intervals.

By default, the automatic keep-alive feature is disabled.

### Custom keep-alive data payloads

By default, pings do not carry any payload, as it is often enough to simply push *any* frame over the connection
to ensure the connection stays healthy (or detect if it was severed), however you may configure them to carry a custom 
payload, to do this you can provide a function that will be asked to emit the payload for each of the ping messages generated:

Scala
:  @@snip [WebSocketExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/WebSocketExampleSpec.scala) { #websocket-client-ping-payload }

Java
:  @@snip [WebSocketCoreExample.java](/docs/src/test/java/docs/http/javadsl/server/WebSocketCoreExample.java) { #websocket-client-ping-payload }

The payload must be at most 125 bytes, which is the [payload limit of control frames](https://www.rfc-editor.org/rfc/rfc6455.html#section-5.5).
If the function returns a longer payload, the frame is not sent and the WebSocket stream is failed with an `IllegalArgumentException`.

### Uni-directional Pong keep-alive


While the connection is open, Pekko HTTP replies to a `Ping` with a `Pong` carrying the same payload.
The keep-alive mechanism can instead send [unsolicited `Pong` frames](https://www.rfc-editor.org/rfc/rfc6455.html#section-5.5.3)
as a one-way heartbeat. The receiving peer is not expected to reply. Configure this mode by setting:
`pekko.http.client.websocket.periodic-keep-alive-mode = pong`.

## Idle timeouts

A WebSocket connection whose network path is lost (for example a server that disappears without closing the TCP connection)
may otherwise go unnoticed for a long time. To detect this, the client flow can be failed with a
`org.apache.pekko.http.scaladsl.model.ws.WebSocketIdleTimeoutException` when no frame is received or sent within a configured time:

```
pekko.http.client.websocket.receive-idle-timeout = 30 seconds
pekko.http.client.websocket.send-idle-timeout = 30 seconds
```

All frames count as activity, including Ping and Pong control frames. Combining `receive-idle-timeout` with the
@ref[automatic keep-alive](#keep-alive-ping) in `ping` mode, using a `periodic-keep-alive-max-idle` shorter than the
`receive-idle-timeout`, therefore detects a lost connection even when no messages are exchanged, as long as the
server replies to Ping frames.

Both timeouts are `infinite` (disabled) by default. They can also be set programmatically with
`withReceiveIdleTimeout` and `withSendIdleTimeout` on the @apidoc[WebSocketSettings].
