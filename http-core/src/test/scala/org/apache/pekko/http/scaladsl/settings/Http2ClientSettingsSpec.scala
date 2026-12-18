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

package org.apache.pekko.http.scaladsl.settings

import java.time.temporal.ChronoUnit

import com.typesafe.config.{ ConfigException, ConfigFactory }

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.http.javadsl
import pekko.http.scaladsl.{ ClientTransport, Http }
import pekko.stream.scaladsl.Flow
import pekko.testkit.PekkoSpec
import pekko.util.ByteString

import scala.concurrent.Future
import scala.concurrent.duration._

class Http2ClientSettingsSpec extends PekkoSpec {

  "Http2ClientSettings expose-zero-length-response-trailers" should {
    val path = "pekko.http.client.http2.expose-zero-length-response-trailers"

    "stay off when a direct Config omits the option" in {
      val config = system.settings.config.withoutPath(path)
      config.hasPathOrNull(path) should ===(false)

      val settings = Http2ClientSettings(config)
      settings.exposeZeroLengthResponseTrailers should ===(false)
      settings.getExposeZeroLengthResponseTrailers should ===(false)
    }

    "stay off when null masks an opt-in in a direct Config" in {
      val enabled = com.typesafe.config.ConfigFactory.parseString(s"$path = on").withFallback(system.settings.config)
      val config = com.typesafe.config.ConfigFactory.parseString(s"$path = null").withFallback(enabled)
      config.hasPathOrNull(path) should ===(true)
      config.hasPath(path) should ===(false)

      val settings = Http2ClientSettings(config)
      settings.exposeZeroLengthResponseTrailers should ===(false)
      settings.getExposeZeroLengthResponseTrailers should ===(false)
    }

    "honour an explicit opt-in in a direct Config" in {
      val config = com.typesafe.config.ConfigFactory.parseString(s"$path = on").withFallback(system.settings.config)
      val settings = Http2ClientSettings(config)
      settings.exposeZeroLengthResponseTrailers should ===(true)
      settings.getExposeZeroLengthResponseTrailers should ===(true)
    }
  }

  "Http2ClientSettings send-goaway-on-graceful-close" should {
    val path = "pekko.http.client.http2.send-goaway-on-graceful-close"

    "only use the disabled default for an omitted key in a direct Config" in {
      val config = system.settings.config.withoutPath(path)
      config.hasPathOrNull(path) shouldBe false
      Http2ClientSettings(config).sendGoAwayOnGracefulClose shouldBe false

      val enabled = ConfigFactory.parseString(s"$path = on").withFallback(config)
      Http2ClientSettings(enabled).sendGoAwayOnGracefulClose shouldBe true
    }

    "reject an explicitly null or wrongly typed option in a direct Config" in {
      val defaults = system.settings.config
      val nullValue = ConfigFactory.parseString(s"$path = null").withFallback(defaults)
      val wrongType = ConfigFactory.parseString(s"$path = [true]").withFallback(defaults)
      intercept[ConfigException.Null] { Http2ClientSettings(nullValue) }
      intercept[ConfigException.WrongType] { Http2ClientSettings(wrongType) }
    }

    "default to false and accept an explicit opt-in" in {
      Http2ClientSettings(system).sendGoAwayOnGracefulClose shouldBe false
      Http2ClientSettings("pekko.http.client.http2.send-goaway-on-graceful-close = on")
        .sendGoAwayOnGracefulClose shouldBe true
    }

    "set and read the option through the Java API" in {
      val settings: javadsl.settings.Http2ClientSettings = Http2ClientSettings(system)
      val enabled = settings.withSendGoAwayOnGracefulClose(true)
      enabled.getSendGoAwayOnGracefulClose shouldBe true
      enabled.withSendGoAwayOnGracefulClose(false).getSendGoAwayOnGracefulClose shouldBe false
    }

    "pass the opt-in to the transport through both direct connection builders" in {
      val observed = Vector.newBuilder[(String, Int, Boolean)]
      val transport = new ClientTransport {
        override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
            implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] = {
          val _ = observed += ((host, port, settings.http2Settings.sendGoAwayOnGracefulClose))
          Flow[ByteString].mapMaterializedValue(_ => fail("The builder must not materialize the transport"))
        }
      }

      val scalaDefaults = ClientConnectionSettings(system).withTransport(transport)
      val scalaSettings = scalaDefaults.mapHttp2Settings(_.withSendGoAwayOnGracefulClose(true))
      val _ = Http().connectionTo("scala.example").toPort(8443).withClientConnectionSettings(scalaSettings).http2()

      val javaDefaults = javadsl.settings.ClientConnectionSettings.create(system)
        .withTransport(javadsl.ClientTransport.fromScala(transport))
      val javaSettings = javaDefaults.withHttp2Settings(
        javaDefaults.getHttp2Settings.withSendGoAwayOnGracefulClose(true))
      val _ = javadsl.Http.get(system).connectionTo("java.example").toPort(8443)
        .withClientConnectionSettings(javaSettings).http2()

      observed.result() shouldBe Vector(("scala.example", 8443, true), ("java.example", 8443, true))
      scalaDefaults.http2Settings.sendGoAwayOnGracefulClose shouldBe false
      javaDefaults.getHttp2Settings.getSendGoAwayOnGracefulClose shouldBe false
    }

    "preserve the setting and its value semantics across ordinary copies" in {
      val defaults = Http2ClientSettings(system)
      val enabled = defaults.withSendGoAwayOnGracefulClose(true)
      val copied = enabled.withMaxConcurrentStreams(17)
      copied.sendGoAwayOnGracefulClose shouldBe true
      copied.maxConcurrentStreams shouldBe 17
      enabled shouldBe defaults.withSendGoAwayOnGracefulClose(true)
      enabled.hashCode shouldBe defaults.withSendGoAwayOnGracefulClose(true).hashCode
      enabled.withSendGoAwayOnGracefulClose(false) shouldBe defaults
    }

    "retain internal settings when opting in or out" in {
      val first = new Http2InternalClientSettings {}
      val second = new Http2InternalClientSettings {}
      val defaults = Http2ClientSettings(system).withInternalSettings(first)
      val enabled = defaults.withSendGoAwayOnGracefulClose(true)
      enabled.internalSettings shouldBe Some(first)
      enabled.withSendGoAwayOnGracefulClose(false).internalSettings shouldBe Some(first)
      val replaced = enabled.withInternalSettings(second)
      replaced.sendGoAwayOnGracefulClose shouldBe true
      replaced.internalSettings shouldBe Some(second)
      replaced.withSendGoAwayOnGracefulClose(false).internalSettings shouldBe Some(second)

      val copied = enabled.asInstanceOf[Http2ClientSettings.Http2ClientSettingsImpl]
        .copy(internalSettings = Some(second))
      copied.sendGoAwayOnGracefulClose shouldBe true
      copied.internalSettings shouldBe Some(second)
    }
  }

  "Http2ClientSettings persistent-connection-max-age" should {

    "be disabled by default" in {
      val settings = Http2ClientSettings(system)
      settings.persistentConnectionMaxAge should ===(Duration.Inf)
      settings.getPersistentConnectionMaxAge should ===(ChronoUnit.FOREVER.getDuration)
      settings.internalSettings should ===(None)
    }

    "accept a finite value from config" in {
      val settings = Http2ClientSettings("pekko.http.client.http2.persistent-connection-max-age = 2s")
      settings.persistentConnectionMaxAge should ===(2.seconds)
      settings.getPersistentConnectionMaxAge should ===(java.time.Duration.ofSeconds(2))
    }

    "round-trip an infinite value through the Java API" in {
      val settings = Http2ClientSettings(system).withPersistentConnectionMaxAge(Duration.Inf)
      settings.getPersistentConnectionMaxAge should ===(ChronoUnit.FOREVER.getDuration)
      val roundTripped = settings.withPersistentConnectionMaxAge(settings.getPersistentConnectionMaxAge)
      roundTripped.getPersistentConnectionMaxAge should ===(ChronoUnit.FOREVER.getDuration)
    }

    "round-trip a finite value through the Java API" in {
      val settings = Http2ClientSettings(system).withPersistentConnectionMaxAge(2.minutes)
      settings.getPersistentConnectionMaxAge should ===(java.time.Duration.ofMinutes(2))
      val roundTripped = settings.withPersistentConnectionMaxAge(settings.getPersistentConnectionMaxAge)
      roundTripped.getPersistentConnectionMaxAge should ===(java.time.Duration.ofMinutes(2))
    }

    "keep sub-millisecond precision through the Java API" in {
      val age = java.time.Duration.ofNanos(1)
      Http2ClientSettings(system).withPersistentConnectionMaxAge(age).getPersistentConnectionMaxAge should ===(age)
    }

    "reject a zero or negative value" in {
      intercept[IllegalArgumentException] {
        Http2ClientSettings("pekko.http.client.http2.persistent-connection-max-age = 0s")
      }
      intercept[IllegalArgumentException] {
        Http2ClientSettings("pekko.http.client.http2.persistent-connection-max-age = -1s")
      }
    }
  }

  "Http2ClientSettings persistent-connection-max-age-jitter" should {

    "default to 0.1" in {
      val settings = Http2ClientSettings(system)
      settings.persistentConnectionMaxAgeJitter should ===(0.1)
      settings.getPersistentConnectionMaxAgeJitter should ===(0.1)
    }

    "accept a value from config and programmatically" in {
      Http2ClientSettings("pekko.http.client.http2.persistent-connection-max-age-jitter = 0.25")
        .persistentConnectionMaxAgeJitter should ===(0.25)
      Http2ClientSettings(system).withPersistentConnectionMaxAgeJitter(0.2)
        .persistentConnectionMaxAgeJitter should ===(0.2)
    }

    "reject a value outside of [0, 1)" in {
      intercept[IllegalArgumentException] {
        Http2ClientSettings("pekko.http.client.http2.persistent-connection-max-age-jitter = -0.1")
      }
      intercept[IllegalArgumentException] {
        Http2ClientSettings("pekko.http.client.http2.persistent-connection-max-age-jitter = 1")
      }
    }
  }

  "Http2ClientSettings frame-type-throttle" should {

    "set the cost and burst through the Java API" in {
      val settings: javadsl.settings.Http2ClientSettings = Http2ClientSettings(system)
      val updated = settings.withFrameTypeThrottleCost(5).withFrameTypeThrottleBurst(7)
      updated.getFrameTypeThrottleCost() should ===(5)
      updated.getFrameTypeThrottleBurst() should ===(7)
    }

    "accept a burst of zero" in {
      Http2ClientSettings("pekko.http.client.http2.frame-type-throttle.burst = 0").frameTypeThrottleBurst should ===(0)
    }

    "reject a zero or negative cost" in {
      intercept[IllegalArgumentException] {
        Http2ClientSettings("pekko.http.client.http2.frame-type-throttle.cost = 0")
      }
      intercept[IllegalArgumentException] {
        Http2ClientSettings("pekko.http.client.http2.frame-type-throttle.cost = -1")
      }
    }

    "reject a negative burst" in {
      intercept[IllegalArgumentException] {
        Http2ClientSettings("pekko.http.client.http2.frame-type-throttle.burst = -1")
      }
    }

    "accept an invalid cost and burst when no frame types are throttled" in {
      val settings = Http2ClientSettings("""
        pekko.http.client.http2.frame-type-throttle {
          frame-types = []
          cost = 0
          burst = -1
        }
      """)
      settings.frameTypeThrottleCost should ===(0)
      settings.frameTypeThrottleBurst should ===(-1)
    }
  }
}
