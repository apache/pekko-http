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

// #conscrypt
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.Provider;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.apache.pekko.http.javadsl.ConnectionContext;
import org.apache.pekko.http.javadsl.HttpsConnectionContext;
import org.conscrypt.Conscrypt;

/** TLS with the Conscrypt provider. It offers and prefers X25519MLKEM768 by default. */
public final class ConscryptTls {
  private static final Provider CONSCRYPT = Conscrypt.newProvider();

  private ConscryptTls() {}

  /**
   * @param keyStore the key and certificate chain to present, or null to present none (usual for a
   *     client)
   * @param trustStore the certificates to trust, or null to use the default trust store
   */
  public static SSLContext sslContext(KeyStore keyStore, char[] keyPassword, KeyStore trustStore)
      throws GeneralSecurityException {
    KeyManager[] keyManagers = null;
    if (keyStore != null) {
      KeyManagerFactory factory =
          KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      factory.init(keyStore, keyPassword);
      keyManagers = factory.getKeyManagers();
    }
    // Use the trust managers of Conscrypt: with those of the JDK's provider, TLS 1.3 handshakes
    // fail.
    TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance("PKIX", CONSCRYPT);
    trustManagerFactory.init(trustStore);

    SSLContext context = SSLContext.getInstance("TLS", CONSCRYPT);
    context.init(keyManagers, trustManagerFactory.getTrustManagers(), null);
    return context;
  }

  public static HttpsConnectionContext httpsServer(SSLContext sslContext) {
    return ConnectionContext.httpsServer(sslContext);
  }

  /**
   * Verifies the host name of the server, as ConnectionContext.httpsClient does for any SSLContext.
   */
  public static HttpsConnectionContext httpsClient(SSLContext sslContext) {
    return ConnectionContext.httpsClient(sslContext);
  }
}
// #conscrypt
