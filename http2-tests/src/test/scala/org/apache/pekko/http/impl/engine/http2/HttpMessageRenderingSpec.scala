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

package org.apache.pekko.http.impl.engine.http2

import java.time.format.DateTimeFormatter

import scala.collection.immutable
import scala.collection.immutable.VectorBuilder
import scala.util.Try

import org.apache.pekko
import pekko.event.NoLogging
import pekko.http.impl.engine.rendering.DateHeaderRendering
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.{ Trailer => _, _ }
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ServerSettings }

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.typesafe.config.ConfigFactory

object MyCustomHeader extends ModeledCustomHeaderCompanion[MyCustomHeader] {
  override def name: String = "custom-header"
  override def parse(value: String): Try[MyCustomHeader] = ???
}
class MyCustomHeader(val value: String, val renderInResponses: Boolean) extends ModeledCustomHeader[MyCustomHeader] {
  override def companion = MyCustomHeader
  override def renderInRequests(): Boolean = false
}

class HttpMessageRenderingSpec extends AnyWordSpec with Matchers {

  "The request/response common header logic" should {

    "output headers" in {
      val builder = new VectorBuilder[(String, String)]
      val headers = Seq(
        ETag("tagetitag"),
        RawHeader("raw", "whatever"),
        new MyCustomHeader("whatever", renderInResponses = true))
      renderServerHeaders(headers, builder)
      val out = builder.result()
      out.exists(_._1 == "etag") shouldBe true
      out.exists(_._1 == "raw") shouldBe true
      out.exists(_._1 == "custom-header") shouldBe true
    }

    "add a date header when none is present" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq.empty, builder)
      val date = builder.result().collectFirst {
        case ("date", str) => str
      }

      date.isDefined shouldBe true

      // just make sure it parses
      DateTimeFormatter.RFC_1123_DATE_TIME.parse(date.get)
    }

    "keep the date header if it already is present" in {
      val builder = new VectorBuilder[(String, String)]
      val originalDateTime = DateTime(1981, 3, 6, 20, 30, 24)
      renderServerHeaders(Seq(Date(originalDateTime)), builder)
      val date = builder.result().collectFirst {
        case ("date", str) => str
      }

      date shouldEqual Some(originalDateTime.toRfc1123DateTimeString)
    }

    "add server header if default provided (in server mode)" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq.empty, builder, Some(("server", "default server")))
      val result = builder.result().find(_._1 == "server").map(_._2)
      result shouldEqual Some("default server")
    }

    "render an explicit typed Accept in a response" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq(Accept(MediaRange(MediaTypes.`application/json`))), builder)
      builder.result().collect { case ("accept", value) => value } shouldBe Seq("application/json")
    }

    "keep a modeled Accept out of response trailer fields" in {
      val preferred = Accept(MediaRange(MediaTypes.`application/json`))
      HttpMessageRendering.renderHeaders(
        Seq(preferred),
        NoLogging,
        isServer = true,
        shouldRenderAutoHeaders = false,
        isTrailer = true,
        dateHeaderRendering = DateHeaderRendering.Unavailable) shouldBe empty
    }

    "keep server header if explicitly provided (in server mode)" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq(Server("explicit server")), builder, Some(("server", "default server")))
      val result = builder.result().find(_._1 == "server").map(_._2)
      result shouldEqual Some("explicit server")
    }

    "exclude explicit headers that is not valid for HTTP/2" in {
      val builder = new VectorBuilder[(String, String)]
      val invalidExplicitHeaders = Seq(
        Connection("whatever"),
        `Content-Length`(42L),
        `Content-Type`(ContentTypes.`application/json`),
        `Transfer-Encoding`(TransferEncodings.gzip))
      renderServerHeaders(invalidExplicitHeaders, builder)
      builder.result().exists(_._1 != "date") shouldBe false
    }

    "exclude headers that should not be rendered in responses" in {
      val builder = new VectorBuilder[(String, String)]
      val shouldNotBeRendered = Seq(
        Host("example.com", 80),
        new MyCustomHeader("whatever", renderInResponses = false))
      renderServerHeaders(shouldNotBeRendered, builder)
      val value1 = builder.result()
      value1.exists(_._1 != "date") shouldBe false
    }

    "exclude explicit raw headers that is not valid for HTTP/2 or should not be provided as raw headers" in {
      val builder = new VectorBuilder[(String, String)]
      val invalidRawHeaders = Seq(
        "connection", "content-length", "content-type", "transfer-encoding", "date", "server").map(name =>
        RawHeader(name, "whatever"))
      renderServerHeaders(invalidRawHeaders, builder)
      builder.result().exists(_._1 != "date") shouldBe false
    }

    // Client-specific tests
    "add user-agent header if default provided (in client mode)" in {
      val builder = new VectorBuilder[(String, String)]
      renderClientHeaders(Seq(`User-Agent`("fancy browser")), builder)
      val result = builder.result().find(_._1 == "user-agent").map(_._2)
      result shouldEqual Some("fancy browser")
    }

    "keep user-agent header if explicitly provided (in client mode)" in {
      val builder = new VectorBuilder[(String, String)]
      renderClientHeaders(Seq(`User-Agent`("fancier client")), builder, Some(("user-agent", "fancy browser")))
      val result = builder.result().find(_._1 == "user-agent").map(_._2)
      result shouldEqual Some("fancier client")
    }

    "exclude headers that should not be rendered in requests" in {
      val builder = new VectorBuilder[(String, String)]
      val shouldNotBeRendered = Seq(
        Host("example.com", 80),
        new MyCustomHeader("whatever", renderInResponses = false))
      renderClientHeaders(shouldNotBeRendered, builder)
      val value1 = builder.result()
      value1.exists(_._1 == "date") shouldBe false
    }

    "render only the host and port of a modeled HTTP/2 request authority" in {
      val host = Uri.Host("example.test")
      val ipv6 = Uri.Host("[2001:db8::7]")
      val syntheticUserInfo = "synthetic-component"
      val cases = Seq(
        Uri.Authority(host) -> "example.test",
        Uri.Authority(host, userinfo = syntheticUserInfo) -> "example.test",
        Uri.Authority(host, 8443, syntheticUserInfo) -> "example.test:8443",
        Uri.Authority(ipv6, 8443, syntheticUserInfo) -> "[2001:db8::7]:8443")
      for ((authority, expected) <- cases)
        HttpMessageRendering.renderRequestAuthority(authority) shouldBe expected
    }

    "render the rewritten target of an OPTIONS request retaining its original target attribute" in {
      // The renderer reads the rewritten URI, not the server-side marker; keep that separation explicit.
      val request = HttpRequest(HttpMethods.OPTIONS, uri = "https://example.com")
        .addAttribute(AttributeKeys.asteriskRequestTarget, "*")
        .withUri("https://example.com/internal")
      pseudoHeaders(request, "https", Uri.Authority.Empty) should contain(":path" -> "/internal")
    }

    "take ':scheme' and ':authority' of a relative URI from the connection" in {
      // RFC 9113 8.3.1: ':scheme' is mandatory and ':authority' must not be empty
      pseudoHeaders(HttpRequest(uri = "/foo"), "https", Uri.Authority(Uri.Host("example.com"))) shouldEqual
      Map(":method" -> "GET", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/foo")
      pseudoHeaders(HttpRequest(uri = "/foo"), "http", Uri.Authority(Uri.Host("example.com"), 8080)) shouldEqual
      Map(":method" -> "GET", ":scheme" -> "http", ":authority" -> "example.com:8080", ":path" -> "/foo")
    }

    "render a root path before the query of a relative URI with an empty path" in {
      val uri = Uri("?next=/docs/start")
      uri.path shouldBe Uri.Path.Empty

      val headers = pseudoHeaders(HttpRequest(uri = uri), "https", Uri.Authority(Uri.Host("example.com")))
      headers(":path") shouldBe "/?next=/docs/start"
    }

    "take ':authority' of a relative URI from a Host header before the connection" in {
      val request = HttpRequest(uri = "/foo", headers = List(Host("other.example.com", 8443)))
      pseudoHeaders(request, "https", Uri.Authority(Uri.Host("example.com"))) should contain(
        ":authority" -> "other.example.com:8443")
    }

    "keep ':scheme' and ':authority' of an absolute URI" in {
      val cases = Seq(
        ("http://other.example.com:8080/foo", "http", "other.example.com:8080", "/foo"),
        ("https://[2001:db8::7]:8443/catalog?view=summary", "https", "[2001:db8::7]:8443", "/catalog?view=summary"))

      for ((target, scheme, authority, path) <- cases) {
        withClue(s"$target: ") {
          pseudoHeaders(HttpRequest(uri = target), "https", Uri.Authority(Uri.Host("example.com"))) shouldEqual
          Map(":method" -> "GET", ":scheme" -> scheme, ":authority" -> authority, ":path" -> path)
        }
      }
    }

    "preserve query presence on absolute URIs with no path" in {
      val cases = Seq(
        "" -> "/",
        "?" -> "/?",
        "?mode=full" -> "/?mode=full")

      for ((querySuffix, expectedPath) <- cases) {
        val target = s"https://example.test:8443$querySuffix"
        val uri = Uri(target)
        withClue(s"$target: ") {
          uri.path shouldBe Uri.Path.Empty
          pseudoHeaders(HttpRequest(uri = uri), "https", Uri.Authority(Uri.Host("fallback.test"))) shouldEqual
          Map(":method" -> "GET", ":scheme" -> "https", ":authority" -> "example.test:8443", ":path" -> expectedPath)
        }
      }
    }

    "render server-wide OPTIONS for absolute HTTP and HTTPS URIs with no path or query" in {
      val methods = Seq(HttpMethods.OPTIONS, HttpMethod.custom("OPTIONS"))
      val authority = "example.test:8443"

      for (scheme <- Seq("http", "https"); method <- methods) {
        val request = HttpRequest(method = method, uri = s"$scheme://$authority")
        withClue(s"$scheme $method: ") {
          pseudoHeaders(request, "https", Uri.Authority(Uri.Host("fallback.test")),
            sendAsteriskOptions = true) shouldEqual
          Map(":method" -> "OPTIONS", ":scheme" -> scheme, ":authority" -> authority, ":path" -> "*")
        }
      }
    }

    "preserve resource paths and query presence for OPTIONS" in {
      val cases = Seq(
        "/" -> "/",
        "/?" -> "/?",
        "/?mode=full" -> "/?mode=full",
        "https://example.test/" -> "/",
        "https://example.test?" -> "/?",
        "https://example.test?mode=full" -> "/?mode=full")

      for ((target, expectedPath) <- cases) {
        val request = HttpRequest(method = HttpMethods.OPTIONS, uri = target)
        withClue(s"$target: ") {
          pseudoHeaders(request, "https", Uri.Authority(Uri.Host("example.test")),
            sendAsteriskOptions = true) shouldEqual
          Map(":method" -> "OPTIONS", ":scheme" -> "https", ":authority" -> "example.test", ":path" -> expectedPath)
        }
      }
    }

    "honor an explicit raw request target before deriving the server-wide OPTIONS target" in {
      val request = HttpRequest(
        method = HttpMethods.OPTIONS,
        uri = "https://example.test",
        headers = List(`Raw-Request-URI`("/health")))
      pseudoHeaders(request, "https", Uri.Authority(Uri.Host("fallback.test")), sendAsteriskOptions = true) should
      contain(":path" -> "/health")
    }

    "handle empty trailer" in {
      val config = ConfigFactory.load("reference.conf")
      Try {
        val rendering = new RequestRendering(ClientConnectionSettings(config), NoLogging)
        rendering(HttpRequest().withAttributes(Map(AttributeKeys.trailer -> Trailer())))
      }.isSuccess shouldBe true
      Try {
        val rendering = new ResponseRendering(ServerSettings(config), NoLogging, dateHeaderRendering)
        rendering(
          HttpResponse().withAttributes(
            Map(
              AttributeKeys.trailer -> Trailer(),
              Http2.streamId -> 0)))
      }.isSuccess shouldBe true
    }

  }

  "Outgoing HTTP/2 fields" should {
    def requestPairs(headers: HttpHeader*): Seq[(String, AnyRef)] = {
      val rendering = new RequestRendering(ClientConnectionSettings(ConfigFactory.load("reference.conf")), NoLogging,
        "https", Uri.Authority(Uri.Host("example.com")))
      rendering(HttpRequest(uri = "/ordinary").withHeaders(headers.toList)).initialHeaders.keyValuePairs
    }

    def responsePairs(headers: HttpHeader*): Seq[(String, AnyRef)] = {
      val rendering = new ResponseRendering(ServerSettings(ConfigFactory.load("reference.conf")), NoLogging,
        dateHeaderRendering)
      rendering(HttpResponse().withHeaders(headers.toList).addAttribute(Http2.streamId, 1))
        .initialHeaders.keyValuePairs
    }

    val marker = RawHeader("x-end-to-end", "kept")
    val upgrade = Upgrade(immutable.Seq(UpgradeProtocol("websocket")))

    "render a typed Accept-Encoding header in a response" in {
      val encodings = `Accept-Encoding`(HttpEncodingRange(HttpEncodings.gzip), HttpEncodingRange(HttpEncodings.deflate))
      val pairs = responsePairs(encodings)
      pairs should contain(":status" -> "200")
      pairs.collect { case ("accept-encoding", value) => value } shouldBe Seq("gzip, deflate")
    }

    "preserve Content-Location metadata in requests and responses" in {
      val header = `Content-Location`(Uri("previous"))
      val request = HttpRequest(HttpMethods.PUT, "/draft", headers = List(header), entity = HttpEntity("draft"))
      val rendering = new RequestRendering(ClientConnectionSettings(ConfigFactory.load("reference.conf")), NoLogging,
        "https", Uri.Authority(Uri.Host("example.com")))
      val requestFields = rendering(request).initialHeaders.keyValuePairs

      requestFields should contain(":method" -> "PUT")
      requestFields should contain(":path" -> "/draft")
      requestFields should contain("content-location" -> "previous")
      responsePairs(header) should contain("content-location" -> "previous")
      HttpMessageRendering.renderHeaders(
        Seq(header),
        NoLogging,
        isServer = false,
        shouldRenderAutoHeaders = false,
        isTrailer = true,
        dateHeaderRendering = DateHeaderRendering.Unavailable) shouldBe empty
    }

    "render pseudo-header fields before ordinary initial fields" in {
      val (requestControl, requestFields) = requestPairs(marker).splitAt(4)
      val expectedRequestControl = Seq(
        ":method" -> "GET",
        ":scheme" -> "https",
        ":authority" -> "example.com",
        ":path" -> "/ordinary")
      requestControl should contain theSameElementsAs expectedRequestControl
      requestFields.forall { case (name, _) => !name.startsWith(":") } shouldBe true
      requestFields should contain("x-end-to-end" -> "kept")

      val (responseControl, responseFields) = responsePairs(marker).splitAt(1)
      responseControl shouldEqual Seq(":status" -> "200")
      responseFields.forall { case (name, _) => !name.startsWith(":") } shouldBe true
      responseFields should contain("x-end-to-end" -> "kept")
    }

    "lowercase a raw application initial field name without changing its value" in {
      val header = RawHeader("X-Report-Label", "Spring Menu 2026")
      val expected = Seq("x-report-label" -> "Spring Menu 2026")

      requestPairs(header).filter(_._1.equalsIgnoreCase(header.name)) shouldEqual expected
      responsePairs(header).filter(_._1.equalsIgnoreCase(header.name)) shouldEqual expected
    }

    "omit modeled Upgrade from request initial fields" in {
      val pairs = requestPairs(upgrade, Connection("upgrade"), marker)
      withClue(s"Actual request fields: $pairs") {
        pairs should contain(":method" -> "GET")
        pairs should contain(":path" -> "/ordinary")
        pairs should contain("x-end-to-end" -> "kept")
        pairs.map(_._1) should not contain "connection"
        pairs.map(_._1) should not contain "upgrade"
      }
    }

    "omit modeled Upgrade from response initial fields" in {
      val pairs = responsePairs(upgrade, Connection("upgrade"), marker)
      withClue(s"Actual response fields: $pairs") {
        pairs should contain(":status" -> "200")
        pairs should contain("x-end-to-end" -> "kept")
        pairs.map(_._1) should not contain "connection"
        pairs.map(_._1) should not contain "upgrade"
      }
    }

    "omit unsupported modeled request TE coding" in {
      val pairs = requestPairs(TE(TransferEncodings.gzip), marker)
      withClue(s"Actual request fields: $pairs") {
        pairs should contain(":method" -> "GET")
        pairs should contain("x-end-to-end" -> "kept")
        pairs.map(_._1) should not contain "te"
      }
    }

    "preserve allowed trailers and request authority" in {
      val pairs = requestPairs(TE(TransferEncodings.trailers), Host("example.com"), marker)
      withClue(s"Actual request fields: $pairs") {
        pairs should contain("te" -> "trailers")
        pairs should contain(":authority" -> "example.com")
        pairs should contain("x-end-to-end" -> "kept")
      }
    }

    for (name <- List("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade")) {
      s"omit raw $name from both initial field directions" in {
        val header = RawHeader(name, "ordinary")
        for (pairs <- List(requestPairs(header, marker), responsePairs(header, marker))) {
          withClue(s"Actual fields: $pairs") {
            pairs should contain("x-end-to-end" -> "kept")
            pairs.map(_._1) should not contain name
          }
        }
      }
    }

    "omit a mixed modeled TE field rather than retaining unsupported codings" in {
      val pairs = requestPairs(TE(TransferEncodings.gzip, TransferEncodings.trailers), marker)
      pairs should contain("x-end-to-end" -> "kept")
      pairs.map(_._1) should not contain "te"
    }

    "canonicalize a whole trailers value and preserve only allowed separate TE fields" in {
      val pairs = requestPairs(RawHeader("TE", "gzip"), RawHeader("TE", "  Trailers  "), marker)
      pairs.filter(_._1 == "te") shouldEqual Seq("te" -> "trailers")
      pairs should contain("x-end-to-end" -> "kept")
      responsePairs(RawHeader("TE", "trailers"), marker).map(_._1) should not contain "te"
    }

    "respect custom header direction before normalizing initial fields" in {
      def custom(headerName: String, headerValue: String, requests: Boolean): CustomHeader = new CustomHeader {
        override def name: String = headerName
        override def value: String = headerValue
        override def renderInRequests: Boolean = requests
        override def renderInResponses: Boolean = true
      }
      val upgradeHeader = custom("Upgrade", "websocket", requests = true)
      requestPairs(upgradeHeader, marker).map(_._1) should not contain "upgrade"
      responsePairs(upgradeHeader, marker).map(_._1) should not contain "upgrade"
      requestPairs(custom("TE", "trailers", requests = false), marker).map(_._1) should not contain "te"
      requestPairs(custom("TE", "trailers", requests = true), marker) should contain("te" -> "trailers")
    }

    for (name <- List("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade", "te")) {
      s"filter $name consistently from streamed and attribute trailers" in {
        val nameOfHeader = name
        val custom = new CustomHeader {
          override def name: String = nameOfHeader
          override def value: String = "trailers"
          override def renderInRequests: Boolean = true
          override def renderInResponses: Boolean = true
        }
        responsePairs(custom, marker).map(_._1) should not contain name
        if (name == "te") requestPairs(custom, marker) should contain("te" -> "trailers")
        else requestPairs(custom, marker).map(_._1) should not contain name
        for (header <- Seq(RawHeader(name, "trailers"), custom); isServer <- Seq(false, true)) {
          val pairs = HttpMessageRendering.renderHeaders(Seq(header, marker), NoLogging, isServer,
            shouldRenderAutoHeaders = false, isTrailer = true, dateHeaderRendering)
          pairs shouldEqual Seq("x-end-to-end" -> "kept")
        }
        val trailer = Trailer(Seq(RawHeader(name, "trailers"), marker))
        val requestRendering = new RequestRendering(
          ClientConnectionSettings(ConfigFactory.load("reference.conf")), NoLogging,
          "https", Uri.Authority(Uri.Host("example.com")))
        val responseRendering = new ResponseRendering(
          ServerSettings(ConfigFactory.load("reference.conf")), NoLogging, dateHeaderRendering)
        val request = requestRendering(HttpRequest(uri = "/ordinary").addAttribute(AttributeKeys.trailer, trailer))
        val response = responseRendering(HttpResponse().addAttribute(Http2.streamId, 1)
          .addAttribute(AttributeKeys.trailer, trailer))
        request.trailingHeaders.get.keyValuePairs shouldEqual Seq("x-end-to-end" -> "kept")
        response.trailingHeaders.get.keyValuePairs shouldEqual Seq("x-end-to-end" -> "kept")
      }
    }

    "retain the modeled TE response direction filter" in {
      val pairs = responsePairs(TE(TransferEncodings.gzip), marker)
      withClue(s"Actual response fields: $pairs") {
        pairs should contain(":status" -> "200")
        pairs should contain("x-end-to-end" -> "kept")
        pairs.map(_._1) should not contain "te"
      }
    }
  }

  "The optional HTTP/2 server push owner" should {
    val settings = ServerSettings(ConfigFactory.load("reference.conf"))
    val enabled = settings.http2Settings.withServerPushEnabled(true)
    val renderer = new ResponseRendering(settings, NoLogging, DateHeaderRendering.Unavailable)
    val origin = Uri("https://example.org/home")
    val target = Uri("/asset.css")
    val companion = HttpResponse(headers = List(Date(DateTime(2026, 1, 1, 0, 0, 0))), entity = "asset")

    def peerRequest(streamId: Int, method: HttpMethod = HttpMethods.GET): FrameEvent.ParsedHeadersFrame =
      FrameEvent.ParsedHeadersFrame(streamId, endStream = true,
        Vector(
          ":method" -> method,
          ":scheme" -> "https",
          ":authority" -> origin.authority,
          ":path" -> (origin.path -> origin.rawQueryString)),
        None, None)

    "reserve nothing outside an opted-in native binding" in {
      Http2ServerPush.forBinding(settings.http2Settings, upgraded = false, renderer) shouldBe empty
      Http2ServerPush.forBinding(enabled, upgraded = true, renderer) shouldBe empty
    }

    "reserve one child only for a live parent after the accepted peer settings allow it" in {
      val owner = Http2ServerPush.forBinding(enabled, upgraded = false, renderer).get
      val other = Http2ServerPush.forBinding(enabled, upgraded = false, renderer).get
      owner.admittedParent(peerRequest(1, HttpMethods.HEAD)) shouldBe empty
      val parent = owner.admittedParent(peerRequest(3)).get
      val foreign = other.admittedParent(peerRequest(3)).get
      val next = owner.admittedParent(peerRequest(5)).get
      def reserve(parent: Http2ServerPush.AdmittedParent, awaitingFinal: Boolean = true)
          : Option[Http2ServerPush.Reservation] =
        owner.tryReserve(parent, origin, target, companion)(awaitingFinal)

      reserve(parent) shouldBe empty
      owner.peerSettingsApplied(enablePush = Some(false), maxConcurrentStreams = None)
      reserve(parent) shouldBe empty
      owner.peerSettingsApplied(enablePush = Some(true), maxConcurrentStreams = Some(0))
      reserve(parent) shouldBe empty
      owner.peerSettingsApplied(enablePush = None, maxConcurrentStreams = Some(1))
      reserve(foreign) shouldBe empty
      reserve(parent, awaitingFinal = false) shouldBe empty

      val first = reserve(parent).get
      first.prepared.start.parentStreamId shouldBe 3
      first.prepared.response.streamId shouldBe 2
      owner.hasLiveOrReserved shouldBe true
      reserve(next) shouldBe empty
      owner.activate(first)
      reserve(next) shouldBe empty
      owner.retire(2) shouldBe true
      owner.owns(2) shouldBe true

      val second = reserve(next).get
      second.prepared.start.parentStreamId shouldBe 5
      second.prepared.response.streamId shouldBe 4
      owner.activate(second)
      owner.stopOpening()
      owner.hasLiveOrReserved shouldBe true
      owner.retire(4) shouldBe true
      owner.hasLiveOrReserved shouldBe false
      val last = owner.admittedParent(peerRequest(7)).get
      reserve(last) shouldBe empty
    }

    "retain the protocol's push default when a peer omits the setting" in {
      val owner = Http2ServerPush.forBinding(enabled, upgraded = false, renderer).get
      owner.peerSettingsApplied(enablePush = None, maxConcurrentStreams = None)
      val parent = owner.admittedParent(peerRequest(1)).get
      owner.tryReserve(parent, origin, target, companion)(parentAwaitsFinal = true).map(_.streamId) shouldBe Some(2)
    }
  }

  private def pseudoHeaders(
      request: HttpRequest,
      connectionScheme: String,
      connectionAuthority: Uri.Authority,
      sendAsteriskOptions: Boolean = false): Map[String, AnyRef] = {
    val defaults = ClientConnectionSettings(ConfigFactory.load("reference.conf"))
    val settings = defaults.withHttp2Settings(defaults.http2Settings.withSendAsteriskOptions(sendAsteriskOptions))
    val rendering = new RequestRendering(settings, NoLogging, connectionScheme, connectionAuthority)
    rendering(request).initialHeaders.keyValuePairs.filter(_._1.startsWith(":")).toMap
  }

  private def renderClientHeaders(headers: Seq[HttpHeader], builder: VectorBuilder[(String, String)],
      peerIdHeader: Option[(String, String)] = None): Unit =
    HttpMessageRendering.renderHeaders(headers, builder, peerIdHeader, NoLogging, isServer = false,
      shouldRenderAutoHeaders = true, isTrailer = false, dateHeaderRendering = DateHeaderRendering.Unavailable)

  private def renderServerHeaders(headers: Seq[HttpHeader], builder: VectorBuilder[(String, String)],
      peerIdHeader: Option[(String, String)] = None): Unit =
    HttpMessageRendering.renderHeaders(headers, builder, peerIdHeader, NoLogging, isServer = true,
      shouldRenderAutoHeaders = true, isTrailer = false,
      dateHeaderRendering = dateHeaderRendering)

  private lazy val dateHeaderRendering: DateHeaderRendering = new DateHeaderRendering {
    // fake date rendering
    override def renderHeaderPair(): (String, String) = "date" -> DateTime.now.toRfc1123DateTimeString
    override def renderHeaderBytes(): Array[Byte] = ???
    override def renderHeaderValue(): String = ???
  }
}
