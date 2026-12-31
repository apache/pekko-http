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

package org.apache.pekko.http.scaladsl.model

import java.nio.charset.Charset
import java.net.InetAddress
import org.apache.pekko
import pekko.http.impl.model.JavaUri
import pekko.http.impl.util.StringRendering
import org.scalatest.matchers.{ MatchResult, Matcher }
import org.parboiled2.UTF8
import Uri._
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.jdk.CollectionConverters._

class UriSpec extends AnyWordSpec with Matchers {

  "Uri.Host instances" should {

    "correctly parse empty hosts" in {
      Host("") shouldEqual Host.Empty
    }

    "parse correctly from IPv4 literals" in {
      Host("192.0.2.16") shouldEqual IPv4Host("192.0.2.16")
      Host("255.0.0.0") shouldEqual IPv4Host("255.0.0.0")
      Host("0.0.0.0") shouldEqual IPv4Host("0.0.0.0")
      Host("1.0.0.0") shouldEqual IPv4Host("1.0.0.0")
      Host("2.0.0.0") shouldEqual IPv4Host("2.0.0.0")
      Host("3.0.0.0") shouldEqual IPv4Host("3.0.0.0")
      Host("30.0.0.0") shouldEqual IPv4Host("30.0.0.0")
    }

    "recognize an IPv4 host immediately followed by a query or fragment" in {
      Uri("http://192.0.2.1?x=y").authority.host.isIPv4 shouldBe true
      Uri("http://192.0.2.1#abc").authority.host.isIPv4 shouldBe true
      Uri("http://192.0.2.1.example?x=y").authority.host shouldEqual NamedHost("192.0.2.1.example")
    }

    "reject out-of-range IPv4 octets in IPv4Host" in {
      an[IllegalArgumentException] should be thrownBy IPv4Host("192.0.2.256")
      an[IllegalArgumentException] should be thrownBy IPv4Host("192.0.2.257")
      an[IllegalArgumentException] should be thrownBy IPv4Host("192.0.2.-1")
    }

    "accept IPv4 octets at both boundaries in IPv4Host" in {
      IPv4Host("0.0.0.0").address shouldEqual "0.0.0.0"
      IPv4Host("255.255.255.255").address shouldEqual "255.255.255.255"
    }

    "support inetAddresses round-trip for Inet4Addresses" in {
      def roundTrip(ip: String): Unit = {
        val inetAddr = InetAddress.getByName(ip)
        val addr = Host(inetAddr)
        addr shouldEqual IPv4Host(ip)
        addr.inetAddresses shouldEqual Seq(inetAddr)
      }

      roundTrip("192.0.2.16")
      roundTrip("192.0.2.16")
      roundTrip("255.0.0.0")
      roundTrip("0.0.0.0")
      roundTrip("1.0.0.0")
      roundTrip("2.0.0.0")
      roundTrip("3.0.0.0")
      roundTrip("30.0.0.0")
    }

    "parse correctly from IPv6 literals (RFC2732)" in {
      // various
      Host("[FEDC:BA98:7654:3210:FEDC:BA98:7654:3210]") shouldEqual IPv6Host("FEDCBA9876543210FEDCBA9876543210",
        "FEDC:BA98:7654:3210:FEDC:BA98:7654:3210")
      Host("[1080:0:0:0:8:800:200C:417A]") shouldEqual IPv6Host("108000000000000000080800200C417A",
        "1080:0:0:0:8:800:200C:417A")
      Host("[3ffe:2a00:100:7031::1]") shouldEqual IPv6Host("3ffe2a00010070310000000000000001", "3ffe:2a00:100:7031::1")
      Host("[1080::8:800:200C:417A]") shouldEqual IPv6Host("108000000000000000080800200C417A", "1080::8:800:200C:417A")
      Host("[::192.9.5.5]") shouldEqual IPv6Host("000000000000000000000000C0090505", "::192.9.5.5")
      Host("[::FFFF:129.144.52.38]") shouldEqual IPv6Host("00000000000000000000FFFF81903426", "::FFFF:129.144.52.38")
      Host("[2010:836B:4179::836B:4179]") shouldEqual IPv6Host("2010836B4179000000000000836B4179",
        "2010:836B:4179::836B:4179")

      // Quad length
      Host("[abcd::]") shouldEqual IPv6Host("ABCD0000000000000000000000000000", "abcd::")
      Host("[abcd::1]") shouldEqual IPv6Host("ABCD0000000000000000000000000001", "abcd::1")
      Host("[abcd::12]") shouldEqual IPv6Host("ABCD0000000000000000000000000012", "abcd::12")
      Host("[abcd::123]") shouldEqual IPv6Host("ABCD0000000000000000000000000123", "abcd::123")
      Host("[abcd::1234]") shouldEqual IPv6Host("ABCD0000000000000000000000001234", "abcd::1234")

      // Full length
      Host("[2001:0db8:0100:f101:0210:a4ff:fee3:9566]") shouldEqual IPv6Host("20010db80100f1010210a4fffee39566",
        "2001:0db8:0100:f101:0210:a4ff:fee3:9566") // lower hex
      Host("[2001:0DB8:0100:F101:0210:A4FF:FEE3:9566]") shouldEqual IPv6Host("20010db80100f1010210a4fffee39566",
        "2001:0DB8:0100:F101:0210:A4FF:FEE3:9566") // Upper hex
      Host("[2001:db8:100:f101:210:a4ff:fee3:9566]") shouldEqual IPv6Host("20010db80100f1010210a4fffee39566",
        "2001:db8:100:f101:210:a4ff:fee3:9566")
      Host("[2001:0db8:100:f101:0:0:0:1]") shouldEqual IPv6Host("20010db80100f1010000000000000001",
        "2001:0db8:100:f101:0:0:0:1")
      Host("[1:2:3:4:5:6:255.255.255.255]") shouldEqual IPv6Host("000100020003000400050006FFFFFFFF",
        "1:2:3:4:5:6:255.255.255.255")

      // Legal IPv4
      Host("[::1.2.3.4]") shouldEqual IPv6Host("00000000000000000000000001020304", "::1.2.3.4")
      Host("[3:4::5:1.2.3.4]") shouldEqual IPv6Host("00030004000000000000000501020304", "3:4::5:1.2.3.4")
      Host("[::ffff:1.2.3.4]") shouldEqual IPv6Host("00000000000000000000ffff01020304", "::ffff:1.2.3.4")
      Host("[::0.0.0.0]") shouldEqual IPv6Host("00000000000000000000000000000000", "::0.0.0.0") // Min IPv4
      Host("[::255.255.255.255]") shouldEqual IPv6Host("000000000000000000000000FFFFFFFF", "::255.255.255.255") // Max IPv4

      // Zipper position
      Host("[::1:2:3:4:5:6:7]") shouldEqual IPv6Host("00000001000200030004000500060007", "::1:2:3:4:5:6:7")
      Host("[1::1:2:3:4:5:6]") shouldEqual IPv6Host("00010000000100020003000400050006", "1::1:2:3:4:5:6")
      Host("[1:2::1:2:3:4:5]") shouldEqual IPv6Host("00010002000000010002000300040005", "1:2::1:2:3:4:5")
      Host("[1:2:3::1:2:3:4]") shouldEqual IPv6Host("00010002000300000001000200030004", "1:2:3::1:2:3:4")
      Host("[1:2:3:4::1:2:3]") shouldEqual IPv6Host("00010002000300040000000100020003", "1:2:3:4::1:2:3")
      Host("[1:2:3:4:5::1:2]") shouldEqual IPv6Host("00010002000300040005000000010002", "1:2:3:4:5::1:2")
      Host("[1:2:3:4:5:6::1]") shouldEqual IPv6Host("00010002000300040005000600000001", "1:2:3:4:5:6::1")
      Host("[1:2:3:4:5:6:7::]") shouldEqual IPv6Host("00010002000300040005000600070000", "1:2:3:4:5:6:7::")

      // Zipper length
      Host("[1:1:1::1:1:1:1]") shouldEqual IPv6Host("00010001000100000001000100010001", "1:1:1::1:1:1:1")
      Host("[1:1:1::1:1:1]") shouldEqual IPv6Host("00010001000100000000000100010001", "1:1:1::1:1:1")
      Host("[1:1:1::1:1]") shouldEqual IPv6Host("00010001000100000000000000010001", "1:1:1::1:1")
      Host("[1:1::1:1]") shouldEqual IPv6Host("00010001000000000000000000010001", "1:1::1:1")
      Host("[1:1::1]") shouldEqual IPv6Host("00010001000000000000000000000001", "1:1::1")
      Host("[1::1]") shouldEqual IPv6Host("00010000000000000000000000000001", "1::1")
      Host("[::1]") shouldEqual IPv6Host("00000000000000000000000000000001", "::1") // == localhost
      Host("[::]") shouldEqual IPv6Host("00000000000000000000000000000000", "::") // == all addresses

      // A few more variations
      Host("[21ff:abcd::1]") shouldEqual IPv6Host("21ffabcd000000000000000000000001", "21ff:abcd::1")
      Host("[2001:db8:100:f101::1]") shouldEqual IPv6Host("20010db80100f1010000000000000001", "2001:db8:100:f101::1")
      Host("[a:b:c::12:1]") shouldEqual IPv6Host("000a000b000c00000000000000120001", "a:b:c::12:1")
      Host("[a:b::0:1:2:3]") shouldEqual IPv6Host("000a000b000000000000000100020003", "a:b::0:1:2:3")
    }

    "reconstruct an IPv4-mapped IPv6 host from its bytes" in {
      val host = Host("[::ffff:192.0.2.1]").asInstanceOf[IPv6Host]
      IPv6Host(host.bytes).bytes shouldEqual host.bytes
      IPv6Host(host.bytes.toArray).bytes shouldEqual host.bytes
    }

    "support inetAddresses round-trip for Inet6Addresses" in {
      def fromAddress(address: String): IPv6Host = Host(s"[$address]").asInstanceOf[IPv6Host]
      def roundTrip(ip: String): Unit = {
        val inetAddr = InetAddress.getByName(ip)
        val addr = Host(inetAddr)
        addr.equalsIgnoreCase(fromAddress(ip)) should be(true)
        addr.inetAddresses shouldEqual Seq(inetAddr)
      }

      roundTrip("1:1:1::1:1:1:1")
      roundTrip("::1:2:3:4:5:6:7")
      roundTrip("2001:0DB8:0100:F101:0210:A4FF:FEE3:9566")
      roundTrip("2001:0db8:100:f101:0:0:0:1")
      roundTrip("abcd::12")
      roundTrip("::192.9.5.5")
    }

    "parse correctly from NamedHost literals" in {
      Host("www.spray.io") shouldEqual NamedHost("www.spray.io")
      Host("localhost") shouldEqual NamedHost("localhost")
      Host("%2FH%C3%A4ll%C3%B6%5C") shouldEqual NamedHost("""/hällö\""")
    }

    "not accept illegal IPv4 literals" in {
      Host("01.0.0.0") shouldBe a[NamedHost]
      Host("001.0.0.0") shouldBe a[NamedHost]
      Host("00.0.0.0") shouldBe a[NamedHost]
      Host("000.0.0.0") shouldBe a[NamedHost]
      Host("256.0.0.0") shouldBe a[NamedHost]
      Host("300.0.0.0") shouldBe a[NamedHost]
      Host("1111.0.0.0") shouldBe a[NamedHost]
      Host("-1.0.0.0") shouldBe a[NamedHost]
      Host("0.0.0") shouldBe a[NamedHost]
      Host("0.0.0.") shouldBe a[NamedHost]
      Host("0.0.0.0.") shouldBe a[NamedHost]
      Host("0.0.0.0.0") shouldBe a[NamedHost]
      Host("0.0..0") shouldBe a[NamedHost]
      Host(".0.0.0") shouldBe a[NamedHost]
    }

    "not accept illegal IPv6 literals" in {
      // 5 char quad
      the[IllegalUriException] thrownBy Host("[::12345]") shouldBe {
        IllegalUriException(
          "Illegal URI host: Invalid input '5', expected ':' or ']' (line 1, column 8)",
          "[::12345]\n" +
          "       ^")
      }

      // Two zippers
      a[IllegalUriException] should be thrownBy Host("[abcd::abcd::abcd]")

      // Triple-colon zipper
      a[IllegalUriException] should be thrownBy Host("[:::1234]")
      a[IllegalUriException] should be thrownBy Host("[1234:::1234:1234]")
      a[IllegalUriException] should be thrownBy Host("[1234:1234:::1234]")
      a[IllegalUriException] should be thrownBy Host("[1234:::]")

      // No quads, just IPv4
      a[IllegalUriException] should be thrownBy Host("[1.2.3.4]")
      a[IllegalUriException] should be thrownBy Host("[0001.0002.0003.0004]")

      // Five quads
      a[IllegalUriException] should be thrownBy Host("[0000:0000:0000:0000:0000:1.2.3.4]")

      // Seven quads
      a[IllegalUriException] should be thrownBy Host("[0:0:0:0:0:0:0]")
      a[IllegalUriException] should be thrownBy Host("[0:0:0:0:0:0:0:]")
      a[IllegalUriException] should be thrownBy Host("[0:0:0:0:0:0:0:1.2.3.4]")

      // Nine quads
      a[IllegalUriException] should be thrownBy Host("[0:0:0:0:0:0:0:0:0]")

      // Invalid IPv4 part
      a[IllegalUriException] should be thrownBy Host("[::ffff:001.02.03.004]") // Leading zeros
      a[IllegalUriException] should be thrownBy Host("[::ffff:1.2.3.1111]") // Four char octet
      a[IllegalUriException] should be thrownBy Host("[::ffff:1.2.3.256]") // > 255
      a[IllegalUriException] should be thrownBy Host("[::ffff:311.2.3.4]") // > 155
      a[IllegalUriException] should be thrownBy Host("[::ffff:1.2.3:4]") // Not a dot
      a[IllegalUriException] should be thrownBy Host("[::ffff:1.2.3]") // Missing octet
      a[IllegalUriException] should be thrownBy Host("[::ffff:1.2.3.]") // Missing octet
      a[IllegalUriException] should be thrownBy Host("[::ffff:1.2.3a.4]") // Hex in octet
      a[IllegalUriException] should be thrownBy Host("[::ffff:1.2.3.4:123]") // Crap input

      // Nonhex
      a[IllegalUriException] should be thrownBy Host("[g:0:0:0:0:0:0]")
    }

    "escape control characters in the error line of a parse failure" in {
      // the error line is logged under the default `error-logging-verbosity = full`, so a raw ESC or NUL in it would
      // let a client inject terminal control sequences or line breaks into log output
      val error = the[IllegalUriException] thrownBy Uri("/a\u001b[31mb")
      error.info.summary should startWith("Illegal URI reference: Invalid input '\\u001b'")
      error.info.detail shouldEqual "/a\\u001b[31mb\n  ^"
      (error.info.detail should not).include("\u001b")
    }
  }

  "Uri.Path instances" should {
    import Path.Empty
    "be parsed and rendered correctly" in {
      def roundTripTo(p: Path, cs: Charset = UTF8) =
        Matcher[String] { s =>
          val rendering = UriRendering.renderPath(new StringRendering, p, cs).get
          if (rendering != s) MatchResult(matches = false, s"The path rendered to '$rendering' rather than '$s'", "<?>")
          else if (Path(s, cs) != p)
            MatchResult(matches = false, s"The string parsed to '${Path(s, cs)}' rather than '$p'", "<?>")
          else MatchResult(matches = true, "<?>", "<?>")
        }

      "" should roundTripTo(Empty)
      "/" should roundTripTo(Path./)
      "a" should roundTripTo("a" :: Empty)
      "//" should roundTripTo(Path./ / "")
      "a/" should roundTripTo("a" :: Path./)
      "/a" should roundTripTo(Path / "a")
      "/abc/de/f" should roundTripTo(Path / "abc" / "de" / "f")
      "abc/de/f/" should roundTripTo("abc" :: '/' :: "de" :: '/' :: "f" :: Path./)
      "abc///de" should roundTripTo("abc" :: '/' :: '/' :: '/' :: "de" :: Empty)
      "/abc%2F" should roundTripTo(Path / "abc/")
      "/:foo:/" should roundTripTo(Path / ":foo:" / "")
      "/%2520" should roundTripTo(Path / "%20")
      "/foo%20bar" should roundTripTo(Path / "foo bar")
      "H%C3%A4ll%C3%B6" should roundTripTo("Hällö" :: Empty)
      "/%2F%5C" should roundTripTo(Path / """/\""")
      "/foo%F0%9F%92%A9bar" should roundTripTo(Path / "foo\ud83d\udca9bar")
      "/%C3%89g%20get%20eti%C3%B0%20gler%20%C3%A1n%20%C3%BEess%20a%C3%B0%20mei%C3%B0a%20mig" should
      roundTripTo(Path / "Ég get etið gler án þess að meiða mig")
      "/%00%E4%00%F6%00%FC" should roundTripTo(Path / "äöü", Charset.forName("UTF-16BE"))
    }
    "support the `startsWith` predicate" in {
      Empty.startsWith(Empty) shouldBe true
      Path./.startsWith(Empty) shouldBe true
      Path("abc").startsWith(Empty) shouldBe true
      Empty.startsWith(Path./) shouldBe false
      Empty.startsWith(Path("abc")) shouldBe false
      Path./.startsWith(Path./) shouldBe true
      Path./.startsWith(Path("abc")) shouldBe false
      Path("/abc").startsWith(Path./) shouldBe true
      Path("abc").startsWith(Path./) shouldBe false
      Path("abc").startsWith(Path("ab")) shouldBe true
      Path("abc").startsWith(Path("abc")) shouldBe true
      Path("/abc").startsWith(Path("/a")) shouldBe true
      Path("/abc").startsWith(Path("/abc")) shouldBe true
      Path("/ab").startsWith(Path("/abc")) shouldBe false
      Path("/abc").startsWith(Path("/abd")) shouldBe false
      Path("/abc/def").startsWith(Path("/ab")) shouldBe true
      Path("/abc/def").startsWith(Path("/abc/")) shouldBe true
      Path("/abc/def").startsWith(Path("/abc/d")) shouldBe true
      Path("/abc/def").startsWith(Path("/abc/def")) shouldBe true
      Path("/abc/def").startsWith(Path("/abc/def/")) shouldBe false
    }
    "support the `endsWithSlash` predicate" in {
      Empty.endsWithSlash shouldBe false
      Path./.endsWithSlash shouldBe true
      Path("abc").endsWithSlash shouldBe false
      Path("abc/").endsWithSlash shouldBe true
      Path("/abc").endsWithSlash shouldBe false
      Path("/abc/def").endsWithSlash shouldBe false
      Path("/abc/def/").endsWithSlash shouldBe true
    }
    "support the `endsWith` predicate" in {
      Empty.endsWith("foo") shouldBe false
      Empty.endsWith("foo", ignoreTrailingSlash = true) shouldBe false
      Path./.endsWith("foo") shouldBe false
      Path./.endsWith("foo", ignoreTrailingSlash = true) shouldBe false
      Path("foo").endsWith("foo") shouldBe true
      Path("foo").endsWith("foo", ignoreTrailingSlash = true) shouldBe true
      Path("foo/").endsWith("foo") shouldBe false
      Path("foo/").endsWith("foo", ignoreTrailingSlash = true) shouldBe true
      Path("/foo").endsWith("foo") shouldBe true
      Path("/foo").endsWith("foo", ignoreTrailingSlash = true) shouldBe true
      Path("/foo/").endsWith("foo") shouldBe false
      Path("/foo/").endsWith("foo", ignoreTrailingSlash = true) shouldBe true
      Path("/abc/foo").endsWith("foo") shouldBe true
      Path("/abc/foo").endsWith("foo", ignoreTrailingSlash = true) shouldBe true
      Path("/abc/foo/").endsWith("foo") shouldBe false
      Path("/abc/foo/").endsWith("foo", ignoreTrailingSlash = true) shouldBe true
      Path("/abc").endsWith("foo") shouldBe false
      Path("/abc").endsWith("foo", ignoreTrailingSlash = true) shouldBe false
      Path("/abc/def").endsWith("foo") shouldBe false
      Path("/abc/def").endsWith("foo", ignoreTrailingSlash = true) shouldBe false
      Path("/abc/def/").endsWith("foo") shouldBe false
      Path("/abc/def/").endsWith("foo", ignoreTrailingSlash = true) shouldBe false
    }
    "support the `?/` operator" in {
      Path("abc") ?/ "def" shouldEqual Path("abc/def")
      Path("abc/") ?/ "def" shouldEqual Path("abc/def")
    }
    "append a literal segment with `?/` whether or not the path ends with a slash" in {
      for (segment <- Seq("a/b", "/a", "a/", "100%", "a%2Fb", "a b", "\u00e4"))
        withClue(s"'$segment': ") {
          val expected = "abc" :: Path.Slash(segment :: Empty)
          Path("abc") ?/ segment shouldEqual expected
          Path("abc/") ?/ segment shouldEqual expected
          Path./ ?/ segment shouldEqual Path.Slash(segment :: Empty)
          Empty ?/ segment shouldEqual Path.Slash(segment :: Empty)
        }
      (Path("/abc/") ?/ "a/b").toString shouldEqual "/abc/a%2Fb"
      (Path("/abc/") ?/ "100%").toString shouldEqual "/abc/100%25"
      Path("/abc") ?/ "" shouldEqual Path("/abc/")
      Path("/abc/") ?/ "" shouldEqual Path("/abc/")
    }
    "support the `dropChars` modifier" in {
      Path./.dropChars(0) shouldEqual Path./
      Path./.dropChars(1) shouldEqual Empty
      Path("/abc/def/").dropChars(0) shouldEqual Path("/abc/def/")
      Path("/abc/def/").dropChars(1) shouldEqual Path("abc/def/")
      Path("/abc/def/").dropChars(2) shouldEqual Path("bc/def/")
      Path("/abc/def/").dropChars(3) shouldEqual Path("c/def/")
      Path("/abc/def/").dropChars(4) shouldEqual Path("/def/")
      Path("/abc/def/").dropChars(5) shouldEqual Path("def/")
      Path("/abc/def/").dropChars(6) shouldEqual Path("ef/")
      Path("/abc/def/").dropChars(7) shouldEqual Path("f/")
      Path("/abc/def/").dropChars(8) shouldEqual Path("/")
      Path("/abc/def/").dropChars(9) shouldEqual Empty
    }

    "not accept illegal parcent-encoding" in {
      the[IllegalUriException] thrownBy Path("/example/%12%")
      the[IllegalUriException] thrownBy Path("/example/%12%1")
      the[IllegalUriException] thrownBy Path("/example/%12%1V")
    }
  }

  "Uri.Query instances" should {
    "be parsed correctly in strict mode" in {
      // #query-strict-definition
      def strict(queryString: String): Query = Query(queryString, mode = Uri.ParsingMode.Strict)
      // #query-strict-definition

      // #query-strict-mode
      // query component "a=b" is parsed into parameter name: "a", and value: "b"
      strict("a=b") shouldEqual ("a", "b") +: Query.Empty

      strict("") shouldEqual Query.Empty
      strict("a") shouldEqual ("a", "") +: Query.Empty
      strict("a=") shouldEqual ("a", "") +: Query.Empty
      strict("a=+") shouldEqual ("a", " ") +: Query.Empty // '+' is parsed to ' '
      strict("a=%2B") shouldEqual ("a", "+") +: Query.Empty
      strict("=a") shouldEqual ("", "a") +: Query.Empty
      strict("a&") shouldEqual ("a", "") +: ("", "") +: Query.Empty
      strict("a=%62") shouldEqual ("a", "b") +: Query.Empty

      strict("a%3Db=c") shouldEqual ("a=b", "c") +: Query.Empty
      strict("a%26b=c") shouldEqual ("a&b", "c") +: Query.Empty
      strict("a%2Bb=c") shouldEqual ("a+b", "c") +: Query.Empty
      strict("a%3Bb=c") shouldEqual ("a;b", "c") +: Query.Empty

      strict("a=b%3Dc") shouldEqual ("a", "b=c") +: Query.Empty
      strict("a=b%26c") shouldEqual ("a", "b&c") +: Query.Empty
      strict("a=b%2Bc") shouldEqual ("a", "b+c") +: Query.Empty
      strict("a=b%3Bc") shouldEqual ("a", "b;c") +: Query.Empty

      strict("a+b=c") shouldEqual ("a b", "c") +: Query.Empty // '+' is parsed to ' '
      strict("a=b+c") shouldEqual ("a", "b c") +: Query.Empty // '+' is parsed to ' '
      // #query-strict-mode

      // #query-strict-without-percent-encode
      strict("a?b=c") shouldEqual ("a?b", "c") +: Query.Empty
      strict("a/b=c") shouldEqual ("a/b", "c") +: Query.Empty

      strict("a=b?c") shouldEqual ("a", "b?c") +: Query.Empty
      strict("a=b/c") shouldEqual ("a", "b/c") +: Query.Empty
      // #query-strict-without-percent-encode

      // #query-strict-mode-exception-1
      the[IllegalUriException] thrownBy strict("a^=b") shouldBe {
        IllegalUriException(
          "Illegal query: Invalid input '^', expected '+', query-char, pct-encoded, '=', '&' or 'EOI' (line 1, column 2)",
          "a^=b\n" +
          " ^")
      }
      the[IllegalUriException] thrownBy strict("a;=b") shouldBe {
        IllegalUriException(
          "Illegal query: Invalid input ';', expected '+', query-char, pct-encoded, '=', '&' or 'EOI' (line 1, column 2)",
          "a;=b\n" +
          " ^")
      }
      // #query-strict-mode-exception-1

      // #query-strict-mode-exception-2
      // double '=' in query string is invalid
      the[IllegalUriException] thrownBy strict("a=b=c") shouldBe {
        IllegalUriException(
          "Illegal query: Invalid input '=', expected '+', query-char, pct-encoded, '&' or 'EOI' (line 1, column 4)",
          "a=b=c\n" +
          "   ^")
      }
      // following '%', it should be percent encoding (HEXDIG), but "%b=" is not a valid percent encoding
      the[IllegalUriException] thrownBy strict("a%b=c") shouldBe {
        IllegalUriException(
          "Illegal query: Invalid input '=', expected HEXDIG (line 1, column 4)",
          "a%b=c\n" +
          "   ^")
      }
      // #query-strict-mode-exception-2
    }
    "be parsed correctly in relaxed mode" in {
      // #query-relaxed-mode
      def relaxed(queryString: String): Query = Query(queryString, mode = Uri.ParsingMode.Relaxed)
      // #query-relaxed-mode

      relaxed("") shouldEqual Query.Empty
      relaxed("a") shouldEqual ("a", "") +: Query.Empty
      relaxed("a=") shouldEqual ("a", "") +: Query.Empty
      relaxed("a=+") shouldEqual ("a", " ") +: Query.Empty
      relaxed("a=%2B") shouldEqual ("a", "+") +: Query.Empty
      relaxed("=a") shouldEqual ("", "a") +: Query.Empty
      relaxed("a&") shouldEqual ("a", "") +: ("", "") +: Query.Empty
      relaxed("a=%62") shouldEqual ("a", "b") +: Query.Empty

      relaxed("a%3Db=c") shouldEqual ("a=b", "c") +: Query.Empty
      relaxed("a%26b=c") shouldEqual ("a&b", "c") +: Query.Empty
      relaxed("a%2Bb=c") shouldEqual ("a+b", "c") +: Query.Empty
      relaxed("a%3Bb=c") shouldEqual ("a;b", "c") +: Query.Empty

      relaxed("a=b%3Dc") shouldEqual ("a", "b=c") +: Query.Empty
      relaxed("a=b%26c") shouldEqual ("a", "b&c") +: Query.Empty
      relaxed("a=b%2Bc") shouldEqual ("a", "b+c") +: Query.Empty
      relaxed("a=b%3Bc") shouldEqual ("a", "b;c") +: Query.Empty

      relaxed("a+b=c") shouldEqual ("a b", "c") +: Query.Empty // '+' is parsed to ' '
      relaxed("a=b+c") shouldEqual ("a", "b c") +: Query.Empty // '+' is parsed to ' '

      // without percent encoding
      relaxed("a?b=c") shouldEqual ("a?b", "c") +: Query.Empty
      relaxed("a/b=c") shouldEqual ("a/b", "c") +: Query.Empty

      relaxed("a=b?c") shouldEqual ("a", "b?c") +: Query.Empty
      relaxed("a=b/c") shouldEqual ("a", "b/c") +: Query.Empty
      relaxed("a=b|c") shouldEqual ("a", "b|c") +: Query.Empty

      // #query-relaxed-mode-success
      relaxed("a^=b") shouldEqual ("a^", "b") +: Query.Empty
      relaxed("a;=b") shouldEqual ("a;", "b") +: Query.Empty
      relaxed("a=b=c") shouldEqual ("a", "b=c") +: Query.Empty
      // #query-relaxed-mode-success

      // #query-relaxed-mode-exception
      // following '%', it should be percent encoding (HEXDIG), but "%b=" is not a valid percent encoding
      // still invalid even in relaxed mode
      the[IllegalUriException] thrownBy relaxed("a%b=c") shouldBe {
        IllegalUriException(
          "Illegal query: Invalid input '=', expected HEXDIG (line 1, column 4)",
          "a%b=c\n" +
          "   ^")
      }
      // #query-relaxed-mode-exception
    }
    "properly support the retrieval interface" in {
      val query = Query("a=1&b=2&c=3&b=4&b")
      query.get("a") shouldEqual Some("1")
      query.get("d") shouldEqual None
      query.getOrElse("a", "x") shouldEqual "1"
      query.getOrElse("d", "x") shouldEqual "x"
      query.getAll("b") shouldEqual List("", "4", "2")
      query.getAll("d") shouldEqual Nil
      query.toMap shouldEqual Map("a" -> "1", "b" -> "", "c" -> "3")
      query.toMultiMap shouldEqual Map("a" -> List("1"), "b" -> List("2", "4", ""), "c" -> List("3"))
      query.toList shouldEqual List("a" -> "1", "b" -> "2", "c" -> "3", "b" -> "4", "b" -> "")
      query.toSeq shouldEqual Seq("a" -> "1", "b" -> "2", "c" -> "3", "b" -> "4", "b" -> "")
    }
    "preserve the order of repeated parameters when retrieving as a multimap" in {
      val query = Query("a=1&b=1&b=2&b=3&b=4&c=1")
      query.toMultiMap shouldEqual Map("a" -> List("1"), "b" -> List("1", "2", "3", "4"), "c" -> List("1"))
    }
    "aggregate bounded query parameter groups without changing their values or order" in {
      Query.Empty.toMultiMap shouldEqual Map.empty
      Query("" -> "").toMultiMap shouldEqual Map("" -> List(""))
      val emptyValues = Query("k" -> Query.EmptyValue, "k" -> "").toMultiMap("k")
      (emptyValues.head should be).theSameInstanceAs(Query.EmptyValue)
      Query(emptyValues.map("k" -> _): _*).toString shouldEqual "k&k="
      val cases = Seq(
        Vector("" -> "", "a" -> "", "" -> "second", "a" -> "", "a" -> Query.EmptyValue),
        Vector.tabulate(256)(i => s"key$i" -> s"value$i"),
        Vector.tabulate(256)(i => "key" -> i.toString),
        Vector.tabulate(256)(i => s"key${i % 4}" -> i.toString))
      cases.foreach { pairs =>
        val query = Query(pairs: _*)
        val expected = pairs.groupBy(_._1).map { case (key, values) => key -> values.map(_._2).toList }
        query.toMultiMap shouldEqual expected
        query.toList shouldEqual pairs.toList
      }
    }
    "preserve repeated values among mostly unique query keys" in {
      val pairs = Vector.tabulate(16) { i =>
        (if (i == 0 || i == 8) "repeated" else s"k$i") -> s"v$i"
      }
      val grouped = Query(pairs: _*).toMultiMap
      grouped("repeated") shouldEqual List("v0", "v8")
      pairs.filterNot(_._1 == "repeated").foreach { case (key, value) =>
        grouped(key) shouldEqual List(value)
      }
    }
    "retain first-seen key iteration order for small query multimaps" in {
      (1 to 4).foreach { size =>
        val keys = Vector.tabulate(size)(i => s"k${size - i}")
        val pairs = keys.map(_ -> "first") ++ keys.reverse.map(_ -> "second")
        val grouped = Query(pairs: _*).toMultiMap
        grouped.keysIterator.toList shouldEqual keys.toList
        keys.foreach(key => grouped(key) shouldEqual List("first", "second"))
      }
    }
    "preserve key iteration order across hash collisions and the small-map boundary" in {
      val keys = Vector("BB", "Aa", "AaAa", "BBBB", "AaBB", "BBAa", "other")
      for (size <- 1 to keys.size; hasThirdValue <- Seq(false, true)) {
        val distinct = keys.take(size)
        val firstTwo = distinct.map(_ -> "first") ++ distinct.reverse.map(_ -> Query.EmptyValue)
        val pairs = if (hasThirdValue) firstTwo :+ (distinct.last -> "third") else firstTwo
        val expected = pairs.foldLeft(Map.empty[String, List[String]]) {
          case (map, (key, value)) => map.updated(key, map.getOrElse(key, Nil) :+ value)
        }
        val grouped = Query(pairs: _*).toMultiMap
        grouped.iterator.toList shouldEqual expected.iterator.toList
        distinct.foreach { key =>
          (grouped(key)(1) should be).theSameInstanceAs(Query.EmptyValue)
        }
      }
    }
    "preserve paired values and key order when one group is promoted at the end" in {
      val keys = Vector("BB", "Aa", "AaAa", "BBBB", "AaBB", "BBAa") ++ Vector.tabulate(64)(i => s"key$i")
      val pairs = keys.map(_ -> Query.EmptyValue) ++ keys.reverse.map(_ -> "") :+ (keys.head -> "third")
      val expected = pairs.foldLeft(Map.empty[String, List[String]]) {
        case (map, (key, value)) => map.updated(key, map.getOrElse(key, Nil) :+ value)
      }
      val grouped = Query(pairs: _*).toMultiMap
      grouped.iterator.toList shouldEqual expected.iterator.toList
      keys.foreach { key =>
        (grouped(key).head should be).theSameInstanceAs(Query.EmptyValue)
      }
    }
    "support conversion from list of name/value pairs" in {
      import Query._
      val pairs = List("key1" -> "value1", "key2" -> "value2", "key3" -> "value3")
      Query(pairs: _*).toList.diff(pairs) shouldEqual Nil
      Query() shouldEqual Empty
      Query("k" -> "v") shouldEqual ("k" -> "v") +: Empty
    }
    "preserve characters following unpaired surrogates when rendering query parameters" in {
      val inputs = Seq("plain", "é中", "\uD83D\uDE00", "\uD800", "\uDC00", "\uD800A", "\uD800é",
        "\uD800中", "\uD800\uD83D\uDE00", "\uD800\uD800A", "\uDC00A")
      for (charset <- Seq(UTF8, Charset.forName("US-ASCII"), Charset.forName("ISO-8859-1")); input <- inputs) {
        val encoded = java.net.URLEncoder.encode(input, charset.name())
        val rendered = UriRendering.renderQuery(new StringRendering, Query(input -> input), charset).get
        withClue(s"charset=$charset, code units=${input.toList.map(_.toInt)}: ") {
          rendered shouldEqual s"$encoded=$encoded"
        }
      }
      Query("value" -> "\uD800A").toString() shouldEqual "value=%3FA"
    }
    "preserve characters following unpaired surrogates in paths and fragments" in {
      val input = "\uD800A\uD83D\uDE00"
      val encoded = "%3FA%F0%9F%98%80"
      UriRendering.renderPath(new StringRendering, Path.Segment(input, Path.Empty), UTF8).get shouldEqual encoded
      Uri(fragment = Some(input)).toString shouldEqual s"#$encoded"
    }
    "encode special separators in query parameter names" in {
      Query("a=b" -> "c").toString() shouldEqual "a%3Db=c"
      Query("a&b" -> "c").toString() shouldEqual "a%26b=c"
      Query("a+b" -> "c").toString() shouldEqual "a%2Bb=c"
      Query("a;b" -> "c").toString() shouldEqual "a%3Bb=c"
      Query("a|b" -> "c").toString() shouldEqual "a%7Cb=c"
    }
    "encode special separators in query parameter values" in {
      Query("a" -> "b=c").toString() shouldEqual "a=b%3Dc"
      Query("a" -> "b&c").toString() shouldEqual "a=b%26c"
      Query("a" -> "b+c").toString() shouldEqual "a=b%2Bc"
      Query("a" -> "b;c").toString() shouldEqual "a=b%3Bc"
      Query("a" -> "b|c").toString() shouldEqual "a=b%7Cc"
    }
  }

  "URIs" should {

    // https://www.rfc-editor.org/rfc/rfc3986.html#section-1.1.2
    "be correctly parsed from and rendered to simple test examples" in {

      // #valid-uri-examples
      Uri("ftp://ftp.is.co.za/rfc/rfc1808.txt") shouldEqual
      Uri.from(scheme = "ftp", host = "ftp.is.co.za", path = "/rfc/rfc1808.txt")

      Uri("http://www.ietf.org/rfc/rfc2396.txt") shouldEqual
      Uri.from(scheme = "http", host = "www.ietf.org", path = "/rfc/rfc2396.txt")

      Uri("ldap://[2001:db8::7]/c=GB?objectClass?one") shouldEqual
      Uri.from(scheme = "ldap", host = "[2001:db8::7]", path = "/c=GB", queryString = Some("objectClass?one"))

      Uri("mailto:John.Doe@example.com") shouldEqual
      Uri.from(scheme = "mailto", path = "John.Doe@example.com")

      Uri("news:comp.infosystems.www.servers.unix") shouldEqual
      Uri.from(scheme = "news", path = "comp.infosystems.www.servers.unix")

      Uri("tel:+1-816-555-1212") shouldEqual
      Uri.from(scheme = "tel", path = "+1-816-555-1212")

      Uri("s3:image.png") shouldEqual
      Uri.from(scheme = "s3", path = "image.png")

      Uri("telnet://192.0.2.16:80/") shouldEqual
      Uri.from(scheme = "telnet", host = "192.0.2.16", port = 80, path = "/")

      Uri("urn:oasis:names:specification:docbook:dtd:xml:4.1.2") shouldEqual
      Uri.from(scheme = "urn", path = "oasis:names:specification:docbook:dtd:xml:4.1.2")
      // #valid-uri-examples

      // more examples
      Uri("http://") shouldEqual Uri(scheme = "http", authority = Authority(Host.Empty))
      Uri("http:?") shouldEqual Uri.from(scheme = "http", queryString = Some(""))
      Uri("http:") shouldEqual Uri.from(scheme = "http", queryString = None)
      Uri("?a+b=c%2Bd").query() shouldEqual ("a b", "c+d") +: Query.Empty

      // illegal paths
      Uri("foo/another@url/[]and{}") shouldEqual Uri.from(path = "foo/another@url/%5B%5Dand%7B%7D")
      a[IllegalUriException] should be thrownBy Uri("foo/another@url/[]and{}", mode = Uri.ParsingMode.Strict)

      // handle query parameters with more than percent-encoded character
      Uri("?%7Ba%7D=$%7B%7D", UTF8, Uri.ParsingMode.Strict).query() shouldEqual Query.Cons("{a}", s"$${}", Query.Empty)

      // #dont-double-decode
      // don't double decode
      Uri("%2520").path.head shouldEqual "%20"
      Uri("/%2F%5C").path shouldEqual Path / """/\"""
      // #dont-double-decode

      // render
      Uri("https://server.com/path/to/here?st=12345").toString shouldEqual "https://server.com/path/to/here?st=12345"
      Uri("/foo/?a#b").toString shouldEqual "/foo/?a#b"

      // empty host
      Uri("http://:8000/foo") shouldEqual Uri("http", Authority(Host.Empty, 8000), Path / "foo")
      Uri("http://:80/foo") shouldEqual Uri("http", Authority(Host.Empty, 0), Path / "foo")

      Uri("").query() shouldBe empty
      Uri("").query().toMap shouldBe empty

      Uri("?").query() shouldBe empty
      Uri("?").query().toMap shouldBe empty
    }

    "keep literal plus signs in the path and raw query, decoding them only in parsed form query parameters" in {
      val uri = Uri("/a+b?q=c+d%2Be")
      uri.path shouldEqual Path / "a+b"
      uri.rawQueryString shouldEqual Some("q=c+d%2Be")
      // queryString() percent-decodes, so the encoded plus becomes indistinguishable
      // from a literal one; its result is not safe to re-parse as a query
      uri.queryString() shouldEqual Some("q=c+d+e")
      uri.query() shouldEqual ("q", "c d+e") +: Query.Empty
      uri.toString shouldEqual "/a+b?q=c+d%2Be"
    }

    "remove an empty path segment for a double-dot segment" in {
      // https://www.rfc-editor.org/rfc/rfc3986.html#section-5.2.4
      normalize("http://host/a//../b") shouldEqual "http://host/a/b"
      normalize("http://host/a//..") shouldEqual "http://host/a/"
      normalize("http://host/a//../") shouldEqual "http://host/a/"
      normalize("http://host/a//../../b") shouldEqual "http://host/b"
      normalize("http://host/a///../b") shouldEqual "http://host/a//b"
      normalize("http://host/a///../../b") shouldEqual "http://host/a/b"
      normalize("http://host/a//b/../c") shouldEqual "http://host/a//c"
      normalize("http://host/a//b/../../c") shouldEqual "http://host/a/c"
      normalize("http://host/a//./../b") shouldEqual "http://host/a/b"
      normalize("http://host//../b") shouldEqual "http://host/b"
      normalize("http://host//../../b") shouldEqual "http://host/b"

      Uri("..//../x").resolvedAgainst("http://host/a/b/c") shouldEqual Uri("http://host/a/x")
      Uri("/a//../b").toEffectiveRequestUri(Host("host"), 0, "http") shouldEqual Uri("http://host/a/b")
    }

    "properly complete a normalization cycle" in {

      // https://www.rfc-editor.org/rfc/rfc3986.html#section-6.2.2
      normalize("eXAMPLE://a/./b/../b/%63/%7bfoo%7d") shouldEqual "example://a/b/c/%7Bfoo%7D"

      // more examples
      normalize("") shouldEqual ""
      normalize("/") shouldEqual "/"
      normalize("../../") shouldEqual "../../"
      normalize("aBc") shouldEqual "aBc"

      normalize("Http://Localhost") shouldEqual "http://localhost"
      normalize("hTtP://localHost") shouldEqual "http://localhost"
      normalize("https://:443") shouldEqual "https://"
      normalize("https://:444") shouldEqual "https://:444"
      normalize("http://:80/foo") shouldEqual "http:///foo"
      normalize("http://:8080/foo") shouldEqual "http://:8080/foo"
      normalize("ftp://example.com:21") shouldEqual "ftp://example.com"
      normalize("example.com:21") shouldEqual "example.com:21" // example.com is parsed as the SCHEME (which is correct)
      normalize("//example.com:21") shouldEqual "//example.com:21"
      normalize("ftp://example.com:22") shouldEqual "ftp://example.com:22"

      normalize(
        "//user:pass@[::1]:80/segment/index.html?query#frag") shouldEqual "//user:pass@[::1]:80/segment/index.html?query#frag"
      normalize(
        "http://[::1]:80/segment/index.html?query#frag") shouldEqual "http://[::1]/segment/index.html?query#frag"
      normalize(
        "http://user:pass@[::1]/segment/index.html?query#frag") shouldEqual "http://user:pass@[::1]/segment/index.html?query#frag"
      normalize("http://user:pass@[::1]:80?query#frag") shouldEqual "http://user:pass@[::1]?query#frag"
      normalize(
        "http://user:pass@[::1]/segment/index.html#frag") shouldEqual "http://user:pass@[::1]/segment/index.html#frag"
      normalize(
        "http://user:pass@[::1]:81/segment/index.html?query") shouldEqual "http://user:pass@[::1]:81/segment/index.html?query"
      normalize("ftp://host:21/gnu/") shouldEqual "ftp://host/gnu/"
      normalize("one/two/three") shouldEqual "one/two/three"
      normalize("/one/two/three") shouldEqual "/one/two/three"
      normalize("//user:pass@localhost/one/two/three") shouldEqual "//user:pass@localhost/one/two/three"
      normalize("http://www.example.com/") shouldEqual "http://www.example.com/"
      normalize("http://sourceforge.net/projects/uriparser/") shouldEqual "http://sourceforge.net/projects/uriparser/"
      normalize(
        "http://sourceforge.net/project/platformdownload.php?group_id=182840") shouldEqual "http://sourceforge.net/project/platformdownload.php?group_id=182840"
      normalize("mailto:test@example.com") shouldEqual "mailto:test@example.com"
      normalize("file:/bin/bash") shouldEqual "file:///bin/bash"
      normalize(
        "http://www.example.com/name%20with%20spaces/") shouldEqual "http://www.example.com/name%20with%20spaces/"
      normalize("http://examp%4Ce.com/") shouldEqual "http://example.com/"
      normalize("http://example.com/a/b/%2E%2E/") shouldEqual "http://example.com/a/"
      normalize("http://user:pass@SOMEHOST.COM:123") shouldEqual "http://user:pass@somehost.com:123"
      normalize("HTTP://a:b@HOST:123/./1/2/../%41?abc#def") shouldEqual "http://a:b@host:123/1/A?abc#def"

      // acceptance and normalization of unescaped ascii characters such as {} and []:
      normalize("eXAMPLE://a/./b/../b/%63/{foo}/[bar]") shouldEqual "example://a/b/c/%7Bfoo%7D/%5Bbar%5D"
      a[IllegalUriException] should be thrownBy normalize("eXAMPLE://a/./b/../b/%63/{foo}/[bar]",
        mode = Uri.ParsingMode.Strict)

      // queries and fragments
      normalize("?") shouldEqual "?"
      normalize("?key") shouldEqual "?key"
      normalize("?key=") shouldEqual "?key="
      normalize("?key=&a=b") shouldEqual "?key=&a=b"
      normalize("?key={}&a=[]") shouldEqual "?key=%7B%7D&a=%5B%5D"
      normalize("?key=%7B%7D&a=%5B%5D") shouldEqual "?key=%7B%7D&a=%5B%5D"
      normalize("?=value") shouldEqual "?=value"
      normalize("?key=value") shouldEqual "?key=value"
      normalize("?a+b") shouldEqual "?a+b"
      normalize("?=a+b") shouldEqual "?=a+b"
      normalize("?a+b=c+d") shouldEqual "?a+b=c+d"
      normalize("??") shouldEqual "??"
      normalize("?a=1&b=2") shouldEqual "?a=1&b=2"
      normalize("?a+b=c%2Bd") shouldEqual "?a+b=c%2Bd"
      normalize("?a&a") shouldEqual "?a&a"
      normalize("?foo\"bar") shouldEqual "?foo%22bar"
      a[IllegalUriException] should be thrownBy normalize("?foo\"bar", mode = Uri.ParsingMode.Strict)
      normalize("?foo|bar") shouldEqual "?foo%7Cbar"
      a[IllegalUriException] should be thrownBy normalize("?foo|bar", mode = Uri.ParsingMode.Strict)
      normalize("?&#") shouldEqual "?&#"
      normalize("?#") shouldEqual "?#"
      normalize("#") shouldEqual "#"
      normalize("#{}[]") shouldEqual "#%7B%7D%5B%5D"
      a[IllegalUriException] should be thrownBy normalize("#{}[]", mode = Uri.ParsingMode.Strict)
    }

    "support tunneling a URI through a query param" in {
      val uri = Uri("http://aHost/aPath?aParam=aValue#aFragment")
      val q = Query("uri" -> uri.toString)
      val uri2 = Uri(path = Path./, fragment = Some("aFragment")).withQuery(q).toString
      uri2 shouldEqual "/?uri=http://ahost/aPath?aParam%3DaValue%23aFragment#aFragment"
      Uri(uri2).query() shouldEqual q
      Uri(q.getOrElse("uri", "<nope>")) shouldEqual uri
    }

    "produce proper error messages for illegal URIs" in {
      // #illegal-cases-immediate-exception
      // illegal scheme
      the[IllegalUriException] thrownBy Uri("foö:/a") shouldBe {
        IllegalUriException(
          "Illegal URI reference: Invalid input 'ö', expected scheme-char, ':', pchar, slashSegments, '?', '#' or 'EOI' (line 1, column 3)",
          "foö:/a\n" +
          "  ^")
      }

      // illegal userinfo
      the[IllegalUriException] thrownBy Uri("http://user:ö@host") shouldBe {
        IllegalUriException(
          "Illegal URI reference: Invalid input 'ö', expected userinfo-char, pct-encoded, '@', port, path-abempty, '?', '#' or 'EOI' (line 1, column 13)",
          "http://user:ö@host\n" +
          "            ^")
      }

      // illegal percent-encoding
      the[IllegalUriException] thrownBy Uri("http://use%2G@host") shouldBe {
        IllegalUriException(
          "Illegal URI reference: Invalid input 'G', expected HEXDIG (line 1, column 13)",
          "http://use%2G@host\n" +
          "            ^")
      }

      // illegal percent-encoding ends with %
      the[IllegalUriException] thrownBy Uri("http://www.example.com/%CE%B8%") shouldBe {
        IllegalUriException(
          "Illegal URI reference: Unexpected end of input, expected HEXDIG (line 1, column 31)",
          "http://www.example.com/%CE%B8%\n" +
          "                              ^")
      }

      // illegal percent-encoding in a query string
      the[IllegalUriException] thrownBy Uri("http://host?use%2G") shouldBe {
        IllegalUriException(
          "Illegal URI reference: Invalid input 'G', expected HEXDIG (line 1, column 18)",
          "http://host?use%2G\n" +
          "                 ^")
      }
      // illegal percent-encoding in a fragment
      the[IllegalUriException] thrownBy Uri("http://host#use%2G") shouldBe {
        IllegalUriException(
          "Illegal URI reference: Invalid input 'G', expected HEXDIG (line 1, column 18)",
          "http://host#use%2G\n" +
          "                 ^")
      }

      // illegal path
      the[IllegalUriException] thrownBy Uri("http://www.example.com/name with spaces/") shouldBe {
        IllegalUriException(
          "Illegal URI reference: Invalid input ' ', expected pchar, '/', '?', '#' or 'EOI' (line 1, column 28)",
          "http://www.example.com/name with spaces/\n" +
          "                           ^")
      }

      // illegal path with control character
      the[IllegalUriException] thrownBy Uri("http:///with\newline") shouldBe {
        IllegalUriException(
          "Illegal URI reference: Invalid input '\\n', expected pchar, '/', '?', '#' or 'EOI' (line 1, column 13)",
          "http:///with\n" +
          "            ^")
      }
      // #illegal-cases-immediate-exception
    }

    // https://www.rfc-editor.org/rfc/rfc3986.html#section-5.4
    "pass the RFC 3986 reference resolution examples" when {
      val base = parseAbsolute("http://a/b/c/d;p?q")
      def resolve(uri: String) = parseAndResolve(uri, base).toString

      "normal examples" in {
        resolve("g:h") shouldEqual "g:h"
        resolve("g") shouldEqual "http://a/b/c/g"
        resolve("./g") shouldEqual "http://a/b/c/g"
        resolve("g/") shouldEqual "http://a/b/c/g/"
        resolve("/g") shouldEqual "http://a/g"
        resolve("//g") shouldEqual "http://g"
        resolve("?y") shouldEqual "http://a/b/c/d;p?y"
        resolve("g?y") shouldEqual "http://a/b/c/g?y"
        resolve("#s") shouldEqual "http://a/b/c/d;p?q#s"
        resolve("g#s") shouldEqual "http://a/b/c/g#s"
        resolve("g?y#s") shouldEqual "http://a/b/c/g?y#s"
        resolve(";x") shouldEqual "http://a/b/c/;x"
        resolve("g;x") shouldEqual "http://a/b/c/g;x"
        resolve("g;x?y#s") shouldEqual "http://a/b/c/g;x?y#s"
        resolve("") shouldEqual "http://a/b/c/d;p?q"
        resolve(".") shouldEqual "http://a/b/c/"
        resolve("./") shouldEqual "http://a/b/c/"
        resolve("..") shouldEqual "http://a/b/"
        resolve("../") shouldEqual "http://a/b/"
        resolve("../g") shouldEqual "http://a/b/g"
        resolve("../..") shouldEqual "http://a/"
        resolve("../../") shouldEqual "http://a/"
        resolve("../../g") shouldEqual "http://a/g"
      }

      "abnormal examples" in {
        resolve("../../../g") shouldEqual "http://a/g"
        resolve("../../../../g") shouldEqual "http://a/g"

        resolve("/./g") shouldEqual "http://a/g"
        resolve("/../g") shouldEqual "http://a/g"
        resolve("g.") shouldEqual "http://a/b/c/g."
        resolve(".g") shouldEqual "http://a/b/c/.g"
        resolve("g..") shouldEqual "http://a/b/c/g.."
        resolve("..g") shouldEqual "http://a/b/c/..g"

        resolve("./../g") shouldEqual "http://a/b/g"
        resolve("./g/.") shouldEqual "http://a/b/c/g/"
        resolve("g/./h") shouldEqual "http://a/b/c/g/h"
        resolve("g/../h") shouldEqual "http://a/b/c/h"
        resolve("g;x=1/./y") shouldEqual "http://a/b/c/g;x=1/y"
        resolve("g;x=1/../y") shouldEqual "http://a/b/c/y"

        resolve("g?y/./x") shouldEqual "http://a/b/c/g?y/./x"
        resolve("g?y/../x") shouldEqual "http://a/b/c/g?y/../x"
        resolve("g#s/./x") shouldEqual "http://a/b/c/g#s/./x"
        resolve("g#s/../x") shouldEqual "http://a/b/c/g#s/../x"

        resolve("http:g") shouldEqual "http:g"
      }
    }

    "distinguish absent and explicitly empty queries when resolving a URI reference" in {
      val prefix = "https://example.com/catalog"
      val base = Uri(s"$prefix?page=2")
      val cases = Seq(
        ("", "page=2", "?page=2"),
        ("#details", "page=2", "?page=2#details"),
        ("?", "", "?"),
        ("?#details", "", "?#details"))

      for ((reference, expectedQuery, expectedSuffix) <- cases) {
        withClue(s"resolving '$reference': ") {
          val parsedAndResolved = Uri.parseAndResolve(reference, base)
          val resolvedModel = Uri(reference).resolvedAgainst(base)
          parsedAndResolved shouldEqual resolvedModel
          parsedAndResolved.path shouldEqual base.path
          parsedAndResolved.rawQueryString shouldBe Some(expectedQuery)
          parsedAndResolved.toString shouldEqual s"$prefix$expectedSuffix"
        }
      }
    }

    "be properly copyable" in {
      val uri = Uri("http://host:80/path?query#fragment")
      uri.copy() shouldEqual uri
    }

    "provide sugar for fluent transformations" in {
      val uri = Uri("http://host/path?query#fragment")
      val explicitDefault = Uri("http://host:80/path?query#fragment")
      val nonDefaultUri = Uri("http://host:6060/path?query#fragment")

      uri.withScheme("https") shouldEqual Uri("https://host/path?query#fragment")
      explicitDefault.withScheme("https") shouldEqual Uri("https://host/path?query#fragment")
      nonDefaultUri.withScheme("https") shouldEqual Uri("https://host:6060/path?query#fragment")

      uri.withAuthority(Authority(Host("other"), 3030)) shouldEqual Uri("http://other:3030/path?query#fragment")
      uri.withAuthority(Host("other"), 3030) shouldEqual Uri("http://other:3030/path?query#fragment")
      uri.withAuthority("other", 3030) shouldEqual Uri("http://other:3030/path?query#fragment")

      uri.withHost(Host("other")) shouldEqual Uri("http://other/path?query#fragment")
      explicitDefault.withHost(Host("other")) shouldEqual Uri("http://other:80/path?query#fragment")
      uri.withHost("other") shouldEqual Uri("http://other/path?query#fragment")
      explicitDefault.withHost("other") shouldEqual Uri("http://other:80/path?query#fragment")
      uri.withPort(90) shouldEqual Uri("http://host:90/path?query#fragment")
      explicitDefault.withPort(90) shouldEqual Uri("http://host:90/path?query#fragment")

      uri.withPath(Path("/newpath")) shouldEqual Uri("http://host/newpath?query#fragment")
      explicitDefault.withPath(Path("/newpath")) shouldEqual Uri("http://host:80/newpath?query#fragment")

      uri.withUserInfo("someInfo") shouldEqual Uri("http://someInfo@host/path?query#fragment")
      explicitDefault.withUserInfo("someInfo") shouldEqual Uri("http://someInfo@host:80/path?query#fragment")

      // #create-uri-with-query
      val uriWithQuery = uri.withQuery(Query("param1" -> "value1"))
      // #create-uri-with-query

      uriWithQuery shouldEqual Uri("http://host/path?param1=value1#fragment")
      uri.withQuery(Query(Map("param1" -> "value1"))) shouldEqual Uri("http://host/path?param1=value1#fragment")
      uri.withRawQueryString("param1=value1") shouldEqual Uri("http://host/path?param1=value1#fragment")

      uri.withQuery(Query("param1" -> "val\"ue1")) shouldEqual Uri("http://host/path?param1=val%22ue1#fragment")
      uri.withRawQueryString("param1=val%22ue1") shouldEqual Uri("http://host/path?param1=val%22ue1#fragment")
      uri.withRawQueryString("param1=val\"ue1") shouldEqual Uri("http://host/path?param1=val%22ue1#fragment")

      uri.withQuery(Query("param1=val\"ue1")) shouldEqual Uri("http://host/path?param1=val%22ue1#fragment")
      uri.withQuery(Query(("param1", "val\"ue1"))) shouldEqual Uri("http://host/path?param1=val%22ue1#fragment")
      uri.withQuery(Query(Some("param1=val\"ue1"))) shouldEqual Uri("http://host/path?param1=val%22ue1#fragment")
      val query = Query.newBuilder.+=("param1" -> "val\"ue1").result()
      uri.withQuery(query) shouldEqual Uri("http://host/path?param1=val%22ue1#fragment")

      uri.withFragment("otherFragment") shouldEqual Uri("http://host/path?query#otherFragment")
    }

    "replace a raw query without changing its spelling or the other components" in {
      val uri = Uri("https://example.org:8443/a%20b?previous=1#fragment")
      val raw = "flag&empty=&path=%2f%2F&name=caf%C3%A9&text=one+two&text=one%2Btwo"

      for (mode <- Seq(Uri.ParsingMode.Strict, Uri.ParsingMode.Relaxed)) {
        val updated = uri.withRawQueryString(raw, mode)
        updated.toString shouldBe
        "https://example.org:8443/a%20b?flag&empty=&path=%2f%2F&name=caf%C3%A9&text=one+two&text=one%2Btwo#fragment"
        updated.rawQueryString shouldBe Some(raw)
        updated.query().getAll("text").reverse shouldBe List("one two", "one+two")
        uri.withRawQueryString("", mode).toString shouldBe "https://example.org:8443/a%20b?#fragment"
      }

      val relaxedOnly = "name=" + '"' + "tea" + '"'
      uri.withRawQueryString(relaxedOnly, Uri.ParsingMode.Relaxed).rawQueryString shouldBe Some("name=%22tea%22")
      intercept[IllegalUriException] {
        uri.withRawQueryString(relaxedOnly, Uri.ParsingMode.Strict)
      }
    }

    "keep URI component verification when replacing a raw query" in {
      val originForm = Uri("https://example.org//catalog?old=1").toHttpRequestTargetOriginForm
      originForm.toString shouldBe "//catalog?old=1"
      intercept[IllegalUriException] {
        originForm.withRawQueryString("new=2")
      }
    }

    "return the correct effective port" in {
      Uri("http://host/").effectivePort shouldEqual 80
      Uri("ftp://host/").effectivePort shouldEqual 21
      Uri("http://host:9090/").effectivePort shouldEqual 9090
      Uri("https://host/").effectivePort shouldEqual 443
      Uri("ws://host/").effectivePort shouldEqual 80
      Uri("wss://host/").effectivePort shouldEqual 443

      Uri("https://host/").withPort(4450).effectivePort shouldEqual 4450
      Uri("https://host:3030/").withPort(4450).effectivePort shouldEqual 4450
    }

    "normalize default ports in component-built URIs with mixed-case schemes" in {
      for ((scheme, lowerScheme, port) <- Seq(("HtTp", "http", 80), ("hTtPs", "https", 443))) {
        val parsed = Uri(s"$scheme://EXAMPLE.com:$port/catalog")
        val fromComponents = Uri.from(scheme = scheme, host = "EXAMPLE.com", port = port, path = "/catalog")
        fromComponents shouldEqual parsed
        fromComponents.authority.port shouldEqual 0
        fromComponents.effectivePort shouldEqual port
        fromComponents.toString shouldEqual s"$lowerScheme://example.com/catalog"
        Uri.from(scheme = lowerScheme, host = "EXAMPLE.com", port = port, path = "/catalog") shouldEqual parsed
        fromComponents.withPort(port).authority.port shouldEqual port
      }
    }

    "normalize explicit authorities for mixed-case schemes without dropping non-default ports" in {
      val authority = Uri.Authority(Host("example.com"), 443)
      authority.normalizedFor("hTtPs") shouldEqual authority.copy(port = 0)
      authority.normalizedFor("https") shouldEqual authority.copy(port = 0)
      authority.normalizedFor("HtTp") shouldEqual authority
      authority.normalizedFor("custom") shouldEqual authority
      val nonDefault = authority.copy(port = 8443)
      nonDefault.normalizedFor("hTtPs") shouldEqual nonDefault
      Uri.from(scheme = "hTtPs", host = "example.com", port = 8443, path = "/catalog") shouldEqual
      Uri("https://example.com:8443/catalog")
    }

    "parse authority" in {
      Uri.Authority.parse("localhost").toString shouldEqual "localhost"
      Uri.Authority.parse("example.com:80").toString shouldEqual "example.com:80"
      Uri.Authority.parse("user@host").toString shouldEqual "user@host"

      Uri.Authority.parse("user:p%40ssword@host").userinfo shouldEqual "user:p@ssword"
    }

    "accept an empty port and leading zeros in a port" in {
      // RFC 3986 section 3.2.3: port = *DIGIT, and an empty port is the same as no port
      Uri("http://example.com:/foo") shouldEqual Uri("http://example.com/foo")
      Uri("http://example.com:/foo").authority.port shouldEqual 0
      Uri("http://example.com:/foo").toString shouldEqual "http://example.com/foo"
      Uri("http://example.com:") shouldEqual Uri("http://example.com")
      Uri("http://example.com:?q#f") shouldEqual Uri("http://example.com?q#f")
      Uri("http://user@[::1]:/") shouldEqual Uri("http://user@[::1]/")
      Uri("//example.com:/foo") shouldEqual Uri("//example.com/foo")

      Uri("http://example.com:0008080/foo") shouldEqual Uri("http://example.com:8080/foo")
      Uri("http://example.com:000080/foo") shouldEqual Uri("http://example.com/foo")
      Uri("http://example.com:000000/foo").authority.port shouldEqual 0
      Uri("http://example.com:" + "0" * 100 + "65535/").authority.port shouldEqual 65535

      Uri.Authority.parse("example.com:") shouldEqual Uri.Authority(Uri.Host("example.com"))
      Uri.Authority.parse("example.com:0008080") shouldEqual Uri.Authority(Uri.Host("example.com"), 8080)
      Uri.parseAbsolute("http://example.com:/foo") shouldEqual Uri("http://example.com/foo")
      Uri.parseHttpRequestTarget("http://example.com:0008080/foo") shouldEqual Uri("http://example.com:8080/foo")
      Uri.parseHttp2AuthorityPseudoHeader("example.com:") shouldEqual Uri.Authority(Uri.Host("example.com"))
      Uri.parseHttp2AuthorityPseudoHeader("example.com:0008080") shouldEqual
      Uri.Authority(Uri.Host("example.com"), 8080)

      // the value is still limited, with or without padding
      for (illegal <- Seq("http://example.com:65536/", "http://example.com:00065536/", "http://example.com:100000/",
          "http://example.com:0100000/", "http://example.com:80a/", "http://example.com:-1/",
          "http://example.com:80:80/"))
        withClue(illegal) { an[IllegalUriException] should be thrownBy Uri(illegal) }
      an[IllegalUriException] should be thrownBy Uri.Authority.parse("example.com:0100000")
      // the error points to the sixth digit after the leading zeros
      (the[IllegalUriException] thrownBy Uri.parseHttp2AuthorityPseudoHeader(
        "example.com:0100000")).info.summary shouldEqual
      "Illegal http2-authority-pseudo-header: Invalid input '0', expected 'EOI' (line 1, column 19)"
    }

    "properly render authority" in {
      Uri("http://localhost/test").authority.toString shouldEqual "localhost"
      Uri("http://example.com:80/test").authority.toString shouldEqual "example.com"
      Uri("ftp://host/").authority.toString shouldEqual "host"
      Uri("http://user@host").authority.toString shouldEqual "user@host"
      Uri("http://user:p%40ssword@host").authority.toString shouldEqual "user:p%40ssword@host"
      Uri("http://user:p%40ssword@host/test").toString shouldEqual "http://user:p%40ssword@host/test"
    }

    "reject a port above 65535 at every parser entry point" in {
      val base = Uri("http://base/")
      for (port <- Seq("65536", "99999")) {
        def rejected(parse: => Any): Unit =
          (the[IllegalUriException] thrownBy parse).getMessage shouldEqual s"Invalid port $port"

        val absolute = s"http://example.com:$port/"
        rejected(Uri(absolute))
        rejected(Uri.parseAbsolute(absolute))
        rejected(Uri.parseAndResolve(absolute, base))
        rejected(Uri.parseAndResolve(s"//example.com:$port/", base))
        rejected(Uri.Authority.parse(s"example.com:$port"))
        rejected(Uri.parseHttpRequestTarget(absolute))
        rejected(Uri.parseHttpRequestTarget(s"[::1]:$port"))
        rejected(Uri.parseHttp2AuthorityPseudoHeader(s"example.com:$port"))
      }

      Uri.parseAbsolute("http://example.com:65535/").authority.port shouldEqual 65535
      Uri.Authority.parse("example.com:65535").port shouldEqual 65535
      Uri.parseHttpRequestTarget("http://example.com:65535/").authority.port shouldEqual 65535
      Uri.parseHttp2AuthorityPseudoHeader("example.com:65535").port shouldEqual 65535
    }

    "reject a port that is not between 0 and 65535 when it is set" in {
      val uri = Uri("http://example.com/path")
      val host = Uri.Host("example.com")
      for (port <- Seq(-1, 65536, 99999, Int.MinValue, Int.MaxValue)) {
        def rejected(create: => Any): Unit =
          (the[IllegalUriException] thrownBy create).getMessage shouldEqual s"Invalid port $port"

        rejected(uri.withPort(port))
        rejected(uri.withAuthority(host, port))
        rejected(uri.withAuthority("example.com", port))
        rejected(Uri.Authority(host, port))
        rejected(Uri.Authority(host).copy(port = port))
        rejected(Uri.from(scheme = "http", host = "example.com", port = port))
        rejected(pekko.http.javadsl.model.Uri.create("http://example.com/path").port(port))
      }

      uri.withPort(65535).toString shouldEqual "http://example.com:65535/path"
      uri.withPort(0) shouldEqual uri
    }

    "remove the default port of the scheme in parseAbsolute, parseAndResolve and resolvedAgainst as in Uri.apply" in {
      val base = Uri("http://base/a/b")
      for (uri <- Seq("http://example.com:80/x", "https://example.com:443/x", "ws://example.com:80/x",
          "http://example.com:443/x", "https://example.com:80/x", "http://example.com:8080/x",
          "http://example.com/x")) {
        withClue(s"'$uri': ") {
          Uri.parseAbsolute(uri) shouldEqual Uri(uri)
          Uri.parseAndResolve(uri, base) shouldEqual Uri(uri).resolvedAgainst(base)
        }
      }
      Uri.parseAbsolute("http://example.com:80/x").authority.port shouldEqual 0
      Uri.parseAbsolute("http://example.com:80/x").toString shouldEqual "http://example.com/x"
      Uri.parseAndResolve("https://example.com:443/x", base).toString shouldEqual "https://example.com/x"

      // a network-path reference takes the scheme of the base, and the default port of that scheme is removed
      for ((reference, baseUri, expected) <- Seq(
          ("//example.com:80/x", "http://base/a/b", "http://example.com/x"),
          ("//example.com:443/x", "https://base/a/b", "https://example.com/x"),
          ("//example.com:80/x", "https://base/a/b", "https://example.com:80/x"),
          ("//example.com:8080/x", "http://base/a/b", "http://example.com:8080/x"),
          ("//example.com/x", "http://base:8080/a/b", "http://example.com/x"))) {
        withClue(s"'$reference' against '$baseUri': ") {
          Uri.parseAndResolve(reference, Uri(baseUri)) shouldEqual Uri(expected)
          Uri(reference).resolvedAgainst(Uri(baseUri)) shouldEqual Uri(expected)
          Uri.parseAndResolve(reference, Uri(baseUri)).toString shouldEqual expected
        }
      }
      // without a scheme there is no default port to remove before the reference is resolved
      Uri("//example.com:80/x").authority.port shouldEqual 80

      // an authority on its own has no scheme, and a request target is kept as it was received
      Uri.Authority.parse("example.com:80").port shouldEqual 80
      Uri.parseHttpRequestTarget("http://example.com:80/x").authority.port shouldEqual 80
      Uri.parseHttp2AuthorityPseudoHeader("example.com:80").port shouldEqual 80
    }

    "keep the specified authority port" in {
      Uri("example.com").withPort(0).authority.port shouldEqual 0
      Uri("example.com").withPort(80).authority.port shouldEqual 80
      Uri("http://example.com").withPort(80).authority.port shouldEqual 80
      Uri("http://example.com").withPort(0).authority.port shouldEqual 0
      Uri("https://example.com").withPort(0).authority.port shouldEqual 0
      Uri("https://example.com").withPort(443).authority.port shouldEqual 443
    }

    "properly render as HTTP request target origin forms" in {
      Uri(
        "http://example.com/foo/bar?query=1#frag").toHttpRequestTargetOriginForm.toString shouldEqual "/foo/bar?query=1"
      Uri(
        "http://example.com//foo/bar?query=1#frag").toHttpRequestTargetOriginForm.toString shouldEqual "//foo/bar?query=1"
    }

    "properly render query strings with invalid values" in {
      val uri = Uri("http://host/path?query#fragment")
      uri.withQuery(Query("param1" -> "val\"ue1")).toString shouldEqual "http://host/path?param1=val%22ue1#fragment"
      uri.withRawQueryString("param1=val%22ue1").toString shouldEqual "http://host/path?param1=val%22ue1#fragment"
      uri.withRawQueryString("param1=val\"ue1").toString shouldEqual "http://host/path?param1=val%22ue1#fragment"
      uri.withRawQueryString("param1=val|ue1").toString shouldEqual "http://host/path?param1=val%7Cue1#fragment"
    }

    "survive parsing a URI with thousands of path segments" in {
      val slashes = "/a/" * 2000
      val uri = Uri(s"http://foo.bar/$slashes")
      uri.toString // was reported to throw StackOverflowException in Spray's URI
    }

    "support all path operations for a path with many segments" in {
      val count = 100000
      val string = "/ab" * count
      val path = Path(string)

      path.length shouldEqual 2 * count
      path.charCount shouldEqual 3 * count
      (path == Path(string)) shouldEqual true
      (path == Path(string + "/")) shouldEqual false
      path.hashCode shouldEqual Path(string).hashCode
      path.startsWith(Path(string)) shouldEqual true
      path.startsWith(Path(string + "/")) shouldEqual false
      path.dropChars(3 * count - 1).toString shouldEqual "b"
      (path.reverse.toString == "ab/" * count) shouldEqual true
      ((path ++ Path("/c")).toString == string + "/c") shouldEqual true
      ((path / "c").toString == string + "/c") shouldEqual true

      val uri = Uri("http://host" + string)
      uri.hashCode shouldEqual Uri("http://host" + string).hashCode
      (Uri("http://host/." + string) == uri) shouldEqual true
      (Uri("c").resolvedAgainst(uri).path.toString == string.dropRight(2) + "c") shouldEqual true
      JavaUri(uri).pathSegments().asScala.size shouldEqual count
    }

    "support all path operations for a path with many slashes in a row" in {
      val count = 100000
      val string = "/" * count
      val path = Path(string)

      path.length shouldEqual count
      path.charCount shouldEqual count
      (path == Path(string)) shouldEqual true
      path.hashCode shouldEqual Path(string).hashCode
      path.startsWith(Path(string)) shouldEqual true
      path.dropChars(count - 1).toString shouldEqual "/"
      (path.reverse == path) shouldEqual true
      ((path ++ Path("a/b")).toString == string + "a/b") shouldEqual true
      ((path ++ path).toString == string + string) shouldEqual true
      ((path / "c").toString == string + "/c") shouldEqual true
      ((path ?/ "c").toString == string + "c") shouldEqual true
      (Uri("c").resolvedAgainst(Uri("http://host" + string)).path.toString == string + "c") shouldEqual true
    }

    "keep the results of the path operations for short paths" in {
      val paths = for {
        a <- Seq("", "/", "//", "a", "ab", "a/", "/a", "/ab", "a/b", "/a/b", "/a/b/", "a//b")
      } yield Path(a)

      for (a <- paths; b <- paths) {
        val (as, bs) = (a.toString, b.toString)
        (a ++ b).toString shouldEqual as + bs
        (a ++ b) shouldEqual Path(as + bs)
        (a == b) shouldEqual (as == bs)
        if (a == b) a.hashCode shouldEqual b.hashCode
        a.startsWith(b) shouldEqual as.startsWith(bs)
      }
      for (a <- paths; n <- -1 to 6) a.dropChars(n).toString shouldEqual a.toString.drop(n)
      for (a <- paths) {
        a.charCount shouldEqual a.toString.length
        a.reverse.reverse shouldEqual a
      }
      ((Path("/a"): Any) should not).equal("/a")
    }

    "survive parsing a URI with thousands of query string values" in {
      val uriString = (1 to 2000).map("a=" + _).mkString("http://foo.bar/?", "&", "")
      val uri = Uri(uriString)
      val query = uri.query()
      query.size shouldEqual 2000
      query.head._2 shouldEqual "1"
      query.last._2 shouldEqual "2000"
    }

    "collapsing dot segments correctly in relative paths" in {
      Uri.from(scheme = "file", path = "aa/bb/../../cc") shouldEqual
      Uri.from(scheme = "file", path = "cc")
      Uri.from(scheme = "file", path = "aa/../cc") shouldEqual
      Uri.from(scheme = "file", path = "cc")
    }

  }
}
