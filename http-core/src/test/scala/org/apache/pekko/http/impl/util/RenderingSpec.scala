/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.util

import org.apache.pekko
import pekko.event.Logging
import pekko.http.scaladsl.model.headers.{ CustomHeader, RawHeader }
import pekko.testkit.EventFilter
import org.scalatest.matchers.should.Matchers

import scala.reflect.{ classTag, ClassTag }

class RenderingSpec extends PekkoSpecWithMaterializer with Matchers {
  override protected def failOnSevereMessages: Boolean = true

  "The StringRendering should" should {
    "correctly render Ints and Longs to decimal" in {
      (new StringRendering ~~ 0).get shouldEqual "0"
      (new StringRendering ~~ 123456789).get shouldEqual "123456789"
      (new StringRendering ~~ -123456789L).get shouldEqual "-123456789"
    }

    "correctly render Ints and Longs to hex" in {
      (new StringRendering ~~% 0).get shouldEqual "0"
      (new StringRendering ~~% 65535).get shouldEqual "ffff"
      (new StringRendering ~~% 65537).get shouldEqual "10001"
      (new StringRendering ~~% -10L).get shouldEqual "fffffffffffffff6"
    }

    "render quality values with up to three decimals as before" in {
      def render(f: Float): String = (new StringRendering ~~ f).get
      render(0f) shouldEqual "0.0"
      render(1f) shouldEqual "1.0"
      render(0.5f) shouldEqual "0.5"
      render(0.25f) shouldEqual "0.25"
      render(0.874f) shouldEqual "0.874"
      render(0.001f) shouldEqual "0.001"
      render(0.999f) shouldEqual "0.999"
      // a tie between two three-decimal values still rounds to the even one
      render(0.0625f) shouldEqual "0.062"

      val previousFormat =
        new java.text.DecimalFormat("0.0##", java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ROOT))
      for (i <- 5 to 9994) {
        val f = i / 10000f
        withClue(s"$f: ") { render(f) shouldEqual previousFormat.format(f) }
      }
    }

    "not round a quality value to 0 or 1 when it is not 0 or 1" in {
      def render(f: Float): String = (new StringRendering ~~ f).get
      render(0.0004f) shouldEqual "0.001"
      render(0.00049f) shouldEqual "0.001"
      render(1e-10f) shouldEqual "0.001"
      render(java.lang.Float.MIN_VALUE) shouldEqual "0.001"
      render(0.9996f) shouldEqual "0.999"
      render(0.9999f) shouldEqual "0.999"
      render(Math.nextDown(1f)) shouldEqual "0.999"
    }

    "correctly render plain Strings" in {
      (new StringRendering ~~ "").get shouldEqual ""
      (new StringRendering ~~ "hello").get shouldEqual "hello"
    }

    "correctly render escaped Strings" in {
      (new StringRendering ~~# "").get shouldEqual "\"\""
      (new StringRendering ~~# "hello").get shouldEqual "hello"
      (new StringRendering ~~# """hel"lo""").get shouldEqual """"hel\"lo""""
    }
  }

  "Renderings" should {
    trait RenderingSetup {
      type R <: Rendering
      def create(): R
      def result(r: R): String
      def tag: String
      def logsWarning: Boolean
    }
    def setup[_R <: Rendering: ClassTag](_create: => _R, _logsWarning: Boolean)(_result: _R => String): RenderingSetup =
      new RenderingSetup {
        override type R = _R
        override def create(): _R = _create
        override def result(r: _R): String = _result(r)
        override val tag: String = classTag[R].runtimeClass.getSimpleName
        override val logsWarning: Boolean = _logsWarning
      }

    val renderings: Seq[RenderingSetup] = Seq(
      setup(new StringRendering, _logsWarning = false)(_.get),
      setup(new ByteArrayRendering(1000, Logging(system, "test").warning), _logsWarning = true)(r => new String(r.get)),
      setup(new ByteStringRendering(1000, Logging(system, "test").warning), _logsWarning = true)(_.get.utf8String))

    renderings.foreach { setup =>
      def expectWarning[T](pattern: String)(block: => T): T =
        if (setup.logsWarning) EventFilter.warning(pattern = pattern, occurrences = 1).intercept(block)
        else block

      setup.tag should {
        "render correct headers correctly" in {
          val r = setup.create()
          val rendered = setup.result(r ~~ RawHeader("Test", "value"))

          rendered shouldBe "Test: value\r\n"
        }
        "do not render header with invalid name" in {
          val r = setup.create()
          val rendered =
            EventFilter.warning(pattern = "Invalid outgoing header was discarded").intercept {
              setup.result(r ~~ RawHeader("X-Broken\r-Header", "value"))
            }

          rendered shouldBe ""
        }
        "do not render header with invalid value" in {
          val r = setup.create()
          val rendered =
            EventFilter.warning(pattern = "Invalid outgoing header was discarded").intercept {
              setup.result(r ~~ RawHeader("Test", "broken\nvalue"))
            }

          rendered shouldBe ""
        }
        // NUL is not a legal field-value character and can truncate the value in a consumer that treats it as a
        // C string, so it must not reach the wire either
        "do not render header with NUL in the value" in {
          val r = setup.create()
          val rendered =
            EventFilter.warning(pattern = "Invalid outgoing header was discarded").intercept {
              setup.result(r ~~ RawHeader("Test", "broken\u0000value"))
            }

          rendered shouldBe ""
        }
        "do not render header with another control character or DEL in the value" in {
          Seq("broken\u0001value", "broken\u001bvalue", "broken\u007fvalue").foreach { value =>
            val r = setup.create()
            val rendered =
              expectWarning("Invalid outgoing header was discarded") {
                setup.result(r ~~ RawHeader("Test", value))
              }

            rendered shouldBe ""
          }
        }
        "do not render header with a non-Latin-1 character whose low byte is a control character or DEL" in {
          Seq("broken\u0100value", "broken\u0101value", "broken\u010dvalue", "broken\u010avalue",
            "broken\u017fvalue").foreach { value =>
            val r = setup.create()
            val rendered =
              expectWarning("Invalid outgoing header was discarded") {
                setup.result(r ~~ RawHeader("Test", value))
              }

            rendered shouldBe ""
          }
        }
        "render header with HTAB and with characters above DEL in the value" in {
          val r = setup.create()
          val rendered = setup.result(r ~~ RawHeader("Test", "a\tb \u00e9"))

          rendered should startWith("Test: a\tb ")
          rendered should endWith("\r\n")
        }
        "do not render header with a name that is not a token" in {
          Seq("", "Bad Name", "Bad:Name", "Bad\u0001Name", "B\u00e4d").foreach { name =>
            val r = setup.create()
            val rendered =
              expectWarning("Invalid outgoing header was discarded. Illegal header name:") {
                setup.result(r ~~ RawHeader(name, "value"))
              }

            rendered shouldBe ""
          }
        }
        "do not render a custom header with an illegal or null name" in {
          Seq("Bad Name", null).foreach { invalidName =>
            val header = new CustomHeader {
              override def name(): String = invalidName
              override def value(): String = "value"
              override def renderInRequests(): Boolean = true
              override def renderInResponses(): Boolean = true
            }
            val r = setup.create()
            val rendered =
              expectWarning("Invalid outgoing header was discarded. Illegal header name:") {
                setup.result(r ~~ header)
              }

            rendered shouldBe ""
          }
        }
      }
    }
  }
}
