<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Server WebSocket Support

WebSocket is a protocol that provides a bi-directional channel between browser and webserver usually run over an
upgraded HTTP(S) connection. Data is exchanged in messages whereby a message can either be binary data or Unicode text.

Apache Pekko HTTP provides a stream-based implementation of the WebSocket protocol that hides the low-level details of the
underlying binary framing wire-protocol and provides a simple API to implement services using WebSocket.
This guide describes the [HTTP/1.1 opening handshake](https://www.rfc-editor.org/rfc/rfc6455.html#section-4.2).
See @ref[WebSockets over HTTP/2](#websocket-http2) for what is different with HTTP/2.

## Model

The basic unit of data exchange in the WebSocket protocol is a message. A message can either be binary message,
i.e. a sequence of octets or a text message, i.e. a sequence of Unicode code points.

In the data model the two kinds of messages, binary and text messages, are represented by the two classes
@apidoc[BinaryMessage] and @apidoc[TextMessage] deriving from a common superclass
@scala[@scaladoc[Message](org.apache.pekko.http.scaladsl.model.ws.Message)]@java[@javadoc[Message](org.apache.pekko.http.javadsl.model.ws.Message)].
@scala[The subclasses @apidoc[BinaryMessage] and @apidoc[TextMessage] contain methods to access the data.]
@java[The superclass @javadoc[Message](org.apache.pekko.http.javadsl.model.ws.Message)]
contains `isText` and `isBinary` methods to distinguish a message and `asBinaryMessage` and `asTextMessage` methods to cast a message.]
Take the API of @apidoc[TextMessage] as an example (@apidoc[BinaryMessage] is very similar with `String` replaced by @apidoc[org.apache.pekko.util.ByteString]):

Scala
:  @@snip [Message.scala](/http-core/src/main/scala/org/apache/pekko/http/scaladsl/model/ws/Message.scala) { #message-model }

Java
:  @@snip [Message.scala](/http-core/src/main/scala/org/apache/pekko/http/javadsl/model/ws/Message.scala) { #message-model }

The data of a message is provided as a stream because WebSocket messages do not have a predefined size and could
(in theory) be infinitely long. However, only one message can be open per direction of the WebSocket connection,
so that many application level protocols will want to make use of the delineation into (small) messages to transport
single application-level data units like "one event" or "one chat message".

Many messages are small enough to be sent or received in one go. As an opportunity for optimization, the model provides
the notion of a "strict" message to represent cases where a whole message was received in one go.
@scala[Strict messages are represented with the `Strict` subclass for each kind of message which contains data as a strict, i.e. non-streamed, @apidoc[org.apache.pekko.util.ByteString] or `String`.]
@java[If `TextMessage.isStrict` returns true, the complete data is already available and can be accessed with `TextMessage.getStrictText` (analogously for @apidoc[BinaryMessage]).]

When receiving data from the network connection the WebSocket implementation tries to create a strict message whenever
possible, i.e. when the complete data was received in one chunk. However, the actual chunking of messages over a network
connection and through the various streaming abstraction layers is not deterministic from the perspective of the
application. Therefore, application code must be able to handle both streamed and strict messages and not expect
certain messages to be strict. (Particularly, note that tests against `localhost` will behave differently than tests
against remote peers where data is received over a physical network connection.)

For sending data, you can use @scala[`TextMessage.apply(text: String)`]@java[`TextMessage.create(String)`] to create a strict message if the
complete message has already been assembled. Otherwise, use @scala[`TextMessage.apply(textStream: Source[String, \_])`]@java[`TextMessage.create(Source<String, ?>)`]
to create a streaming message from an Apache Pekko Stream source.

## Routing support

To handle websocket requests, you can either use the directive described in this section, or
use the more low-level @ref[WebSocketUpgrade](#websocketupgrade) attribute described
in the next section.

The routing DSL provides the @ref[handleWebSocketMessages](../routing-dsl/directives/websocket-directives/handleWebSocketMessages.md) directive to install a WebSocket handler if a request
is a WebSocket request. Otherwise, the directive rejects the request.

If the default rejection handler responds to an otherwise valid WebSocket handshake with an unsupported version, it
includes the supported version in `Sec-WebSocket-Version` on its `400 Bad Request` response
([RFC 6455 §4.4](https://www.rfc-editor.org/rfc/rfc6455.html#section-4.4)). Alternate routes and custom rejection handlers
retain control of their responses.

Let's look at how the above example can be rewritten using the high-level routing DSL.

Instead of writing the request handler manually, the routing behavior of the app is defined by a route that
uses the @ref[handleWebSocketMessages](../routing-dsl/directives/websocket-directives/handleWebSocketMessages.md) directive:

Scala
:  @@snip [WebSocketDirectivesExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/WebSocketDirectivesExamplesSpec.scala) { #greeter-service }

Java
:  @@snip [WebSocketRoutingExample.java](/docs/src/test/java/docs/http/javadsl/server/WebSocketRoutingExample.java) { #websocket-route }

The handling code itself will be the same as with using the low-level API.

@@@ div { .group-scala }
The example also includes code demonstrating the testkit support for WebSocket services. It allows to create WebSocket
requests to run against a route using *WS* which can be used to provide a mock WebSocket probe that allows manual
testing of the WebSocket handler's behavior if the request was accepted.
@@@

See the @github[full routing example](/docs/src/test/java/docs/http/javadsl/server/WebSocketCoreExample.java).

For browser-facing endpoints, your application decides which origins to allow. Wrap `handleWebSocketMessages` with
@ref[checkSameOrigin](../routing-dsl/directives/header-directives/checkSameOrigin.md#example) and an explicit allowlist
to check the origin before accepting the upgrade. The linked examples cover Scala and Java.
`checkSameOrigin` rejects requests without an `Origin` header, including requests from non-browser clients that omit it.
Origin checks do not replace authentication or authorization.

## WebSocketUpgrade

To handle websocket requests, you can either use the @apidoc[WebSocketUpgrade] attribute directly, or
use the more high-level @ref[Routing Support](#routing-support) described above.

The entrypoint for the WebSocket API is the @apidoc[WebSocketUpgrade] attribute which is added to a request
if Apache Pekko HTTP encounters a WebSocket upgrade request.

The attribute does not check the request's `Origin` against your application's policy.
If you use the attribute directly, enforce that policy yourself before accepting the upgrade.

The WebSocket specification mandates that details of the WebSocket connection are negotiated by placing special-purpose
HTTP headers into request and response of the HTTP upgrade. In Apache Pekko HTTP these HTTP-level details of the WebSocket
handshake are hidden from the application and don't need to be managed manually.

Instead, the @apidoc[WebSocketUpgrade] attribute represents a valid WebSocket upgrade request. An application can detect
a WebSocket upgrade request by looking for the @apidoc[WebSocketUpgrade] attribute. It can choose to accept the upgrade and
start a WebSocket connection by responding to that request with an @apidoc[HttpResponse] generated by one of the
`WebSocketUpgradeWebSocketUpgrade.handleMessagesWith` methods. In its most general form this method expects two arguments:
first, a handler @scala[@apidoc[Flow[Message, Message, Any]]]@java[@apidoc[Flow[Message, Message, ?]]] that will be used to handle WebSocket messages on this connection.
Second, the application can optionally choose one of the proposed application-level sub-protocols by inspecting the
values of @scala[`WebSocketUpgrade.requestedProtocols`]@java[`WebSocketUpgrade.getRequestedProtocols`] and pass the chosen protocol value to @scala[`handleMessages`]@java[`handleMessagesWith`].
These values are presented in client preference order, whether the client uses one or several
`Sec-WebSocket-Protocol` request header lines ([RFC 6455 section 11.3.4](https://www.rfc-editor.org/rfc/rfc6455.html#section-11.3.4)).
Match the offered subprotocol names case-sensitively ([RFC 7936 section 2](https://www.rfc-editor.org/rfc/rfc7936.html#section-2)).

The header types for `Sec-WebSocket-Key`, `Sec-WebSocket-Version`, `Sec-WebSocket-Accept` and
`Sec-WebSocket-Extensions` are internal; there is no public type for them in the Scala or the Java DSL. Pekko HTTP
checks the key and the version of a request before it adds the @apidoc[WebSocketUpgrade] attribute, and it adds
`Sec-WebSocket-Accept` and, if compression is negotiated, `Sec-WebSocket-Extensions` to the upgrade response. Do not
add these headers in an application. A `Sec-WebSocket-Accept` header that it adds to the upgrade response is replaced
with the generated one. A `Sec-WebSocket-Extensions` header that it adds is sent, but does not enable an extension, and
a client that did not offer that extension fails the connection
([RFC 6455 section 4.1](https://www.rfc-editor.org/rfc/rfc6455.html#section-4.1)).

To read one of these headers from a request, look it up by name with
@scala[`request.header("Sec-WebSocket-Key")`]@java[`request.getHeader("Sec-WebSocket-Key")`] or, in a route, with the
@ref[headerValueByName](../routing-dsl/directives/header-directives/headerValueByName.md) directive. If a client sends
the header more than once, this returns the first one.

### Handling Messages

A message handler is expected to be implemented as a @scala[@apidoc[Flow[Message, Message, Any]]]@java[@apidoc[Flow[Message, Message, ?]]]. For typical request-response
scenarios this fits very well and such a @apidoc[Flow] can be constructed from a simple function by using
@scala[`Flow[Message].map` or `Flow[Message].mapAsync`]@java[`Flow.<Message>create().map` or `Flow.<Message>create().mapAsync`].

There are other use-cases, e.g. in a server-push model, where a server message is sent spontaneously, or in a
true bi-directional scenario where input and output aren't logically connected. Providing the handler as a @apidoc[Flow] in
these cases may not fit. @scala[Another method named `WebSocketUpgrade.handleMessagesWithSinkSource`]@java[An overload of `WebSocketUpgrade.handleMessagesWith`] is provided, instead,
which allows to pass an output-generating @apidoc[Source[Message, \_]] and an input-receiving @apidoc[Sink[Message, \_]] independently.

Note that a handler is required to consume the data stream of each message to make place for new messages. Otherwise,
subsequent messages may be stuck and message traffic in this direction will stall.

### Closing after the last outgoing message

When the server's outgoing stream finishes normally, Pekko HTTP sends a Close frame with code `1000` and an empty
reason. To tell the peer why a finite stream finished, set the code and reason on the upgrade **response**:

Scala
:   ```scala
    val response = upgrade.handleMessages(handler)
    WebSocketUpgrade.withCompletionClose(response, 1001, "Server shutting down")
    ```

Java
:   ```java
    HttpResponse response = upgrade.handleMessagesWith(handler);
    return WebSocket.withCompletionClose(response, 1001, "Server shutting down");
    ```

Use a status code permitted for servers and a reason of at most 123 UTF-8 bytes. Because the handler is chosen first,
this works with any subprotocol or compression policy. It does not override a peer-initiated close or a handler failure.

When using @ref[handleWebSocketMessages](../routing-dsl/directives/websocket-directives/handleWebSocketMessages.md),
wrap the directive with @ref[mapResponse](../routing-dsl/directives/basic-directives/mapResponse.md) to set the same policy:

Scala
:   ```scala
    val route =
      mapResponse(response => WebSocketUpgrade.withCompletionClose(response, 1001, "Server shutting down")) {
        handleWebSocketMessages(handler)
      }
    ```

Java
:   ```java
    Route route =
        mapResponse(
            response -> WebSocket.withCompletionClose(response, 1001, "Server shutting down"),
            () -> handleWebSocketMessages(handler));
    ```

### Example

Let's look at an @scala[@github[example](/docs/src/test/scala/docs/http/scaladsl/server/WebSocketExampleSpec.scala)]@java[@github[example](/docs/src/test/java/docs/http/javadsl/server/WebSocketCoreExample.java)].

WebSocket requests come in like any other requests. In the example, requests to `/greeter` are expected to be
WebSocket requests:

Scala
:  @@snip [WebSocketExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/WebSocketExampleSpec.scala) { #websocket-request-handling }

Java
:  @@snip [WebSocketCoreExample.java](/docs/src/test/java/docs/http/javadsl/server/WebSocketCoreExample.java) { #websocket-handling }

It @scala[uses pattern matching on]@java[looks at] the path and then inspects the request to query for the @apidoc[WebSocketUpgrade] attribute. If
such an attribute is found, it is used to generate a response by passing a handler for WebSocket messages to the
@scala[`handleMessages`]@java[`handleMessagesWith`] method. If no such attribute is found a `400 Bad Request` response is generated.

@@@ div { .group-java }
You can also use the @javadoc[WebSocket.handleWebSocketRequestWith](org.apache.pekko.http.javadsl.model.ws.WebSocket) helper method which can be used if
only WebSocket requests are expected. The method looks for the @apidoc[WebSocketUpgrade] attribute and returns a response
that will install the passed WebSocket handler if the header is found. If the request is no WebSocket request it will
return a `400 Bad Request` error response.
@@@

In the example, the passed handler expects text messages where each message is expected to contain a (person's) name
and then responds with another text message that contains a greeting:

Scala
:  @@snip [WebSocketExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/WebSocketExampleSpec.scala) { #websocket-handler }

Java
:  @@snip [WebSocketCoreExample.java](/docs/src/test/java/docs/http/javadsl/server/WebSocketCoreExample.java) { #websocket-handler }

@@@ note
Inactive WebSocket connections will be dropped according to the @ref[idle-timeout settings](../common/timeouts.md#idle-timeouts).
In case you need to keep inactive connections alive, you can either tweak your idle-timeout or inject
'keep-alive' messages regularly.
@@@

<a id="keep-alive-ping"></a>

## WebSocket compression

Apache Pekko HTTP can negotiate the [RFC 7692 `permessage-deflate`](https://www.rfc-editor.org/rfc/rfc7692.html#section-7)
extension for server-side WebSocket connections. Compression is enabled by default, but is only used when the client
requests it with the `Sec-WebSocket-Extensions: permessage-deflate` header during the WebSocket handshake.

An explicit `client_max_window_bits` value must be a decimal integer from 8 to 15 without leading zeroes
([RFC 7692, section 7.1.2.2](https://www.rfc-editor.org/rfc/rfc7692.html#section-7.1.2.2)). The server declines an
offer with an invalid value and can still accept a subsequent supported offer. If none is supported, it can
complete the WebSocket upgrade without compression.

Compressed streamed messages support empty fragments, including an empty final fragment, with or without
compression context takeover between messages.

You can disable WebSocket compression globally for the server:

```
pekko.http.server.websocket.compression.enabled = false
```

The server exposes additional settings for the negotiated extension under
`pekko.http.server.websocket.compression.permessage-deflate`, including `compression-level`,
`preferred-client-window-size`, `allow-server-no-context`, and `preferred-client-no-context`. See the
@ref[configuration reference](../configuration.md) for the complete list of settings and defaults.

If compression is enabled globally, a route can still decline compression for a single accepted WebSocket by using the
`handleMessages` or `handleMessagesWith` overload with `compressionEnabled = false`.

After `permessage-deflate` is negotiated, an application can also select which server-to-client messages are compressed.
The compression filter is evaluated once for each outbound text or binary message. Returning `true` compresses that
message; returning `false` sends it uncompressed. The same decision applies to every fragment of a streamed message.

Scala
:  @@snip [WebSocketExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/WebSocketExampleSpec.scala) { #websocket-selective-compression }

Java
:  @@snip [WebSocketCoreExample.java](/docs/src/test/java/docs/http/javadsl/server/WebSocketCoreExample.java) { #websocket-selective-compression }

The filter only controls outbound messages. It does not affect extension negotiation, and the client can still send both
compressed and uncompressed messages. The filter is not evaluated if `permessage-deflate` was not negotiated. To disable
compression in both directions for a security-sensitive endpoint, use the `compressionEnabled = false` overload instead.

@@@ note
The `server_no_context_takeover` and `client_no_context_takeover` extension parameters affect whether compression
dictionaries are retained across messages. Retaining context generally improves compression ratio, while disabling
context takeover can reduce cross-message information retention and memory lifetime. The defaults keep context takeover
enabled unless explicitly configured otherwise.

Pekko HTTP uses the JDK `Deflater` and `Inflater` implementation for `permessage-deflate`. The JDK API
does not expose zlib `windowBits` or `memLevel`, so Pekko HTTP does not accept `server_max_window_bits`
values below `15` and does not provide server window-size or memory-level settings. A client may still
request `client_max_window_bits`; when it does, Pekko HTTP can include the configured
`preferred-client-window-size` in the handshake response to ask the client to use that window size for
client-to-server messages.
@@@

## Automatic keep-alive Ping support

For long running websocket connections it may be beneficial to enable automatic heartbeat using `Ping` frames.
Those are often used as a way to keep otherwise idle connections from being closed and also a way of ensuring the 
connection remains usable even after no data frames are communicated over a longer period of time. Such heartbeat may be 
initiated by either side of the connection, and the choice which side performs the heart beating is use-case dependent. 

This is supported in a transparent way via configuration in Apache Pekko HTTP, and you can enable it by setting the: 
`pekko.http.server.websocket.periodic-keep-alive-max-idle = 1 second` to a specified max idle timeout. The keep alive triggers
when no other messages are in-flight during the such configured period. Apache Pekko HTTP will then automatically send
a [`Ping` frame](https://www.rfc-editor.org/rfc/rfc6455.html#section-5.5.2) for each of such idle intervals.

By default, the automatic keep-alive feature is disabled.

### Custom keep-alive data payloads

By default, pings do not carry any payload, as it is often enough to simply push *any* frame over the connection
to ensure the connection stays healthy (or detect if it was severed), however you may configure them to carry a custom 
payload, to do this you can provide a function that will be asked to emit the payload for each of the ping messages generated:

Scala
:  @@snip [WebSocketExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/WebSocketExampleSpec.scala) { #websocket-ping-payload-server }

Java
:  @@snip [WebSocketCoreExample.java](/docs/src/test/java/docs/http/javadsl/server/WebSocketCoreExample.java) { #websocket-ping-payload-server }

The payload must be at most 125 bytes, which is the [payload limit of control frames](https://www.rfc-editor.org/rfc/rfc6455.html#section-5.5).
If the function returns a longer payload, the frame is not sent and the WebSocket stream is failed with an `IllegalArgumentException`.

### Uni-directional Pong keep-alive


While the connection is open, Pekko HTTP replies to a `Ping` with a `Pong` carrying the same payload.
The keep-alive mechanism can instead send [unsolicited `Pong` frames](https://www.rfc-editor.org/rfc/rfc6455.html#section-5.5.3)
as a one-way heartbeat. The receiving peer is not expected to reply. Configure this mode by setting:
`pekko.http.server.websocket.periodic-keep-alive-mode = pong`.

## Idle timeouts

A WebSocket connection whose network path is lost (for example a client that disappears without closing the TCP connection)
may otherwise go unnoticed for a long time. To detect this, the message handler flow can be failed with a
`org.apache.pekko.http.scaladsl.model.ws.WebSocketIdleTimeoutException` when no frame is received or sent within a configured time:

```
pekko.http.server.websocket.receive-idle-timeout = 30 seconds
pekko.http.server.websocket.send-idle-timeout = 30 seconds
```

All frames count as activity, including Ping and Pong control frames. Combining `receive-idle-timeout` with the
@ref[automatic keep-alive](#keep-alive-ping) in `ping` mode, using a `periodic-keep-alive-max-idle` shorter than the
`receive-idle-timeout`, therefore detects a lost connection even when no messages are exchanged, as long as the
client replies to Ping frames.

Both timeouts are `infinite` (disabled) by default. They can also be set programmatically with
`withReceiveIdleTimeout` and `withSendIdleTimeout` on the @apidoc[WebSocketSettings].

<a id="websocket-http2"></a>

## WebSockets over HTTP/2

Over HTTP/1.1 every WebSocket takes a connection of its own. Over HTTP/2 a WebSocket is a stream of the connection
that the client also uses for its other requests, as described in [RFC 8441](https://www.rfc-editor.org/rfc/rfc8441.html).
The server doesn't accept such WebSockets by default, because the request for one has the method `CONNECT` instead of
`GET`. Adapt routes and handler functions that only accept `GET` first, see below. Otherwise, clients that open their
WebSockets over HTTP/2 are rejected. Then enable them with this setting:

```
pekko.http.server.http2.accept-websockets = on
```

The server then announces to its HTTP/2 clients that they can open WebSockets on their connection. Clients that don't
support this still open WebSockets over HTTP/1.1.

The application receives the request with the same @apidoc[WebSocketUpgrade] attribute, so that everything on this page
applies to these WebSockets as well. These are the differences:

 * The method of the request is `CONNECT` instead of `GET`. A route or a handler function that checks the method has to
   accept both, see below.
 * The scheme of the request URI is `https` or `http` instead of `wss` or `ws`.
 * The status of the response is `200 OK` instead of `101 Switching Protocols`. Neither the request nor the response has
   the headers `Upgrade`, `Connection`, `Sec-WebSocket-Key` and `Sec-WebSocket-Accept`.
 * A client takes any response with a `2xx` status as an open WebSocket. A handler that does not accept the WebSocket has to
   answer the request with another status, also if it is a handler for `CONNECT` or for all methods.
 * Every WebSocket is one of the `pekko.http.server.http2.max-concurrent-streams` of its connection as long as it is open.
 * `pekko.http.server.idle-timeout` applies to the connection as a whole and not to a single WebSocket. Use the
   @ref[idle timeouts](#idle-timeouts) from above for that.
 * If the connection is terminated, or reaches its @ref[maximum age](http2.md#limiting-the-lifetime-of-connections), it
   waits for its open WebSockets like for any other request in flight. Those that are still open at the deadline are closed
   together with the connection.

A route for both HTTP versions looks like this:

Scala
:   ```scala
    val route =
      path("greeter") {
        (get | method(HttpMethods.CONNECT)) {
          handleWebSocketMessages(greeter)
        }
      }
    ```

Java
:   ```java
    Route webSocket = handleWebSocketMessages(greeter);
    Route route =
        path(
            "greeter",
            () -> concat(get(() -> webSocket), method(HttpMethods.CONNECT, () -> webSocket)));
    ```

The Pekko HTTP client only supports WebSockets over HTTP/1.1.
