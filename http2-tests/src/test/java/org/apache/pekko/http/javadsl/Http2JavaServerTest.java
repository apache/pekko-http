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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.http.impl.util.ExampleHttpContexts;
import org.apache.pekko.http.javadsl.model.HttpEntities;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.settings.ClientConnectionSettings;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.japi.function.Function;
import org.apache.pekko.stream.Materializer;
import org.apache.pekko.stream.SystemMaterializer;
import org.apache.pekko.stream.javadsl.Flow;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;
import org.apache.pekko.testkit.javadsl.TestKit;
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
            : OutgoingConnectionBuilder::<Object>http2WithPriorKnowledgeAndResult);
  }

  @ParameterizedTest(name = "managed result with TLS = {0}")
  @ValueSource(booleans = {true, false})
  public void preservesManagedResponseAndContext(boolean tls) throws Exception {
    assertResponseAndContext(
        tls,
        tls
            ? OutgoingConnectionBuilder::<Object>managedPersistentHttp2WithResult
            : OutgoingConnectionBuilder::<Object>managedPersistentHttp2WithPriorKnowledgeAndResult);
  }

  private static void assertResponseAndContext(
      boolean tls,
      Function<
              OutgoingConnectionBuilder,
              Flow<Pair<HttpRequest, Object>, Pair<HttpResponseResult, Object>, ?>>
          toConnection)
      throws Exception {
    ActorSystem system = ActorSystem.create("java-http2-results");
    try {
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
}
