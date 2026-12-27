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

package org.apache.pekko.http.javadsl.server.directives;

import static org.apache.pekko.http.javadsl.server.Directives.*;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.server.Rejected;
import org.apache.pekko.http.javadsl.server.Rejections;
import org.apache.pekko.http.javadsl.server.Route;
import org.apache.pekko.http.javadsl.server.RouteResult;
import org.apache.pekko.http.javadsl.server.RouteResults;
import org.apache.pekko.http.javadsl.testkit.JUnitJupiterRouteTest;
import org.apache.pekko.japi.pf.PFBuilder;
import org.junit.jupiter.api.Test;

public class BasicDirectivesTest extends JUnitJupiterRouteTest {

  private static RouteResult authorizationFailed(Rejected ignored) {
    return RouteResults.rejected(List.of(Rejections.authorizationFailed()));
  }

  private void assertOnlyRejectionsAreMapped(Route route) {
    // the partial function is not defined for a completed result, which must pass through unchanged
    runRouteUnSealed(route, HttpRequest.GET("/ok"))
        .assertStatusCode(StatusCodes.OK)
        .assertEntity("inner");
    runRouteUnSealed(route, HttpRequest.GET("/rejected"))
        .assertRejections(Rejections.authorizationFailed());
  }

  private Route inner() {
    return path("ok", () -> complete("inner"));
  }

  @Test
  public void testMapRouteResultPFKeepsResultsThePartialFunctionIsNotDefinedFor() {
    assertOnlyRejectionsAreMapped(
        mapRouteResultPF(
            new PFBuilder<RouteResult, RouteResult>()
                .match(Rejected.class, BasicDirectivesTest::authorizationFailed)
                .build(),
            this::inner));
  }

  @Test
  public void testMapRouteResultWithPFKeepsResultsThePartialFunctionIsNotDefinedFor() {
    assertOnlyRejectionsAreMapped(
        mapRouteResultWithPF(
            new PFBuilder<RouteResult, CompletionStage<RouteResult>>()
                .match(
                    Rejected.class,
                    rejected -> CompletableFuture.completedFuture(authorizationFailed(rejected)))
                .build(),
            this::inner));
  }
}
