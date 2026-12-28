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

import static org.apache.pekko.http.javadsl.server.Directives.*;
import static org.apache.pekko.http.javadsl.server.PathMatchers.*;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.model.headers.Authorization;
import org.apache.pekko.http.javadsl.model.headers.BasicHttpCredentials;
import org.apache.pekko.http.javadsl.model.headers.HttpChallenge;
import org.apache.pekko.http.javadsl.model.headers.RawHeader;
import org.apache.pekko.http.javadsl.server.*;
import org.apache.pekko.http.javadsl.server.directives.SecurityDirectives.ProvidedCredentials;
import org.apache.pekko.http.javadsl.testkit.*;
import org.apache.pekko.japi.pf.PFBuilder;
import org.junit.jupiter.api.Test;
import scala.util.Left;
import scala.util.Right;

public class SecurityDirectivesTest extends JUnitJupiterRouteTest {

  // These authenticators don't have to be async; they're just written that way to test the API.
  private CompletionStage<Optional<String>> authenticateUser(Optional<ProvidedCredentials> creds) {
    return CompletableFuture.completedFuture(
        creds.filter(c -> c.identifier().equals("sina") && c.verify("1234")).map(c -> "sina"));
  }

  private CompletionStage<Optional<String>> authenticateToken(Optional<ProvidedCredentials> creds) {
    System.out.println(creds);

    return CompletableFuture.completedFuture(
        creds.filter(c -> c.verify("myToken")).map(c -> "myToken"));
  }

  private Optional<String> authenticateUserSync(Optional<ProvidedCredentials> creds) {
    return creds.filter(c -> c.identifier().equals("sina") && c.verify("1234")).map(c -> "sina");
  }

  public Route securedRoute(String identifier) {
    return complete("Identified as " + identifier + "!");
  }

  TestRoute route =
      testRoute(
          path(
              "basicSecure",
              () ->
                  authenticateBasicAsync("test-realm", this::authenticateUser, this::securedRoute)),
          path(
              "oauthSecure",
              () ->
                  authenticateOAuth2Async(
                      "test-realm", this::authenticateToken, this::securedRoute)),
          path(
              segment("authorize").slash(integerSegment()),
              (n) -> authorize(() -> n == 1, () -> complete("authorized"))),
          path(
              segment("authorizeAsync").slash(integerSegment()),
              (n) ->
                  authorizeAsync(
                      () -> CompletableFuture.completedFuture(n == 1),
                      () -> complete("authorized"))),
          path(
              segment("authorizeWithRequestContext").slash(integerSegment()),
              (n) -> authorizeWithRequestContext((ctx) -> n == 1, () -> complete("authorized"))),
          path(
              segment("authorizeAsyncWithRequestContext").slash(integerSegment()),
              (n) ->
                  authorizeAsyncWithRequestContext(
                      (ctx) -> CompletableFuture.completedFuture(n == 1),
                      () -> complete("authorized"))));

  @Test
  public void testCorrectUser() {
    HttpRequest authenticatedRequest =
        HttpRequest.GET("/basicSecure").addHeader(Authorization.basic("sina", "1234"));

    route
        .run(authenticatedRequest)
        .assertStatusCode(StatusCodes.OK)
        .assertEntity("Identified as sina!");
  }

  @Test
  public void testCorrectToken() {
    HttpRequest authenticatedRequest =
        HttpRequest.GET("/oauthSecure").addHeader(Authorization.oauth2("myToken"));

    route
        .run(authenticatedRequest)
        .assertStatusCode(StatusCodes.OK)
        .assertEntity("Identified as myToken!");
  }

  @Test
  public void testRejectAnonymousAccess() {
    route
        .run(HttpRequest.GET("/basicSecure"))
        .assertStatusCode(StatusCodes.UNAUTHORIZED)
        .assertEntity(
            "The resource requires authentication, which was not supplied with the request")
        .assertHeaderExists("WWW-Authenticate", "Basic realm=\"test-realm\",charset=UTF-8");
  }

  @Test
  public void testRejectUnknownUser() {
    HttpRequest authenticatedRequest =
        HttpRequest.GET("/basicSecure").addHeader(Authorization.basic("joe", "0000"));

    route
        .run(authenticatedRequest)
        .assertStatusCode(StatusCodes.UNAUTHORIZED)
        .assertEntity("The supplied authentication is invalid");
  }

  @Test
  public void testRejectWrongPassword() {
    HttpRequest authenticatedRequest =
        HttpRequest.GET("/basicSecure").addHeader(Authorization.basic("sina", "1235"));

    route
        .run(authenticatedRequest)
        .assertStatusCode(StatusCodes.UNAUTHORIZED)
        .assertEntity("The supplied authentication is invalid");
  }

  @Test
  public void testOptionalAuthenticationRejectsUnusableCredentials() {
    TestRoute route =
        testRoute(
            authenticateBasicOptional(
                "test-realm",
                this::authenticateUserSync,
                user -> complete("Identified as " + user.orElse("nobody") + "!")));

    route
        .run(HttpRequest.GET("/"))
        .assertStatusCode(StatusCodes.OK)
        .assertEntity("Identified as nobody!");

    route
        .run(HttpRequest.GET("/").addHeader(Authorization.basic("sina", "1234")))
        .assertStatusCode(StatusCodes.OK)
        .assertEntity("Identified as sina!");

    // Credentials of another scheme are not looked at, so the request is anonymous.
    route
        .run(HttpRequest.GET("/").addHeader(Authorization.oauth2("myToken")))
        .assertStatusCode(StatusCodes.OK)
        .assertEntity("Identified as nobody!");

    // Basic credentials that could not be parsed are not a request without credentials.
    route
        .run(HttpRequest.GET("/").addHeader(RawHeader.create("Authorization", "Basic !!!")))
        .assertStatusCode(StatusCodes.UNAUTHORIZED)
        .assertEntity("The supplied authentication is invalid")
        .assertHeaderExists("WWW-Authenticate", "Basic realm=\"test-realm\",charset=UTF-8");
  }

  @Test
  public void testAuthenticateOrRejectWithChallenge() {
    TestRoute route =
        testRoute(
            path(
                "basicSecure",
                () ->
                    authenticateOrRejectWithChallenge(
                        BasicHttpCredentials.class,
                        cred -> {
                          if (cred.isPresent()) {
                            return CompletableFuture.completedFuture(
                                Right.apply(cred.get().token()));
                          } else {
                            return CompletableFuture.completedFuture(
                                Left.apply(HttpChallenge.createBasic("test-realm")));
                          }
                        },
                        this::securedRoute)));

    Authorization auth = Authorization.basic("sina", "1234");
    HttpRequest authenticatedRequest = HttpRequest.GET("/basicSecure").addHeader(auth);

    route
        .run(authenticatedRequest)
        .assertStatusCode(StatusCodes.OK)
        .assertEntity("Identified as " + auth.credentials().token() + "!");
  }

  @Test
  public void testAuthorize() {
    route
        .run(HttpRequest.GET("/authorize/1"))
        .assertStatusCode(StatusCodes.OK)
        .assertEntity("authorized");

    route.run(HttpRequest.GET("/authorize/0")).assertStatusCode(StatusCodes.FORBIDDEN);
  }

  @Test
  public void testAuthorizeAsync() {
    route
        .run(HttpRequest.GET("/authorizeAsync/1"))
        .assertStatusCode(StatusCodes.OK)
        .assertEntity("authorized");

    route.run(HttpRequest.GET("/authorizeAsync/0")).assertStatusCode(StatusCodes.FORBIDDEN);
  }

  @Test
  public void testAuthorizeWithRequestContext() {
    route
        .run(HttpRequest.GET("/authorizeWithRequestContext/1"))
        .assertStatusCode(StatusCodes.OK)
        .assertEntity("authorized");

    route
        .run(HttpRequest.GET("/authorizeWithRequestContext/0"))
        .assertStatusCode(StatusCodes.FORBIDDEN);
  }

  @Test
  public void testAuthorizeAsyncWithRequestContext() {
    route
        .run(HttpRequest.GET("/authorizeAsyncWithRequestContext/1"))
        .assertStatusCode(StatusCodes.OK)
        .assertEntity("authorized");

    route
        .run(HttpRequest.GET("/authorizeAsyncWithRequestContext/0"))
        .assertStatusCode(StatusCodes.FORBIDDEN);
  }

  private static <T> CompletionStage<T> failingStage() {
    // supplyAsync wraps the exception in a CompletionException, which must be unwrapped
    return CompletableFuture.supplyAsync(
        () -> {
          throw new IllegalStateException("boom");
        });
  }

  @Test
  public void testAsyncAuthenticatorsPassOriginalFailureToExceptionHandler() {
    final ExceptionHandler handler =
        ExceptionHandler.newBuilder()
            .match(IllegalStateException.class, e -> complete(StatusCodes.CONFLICT, e.getMessage()))
            .build();
    final TestRoute failing =
        testRoute(
            handleExceptions(
                handler,
                () ->
                    concat(
                        path(
                            "basic",
                            () ->
                                authenticateBasicAsync(
                                    "realm", c -> failingStage(), (String s) -> complete(s))),
                        path(
                            "basicPF",
                            () ->
                                authenticateBasicPFAsync(
                                    "realm",
                                    new PFBuilder<
                                            Optional<ProvidedCredentials>,
                                            CompletionStage<String>>()
                                        .matchAny(c -> failingStage())
                                        .build(),
                                    (String s) -> complete(s))),
                        path(
                            "basicOptional",
                            () ->
                                authenticateBasicAsyncOptional(
                                    "realm",
                                    c -> failingStage(),
                                    (Optional<String> s) -> complete(s.toString()))),
                        path(
                            "oauth2",
                            () ->
                                authenticateOAuth2Async(
                                    "realm", c -> failingStage(), (String s) -> complete(s))),
                        path(
                            "oauth2Optional",
                            () ->
                                authenticateOAuth2AsyncOptional(
                                    "realm",
                                    c -> failingStage(),
                                    (Optional<String> s) -> complete(s.toString()))),
                        path(
                            "challenge",
                            () ->
                                authenticateOrRejectWithChallenge(
                                    c -> SecurityDirectivesTest.failingStage(),
                                    (String s) -> complete(s))),
                        path(
                            "challengeWithType",
                            () ->
                                authenticateOrRejectWithChallenge(
                                    BasicHttpCredentials.class,
                                    c -> SecurityDirectivesTest.failingStage(),
                                    (String s) -> complete(s))))));

    for (String name :
        List.of(
            "basic",
            "basicPF",
            "basicOptional",
            "oauth2",
            "oauth2Optional",
            "challenge",
            "challengeWithType")) {
      failing
          .run(HttpRequest.GET("/" + name))
          .assertStatusCode(StatusCodes.CONFLICT)
          .assertEntity("boom");
    }
  }
}
