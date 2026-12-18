/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2020-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.scaladsl.settings

import org.apache.pekko.testkit.PekkoSpec

import scala.concurrent.duration._

class Http2CommonSettingsSpec extends PekkoSpec {

  "Validation of HTTP2 settings" should {

    "read separate outbound HPACK insertion policies and preserve them across settings copies" in {
      val server = Http2ServerSettings(
        """pekko.http.server.http2.hpack-no-index-headers = ["X-Synthetic-Trace", "x-synthetic-trace"]""")
      val client = Http2ClientSettings(
        """pekko.http.client.http2.hpack-no-index-headers = ["X-Local-Label"]""")
      server.withMaxConcurrentStreams(50).hpackPolicyOptions.get.names shouldBe Set("x-synthetic-trace")
      client.withMaxConcurrentStreams(50).hpackPolicyOptions.get.names shouldBe Set("x-local-label")
      Http2ServerSettings(system).hpackPolicyOptions shouldBe empty
      Http2ClientSettings(system).hpackPolicyOptions shouldBe empty
    }

    "preserve internal settings and programmatic policies independently" in {
      val internalClient = new Http2InternalClientSettings {}
      val internalServer = new Http2InternalServerSettings {}
      val policy: org.apache.pekko.http.javadsl.settings.HpackIndexingPolicy = (_, _) => true
      val client = Http2ClientSettings(system)
      val server = Http2ServerSettings(system)
      val clientWithBoth = client.withHpackIndexingPolicy(policy).withInternalSettings(internalClient)
      val serverWithBoth = server.withInternalSettings(internalServer).withHpackIndexingPolicy(policy)
      clientWithBoth shouldBe client.withInternalSettings(internalClient).withHpackIndexingPolicy(policy)
      serverWithBoth shouldBe server.withHpackIndexingPolicy(policy).withInternalSettings(internalServer)
      clientWithBoth.internalSettings shouldBe Some(internalClient)
      serverWithBoth.internalSettings shouldBe Some(internalServer)
      clientWithBoth.hpackPolicyOptions.get.policy shouldBe theSameInstanceAs(policy)
      serverWithBoth.hpackPolicyOptions.get.policy shouldBe theSameInstanceAs(policy)
    }

    "preserve configured policies across ordinary case class copies" in {
      val default = Http2ServerSettings(system).withFrameTypeThrottleInterval(2.seconds)
      val configured = Http2ServerSettings(
        """pekko.http.server.http2.hpack-no-index-headers = ["x-synthetic-trace"]""")
        .withFrameTypeThrottleInterval(2.seconds)

      (configured should not).equal(default)
      configured.copy() shouldBe configured
      configured.copy().hashCode shouldBe configured.hashCode
      configured.copy(logFrames = true).hpackPolicyOptions shouldBe configured.hpackPolicyOptions
      configured.internalSettings shouldBe empty
      configured.toString should include("HpackPolicyOptions(<configured>)")

      val client = Http2ClientSettings(
        """pekko.http.client.http2.hpack-no-index-headers = ["x-client-label"]""")
        .asInstanceOf[Http2ClientSettings.Http2ClientSettingsImpl]
      client.copy() shouldBe client
      client.copy(logFrames = true).hpackPolicyOptions shouldBe client.hpackPolicyOptions
      client.internalSettings shouldBe empty
    }

    "preserve the released server constructor and positional copy" in {
      import Http2ServerSettings.Http2ServerSettingsImpl

      val defaults = Http2ServerSettings(system)
      val marker = new Http2InternalServerSettings {}
      val initial = new Http2ServerSettingsImpl(
        31, defaults.maxHeaderListSize, defaults.maxFrameSize, defaults.requestEntityChunkSize,
        defaults.incomingConnectionLevelBufferSize, defaults.incomingStreamLevelBufferSize,
        defaults.minCollectStrictEntitySize, defaults.outgoingControlFrameBufferSize, defaults.logFrames,
        defaults.pingInterval, defaults.pingTimeout, defaults.maxConnectionAge,
        defaults.maxConnectionAgeGrace, defaults.maxConnectionAgeJitter,
        defaults.frameTypeThrottleFrameTypes, defaults.frameTypeThrottleCost,
        defaults.frameTypeThrottleBurst, defaults.frameTypeThrottleInterval, Some(marker))

      initial.maxConcurrentStreams shouldBe 31
      initial.internalSettings shouldBe Some(marker)
      initial.acceptAsteriskOptions shouldBe false
      initial.hpackPolicyOptions shouldBe empty
      initial.incomingFlowControlIsolatedStreams shouldBe 0

      val policy: org.apache.pekko.http.javadsl.settings.HpackIndexingPolicy = (_, _) => true
      val configured = initial.withAcceptAsteriskOptions(true)
        .withHpackIndexingPolicy(policy)
        .withIncomingFlowControlIsolatedStreams(2)
        .asInstanceOf[Http2ServerSettingsImpl]
      // A method value of the released arity cannot use the new copy with a default policy argument.
      val releasedCopy: Function19[Int, Int, Int, Int, Int, Int, Int, Int, Boolean, FiniteDuration,
        FiniteDuration, Duration, Duration, Double, Set[String], Int, Int, FiniteDuration,
        Option[Http2InternalServerSettings], Http2ServerSettingsImpl] =
        configured.copy
      val copied = releasedCopy(
        32, configured.maxHeaderListSize, configured.maxFrameSize, configured.requestEntityChunkSize,
        configured.incomingConnectionLevelBufferSize, configured.incomingStreamLevelBufferSize,
        configured.minCollectStrictEntitySize, configured.outgoingControlFrameBufferSize,
        configured.logFrames, configured.pingInterval, configured.pingTimeout, configured.maxConnectionAge,
        configured.maxConnectionAgeGrace, configured.maxConnectionAgeJitter,
        configured.frameTypeThrottleFrameTypes, configured.frameTypeThrottleCost,
        configured.frameTypeThrottleBurst, configured.frameTypeThrottleInterval,
        configured.internalSettings)

      copied.maxConcurrentStreams shouldBe 32
      copied.internalSettings shouldBe Some(marker)
      copied.acceptAsteriskOptions shouldBe true
      copied.hpackPolicyOptions.get.policy shouldBe theSameInstanceAs(policy)
      copied.incomingFlowControlIsolatedStreams shouldBe 2
    }

    "preserve the released client constructor and positional copy" in {
      import Http2ClientSettings.Http2ClientSettingsImpl

      val defaults = Http2ClientSettings(system)
      val marker = new Http2InternalClientSettings {}
      val initial = new Http2ClientSettingsImpl(
        37, defaults.maxHeaderListSize, defaults.maxFrameSize, defaults.requestEntityChunkSize,
        defaults.incomingConnectionLevelBufferSize, defaults.incomingStreamLevelBufferSize,
        defaults.outgoingControlFrameBufferSize, defaults.logFrames, defaults.pingInterval,
        defaults.pingTimeout, defaults.maxPersistentAttempts, defaults.persistentConnectionMaxAge,
        defaults.persistentConnectionMaxAgeJitter, defaults.completionTimeout,
        defaults.baseConnectionBackoff, defaults.maxConnectionBackoff, defaults.frameTypeThrottleFrameTypes,
        defaults.frameTypeThrottleCost, defaults.frameTypeThrottleBurst, defaults.frameTypeThrottleInterval,
        Some(marker))

      initial.maxConcurrentStreams shouldBe 37
      initial.internalSettings shouldBe Some(marker)
      initial.hpackPolicyOptions shouldBe empty
      initial.incomingFlowControlIsolatedStreams shouldBe 0

      val policy: org.apache.pekko.http.javadsl.settings.HpackIndexingPolicy = (_, _) => true
      val configured = initial.withHpackIndexingPolicy(policy)
        .withIncomingFlowControlIsolatedStreams(3)
        .asInstanceOf[Http2ClientSettingsImpl]
      // A method value of the released arity cannot use the new copy with a default policy argument.
      val releasedCopy: Function21[Int, Int, Int, Int, Int, Int, Int, Boolean, FiniteDuration,
        FiniteDuration, Int, Duration, Double, FiniteDuration, FiniteDuration, FiniteDuration, Set[String],
        Int, Int, FiniteDuration, Option[Http2InternalClientSettings], Http2ClientSettingsImpl] =
        configured.copy
      val copied = releasedCopy(
        38, configured.maxHeaderListSize, configured.maxFrameSize, configured.requestEntityChunkSize,
        configured.incomingConnectionLevelBufferSize, configured.incomingStreamLevelBufferSize,
        configured.outgoingControlFrameBufferSize, configured.logFrames, configured.pingInterval,
        configured.pingTimeout, configured.maxPersistentAttempts, configured.persistentConnectionMaxAge,
        configured.persistentConnectionMaxAgeJitter, configured.completionTimeout,
        configured.baseConnectionBackoff, configured.maxConnectionBackoff,
        configured.frameTypeThrottleFrameTypes, configured.frameTypeThrottleCost,
        configured.frameTypeThrottleBurst, configured.frameTypeThrottleInterval,
        configured.internalSettings)

      copied.maxConcurrentStreams shouldBe 38
      copied.internalSettings shouldBe Some(marker)
      copied.hpackPolicyOptions.get.policy shouldBe theSameInstanceAs(policy)
      copied.incomingFlowControlIsolatedStreams shouldBe 3
    }

    "apply a value-dependent policy configured through Java HTTP/2 settings" in {
      import org.apache.pekko.http.javadsl.{ settings => javaSettings }

      val policy: javaSettings.HpackIndexingPolicy = (name, value) => name == "x-label" && value == "test"
      val client = javaSettings.ClientConnectionSettings.create("")
      val clientHttp2 = client.getHttp2Settings.withHpackIndexingPolicy(policy)
      val server = javaSettings.ServerSettings.create("")
      val serverHttp2 = server.getHttp2Settings.withHpackIndexingPolicy(policy)

      val clientOptions = client.withHttp2Settings(clientHttp2).getHttp2Settings
        .asInstanceOf[Http2ClientSettings].hpackPolicyOptions
      val serverOptions = server.withHttp2Settings(serverHttp2).getHttp2Settings
        .asInstanceOf[Http2ServerSettings].hpackPolicyOptions
      for (options <- Seq(clientOptions, serverOptions)) {
        val effective = options.get.policy
        effective.skipInsertion("x-label", "test") shouldBe true
        effective.skipInsertion("x-label", "other") shouldBe false
        effective.skipInsertion("x-other", "test") shouldBe false
      }
    }

    "allow standard pseudo-header names as outbound indexing policy selectors" in {
      val settings = Http2ClientSettings(
        """pekko.http.client.http2.hpack-no-index-headers = [":Path"]""")
      val policy = settings.hpackPolicyOptions.get.policy
      policy.skipInsertion(":path", "/ordinary") shouldBe true
      policy.skipInsertion(":method", "GET") shouldBe false
    }

    "preserve default receive flow control when isolation is zero or null" in {
      Http2ServerSettings(system).incomingFlowControlIsolatedStreams shouldBe 0
      Http2ClientSettings(system).incomingFlowControlIsolatedStreams shouldBe 0
      for (value <- Seq("0", "null")) {
        Http2ServerSettings(s"pekko.http.server.http2.incoming-flow-control-isolated-streams = $value") shouldBe
        Http2ServerSettings(system)
        Http2ClientSettings(s"pekko.http.client.http2.incoming-flow-control-isolated-streams = $value") shouldBe
        Http2ClientSettings(system)
      }
    }

    "retain configured receive isolation when replacing internal HTTP/2 settings" in {
      val client = Http2ClientSettings("pekko.http.client.http2.incoming-flow-control-isolated-streams = 2")
      val server = Http2ServerSettings("pekko.http.server.http2.incoming-flow-control-isolated-streams = 3")
      val clientMarker = new Http2InternalClientSettings {}
      val serverMarker = new Http2InternalServerSettings {}
      client.internalSettings shouldBe empty
      server.internalSettings shouldBe empty

      val updatedClient = client.withInternalSettings(clientMarker).withLogFrames(true)
      val updatedServer = server.withInternalSettings(serverMarker).withLogFrames(true)

      updatedClient.incomingFlowControlIsolatedStreams shouldBe 2
      updatedServer.incomingFlowControlIsolatedStreams shouldBe 3
      updatedClient.internalSettings.get shouldBe theSameInstanceAs(clientMarker)
      updatedServer.internalSettings.get shouldBe theSameInstanceAs(serverMarker)
      updatedClient.logFrames shouldBe true
      updatedServer.logFrames shouldBe true
    }

    "set or clear receive isolation through Java while preserving other settings" in {
      import org.apache.pekko.http.javadsl.{ settings => javaSettings }

      val policy: javaSettings.HpackIndexingPolicy = (_, _) => true
      val client = javaSettings.ClientConnectionSettings.create(
        "pekko.http.client.http2.incoming-flow-control-isolated-streams = 2")
      val server = javaSettings.ServerSettings.create(
        "pekko.http.server.http2.incoming-flow-control-isolated-streams = 3")
      val tunedClient = client.getHttp2Settings.withSendAsteriskOptions(true)
        .withHpackIndexingPolicy(policy).withIncomingFlowControlIsolatedStreams(4)
      val tunedServer = server.getHttp2Settings.withAcceptAsteriskOptions(true)
        .withHpackIndexingPolicy(policy).withIncomingFlowControlIsolatedStreams(0)

      val effectiveClient = client.withHttp2Settings(tunedClient).getHttp2Settings
      val effectiveServer = server.withHttp2Settings(tunedServer).getHttp2Settings
      client.getHttp2Settings.getIncomingFlowControlIsolatedStreams shouldBe 2
      server.getHttp2Settings.getIncomingFlowControlIsolatedStreams shouldBe 3
      effectiveClient.getIncomingFlowControlIsolatedStreams shouldBe 4
      effectiveServer.getIncomingFlowControlIsolatedStreams shouldBe 0
      effectiveClient.getSendAsteriskOptions shouldBe true
      effectiveServer.getAcceptAsteriskOptions shouldBe true
      effectiveClient.getHpackIndexingPolicy.get() shouldBe theSameInstanceAs(policy)
      effectiveServer.getHpackIndexingPolicy.get() shouldBe theSameInstanceAs(policy)
    }

    "apply the strict collection limit only while receive isolation is enabled" in {
      val enabled = Http2ServerSettings(system).withMaxConcurrentStreams(1)
        .withMinCollectStrictEntitySize(65535).withIncomingFlowControlIsolatedStreams(1)
      enabled.minCollectStrictEntitySize shouldBe 65535
      enabled.incomingFlowControlIsolatedStreams shouldBe 1

      val disabled = enabled.withIncomingFlowControlIsolatedStreams(0).withMinCollectStrictEntitySize(65536)
      disabled.minCollectStrictEntitySize shouldBe 65536
      disabled.incomingFlowControlIsolatedStreams shouldBe 0
      intercept[IllegalArgumentException](disabled.withIncomingFlowControlIsolatedStreams(1))
        .getMessage should include("min-collect-strict-entity-size <= 65535")
    }

    "validate startup window capacity for isolated receive flow control" in {
      val serverConfig = "pekko.http.server.http2.incoming-flow-control-isolated-streams = 2"
      val clientConfig = "pekko.http.client.http2.incoming-flow-control-isolated-streams = 2"
      val server = Http2ServerSettings(serverConfig)
      val client = Http2ClientSettings(clientConfig)
      org.apache.pekko.http.javadsl.settings.Http2ServerSettings.create(serverConfig) shouldBe server
      org.apache.pekko.http.javadsl.settings.ClientConnectionSettings.create(clientConfig) shouldBe
      ClientConnectionSettings(clientConfig)
      ClientConnectionSettings(clientConfig).http2Settings shouldBe client
      server.withLogFrames(true).incomingFlowControlIsolatedStreams shouldBe 2
      client.withRequestEntityChunkSize(4096).incomingFlowControlIsolatedStreams shouldBe 2
      Http2CommonSettings.isolatedReceiveStreamBudget(server) shouldBe server.incomingStreamLevelBufferSize
      Http2CommonSettings.isolatedReceiveStreamBudget(client.withIncomingConnectionLevelBufferSize(196605)) shouldBe
      65535

      intercept[IllegalArgumentException](server.withIncomingConnectionLevelBufferSize(196604))
        .getMessage should include("initial 65535-byte stream window")
      intercept[IllegalArgumentException](client.withIncomingStreamLevelBufferSize(65534))
        .getMessage should include("initial 65535-byte stream window")
      intercept[IllegalArgumentException](
        Http2ServerSettings("pekko.http.server.http2.incoming-flow-control-isolated-streams = -1"))
        .getMessage should include("must be >= 0")
      intercept[IllegalArgumentException](
        Http2ClientSettings("pekko.http.client.http2.incoming-flow-control-isolated-streams = 2147483647"))
        .getMessage should include("initial 65535-byte stream window")
      intercept[IllegalArgumentException](Http2ServerSettings(
        """pekko.http.server.http2 {
          |  incoming-flow-control-isolated-streams = 1
          |  max-concurrent-streams = 1
          |  min-collect-strict-entity-size = 65536
          |}""".stripMargin))
        .getMessage should include("min-collect-strict-entity-size <= 65535")
    }

    "require ping-timeout to be evenly divisable by ping-interval" in {
      import Http2CommonSettings.validate
      val default = Http2ClientSettings(system)
      validate(default) // default is disabled, should be ok
      validate(default.withPingInterval(4.seconds)) // undefined timeout means same as interval
      validate(default.withPingTimeout(2.seconds)) // if ping not enabled (interval 0) it does not matter
      validate(default.withPingInterval(4.seconds).withPingTimeout(0.seconds)) // undefined timeout means same as interval
      validate(default.withPingInterval(4.seconds).withPingTimeout(2.seconds)) // evenly divisible is ok
      intercept[IllegalArgumentException] {
        validate(default.withPingInterval(4.seconds).withPingTimeout(502.millis)) // not evenly divisible should throw
      }
      intercept[IllegalArgumentException] {
        validate(default.withPingInterval(4.seconds).withPingTimeout(5.seconds)) // larger than interval should throw
      }
    }

  }

}
