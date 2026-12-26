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

package org.apache.pekko.http.javadsl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.http.impl.engine.http2.ClientStreamIds;
import org.apache.pekko.http.impl.util.ExampleHttpContexts;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.settings.ClientConnectionSettings;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.japi.function.Function;
import org.apache.pekko.stream.Attributes;
import org.apache.pekko.stream.javadsl.Keep;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;
import org.junit.jupiter.api.Test;

class Http2JavaRetirementTest {
  @Test
  void reportNormalClosureSeparatelyFromTheResponse() throws Exception {
    verifyOutcome(3, Http2ClientConnectionRetirement.NOT_RETIRED, false);
  }

  @Test
  void reportAdmissionOfTheLastLocalStream() throws Exception {
    verifyOutcome(1, Http2ClientConnectionRetirement.STREAM_IDS_EXHAUSTED, false);
  }

  @Test
  void reportNormalClosureSeparatelyFromTheResponseOverTls() throws Exception {
    verifyOutcome(3, Http2ClientConnectionRetirement.NOT_RETIRED, true);
  }

  @Test
  void reportAdmissionOfTheLastLocalStreamOverTls() throws Exception {
    verifyOutcome(1, Http2ClientConnectionRetirement.STREAM_IDS_EXHAUSTED, true);
  }

  @Test
  void reportAGracefulGoAwayBeforeTheResponse() throws Exception {
    ActorSystem system = ActorSystem.create("Http2JavaRetirementTest");
    try {
      Http http = Http.get(system);
      CompletableFuture<HttpRequest> received = new CompletableFuture<>();
      CompletableFuture<HttpResponse> reply = new CompletableFuture<>();
      Function<HttpRequest, CompletionStage<HttpResponse>> handler =
          request -> {
            received.complete(request);
            return reply;
          };
      ServerBinding binding = await(http.newServerAt("127.0.0.1", 0).bind(handler));
      Pair<Http2ClientConnection, CompletionStage<HttpResponse>> result =
          Source.single(HttpRequest.create("/accepted"))
              .concat(Source.maybe())
              .viaMat(
                  http.connectionTo("127.0.0.1")
                      .toPort(binding.localAddress().getPort())
                      .http2WithPriorKnowledgeAndRetirement(),
                  Keep.right())
              .toMat(Sink.head(), Keep.both())
              .run(system);
      await(received);
      CompletionStage<HttpTerminated> terminated = binding.terminate(Duration.ofSeconds(5));
      assertEquals(
          Http2ClientConnectionRetirement.GO_AWAY_RECEIVED, await(result.first().retirement()));
      reply.complete(HttpResponse.create().withStatus(StatusCodes.NO_CONTENT));
      assertEquals(StatusCodes.NO_CONTENT, await(result.second()).status());
      await(terminated);
    } finally {
      system.terminate();
      await(system.getWhenTerminated());
    }
  }

  @Test
  void rejectAnUnsupportedBuilder() {
    OutgoingConnectionBuilder builder =
        (OutgoingConnectionBuilder)
            Proxy.newProxyInstance(
                OutgoingConnectionBuilder.class.getClassLoader(),
                new Class<?>[] {OutgoingConnectionBuilder.class},
                (proxy, method, args) -> InvocationHandler.invokeDefault(proxy, method, args));
    assertThrows(UnsupportedOperationException.class, builder::http2WithRetirement);
    assertThrows(
        UnsupportedOperationException.class, builder::http2WithPriorKnowledgeAndRetirement);
  }

  private static void verifyOutcome(
      int lastId, Http2ClientConnectionRetirement expected, boolean tls) throws Exception {
    ActorSystem system = ActorSystem.create("Http2JavaRetirementTest");
    try {
      Http http = Http.get(system);
      ServerBuilder server = http.newServerAt("127.0.0.1", 0);
      ServerBinding binding =
          await(
              (tls ? server.enableHttps(ExampleHttpContexts.getExampleServerContext()) : server)
                  .bindSync(request -> HttpResponse.create().withStatus(StatusCodes.NO_CONTENT)));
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
        Pair<Http2ClientConnection, CompletionStage<List<HttpResponse>>> result =
            Source.single(HttpRequest.create("/normal"))
                .viaMat(
                    (tls
                            ? client.http2WithRetirement()
                            : client.http2WithPriorKnowledgeAndRetirement())
                        .addAttributes(Attributes.apply(new ClientStreamIds.Limit(lastId))),
                    Keep.right())
                .toMat(Sink.<HttpResponse>seq(), Keep.both())
                .run(system);
        Http2ClientConnection control = result.first();
        assertEquals(
            binding.localAddress().getPort(),
            await(control.connection()).remoteAddress().getPort());
        List<HttpResponse> responses = await(result.second());
        assertEquals(1, responses.size());
        assertEquals(StatusCodes.NO_CONTENT, responses.get(0).status());
        assertEquals(expected, await(control.retirement()));
      } finally {
        await(binding.terminate(Duration.ofSeconds(1)));
      }
    } finally {
      system.terminate();
      await(system.getWhenTerminated());
    }
  }

  private static <T> T await(CompletionStage<T> stage) throws Exception {
    return stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
  }
}
