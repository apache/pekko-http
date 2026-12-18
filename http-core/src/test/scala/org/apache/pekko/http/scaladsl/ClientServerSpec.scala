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

package org.apache.pekko.http.scaladsl

import java.io.{ BufferedReader, BufferedWriter, InputStreamReader, OutputStreamWriter, StringWriter }
import java.net.{ BindException, Socket }
import java.nio.charset.StandardCharsets.US_ASCII
import java.security.{ KeyStore, SecureRandom }
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.{ AtomicLong, AtomicReference }
import javax.net.ssl.{ SNIMatcher, SNIServerName, SSLContext, SSLEngine, TrustManagerFactory }

import scala.annotation.tailrec
import scala.concurrent.duration._
import scala.concurrent.{ Await, Future, Promise }
import scala.jdk.CollectionConverters._
import scala.util.{ Success, Try, Using }

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.event.Logging
import pekko.event.Logging.LogEvent
import pekko.http.impl.engine.HttpIdleTimeoutException
import pekko.http.impl.engine.ws.ByteStringSinkProbe
import pekko.http.impl.util.ExampleHttpContexts.loadX509Certificate
import pekko.http.impl.util._
import pekko.http.scaladsl.Http.ServerBinding
import pekko.http.scaladsl.model.HttpEntity._
import pekko.http.scaladsl.model.HttpMethods._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.{ `User-Agent`, Accept, Age, Date, Host, Server }
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ConnectionPoolSettings, ParserSettings, ServerSettings }
import pekko.io.Tcp.SO
import pekko.stream.scaladsl._
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }
import pekko.stream.testkit._
import pekko.stream._
import pekko.testkit._
import pekko.util.ByteString
import com.typesafe.config.{ Config, ConfigFactory }

import org.scalatest.concurrent.ScalaFutures
import org.scalatest.concurrent.Eventually.eventually

class ClientServerSpec extends ClientServerSpecBase(http2 = false) {
  import system.dispatcher

  "The HTTP/1.1 connection" should {
    "coordinate Expect: 100-continue before an HTTP/1.1 upload sends its body" in Utils.assertAllStagesStopped {
      val host = "127.0.0.1"
      val timeout = 5.seconds.dilated
      val binding = Http().newServerAt(host, 0).bind { request =>
        if (request.headers.exists(h => h.is("x-upload-mode") && h.value == "allow"))
          request.entity.toStrict(timeout).map(entity => HttpResponse(entity = entity))
        else Future.successful(HttpResponse(StatusCodes.Forbidden, entity = "upload denied"))
      }.awaitResult(timeout)

      def withUpload(mode: String)(verify: (BufferedReader, BufferedWriter) => Unit): Unit =
        Using.resource(new Socket()) { socket =>
          socket.connect(binding.localAddress, timeout.toMillis.toInt)
          socket.setSoTimeout(timeout.toMillis.toInt)
          val reader = new BufferedReader(new InputStreamReader(socket.getInputStream, US_ASCII))
          val writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream, US_ASCII))
          writer.write(
            s"POST /upload HTTP/1.1\r\nHost: $host\r\nExpect: 100-continue\r\nX-Upload-Mode: $mode\r\n" +
            "Content-Type: text/plain\r\nContent-Length: 6\r\nConnection: close\r\n\r\n")
          writer.flush()
          verify(reader, writer)
        }

      def expectHead(reader: BufferedReader, status: Int): Unit = {
        reader.readLine() should startWith(s"HTTP/1.1 $status ")
        val headerEnd = Iterator.continually(reader.readLine()).find(line => line == null || line.isEmpty)
        headerEnd shouldBe Some("")
      }

      def readToClose(reader: BufferedReader): String = {
        val body = new StringWriter()
        val _ = reader.transferTo(body)
        body.toString
      }

      try {
        // No request body or client EOF is needed for a final response determined by the headers.
        withUpload("deny") { (reader, _) =>
          expectHead(reader, 403)
          readToClose(reader) shouldBe "upload denied"
        }
        withUpload("allow") { (reader, writer) =>
          expectHead(reader, 100)
          writer.write("report")
          writer.flush()
          expectHead(reader, 200)
          readToClose(reader) shouldBe "report"
        }
      } finally {
        val _ = binding.terminate(1.second.dilated).awaitResult(timeout)
      }
    }

    "reuse an HTTP/1.1 TCP connection after a bodyless 304" in Utils.assertAllStagesStopped {
      val host = "127.0.0.1"
      val timeout = 3.seconds.dilated
      val etag = headers.ETag("edition-1")
      val condition = headers.`If-None-Match`(etag.etag)
      val get = HttpRequest(GET, "/edition")
      val expectedBody = ByteString("current edition")

      val binding = Http().newServerAt(host, 0).bindSync { request =>
        if (request.header[headers.`If-None-Match`].contains(condition))
          HttpResponse(status = StatusCodes.NotModified, headers = List(etag))
        else
          HttpResponse(headers = List(etag), entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, expectedBody))
      }.awaitResult(timeout)

      try {
        val requests = TestPublisher.probe[HttpRequest]()
        val responses = Source.fromPublisher(requests)
          .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
          .mapAsync(1) { response =>
            response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map(data => (response, data))
          }
          .runWith(Sink.queue[(HttpResponse, ByteString)]())

        try {
          val first = responses.pull()
          requests.sendNext(get.addHeader(condition))
          val (notModified, emptyBody) = first.awaitResult(timeout).get
          notModified.status shouldBe StatusCodes.NotModified
          notModified.protocol shouldBe HttpProtocols.`HTTP/1.1`
          notModified.header[headers.ETag] shouldBe Some(etag)
          emptyBody shouldBe ByteString.empty

          // RFC 9112 section 6.3: the 304 ends at the headers and has no message body.
          // Send the next request on this connection only once the first entity has completed.
          val second = responses.pull()
          requests.sendNext(get)
          val (ok, body) = second.awaitResult(timeout).get
          ok.status shouldBe StatusCodes.OK
          ok.protocol shouldBe HttpProtocols.`HTTP/1.1`
          body shouldBe expectedBody

          requests.sendComplete()
          responses.pull().awaitResult(timeout) shouldBe None
        } finally responses.cancel()
      } finally binding.terminate(1.second.dilated).awaitResult(timeout)
    }

    "finish a 304 with a selected representation length without consuming the next response" in
    Utils.assertAllStagesStopped {
      val host = "127.0.0.1"
      val timeout = 5.seconds.dilated
      val metadata =
        "Date: Thu, 25 Aug 2011 09:10:29 GMT\r\n" +
        "ETag: \"edition-1\"\r\n" +
        "Vary: Accept-Encoding\r\n" +
        "Content-Location: /edition\r\n" +
        "Cache-Control: max-age=120\r\n" +
        "Expires: Thu, 25 Aug 2011 09:12:29 GMT\r\n"
      // The first reply has no payload. Its length describes the selected representation in the second reply.
      val notModifiedWire = ByteString("HTTP/1.1 304 Not Modified\r\nContent-Length: 15\r\n" + metadata + "\r\n")
      val okWire = ByteString("HTTP/1.1 200 OK\r\nContent-Length: 15\r\n" + metadata + "\r\ncurrent edition")

      val peer = Flow[ByteString]
        .via(Framing.delimiter(ByteString("\r\n\r\n"), 4096))
        .zipWithIndex
        .map { case (bytes, index) =>
          val lines = bytes.utf8String.linesIterator
          lines.next() shouldBe "GET /edition HTTP/1.1"
          val validators = lines.collect {
            case line if line.takeWhile(_ != ':').equalsIgnoreCase("If-None-Match") =>
              line.drop("If-None-Match:".length).trim
          }.toList
          index match {
            case 0L =>
              validators shouldBe List("\"edition-1\"")
              notModifiedWire
            case 1L =>
              validators shouldBe Nil
              okWire
            case _ => fail("Expected only two requests on this TCP connection")
          }
        }

      val expectedMetadata = List(
        "date" -> "Thu, 25 Aug 2011 09:10:29 GMT",
        "etag" -> "\"edition-1\"",
        "vary" -> "Accept-Encoding",
        "content-location" -> "/edition",
        "cache-control" -> "max-age=120",
        "expires" -> "Thu, 25 Aug 2011 09:12:29 GMT")
      def verifyMetadata(response: HttpResponse): Unit =
        expectedMetadata.foreach { case (name, value) =>
          withClue(s"$name on ${response.status}: ") {
            response.headers.filter(_.is(name)).map(_.value) shouldBe Seq(value)
          }
        }

      val binding = Tcp(system).bindAndHandle(peer, host, 0, idleTimeout = timeout).awaitResult(timeout)
      try {
        val (requests, responses) = Source.queue[HttpRequest](1)
          .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
          .mapAsync(1) { response =>
            response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map(data => (response, data))
          }
          .toMat(Sink.queue[(HttpResponse, ByteString)]())(Keep.both)
          .run()

        try {
          val request = HttpRequest(GET, "/edition")
          val validator = headers.`If-None-Match`(headers.ETag("edition-1").etag)
          requests.offer(request.addHeader(validator)) shouldBe QueueOfferResult.Enqueued
          val (notModified, emptyBody) = responses.pull().awaitResult(timeout).get
          notModified.status shouldBe StatusCodes.NotModified
          notModified.protocol shouldBe HttpProtocols.`HTTP/1.1`
          emptyBody shouldBe ByteString.empty
          verifyMetadata(notModified)

          // Demand the complete first entity before giving the socket peer a second request to answer.
          requests.offer(request) shouldBe QueueOfferResult.Enqueued
          val (ok, body) = responses.pull().awaitResult(timeout).get
          ok.status shouldBe StatusCodes.OK
          ok.protocol shouldBe HttpProtocols.`HTTP/1.1`
          body shouldBe ByteString("current edition")
          verifyMetadata(ok)

          requests.complete()
          responses.pull().awaitResult(timeout) shouldBe None
        } finally responses.cancel()
      } finally {
        val _ = binding.unbind().awaitResult(timeout)
      }
    }

    "preserve cache metadata and the entity on ordinary responses" in Utils.assertAllStagesStopped {
      val timeout = 3.seconds.dilated
      val expiresAt = DateTime(2030, 8, 25, 9, 12, 29)
      val freshness: List[HttpHeader] = List(
        headers.`Cache-Control`(headers.CacheDirectives.`max-age`(120)), headers.Expires(expiresAt))

      val handler = Flow[HttpRequest].map { request =>
        val responseHeaders = if (request.uri.path == Uri.Path("/cached")) Age(0L) :: freshness else freshness
        HttpResponse(headers = responseHeaders, entity = "current edition")
      }
      val server = Http().serverLayer().atop(TLSPlacebo()).reversed.join(handler)
      val client = Http().clientLayer(Host("example.com")).atop(TLSPlacebo())
      val requests = TestPublisher.probe[HttpRequest]()
      val responses = Source.fromPublisher(requests)
        .via(client.join(server))
        .mapAsync(1) { response =>
          response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map(data => (response, data))
        }
        .runWith(Sink.queue[(HttpResponse, ByteString)]())

      try {
        for ((uri, expectedAge) <- List("/cached" -> Some(0L), "/direct" -> None)) {
          val next = responses.pull()
          requests.sendNext(HttpRequest(GET, uri))
          val (response, body) = next.awaitResult(timeout).get
          response.protocol shouldBe HttpProtocols.`HTTP/1.1`
          response.status shouldBe StatusCodes.OK
          response.header[Age].map(_.deltaSeconds) shouldBe expectedAge
          response.headers.count(_.is("age")) shouldBe expectedAge.size
          response.header[headers.`Cache-Control`].map(_.directives) shouldBe
          Some(Seq(headers.CacheDirectives.`max-age`(120)))
          response.header[headers.Expires].map(_.date) shouldBe Some(expiresAt)
          body shouldBe ByteString("current edition")
        }

        requests.sendComplete()
        responses.pull().awaitResult(timeout) shouldBe None
      } finally responses.cancel()
    }

    "recognize cookie expiry month suffixes and retain raw invalid dates" in Utils.assertAllStagesStopped {
      val host = "127.0.0.1"
      val timeout = 5.seconds.dilated
      // Apache Ranger emitted this expiry date with the en_GB locale (RANGER-5836).
      val valid = "sid=prefs; Expires=Thu, 24-Sept-2026 20:48:10 GMT; Path=/docs; HttpOnly"
      val full = "full=valid; Expires=Wed, 13 March 2024 13:16:04 GMT"
      val abbreviated = "abbr=valid; Expires=Fri, 15 Mar 2024 08:12:45 GMT"
      val invalidExtended = "invalid=one; Expires=Sat, 31 FebruaryExtra 2024 10:20:30 GMT; Path=/docs; HttpOnly"
      val incomplete = "suffix=invalid; Expires=Tue, 12 MarchExtra 2024 10:20:30 GMT trailing; Path=/docs"
      val invalidCanonical = "invalid=two; Expires=Sat, 31 Feb 2024 10:20:30 GMT; Path=/docs; HttpOnly"
      val fields = List(valid, full, abbreviated, invalidExtended, incomplete, invalidCanonical)
      val binding = Http().newServerAt(host, 0)
        .bindSync(_ => HttpResponse(headers = fields.map(headers.RawHeader("Set-Cookie", _))))
        .awaitResult(timeout)
      try {
        val connection = Http().connectionTo(host).toPort(binding.localAddress.getPort)
        val defaults = ClientConnectionSettings(system)
        def receive(settings: ClientConnectionSettings): HttpResponse =
          Source.single(HttpRequest())
            .via(connection.withClientConnectionSettings(settings).http())
            .runWith(Sink.head)
            .awaitResult(timeout)

        val response = receive(defaults)
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        response.status shouldBe StatusCodes.OK
        val modeled = response.headers.collect { case h: headers.`Set-Cookie` => h }
        modeled.map(_.cookie) shouldBe List(
          headers.HttpCookie("sid", "prefs", expires = Some(DateTime(2026, 9, 24, 20, 48, 10)),
            path = Some("/docs"), httpOnly = true),
          headers.HttpCookie("full", "valid", expires = Some(DateTime(2024, 3, 13, 13, 16, 4))),
          headers.HttpCookie("abbr", "valid", expires = Some(DateTime(2024, 3, 15, 8, 12, 45))),
          headers.HttpCookie("suffix", "invalid", expires = Some(DateTime.MinValue)))
        modeled.head.value shouldBe "sid=prefs; Expires=Thu, 24 Sep 2026 20:48:10 GMT; Path=/docs; HttpOnly"
        response.headers.collect { case h: headers.RawHeader if h.is("set-cookie") => h.value } shouldBe
        List(invalidExtended, invalidCanonical)

        val raw = receive(defaults.withParserSettings(defaults.parserSettings.withModeledHeaderParsing(false)))
        raw.headers.collect { case h: headers.RawHeader if h.is("set-cookie") => h.value } shouldBe fields
      } finally {
        val _ = binding.terminate(1.second.dilated).awaitResult(timeout)
      }
    }

    "combine modeled Accept-Query fields while preserving raw lines over HTTP/1.1" in Utils.assertAllStagesStopped {
      val timeout = 5.seconds.dilated
      val host = "127.0.0.1"
      val advertised = List(
        headers.`Accept-Query`(MediaTypes.`text/xml`),
        Age(0),
        headers.`Accept-Query`(MediaTypes.`application/json`),
        headers.Trailer(Seq("ETag")))
      val terminal = LastChunk(trailer = List(headers.ETag(headers.EntityTag("reports-v1"))))
      val chunks = Source[ChunkStreamPart](List(Chunk("query ready"), terminal))
      val binding = Http().newServerAt(host, 0)
        .withSettings(ServerSettings(system).withEnableHttp2(false))
        .bindSync(_ =>
          HttpResponse(
            headers = advertised,
            entity = Chunked(ContentTypes.`text/plain(UTF-8)`, chunks)))
        .awaitResult(timeout)
      try {
        val defaultSettings = ClientConnectionSettings(system)
        val connection = Http().connectionTo(host).toPort(binding.localAddress.getPort)
        def receive(settings: ClientConnectionSettings): (HttpResponse, ByteString, Seq[HttpHeader]) =
          Source.single(HttpRequest(GET, "/reports"))
            .via(connection.withClientConnectionSettings(settings).http())
            .mapAsync(1) { response =>
              response.entity match {
                case chunked: Chunked =>
                  chunked.chunks.runWith(Sink.seq).map {
                    case Seq(data: Chunk, LastChunk("", trailers)) => (response, data.data, trailers)
                    case other                                     => fail(s"Expected a data chunk followed by a terminal chunk, got $other")
                  }
                case other => fail(s"Expected a chunked response entity, got $other")
              }
            }
            .runWith(Sink.head)
            .awaitResult(timeout)

        val (response, body, trailers) = receive(defaultSettings)
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        response.status shouldBe StatusCodes.OK
        val combinedValue = "text/xml, application/json"
        response.header[headers.`Accept-Query`].map(_.value) shouldBe Some(combinedValue)
        val modeledHeaders = response.headers[headers.`Accept-Query`]
        modeledHeaders.size shouldBe 1
        val formats = modeledHeaders.flatMap(_.mediaRanges).map(_.value)
        formats shouldBe List("text/xml", "application/json")
        val javaHeaders = response.getHeaders(classOf[pekko.http.javadsl.model.headers.AcceptQuery]).asScala
        javaHeaders.map(_.value()).toList shouldBe List(combinedValue)
        val relevantHeaders = response.headers
          .filter(h => h.is("accept-query") || h.is("age"))
          .map(h => h.lowercaseName -> h.value)
        relevantHeaders shouldBe List("accept-query" -> combinedValue, "age" -> "0")
        response.headers.exists(_.is("etag")) shouldBe false
        body shouldBe ByteString("query ready")
        trailers.map(h => h.lowercaseName -> h.value) shouldBe List("etag" -> "\"reports-v1\"")
        trailers.head shouldBe a[headers.ETag]

        val unmodeledParser = defaultSettings.parserSettings.withModeledHeaderParsing(false)
        val (unmodeled, unmodeledBody, unmodeledTrailers) =
          receive(defaultSettings.withParserSettings(unmodeledParser))
        unmodeled.protocol shouldBe HttpProtocols.`HTTP/1.1`
        unmodeled.status shouldBe StatusCodes.OK
        unmodeled.headers[headers.`Accept-Query`] shouldBe empty
        val rawValues = unmodeled.headers.filter(_.is("accept-query")).map {
          case h: headers.RawHeader => h.value
          case other                => fail(s"Expected a raw Accept-Query header, got $other")
        }
        rawValues shouldBe List("text/xml", "application/json")
        unmodeled.headers.exists(_.is("etag")) shouldBe false
        unmodeledBody shouldBe ByteString("query ready")
        unmodeledTrailers.map(h => h.lowercaseName -> h.value) shouldBe List("etag" -> "\"reports-v1\"")
      } finally {
        val _ = binding.terminate(1.second.dilated).awaitResult(timeout)
      }
    }

    "preserve Accept-Query trailers per line over HTTP/1.1" in Utils.assertAllStagesStopped {
      val timeout = 5.seconds.dilated
      val host = "127.0.0.1"
      def responding(trailerValue: String): HttpResponse = {
        val terminal = LastChunk(trailer = List(headers.RawHeader("Accept-Query", trailerValue)))
        val chunks = Source[ChunkStreamPart](List(Chunk("query ready"), terminal))
        HttpResponse(
          headers = List(headers.Trailer(Seq("Accept-Query"))),
          entity = Chunked(ContentTypes.`text/plain(UTF-8)`, chunks))
      }
      val binding = Http().newServerAt(host, 0)
        .withSettings(ServerSettings(system).withEnableHttp2(false))
        .bindSync { request =>
          request.uri.path.toString match {
            case "/valid"   => responding("text/xml")
            case "/invalid" => responding("text/xml;q=2")
            case _          => HttpResponse(StatusCodes.NotFound)
          }
        }
        .awaitResult(timeout)
      val connection = Http().connectionTo(host).toPort(binding.localAddress.getPort)
      def trailersOf(path: String): Seq[HttpHeader] =
        Source.single(HttpRequest(GET, path))
          .via(connection.http())
          .mapAsync(1) { response =>
            response.entity match {
              case chunked: Chunked =>
                chunked.chunks.runWith(Sink.seq).map {
                  case Seq(_: Chunk, LastChunk("", trailers)) => trailers
                  case other                                  => fail(s"Expected a data chunk followed by a terminal chunk, got $other")
                }
              case other => fail(s"Expected a chunked response entity, got $other")
            }
          }
          .runWith(Sink.head)
          .awaitResult(timeout)
      try {
        // A valid trailer value is modeled per line (legacy trailer handling, no combining).
        trailersOf("/valid") shouldBe Seq(headers.`Accept-Query`(MediaTypes.`text/xml`))
        // An invalid trailer value stays raw.
        trailersOf("/invalid").map(h => h.lowercaseName -> h.value) shouldBe
        Seq("accept-query" -> "text/xml;q=2")
      } finally {
        val _ = binding.terminate(1.second.dilated).awaitResult(timeout)
      }
    }

    "send server-wide OPTIONS and then GET over the same HTTP/1.1 connection" in Utils.assertAllStagesStopped {
      val host = "127.0.0.1"
      val timeout = 5.seconds.dilated
      val received = TestProbe()
      val binding = Http().newServerAt(host, 0)
        .withSettings(ServerSettings(system)
          .withEnableHttp2(false)
          .withRawRequestUriHeader(true)
          .withRemoteAddressAttribute(true))
        .bindSync { request =>
          received.ref ! request
          if (request.method == OPTIONS)
            HttpResponse(headers = List(headers.Allow(GET, OPTIONS)), entity = "server capabilities")
          else HttpResponse(entity = "current report")
        }
        .awaitResult(timeout)
      val port = binding.localAddress.getPort

      try {
        val ((requests, connection), responses) = Source.queue[HttpRequest](1)
          .viaMat(Http().connectionTo(host).toPort(port).http())(Keep.both)
          .mapAsync(1) { response =>
            response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map(data => (response, data))
          }
          .toMat(Sink.queue[(HttpResponse, ByteString)]())(Keep.both)
          .run()

        def exchange(request: HttpRequest): (HttpResponse, ByteString) = {
          requests.offer(request) shouldBe QueueOfferResult.Enqueued
          responses.pull().awaitResult(timeout).get
        }

        try {
          // RFC 9112 sections 3.2.4 and 3.3: emit the literal target; reconstruct an empty path and query.
          val (options, capabilities) = exchange(HttpRequest(OPTIONS, Uri("*")))
          val optionsRequest = received.expectMsgType[HttpRequest](timeout)
          val clientAddress = connection.awaitResult(timeout).localAddress
          clientAddress.getPort should be > 0
          val expectedRemote = Some(RemoteAddress.IP(clientAddress.getAddress, Some(clientAddress.getPort)))
          optionsRequest.attribute(AttributeKeys.remoteAddress) shouldBe expectedRemote
          optionsRequest.method shouldBe OPTIONS
          optionsRequest.uri.toString shouldBe s"http://$host:$port"
          optionsRequest.header[Host] shouldBe Some(Host(host, port))
          optionsRequest.header[headers.`Raw-Request-URI`].map(_.uri) shouldBe Some("*")
          options.status shouldBe StatusCodes.OK
          options.protocol shouldBe HttpProtocols.`HTTP/1.1`
          options.header[headers.Allow].map(_.methods.toSet) shouldBe Some(Set(GET, OPTIONS))
          capabilities shouldBe ByteString("server capabilities")

          val (ok, report) = exchange(HttpRequest(GET, "/report?view=full"))
          val getRequest = received.expectMsgType[HttpRequest](timeout)
          getRequest.attribute(AttributeKeys.remoteAddress) shouldBe expectedRemote
          getRequest.method shouldBe GET
          getRequest.uri.toString shouldBe s"http://$host:$port/report?view=full"
          getRequest.header[headers.`Raw-Request-URI`].map(_.uri) shouldBe Some("/report?view=full")
          ok.status shouldBe StatusCodes.OK
          ok.protocol shouldBe HttpProtocols.`HTTP/1.1`
          ok.header[headers.Allow] shouldBe None
          report shouldBe ByteString("current report")

          requests.complete()
          responses.pull().awaitResult(timeout) shouldBe None
        } finally responses.cancel()
      } finally {
        val _ = binding.terminate(1.second.dilated).awaitResult(timeout)
      }
    }

    "preserve request data chunk extensions over HTTP/1.1" in Utils.assertAllStagesStopped {
      val chunks: List[ChunkStreamPart] =
        List(Chunk(ByteString("first"), "label=sample;part=first"), Chunk("second"), LastChunk)
      val received = Promise[Seq[ChunkStreamPart]]()
      val host = "127.0.0.1"
      val binding = Http().newServerAt(host, 0).bind { request =>
        request.entity match {
          case entity: Chunked if request.protocol == HttpProtocols.`HTTP/1.1` =>
            entity.chunks.runWith(Sink.seq).map { parts =>
              received.success(parts)
              HttpResponse()
            }
          case _ => Future.failed(new IllegalStateException("Expected an HTTP/1.1 chunked request"))
        }
      }.futureValue

      try {
        val request =
          HttpRequest(POST, "/chunk-extensions",
            entity = Chunked(ContentTypes.`application/octet-stream`, Source(chunks)))
        val response = Source.single(request)
          .via(Http().outgoingConnection(host, binding.localAddress.getPort))
          .runWith(Sink.head).futureValue

        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        response.status shouldBe StatusCodes.OK
        received.future.futureValue shouldBe chunks
      } finally binding.terminate(3.seconds.dilated).futureValue
    }

    "preserve a quoted HTTP/1.1 request chunk extension before a declared trailer" in {
      val timeout = 5.seconds.dilated
      val received = Promise[(HttpRequest, Seq[ChunkStreamPart])]()
      val binding = Http().newServerAt("127.0.0.1", 0).bind { request =>
        request.entity match {
          case entity: Chunked =>
            entity.chunks.runWith(Sink.seq).map { parts =>
              received.success((request, parts))
              HttpResponse(StatusCodes.NoContent)
            }
          case _ => Future.failed(new IllegalStateException("Expected a chunked request"))
        }
      }.awaitResult(timeout)

      try {
        Using.resource(new Socket()) { socket =>
          socket.connect(binding.localAddress, timeout.toMillis.toInt)
          socket.setSoTimeout(timeout.toMillis.toInt)
          val wireRequest =
            "POST /chunk-extensions HTTP/1.1\r\n" +
            "Host: localhost\r\nTransfer-Encoding: chunked\r\nTrailer: upload-result\r\nConnection: close\r\n\r\n" +
            "5;label=\"spring; \\\"menu\\\"\";part=first\r\nfresh\r\n" +
            "0\r\nupload-result: complete\r\n\r\n"
          val output = socket.getOutputStream
          output.write(wireRequest.getBytes(US_ASCII))
          output.flush()

          // The server responds after consuming the complete entity, without a client write EOF.
          val statusLine = "HTTP/1.1 204 No Content\r\n"
          new String(socket.getInputStream.readNBytes(statusLine.length), US_ASCII) shouldBe statusLine
        }

        val (incoming, parts) = received.future.awaitResult(timeout)
        incoming.protocol shouldBe HttpProtocols.`HTTP/1.1`
        incoming.header[headers.Trailer].map(_.values) shouldBe Some(Seq("upload-result"))
        incoming.headers.exists(_.is("upload-result")) shouldBe false
        parts shouldBe List(
          Chunk(ByteString("fresh"), """label="spring; \"menu\"";part=first"""),
          LastChunk(trailer = List(headers.RawHeader("upload-result", "complete"))))
      } finally {
        val _ = binding.terminate(1.second.dilated).awaitResult(timeout)
      }
    }

    "round-trip an absolute Retry-After date on a 503 response" in Utils.assertAllStagesStopped {
      val timeout = 3.seconds.dilated
      val retryAfter = headers.`Retry-After`(DateTime(2026, 12, 10, 12, 34, 56))
      val handler = Flow[HttpRequest].map { _ =>
        HttpResponse(StatusCodes.ServiceUnavailable, headers = List(retryAfter), entity = "scheduled maintenance")
      }
      val server = Http().serverLayer().atop(TLSPlacebo()).reversed.join(handler)
      val client = Http().clientLayer(Host("example.com")).atop(TLSPlacebo())
      val rendered = new AtomicReference[ByteString](ByteString.empty)
      val observeResponseBytes = Flow[ByteString].map { bytes =>
        val _ = rendered.getAndUpdate(previous => previous ++ bytes)
        bytes
      }

      val transport = BidiFlow.fromFlows(Flow[ByteString], observeResponseBytes)
      val requests = TestPublisher.probe[HttpRequest]()
      val responses = Source.fromPublisher(requests)
        .via(client.atop(transport).join(server))
        .mapAsync(1) { response =>
          response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map(body => (response, body))
        }
        .runWith(Sink.queue[(HttpResponse, ByteString)]())

      try {
        val next = responses.pull()
        requests.sendNext(HttpRequest(uri = "/service"))
        val (response, body) = next.awaitResult(timeout).get

        rendered.get().utf8String should include("\r\nRetry-After: Thu, 10 Dec 2026 12:34:56 GMT\r\n")
        response.status shouldBe StatusCodes.ServiceUnavailable
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        val date = response.header[headers.`Retry-After`].map(_.delaySecondsOrDateTime).collect {
          case headers.RetryAfterDateTime(at) => (at.year, at.month, at.day, at.hour, at.minute, at.second)
        }
        date shouldBe Some((2026, 12, 10, 12, 34, 56))
        body.utf8String shouldBe "scheduled maintenance"

        requests.sendComplete()
        responses.pull().awaitResult(timeout) shouldBe None
      } finally responses.cancel()
    }

    "preserve the order of repeated list-valued fields in an HTTP/1.1 POST" in Utils.assertAllStagesStopped {
      // X-Menu-Selection is an application list field (#token); its values are processed in order.
      val body = ByteString("spring menu")
      val request = HttpRequest(
        POST,
        "/menu",
        List(
          headers.RawHeader("X-Menu-Selection", "starter"),
          headers.RawHeader("X-Menu-Note", "seasonal"),
          headers.RawHeader("X-Menu-Selection", "dessert")),
        entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, body))
      val received = Promise[(HttpProtocol, Seq[String], Option[Long], ByteString)]()
      val host = "127.0.0.1"
      val timeout = 3.seconds.dilated
      val binding = Http().newServerAt(host, 0).bind { incoming =>
        val selections = incoming.headers.iterator
          .filter(_.is("x-menu-selection"))
          .flatMap(_.value.split(",").iterator.map(_.trim))
          .toList
        incoming.entity.toStrict(timeout).map { entity =>
          received.success((incoming.protocol, selections, incoming.entity.contentLengthOption, entity.data))
          HttpResponse()
        }
      }.awaitResult(timeout)
      try {
        val response = Source.single(request)
          .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
          .runWith(Sink.head)
        response.awaitResult(timeout).status shouldBe StatusCodes.OK
        val (protocol, selections, length, data) = received.future.awaitResult(timeout)
        protocol shouldBe HttpProtocols.`HTTP/1.1`
        selections shouldBe List("starter", "dessert")
        length shouldBe Some(body.size.toLong)
        data shouldBe body
      } finally binding.terminate(1.second.dilated).awaitResult(timeout)
    }

    "keep registered custom methods that differ only by case distinct" in Utils.assertAllStagesStopped {
      val methodNames = List("BOLT", "Bolt")
      val methods = methodNames.map(name =>
        HttpMethod.custom(
          name, safe = true, idempotent = true, requestEntityAcceptance = RequestEntityAcceptance.Disallowed,
          contentLengthAllowed = true))
      val host = "127.0.0.1"
      val timeout = 3.seconds.dilated
      val parserSettings = ParserSettings.forServer(system).withCustomMethods(methods: _*)
      val settings = ServerSettings(system).withParserSettings(parserSettings)
      val binding = Http().newServerAt(host, 0).withSettings(settings).bind { request =>
        request.discardEntityBytes().future.map(_ => HttpResponse(entity = request.method.value))
      }.awaitResult(timeout)

      try {
        val received = Source(methods)
          .map(method => HttpRequest(method = method, uri = "/method", protocol = HttpProtocols.`HTTP/1.1`))
          .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
          .mapAsync(1) { response =>
            response.entity.toStrict(timeout).map { entity =>
              (response.status, response.protocol, entity.data.utf8String)
            }
          }
          .runWith(Sink.seq)

        received.awaitResult(timeout) shouldEqual methodNames.map { name =>
          (StatusCodes.OK, HttpProtocols.`HTTP/1.1`, name)
        }
      } finally binding.terminate(1.second.dilated).awaitResult(timeout)
    }

    "preserve application-selected Accept-Ranges advice over HTTP/1.1" in Utils.assertAllStagesStopped {
      val timeout = 3.seconds.dilated
      val advice = Map(
        Uri.Path("/bytes") -> headers.`Accept-Ranges`(headers.RangeUnits.Bytes),
        Uri.Path("/none") -> headers.`Accept-Ranges`())

      val handler = Flow[HttpRequest].map { request =>
        HttpResponse(headers = advice.get(request.uri.path).toList, entity = "Report ready")
      }
      val server = Http().serverLayer().atop(TLSPlacebo()).reversed.join(handler)
      val client = Http().clientLayer(Host("example.com")).atop(TLSPlacebo())
      val requests = TestPublisher.probe[HttpRequest]()
      val responses = Source.fromPublisher(requests)
        .via(client.join(server))
        .mapAsync(1) { response =>
          response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map(data => (response, data))
        }
        .runWith(Sink.queue[(HttpResponse, ByteString)]())

      try {
        for ((uri, expected) <- List("/bytes" -> Some("bytes"), "/none" -> Some("none"), "/omitted" -> None)) {
          val next = responses.pull()
          requests.sendNext(HttpRequest(GET, uri))
          val (response, body) = next.awaitResult(timeout).get
          response.protocol shouldBe HttpProtocols.`HTTP/1.1`
          response.status shouldBe StatusCodes.OK
          response.header[headers.`Accept-Ranges`].map(_.value) shouldBe expected
          response.headers.filter(_.is("accept-ranges")).map(_.value) shouldBe expected.toList
          body shouldBe ByteString("Report ready")
        }

        requests.sendComplete()
        responses.pull().awaitResult(timeout) shouldBe None
      } finally responses.cancel()
    }

    "preserve GET response bodies on a connection reused for HEAD" in Utils.assertAllStagesStopped {
      val host = "127.0.0.1"
      val timeout = 3.seconds.dilated
      val settings = ServerSettings(system).withTransparentHeadRequests(true)
      val before = "welcome"
      val pending = "queued"
      val after = "new result"
      val representations = Map(
        "/before" -> HttpResponse(entity = before),
        "/progress" -> HttpResponse(StatusCodes.Accepted, entity = pending),
        "/after" -> HttpResponse(entity = after))
      val binding = Http().newServerAt(host, 0).withSettings(settings)
        .bindSync(request => representations(request.uri.path.toString)).awaitResult(timeout)
      try {
        val requests = List(HttpRequest(GET, "/before"), HttpRequest(HEAD, "/progress"), HttpRequest(GET, "/after"))
        val received = Source(requests)
          .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
          .mapAsync(1) { response =>
            response.protocol shouldBe HttpProtocols.`HTTP/1.1`
            response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map { body =>
              (response.status, response.entity.contentLengthOption, body.utf8String)
            }
          }
          .runWith(Sink.seq)

        received.awaitResult(timeout) shouldEqual Seq(
          (StatusCodes.OK, Some(before.length.toLong), before),
          (StatusCodes.Accepted, Some(pending.length.toLong), ""),
          (StatusCodes.OK, Some(after.length.toLong), after))
      } finally binding.terminate(1.second.dilated).awaitResult(timeout)
    }

    "preserve pre-encoded GET metadata on HEAD without sending a body" in Utils.assertAllStagesStopped {
      val host = "127.0.0.1"
      val timeout = 3.seconds.dilated
      // A fixed gzip member containing "hello"; the test treats its bytes as opaque.
      val encoded = ByteString(java.util.Base64.getDecoder.decode("H4sIAAAAAAAA/wEFAPr/aGVsbG+GphA2BQAAAA=="))
      val representation = HttpResponse(
        headers = List(headers.RawHeader("Content-Encoding", "gzip")),
        entity = Default(ContentTypes.`text/plain(UTF-8)`, encoded.length.toLong, Source.single(encoded)))
      val binding = Http().newServerAt(host, 0).bindSync(_ => representation).awaitResult(timeout)
      try {
        val requests = List(HttpRequest(HEAD, "/encoded"), HttpRequest(GET, "/encoded"))
        val received = Source(requests)
          .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
          .mapAsync(1) { response =>
            response.status shouldBe StatusCodes.OK
            response.protocol shouldBe HttpProtocols.`HTTP/1.1`
            response.header[headers.`Content-Encoding`].map(_.value) shouldBe Some("gzip")
            response.entity.contentLengthOption shouldBe Some(28L)
            response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _)
          }
          .runWith(Sink.seq)

        received.awaitResult(timeout) shouldEqual Seq(ByteString.empty, encoded)
      } finally binding.terminate(1.second.dilated).awaitResult(timeout)
    }

    def checkLinkType(
        value: String,
        expectedKeys: Seq[String],
        expectedMediaParams: Map[String, String],
        expectedExtensions: Seq[(String, Option[String])],
        expectedType: (String, String) = ("text", "css")): Unit = Utils.assertAllStagesStopped {
      val host = "127.0.0.1"
      val timeout = 3.seconds.dilated
      val link = headers.RawHeader("Link", value)
      val binding = Http().newServerAt(host, 0).bindSync(_ => HttpResponse(headers = List(link))).awaitResult(timeout)
      try {
        val received = Source.single(HttpRequest(uri = "/"))
          .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
          .mapAsync(1) { response =>
            response.status shouldBe StatusCodes.OK
            response.protocol shouldBe HttpProtocols.`HTTP/1.1`
            val modeled = response.header[headers.Link].getOrElse(fail("Expected a modeled Link header"))
            modeled.values.map(_.uri.path.toString) shouldBe Seq("/site.css")
            val params = modeled.values.head.params
            params.map(_.key) shouldBe expectedKeys
            params.head.value shouldBe "preload"
            params.collect {
              case headers.LinkParams.`type`(mediaType) => (mediaType.mainType, mediaType.subType, mediaType.params)
            } shouldBe Seq((expectedType._1, expectedType._2, expectedMediaParams))
            params.collect {
              case extension: headers.LinkParams.Extension => extension.key -> extension.valueOption
            } shouldBe expectedExtensions
            response.entity.dataBytes.runWith(Sink.ignore)
          }
          .runWith(Sink.head)
        received.awaitResult(timeout)
      } finally binding.terminate(1.second.dilated).awaitResult(timeout)
    }

    "parse the quoted Link type and its following extension over HTTP/1.1 TCP" in {
      checkLinkType("""</site.css>; rel=preload; type="text/css"; as=style""",
        Seq("rel", "type", "as"), Map.empty, Seq("as" -> Some("style")))
    }

    "parse a quoted MIME boundary before a Link extension over HTTP/1.1 TCP" in {
      checkLinkType("""</site.css>; rel=preload; type="multipart/mixed; boundary=\"spring fair\""; as=fetch""",
        Seq("rel", "type", "as"), Map("boundary" -> "spring fair"), Seq("as" -> Some("fetch")), ("multipart", "mixed"))
    }

    "preserve the legacy unquoted Link type interpretation over HTTP/1.1 TCP" in {
      checkLinkType("</site.css>; rel=preload; type=text/css; as=style",
        Seq("rel", "type"), Map("as" -> "style"), Seq.empty)
    }

    "receive a declared ETag only after the streamed HTTP/1.1 response body" in Utils.assertAllStagesStopped {
      val body = ByteString("report")
      val etag = headers.ETag(headers.EntityTag("report-v1"))
      val terminal = LastChunk(trailer = List(etag))
      val releaseTrailer = Promise[LastChunk]()
      val response = HttpResponse(
        headers = List(headers.Trailer(Seq("ETag"))),
        entity = Chunked(ContentTypes.`application/octet-stream`,
          Source.single(Chunk(body))
            .concat(Source.future(releaseTrailer.future))))
      val host = "127.0.0.1"
      val timeout = 3.seconds.dilated
      val binding = Http().newServerAt(host, 0).bindSync(_ => response).awaitResult(timeout)
      try {
        val received = Source.single(HttpRequest(uri = "/report"))
          .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
          .mapAsync(1) { result =>
            result.status shouldBe StatusCodes.OK
            result.protocol shouldBe HttpProtocols.`HTTP/1.1`
            result.header[headers.Trailer].map(_.values) shouldBe Some(Seq("ETag"))
            result.headers.exists(_.is("etag")) shouldBe false
            result.entity match {
              case chunked: Chunked =>
                val parts = chunked.chunks.runWith(Sink.queue())
                val observed = for {
                  first <- parts.pull()
                  _ = first shouldBe Some(Chunk(body))
                  _ = releaseTrailer.success(terminal)
                  last <- parts.pull()
                  _ = last shouldBe Some(terminal)
                  end <- parts.pull()
                } yield end shouldBe None
                observed.andThen { case _ => parts.cancel() }
              case other => fail(s"Expected a chunked response entity, got $other")
            }
          }
          .runWith(Sink.head)
        received.awaitResult(timeout)
      } finally {
        val _ = releaseTrailer.trySuccess(terminal)
        binding.terminate(1.second.dilated).awaitResult(timeout)
      }
    }

    "preserve a declared trailer in an HTTP/1.1 response without body data" in Utils.assertAllStagesStopped {
      // This application test field permits a report result in the trailer section.
      val terminal = LastChunk(trailer = List(headers.RawHeader("X-Report-Result", "ready")))
      val response = HttpResponse(
        headers = List(headers.Trailer(Seq("X-Report-Result"))),
        entity = Chunked(ContentTypes.`application/octet-stream`, Source.single(terminal)))
      val host = "127.0.0.1"
      val timeout = 3.seconds.dilated
      val binding = Http().newServerAt(host, 0).bindSync(_ => response).awaitResult(timeout)
      try {
        val received = Source.single(HttpRequest(uri = "/report"))
          .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
          .mapAsync(1) { result =>
            result.status shouldBe StatusCodes.OK
            result.protocol shouldBe HttpProtocols.`HTTP/1.1`
            result.entity match {
              case chunked: Chunked => chunked.chunks.runWith(Sink.seq)
              case other            => fail(s"Expected a chunked response entity, got $other")
            }
          }
          .runWith(Sink.head)
        received.awaitResult(timeout) shouldEqual Seq(terminal)
      } finally binding.terminate(1.second.dilated).awaitResult(timeout)
    }
  }
}
// Runs the same tests but with http2 enabled which makes sure the alternative server pipeline from Http2.scala
// is tested as well.
class ClientServerHttp2EnabledSpec extends ClientServerSpecBase(http2 = true)

abstract class ClientServerSpecBase(http2: Boolean) extends PekkoSpecWithMaterializer(
      s"""
     pekko.http.server.enable-http2 = $http2
     pekko.http.server.request-timeout = infinite
     pekko.http.server.log-unencrypted-network-bytes = 200
     pekko.http.client.log-unencrypted-network-bytes = 200
  """) with ScalaFutures {
  import system.dispatcher

  val testConf2: Config =
    ConfigFactory.parseString("pekko.stream.materializer.subscription-timeout.timeout = 1 s")
      .withFallback(system.settings.config)
  val system2 = ActorSystem(getClass.getSimpleName, testConf2)
  val materializer2 = SystemMaterializer(system2).materializer

  "The low-level HTTP infrastructure" should {

    "properly bind a server" in {
      val probe = TestSubscriber.manualProbe[Http.IncomingConnection]()
      val binding = Http().newServerAt("127.0.0.1", 0).connectionSource().to(Sink.fromSubscriber(probe)).run()
      val sub = probe.expectSubscription() // if we get it we are bound
      Await.result(binding, 1.second.dilated).unbind()
      sub.cancel()
    }

    "properly bind a server with a default port set via settings" in {
      val probe = TestSubscriber.manualProbe[Http.IncomingConnection]()
      // not really testing anything here, problem is that it is hard to find an unused port otherwise
      val settings = ServerSettings(system).withDefaultHttpPort(0)
      val bindingF =
        Http().newServerAt("0.0.0.0", 0).withSettings(settings).connectionSource().to(Sink.fromSubscriber(probe)).run()
      val sub = probe.expectSubscription() // if we get it we are bound
      val binding = Await.result(bindingF, 1.second.dilated)
      // though, that wouldn't probably happen because binding ports < 1024 is restricted in most environments
      binding.localAddress.getPort should not be 80
      binding.unbind()
      sub.cancel()
    }

    "report failure if bind fails" in EventFilter[BindException](occurrences = 2).intercept {
      val port = 1025 // non-root users typically can't bind to port numbers below 1024
      val binding = Http().newServerAt("localhost", port).connectionSource()
      val probe1 = TestSubscriber.manualProbe[Http.IncomingConnection]()
      // Bind succeeded, we have a local address
      val b1 = Await.result(binding.to(Sink.fromSubscriber(probe1)).run(), 3.seconds.dilated)
      probe1.expectSubscription()

      val probe2 = TestSubscriber.manualProbe[Http.IncomingConnection]()
      an[BindFailedException] shouldBe thrownBy {
        Await.result(binding.to(Sink.fromSubscriber(probe2)).run(), 3.seconds.dilated)
      }
      probe2.expectSubscriptionAndError()

      val probe3 = TestSubscriber.manualProbe[Http.IncomingConnection]()
      an[BindFailedException] shouldBe thrownBy {
        Await.result(binding.to(Sink.fromSubscriber(probe3)).run(), 3.seconds.dilated)
      }
      probe3.expectSubscriptionAndError()

      // Now unbind the first
      Await.result(b1.unbind(), 1.second.dilated)
      probe1.expectComplete()

      if (!pekko.util.Helpers.isWindows) {
        val probe4 = TestSubscriber.manualProbe[Http.IncomingConnection]()
        // Bind succeeded, we have a local address
        val b2 = Await.result(binding.to(Sink.fromSubscriber(probe4)).run(), 3.seconds.dilated)
        probe4.expectSubscription()

        // clean up
        Await.result(b2.unbind(), 1.second.dilated)
      }
    }

    "properly terminate client when server is not running" in Utils.assertAllStagesStopped {
      for (i <- 1 to 10)
        withClue(s"iterator $i: ") {
          Source.single(HttpRequest(HttpMethods.POST, "/test", List.empty,
            HttpEntity(MediaTypes.`text/plain`.withCharset(HttpCharsets.`UTF-8`), "buh")))
            .via(Http(actorSystem).connectionTo("localhost").toPort(7777).http())
            .runWith(Sink.head)
            .failed
            .futureValue shouldBe a[StreamTcpException]
        }
    }

    "run with bindSync" in {
      val binding = Http().newServerAt("localhost", 0).bindSync(_ => HttpResponse())
      val b1 = Await.result(binding, 3.seconds.dilated)

      val (_, f) = Http().connectionTo("localhost").toPort(b1.localAddress.getPort).http()
        .runWith(Source.single(HttpRequest(uri = "/abc")), Sink.head)

      Await.result(f, 1.second.dilated)
      Await.result(b1.unbind(), 1.second.dilated)
    }

    "reuse an HTTP/1.1 connection after a 204 response" in Utils.assertAllStagesStopped {
      val host = "127.0.0.1"
      val timeout = 3.seconds.dilated
      val body = "next response"
      val binding = Http().newServerAt(host, 0).bindSync { request =>
        request.uri.path.toString match {
          case "/empty" => HttpResponse(StatusCodes.NoContent)
          case "/next"  => HttpResponse(entity = body)
          case _        => HttpResponse(StatusCodes.NotFound)
        }
      }.awaitResult(timeout)
      try {
        val nextRequest = Promise[HttpRequest]()
        val responses = Source.single(HttpRequest(GET, "/empty"))
          .concat(Source.future(nextRequest.future))
          .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
          .zipWithIndex
          .mapAsync(1) {
            case (response, index) =>
              response.entity.toStrict(timeout).map { entity =>
                if (index == 0L) nextRequest.success(HttpRequest(GET, "/next"))
                (response.protocol, response.status, entity.data)
              }
          }
          .runWith(Sink.seq)

        responses.awaitResult(timeout) shouldEqual Seq(
          (HttpProtocols.`HTTP/1.1`, StatusCodes.NoContent, ByteString.empty),
          (HttpProtocols.`HTTP/1.1`, StatusCodes.OK, ByteString(body)))
      } finally binding.terminate(1.second.dilated).awaitResult(timeout)
    }

    "prevent more than the configured number of max-connections with bind" in {
      val settings = ServerSettings(system).withMaxConnections(1)

      val receivedSlow = Promise[Long]()
      val receivedFast = Promise[Long]()

      def handle(req: HttpRequest): Future[HttpResponse] = {
        req.uri.path.toString match {
          case "/slow" =>
            receivedSlow.complete(Success(System.nanoTime()))
            pekko.pattern.after(1.seconds.dilated, system.scheduler)(Future.successful(HttpResponse()))
          case "/fast" =>
            receivedFast.complete(Success(System.nanoTime()))
            Future.successful(HttpResponse())
        }
      }

      val binding = Http().newServerAt("localhost", 0).withSettings(settings).bind(handle)
      val b1 = Await.result(binding, 3.seconds.dilated)

      def runRequest(uri: Uri): Unit =
        Http().connectionTo("localhost").toPort(b1.localAddress.getPort).http()
          .runWith(Source.single(HttpRequest(uri = uri)), Sink.head)

      runRequest("/slow")

      // wait until first request was received (but not yet answered)
      val slowTime = Await.result(receivedSlow.future, 2.second.dilated)

      // should be blocked by the slow connection still being open
      runRequest("/fast")

      val fastTime = Await.result(receivedFast.future, 2.second.dilated)
      val diff = fastTime - slowTime
      diff should be > 1000000000L // the diff must be at least the time to complete the first request and to close the first connection

      Await.result(b1.unbind(), 1.second.dilated)
    }

    "timeouts" should {
      def bindServer(hostname: String, port: Int, serverIdleTimeout: FiniteDuration): (Promise[Long], ServerBinding) = {
        val s = ServerSettings(system)
        val settings = s.withTimeouts(s.timeouts.withIdleTimeout(serverIdleTimeout))

        val receivedRequest = Promise[Long]()

        def handle(req: HttpRequest): Future[HttpResponse] = {
          receivedRequest.complete(Success(System.nanoTime()))
          Promise().future // never complete the request with a response; we're waiting for the timeout to happen, nothing else
        }

        val binding = Http().newServerAt(hostname, port).withSettings(settings).bind(handle)
        val b1 = Await.result(binding, 3.seconds.dilated)
        (receivedRequest, b1)
      }

      "support server timeouts" should {
        "close connection with idle client after idleTimeout" in {
          val serverIdleTimeout = 300.millis
          val (receivedRequest: Promise[Long], b1: ServerBinding) = bindServer("localhost", 0, serverIdleTimeout)

          try {
            def runIdleRequest(uri: Uri): Future[HttpResponse] = {
              val itNeverEnds = Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, Source.maybe[ByteString])
              Http().outgoingConnection("localhost", b1.localAddress.getPort)
                .runWith(Source.single(HttpRequest(PUT, uri, entity = itNeverEnds)), Sink.head)
                ._2
            }

            val clientsResponseFuture = runIdleRequest("/")

            // await for the server to get the request
            val serverReceivedRequestAtNanos = Await.result(receivedRequest.future, 2.seconds.dilated)

            // waiting for the timeout to happen on the client
            intercept[StreamTcpException] {
              Await.result(clientsResponseFuture, 2.second.dilated)
            }

            (System.nanoTime() - serverReceivedRequestAtNanos).millis should be >= serverIdleTimeout
          } finally Await.result(b1.unbind(), 1.second.dilated)
        }
      }

      "support client timeouts" should {
        "close connection with idle server after idleTimeout (using connection level client API)" in {
          val serverIdleTimeout = 10.seconds.dilated

          val clientIdleTimeout = 345.millis.dilated
          val clientSettings = ClientConnectionSettings(system).withIdleTimeout(clientIdleTimeout)

          val (receivedRequest: Promise[Long], binding: ServerBinding) =
            bindServer("localhost", port = 0, serverIdleTimeout)

          try {
            def runRequest(uri: Uri): Future[HttpResponse] = {
              val itNeverSends = Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, Source.maybe[ByteString])
              Http().outgoingConnection(binding.localAddress.getHostName, binding.localAddress.getPort,
                settings = clientSettings)
                .runWith(Source.single(HttpRequest(POST, uri, entity = itNeverSends)), Sink.head)
                ._2
            }

            val clientSentRequestAtNanos = System.nanoTime()
            val clientsResponseFuture = runRequest("/")

            // await for the server to get the request
            val serverReceivedRequestAtNanos = Await.result(receivedRequest.future, 2.seconds.dilated)

            // waiting for the timeout to happen on the client
            intercept[TimeoutException] {
              Await.result(clientsResponseFuture, 2.second.dilated)
            }
            val clientSawTimeoutAtNanos = System.nanoTime()
            (clientSawTimeoutAtNanos - clientSentRequestAtNanos).nanos should be >= clientIdleTimeout
            (clientSawTimeoutAtNanos - serverReceivedRequestAtNanos).nanos should be < serverIdleTimeout
          } finally Await.result(binding.unbind(), 1.second.dilated)
        }

        "close connection with idle server after idleTimeout (using pool level client API)" in {
          val serverTimeout = 10.seconds.dilated

          val cs = ConnectionPoolSettings(system)
          val clientTimeout = 345.millis.dilated
          val clientPoolSettings = cs.withIdleTimeout(clientTimeout)

          val (receivedRequest: Promise[Long], b1: ServerBinding) = bindServer("localhost", 0, serverTimeout)

          try {
            val pool = Http().cachedHostConnectionPool[Int]("localhost", b1.localAddress.getPort, clientPoolSettings)

            def runRequest(uri: Uri): Future[(Try[HttpResponse], Int)] = {
              val itNeverSends = Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, Source.maybe[ByteString])
              Source.single(HttpRequest(POST, uri, entity = itNeverSends) -> 1)
                .via(pool)
                .runWith(Sink.head)
            }

            val clientsResponseFuture = runRequest("/")

            // await for the server to get the request
            val serverReceivedRequestAtNanos = Await.result(receivedRequest.future, 2.seconds.dilated)

            // waiting for the timeout to happen on the client
            intercept[TimeoutException] {
              Await.result(clientsResponseFuture, 2.second.dilated)
            }
            val actualTimeout = System.nanoTime() - serverReceivedRequestAtNanos
            actualTimeout.nanos should be >= clientTimeout
            actualTimeout.nanos should be < serverTimeout
          } finally Await.result(b1.unbind(), 1.second.dilated)
        }

        "close connection with idle server after idleTimeout (using request level client API)" in {
          val serverTimeout = 10.seconds.dilated

          val cs = ConnectionPoolSettings(system)
          val clientTimeout = 345.millis.dilated
          val clientPoolSettings = cs.withIdleTimeout(clientTimeout)

          val (receivedRequest: Promise[Long], b1: ServerBinding) = bindServer("localhost", 0, serverTimeout)

          try {
            def runRequest(uri: Uri): Future[HttpResponse] = {
              val itNeverSends = Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, Source.maybe[ByteString])
              Http().singleRequest(HttpRequest(POST, uri, entity = itNeverSends), settings = clientPoolSettings)
            }

            val clientsResponseFuture = runRequest(s"http://localhost:${b1.localAddress.getPort}/")

            // await for the server to get the request
            val serverReceivedRequestAtNanos = Await.result(receivedRequest.future, 2.seconds.dilated)

            // waiting for the timeout to happen on the client
            intercept[TimeoutException] {
              Await.result(clientsResponseFuture, 3.second.dilated)
            }
            val actualTimeout = System.nanoTime() - serverReceivedRequestAtNanos
            actualTimeout.nanos should be >= clientTimeout
            actualTimeout.nanos should be < serverTimeout
          } finally Await.result(b1.unbind(), 1.second.dilated)
        }

        "avoid client vs. server race-condition for persistent connections with keep-alive-timeout" in
        Utils.assertAllStagesStopped {
          def handler(request: HttpRequest): Future[HttpResponse] = Future.successful(HttpResponse())
          val serverSettings = ServerSettings(system).mapTimeouts(_.withIdleTimeout(300.millis))
          val binding = Http().newServerAt("127.0.0.1", 0).withSettings(serverSettings).bind(handler).futureValue
          val uri = "http://" + binding.localAddress.getHostString + ":" + binding.localAddress.getPort

          val clientSettings = ConnectionPoolSettings(system)
            .withUpdatedConnectionSettings(
              _.withTransport(new ClientTransport {
                override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
                    implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] =
                  Flow[ByteString]
                    .delay(200.millis, OverflowStrategy.backpressure) // delay request sending enough to make race-condition more likely
                    .viaMat(ClientTransport.TCP.connectTo(host, port, settings))(Keep.right)
              }))

          def runRequest(clientSettings: ConnectionPoolSettings): Future[HttpResponse] =
            Http().singleRequest(HttpRequest(method = POST, uri = uri), settings = clientSettings)

          def runTest(clientSettings: ConnectionPoolSettings): Future[HttpResponse] = {
            // send first request
            runRequest(clientSettings).awaitResult(1.second)

            // delay so that next request is sent before idle-timeout of 300 millis
            // but will arrive only 200 millis later, which is after the idle-timeout
            Thread.sleep(200)

            // send second request, should run into server-side idle-timeout
            runRequest(clientSettings)
          }

          val ex = Try(runTest(clientSettings).awaitResult(1.second)).failed.get
          ex.getCause.getMessage.contains("connection closed") shouldBe true

          val clientSettings2 = clientSettings.withKeepAliveTimeout(100.millis) // < 300 millis server idle timeout
          // same test on new pool with keep-alive-timeout which should succeed
          runTest(clientSettings2).awaitResult(1.second)

          binding.unbind().awaitResult(1.second)
          Http().shutdownAllConnectionPools().awaitResult(1.second)
        }
      }
    }

    "log materialization errors in `bindFlow`".which {
      "are triggered in `mapMaterialized`" in Utils.assertAllStagesStopped {
        // FIXME racy feature, needs https://github.com/akka/akka/issues/17849 to be fixed
        pending
        val flow = Flow[HttpRequest].map(_ => HttpResponse()).mapMaterializedValue(_ => sys.error("BOOM"))
        val binding = Http(system2).newServerAt("localhost", 0).bindFlow(flow)
        val b1 = Await.result(binding, 1.seconds.dilated)

        EventFilter[RuntimeException](message = "BOOM", occurrences = 1).intercept {
          val (_, responseFuture) =
            Http(system2).outgoingConnection("localhost", b1.localAddress.getPort).runWith(Source.single(HttpRequest()),
              Sink.head)(materializer2)
          try Await.result(responseFuture, 5.seconds.dilated).status should ===(StatusCodes.InternalServerError)
          catch {
            case _: StreamTcpException =>
            // Also fine, depends on the race between abort and 500, caused by materialization panic which
            // tries to tear down everything, but the order is nondeterministic
          }
        }(system2)
        Await.result(b1.unbind(), 1.second.dilated)
      }(materializer2)

      "stop stages on failure" in Utils.assertAllStagesStopped {
        val stageCounter = new AtomicLong(0)
        val stage: GraphStage[FlowShape[HttpRequest, HttpResponse]] =
          new GraphStage[FlowShape[HttpRequest, HttpResponse]] {
            val in = Inlet[HttpRequest]("request.in")
            val out = Outlet[HttpResponse]("response.out")

            override def shape: FlowShape[HttpRequest, HttpResponse] = FlowShape.of(in, out)

            override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
              new GraphStageLogic(shape) with InHandler with OutHandler {
                override def preStart(): Unit = stageCounter.incrementAndGet()
                override def postStop(): Unit = stageCounter.decrementAndGet()
                override def onPush(): Unit = push(out, HttpResponse(entity = stageCounter.get().toString))
                override def onPull(): Unit = pull(in)

                setHandlers(in, out, this)
              }
          }

        val hostname = "127.0.0.1"
        val bind = Await.result(Http().newServerAt("127.0.0.1", 0).bindFlow(Flow.fromGraph(stage)), 1.seconds.dilated)
        val port = bind.localAddress.getPort

        def performFaultyRequest() = {
          val socket = new Socket(hostname, port)
          val os = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream, "UTF8"))

          os.write("YOLO")
          os.close()

          socket.close()
        }

        def performValidRequest() =
          Http().outgoingConnection(hostname, port).runWith(Source.single(HttpRequest()), Sink.ignore)

        def assertCounters(stage: Int) =
          eventually(timeout(3.second.dilated)) {
            stageCounter.get shouldEqual stage
          }

        performValidRequest()
        assertCounters(0)

        EventFilter.warning(pattern = "Illegal HTTP message start", occurrences = 1).intercept {
          performFaultyRequest()
          assertCounters(0)
        }

        performValidRequest()
        assertCounters(0)

        Await.result(bind.unbind(), 1.second.dilated)
      }(materializer2)
    }

    "properly complete a simple request/response cycle" in Utils.assertAllStagesStopped {
      new TestSetup {
        val (clientOut, clientIn) = openNewClientConnection()
        val (serverIn, serverOut) = acceptConnection()

        val clientOutSub = clientOut.expectSubscription()
        clientOutSub.expectRequest()
        clientOutSub.sendNext(HttpRequest(uri = "/abc"))

        val serverInSub = serverIn.expectSubscription()
        serverInSub.request(1)
        serverIn.expectNext().uri shouldEqual Uri(s"http://$hostname:$port/abc")

        val serverOutSub = serverOut.expectSubscription()
        serverOutSub.expectRequest()
        serverOutSub.sendNext(HttpResponse(entity = "yeah"))

        val clientInSub = clientIn.expectSubscription()
        clientInSub.request(1)
        val response = clientIn.expectNext()
        toStrict(response.entity) shouldEqual HttpEntity("yeah")

        clientOutSub.sendComplete()
        serverIn.expectComplete()
        serverOutSub.expectCancellation()
        clientIn.expectComplete()

        binding.foreach(_.unbind())
      }
    }

    "properly complete a simple request/response cycle using Http.singleRequest" in Utils.assertAllStagesStopped {
      new TestSetup {
        // make sure no log message above DEBUG are printed by that exchange
        EventFilter.custom({ case l: LogEvent if l.level != Logging.DebugLevel => true }, 0).intercept {
          val settings = ConnectionPoolSettings(system).withIdleTimeout(500.millis)

          val request = HttpRequest(uri = s"http://$hostname:$port/abc")

          val responseFut = Http().singleRequest(request, settings = settings)
          val (serverIn, serverOut) = acceptConnection()

          val serverInSub = serverIn.expectSubscription()
          serverInSub.request(1)
          serverIn.expectNext().uri shouldEqual Uri(s"http://$hostname:$port/abc")

          val serverOutSub = serverOut.expectSubscription()
          serverOutSub.expectRequest()
          serverOutSub.sendNext(HttpResponse(entity = "yeah"))

          val response = responseFut.awaitResult(1.second.dilated)
          toStrict(response.entity) shouldEqual HttpEntity("yeah")

          serverIn.expectComplete()
          serverOutSub.expectCancellation()

          binding.foreach(_.unbind())
        }
      }
    }

    "properly complete a two request/response cycles using Http.singleRequest" in Utils.assertAllStagesStopped {
      new TestSetup {
        // make sure no log message above DEBUG are printed by that exchange
        EventFilter.custom({ case l: LogEvent if l.level != Logging.DebugLevel => true }, 0).intercept {
          val settings = ConnectionPoolSettings(system).withIdleTimeout(500.millis)

          val request = HttpRequest(uri = s"http://$hostname:$port/abc?test=12")

          val responseFut = Http().singleRequest(request, settings = settings)
          val (serverIn, serverOut) = acceptConnection()

          val serverInSub = serverIn.expectSubscription()
          serverInSub.request(1)
          serverIn.expectNext().uri shouldEqual Uri(s"http://$hostname:$port/abc?test=12")

          val serverOutSub = serverOut.expectSubscription()
          serverOutSub.expectRequest()
          serverOutSub.sendNext(HttpResponse(entity = "yeah"))

          val response = responseFut.awaitResult(1.second.dilated)
          toStrict(response.entity) shouldEqual HttpEntity("yeah")

          val request2 = HttpRequest(uri = s"http://$hostname:$port/abc")
          val response2Fut = Http().singleRequest(request2, settings = settings)
          serverInSub.request(1)
          serverIn.expectNext().uri shouldEqual Uri(s"http://$hostname:$port/abc")

          serverOutSub.sendNext(HttpResponse(entity = "second response"))
          val response2 = response2Fut.awaitResult(1.second.dilated)
          toStrict(response2.entity).data shouldEqual ByteString("second response")

          serverIn.expectComplete()
          serverOutSub.expectCancellation()

          binding.foreach(_.unbind())
        }
      }
    }

    "properly complete a chunked request/response cycle" in Utils.assertAllStagesStopped {
      new TestSetup {
        val (clientOut, clientIn) = openNewClientConnection()
        val (serverIn, serverOut) = acceptConnection()

        val chunks = List(Chunk("abc"), Chunk("defg"), Chunk("hijkl"), LastChunk)
        val chunkedContentType: ContentType = MediaTypes.`application/base64`.withCharset(HttpCharsets.`UTF-8`)
        val chunkedEntity = HttpEntity.Chunked(chunkedContentType, Source(chunks))

        val clientOutSub = clientOut.expectSubscription()
        clientOutSub.sendNext(HttpRequest(POST, "/chunked", List(Accept(MediaRanges.`*/*`)), chunkedEntity))

        val serverInSub = serverIn.expectSubscription()
        serverInSub.request(1)
        private val HttpRequest(POST, uri, List(Accept(Seq(MediaRanges.`*/*`)), Host(_, _), `User-Agent`(_)),
          Chunked(`chunkedContentType`, chunkStream), HttpProtocols.`HTTP/1.1`) =
          serverIn.expectNext().mapHeaders(_.filterNot(_.is("timeout-access")))
        uri shouldEqual Uri(s"http://$hostname:$port/chunked")
        Await.result(chunkStream.limit(5).runWith(Sink.seq), 1000.millis.dilated) shouldEqual chunks

        val serverOutSub = serverOut.expectSubscription()
        serverOutSub.expectRequest()
        serverOutSub.sendNext(HttpResponse(206, List(Age(42)), chunkedEntity))

        val clientInSub = clientIn.expectSubscription()
        clientInSub.request(1)
        val HttpResponse(StatusCodes.PartialContent, List(Age(42), Server(_), Date(_)),
          Chunked(`chunkedContentType`, chunkStream2), HttpProtocols.`HTTP/1.1`) = clientIn.expectNext()
        Await.result(chunkStream2.limit(1000).runWith(Sink.seq), 1000.millis.dilated) shouldEqual chunks

        clientOutSub.sendComplete()
        serverInSub.request(1)
        serverIn.expectComplete()
        serverOutSub.expectCancellation()
        clientInSub.request(1)
        clientIn.expectComplete()

        connSourceSub.cancel()
      }
    }

    for ((kind, extension) <- Seq(
        "token-valued" -> "label=spring;part=first",
        "quoted" -> """label="spring menu";part=first""",
        "quoted-pair" -> """label="spring \"menu\"";part=first""")) {
      s"preserve $kind chunk extensions through an HTTP/1.1 response" in Utils.assertAllStagesStopped {
        val parts = List(Chunk(ByteString("spring menu"), extension), LastChunk)
        val entity = Chunked(ContentTypes.`application/octet-stream`, Source(parts))
        val host = "127.0.0.1"
        val timeout = 3.seconds.dilated
        val binding = Http().newServerAt(host, 0).bindSync(_ => HttpResponse(entity = entity)).awaitResult(timeout)
        try {
          val received = Source.single(HttpRequest(uri = "/menu"))
            .via(Http().connectionTo(host).toPort(binding.localAddress.getPort).http())
            .mapAsync(1) { response =>
              response.status shouldBe StatusCodes.OK
              response.protocol shouldBe HttpProtocols.`HTTP/1.1`
              response.entity match {
                case chunked: Chunked => chunked.chunks.runWith(Sink.seq)
                case other            => fail(s"Expected a chunked response entity, got $other")
              }
            }
            .runWith(Sink.head)
          received.awaitResult(timeout) shouldEqual parts
        } finally binding.terminate(1.second.dilated).awaitResult(timeout)
      }
    }

    "complete a request/response when request has `Connection: close` set" in Utils.assertAllStagesStopped {
      // FIXME: There seems to be a potential connection leak here in the ProtocolSwitch stage?
      // https://github.com/akka/akka-http/issues/3963
      if (http2) pending

      // In akka/akka#19542 / akka/akka-http#459 it was observed that when an akka-http closes the connection after
      // a request, the TCP connection is sometimes aborted. Aborting means that `socket.close` is called with SO_LINGER = 0
      // which removes the socket immediately from the OS network stack. This might happen with or without having sent
      // a FIN frame first and with or without actively sending a RST frame. However, if the client has not received all data
      // yet when the next ACK arrives at the server it will respond with a RST package. This will lead to a
      // broken connection and a "Connection reset by peer" error on the client.
      //
      // The original cause for connection abortion was a race between connection completion and cancellation reaching
      // each side of the Tcp connection stream.
      //
      // This reproducer tries to increase chances that bytes are still in flight when the connection is closed to trigger
      // the error more reliably.

      // The original reproducer suggested decreasing the MTU for the loopback device. We emulate a low
      // MTU by setting super small network buffers. This means more TCP round-trips between server and client
      // increasing the chances that the problem occurs.
      val serverToClientNetworkBufferSize = 1000
      val responseSize = 200000

      // settings adapting network buffer sizes
      val serverSettings =
        ServerSettings(system).withSocketOptions(SO.SendBufferSize(serverToClientNetworkBufferSize) :: Nil)
      val clientSettings = ConnectionPoolSettings(system).withConnectionSettings(ClientConnectionSettings(
        system).withSocketOptions(SO.ReceiveBufferSize(serverToClientNetworkBufferSize) :: Nil))

      def response(req: HttpRequest) = HttpResponse(entity = HttpEntity.Strict(ContentTypes.`text/plain(UTF-8)`,
        ByteString(req.uri.path.toString.takeRight(1) * responseSize)))

      val server = Http().newServerAt("localhost", 0).withSettings(serverSettings).bindSync(response)

      def request(i: Int) = HttpRequest(uri = s"http://localhost:${server.futureValue.localAddress.getPort}/$i",
        headers = headers.Connection("close") :: Nil)

      def runOnce(i: Int) =
        Http().singleRequest(request(i), settings = clientSettings).futureValue
          .entity.dataBytes.runFold(ByteString.empty) { (prev, cur) =>
            val res = prev ++ cur
            system.log.debug("Received {} of [{}]", res.size, res.take(1).utf8String)
            res
          }.futureValue
          .size shouldBe responseSize

      try {
        (1 to 10).foreach(runOnce)
      } finally server.foreach(_.unbind())
      Http().shutdownAllConnectionPools().futureValue
    }

    "deliver a declared HTTP/1.1 request trailer after the body" in Utils.assertAllStagesStopped {
      // Both peers agree that this application field can be sent as a trailer.
      val trailer = headers.RawHeader("upload-result", "complete")
      val expectedChunks: List[ChunkStreamPart] =
        List(Chunk("first"), Chunk("second"), LastChunk(trailer = List(trailer)))
      val received = Promise[(HttpRequest, Seq[ChunkStreamPart])]()

      val hostname = "127.0.0.1"
      val binding = Http().newServerAt(hostname, 0).bind { request =>
        request.entity match {
          case entity: Chunked =>
            entity.chunks.runWith(Sink.seq).map { chunks =>
              received.success((request, chunks))
              HttpResponse()
            }
          case _ => Future.failed(new IllegalStateException("Expected a chunked request"))
        }
      }.futureValue

      try {
        val request = HttpRequest(POST, "/upload", List(headers.Trailer(Seq(trailer.name))),
          Chunked(ContentTypes.`application/octet-stream`, Source(expectedChunks)))
        val response = Source.single(request)
          .via(Http().outgoingConnection(hostname, binding.localAddress.getPort))
          .runWith(Sink.head).futureValue

        response.status shouldBe StatusCodes.OK
        val (incoming, chunks) = received.future.futureValue
        incoming.protocol shouldBe HttpProtocols.`HTTP/1.1`
        incoming.header[headers.Trailer].map(_.values) shouldBe Some(Seq(trailer.name))
        chunks shouldBe expectedChunks
      } finally binding.terminate(3.seconds.dilated).futureValue
    }

    "complete a request/response when the request side immediately closes the connection after sending the request" in
    Utils.assertAllStagesStopped {
      // FIXME: with HTTP/2 enabled the connection is closed directly after receiving closing from client (i.e. half-closed
      // HTTP connections are not allowed (whether they should be is a completely different question))
      // https://github.com/akka/akka-http/issues/3964
      if (http2) pending

      val (hostname, port) = ("localhost", 8080)
      val responsePromise = Promise[HttpResponse]()

      // settings adapting network buffer sizes
      val serverSettings = ServerSettings(system)

      val server =
        Http().newServerAt(hostname, port).withSettings(serverSettings).bind(_ => responsePromise.future).futureValue

      try {
        val result = Source.single(ByteString("GET / HTTP/1.1\r\nHost: example.com\r\n\r\n"))
          .via(Tcp(system).outgoingConnection(hostname, port))
          .runWith(Sink.reduce[ByteString](_ ++ _))
        Try(Await.result(result, 2.seconds).utf8String) match {
          case scala.util.Success(body)                => fail(body)
          case scala.util.Failure(_: TimeoutException) => // Expected
          case scala.util.Failure(other)               => fail(other)
        }
      } finally {
        responsePromise.failure(new TimeoutException())
        server.unbind()
      }
    }

    "complete a request/response over https, disabling hostname verification with a custom SSLEngine" in
    Utils.assertAllStagesStopped {
      val serverConnectionContext = ExampleHttpContexts.exampleServerContext
      val handlerFlow: Flow[HttpRequest, HttpResponse, Any] = Flow[HttpRequest].map { _ =>
        HttpResponse(entity = "Okay")
      }
      val serverBinding =
        Http().newServerAt("localhost", 0).enableHttps(serverConnectionContext).bindFlow(handlerFlow)
          .futureValue

      val sslContext = {
        val certStore = KeyStore.getInstance(KeyStore.getDefaultType)
        certStore.load(null, null)
        // only do this if you want to accept a custom root CA. Understand what you are doing!
        certStore.setCertificateEntry("ca", loadX509Certificate("keys/rootCA.crt"))

        val certManagerFactory = TrustManagerFactory.getInstance("SunX509")
        certManagerFactory.init(certStore)

        val context = SSLContext.getInstance("TLSv1.2")
        context.init(null, certManagerFactory.getTrustManagers, new SecureRandom)
        context
      }

      // Disable hostname verification as ExampleHttpContexts.exampleClientContext sets hostname as pekko.example.org
      val createInsecureSslEngine: (String, Int) => SSLEngine = (host, port) => {
        val engine = sslContext.createSSLEngine(host, port)
        engine.setUseClientMode(true)

        // WARNING: this creates an SSL Engine without enabling endpoint identification/verification procedures
        // Disabling host name verification is a very bad idea, please don't unless you have a very good reason to.
        // When in doubt, use the `ConnectionContext.httpsClient` that takes an `SSLContext` instead, or enable with:
        engine.setSSLParameters {
          val params = engine.getSSLParameters
          val sniMatcher = new SNIMatcher(0) {
            override def matches(serverName: SNIServerName): Boolean = true
          }
          params.setSNIMatchers(java.util.Collections.singletonList(sniMatcher))
          params
        }

        engine
      }

      val clientConnectionContext = ConnectionContext.httpsClient(createInsecureSslEngine)

      val request = HttpRequest(uri = s"https:/${serverBinding.localAddress}")
      Http()
        .singleRequest(request, connectionContext = clientConnectionContext)
        .futureValue
        .entity.dataBytes.runFold(ByteString.empty)(_ ++ _).futureValue.utf8String shouldEqual "Okay"

      serverBinding.unbind().futureValue
      Http().shutdownAllConnectionPools().futureValue
    }

    "complete a request/response over https when request has `Connection: close` set" in Utils.assertAllStagesStopped {
      // akka/akka-http#1219
      val serverToClientNetworkBufferSize = 1000
      val request = HttpRequest(uri = s"https://pekko.example.org", headers = headers.Connection("close") :: Nil)

      // settings adapting network buffer sizes
      val serverSettings =
        ServerSettings(system)
          .withSocketOptions(SO.SendBufferSize(serverToClientNetworkBufferSize) :: Nil)

      val serverConnectionContext = ExampleHttpContexts.exampleServerContext

      val entity = Array.fill[Char](999999)('0').mkString + "x"
      val handlerFlow: Flow[HttpRequest, HttpResponse, Any] = Flow[HttpRequest].map { _ =>
        HttpResponse(entity = entity)
      }
      val serverBinding =
        Http().newServerAt("localhost", 0).enableHttps(serverConnectionContext).withSettings(serverSettings).bindFlow(
          handlerFlow)
          .futureValue

      // settings adapting network buffer sizes, and connecting to the spun-up server regardless of the URI address
      val clientSettings = ConnectionPoolSettings(system)
        .withConnectionSettings(
          ClientConnectionSettings(system)
            .withSocketOptions(SO.ReceiveBufferSize(serverToClientNetworkBufferSize) :: Nil))
        .withTransport(ExampleHttpContexts.proxyTransport(serverBinding.localAddress))

      val clientConnectionContext = ExampleHttpContexts.exampleClientContext

      Http()
        .singleRequest(request, connectionContext = clientConnectionContext, settings = clientSettings)
        .futureValue
        .entity.dataBytes
        .mapAsync(1) { chunk =>
          // delay reading chunks on the client side to create more backpressure
          // to reproduce problems more reliably
          pekko.pattern.after(10.millis, system.scheduler)(Future.successful(chunk))
        }.runFold(ByteString.empty)(_ ++ _).futureValue.utf8String shouldEqual entity

      serverBinding.unbind().futureValue
      Http().shutdownAllConnectionPools().futureValue
    }

    class CloseDelimitedTLSSetup {
      val source = TestPublisher.probe[ByteString]()

      def handler(req: HttpRequest): HttpResponse =
        HttpResponse(entity = HttpEntity.CloseDelimited(ContentTypes.`application/octet-stream`,
          Source.fromPublisher(source)))

      val serverSideTls = Http().sslTlsServerStage(ExampleHttpContexts.exampleServerContext)
      val clientSideTls = Http().sslTlsClientStage(ExampleHttpContexts.exampleClientContext, "pekko.example.org", 8080)

      val server: Flow[ByteString, ByteString, Any] =
        Http().serverLayer()
          .atop(serverSideTls)
          .reversed
          .join(Flow[HttpRequest].map(handler))

      val client =
        Http().clientLayer(Host("pekko.example.org", 8080))
          .atop(clientSideTls)

      val killSwitch = KillSwitches.shared("kill-transport")

      val pipe: Flow[HttpRequest, HttpResponse, Any] =
        client
          .atop(BidiFlow.fromFlows(Flow[ByteString], killSwitch.flow[ByteString])) // kill switch will kill server -> client connection without close_notify
          .join(server)

      val response =
        Source.single(HttpRequest())
          .via(pipe)
          .runWith(Sink.head)
          .awaitResult(10.seconds)

      val sinkProbe = ByteStringSinkProbe()
      response.entity.dataBytes.runWith(sinkProbe.sink)

      source.sendNext(ByteString("abcdef"))
      sinkProbe.expectUtf8EncodedString("abcdef")

      source.sendNext(ByteString("ghij"))
      sinkProbe.expectUtf8EncodedString("ghij")
    }

    "complete a request/response with CloseDelimited entity over TLS" in Utils.assertAllStagesStopped {
      new CloseDelimitedTLSSetup {
        source.sendComplete()
        sinkProbe.expectComplete()
      }
    }

    "complete a request/response over https when server closes connection without close_notify" in
    Utils.assertAllStagesStopped {
      new CloseDelimitedTLSSetup {
        killSwitch.shutdown() // simulate FIN in server -> client direction
        // pekko-http is currently lenient wrt TLS truncation which is *not* reported to the user
        // FIXME: if https://github.com/akka/akka-http/issues/235 is ever fixed, expect an error here
        sinkProbe.expectComplete()
      }
    }

    "properly complete a simple request/response cycle when `modeled-header-parsing = off`" in
    Utils.assertAllStagesStopped {
      new TestSetup {
        override def configOverrides = "pekko.http.parsing.modeled-header-parsing = off"

        val (clientOut, clientIn) = openNewClientConnection()
        val (serverIn, serverOut) = acceptConnection()

        val clientOutSub = clientOut.expectSubscription()
        clientOutSub.expectRequest()
        clientOutSub.sendNext(HttpRequest(uri = "/abc"))

        val serverInSub = serverIn.expectSubscription()
        serverInSub.request(1)
        serverIn.expectNext().uri shouldEqual Uri(s"http://$hostname:$port/abc")

        val serverOutSub = serverOut.expectSubscription()
        serverOutSub.expectRequest()
        serverOutSub.sendNext(HttpResponse(entity = "yeah"))

        val clientInSub = clientIn.expectSubscription()
        clientInSub.request(1)
        val response = clientIn.expectNext()
        toStrict(response.entity) shouldEqual HttpEntity("yeah")

        clientOutSub.sendComplete()
        serverIn.expectComplete()
        serverOutSub.expectCancellation()
        clientIn.expectComplete()

        binding.foreach(_.unbind())
      }
    }

    "properly complete a simple request/response cycle when `max-content-length` is set to 0" in
    Utils.assertAllStagesStopped {
      new TestSetup {
        override def configOverrides = """
            pekko.http.client.parsing.max-content-length = 0
            pekko.http.server.parsing.max-content-length = 0
        """

        val (clientOut, clientIn) = openNewClientConnection()
        val (serverIn, serverOut) = acceptConnection()

        val clientOutSub = clientOut.expectSubscription()
        clientOutSub.expectRequest()
        clientOutSub.sendNext(HttpRequest(uri = "/abc", entity = ""))

        val serverInSub = serverIn.expectSubscription()
        serverInSub.request(1)
        serverIn.expectNext().uri shouldEqual Uri(s"http://$hostname:$port/abc")

        val serverOutSub = serverOut.expectSubscription()
        serverOutSub.expectRequest()
        serverOutSub.sendNext(HttpResponse(entity = ""))

        val clientInSub = clientIn.expectSubscription()
        clientInSub.request(1)
        val response = clientIn.expectNext()
        toStrict(response.entity) shouldEqual HttpEntity("")

        clientOutSub.sendComplete()
        serverIn.expectComplete()
        serverOutSub.expectCancellation()
        clientIn.expectComplete()

        binding.foreach(_.unbind())
      }
    }

    "be able to deal with eager closing of the request stream on the client side" in Utils.assertAllStagesStopped {
      new TestSetup {
        val (clientOut, clientIn) = openNewClientConnection()
        val (serverIn, serverOut) = acceptConnection()

        val clientOutSub = clientOut.expectSubscription()
        clientOutSub.sendNext(HttpRequest(uri = "/abc"))
        clientOutSub.sendComplete()
        // complete early

        val serverInSub = serverIn.expectSubscription()
        serverInSub.request(1)
        serverIn.expectNext().uri shouldEqual Uri(s"http://$hostname:$port/abc")

        val serverOutSub = serverOut.expectSubscription()
        serverOutSub.expectRequest()
        serverOutSub.sendNext(HttpResponse(entity = "yeah"))

        val clientInSub = clientIn.expectSubscription()
        clientInSub.request(1)
        val response = clientIn.expectNext()
        toStrict(response.entity) shouldEqual HttpEntity("yeah")

        serverIn.expectComplete()
        serverOutSub.expectCancellation()
        clientIn.expectComplete()

        connSourceSub.cancel()
      }
    }

    "produce a useful error message when connecting to a HTTP endpoint over HTTPS" in Utils.assertAllStagesStopped {
      // FIXME: it would be better if this wouldn't be necessary, see https://github.com/akka/akka-http/issues/3159#issuecomment-628605844
      val settings = ConnectionPoolSettings(system).withUpdatedConnectionSettings(_.withIdleTimeout(100.millis))
      val dummyFlow = Flow[HttpRequest].map(_ => ???)

      val binding = Http().newServerAt("127.0.0.1", 0).bindFlow(dummyFlow).futureValue
      val uri = "https://" + binding.localAddress.getHostString + ":" + binding.localAddress.getPort

      EventFilter.warning(pattern = "Perhaps this was an HTTPS request sent to an HTTP endpoint",
        occurrences = 1).intercept {
        // Test with a POST so auto-retry isn't triggered:
        Await.ready(Http().singleRequest(HttpRequest(uri = uri, method = HttpMethods.POST), settings = settings),
          30.seconds)
      }

      Await.result(binding.unbind(), 10.seconds)
      Http().shutdownAllConnectionPools().futureValue
    }

    "produce a useful error message when connecting to an endpoint speaking wrong protocol" in
    Utils.assertAllStagesStopped {
      val settings = ConnectionPoolSettings(system).withUpdatedConnectionSettings(_.withIdleTimeout(100.millis))

      val binding =
        Tcp(system).bindAndHandle(Flow[ByteString].map(_ => ByteString("hello world!")), "127.0.0.1", 0).futureValue
      val uri = "http://" + binding.localAddress.getHostString + ":" + binding.localAddress.getPort

      val ex = the[IllegalResponseException] thrownBy Await.result(Http().singleRequest(HttpRequest(uri = uri,
        method = HttpMethods.POST), settings = settings), 30.seconds)
      ex.info.formatPretty shouldEqual
      "The server-side protocol or HTTP version is not supported: start of response: [68 65 6C 6C 6F 20 77 6F 72 6C 64 21              | hello world!]"

      Await.result(binding.unbind(), 10.seconds)
      Http().shutdownAllConnectionPools().futureValue
    }

    "report idle timeout on request entity stream for stalled client" in Utils.assertAllStagesStopped {
      val dataProbe = ByteStringSinkProbe()

      def handler(request: HttpRequest): Future[HttpResponse] = {
        request.entity.dataBytes.runWith(dataProbe.sink)
        Promise[HttpResponse]().future // just let it hanging until idle timeout triggers
      }

      val settings = ServerSettings(system).mapTimeouts(_.withIdleTimeout(1.second))
      val binding = Http().newServerAt("127.0.0.1", 0).withSettings(settings).bind(handler).futureValue
      val uri = "http://" + binding.localAddress.getHostString + ":" + binding.localAddress.getPort

      val dataOutProbe = TestPublisher.probe[ByteString]()
      Http().singleRequest(HttpRequest(uri = uri,
        entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(dataOutProbe))))

      dataProbe.ensureSubscription()
      dataOutProbe.sendNext(ByteString("test"))
      dataProbe.expectUtf8EncodedString("test")
      dataProbe.expectError() should be(an[HttpIdleTimeoutException])

      binding.unbind().futureValue
      Http().shutdownAllConnectionPools().futureValue
    }
  }

  override def beforeTermination() = {
    TestKit.shutdownActorSystem(system2)
  }

  class TestSetup {
    val hostname = "localhost"
    def configOverrides = ""

    // automatically bind a server
    val (connSource, binding: Future[ServerBinding]) = {
      val settings = configOverrides.toOption.fold(ServerSettings(system))(ServerSettings(_))
      val connections = Http().newServerAt(hostname, 0).withSettings(settings).connectionSource()
      val probe = TestSubscriber.manualProbe[Http.IncomingConnection]()
      val binding = connections.to(Sink.fromSubscriber(probe)).run()
      (probe, binding)
    }
    val port = binding.futureValue.localAddress.getPort
    val connSourceSub = connSource.expectSubscription()

    def openNewClientConnection(settings: ClientConnectionSettings = ClientConnectionSettings(system)) = {
      val requestPublisherProbe = TestPublisher.manualProbe[HttpRequest]()
      val responseSubscriberProbe = TestSubscriber.manualProbe[HttpResponse]()

      val connectionFuture = Source.fromPublisher(requestPublisherProbe)
        .viaMat(Http().outgoingConnection(hostname, port, settings = settings))(Keep.right)
        .to(Sink.fromSubscriber(responseSubscriberProbe)).run()

      val connection = Await.result(connectionFuture, 3.seconds.dilated)

      connection.remoteAddress.getHostName shouldEqual hostname
      connection.remoteAddress.getPort shouldEqual port
      requestPublisherProbe -> responseSubscriberProbe
    }

    def acceptConnection(): (TestSubscriber.ManualProbe[HttpRequest], TestPublisher.ManualProbe[HttpResponse]) = {
      connSourceSub.request(1)
      val incomingConnection = connSource.expectNext()
      val sink = Sink.asPublisher[HttpRequest](false)
      val source = Source.asSubscriber[HttpResponse]

      val handler = Flow.fromSinkAndSourceMat(sink, source)(Keep.both)

      val (pub, sub) = incomingConnection.handleWith(handler)
      val requestSubscriberProbe = TestSubscriber.manualProbe[HttpRequest]()
      val responsePublisherProbe = TestPublisher.manualProbe[HttpResponse]()

      pub.subscribe(requestSubscriberProbe)
      responsePublisherProbe.subscribe(sub)
      requestSubscriberProbe -> responsePublisherProbe
    }

    def openClientSocket() = new Socket(hostname, port)

    def write(socket: Socket, data: String) = {
      val writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream))
      writer.write(data)
      writer.flush()
      writer
    }

    def readAll(socket: Socket)(
        reader: BufferedReader = new BufferedReader(new InputStreamReader(socket.getInputStream)))
        : (String, BufferedReader) = {
      val sb = new java.lang.StringBuilder
      val cbuf = new Array[Char](256)
      @tailrec def drain(): (String, BufferedReader) = reader.read(cbuf) match {
        case -1 => sb.toString -> reader
        case n  => sb.append(cbuf, 0, n); drain()
      }
      drain()
    }
  }

  def toStrict(entity: HttpEntity): HttpEntity.Strict =
    Await.result(entity.toStrict(500.millis.dilated), 1.second.dilated)
}
