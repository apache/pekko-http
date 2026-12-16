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

package docs.http.scaladsl

// #conscrypt
import java.security.{ KeyStore, Provider }
import javax.net.ssl.{ KeyManager, KeyManagerFactory, SSLContext, TrustManagerFactory }

import org.apache.pekko.http.scaladsl.{ ConnectionContext, HttpsConnectionContext }

import org.conscrypt.Conscrypt

/**
 * TLS with the Conscrypt provider. It offers and prefers X25519MLKEM768 by default.
 */
object ConscryptTls {
  private val conscrypt: Provider = Conscrypt.newProvider()

  /**
   * @param keyStore the key and certificate chain to present, or null to present none (usual for a client)
   * @param trustStore the certificates to trust, or null to use the default trust store
   */
  def sslContext(keyStore: KeyStore, keyPassword: Array[Char], trustStore: KeyStore): SSLContext = {
    val keyManagers: Array[KeyManager] =
      if (keyStore eq null) null
      else {
        val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
        factory.init(keyStore, keyPassword)
        factory.getKeyManagers
      }
    // Use the trust managers of Conscrypt: with those of the JDK's provider, TLS 1.3 handshakes fail.
    val trustManagerFactory = TrustManagerFactory.getInstance("PKIX", conscrypt)
    trustManagerFactory.init(trustStore)

    val context = SSLContext.getInstance("TLS", conscrypt)
    context.init(keyManagers, trustManagerFactory.getTrustManagers, null)
    context
  }

  def httpsServer(sslContext: SSLContext): HttpsConnectionContext =
    ConnectionContext.httpsServer(sslContext)

  /** Verifies the host name of the server, as `ConnectionContext.httpsClient` does for any `SSLContext`. */
  def httpsClient(sslContext: SSLContext): HttpsConnectionContext =
    ConnectionContext.httpsClient(sslContext)
}
// #conscrypt
