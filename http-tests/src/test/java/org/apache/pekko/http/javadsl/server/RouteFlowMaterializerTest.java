/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.http.javadsl.server;

import static org.apache.pekko.http.javadsl.server.Directives.complete;
import static org.apache.pekko.http.javadsl.server.Directives.extractExecutionContext;
import static org.apache.pekko.http.javadsl.server.Directives.extractMaterializer;
import static org.apache.pekko.http.javadsl.server.Directives.get;
import static org.apache.pekko.http.javadsl.server.Directives.onSuccess;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.pekko.NotUsed;
import org.apache.pekko.http.ServerBindingContext;
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.ServerBinding;
import org.apache.pekko.http.javadsl.ServerBuilder;
import org.apache.pekko.http.javadsl.model.HttpMethods;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.http.javadsl.settings.ServerSettings;
import org.apache.pekko.http.javadsl.testkit.JUnitJupiterRouteTest;
import org.apache.pekko.japi.function.Function;
import org.apache.pekko.stream.ActorAttributes;
import org.apache.pekko.stream.Materializer;
import org.apache.pekko.stream.SystemMaterializer;
import org.apache.pekko.stream.javadsl.Flow;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;
import org.junit.jupiter.api.Test;

public class RouteFlowMaterializerTest extends JUnitJupiterRouteTest {

  private final Route route =
      extractMaterializer(m -> complete(String.valueOf(System.identityHashCode(m))));

  private String runFlow(Flow<HttpRequest, HttpResponse, NotUsed> flow, Materializer mat)
      throws Exception {
    CompletionStage<HttpResponse> response =
        Source.single(HttpRequest.GET("/")).via(flow).runWith(Sink.head(), mat);
    return response
        .toCompletableFuture()
        .get(5, TimeUnit.SECONDS)
        .entity()
        .toStrict(5000, mat)
        .toCompletableFuture()
        .get(5, TimeUnit.SECONDS)
        .getData()
        .utf8String();
  }

  @Test
  public void flowUsesTheGivenMaterializer() throws Exception {
    Materializer custom = Materializer.createMaterializer(system());
    try (AutoCloseable closeMaterializer = custom::shutdown) {
      assertEquals(
          String.valueOf(System.identityHashCode(custom)),
          runFlow(route.flow(system(), custom), custom));
    }
  }

  @Test
  public void flowWithoutMaterializerUsesTheSystemMaterializer() throws Exception {
    Materializer systemMaterializer = SystemMaterializer.get(system()).materializer();
    assertEquals(
        String.valueOf(System.identityHashCode(systemMaterializer)),
        runFlow(route.flow(system()), systemMaterializer));
  }

  @Test
  public void boundRouteUsesTheGivenMaterializer() throws Exception {
    Materializer custom = Materializer.createMaterializer(system());
    try (AutoCloseable closeMaterializer = custom::shutdown) {
      assertBoundRouteMaterializer(
          Http.get(system()).newServerAt("127.0.0.1", 0).withMaterializer(custom), custom);
    }
  }

  @Test
  public void boundRouteWithoutMaterializerUsesTheSystemMaterializer() throws Exception {
    assertBoundRouteMaterializer(
        Http.get(system()).newServerAt("127.0.0.1", 0),
        SystemMaterializer.get(system()).materializer());
  }

  @Test
  public void contextualRouteUsesTheConfiguredMaterializerAndExecutor() throws Exception {
    Materializer custom = Materializer.createMaterializer(system());
    final String threadName = "contextual-java-route";
    ExecutorService executor =
        Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, threadName));

    try (AutoCloseable closeMaterializer = custom::shutdown;
        AutoCloseable closeExecutor = executor::shutdownNow) {
      AtomicReference<Materializer> observed = new AtomicReference<>();
      CompletableFuture<String> entered = new CompletableFuture<>();
      CompletableFuture<String> pending = new CompletableFuture<>();
      Route inspect =
          extractMaterializer(
              mat -> {
                observed.set(mat);
                final String entry = Thread.currentThread().getName();
                entered.complete(entry);
                return onSuccess(
                    pending,
                    value ->
                        complete(value + "/" + entry + "/" + Thread.currentThread().getName()));
              });
      ServerBinding binding =
          Http.get(system())
              .newContextualServerAt("127.0.0.1", 0)
              .withMaterializer(custom)
              .bindWithHandlerFactory(
                  executor,
                  context -> {
                    assertSame(executor, context.getExecutor());
                    assertSame(custom, context.getMaterializer());
                    return inspect.handlerFactory().apply(context);
                  })
              .toCompletableFuture()
              .get(5, TimeUnit.SECONDS);
      // Finish the pending handler first, then stop the client pool before the listener.
      try (AutoCloseable closeBinding = () -> terminate(binding);
          AutoCloseable closePools = this::shutdownClientPools;
          AutoCloseable completePending = () -> pending.complete("cleanup")) {
        CompletableFuture<HttpResponse> responseFuture =
            Http.get(system())
                .singleRequest(
                    HttpRequest.GET("http://127.0.0.1:" + binding.localAddress().getPort()))
                .toCompletableFuture();
        assertEquals(threadName, entered.get(5, TimeUnit.SECONDS));
        // A no-op queued behind route entry ensures onSuccess has attached to the pending stage.
        executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
        pending.complete("ok");
        assertEquals(
            "ok/" + threadName + "/" + threadName,
            responseBody(responseFuture.get(5, TimeUnit.SECONDS)));
        assertSame(custom, observed.get());
      }
    }
  }

  @Test
  public void contextualRouteInheritsMaterializerDispatcherWhenNoExecutorIsSelected()
      throws Exception {
    String dispatcherId = "pekko.actor.default-blocking-io-dispatcher";
    Materializer custom =
        Materializer.createMaterializer(system(), ActorAttributes.dispatcher(dispatcherId));
    try (AutoCloseable closeMaterializer = custom::shutdown) {
      Route inspect =
          extractExecutionContext(
              ec -> {
                assertSame(system().dispatchers().lookup(dispatcherId), ec);
                return complete("ok");
              });
      ServerBinding binding =
          Http.get(system())
              .newContextualServerAt("127.0.0.1", 0)
              .withMaterializer(custom)
              .bindWithHandlerFactory(
                  context -> {
                    assertSame(custom.executionContext(), context.getExecutor());
                    return inspect.handlerFactory().apply(context);
                  })
              .toCompletableFuture()
              .get(5, TimeUnit.SECONDS);
      try (AutoCloseable closeBinding = () -> unbind(binding);
          AutoCloseable closePools = this::shutdownClientPools) {
        assertEquals("ok", boundResponseBody(binding));
      }
    }
  }

  @Test
  public void contextualRawBindingAcceptsAPretypedFactory() throws Exception {
    Materializer custom = Materializer.createMaterializer(system());
    String threadName = "contextual-java-raw";
    ExecutorService executor =
        Executors.newSingleThreadExecutor(task -> new Thread(task, threadName));
    try (AutoCloseable closeMaterializer = custom::shutdown;
        AutoCloseable closeExecutor = executor::shutdownNow) {
      Function<Object, Function<Object, CompletableFuture<? extends HttpResponse>>> factory =
          value -> {
            ServerBindingContext context = (ServerBindingContext) value;
            assertSame(custom, context.getMaterializer());
            assertSame(executor, context.getExecutor());
            return request -> {
              assertEquals(HttpMethods.GET, ((HttpRequest) request).method());
              return CompletableFuture.completedFuture(
                  HttpResponse.create().withEntity(Thread.currentThread().getName()));
            };
          };
      ServerBinding binding =
          Http.get(system())
              .newContextualServerAt("127.0.0.1", 0)
              .withMaterializer(custom)
              .bindWithHandlerFactory(executor, factory)
              .toCompletableFuture()
              .get(5, TimeUnit.SECONDS);
      try (AutoCloseable closeBinding = () -> terminate(binding);
          AutoCloseable closePools = this::shutdownClientPools) {
        assertEquals(threadName, boundResponseBody(binding));
      }
    }
  }

  @Test
  public void detachedRouteHandlerUsesBothExplicitResources() throws Exception {
    Materializer custom = Materializer.createMaterializer(system());
    String threadName = "detached-java-route";
    ExecutorService executor =
        Executors.newSingleThreadExecutor(task -> new Thread(task, threadName));
    CompletableFuture<String> pending = new CompletableFuture<>();
    try (AutoCloseable closeMaterializer = custom::shutdown;
        AutoCloseable closeExecutor = executor::shutdownNow;
        AutoCloseable completePending = () -> pending.complete("cleanup")) {
      CompletableFuture<String> entered = new CompletableFuture<>();
      Route inspect =
          extractMaterializer(
              mat -> {
                assertSame(custom, mat);
                entered.complete(Thread.currentThread().getName());
                return onSuccess(
                    pending, value -> complete(value + "/" + Thread.currentThread().getName()));
              });
      CompletionStage<HttpResponse> result =
          inspect.functionOn(system(), custom, executor).apply(HttpRequest.GET("/"));
      assertEquals(threadName, entered.get(5, TimeUnit.SECONDS));
      // The executor fence lets the route attach onSuccess while the stage is still incomplete.
      executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
      pending.complete("ok");
      assertEquals(
          "ok/" + threadName, responseBody(result.toCompletableFuture().get(5, TimeUnit.SECONDS)));
    }
  }

  @Test
  public void contextualRouteHonorsTransparentHeadRequestsSetting() throws Exception {
    Materializer custom = Materializer.createMaterializer(system());
    ExecutorService executor = Executors.newSingleThreadExecutor();
    Route getOnly = get(() -> complete("report"));
    ServerSettings baseSettings = ServerSettings.create(system()).withEnableHttp2(false);

    try (AutoCloseable closeMaterializer = custom::shutdown;
        AutoCloseable closeExecutor = executor::shutdownNow;
        AutoCloseable closePools = this::shutdownClientPools) {
      ServerBinding enabledExplicit =
          Http.get(system())
              .newContextualServerAt("127.0.0.1", 0)
              .withMaterializer(custom)
              .withSettings(baseSettings.withTransparentHeadRequests(true))
              .bindWithHandlerFactory(executor, getOnly.handlerFactory())
              .toCompletableFuture()
              .get(5, TimeUnit.SECONDS);
      try (AutoCloseable closeBinding = () -> terminate(enabledExplicit)) {
        assertAllowedMethods(enabledExplicit, "GET, HEAD");
      }

      ServerBinding disabledExplicit =
          Http.get(system())
              .newContextualServerAt("127.0.0.1", 0)
              .withMaterializer(custom)
              .withSettings(baseSettings.withTransparentHeadRequests(false))
              .bindWithHandlerFactory(executor, getOnly.handlerFactory())
              .toCompletableFuture()
              .get(5, TimeUnit.SECONDS);
      try (AutoCloseable closeBinding = () -> terminate(disabledExplicit)) {
        assertAllowedMethods(disabledExplicit, "GET");
      }

      ServerBinding enabledInherited =
          Http.get(system())
              .newContextualServerAt("127.0.0.1", 0)
              .withMaterializer(custom)
              .withSettings(baseSettings.withTransparentHeadRequests(true))
              .bindWithHandlerFactory(getOnly.handlerFactory())
              .toCompletableFuture()
              .get(5, TimeUnit.SECONDS);
      try (AutoCloseable closeBinding = () -> terminate(enabledInherited)) {
        assertAllowedMethods(enabledInherited, "GET, HEAD");
      }

      Function<HttpRequest, CompletionStage<HttpResponse>> detached =
          getOnly.functionOn(system(), custom, executor);
      ServerBinding enabledDetached =
          Http.get(system())
              .newServerAt("127.0.0.1", 0)
              .withMaterializer(custom)
              .withSettings(baseSettings.withTransparentHeadRequests(true))
              .bind(detached)
              .toCompletableFuture()
              .get(5, TimeUnit.SECONDS);
      try (AutoCloseable closeEnabled = () -> terminate(enabledDetached)) {
        ServerBinding disabledDetached =
            Http.get(system())
                .newServerAt("127.0.0.1", 0)
                .withMaterializer(custom)
                .withSettings(baseSettings.withTransparentHeadRequests(false))
                .bind(detached)
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
        try (AutoCloseable closeDisabled = () -> terminate(disabledDetached)) {
          assertAllowedMethods(enabledDetached, "GET, HEAD");
          assertAllowedMethods(disabledDetached, "GET");
        }
      }
    }
  }

  private void assertAllowedMethods(ServerBinding binding, String expected) throws Exception {
    HttpResponse response =
        Http.get(system())
            .singleRequest(
                HttpRequest.POST("http://127.0.0.1:" + binding.localAddress().getPort() + "/"))
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS);
    response
        .discardEntityBytes(materializer())
        .completionStage()
        .toCompletableFuture()
        .get(5, TimeUnit.SECONDS);
    assertEquals(405, response.status().intValue());
    assertEquals(expected, response.getHeader("Allow").orElseThrow().value());
  }

  private String boundResponseBody(ServerBinding binding) throws Exception {
    HttpResponse response =
        Http.get(system())
            .singleRequest(HttpRequest.GET("http://127.0.0.1:" + binding.localAddress().getPort()))
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS);
    return responseBody(response);
  }

  private String responseBody(HttpResponse response) throws Exception {
    String body =
        response
            .entity()
            .toStrict(5000, materializer())
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS)
            .getData()
            .utf8String();
    assertEquals(200, response.status().intValue());
    return body;
  }

  private void shutdownClientPools() throws Exception {
    Http.get(system()).shutdownAllConnectionPools().toCompletableFuture().get(5, TimeUnit.SECONDS);
  }

  private static void unbind(ServerBinding binding) throws Exception {
    binding.unbind().toCompletableFuture().get(5, TimeUnit.SECONDS);
  }

  private static void terminate(ServerBinding binding) throws Exception {
    binding.terminate(Duration.ofSeconds(3)).toCompletableFuture().get(5, TimeUnit.SECONDS);
  }

  private void assertBoundRouteMaterializer(ServerBuilder builder, Materializer expected)
      throws Exception {
    AtomicReference<Materializer> observed = new AtomicReference<>();
    Route inspect =
        extractMaterializer(
            materializer -> {
              observed.set(materializer);
              return complete("ok");
            });
    ServerBinding binding = builder.bind(inspect).toCompletableFuture().get(5, TimeUnit.SECONDS);
    try (AutoCloseable closeBinding = () -> unbind(binding);
        AutoCloseable closePools = this::shutdownClientPools) {
      assertEquals("ok", boundResponseBody(binding));
      assertSame(expected, observed.get());
    }
  }
}
