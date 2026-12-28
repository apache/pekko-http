/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package docs.http.javadsl.server;

import static org.apache.pekko.http.javadsl.server.Directives.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import org.apache.pekko.Done;
import org.apache.pekko.NotUsed;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.http.javadsl.*;
import org.apache.pekko.http.javadsl.marshallers.jackson.Jackson;
import org.apache.pekko.http.javadsl.model.*;
import org.apache.pekko.http.javadsl.model.headers.Connection;
import org.apache.pekko.http.javadsl.server.Directives;
import org.apache.pekko.http.javadsl.server.Route;
import org.apache.pekko.http.javadsl.unmarshalling.Unmarshaller;
import org.apache.pekko.japi.function.Function;
import org.apache.pekko.stream.IOResult;
import org.apache.pekko.stream.Materializer;
import org.apache.pekko.stream.javadsl.FileIO;
import org.apache.pekko.stream.javadsl.Flow;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;
import org.apache.pekko.util.ByteString;
import org.junit.jupiter.api.Test;

@SuppressWarnings("unused")
public class HttpServerExampleDocTest {

  public static void bindingExample() throws Exception {
    // #binding-example
    ActorSystem system = ActorSystem.create();
    Materializer materializer = Materializer.createMaterializer(system);

    Source<IncomingConnection, CompletionStage<ServerBinding>> serverSource =
        Http.get(system).newServerAt("localhost", 8080).connectionSource();

    CompletionStage<ServerBinding> serverBindingFuture =
        serverSource
            .to(
                Sink.foreach(
                    connection -> {
                      System.out.println(
                          "Accepted new connection from " + connection.remoteAddress());
                      // ... and then actually handle the connection
                    }))
            .run(materializer);
    // #binding-example
    serverBindingFuture.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  public static void bindingFailureExample() throws Exception {
    // #binding-failure-handling
    ActorSystem system = ActorSystem.create();
    Materializer materializer = Materializer.createMaterializer(system);

    Source<IncomingConnection, CompletionStage<ServerBinding>> serverSource =
        Http.get(system).newServerAt("localhost", 80).connectionSource();

    CompletionStage<ServerBinding> serverBindingFuture =
        serverSource
            .to(
                Sink.foreach(
                    connection -> {
                      System.out.println(
                          "Accepted new connection from " + connection.remoteAddress());
                      // ... and then actually handle the connection
                    }))
            .run(materializer);

    serverBindingFuture.whenCompleteAsync(
        (binding, failure) -> {
          // possibly report the failure somewhere...
        },
        system.dispatcher());
    // #binding-failure-handling
    serverBindingFuture.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  public static void connectionSourceFailureExample() throws Exception {
    // #incoming-connections-source-failure-handling
    ActorSystem system = ActorSystem.create();
    Materializer materializer = Materializer.createMaterializer(system);

    Source<IncomingConnection, CompletionStage<ServerBinding>> serverSource =
        Http.get(system).newServerAt("localhost", 8080).connectionSource();

    Flow<IncomingConnection, IncomingConnection, NotUsed> failureDetection =
        Flow.of(IncomingConnection.class)
            .watchTermination(
                (notUsed, termination) -> {
                  termination.whenComplete(
                      (done, cause) -> {
                        if (cause != null) {
                          // signal the failure to external monitoring service!
                        }
                      });
                  return NotUsed.getInstance();
                });

    CompletionStage<ServerBinding> serverBindingFuture =
        serverSource
            .via(failureDetection) // feed signals through our custom stage
            .to(
                Sink.foreach(
                    connection -> {
                      System.out.println(
                          "Accepted new connection from " + connection.remoteAddress());
                      // ... and then actually handle the connection
                    }))
            .run(materializer);
    // #incoming-connections-source-failure-handling
    serverBindingFuture.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  public static void connectionStreamFailureExample() throws Exception {
    // #connection-stream-failure-handling
    ActorSystem system = ActorSystem.create();
    Materializer materializer = Materializer.createMaterializer(system);

    Source<IncomingConnection, CompletionStage<ServerBinding>> serverSource =
        Http.get(system).newServerAt("localhost", 8080).connectionSource();

    Flow<HttpRequest, HttpRequest, NotUsed> failureDetection =
        Flow.of(HttpRequest.class)
            .watchTermination(
                (notUsed, termination) -> {
                  termination.whenComplete(
                      (done, cause) -> {
                        if (cause != null) {
                          // signal the failure to external monitoring service!
                        }
                      });
                  return NotUsed.getInstance();
                });

    Flow<HttpRequest, HttpResponse, NotUsed> httpEcho =
        Flow.of(HttpRequest.class)
            .via(failureDetection)
            .map(
                request -> {
                  Source<ByteString, Object> bytes = request.entity().getDataBytes();
                  HttpEntity.Chunked entity =
                      HttpEntities.create(ContentTypes.TEXT_PLAIN_UTF8, bytes);

                  return HttpResponse.create().withEntity(entity);
                });

    CompletionStage<ServerBinding> serverBindingFuture =
        serverSource
            .to(
                Sink.foreach(
                    conn -> {
                      System.out.println("Accepted new connection from " + conn.remoteAddress());
                      conn.handleWith(httpEcho, materializer);
                    }))
            .run(materializer);
    // #connection-stream-failure-handling
    serverBindingFuture.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  public static void fullServerExample() throws Exception {
    // #full-server-example
    ActorSystem system = ActorSystem.create();
    // #full-server-example
    try {
      // #full-server-example
      final Materializer materializer = Materializer.createMaterializer(system);

      Source<IncomingConnection, CompletionStage<ServerBinding>> serverSource =
          Http.get(system).newServerAt("localhost", 8080).connectionSource();

      // #request-handler
      final Function<HttpRequest, HttpResponse> requestHandler =
          new Function<HttpRequest, HttpResponse>() {
            private final HttpResponse NOT_FOUND =
                HttpResponse.create().withStatus(404).withEntity("Unknown resource!");

            @Override
            public HttpResponse apply(HttpRequest request) throws Exception {
              Uri uri = request.getUri();
              if (request.method() == HttpMethods.GET) {
                if (uri.path().equals("/")) {
                  return HttpResponse.create()
                      .withEntity(
                          ContentTypes.TEXT_HTML_UTF8, "<html><body>Hello world!</body></html>");
                } else if (uri.path().equals("/hello")) {
                  String name = uri.query().get("name").orElse("Mister X");

                  return HttpResponse.create().withEntity("Hello " + name + "!");
                } else if (uri.path().equals("/ping")) {
                  return HttpResponse.create().withEntity("PONG!");
                } else {
                  // important to drain incoming HTTP Entity stream
                  request.discardEntityBytes(system);
                  return NOT_FOUND;
                }
              } else {
                // important to drain incoming HTTP Entity stream
                request.discardEntityBytes(system);
                return NOT_FOUND;
              }
            }
          };
      // #request-handler

      CompletionStage<ServerBinding> serverBindingFuture =
          serverSource
              .to(
                  Sink.foreach(
                      connection -> {
                        System.out.println(
                            "Accepted new connection from " + connection.remoteAddress());

                        connection.handleWithSyncHandler(requestHandler, materializer);
                        // this is equivalent to
                        // connection.handleWith(Flow.of(HttpRequest.class).map(requestHandler),
                        // materializer);
                      }))
              .run(materializer);
      // #full-server-example

      serverBindingFuture
          .toCompletableFuture()
          .get(3, TimeUnit.SECONDS); // will throw if binding fails
      System.out.println("Press ENTER to stop.");
      new BufferedReader(new InputStreamReader(System.in)).readLine();
    } finally {
      system.terminate();
    }
  }

  public static void main(String[] args) throws Exception {
    fullServerExample();
  }

  static class ConsumeEntityUsingEntityDirective {
    // #consume-entity-directive
    record Bid(String userId, int bid) {}

    final ActorSystem system = ActorSystem.create();

    final Unmarshaller<HttpEntity, Bid> asBid = Jackson.unmarshaller(Bid.class);

    final Route s =
        path(
            "bid",
            () ->
                put(
                    () ->
                        entity(
                            asBid,
                            bid ->
                                // incoming entity is fully consumed and converted into a Bid
                                complete("The bid was: " + bid))));
    // #consume-entity-directive
  }

  @Test
  void consumeEntityUsingEntityDirectiveTest() throws Exception {
    final ConsumeEntityUsingEntityDirective example = new ConsumeEntityUsingEntityDirective();
    try {
      final HttpRequest request =
          HttpRequest.PUT("/bid")
              .withEntity(ContentTypes.APPLICATION_JSON, "{\"userId\":\"kim\",\"bid\":42}");
      final HttpResponse response =
          example
              .s
              .handler(example.system)
              .apply(request)
              .toCompletableFuture()
              .get(3, TimeUnit.SECONDS);

      assertEquals(StatusCodes.OK, response.status());
      assertEquals(
          "The bid was: Bid[userId=kim, bid=42]",
          ((HttpEntity.Strict) response.entity()).getData().utf8String());
    } finally {
      example.system.terminate();
    }
  }

  void consumeEntityUsingRawDataBytes() {
    // #consume-raw-dataBytes
    final ActorSystem system = ActorSystem.create();

    final Route s =
        put(
            () ->
                path(
                    "lines",
                    () ->
                        withoutSizeLimit(
                            () ->
                                extractDataBytes(
                                    bytes -> {
                                      final CompletionStage<IOResult> res =
                                          bytes.runWith(
                                              FileIO.toPath(new File("/tmp/example.out").toPath()),
                                              system);

                                      return onComplete(
                                          () -> res,
                                          ioResult ->
                                              // we only want to respond once the incoming data has
                                              // been handled:
                                              complete("Finished writing data :" + ioResult));
                                    }))));

    // #consume-raw-dataBytes
  }

  void discardEntityUsingRawBytes() {
    // #discard-discardEntityBytes
    final ActorSystem system = ActorSystem.create();

    final Route s =
        put(
            () ->
                path(
                    "lines",
                    () ->
                        withoutSizeLimit(
                            () ->
                                extractRequest(
                                    r -> {
                                      final CompletionStage<Done> res =
                                          r.discardEntityBytes(system).completionStage();

                                      return onComplete(
                                          () -> res,
                                          done ->
                                              // we only want to respond once the incoming data has
                                              // been handled:
                                              complete("Finished writing data :" + done));
                                    }))));
    // #discard-discardEntityBytes
  }

  void discardEntityManuallyCloseConnections() {
    // #discard-close-connections
    final ActorSystem system = ActorSystem.create();

    final Route s =
        put(
            () ->
                path(
                    "lines",
                    () ->
                        withoutSizeLimit(
                            () ->
                                extractDataBytes(
                                    bytes -> {
                                      // Closing connections, method 1 (eager):
                                      // we deem this request as illegal, and close the connection
                                      // right away:
                                      bytes.runWith(
                                          Sink.cancelled(),
                                          system); // "brutally" closes the connection

                                      // Closing connections, method 2 (graceful):
                                      // consider draining connection and replying with `Connection:
                                      // Close` header
                                      // if you want the client to close after this request/reply
                                      // cycle instead:
                                      return respondWithHeader(
                                          Connection.create("close"),
                                          () -> complete(StatusCodes.FORBIDDEN, "Not allowed!"));
                                    }))));
    // #discard-close-connections
  }

  public static void gracefulTerminationExample() throws Exception {
    // #graceful-termination
    ActorSystem system = ActorSystem.create();
    Materializer materializer = Materializer.createMaterializer(system);

    CompletionStage<ServerBinding> binding =
        Http.get(system)
            .newServerAt("localhost", 8080)
            .bindFlow(Directives.complete("Hello world!").flow(system, materializer));

    ServerBinding serverBinding = binding.toCompletableFuture().get(3, TimeUnit.SECONDS);

    // ...
    // once ready to terminate the server, invoke terminate:
    CompletionStage<HttpTerminated> onceAllConnectionsTerminated =
        serverBinding.terminate(Duration.ofSeconds(3));

    // once all connections are terminated,
    onceAllConnectionsTerminated.toCompletableFuture().thenAccept(terminated -> system.terminate());

    // #graceful-termination
  }
}
