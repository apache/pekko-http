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

package org.apache.pekko.http.impl.engine.parsing

import org.apache.pekko
import pekko.event.NoLogging
import pekko.http.impl.engine.parsing.SpecializedHeaderValueParsers.ContentLengthParser
import pekko.http.impl.settings.ParserSettingsImpl
import pekko.http.scaladsl.model.HttpHeader
import pekko.http.scaladsl.model.headers.`Content-Length`
import pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.typesafe.config.ConfigFactory

abstract class ContentLengthHeaderParserSpec(mode: String, newLine: String) extends AnyWordSpec with Matchers {

  s"specialized ContentLength parser (mode: $mode)" should {
    "accept zero" in {
      parse("0") shouldEqual `Content-Length`(0L)
    }
    "accept positive value" in {
      parse("43234398") shouldEqual `Content-Length`(43234398L)
    }
    "accept positive value > Int.MaxValue <= Long.MaxValue" in {
      parse("274877906944") shouldEqual `Content-Length`(274877906944L)
      parse("9223372036854775807") shouldEqual `Content-Length`(Long.MaxValue)
    }
    "don't accept positive value > Long.MaxValue" in {
      a[ParsingException] should be thrownBy parse("9223372036854775808") // Long.MaxValue + 1
      a[ParsingException] should be thrownBy parse("92233720368547758070") // Long.MaxValue * 10 which is 0 taken overflow into account
      a[ParsingException] should be thrownBy parse("92233720368547758080") // (Long.MaxValue + 1) * 10 which is 0 taken overflow into account
      // overflow that wraps to a small positive value (was not caught by the old `result < 0` check)
      a[ParsingException] should be thrownBy parse("18446744073709551634") // ~2^64+18, wraps to 18 in signed Long
    }
  }

  private def parse(value: String): HttpHeader = {
    val parser = HttpHeaderParser.unprimed(ParserSettingsImpl.forServer(ConfigFactory.load()), NoLogging, _ => ())
    val input = ByteString(value + newLine)
    val next = ContentLengthParser(parser, input, 0, _ => ())
    next shouldEqual input.length
    parser.resultHeader
  }

}

class ContentLengthHeaderParserCRLFSpec extends ContentLengthHeaderParserSpec("CRLF", "\r\n")

class ContentLengthHeaderParserLFSpec extends ContentLengthHeaderParserSpec("LF", "\n")
