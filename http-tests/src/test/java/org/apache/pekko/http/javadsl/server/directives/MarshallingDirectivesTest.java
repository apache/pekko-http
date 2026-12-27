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

package org.apache.pekko.http.javadsl.server.directives;

import static org.apache.pekko.http.javadsl.server.Directives.entity;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.apache.pekko.http.javadsl.model.HttpEntity;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.server.Directives;
import org.apache.pekko.http.javadsl.server.Rejection;
import org.apache.pekko.http.javadsl.server.ValidationRejection;
import org.apache.pekko.http.javadsl.testkit.JUnitJupiterRouteTest;
import org.apache.pekko.http.javadsl.testkit.TestRoute;
import org.apache.pekko.http.javadsl.unmarshalling.Unmarshaller;
import org.junit.jupiter.api.Test;

public class MarshallingDirectivesTest extends JUnitJupiterRouteTest {

  @Test
  public void testEntityAsString() {
    TestRoute route = testRoute(entity(Unmarshaller.entityToString(), Directives::complete));

    HttpRequest request = HttpRequest.POST("/").withEntity("abcdef");
    route.run(request).assertStatusCode(StatusCodes.OK).assertEntity("abcdef");
  }

  private static CompletionStage<String> failingStage() {
    // supplyAsync wraps the exception in a CompletionException, which must be unwrapped
    return CompletableFuture.supplyAsync(
        () -> {
          throw new IllegalArgumentException("invalid value");
        });
  }

  private void assertValidationRejection(Unmarshaller<HttpEntity, String> unmarshaller) {
    Rejection rejection =
        testRoute(entity(unmarshaller, Directives::complete))
            .runWithRejections(HttpRequest.POST("/").withEntity("abcdef"))
            .rejection();
    assertEquals("invalid value", assertInstanceOf(ValidationRejection.class, rejection).message());
  }

  @Test
  public void testEntityWithFailingAsyncUnmarshaller() {
    assertValidationRejection(Unmarshaller.async(e -> failingStage()));
    assertValidationRejection(Unmarshaller.entityToString().flatMap(s -> failingStage()));
  }

  @Test
  public void testPathSegmentWithFailingAsyncUnmarshaller() {
    Unmarshaller<String, String> unmarshaller = Unmarshaller.async(s -> failingStage());
    testRoute(Directives.pathPrefix(unmarshaller, Directives::complete))
        .runWithRejections(HttpRequest.GET("/abc"))
        .assertRejections();
  }
}
