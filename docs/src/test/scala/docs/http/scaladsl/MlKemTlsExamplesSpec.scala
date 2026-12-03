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

import java.security.KeyStore
import javax.net.ssl.{ KeyManagerFactory, SSLContext, SSLEngine, TrustManagerFactory }

import scala.collection.immutable
import scala.concurrent.{ Future, Promise }
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

import com.typesafe.config.ConfigFactory
import docs.http.MlKemTestCertificates
import docs.http.javadsl
import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.http.scaladsl.{ ConnectionContext, Http, HttpsConnectionContext }
import pekko.http.scaladsl.model.{ AttributeKeys, HttpRequest, HttpResponse }
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.testkit.TestKit
import org.conscrypt.Conscrypt
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * Runs the ML-KEM examples of the HTTPS documentation, in their Scala and Java versions, against each other,
 * against a Conscrypt client and against peers of the JDK's own TLS provider.
 */
class MlKemTlsExamplesSpec extends AnyWordSpec with Matchers with ScalaFutures with BeforeAndAfterAll {
  import MlKemTlsExamplesSpec._

  implicit val system: ActorSystem = ActorSystem(
    "MlKemTlsExamplesSpec",
    ConfigFactory.parseString("pekko.http.server.parsing.ssl-session-attribute = on")
      .withFallback(ConfigFactory.load()))
  import system.dispatcher

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 10.seconds, interval = 50.millis)

  override def afterAll(): Unit = TestKit.shutdownActorSystem(system)

  private val keyPassword = MlKemTestCertificates.password
  private val keyStore = MlKemTestCertificates.keyStore()
  private val trustStore = MlKemTestCertificates.trustStore()

  private val ClassicalGroups = List("x25519", "secp256r1")

  /** Sends a request and reports what the server saw. */
  private def exchange(
      server: HttpsConnectionContext, client: HttpsConnectionContext, http2: Boolean = false): Future[Exchange] = {
    val binding = Http().newServerAt("localhost", 0).enableHttps(server)
      .bind { request =>
        val tlsProtocol = request.attribute(AttributeKeys.sslSession).get.session.getProtocol
        Future.successful(HttpResponse(entity = s"${request.protocol.value} $tlsProtocol"))
      }.futureValue
    val builder = Http().connectionTo("localhost").toPort(binding.localAddress.getPort)
      .withCustomHttpsConnectionContext(client)
    val result = Source.single(HttpRequest(uri = "/"))
      .via(if (http2) builder.http2() else builder.https())
      .runWith(Sink.head)
      .flatMap(_.entity.toStrict(5.seconds))
      .map { entity =>
        val Array(httpProtocol, tlsProtocol) = entity.data.utf8String.split(' ')
        Exchange(httpProtocol, tlsProtocol)
      }
    result.onComplete(_ => binding.unbind())
    result
  }

  /** A client of the JDK's own TLS provider that only speaks TLS 1.2. */
  private val jdkTls12Client: HttpsConnectionContext = {
    val trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    trustManagerFactory.init(trustStore)
    val context = SSLContext.getInstance("TLSv1.2")
    context.init(null, trustManagerFactory.getTrustManagers, null)
    ConnectionContext.httpsClient((host, port) => {
      val engine = context.createSSLEngine(host, port)
      engine.setUseClientMode(true)
      engine.setEnabledProtocols(Array("TLSv1.2"))
      val params = engine.getSSLParameters
      params.setEndpointIdentificationAlgorithm("https")
      engine.setSSLParameters(params)
      engine
    })
  }

  /** A server of the JDK's own TLS provider that only speaks TLS 1.2. */
  private val jdkTls12Server: HttpsConnectionContext = {
    val keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
    keyManagerFactory.init(keyStore, keyPassword)
    val context = SSLContext.getInstance("TLSv1.2")
    context.init(keyManagerFactory.getKeyManagers, null, null)
    ConnectionContext.httpsServer(() => {
      val engine = context.createSSLEngine()
      engine.setUseClientMode(false)
      engine.setEnabledProtocols(Array("TLSv1.2"))
      engine
    })
  }

  /**
   * A Conscrypt client that makes its engine available. Conscrypt prefers X25519MLKEM768 over the classical groups,
   * and unlike Bouncy Castle it reports the group that was negotiated.
   */
  private def conscryptClient(): (HttpsConnectionContext, Future[SSLEngine]) = {
    val context = ConscryptTls.sslContext(null, null, trustStore)
    val engine = Promise[SSLEngine]()
    val client = ConnectionContext.httpsClient((host, port) => {
      val created = context.createSSLEngine(host, port)
      created.setUseClientMode(true)
      val params = created.getSSLParameters
      params.setEndpointIdentificationAlgorithm("https")
      created.setSSLParameters(params)
      engine.trySuccess(created)
      created
    })
    (client, engine.future)
  }

  /** The group that a Conscrypt client negotiates with the given server. */
  private def groupNegotiatedWith(server: HttpsConnectionContext): String = {
    val (client, engine) = conscryptClient()
    exchange(server, client).futureValue.tlsProtocol shouldEqual "TLSv1.3"
    Conscrypt.getGroupName(engine.futureValue).toLowerCase
  }

  private val scalaExample = BouncyCastleExample(
    "Scala",
    BouncyCastleTls.sslContext,
    BouncyCastleTls.httpsServer,
    BouncyCastleTls.httpsClient,
    BouncyCastleTls.MlKemGroups,
    BouncyCastleTls.PreferMlKemGroups)

  private val javaExample = BouncyCastleExample(
    "Java",
    javadsl.BouncyCastleTls.sslContext,
    (context, groups, tls13Only) =>
      javadsl.BouncyCastleTls.httpsServer(context, groups.asJava, tls13Only).asInstanceOf[HttpsConnectionContext],
    (context, groups, tls13Only) =>
      javadsl.BouncyCastleTls.httpsClient(context, groups.asJava, tls13Only).asInstanceOf[HttpsConnectionContext],
    javadsl.BouncyCastleTls.ML_KEM_GROUPS.asScala.toList,
    javadsl.BouncyCastleTls.PREFER_ML_KEM_GROUPS.asScala.toList)

  for (example <- List(scalaExample, javaExample)) {
    import example.{ mlKemGroups, preferMlKemGroups }
    val serverSslContext = example.sslContext(keyStore, keyPassword, null)
    val clientSslContext = example.sslContext(null, null, trustStore)

    def server(groups: immutable.Seq[String], tls13Only: Boolean = false) =
      example.httpsServer(serverSslContext, groups, tls13Only)
    def client(groups: immutable.Seq[String], tls13Only: Boolean = false) =
      example.httpsClient(clientSslContext, groups, tls13Only)

    val preferringServer = server(preferMlKemGroups)
    val requiringServer = server(mlKemGroups, tls13Only = true)
    val requiringClient = client(mlKemGroups, tls13Only = true)

    s"The ${example.language} Bouncy Castle example" should {
      "list the ML-KEM groups first when preferring them" in {
        preferMlKemGroups.take(3) shouldEqual mlKemGroups
        mlKemGroups shouldEqual List("X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024")
      }

      "complete a request over TLS 1.3 when the client requires ML-KEM" in {
        exchange(preferringServer, requiringClient).futureValue.tlsProtocol shouldEqual "TLSv1.3"
        exchange(requiringServer, requiringClient).futureValue.tlsProtocol shouldEqual "TLSv1.3"
      }

      for (group <- mlKemGroups)
        s"complete a request over TLS 1.3 when server and client only allow $group" in {
          exchange(server(List(group)), client(List(group))).futureValue.tlsProtocol shouldEqual "TLSv1.3"
        }

      "negotiate X25519MLKEM768 with a client that supports it" in {
        groupNegotiatedWith(preferringServer) shouldEqual "x25519mlkem768"
        groupNegotiatedWith(requiringServer) shouldEqual "x25519mlkem768"
      }

      "select the group by the server's order of preference, not the client's" in {
        // the client prefers X25519MLKEM768, as the previous test shows
        groupNegotiatedWith(server(List("x25519", "X25519MLKEM768"))) shouldEqual "x25519"
      }

      "fail the connection when the server only accepts ML-KEM groups and the client does not offer one" in {
        exchange(server(mlKemGroups), client(ClassicalGroups)).failed.futureValue
        exchange(requiringServer, client(ClassicalGroups)).failed.futureValue
      }

      "fail the connection when the client only offers ML-KEM groups and the server does not accept one" in {
        exchange(server(ClassicalGroups), client(mlKemGroups)).failed.futureValue
        exchange(server(ClassicalGroups), requiringClient).failed.futureValue
      }

      "complete a request without ML-KEM when the preferring server meets a client that does not offer it" in {
        exchange(preferringServer, client(ClassicalGroups)).futureValue.tlsProtocol shouldEqual "TLSv1.3"
      }

      "accept a TLS 1.2 client when only preferring ML-KEM" in {
        exchange(preferringServer, jdkTls12Client).futureValue.tlsProtocol shouldEqual "TLSv1.2"
      }

      "refuse a TLS 1.2 client when requiring ML-KEM" in {
        exchange(requiringServer, jdkTls12Client).failed.futureValue
      }

      "refuse a TLS 1.2 server when requiring ML-KEM" in {
        // the server accepts a client that only prefers ML-KEM
        exchange(jdkTls12Server, client(preferMlKemGroups)).futureValue.tlsProtocol shouldEqual "TLSv1.2"
        exchange(jdkTls12Server, requiringClient).failed.futureValue
      }

      "complete an HTTP/2 request over an ML-KEM key exchange" in {
        exchange(requiringServer, requiringClient, http2 = true).futureValue shouldEqual Exchange("HTTP/2.0", "TLSv1.3")
      }

      "keep the named groups when HTTP/2 configures the engines for ALPN" in {
        exchange(server(mlKemGroups), client(ClassicalGroups), http2 = true).failed.futureValue
        exchange(server(ClassicalGroups), client(mlKemGroups), http2 = true).failed.futureValue
      }

      "verify the server's host name" in {
        val binding = Http().newServerAt("localhost", 0).enableHttps(preferringServer)
          .bind(_ => Future.successful(HttpResponse())).futureValue
        try
          // the certificate is issued for localhost only
          Http().singleRequest(HttpRequest(uri = s"https://127.0.0.1:${binding.localAddress.getPort}/"),
            connectionContext = requiringClient).failed.futureValue
        finally binding.unbind()
      }
    }
  }

  "The Bouncy Castle examples" should {
    "not register the Bouncy Castle providers with the JVM" in {
      java.security.Security.getProvider("BC") shouldBe null
      java.security.Security.getProvider("BCJSSE") shouldBe null
    }

    "show how to use them" in {
      // #bouncy-castle-usage
      val serverSslContext: SSLContext = BouncyCastleTls.sslContext(keyStore, keyPassword, null)
      // prefers ML-KEM and still accepts clients that do not support it
      val serverContext: HttpsConnectionContext =
        BouncyCastleTls.httpsServer(serverSslContext, BouncyCastleTls.PreferMlKemGroups, tls13Only = false)

      val binding: Future[Http.ServerBinding] =
        Http().newServerAt("localhost", 0).enableHttps(serverContext)
          .bind(_ => Future.successful(HttpResponse(entity = "Hello")))

      val clientSslContext: SSLContext = BouncyCastleTls.sslContext(null, null, trustStore)
      // only connects over TLS 1.3 with an ML-KEM key exchange
      val clientContext: HttpsConnectionContext =
        BouncyCastleTls.httpsClient(clientSslContext, BouncyCastleTls.MlKemGroups, tls13Only = true)

      val response: Future[HttpResponse] = binding.flatMap { serverBinding =>
        val port = serverBinding.localAddress.getPort
        Http().singleRequest(HttpRequest(uri = s"https://localhost:$port/"), connectionContext = clientContext)
      }
      // #bouncy-castle-usage
      response.futureValue.status.intValue shouldEqual 200
      response.futureValue.discardEntityBytes()
      binding.futureValue.unbind()
    }
  }

  for ((language, sslContext, httpsServer, httpsClient) <-
      List[(String, (KeyStore, Array[Char], KeyStore) => SSLContext,
          SSLContext => HttpsConnectionContext, SSLContext => HttpsConnectionContext)](
        ("Scala", ConscryptTls.sslContext, ConscryptTls.httpsServer, ConscryptTls.httpsClient),
        ("Java", javadsl.ConscryptTls.sslContext,
          context => javadsl.ConscryptTls.httpsServer(context).asInstanceOf[HttpsConnectionContext],
          context => javadsl.ConscryptTls.httpsClient(context).asInstanceOf[HttpsConnectionContext])))
    s"The $language Conscrypt example" should {
      val server = httpsServer(sslContext(keyStore, keyPassword, null))
      val client = httpsClient(sslContext(null, null, trustStore))

      "complete HTTP/1.1 and HTTP/2 requests over TLS 1.3" in {
        exchange(server, client).futureValue shouldEqual Exchange("HTTP/1.1", "TLSv1.3")
        exchange(server, client, http2 = true).futureValue shouldEqual Exchange("HTTP/2.0", "TLSv1.3")
      }

      "negotiate X25519MLKEM768 by default" in {
        groupNegotiatedWith(server) shouldEqual "x25519mlkem768"
      }

      "accept a client that does not offer ML-KEM" in {
        // Conscrypt prefers ML-KEM and keeps its classical groups enabled
        val classicalClient = BouncyCastleTls.httpsClient(
          BouncyCastleTls.sslContext(null, null, trustStore), ClassicalGroups, tls13Only = false)
        exchange(server, classicalClient).futureValue.tlsProtocol shouldEqual "TLSv1.3"
      }

      "interoperate with a Bouncy Castle client that requires ML-KEM" in {
        val requiringClient = BouncyCastleTls.httpsClient(
          BouncyCastleTls.sslContext(null, null, trustStore), BouncyCastleTls.MlKemGroups, tls13Only = true)
        exchange(server, requiringClient).futureValue.tlsProtocol shouldEqual "TLSv1.3"
      }

      "verify the server's host name" in {
        val binding = Http().newServerAt("localhost", 0).enableHttps(server)
          .bind(_ => Future.successful(HttpResponse())).futureValue
        try
          Http().singleRequest(HttpRequest(uri = s"https://127.0.0.1:${binding.localAddress.getPort}/"),
            connectionContext = client).failed.futureValue
        finally binding.unbind()
      }
    }

  "The Conscrypt examples" should {
    "show how to use them" in {
      // #conscrypt-usage
      val serverContext: HttpsConnectionContext =
        ConscryptTls.httpsServer(ConscryptTls.sslContext(keyStore, keyPassword, null))

      val binding: Future[Http.ServerBinding] =
        Http().newServerAt("localhost", 0).enableHttps(serverContext)
          .bind(_ => Future.successful(HttpResponse(entity = "Hello")))

      val clientContext: HttpsConnectionContext =
        ConscryptTls.httpsClient(ConscryptTls.sslContext(null, null, trustStore))

      val response: Future[HttpResponse] = binding.flatMap { serverBinding =>
        val port = serverBinding.localAddress.getPort
        Http().singleRequest(HttpRequest(uri = s"https://localhost:$port/"), connectionContext = clientContext)
      }
      // #conscrypt-usage
      response.futureValue.status.intValue shouldEqual 200
      response.futureValue.discardEntityBytes()
      binding.futureValue.unbind()
    }
  }
}

object MlKemTlsExamplesSpec {

  /** What the server saw of a completed request. */
  private final case class Exchange(httpProtocol: String, tlsProtocol: String)

  /** One language version of the Bouncy Castle example. */
  private final case class BouncyCastleExample(
      language: String,
      sslContext: (KeyStore, Array[Char], KeyStore) => SSLContext,
      httpsServer: (SSLContext, immutable.Seq[String], Boolean) => HttpsConnectionContext,
      httpsClient: (SSLContext, immutable.Seq[String], Boolean) => HttpsConnectionContext,
      mlKemGroups: immutable.Seq[String],
      preferMlKemGroups: immutable.Seq[String])
}
