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
import org.apache.pekko.event.Logging;
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.ServerBinding;
import org.apache.pekko.http.javadsl.ServerBuilder;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.testkit.JUnitJupiterRouteTest;
import org.apache.pekko.stream.Materializer;
import org.apache.pekko.stream.SystemMaterializer;
import org.apache.pekko.stream.javadsl.Flow;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;
import org.apache.pekko.testkit.javadsl.TestKit;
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
    try {
      assertEquals(
          String.valueOf(System.identityHashCode(custom)),
          runFlow(route.flow(system(), custom), custom));
    } finally {
      custom.shutdown();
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
  public void functionUsesTheGivenExecutorForRouteAndAsyncWork() throws Exception {
    ExecutorService executor =
        Executors.newSingleThreadExecutor(task -> new Thread(task, "java-route-executor"));
    try {
      Route inspect =
          extractExecutionContext(
              ec -> {
                String entry = Thread.currentThread().getName();
                return onSuccess(
                    CompletableFuture.supplyAsync(() -> Thread.currentThread().getName(), ec),
                    worker -> complete(entry + "/" + worker));
              });
      HttpResponse response =
          inspect
              .function(system(), executor)
              .apply(HttpRequest.GET("/"))
              .toCompletableFuture()
              .get(5, TimeUnit.SECONDS);
      assertEquals(
          "java-route-executor/java-route-executor",
          response
              .entity()
              .toStrict(5000, materializer())
              .toCompletableFuture()
              .get(5, TimeUnit.SECONDS)
              .getData()
              .utf8String());
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void functionReportsExecutionContextFailuresToTheActorSystem() throws Exception {
    TestKit logEvents = new TestKit(system());
    RuntimeException failure = new RuntimeException("reported route callback failure");
    try {
      system().eventStream().subscribe(logEvents.getRef(), Logging.Error.class);
      Route inspect =
          extractExecutionContext(
              ec -> {
                ec.reportFailure(failure);
                return complete("route-alive");
              });
      HttpResponse response =
          inspect
              .function(system(), Runnable::run)
              .apply(HttpRequest.GET("/"))
              .toCompletableFuture()
              .get(5, TimeUnit.SECONDS);
      assertEquals(StatusCodes.OK, response.status());
      assertEquals(
          "route-alive",
          response
              .entity()
              .toStrict(5000, materializer())
              .toCompletableFuture()
              .get(5, TimeUnit.SECONDS)
              .getData()
              .utf8String());
      logEvents.fishForMessage(
          Duration.ofSeconds(5),
          "the exact cause reported by the route execution context",
          event -> event instanceof Logging.Error && ((Logging.Error) event).cause() == failure);
    } finally {
      system().eventStream().unsubscribe(logEvents.getRef(), Logging.Error.class);
      system().stop(logEvents.getRef());
    }
  }

  @Test
  public void boundRouteUsesTheGivenMaterializer() throws Exception {
    Materializer custom = Materializer.createMaterializer(system());
    try {
      assertBoundRouteMaterializer(
          Http.get(system()).newServerAt("127.0.0.1", 0).withMaterializer(custom), custom);
    } finally {
      custom.shutdown();
    }
  }

  @Test
  public void boundRouteWithoutMaterializerUsesTheSystemMaterializer() throws Exception {
    assertBoundRouteMaterializer(
        Http.get(system()).newServerAt("127.0.0.1", 0),
        SystemMaterializer.get(system()).materializer());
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
    try {
      HttpResponse response =
          Http.get(system())
              .singleRequest(
                  HttpRequest.GET("http://127.0.0.1:" + binding.localAddress().getPort()))
              .toCompletableFuture()
              .get(5, TimeUnit.SECONDS);
      assertEquals(
          "ok",
          response
              .entity()
              .toStrict(5000, materializer())
              .toCompletableFuture()
              .get(5, TimeUnit.SECONDS)
              .getData()
              .utf8String());
      assertSame(expected, observed.get());
    } finally {
      binding.unbind().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }
  }
}
