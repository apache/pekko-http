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

// #bouncy-castle
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.Provider;
import java.util.List;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import org.apache.pekko.http.javadsl.ConnectionContext;
import org.apache.pekko.http.javadsl.HttpsConnectionContext;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.jsse.BCSSLEngine;
import org.bouncycastle.jsse.BCSSLParameters;
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider;

/** TLS with the Bouncy Castle provider (BCJSSE), for a hybrid ML-KEM key exchange. */
public final class BouncyCastleTls {

  /** The hybrid ML-KEM groups for TLS 1.3. */
  public static final List<String> ML_KEM_GROUPS =
      List.of("X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024");

  /** The ML-KEM groups, then classical groups for peers that do not support ML-KEM. */
  public static final List<String> PREFER_ML_KEM_GROUPS =
      List.of(
          "X25519MLKEM768",
          "SecP256r1MLKEM768",
          "SecP384r1MLKEM1024",
          "x25519",
          "secp256r1",
          "secp384r1");

  // The providers are passed to the factories below, they are not registered with
  // java.security.Security.
  private static final Provider PROVIDER = new BouncyCastleJsseProvider(new BouncyCastleProvider());

  private BouncyCastleTls() {}

  /**
   * @param keyStore the key and certificate chain to present, or null to present none (usual for a
   *     client)
   * @param trustStore the certificates to trust, or null to use the default trust store of the JDK
   */
  public static SSLContext sslContext(KeyStore keyStore, char[] keyPassword, KeyStore trustStore)
      throws GeneralSecurityException {
    // Use the key managers of Bouncy Castle: with those of the JDK's provider, handshakes fail
    // for EC keys.
    KeyManager[] keyManagers = null;
    if (keyStore != null) {
      KeyManagerFactory factory = KeyManagerFactory.getInstance("PKIX", PROVIDER);
      factory.init(keyStore, keyPassword);
      keyManagers = factory.getKeyManagers();
    }
    TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance("PKIX", PROVIDER);
    trustManagerFactory.init(trustStore);

    SSLContext context = SSLContext.getInstance("TLS", PROVIDER);
    context.init(keyManagers, trustManagerFactory.getTrustManagers(), null);
    return context;
  }

  /**
   * @param namedGroups the key exchange groups to accept, in the server's order of preference
   * @param tls13Only whether to refuse TLS 1.2, which cannot use the ML-KEM groups
   */
  public static HttpsConnectionContext httpsServer(
      SSLContext sslContext, List<String> namedGroups, boolean tls13Only) {
    return ConnectionContext.httpsServer(
        () -> {
          SSLEngine engine = sslContext.createSSLEngine();
          engine.setUseClientMode(false);
          // select the group by the order of namedGroups, by default Bouncy Castle follows the
          // client's order
          configure(engine, namedGroups, tls13Only, true);
          return engine;
        });
  }

  /**
   * @param namedGroups the key exchange groups to offer, in order of preference
   * @param tls13Only whether to refuse TLS 1.2, which cannot use the ML-KEM groups
   */
  public static HttpsConnectionContext httpsClient(
      SSLContext sslContext, List<String> namedGroups, boolean tls13Only) {
    return ConnectionContext.httpsClient(
        (host, port) -> {
          SSLEngine engine = sslContext.createSSLEngine(host, port);
          engine.setUseClientMode(true);

          // verify the host name of the server, do not leave this out
          SSLParameters params = engine.getSSLParameters();
          params.setEndpointIdentificationAlgorithm("https");
          engine.setSSLParameters(params);

          configure(engine, namedGroups, tls13Only, false);
          return engine;
        });
  }

  private static void configure(
      SSLEngine engine, List<String> namedGroups, boolean tls13Only, boolean useNamedGroupsOrder) {
    if (tls13Only) {
      engine.setEnabledProtocols(new String[] {"TLSv1.3"});
    }
    BCSSLEngine bcEngine = (BCSSLEngine) engine;
    BCSSLParameters params = bcEngine.getParameters();
    params.setNamedGroups(namedGroups.toArray(new String[0]));
    params.setUseNamedGroupsOrder(useNamedGroupsOrder);
    bcEngine.setParameters(params);
  }
}
// #bouncy-castle
