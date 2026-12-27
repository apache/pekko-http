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

import java.net.InetAddress
import java.util.Locale

import scala.concurrent.Await
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.testkit.TestKit
import pekko.util.ByteString
import pekko.http.scaladsl.model.headers._
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import pekko.http.javadsl.{ model => jm }
import pekko.stream.scaladsl.{ Sink, Source, TLSPlacebo }

class HttpMessageSpec extends AnyWordSpec with Matchers {

  def test(uri: String, effectiveUri: String, headers: HttpHeader*) =
    HttpRequest.effectiveUri(Uri(uri), List(headers: _*), securedConnection = false, null) shouldEqual Uri(effectiveUri)

  def fail(uri: String, hostHeader: Host) =
    an[IllegalUriException] should be thrownBy
    HttpRequest.effectiveUri(Uri(uri), List(hostHeader), securedConnection = false, null)

  def failWithNoHostHeader(hostHeader: Option[Host], details: String) = {
    val thrown = the[IllegalUriException] thrownBy
      HttpRequest.effectiveUri(Uri("/relative"), hostHeader.toList, securedConnection = false, Host(""))

    (thrown should have).message(
      s"Cannot establish effective URI of request to `/relative`, request has a relative URI and $details: " +
      "consider setting `pekko.http.server.default-host-header`")
  }

  "HttpMessage.encoding" should {
    "be identity without a Content-Encoding header" in {
      HttpRequest().encoding shouldEqual HttpEncodings.identity
    }
    "use the first coding of a modeled Content-Encoding header" in {
      HttpRequest().withHeaders(`Content-Encoding`(HttpEncodings.gzip, HttpEncodings.deflate)).encoding shouldEqual
      HttpEncodings.gzip
    }
    "use the first coding of a raw Content-Encoding header, as Encoder and Decoder do" in {
      HttpRequest().withHeaders(RawHeader("cOnTeNt-EnCoDiNg", "gzip")).encoding shouldEqual HttpEncodings.gzip
      HttpRequest().withHeaders(RawHeader("Content-Encoding", "deflate, gzip")).encoding shouldEqual
      HttpEncodings.deflate
    }
    "not report identity for a raw Content-Encoding header that doesn't parse" in {
      HttpRequest().withHeaders(RawHeader("Content-Encoding", "gzip;q=1")).encoding shouldEqual
      HttpEncoding.custom("gzip;q=1")
    }
  }

  "HttpRequest" should {
    "provide an effective URI for relative URIs or matching Host-headers" in {
      test("/segment", "http://example.com/segment", Host("example.com"))
      test("http://example.com/", "http://example.com/", Host("example.com"))
      test("http://example.com:8080/", "http://example.com:8080/", Host("example.com", 8080))
      test("/websocket", "ws://example.com/websocket", Host("example.com"), Upgrade(List(UpgradeProtocol("websocket"))))
    }

    "throw IllegalUriException for non-matching Host-headers" in {
      fail("http://example.net/", Host("example.com"))
      fail("http://example.com:8080/", Host("example.com"))
      fail("http://example.com/", Host("example.com", 8080))
    }

    "throw IllegalUriException for relative URI with no default Host header" in {
      failWithNoHostHeader(None, "is missing a `Host` header")
    }

    "throw IllegalUriException for relative URI with empty Host header and no default Host header" in {
      failWithNoHostHeader(Some(Host("")), "an empty `Host` header")
    }

    "throw IllegalUriException for an invalid URI schema" in {
      an[IllegalUriException] should be thrownBy
      HttpRequest(uri = Uri("htp://example.com"))
    }

    "throw IllegalUriException for empty URI" in {
      an[IllegalUriException] should be thrownBy
      HttpRequest(uri = Uri())
    }

    "take attributes into account for hashCode calculation" in {
      val orig = HttpRequest()
      val changed = orig.addAttribute(AttributeKeys.remoteAddress, RemoteAddress(InetAddress.getLocalHost))

      (orig should not).equal(changed)
      (orig.hashCode() should not).equal(changed.hashCode())
    }
  }
  "HttpResponse" should {
    "take attributes into account for hashCode calculation" in {
      val orig = HttpResponse()
      val changed = orig.addAttribute(AttributeKeys.remoteAddress, RemoteAddress(InetAddress.getLocalHost))

      (orig should not).equal(changed)
      (orig.hashCode() should not).equal(changed.hashCode())
    }
  }

  "HttpMessage" should {
    "not throw a ClassCastException on header[`Content-Type`]" in {
      val entity = HttpEntity.Strict(ContentTypes.`text/plain(UTF-8)`, ByteString.fromString("hello akka"))
      HttpResponse(entity = entity).header[`Content-Type`] shouldBe Some(
        `Content-Type`(ContentTypes.`text/plain(UTF-8)`))
    }
    "retrieve all headers of a given class when calling headers[...]" in {
      val oneCookieHeader = `Set-Cookie`(HttpCookie("foo", "bar"))
      val anotherCookieHeader = `Set-Cookie`(HttpCookie("foz", "baz"))
      val hostHeader = Host("pekko.apache.org")
      val request = HttpRequest().withHeaders(oneCookieHeader, anotherCookieHeader, hostHeader)
      request.headers[`Set-Cookie`] should ===(Seq(oneCookieHeader, anotherCookieHeader))
    }
    "retrieve an attribute by key" in {
      val oneStringKey = AttributeKey[String]("one")
      // keys with the same type but different names should be different
      val otherStringKey = AttributeKey[String]("other")
      // it should be possible to use 'Java attribute keys' in the Scala API's
      val intKey = jm.AttributeKey.create("int", classOf[Int])
      // keys with the same name but different types should be different
      val otherIntKey = AttributeKey[Int]("other")

      val oneString = "A string attribute!"
      val otherString = "Another"
      val int = 42
      val otherInt = 37

      val request = HttpRequest()
        .addAttribute(oneStringKey, oneString)
        .addAttribute(otherStringKey, otherString)
        .addAttribute(intKey, int)
        .addAttribute(otherIntKey, otherInt)

      request.attribute(oneStringKey) should be(Some(oneString))
      request.attribute(otherStringKey) should be(Some(otherString))
      request.attribute(intKey) should be(Some(int))
      request.attribute(otherIntKey) should be(Some(otherInt))

      val smaller = request.removeAttribute(intKey)
      smaller.attribute(otherStringKey) should be(Some(otherString))
      smaller.attribute(intKey) should be(None)
    }
    "support ssl attribute" in {
      val request = HttpRequest()
        .addAttribute(AttributeKeys.sslSession, SslSessionInfo(TLSPlacebo.dummySession))

      request.attribute(AttributeKeys.sslSession) should be(Some(SslSessionInfo(TLSPlacebo.dummySession)))

      val javaRequest: jm.HttpRequest = request
      javaRequest.getAttribute(jm.AttributeKeys.sslSession).get() should be(SslSessionInfo(TLSPlacebo.dummySession))
    }
  }

  "HttpMessage.withoutHopByHopHeaders" should {
    val foo = RawHeader("X-Foo", "1")
    val bar = RawHeader("X-Bar", "2")

    "remove Connection and all fields that it names" in {
      HttpRequest(headers = List(Connection("X-Foo", "keep-alive"), foo, bar)).withoutHopByHopHeaders() shouldEqual
      HttpRequest(headers = List(bar))
      HttpResponse(headers = List(foo, bar, Connection("x-foo"), foo)).withoutHopByHopHeaders() shouldEqual
      HttpResponse(headers = List(bar))
    }
    "remove named fields whatever their case and model" in {
      HttpRequest(headers = List(
        Connection("AUTHORIZATION"), Authorization(OAuth2BearerToken("t")), RawHeader("authorization", "t"), bar))
        .withoutHopByHopHeaders().headers shouldEqual List(bar)
    }
    "read raw, repeated and malformed Connection headers" in {
      HttpRequest(headers = List(RawHeader("cOnNeCtIoN", " , X-Foo\t,,close"), RawHeader("Connection", "x-bar"), foo,
        bar, Host("example.com"))).withoutHopByHopHeaders().headers shouldEqual List(Host("example.com"))
      HttpRequest(headers = List(RawHeader("Connection", ""), foo)).withoutHopByHopHeaders().headers shouldEqual
      List(foo)
    }
    "remove the well-known connection-specific fields if Connection does not name them" in {
      HttpRequest(headers = List(RawHeader("Keep-Alive", "timeout=5"), RawHeader("Proxy-Connection", "close"),
        RawHeader("TE", "trailers"), `Transfer-Encoding`(TransferEncodings.gzip),
        Upgrade(List(UpgradeProtocol("websocket"))), RawHeader("Upgrade", "h2c"), foo))
        .withoutHopByHopHeaders().headers shouldEqual List(foo)
    }
    "keep fields that end at the next proxy if Connection does not name them" in {
      val headers = List(RawHeader("Proxy-Authorization", "x"), RawHeader("Trailer", "X-Foo"))
      HttpRequest(headers = Connection("close") :: headers).withoutHopByHopHeaders().headers shouldEqual headers
    }
    "keep headers that are never rendered" in {
      val rawRequestUri = `Raw-Request-URI`("/")
      HttpRequest(headers = List(Connection("Raw-Request-URI"), rawRequestUri)).withoutHopByHopHeaders()
        .headers shouldEqual List(rawRequestUri)
    }
    "not lower-case names with the rules of the default locale" in {
      val default = Locale.getDefault
      Locale.setDefault(new Locale("tr", "TR"))
      try HttpRequest(headers = List(Connection("X-ID"), RawHeader("X-Id", "1"), foo)).withoutHopByHopHeaders()
          .headers shouldEqual List(foo)
      finally Locale.setDefault(default)
    }
    "leave everything else as it is" in {
      val key = AttributeKey[String]("key")
      val request = HttpRequest(HttpMethods.PUT, "/path", List(foo), HttpEntity("data"), HttpProtocols.`HTTP/1.0`)
        .addAttribute(key, "value")
      request.withoutHopByHopHeaders() shouldEqual request
      request.addHeader(Connection("close")).withoutHopByHopHeaders() shouldEqual request
      request.addHeader(Connection("close")).withoutHopByHopHeaders().attribute(key) shouldEqual Some("value")
    }
    "keep an entity that is known to be empty" in {
      val empty = HttpEntity.Chunked(ContentTypes.`application/octet-stream`, Source.empty)
      HttpRequest(HttpMethods.HEAD, headers = List(Connection("X-Foo")), entity = empty).withoutHopByHopHeaders()
        .entity shouldBe theSameInstanceAs(empty)
      HttpResponse(StatusCodes.NotModified, headers = List(Connection("X-Foo")), entity = empty)
        .withoutHopByHopHeaders().entity shouldBe theSameInstanceAs(empty)
    }
    "keep a chunked entity as it is if Connection names no further field" in {
      val chunked =
        HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.single(ByteString("data")))
      for (connection <- List("close", "Keep-Alive", "Upgrade", "TE, close", "", " ,"))
        HttpResponse(headers = List(RawHeader("Connection", connection), foo), entity = chunked)
          .withoutHopByHopHeaders().entity shouldBe theSameInstanceAs(chunked)
      HttpResponse(headers = List(foo), entity = chunked)
        .withoutHopByHopHeaders().entity shouldBe theSameInstanceAs(chunked)
    }
    "remove named fields from the trailer of a chunked entity" in {
      implicit val system: ActorSystem = ActorSystem("HttpMessageSpec")
      try {
        def chunks(trailer: HttpHeader*) =
          List(HttpEntity.Chunk("data"), HttpEntity.LastChunk("ext", trailer.toList))
        def relayed(connection: String, trailer: HttpHeader*) =
          HttpResponse(headers = List(Connection(connection)),
            entity = HttpEntity.Chunked(ContentTypes.`application/octet-stream`, Source(chunks(trailer: _*))))
            .withoutHopByHopHeaders().entity match {
            case chunked: HttpEntity.Chunked =>
              chunked.contentType shouldEqual ContentTypes.`application/octet-stream`
              Await.result(chunked.chunks.runWith(Sink.seq), 10.seconds)
            case other => fail(s"unexpected entity $other")
          }

        relayed("x-foo", foo, bar) shouldEqual chunks(bar)
        relayed("x-foo", foo) shouldEqual chunks()
        relayed("close", foo, bar) shouldEqual chunks(foo, bar)
      } finally TestKit.shutdownActorSystem(system)
    }
  }

}
