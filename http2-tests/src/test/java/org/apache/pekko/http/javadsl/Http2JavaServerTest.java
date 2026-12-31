/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2018-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.javadsl;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.stream.Collectors;
import org.apache.pekko.NotUsed;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.http.impl.engine.http2.TelemetrySpi;
import org.apache.pekko.http.impl.util.ExampleHttpContexts;
import org.apache.pekko.http.javadsl.model.HttpEntities;
import org.apache.pekko.http.javadsl.model.HttpMethods;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.settings.ClientConnectionSettings;
import org.apache.pekko.http.scaladsl.model.http2.GoAwayExcludedStreamException;
import org.apache.pekko.http.scaladsl.model.http2.GoAwayUncertainStreamException;
import org.apache.pekko.http.telemetry.Http2ClientResultTelemetry;
import org.apache.pekko.http.telemetry.Http2ClientResultTelemetry.RequestMetadata;
import org.apache.pekko.http.telemetry.Http2ClientResultTelemetry.ResponseMetadata;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.japi.function.Function;
import org.apache.pekko.stream.Materializer;
import org.apache.pekko.stream.SystemMaterializer;
import org.apache.pekko.stream.javadsl.Flow;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;
import org.apache.pekko.stream.scaladsl.BidiFlow;
import org.apache.pekko.stream.scaladsl.Tcp;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class Http2JavaServerTest {
  public static void main(String[] args) {
    Config testConf =
        ConfigFactory.parseString(
            "pekko.loglevel = INFO\n"
                + "pekko.log-dead-letters = off\n"
                + "pekko.stream.materializer.debug.fuzzing-mode = off\n"
                + "pekko.actor.serialize-creators = off\n"
                + "pekko.actor.serialize-messages = off\n"
                + "#pekko.actor.default-dispatcher.throughput = 1000\n"
                + "pekko.actor.default-dispatcher.fork-join-executor.parallelism-max=8\n");
    ActorSystem system = ActorSystem.create("ServerTest", testConf);

    Function<HttpRequest, CompletionStage<HttpResponse>> handler =
        request ->
            CompletableFuture.completedFuture(HttpResponse.create().withEntity(request.entity()));

    HttpsConnectionContext httpsConnectionContext = ExampleHttpContexts.getExampleServerContext();

    Http.get(system)
        .newServerAt("localhost", 9001)
        .enableHttps(httpsConnectionContext)
        .bind(handler);

    // TODO what about unencrypted http2?
  }

  @ParameterizedTest(name = "direct result with TLS = {0}")
  @ValueSource(booleans = {true, false})
  public void preservesDirectResponseAndContext(boolean tls) throws Exception {
    assertResponseAndContext(
        tls,
        tls
            ? OutgoingConnectionBuilder::<Object>http2WithResult
            : OutgoingConnectionBuilder::<Object>http2WithPriorKnowledgeAndResult,
        false);
  }

  @ParameterizedTest(name = "managed result with TLS = {0}")
  @ValueSource(booleans = {true, false})
  public void preservesManagedResponseAndContext(boolean tls) throws Exception {
    assertResponseAndContext(
        tls,
        tls
            ? OutgoingConnectionBuilder::<Object>managedPersistentHttp2WithResult
            : OutgoingConnectionBuilder::<Object>managedPersistentHttp2WithPriorKnowledgeAndResult,
        false);
  }

  @Test
  @Tag("http2-java-result-telemetry-tls")
  public void observesTlsResultFromAJavaTelemetryProvider() throws Exception {
    assertResponseAndContext(true, OutgoingConnectionBuilder::<Object>http2WithResult, true);
  }

  private static void assertResponseAndContext(
      boolean tls,
      Function<
              OutgoingConnectionBuilder,
              Flow<Pair<HttpRequest, Object>, Pair<HttpResponseResult, Object>, ?>>
          toConnection,
      boolean observeResult)
      throws Exception {
    ActorSystem system =
        observeResult
            ? ActorSystem.create(
                "java-http2-results",
                ConfigFactory.parseMap(
                        Map.of(
                            "pekko.http.http2-telemetry-class",
                            JavaResultTelemetry.class.getName()))
                    .withFallback(ConfigFactory.load()))
            : ActorSystem.create("java-http2-results");
    try {
      Optional<ResultObservation> observation =
          observeResult ? Optional.of(new ResultObservation(system)) : Optional.empty();
      Http http = Http.get(system);
      ServerBuilder server = http.newServerAt("127.0.0.1", 0);
      ServerBuilder builder =
          tls ? server.enableHttps(ExampleHttpContexts.getExampleServerContext()) : server;
      ServerBinding binding =
          builder
              .bindSync(
                  request ->
                      HttpResponse.create()
                          .withStatus(StatusCodes.TOO_MANY_REQUESTS)
                          .withEntity(HttpEntities.create("retry later")))
              .toCompletableFuture()
              .get(5, SECONDS);

      try {
        OutgoingConnectionBuilder client =
            tls
                ? http.connectionTo("pekko.example.org")
                    .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext())
                    .withClientConnectionSettings(
                        ClientConnectionSettings.create(system)
                            .withTransport(
                                ClientTransport.fromScala(
                                    ExampleHttpContexts.proxyTransport(binding.localAddress()))))
                : http.connectionTo("127.0.0.1").toPort(binding.localAddress().getPort());
        Object context = new Object();
        Materializer materializer = SystemMaterializer.get(system).materializer();
        var observed =
            Source.single(Pair.create(HttpRequest.GET("/result"), context))
                .via(toConnection.apply(client))
                .mapAsync(
                    1,
                    result ->
                        result
                            .first()
                            .getResponse()
                            .entity()
                            .toStrict(5000, materializer)
                            .thenApply(
                                entity -> Pair.create(result, entity.getData().utf8String())))
                .runWith(Sink.head(), materializer)
                .toCompletableFuture()
                .get(5, SECONDS);

        HttpResponseResult outcome = observed.first().first();
        assertSame(context, observed.first().second());
        assertTrue(outcome.isSuccess());
        assertEquals(StatusCodes.TOO_MANY_REQUESTS, outcome.getResponse().status());
        assertEquals("HTTP/2.0", outcome.getResponse().protocol().value());
        assertEquals("retry later", observed.second());
        observation.ifPresent(ResultObservation::assertTlsResult);
      } finally {
        binding.terminate(Duration.ofSeconds(1)).toCompletableFuture().get(5, SECONDS);
      }
    } finally {
      TestKit.shutdownActorSystem(system);
    }
  }

  @Test
  public void managedFailurePreservesContext() throws Exception {
    ActorSystem system = ActorSystem.create("java-http2-managed-failure");
    boolean terminated = false;
    try {
      Http http = Http.get(system);
      CompletableFuture<HttpResponse> never = new CompletableFuture<>();
      java.util.concurrent.CountDownLatch handlerInvoked =
          new java.util.concurrent.CountDownLatch(1);
      ServerBinding binding =
          http.newServerAt("127.0.0.1", 0)
              .bind(
                  (Function<HttpRequest, CompletionStage<HttpResponse>>)
                      request -> {
                        handlerInvoked.countDown();
                        return never;
                      })
              .toCompletableFuture()
              .get(5, SECONDS);
      try {
        Object context = new Object();
        Materializer materializer = SystemMaterializer.get(system).materializer();
        CompletionStage<Pair<HttpResponseResult, Object>> result =
            Source.single(Pair.create(HttpRequest.GET("/never"), context))
                .via(
                    http.connectionTo("127.0.0.1")
                        .toPort(binding.localAddress().getPort())
                        .managedPersistentHttp2WithPriorKnowledgeAndResult())
                .runWith(Sink.head(), materializer);

        assertTrue(handlerInvoked.await(5, SECONDS));
        binding.terminate(Duration.ofSeconds(1)).toCompletableFuture().get(5, SECONDS);
        terminated = true;

        Pair<HttpResponseResult, Object> observed = result.toCompletableFuture().get(10, SECONDS);
        assertSame(context, observed.second());
        assertTrue(observed.first().isFailure());
        assertTrue(observed.first().getFailure() != null);
      } finally {
        if (!terminated) {
          binding.terminate(Duration.ofSeconds(1)).toCompletableFuture().get(5, SECONDS);
        }
      }
    } finally {
      TestKit.shutdownActorSystem(system);
    }
  }

  @Test
  public void tellsUnprocessedAndUncertainRequestsApartAfterAGoAway() throws Exception {
    ActorSystem system = ActorSystem.create("java-direct-http2-goaway");
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      CompletableFuture<Void> peer =
          CompletableFuture.runAsync(() -> acceptOnlyTheFirstOfTwoRequests(server));
      Map<String, HttpResponseResult> results =
          Source.from(
                  List.of(
                      Pair.create(HttpRequest.GET("/uncertain"), "uncertain"),
                      Pair.create(HttpRequest.GET("/excluded"), "excluded")))
              .via(
                  Http.get(system)
                      .connectionTo("127.0.0.1")
                      .toPort(server.getLocalPort())
                      .<String>http2WithPriorKnowledgeAndResult())
              .runWith(Sink.seq(), system)
              .toCompletableFuture()
              .get(5, SECONDS)
              .stream()
              .collect(Collectors.toMap(Pair::second, Pair::first));

      assertEquals(2, results.size());
      GoAwayUncertainStreamException uncertain =
          assertInstanceOf(
              GoAwayUncertainStreamException.class, results.get("uncertain").getFailure());
      assertEquals(1, uncertain.streamId());
      GoAwayExcludedStreamException excluded =
          assertInstanceOf(
              GoAwayExcludedStreamException.class, results.get("excluded").getFailure());
      assertEquals(3, excluded.streamId());
      peer.get(5, SECONDS);
    } finally {
      TestKit.shutdownActorSystem(system);
    }
  }

  /** Sends a GOAWAY with last stream ID 1 after the requests on streams 1 and 3, then closes. */
  private static void acceptOnlyTheFirstOfTwoRequests(ServerSocket server) {
    try (Socket socket = server.accept()) {
      DataInputStream in = new DataInputStream(socket.getInputStream());
      in.readFully(new byte[24]); // connection preface
      socket.getOutputStream().write(new byte[] {0, 0, 0, 4, 0, 0, 0, 0, 0}); // SETTINGS
      int lastRequest = 0;
      while (lastRequest < 3) {
        int lengthAndType = in.readInt();
        in.readByte(); // flags
        int streamId = in.readInt();
        in.readFully(new byte[lengthAndType >>> 8]);
        if ((lengthAndType & 0xff) == 1) lastRequest = streamId; // HEADERS
      }
      socket
          .getOutputStream()
          .write(new byte[] {0, 0, 8, 7, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0}); // GOAWAY
      socket.shutdownOutput();
      in.readAllBytes(); // closing with unread data would reset the connection
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static final class ResultObservation {
    private final TestKit requests;
    private final TestKit responses;

    private ResultObservation(ActorSystem system) {
      requests = new TestKit(system);
      responses = new TestKit(system);
      system.eventStream().subscribe(requests.getRef(), RequestMetadata.class);
      system.eventStream().subscribe(responses.getRef(), ObservedResponse.class);
    }

    private void assertTlsResult() {
      RequestMetadata request =
          requests.expectMsgClass(Duration.ofSeconds(5), RequestMetadata.class);
      assertEquals(HttpMethods.GET, request.getMethod());
      assertEquals("/result", request.getUri().toString());
      // The proxy transport only redirects the physical socket to the ephemeral loopback port.
      assertEquals("pekko.example.org", request.getTarget().getHostString());
      assertEquals(443, request.getTarget().getPort());
      assertTrue(request.isSecure());

      ObservedResponse response =
          responses.expectMsgClass(Duration.ofSeconds(5), ObservedResponse.class);
      assertEquals("/result", response.token);
      assertEquals(StatusCodes.TOO_MANY_REQUESTS, response.metadata.getStatus());
      assertEquals("HTTP/2.0", response.metadata.getProtocol().value());
    }
  }

  private static final class ObservedResponse {
    private final String token;
    private final ResponseMetadata metadata;

    private ObservedResponse(String token, ResponseMetadata metadata) {
      this.token = token;
      this.metadata = metadata;
    }
  }

  public static final class JavaResultTelemetry
      implements TelemetrySpi, Http2ClientResultTelemetry<String> {
    private final ActorSystem system;

    public JavaResultTelemetry(ActorSystem system) {
      this.system = system;
    }

    @Override
    public String onRequest(RequestMetadata request) {
      system.eventStream().publish(request);
      return request.getUri().toString();
    }

    @Override
    public void onResponse(String token, ResponseMetadata response) {
      system.eventStream().publish(new ObservedResponse(token, response));
    }

    @Override
    public void onFailure(String token, Throwable cause) {
      // This provider is used only by the successful-result test.
    }

    @Override
    public BidiFlow<
            org.apache.pekko.http.scaladsl.model.HttpRequest,
            org.apache.pekko.http.scaladsl.model.HttpRequest,
            org.apache.pekko.http.scaladsl.model.HttpResponse,
            org.apache.pekko.http.scaladsl.model.HttpResponse,
            NotUsed>
        client() {
      throw new AssertionError("The legacy client telemetry flow must not be used for results");
    }

    @Override
    public org.apache.pekko.stream.scaladsl.Flow<
            Tcp.IncomingConnection, Tcp.IncomingConnection, NotUsed>
        serverBinding() {
      return Flow.of(Tcp.IncomingConnection.class).asScala();
    }

    @Override
    public BidiFlow<
            org.apache.pekko.http.scaladsl.model.HttpResponse,
            org.apache.pekko.http.scaladsl.model.HttpResponse,
            org.apache.pekko.http.scaladsl.model.HttpRequest,
            org.apache.pekko.http.scaladsl.model.HttpRequest,
            NotUsed>
        serverConnection() {
      return BidiFlow.identity();
    }
  }
}
