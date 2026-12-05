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

package docs.http.javadsl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import docs.http.MlKemTestCertificates;
import java.security.KeyStore;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.HttpsConnectionContext;
import org.apache.pekko.http.javadsl.ServerBinding;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Runs the usage examples of the ML-KEM documentation. MlKemTlsExamplesSpec has the full tests. */
public class MlKemTlsExamplesDocTest {
  private static ActorSystem system;

  private final char[] keyPassword = MlKemTestCertificates.password();
  private final KeyStore keyStore = MlKemTestCertificates.keyStore();
  private final KeyStore trustStore = MlKemTestCertificates.trustStore();

  @BeforeAll
  public static void setUp() {
    system = ActorSystem.create("MlKemTlsExamplesDocTest");
  }

  @AfterAll
  public static void tearDown() {
    TestKit.shutdownActorSystem(system);
  }

  @Test
  public void useBouncyCastle() throws Exception {
    // #bouncy-castle-usage
    SSLContext serverSslContext = BouncyCastleTls.sslContext(keyStore, keyPassword, null);
    // prefers ML-KEM and still accepts clients that do not support it
    HttpsConnectionContext serverContext =
        BouncyCastleTls.httpsServer(serverSslContext, BouncyCastleTls.PREFER_ML_KEM_GROUPS, false);

    CompletionStage<ServerBinding> binding =
        Http.get(system)
            .newServerAt("localhost", 0)
            .enableHttps(serverContext)
            .bindSync(request -> HttpResponse.create().withEntity("Hello"));

    SSLContext clientSslContext = BouncyCastleTls.sslContext(null, null, trustStore);
    // only connects over TLS 1.3 with an ML-KEM key exchange
    HttpsConnectionContext clientContext =
        BouncyCastleTls.httpsClient(clientSslContext, BouncyCastleTls.ML_KEM_GROUPS, true);

    CompletionStage<HttpResponse> response =
        binding.thenCompose(
            serverBinding -> {
              int port = serverBinding.localAddress().getPort();
              return Http.get(system)
                  .singleRequest(
                      HttpRequest.create("https://localhost:" + port + "/"), clientContext);
            });
    // #bouncy-castle-usage
    assertCompletes(binding, response);
  }

  @Test
  public void useConscrypt() throws Exception {
    // #conscrypt-usage
    HttpsConnectionContext serverContext =
        ConscryptTls.httpsServer(ConscryptTls.sslContext(keyStore, keyPassword, null));

    CompletionStage<ServerBinding> binding =
        Http.get(system)
            .newServerAt("localhost", 0)
            .enableHttps(serverContext)
            .bindSync(request -> HttpResponse.create().withEntity("Hello"));

    HttpsConnectionContext clientContext =
        ConscryptTls.httpsClient(ConscryptTls.sslContext(null, null, trustStore));

    CompletionStage<HttpResponse> response =
        binding.thenCompose(
            serverBinding -> {
              int port = serverBinding.localAddress().getPort();
              return Http.get(system)
                  .singleRequest(
                      HttpRequest.create("https://localhost:" + port + "/"), clientContext);
            });
    // #conscrypt-usage
    assertCompletes(binding, response);
  }

  private static void assertCompletes(
      CompletionStage<ServerBinding> binding, CompletionStage<HttpResponse> response)
      throws Exception {
    try {
      HttpResponse httpResponse = response.toCompletableFuture().get(10, TimeUnit.SECONDS);
      assertEquals(200, httpResponse.status().intValue());
      httpResponse.discardEntityBytes(system);
    } finally {
      binding.toCompletableFuture().get(10, TimeUnit.SECONDS).unbind();
    }
  }
}
