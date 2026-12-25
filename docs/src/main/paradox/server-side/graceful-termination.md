<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Graceful termination

## Pekko Coordinated Shutdown

@extref[Coordinated shutdown](pekko-docs:coordinated-shutdown.html) is Apache Pekko's managed way of shutting down multiple modules / sub-systems (persistence, cluster, http etc)
in a predictable and ordered fashion. For example, in a typical Apache Pekko application you will want to stop accepting new HTTP connections, and then shut down the cluster etc.

The recommended Apache Pekko HTTP server shutdown consists of three steps:

1. stop accepting new connections (@scala[@scaladoc[ServerBinding.unbind](org.apache.pekko.http.scaladsl.Http.ServerBinding)]@java[@javadoc[ServerBinding.unbind](org.apache.pekko.http.javadsl.ServerBinding)])
1. try to finish handling of ongoing requests until the `hardTerminationDeadline` hits (see below for details)
1. close open connections (@scala[@scaladoc[ServerBinding.terminate](org.apache.pekko.http.scaladsl.Http.ServerBinding)]@java[@javadoc[ServerBinding.terminate](org.apache.pekko.http.javadsl.ServerBinding)])

This recommended sequence can be added to Pekko's coordinated shutdown via @scala[@scaladoc[ServerBinding.addToCoordinatedShutdown](org.apache.pekko.http.scaladsl.Http.ServerBinding)]@java[@javadoc[ServerBinding.addToCoordinatedShutdown](org.apache.pekko.http.javadsl.ServerBinding)] like this:

Scala
: @@snip[snip](/docs/src/test/scala/docs/http/scaladsl/server/ServerShutdownExampleSpec.scala) { #suggested }

Java
: @@snip[snip](/docs/src/test/java/docs/http/javadsl/server/ServerShutdownExampleTest.java) { #suggested }

You may initiate the Pekko shutdown via `ActorSystem.terminate()`, or @scala[`run`] @java[`runAll`] on the `CoordinatedShutdown` extension and pass it a class implementing @apidoc[CoordinatedShutdown.Reason] for informational purposes

Scala
: @@snip[snip](/docs/src/test/scala/docs/http/scaladsl/server/ServerShutdownExampleSpec.scala) { #shutdown }

Java
: @@snip[snip](/docs/src/test/java/docs/http/javadsl/server/ServerShutdownExampleTest.java) { #shutdown }


## Graceful termination using `ServerTerminator`

Apache Pekko HTTP provides two APIs to "stop" the server, either of them are available via the
@java[@javadoc[ServerBinding](org.apache.pekko.http.javadsl.ServerBinding)]
@scala[@scaladoc[ServerBinding](org.apache.pekko.http.scaladsl.Http$$ServerBinding)]
obtained from starting the server (by using any of the `bind...` methods on the
@java[@javadoc[Http](org.apache.pekko.http.javadsl.Http)]@scala[@scaladoc[Http](org.apache.pekko.http.scaladsl.HttpExt)] extension).

The first method, called `unbind()` causes the server to *stop accepting new connections*, however any existing
connections that are still being used will remain active until the client chooses to close them.
It only unbinds the port on which the http server has been listening. This allows HTTP server to finish streaming any
responses that might be still in flight and eventually terminate the entire system. If your application uses long-lived
connections, this does mean that these can delay the termination of your system indefinitely.

A better and more graceful solution to terminate an Apache Pekko HTTP server is to use the
@java[@javadoc[ServerBinding.terminate(Duration)](org.apache.pekko.http.javadsl.ServerBinding#terminate-java.time.Duration-)]
@scala[@scaladoc[ServerBinding.terminate(FiniteDuration)](org.apache.pekko.http.scaladsl.Http$$ServerBinding#terminate%28FiniteDuration%29:Future[HttpTerminated])]
method, which not only performs the unbinding, but also closes idle connections and lets requests and responses in
progress complete. It takes a deadline after which any connections that are still alive will be shut down forcefully.
If a request on an HTTP/1.x connection has not been answered by then, the server tries to send a (configurable)
"terminating" HTTP response before it closes the connection.
More precisely, termination works by following these steps:

First, the server port is unbound and no new connections will be accepted (same as invoking `unbind()`).
Immediately the 
@java[@javadoc[ServerBinding#whenTerminationSignalIssued](org.apache.pekko.http.javadsl.ServerBinding#whenTerminationSignalIssued--) `CompletionStage`]
@scala[@scaladoc[ServerBinding#whenTerminationSignalIssued](org.apache.pekko.http.scaladsl.Http$$ServerBinding#whenTerminationSignalIssued:Future[Deadline]) `Future`]
is completed.
This can be used to signal parts of the application that the HTTP server is shutting down and they should clean up as well.
Note also that for more advanced shut down scenarios you may want to use the @extref[Coordinated Shutdown](pekko-docs:/actors.html#coordinated-shutdown) capabilities of Apache Pekko.

On HTTP/2 connections, the server sends GOAWAY and drains accepted streams rather than returning an
HTTP/1.x termination response. If you opt into
@ref[two-phase graceful shutdown](http2.md#giving-in-flight-requests-time-to-arrive), HTTP/2 connections
can still receive in-flight requests during a bounded advisory round trip. This does not extend
`hardDeadline`.

The following request and response details describe HTTP/1.x. Next, all in flight requests will be handled. If a request is "in-flight" (being handled by user code), it is given `hardDeadline` time to complete.
If the request stream completes while a response is pending, the server continues waiting for that response until the deadline.

- if a connection has no "in-flight" request, it is terminated immediately, or once the responses that are still being sent have ended
- if user code emits a response within the timeout, then this response is sent to the client with a `Connection: close` header and connection is closed.
- if it is a streaming response, it is also mandated that it shall complete within the deadline, and if it does not
  the connection will be terminated regardless of status of the streaming response. This is because such response could be infinite,
  which could trap the server in a situation where it could not terminate if it were to wait for a response to "finish".
    - existing streaming responses must complete before the deadline as well.
      When the deadline is reached the connection will be terminated regardless of status of the streaming responses.
- an open WebSocket connection is treated like a streaming response: it stays open until it is closed by either side.
  When the deadline is reached it is terminated without a WebSocket Close frame. To close it earlier and in an orderly
  way, the application can complete the outgoing message stream of the server once `whenTerminationSignalIssued` is
  completed, see also @ref[Closing after the last outgoing message](websocket-support.md#closing-after-the-last-outgoing-message).
  This also applies to a WebSocket handshake that is accepted within the timeout: its response normally has no `Connection: close`
  header, and the connection stays open until the deadline.
- if user code does not reply with a response within the deadline the server tries to send a special @java[`org.apache.pekko.http.javadsl.settings.ServerSettings.getTerminationDeadlineExceededResponse`]@scala[`org.apache.pekko.http.scaladsl.settings.ServerSettings.terminationDeadlineExceededResponse`] 
HTTP response (e.g. `503 Service Unavailable`). It closes the connection right after that, so the response can get lost.

During that time no new requests will be delivered to the user handler. Requests that arrive on an existing connection are
dropped: the connection is closed after the responses to the requests that were received before.

Finally, all remaining alive connections are forcefully terminated once the `hardDeadline` is exceeded.
The `whenTerminated` (exposed by `ServerBinding`) @java[CompletionStage]@scala[future] is completed as well, so the
graceful termination (of the `ActorSystem` or entire JVM itself can be safely performed, as by then it is known that no
connections remain alive to this server).

If the server is started with `connectionSource()`, the application materializes the flow of each connection itself.
A connection whose flow is started only after the termination has begun is terminated in the same way, with the
time that is left. `whenTerminated` does not wait for connections whose flow has not been started.

Note that the termination response is configurable in `ServerSettings`, and by default is an `503 Service Unavailable`,
with an empty response entity.

Starting a graceful termination is as simple as invoking the terminate() method on the server binding:

Scala
:   @@snip [HttpServerExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/HttpServerExampleSpec.scala) { #graceful-termination }

Java
:   @@snip [HttpServerExampleDocTest.java](/docs/src/test/java/docs/http/javadsl/server/HttpServerExampleDocTest.java) { #graceful-termination }
