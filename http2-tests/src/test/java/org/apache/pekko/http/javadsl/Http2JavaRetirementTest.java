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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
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
  void rejectAnUnsupportedBuilderBeforeMaterializingAFlow() {
    OutgoingConnectionBuilder builder =
        (OutgoingConnectionBuilder)
            Proxy.newProxyInstance(
                OutgoingConnectionBuilder.class.getClassLoader(),
                new Class<?>[] {OutgoingConnectionBuilder.class},
                (proxy, method, args) -> {
                  throw new AssertionError("the factory should not invoke the builder");
                });
    assertTrue(Http2ClientConnection.http2(builder).isEmpty());
    assertTrue(Http2ClientConnection.http2WithPriorKnowledge(builder).isEmpty());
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
                            ? Http2ClientConnection.http2(client)
                            : Http2ClientConnection.http2WithPriorKnowledge(client))
                        .orElseThrow()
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
