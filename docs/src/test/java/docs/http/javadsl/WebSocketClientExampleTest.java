/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2017-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package docs.http.javadsl;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.apache.pekko.Done;
import org.apache.pekko.NotUsed;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.http.javadsl.ClientTransport;
import org.apache.pekko.http.javadsl.ConnectionContext;
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.model.headers.Authorization;
import org.apache.pekko.http.javadsl.model.headers.HttpCredentials;
import org.apache.pekko.http.javadsl.model.ws.Message;
import org.apache.pekko.http.javadsl.model.ws.TextMessage;
import org.apache.pekko.http.javadsl.model.ws.WebSocketRequest;
import org.apache.pekko.http.javadsl.model.ws.WebSocketUpgradeResponse;
import org.apache.pekko.http.javadsl.settings.ClientConnectionSettings;
import org.apache.pekko.http.javadsl.settings.WebSocketSettings;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.stream.Materializer;
import org.apache.pekko.stream.javadsl.Flow;
import org.apache.pekko.stream.javadsl.Keep;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;

@SuppressWarnings("unused")
public class WebSocketClientExampleTest {

  // compile only test
  public void testSingleWebSocketRequest() {
    // #single-WebSocket-request
    ActorSystem system = ActorSystem.create();
    Materializer materializer = Materializer.createMaterializer(system);
    Http http = Http.get(system);

    // print each incoming text message
    final Sink<Message, CompletionStage<Done>> printSink =
        Sink.foreach(
            message -> {
              // consume the content of each message, otherwise the incoming messages stall
              if (message.isText()) {
                message
                    .asTextMessage()
                    .getStreamedText()
                    .runFold("", String::concat, materializer)
                    .thenAccept(text -> System.out.println("Got message: " + text));
              } else {
                message.asBinaryMessage().getStreamedData().runWith(Sink.ignore(), materializer);
              }
            });

    // send this as a message over the WebSocket
    final Source<Message, NotUsed> helloSource = Source.single(TextMessage.create("hello world"));

    // the CompletionStage<Done> is the materialized value of Sink.foreach
    // and it is completed when the stream completes
    final Flow<Message, Message, CompletionStage<Done>> flow =
        Flow.fromSinkAndSourceMat(printSink, helloSource, Keep.left());

    final Pair<CompletionStage<WebSocketUpgradeResponse>, CompletionStage<Done>> pair =
        http.singleWebSocketRequest(
            WebSocketRequest.create("wss://echo.websocket.org"), flow, materializer);

    // The first value in the pair is a CompletionStage<WebSocketUpgradeResponse> that
    // completes when the WebSocket request has connected successfully (or failed)
    final CompletionStage<Done> connected =
        pair.first()
            .thenApply(
                upgrade -> {
                  // just like a regular http request we can access response status which is
                  // available via upgrade.response.status
                  // status code 101 (Switching Protocols) indicates that server support WebSockets
                  if (upgrade.response().status().equals(StatusCodes.SWITCHING_PROTOCOLS)) {
                    return Done.getInstance();
                  } else {
                    throw new RuntimeException("Connection failed: " + upgrade.response().status());
                  }
                });

    // the second value is the completion of the sink from above
    // in other words, it completes when the WebSocket disconnects
    final CompletionStage<Done> closed = pair.second();

    // in a real application you would not side effect here
    // and handle errors more carefully
    connected.thenAccept(done -> System.out.println("Connected"));
    closed.thenAccept(done -> System.out.println("Connection closed"));

    // #single-WebSocket-request
  }

  // compile only test
  public void halfClosedWebSocketClosingExample() {

    final ActorSystem system = ActorSystem.create();
    final Materializer materializer = Materializer.createMaterializer(system);
    final Http http = Http.get(system);

    // #half-closed-WebSocket-closing

    // we may expect to be able to to just tail
    // the server websocket output like this
    final Flow<Message, Message, NotUsed> flow =
        Flow.fromSinkAndSource(
            Sink.foreach(
                message -> {
                  // consume the content of each message, otherwise the incoming messages stall
                  if (message.isText()) {
                    message
                        .asTextMessage()
                        .getStreamedText()
                        .runFold("", String::concat, materializer)
                        .thenAccept(System.out::println);
                  } else {
                    message
                        .asBinaryMessage()
                        .getStreamedData()
                        .runWith(Sink.ignore(), materializer);
                  }
                }),
            Source.empty());

    http.singleWebSocketRequest(
        WebSocketRequest.create("ws://example.com:8080/some/path"), flow, materializer);

    // #half-closed-WebSocket-closing
  }

  public void halfClosedWebSocketWorkingExample() {
    final ActorSystem system = ActorSystem.create();
    final Materializer materializer = Materializer.createMaterializer(system);
    final Http http = Http.get(system);

    // #half-closed-WebSocket-working

    // using Source.maybe materializes into a completable future
    // which will allow us to complete the source later
    final Flow<Message, Message, CompletableFuture<Optional<Message>>> flow =
        Flow.fromSinkAndSourceMat(
            Sink.foreach(
                message -> {
                  // consume the content of each message, otherwise the incoming messages stall
                  if (message.isText()) {
                    message
                        .asTextMessage()
                        .getStreamedText()
                        .runFold("", String::concat, materializer)
                        .thenAccept(System.out::println);
                  } else {
                    message
                        .asBinaryMessage()
                        .getStreamedData()
                        .runWith(Sink.ignore(), materializer);
                  }
                }),
            Source.maybe(),
            Keep.right());

    final Pair<CompletionStage<WebSocketUpgradeResponse>, CompletableFuture<Optional<Message>>>
        pair =
            http.singleWebSocketRequest(
                WebSocketRequest.create("ws://example.com:8080/some/path"), flow, materializer);

    // at some later time we want to disconnect
    pair.second().complete(Optional.empty());
    // #half-closed-WebSocket-working
  }

  public void halfClosedWebSocketFiniteWorkingExample() {
    final ActorSystem system = ActorSystem.create();
    final Materializer materializer = Materializer.createMaterializer(system);
    final Http http = Http.get(system);

    // #half-closed-WebSocket-finite

    // emit "one" and then "two" and then keep the source from completing
    final Source<TextMessage, CompletableFuture<Optional<TextMessage>>> source =
        Source.from(List.of(TextMessage.create("one"), TextMessage.create("two")))
            .concatMat(Source.maybe(), Keep.right());

    final Flow<Message, TextMessage, CompletableFuture<Optional<TextMessage>>> flow =
        Flow.fromSinkAndSourceMat(
            Sink.foreach(
                message -> {
                  // consume the content of each message, otherwise the incoming messages stall
                  if (message.isText()) {
                    message
                        .asTextMessage()
                        .getStreamedText()
                        .runFold("", String::concat, materializer)
                        .thenAccept(System.out::println);
                  } else {
                    message
                        .asBinaryMessage()
                        .getStreamedData()
                        .runWith(Sink.ignore(), materializer);
                  }
                }),
            source,
            Keep.right());

    final Pair<CompletionStage<WebSocketUpgradeResponse>, CompletableFuture<Optional<TextMessage>>>
        pair =
            http.singleWebSocketRequest(
                WebSocketRequest.create("ws://example.com:8080/some/path"), flow, materializer);

    // at some later time we want to disconnect
    pair.second().complete(Optional.empty());
    // #half-closed-WebSocket-finite
  }

  // compile time only test
  public void testAuthorizedSingleWebSocketRequest() {
    Materializer materializer = null;
    Http http = null;

    Flow<Message, Message, NotUsed> flow = null;

    // #authorized-single-WebSocket-request
    http.singleWebSocketRequest(
        WebSocketRequest.create("ws://example.com:8080/some/path")
            .addHeader(Authorization.basic("johan", "correcthorsebatterystaple")),
        flow,
        materializer);
    // #authorized-single-WebSocket-request
  }

  // compile time only test
  public void testSelectiveCompression() {
    ActorSystem system = null;
    Materializer materializer = null;
    Http http = null;

    Flow<Message, Message, NotUsed> flow = null;

    // #selective-compression
    ClientConnectionSettings connection = ClientConnectionSettings.create(system);
    WebSocketSettings websocket =
        connection
            .getWebsocketSettings()
            .withClientCompressionEnabled(true)
            .withClientCompressionPredicate(message -> message.isText());

    http.singleWebSocketRequest(
        WebSocketRequest.create("ws://example.com:8080/some/path"),
        flow,
        ConnectionContext.noEncryption(),
        Optional.empty(),
        connection.withWebsocketSettings(websocket),
        system.log(),
        materializer);
    // #selective-compression
  }

  // compile time only test
  public void testWebSocketClientFlow() {
    // #WebSocket-client-flow
    ActorSystem system = ActorSystem.create();
    Materializer materializer = Materializer.createMaterializer(system);
    Http http = Http.get(system);

    // print each incoming text message
    Sink<Message, CompletionStage<Done>> printSink =
        Sink.foreach(
            message -> {
              // consume the content of each message, otherwise the incoming messages stall
              if (message.isText()) {
                message
                    .asTextMessage()
                    .getStreamedText()
                    .runFold("", String::concat, materializer)
                    .thenAccept(text -> System.out.println("Got message: " + text));
              } else {
                message.asBinaryMessage().getStreamedData().runWith(Sink.ignore(), materializer);
              }
            });

    // send this as a message over the WebSocket
    Source<Message, NotUsed> helloSource = Source.single(TextMessage.create("hello world"));

    Flow<Message, Message, CompletionStage<WebSocketUpgradeResponse>> webSocketFlow =
        http.webSocketClientFlow(WebSocketRequest.create("wss://echo.websocket.org"));

    Pair<CompletionStage<WebSocketUpgradeResponse>, CompletionStage<Done>> pair =
        helloSource
            .viaMat(webSocketFlow, Keep.right())
            .toMat(printSink, Keep.both())
            .run(materializer);

    // The first value in the pair is a CompletionStage<WebSocketUpgradeResponse> that
    // completes when the WebSocket request has connected successfully (or failed)
    CompletionStage<WebSocketUpgradeResponse> upgradeCompletion = pair.first();

    // the second value is the completion of the sink from above
    // in other words, it completes when the WebSocket disconnects
    CompletionStage<Done> closed = pair.second();

    CompletionStage<Done> connected =
        upgradeCompletion.thenApply(
            upgrade -> {
              // just like a regular http request we can access response status which is available
              // via upgrade.response.status
              // status code 101 (Switching Protocols) indicates that server support WebSockets
              if (upgrade.response().status().equals(StatusCodes.SWITCHING_PROTOCOLS)) {
                return Done.getInstance();
              } else {
                throw new RuntimeException(("Connection failed: " + upgrade.response().status()));
              }
            });

    // in a real application you would not side effect here
    // and handle errors more carefully
    connected.thenAccept(done -> System.out.println("Connected"));
    closed.thenAccept(done -> System.out.println("Connection closed"));

    // #WebSocket-client-flow
  }

  // compile only test
  public void testSingleWebSocketRequestWithHttpsProxyExample() {
    // #https-proxy-singleWebSocket-request-example

    final ActorSystem system = ActorSystem.create();
    final Materializer materializer = Materializer.createMaterializer(system);

    final Flow<Message, Message, NotUsed> flow =
        Flow.fromSinkAndSource(
            Sink.foreach(
                message -> {
                  // consume the content of each message, otherwise the incoming messages stall
                  if (message.isText()) {
                    message
                        .asTextMessage()
                        .getStreamedText()
                        .runFold("", String::concat, materializer)
                        .thenAccept(System.out::println);
                  } else {
                    message
                        .asBinaryMessage()
                        .getStreamedData()
                        .runWith(Sink.ignore(), materializer);
                  }
                }),
            Source.single(TextMessage.create("hello world")));

    ClientTransport proxy =
        ClientTransport.httpsProxy(InetSocketAddress.createUnresolved("192.168.2.5", 8080));
    ClientConnectionSettings clientSettingsWithHttpsProxy =
        ClientConnectionSettings.create(system).withTransport(proxy);

    Http.get(system)
        .singleWebSocketRequest(
            WebSocketRequest.create("wss://example.com:8080/some/path"),
            flow,
            Http.get(system).defaultClientHttpsContext(),
            null,
            clientSettingsWithHttpsProxy, // <- pass in the custom settings here
            system.log(),
            materializer);

    // #https-proxy-singleWebSocket-request-example
  }

  // compile only test
  public void testSingleWebSocketRequestWithHttpsProxyExampleWithAuth() {

    final ActorSystem system = ActorSystem.create();
    final Materializer materializer = Materializer.createMaterializer(system);

    final Flow<Message, Message, NotUsed> flow =
        Flow.fromSinkAndSource(
            Sink.foreach(
                message -> {
                  // consume the content of each message, otherwise the incoming messages stall
                  if (message.isText()) {
                    message
                        .asTextMessage()
                        .getStreamedText()
                        .runFold("", String::concat, materializer)
                        .thenAccept(System.out::println);
                  } else {
                    message
                        .asBinaryMessage()
                        .getStreamedData()
                        .runWith(Sink.ignore(), materializer);
                  }
                }),
            Source.single(TextMessage.create("hello world")));

    // #auth-https-proxy-singleWebSocket-request-example
    InetSocketAddress proxyAddress = InetSocketAddress.createUnresolved("192.168.2.5", 8080);
    HttpCredentials credentials =
        HttpCredentials.createBasicHttpCredentials(
            "proxy-user", "secret-proxy-pass-dont-tell-anyone");

    ClientTransport proxy =
        ClientTransport.httpsProxy(proxyAddress, credentials); // include credentials
    ClientConnectionSettings clientSettingsWithHttpsProxy =
        ClientConnectionSettings.create(system).withTransport(proxy);

    Http.get(system)
        .singleWebSocketRequest(
            WebSocketRequest.create("wss://example.com:8080/some/path"),
            flow,
            Http.get(system).defaultClientHttpsContext(),
            null,
            clientSettingsWithHttpsProxy, // <- pass in the custom settings here
            system.log(),
            materializer);

    // #auth-https-proxy-singleWebSocket-request-example
  }
}
