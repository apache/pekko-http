<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Server HTTPS Support

Apache Pekko HTTP supports TLS encryption on the server-side as well as on the @ref[client-side](../client-side/client-https-support.md).

The central vehicle for configuring encryption is the @apidoc[HttpsConnectionContext], which can be created using
the static method `ConnectionContext.httpsServer` which is defined like this:

Scala
:  @@snip [ConnectionContext.scala](/http-core/src/main/scala/org/apache/pekko/http/scaladsl/ConnectionContext.scala) { #https-server-context-creation }

Java
:  @@snip [ConnectionContext.scala](/http-core/src/main/scala/org/apache/pekko/http/javadsl/ConnectionContext.scala) { #https-server-context-creation }

On the server-side, the @apidoc[ServerBuilder] defines a method `enableHttps` with an `httpsContext` parameter,
which can receive the HTTPS configuration in the form of an `HttpsConnectionContext` instance.

For detailed documentation for client-side HTTPS support refer to @ref[Client-Side HTTPS Support](../client-side/client-https-support.md).

## Obtaining SSL/TLS Certificates

In order to run an HTTPS server a certificate has to be provided, which usually is either obtained from a signing
authority or created by yourself for local or staging environment purposes.

Signing authorities often provide instructions on how to create a Java keystore (typically with reference to Tomcat
configuration). If you want to generate your own certificates, the official Oracle documentation on how to generate a
keystore using the JDK keytool utility can be found [here](https://docs.oracle.com/javase/8/docs/technotes/tools/unix/keytool.html).

<a id="using-https"></a>
## Using HTTPS

Once you have obtained the server certificate, using it is as simple as preparing an @apidoc[HttpsConnectionContext]
and passing it to `enableHttps` when binding the server.

The below example shows how setting up HTTPS works.
First, you create and configure an instance of @apidoc[HttpsConnectionContext] :

Scala
:  @@snip [HttpsServerExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/HttpsServerExampleSpec.scala) { #imports #low-level-default }

Java
:  @@snip [SimpleServerApp.java](/http-tests/src/main/java/org/apache/pekko/http/javadsl/server/examples/simple/SimpleServerApp.java) { #https-http-config }

After that you can pass it to `enableHttps`, like displayed below:

Scala
:  @@snip [HttpsServerExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/HttpsServerExampleSpec.scala) { #bind-low-level-context }

Java
:  @@snip [SimpleServerApp.java](/http-tests/src/main/java/org/apache/pekko/http/javadsl/server/examples/simple/SimpleServerApp.java) { #bind-low-level-context }

## Running both HTTP and HTTPS

If you want to run HTTP and HTTPS servers in a single application, you first create an instance of `HttpsConnectionContext` as explained above
and then create two server bindings for different ports, one with https enabled and one without:

Scala
:  @@snip [HttpsServerExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/HttpsServerExampleSpec.scala) { #both-https-and-http }

Java
:  @@snip [SimpleServerHttpHttpsApp.java](/http-tests/src/main/java/org/apache/pekko/http/javadsl/server/examples/simple/SimpleServerHttpHttpsApp.java) { #both-https-and-http }

## Mutual authentication

To require clients to authenticate themselves when connecting, you must set this on the `SSLEngine`:

Scala
:  @@snip [HttpsServerExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/HttpsServerExampleSpec.scala) { #require-client-auth }

Java
:  @@snip [HttpsServerExampleTest.scala](/docs/src/test/java/docs/http/javadsl/server/HttpsServerExampleTest.java) { #require-client-auth }

For further (custom) certificate checks, you can access the `javax.net.ssl.SSLSession` via the `sslSession` attribute.

At this point dynamic renegotiation of the certificates to be used is not implemented. For details see [issue #18351](https://github.com/akka/akka/issues/18351)
and some preliminary work in [PR #19787](https://github.com/akka/akka/pull/19787).

<a id="ml-kem"></a>
## ML-KEM key exchange

Wherever TLS is terminated, you should strongly consider enabling a hybrid key exchange for TLS 1.3
([RFC 10024](https://www.rfc-editor.org/rfc/rfc10024.html)) that combines a classical algorithm with ML-KEM
([FIPS 203](https://csrc.nist.gov/pubs/fips/203/final)), such as `X25519MLKEM768`. An attacker can record traffic
that is protected by a classical key exchange today and decrypt it later, once a sufficiently capable quantum
computer exists. A hybrid key exchange is at least as strong as its classical part and adds protection against that
attack.

 * If a reverse proxy or load balancer terminates TLS, enable ML-KEM there. OpenSSL 3.5 and later include
   `X25519MLKEM768` in the default list of groups, so a proxy built on it can offer the group as long as its
   configuration does not set an explicit list that leaves it out.
 * If Apache Pekko HTTP terminates TLS itself, or uses TLS for the connection from the proxy, the key exchange is
   that of the TLS implementation (the JSSE provider) behind the `SSLContext` you supply. Apache Pekko HTTP does not
   select the named groups. The rest of this section is about this case. It applies to
   @ref[client-side HTTPS](../client-side/client-https-support.md) connections as well.

Whether the hybrid groups are available depends on the JSSE provider of your Java runtime, not only on its major
version. JDK 27 supports the hybrid groups and prefers `X25519MLKEM768` by default
([JEP 527](https://openjdk.org/jeps/527)), and some vendors ship the same support in update releases of earlier JDKs.

That a provider implements the hybrid groups does not mean that a connection uses one. Three things have to hold:
the provider implements the group, the group is enabled by the TLS configuration in effect, and the peer negotiates
it. The plain `ConnectionContext.httpsServer` and `ConnectionContext.httpsClient` take the configuration of the
provider as it is. They do not enable ML-KEM and they do not require it. They are sufficient when TLS 1.3 and a
hybrid group are enabled in that configuration and the peer supports the same group. Even then, a group that both
sides have enabled is not necessarily the one that is selected, and a classical group can be negotiated instead.
If you need the guarantee that ML-KEM is used, configure the provider explicitly so that it only allows TLS 1.3 and
the hybrid groups (with the JDK's own provider, the `jdk.tls.namedGroups` system property or
`SSLParameters.setNamedGroups`), and verify the group that is negotiated, with a peer or a tool that reports it.

If your runtime does not support the hybrid groups, which includes the JDK 17 baseline of Apache Pekko HTTP, you can
use another JSSE provider, or terminate TLS in a proxy that supports ML-KEM.
Apache Pekko HTTP accepts the `SSLContext` or `SSLEngine` of any provider, so this needs no additional
Apache Pekko HTTP module. The examples below for [Bouncy Castle](#ml-kem-bouncy-castle) and
[Conscrypt](#ml-kem-conscrypt) are complete and can be copied into your project. They are run as tests in the
Apache Pekko HTTP build, with the versions of the libraries named below. They work with the server, the client,
HTTP/1.1 and HTTP/2.

Only the key exchange changes with these examples. Certificates and their signatures are the ones in your key store.

<a id="ml-kem-bouncy-castle"></a>
### Bouncy Castle

[Bouncy Castle](https://www.bouncycastle.org/) has a TLS implementation (BCJSSE) that is written in Java and supports
the hybrid groups `X25519MLKEM768`, `SecP256r1MLKEM768` and `SecP384r1MLKEM1024`. Add its TLS and provider artifacts to
your project. The examples are tested with version $bouncycastle.version$:

@@dependency [sbt,Gradle,Maven] {
  group="org.bouncycastle"
  artifact="bctls-jdk18on"
  version="$bouncycastle.version$"
  group2="org.bouncycastle"
  artifact2="bcprov-jdk18on"
  version2="$bouncycastle.version$"
}

Copy this @scala[object]@java[class] into your project:

Scala
:  @@snip [BouncyCastleTls.scala](/docs/src/test/scala/docs/http/scaladsl/BouncyCastleTls.scala) { #bouncy-castle }

Java
:  @@snip [BouncyCastleTls.java](/docs/src/test/java/docs/http/javadsl/BouncyCastleTls.java) { #bouncy-castle }

and use it to create the @apidoc[HttpsConnectionContext] for the server and the client:

Scala
:  @@snip [MlKemTlsExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/MlKemTlsExamplesSpec.scala) { #bouncy-castle-usage }

Java
:  @@snip [MlKemTlsExamplesDocTest.java](/docs/src/test/java/docs/http/javadsl/MlKemTlsExamplesDocTest.java) { #bouncy-castle-usage }

#### Choosing the named groups

The list of named groups and the `tls13Only` flag give you two policies:

 * **Prefer ML-KEM.** With @scala[`PreferMlKemGroups`]@java[`PREFER_ML_KEM_GROUPS`] and `tls13Only` off, the
   example server selects an ML-KEM group whenever the client offers one that the server has enabled and the
   connection uses TLS 1.3. A client without ML-KEM, or one that only supports TLS 1.2, can still connect and then
   uses a classical key exchange. A client with this policy only advertises a preference: it offers the ML-KEM
   groups first, and a server that supports them may still select a classical group that both sides have enabled.
   This policy is therefore not a guarantee that ML-KEM is used.
 * **Require ML-KEM.** With @scala[`MlKemGroups`]@java[`ML_KEM_GROUPS`] and `tls13Only` on, the handshake with any
   peer that does not support TLS 1.3 with one of the ML-KEM groups fails. This is the policy to use, on the server
   or on the client, when you need the guarantee.

The order of the list matters, and it works differently on the two sides:

 * The server decides which group is used. By default, Bouncy Castle selects the first group of the *client's* list
   that the server also accepts, so a server that merely lists the ML-KEM groups first does not prefer them. The
   example server calls `setUseNamedGroupsOrder(true)`, which makes it select the first group of *its own* list that
   the client supports. Keep this call if the order of your list is meant as a preference.
 * The client offers its groups in the order of the list, and the server chooses. A client cannot force a group other
   than by offering nothing else.

A list of named groups does not restrict the TLS version. The hybrid groups are only defined for TLS 1.3, and a
TLS 1.2 connection never uses them. Listing only ML-KEM groups is therefore not a guarantee by itself: set
`tls13Only` as well when you want to require ML-KEM.

#### Things to be aware of

 * Create the key managers with the `KeyManagerFactory` of Bouncy Castle, as the example does. With an `SSLContext`
   of Bouncy Castle and key managers of the JDK's own TLS provider, handshakes work for RSA keys and fail for EC keys.
 * By default, Bouncy Castle only matches a host name against the subject alternative names of a certificate, in line
   with [RFC 9525](https://www.rfc-editor.org/rfc/rfc9525.html). A certificate that only carries the host name in its
   common name is rejected by the client. Bouncy Castle documents a system property that restores the legacy
   behaviour; the example does not set or override it.
 * The client example enables endpoint identification, which is what verifies the host name of the server. The
   `ConnectionContext.httpsClient` variant that takes a function does not do this for you.
 * The example does not register the Bouncy Castle providers with `java.security.Security`, so the rest of the
   process keeps using the providers of the JDK. The Bouncy Castle providers still read the system and security
   properties that Bouncy Castle documents, such as `jdk.tls.namedGroups`, so their policy is not independent of the
   configuration of the process.
 * Bouncy Castle does not report which group a connection negotiated. To check your deployment, connect with a
   client that does, or with one that only offers the group you expect.

<a id="ml-kem-conscrypt"></a>
### Conscrypt

[Conscrypt](https://github.com/google/conscrypt) is a JSSE provider backed by the native BoringSSL library, and an
alternative when performance matters. Recent versions offer `X25519MLKEM768` and prefer it by default, on the server
and on the client. The examples are tested with version $conscrypt.version$:

@@dependency [sbt,Gradle,Maven] {
  group="org.conscrypt"
  artifact="conscrypt-openjdk-uber"
  version="$conscrypt.version$"
}

Copy this @scala[object]@java[class] into your project:

Scala
:  @@snip [ConscryptTls.scala](/docs/src/test/scala/docs/http/scaladsl/ConscryptTls.scala) { #conscrypt }

Java
:  @@snip [ConscryptTls.java](/docs/src/test/java/docs/http/javadsl/ConscryptTls.java) { #conscrypt }

and use it to create the @apidoc[HttpsConnectionContext] for the server and the client:

Scala
:  @@snip [MlKemTlsExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/MlKemTlsExamplesSpec.scala) { #conscrypt-usage }

Java
:  @@snip [MlKemTlsExamplesDocTest.java](/docs/src/test/java/docs/http/javadsl/MlKemTlsExamplesDocTest.java) { #conscrypt-usage }

#### Things to be aware of

 * Create the trust managers with the `TrustManagerFactory` of Conscrypt, as the example does. With the trust
   managers of the JDK's own provider, TLS 1.3 handshakes fail.
 * By default, the tested version of Conscrypt only matches a host name against the subject alternative names of a
   certificate, like Bouncy Castle does. The client example leaves endpoint identification enabled and does not
   change this default. A hybrid key exchange does not replace this check: the server is still authenticated by its
   certificate.
 * This example uses the default groups of Conscrypt, which prefer ML-KEM and do not require it: a peer that only
   offers classical groups still connects. The example cannot set a policy for a single `SSLEngine` on JDK 17,
   because the standard API for that, `SSLParameters.setNamedGroups`, needs JDK 20 or later.
 * Separately from that API, the tested version of Conscrypt reads the `jdk.tls.namedGroups` system property when
   an engine has no groups of its own, on any JDK. That is a setting for the whole process. It also affects any
   other JSSE provider in the process that honors the property, and providers are not required to, so it is a
   deployment decision rather than something an example can set for you.
 * `conscrypt-openjdk-uber` contains native code for several platforms. See the Conscrypt documentation for the
   artifacts of single platforms and for the JVM options that native code needs on recent JDKs.

<a id="tls-key-log"></a>
## Decrypting recorded traffic for debugging

The TLS implementation of the JDK cannot write the key log file that a tool like Wireshark needs to decrypt recorded
traffic, and Apache Pekko HTTP has no access to the secrets. An external Java agent can write the file without a change
to your application. See the
[Wireshark documentation](https://wiki.wireshark.org/TLS#using-the-pre-master-secret) for such agents and for how to use
the file.

@@@ warning

Anyone who can read the key log file can decrypt the recorded traffic. Use it only for debugging, and delete it
afterwards.

@@@

## Further reading

The topic of properly configuring HTTPS for your web server is an always changing one,
thus we recommend staying up to date with various security breach news and of course
keep your JVM at the latest version possible, as the default settings are often updated by
Oracle in reaction to various security updates and known issues.

We also recommend having a look at the [Play documentation about securing your app](https://www.playframework.com/documentation/2.5.x/ConfiguringHttps#ssl-certificates),
as well as the techniques described in the Play documentation about setting up a [reverse proxy to terminate TLS in
front of your application](https://www.playframework.com/documentation/2.5.x/HTTPServer) instead of terminating TLS inside the JVM, and therefore Apache Pekko HTTP, itself.

Other excellent articles on the subject:

 * [Oracle Java SE 8: Creating a Keystore using JSSE](https://docs.oracle.com/javase/8/docs/technotes/guides/security/jsse/JSSERefGuide.html#CreateKeystore)
 * [Java PKI Programmer's Guide](https://docs.oracle.com/javase/8/docs/technotes/guides/security/certpath/CertPathProgGuide.html)
 * [Fixing X.509 Certificates](https://tersesystems.com/2014/03/20/fixing-x509-certificates/)
