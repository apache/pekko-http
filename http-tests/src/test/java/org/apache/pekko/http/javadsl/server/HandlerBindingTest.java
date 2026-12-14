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

package org.apache.pekko.http.javadsl.server;

import static org.apache.pekko.http.javadsl.server.Directives.*;
import static org.apache.pekko.http.javadsl.unmarshalling.StringUnmarshallers.INTEGER;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.ServerBinding;
import org.apache.pekko.http.javadsl.ServerBuilder;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.http.javadsl.settings.ServerSettings;
import org.apache.pekko.http.javadsl.testkit.JUnitJupiterRouteTest;
import org.apache.pekko.http.javadsl.testkit.TestRouteResult;
import org.apache.pekko.japi.function.Function;
import org.junit.jupiter.api.Test;

public class HandlerBindingTest extends JUnitJupiterRouteTest {

  @Override
  public Config additionalConfig() {
    return ConfigFactory.parseString("pekko.http.server.transparent-head-requests = on");
  }

  @Test
  public void testTransparentHeadAllowInTheTestKitAndBindings() throws Exception {
    Route route = get(() -> complete("report"));
    runRoute(route, HttpRequest.POST("/"))
        .assertStatusCode(405)
        .assertHeaderExists("Allow", "GET, HEAD");

    Http http = Http.get(system());
    ServerSettings settings = ServerSettings.create(system()).withEnableHttp2(false);
    ServerBuilder builder = http.newServerAt("127.0.0.1", 0).withMaterializer(materializer());
    ServerBuilder enabled = builder.withSettings(settings.withTransparentHeadRequests(true));
    ServerBuilder disabled = builder.withSettings(settings.withTransparentHeadRequests(false));

    ServerBinding routeBinding = awaitBindingResult(enabled.bind(route));
    try {
      assertAllowedMethods(http, routeBinding, "GET, HEAD");
    } finally {
      awaitBindingResult(routeBinding.terminate(Duration.ofSeconds(1)));
    }

    Function<HttpRequest, CompletionStage<HttpResponse>> handler = route.handler(system());
    ServerBinding enabledBinding = awaitBindingResult(enabled.bind(handler));
    try {
      ServerBinding disabledBinding = awaitBindingResult(disabled.bind(handler));
      try {
        assertAllowedMethods(http, enabledBinding, "GET, HEAD");
        assertAllowedMethods(http, disabledBinding, "GET");
      } finally {
        awaitBindingResult(disabledBinding.terminate(Duration.ofSeconds(1)));
      }
    } finally {
      awaitBindingResult(enabledBinding.terminate(Duration.ofSeconds(1)));
    }
  }

  private void assertAllowedMethods(Http http, ServerBinding binding, String expected)
      throws Exception {
    HttpResponse response =
        awaitBindingResult(
            http.singleRequest(
                HttpRequest.POST("http://127.0.0.1:" + binding.localAddress().getPort() + "/")));
    awaitBindingResult(response.discardEntityBytes(materializer()).completionStage());
    assertEquals(405, response.status().intValue());
    assertEquals(expected, response.getHeader("Allow").orElseThrow().value());
  }

  private static <T> T awaitBindingResult(CompletionStage<T> result) throws Exception {
    return result.toCompletableFuture().get(5, TimeUnit.SECONDS);
  }

  @Test
  public void testHandlerWithoutExtractions() {
    Route route = complete("Ok");
    TestRouteResult response = runRoute(route, HttpRequest.GET("/"));
    response.assertEntity("Ok");
  }

  @Test
  public void testHandler1() {
    Route route = parameter("a", a -> complete("Ok " + a));
    TestRouteResult response = runRoute(route, HttpRequest.GET("?a=23"));
    response.assertStatusCode(200);
    response.assertEntity("Ok 23");
  }

  @Test
  public void testHandler2() {
    Route route =
        parameter(INTEGER, "a", a -> parameter(INTEGER, "b", b -> complete("Sum: " + (a + b))));
    TestRouteResult response = runRoute(route, HttpRequest.GET("?a=23&b=42"));
    response.assertStatusCode(200);
    response.assertEntity("Sum: 65");
  }

  public Route sum(int a, int b, int c, int d) {
    return complete("Sum: " + (a + b + c + d));
  }

  @Test
  public void testHandlerMethod() {
    Route route =
        parameter(
            INTEGER,
            "a",
            a ->
                parameter(
                    INTEGER,
                    "b",
                    b ->
                        parameter(
                            INTEGER, "c", c -> parameter(INTEGER, "d", d -> sum(a, b, c, d)))));
    TestRouteResult response = runRoute(route, HttpRequest.GET("?a=23&b=42&c=30&d=45"));
    response.assertStatusCode(200);
    response.assertEntity("Sum: 140");
  }
}
