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

package org.apache.pekko.http.scaladsl.server
package directives

import java.io.{ ByteArrayOutputStream, EOFException, File }
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, OpenOption }
import java.nio.file.attribute.{ FileAttribute, FileTime }
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.zip.GZIPOutputStream

import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.Properties

import org.apache.pekko
import pekko.http.impl.server.PositionalReads
import pekko.http.impl.util._
import pekko.http.scaladsl.marshalling.{ Marshal, MultipartMarshallers }
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.MediaTypes._
import pekko.http.scaladsl.model.Uri.Path
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.settings.{ RoutingSettings, ServerSettings }
import pekko.http.scaladsl.testkit.RouteTestTimeout
import pekko.stream.scaladsl.Sink
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit._
import pekko.util.ByteString

import org.scalatest.{ Inside, Inspectors }

class FileAndResourceDirectivesSpec extends RoutingSpec with Inspectors with Inside {

  private def fileRangeSettings(preserveOrder: Boolean): RoutingSettings =
    RoutingSettings(system.settings.config)
      .withRangeCoalescingThreshold(0L)
      .withPreserveRangeRequestOrder(preserveOrder)

  /** Runs the test with a real file whose `toPath` records the channels opened through it. */
  private def withRecordedChannels(content: ByteString)(
      test: (File, ConcurrentLinkedQueue[FileChannel]) => Any): Unit = {
    val path = Files.createTempFile("pekkoHttpTest", ".txt")
    val channels = new ConcurrentLinkedQueue[FileChannel]()
    val recordingPath = new MockFileChannelPath {
      override protected def openFileChannel(
          options: java.util.Set[? <: OpenOption], attrs: Seq[FileAttribute[?]]): FileChannel = {
        val channel = FileChannel.open(path, options, attrs: _*)
        channels.add(channel)
        channel
      }
    }
    val file = new File(path.toString) {
      override def toPath: java.nio.file.Path = recordingPath
    }
    try {
      Files.write(path, content.toArray)
      test(file, channels)
    } finally {
      channels.forEach(_.close())
      Files.deleteIfExists(path)
    }
  }

  "ContentTypeResolver.Default" should {
    "resolve JavaScript filenames with the default or explicitly selected charset" in {
      Seq("asset.js", "asset.mjs", "asset.JS", "asset.MJS").foreach { filename =>
        ContentTypeResolver.Default(filename) shouldEqual `text/javascript`.withCharset(HttpCharsets.`UTF-8`)
        ContentTypeResolver.withDefaultCharset(HttpCharsets.`ISO-8859-1`)(filename) shouldEqual
        `text/javascript`.withCharset(HttpCharsets.`ISO-8859-1`)
      }
    }

    "resolve web app manifests with fixed UTF-8 regardless of the default charset" in {
      val resolvers =
        Seq(ContentTypeResolver.Default, ContentTypeResolver.withDefaultCharset(HttpCharsets.`ISO-8859-1`))
      resolvers.foreach { resolver =>
        Seq("app.webmanifest", "app.WEBMANIFEST").foreach { filename =>
          val contentType = resolver(filename)
          contentType shouldEqual ContentType(`application/manifest+json`)
          contentType.toString shouldEqual "application/manifest+json"
        }
      }
    }

    for ((extension, expected, compressible) <- Seq(
        ("wasm", "application/wasm", true),
        ("avif", "image/avif", false));
      suffix <- Seq(extension, extension.toUpperCase(java.util.Locale.ROOT))) {
      s"resolve .$suffix as $expected without a charset" in {
        val contentType = ContentTypeResolver.Default(s"asset.$suffix")
        contentType.toString shouldEqual expected
        contentType.mediaType.isCompressible shouldEqual compressible
        contentType shouldBe a[ContentType.Binary]
      }
    }
  }

  "ContentTypeResolver.Default for audio/aac" should {
    "resolve AAC and LOAS audio as binary without a charset" in {
      val resolvers =
        Seq(ContentTypeResolver.Default, ContentTypeResolver.withDefaultCharset(HttpCharsets.`ISO-8859-1`))
      resolvers.foreach { resolver =>
        Seq("audio.aac", "audio.AAC", "audio.loas", "audio.LOAS").foreach { filename =>
          val contentType = resolver(filename)
          contentType shouldEqual ContentType(`audio/aac`)
          contentType shouldBe a[ContentType.Binary]
          contentType.toString shouldEqual "audio/aac"
          contentType.mediaType.isCompressible shouldBe false
        }
      }
    }
  }

  "ContentTypeResolver.Default for application/zstd" should {
    for (suffix <- Seq("zst", "ZST")) {
      s"resolve .$suffix without adding a charset" in {
        val contentType = ContentTypeResolver.Default(s"archive.tar.$suffix")
        contentType shouldEqual ContentType(`application/zstd`)
        contentType.toString shouldEqual "application/zstd"
        contentType shouldBe a[ContentType.Binary]
        contentType.mediaType.isCompressible shouldEqual false
      }
    }
  }

  "ContentTypeResolver.Default for precompressed files" should {
    "match the .gz suffix ignoring case" in {
      val expected = ContentTypeResolver.Default("bundle.js.gz")
      expected.mediaType shouldEqual `text/javascript`
      expected.mediaType.comp shouldEqual MediaType.Gzipped
      for (filename <- Seq("bundle.js.GZ", "bundle.js.Gz", "bundle.js.gZ", "BUNDLE.JS.GZ")) {
        val contentType = ContentTypeResolver.Default(filename)
        contentType shouldEqual expected
        contentType.mediaType.comp shouldEqual MediaType.Gzipped
      }
      for (filename <- Seq("bundle.gz", "bundle.GZ"))
        ContentTypeResolver.Default(filename) shouldEqual ContentType(`application/octet-stream`)
    }
  }

  "ContentTypeResolver.withExtensions" should {
    val custom = MediaType.applicationBinary("x-custom", MediaType.NotCompressible)
    val customText = MediaType.text("x-custom")
    val resolver = ContentTypeResolver.withExtensions(Map("Custom" -> custom, "ctext" -> customText, "js" -> custom))

    "resolve custom extensions, ignoring case" in {
      for (filename <- Seq("file.custom", "file.CUSTOM", "file.Custom"))
        resolver(filename) shouldEqual ContentType(custom)
    }
    "take precedence over the built-in registry" in {
      ContentTypeResolver.Default("app.js").mediaType shouldEqual `text/javascript`
      resolver("app.js") shouldEqual ContentType(custom)
    }
    "fall back to the built-in registry for other extensions" in {
      for (filename <- Seq("index.html", "data.zst", "no-extension", "archive.unknown"))
        resolver(filename) shouldEqual ContentTypeResolver.Default(filename)
    }
    "resolve precompressed custom files with gzip compression" in {
      resolver("file.custom.gz") shouldEqual ContentType(custom.withComp(MediaType.Gzipped))
      resolver("index.html.gz") shouldEqual ContentTypeResolver.Default("index.html.gz")
    }
    "apply the default charset to non-binary custom types" in {
      resolver("file.ctext") shouldEqual customText.withCharset(HttpCharsets.`UTF-8`)
      ContentTypeResolver.withExtensions(Map("ctext" -> customText), HttpCharsets.`ISO-8859-1`)(
        "file.ctext") shouldEqual
      customText.withCharset(HttpCharsets.`ISO-8859-1`)
    }
    "be usable as the resolver for file directives" in {
      val file = File.createTempFile("pekko-http-test", ".custom")
      try {
        writeAllText("custom content", file)
        Get() ~> getFromFile(file)(resolver) ~> check {
          contentType shouldEqual ContentType(custom)
          responseAs[String] shouldEqual "custom content"
        }
      } finally file.delete
    }
    "reject invalid extensions" in {
      for (extensions <- Seq(Map("" -> custom), Map("tar.x" -> custom), Map(".x" -> custom), Map("GZ" -> custom),
          Map("dup" -> custom, "DUP" -> custom)))
        an[IllegalArgumentException] should be thrownBy ContentTypeResolver.withExtensions(extensions)
    }
  }

  // operations touch files, can be randomly hit by slowness
  implicit val routeTestTimeout: RouteTestTimeout = RouteTestTimeout(3.seconds.dilated)

  // need to serve from the src directory, when sbt copies the resource directory over to the
  // target directory it will resolve symlinks in the process
  val testRoot = new File("http-tests/src/test/resources")
  require(testRoot.exists(), s"testRoot was not found at ${testRoot.getAbsolutePath}")

  override def testConfigSource = super.testConfigSource ++ """
    pekko.http.routing.range-coalescing-threshold = 1
  """

  def writeAllText(text: String, file: File): Unit =
    java.nio.file.Files.write(file.toPath, text.getBytes(StandardCharsets.UTF_8))

  "getFromFile" should {
    "reject non-GET requests" in {
      Put() ~> getFromFile("some") ~> check { handled shouldEqual false }
    }
    "reject requests to non-existing files" in {
      Get() ~> getFromFile("nonExistentFile") ~> check { handled shouldEqual false }
    }
    "reject requests to directories" in {
      Get() ~> getFromFile(Properties.javaHome) ~> check { handled shouldEqual false }
    }
    "return the file content with the MediaType matching the file extension" in {
      val file = Files.createTempFile("pekko Http Test", ".PDF").toFile
      try {
        writeAllText("This is PDF", file)
        Get() ~> getFromFile(file.getPath) ~> check {
          mediaType shouldEqual `application/pdf`
          charsetOption shouldEqual None
          responseAs[String] shouldEqual "This is PDF"
          headers should contain(`Last-Modified`(DateTime(file.lastModified)))
        }
      } finally file.delete
    }

    "preserve the file validators from GET on a transparent HEAD response" in {
      implicit val serverSettings: ServerSettings =
        ServerSettings(system).withEnableHttp2(false).withTransparentHeadRequests(true)
      val file = Files.createTempFile("pekko-head-validators", ".txt")
      val body = "quarterly report"
      val modified = DateTime(2020, 1, 2, 3, 4, 5)
      try {
        Files.write(file, body.getBytes(StandardCharsets.UTF_8))
        Files.setLastModifiedTime(file, FileTime.fromMillis(modified.clicks))
        val route = getFromFile(file.toFile, ContentTypes.`text/plain(UTF-8)`)

        val tag = Get() ~!> route ~> check {
          response.protocol shouldBe HttpProtocols.`HTTP/1.1`
          status shouldBe StatusCodes.OK
          responseAs[String] shouldBe body
          header[`Accept-Ranges`] shouldBe Some(`Accept-Ranges`(RangeUnits.Bytes))
          header[`Last-Modified`] shouldBe Some(`Last-Modified`(modified))
          header[ETag].getOrElse(fail("Expected an ETag for the file"))
        }

        Head() ~!> route ~> check {
          status shouldBe StatusCodes.OK
          // The modeled entity can retain the representation length without sending any body bytes.
          val timeout = 1.second.dilated
          responseEntity.toStrict(timeout).awaitResult(timeout).data.isEmpty shouldBe true
          header[`Last-Modified`] shouldBe Some(`Last-Modified`(modified))
          header[ETag] shouldBe Some(tag)
        }
      } finally Files.deleteIfExists(file)
    }

    "evaluate If-Modified-Since at HTTP-date precision for a static file over HTTP/1.1" in {
      val file = Files.createTempFile("pekko-http-file-ims", ".txt")
      val body = "current file content"
      val modifiedAt = FileTime.from(Instant.parse("2024-01-02T03:04:05.750Z"))
      val rounded = "Tue, 02 Jan 2024 03:04:05 GMT"
      // RFC 9110 section 13.1.3: a matching or later date can avoid sending the representation again.
      val cases = Seq(
        ("Tue, 02 Jan 2024 03:04:04 GMT", StatusCodes.OK, body),
        (rounded, StatusCodes.NotModified, ""),
        ("Tue, 02 Jan 2024 03:04:06 GMT", StatusCodes.NotModified, ""),
        // A date ahead of the origin clock does not suppress the response in Pekko HTTP.
        ("Fri, 01 Jan 2100 00:00:00 GMT", StatusCodes.OK, body))

      try {
        writeAllText(body, file.toFile)
        Files.setLastModifiedTime(file, modifiedAt)
        assume(
          file.toFile.lastModified() == modifiedAt.toMillis,
          "The test filesystem must preserve subsecond file modification times")
        val route = headerValueByType(`If-Modified-Since`) { _ =>
          getFromFile(file.toFile, ContentTypes.`text/plain(UTF-8)`)
        }
        val timeout = routeTestTimeout.duration

        for ((since, expectedStatus, expectedBody) <- cases)
          withClue(s"If-Modified-Since: $since: ") {
            Get("/file.txt").addHeader(RawHeader("If-Modified-Since", since)) ~!> route ~> check {
              response.protocol shouldBe HttpProtocols.`HTTP/1.1`
              status shouldBe expectedStatus
              header[`Last-Modified`].map(_.value) shouldBe Some(rounded)
              val data = responseEntity.toStrict(timeout).awaitResult(timeout).data
              data.utf8String shouldBe expectedBody
            }
          }
      } finally Files.deleteIfExists(file)
    }

    "revalidate a changed static file using the previously advertised date over HTTP/1.1" in {
      val file = Files.createTempFile("pekko-http-file-revision", ".txt")
      val timeout = routeTestTimeout.duration
      val host = "127.0.0.1"
      val http = pekko.http.scaladsl.Http()
      val originalDate = "Tue, 02 Jan 2024 03:04:05 GMT"
      val revisedDate = "Tue, 02 Jan 2024 03:04:35 GMT"
      val originalBody = "First edition"
      val revisedBody = "Second edition with a correction"

      def writeRevision(body: String, modifiedAt: String): Unit = {
        writeAllText(body, file.toFile)
        Files.setLastModifiedTime(file, FileTime.from(Instant.parse(modifiedAt)))
      }

      def expectResponse(request: HttpRequest, expectedStatus: StatusCode, expectedDate: String, expectedBody: String)
          : String = {
        val response = http.singleRequest(request).awaitResult(timeout)
        val body = response.entity.toStrict(timeout).awaitResult(timeout).data.utf8String
        response.protocol shouldBe HttpProtocols.`HTTP/1.1`
        response.status shouldBe expectedStatus
        body shouldBe expectedBody
        val lastModified = response.header[`Last-Modified`].getOrElse(fail("Expected Last-Modified")).value
        lastModified shouldBe expectedDate
        lastModified
      }

      try {
        writeRevision(originalBody, "2024-01-02T03:04:05Z")
        val binding = http.newServerAt(host, 0)
          .withSettings(ServerSettings(system).withEnableHttp2(false))
          .bind(getFromFile(file.toFile, ContentTypes.`text/plain(UTF-8)`))
          .awaitResult(timeout)
        try {
          val get = Get(s"http://$host:${binding.localAddress.getPort}/edition.txt")
          val firstDate = expectResponse(get, StatusCodes.OK, originalDate, originalBody)
          val revalidateOriginal = get.addHeader(RawHeader("If-Modified-Since", firstDate))

          // RFC 9110 sections 13.2.2 and 15.4.5: repeat the original condition before and after updating the file.
          expectResponse(revalidateOriginal, StatusCodes.NotModified, originalDate, "")
          writeRevision(revisedBody, "2024-01-02T03:04:35Z")
          val newDate = expectResponse(revalidateOriginal, StatusCodes.OK, revisedDate, revisedBody)
          expectResponse(get.addHeader(RawHeader("If-Modified-Since", newDate)), StatusCodes.NotModified, revisedDate,
            "")
        } finally binding.terminate(timeout).awaitResult(timeout + timeout)
      } finally Files.deleteIfExists(file)
    }

    "return the file content with MediaType 'application/octet-stream' on unknown file extensions" in {
      val file = Files.createTempFile("pekkoHttpTest", null).toFile
      try {
        writeAllText("Some content", file)
        Get() ~> getFromFile(file) ~> check {
          mediaType shouldEqual `application/octet-stream`
          responseAs[String] shouldEqual "Some content"
        }
      } finally file.delete
    }

    "return a single range from a file" in {
      val file = Files.createTempFile("pekkoHttpTest", null).toFile
      try {
        writeAllText("ABCDEFGHIJKLMNOPQRSTUVWXYZ", file)
        Get() ~> addHeader(Range(ByteRange(0, 10))) ~> getFromFile(file) ~> check {
          status shouldEqual StatusCodes.PartialContent
          headers should contain(`Content-Range`(ContentRange(0, 10, 26)))
          responseAs[String] shouldEqual "ABCDEFGHIJK"
        }
      } finally file.delete
    }

    "return the whole file when the Range field is repeated" in {
      val file = Files.createTempFile("pekkoHttpTest", null).toFile
      try {
        writeAllText("ABCDEFGHIJKLMNOPQRSTUVWXYZ", file)
        Get().withHeaders(Range(ByteRange(0, 10)), Range(ByteRange(11, 20))) ~> getFromFile(file) ~> check {
          status shouldEqual StatusCodes.OK
          header[`Content-Range`] shouldEqual None
          responseAs[String] shouldEqual "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        }
      } finally file.delete
    }

    "respect strong If-Range entity tags for a stable file" in {
      val file = Files.createTempFile("pekkoHttpTest", null).toFile
      try {
        val content = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        writeAllText(content, file)
        val route = getFromFile(file)
        val tag = Get() ~> route ~> check {
          status shouldEqual StatusCodes.OK
          responseAs[String] shouldEqual content
          header[ETag].map(_.etag).getOrElse(fail("Expected an ETag for the file"))
        }
        tag.weak shouldBe false

        val range = Range(ByteRange(5, 9))
        Get().withHeaders(range, `If-Range`(tag)) ~> route ~> check {
          status shouldEqual StatusCodes.PartialContent
          header[ETag] shouldEqual Some(ETag(tag))
          header[`Content-Range`] shouldEqual Some(`Content-Range`(ContentRange(5, 9, content.length)))
          responseAs[String] shouldEqual "FGHIJ"
        }

        val differentTag = EntityTag(tag.tag + "-different")
        Get().withHeaders(range, `If-Range`(differentTag)) ~> route ~> check {
          status shouldEqual StatusCodes.OK
          header[ETag] shouldEqual Some(ETag(tag))
          header[`Content-Range`] shouldBe None
          responseAs[String] shouldEqual content
        }
      } finally file.delete()
    }

    "preserve a matching If-Range when an inner file route supplies the ETag" in {
      val file = Files.createTempFile("pekkoHttpTest", null).toFile
      try {
        val content = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        writeAllText(content, file)
        val route = mapSettings(_.withFileGetConditional(true)) {
          conditional(DateTime(file.lastModified)) {
            getFromFile(file)
          }
        }

        val tag = Get() ~!> route ~> check {
          response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
          status shouldEqual StatusCodes.OK
          responseAs[String] shouldEqual content
          header[ETag].map(_.etag).getOrElse(fail("Expected an ETag for the file"))
        }
        tag.weak shouldBe false

        val range = Range(ByteRange(5, 9))
        Get().withHeaders(range, `If-Range`(tag)) ~!> route ~> check {
          response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
          status shouldEqual StatusCodes.PartialContent
          header[ETag] shouldEqual Some(ETag(tag))
          header[`Content-Range`].map(_.value) shouldBe Some("bytes 5-9/26")
          responseAs[String] shouldEqual "FGHIJ"
        }
      } finally file.delete()
    }

    "return multiple ranges from a file at once" in {
      val file = Files.createTempFile("pekkoHttpTest", null).toFile
      try {
        writeAllText("ABCDEFGHIJKLMNOPQRSTUVWXYZ", file)
        val rangeHeader = Range(ByteRange(1, 10), ByteRange.suffix(10))
        Get() ~> addHeader(rangeHeader) ~> getFromFile(file, ContentTypes.`text/plain(UTF-8)`) ~> check {
          status shouldEqual StatusCodes.PartialContent
          header[`Content-Range`] shouldEqual None
          mediaType.withParams(Map.empty) shouldEqual `multipart/byteranges`

          val parts =
            responseAs[Multipart.ByteRanges].toStrict(1.second.dilated).awaitResult(3.seconds.dilated).strictParts
          parts.map(_.entity.data.utf8String) should contain theSameElementsAs List("BCDEFGHIJK", "QRSTUVWXYZ")
        }
      } finally file.delete
    }

    "keep request order for regular files only when configured" in {
      val path = Files.createTempFile("pekkoHttpTest", ".txt")
      val stored = ByteString("ABCDEFGHIJKLMNOPQRSTUVWXYZ".repeat(1024))
      val high = 16991 -> 25186
      val low = 7 -> 16
      val requested = Range(ByteRange(high._1, high._2), ByteRange(low._1, low._2))
      val route = getFromFile(path.toFile, ContentTypes.`text/plain(UTF-8)`)
      try {
        Files.write(path, stored.toArray)
        for (preserveOrder <- Seq(false, true)) {
          val expected = if (preserveOrder) List(high, low) else List(low, high)
          val ranged = mapSettings(_ => fileRangeSettings(preserveOrder))(route)
          Get().withHeaders(requested, Accept(`text/plain`, `multipart/byteranges`)) ~!> ranged ~> check {
            response.protocol shouldEqual HttpProtocols.`HTTP/1.1`
            status shouldEqual StatusCodes.PartialContent
            header[`Content-Range`] shouldBe None
            val parts =
              responseAs[Multipart.ByteRanges].toStrict(testKitSettings.DefaultTimeout.duration).futureValue.strictParts
            parts.map(_.contentRange) shouldEqual expected.map { case (start, end) =>
              ContentRange(start, end, stored.size)
            }
            parts.map(_.entity.contentType) shouldEqual List.fill(2)(ContentTypes.`text/plain(UTF-8)`)
            parts.map(_.entity.data) shouldEqual expected.map { case (start, end) => stored.slice(start, end + 1) }
          }
          // Accept the file itself but not the multipart representation of the selected ranges.
          Get().withHeaders(requested, Accept(`text/plain`)) ~!> ranged ~> check {
            status shouldEqual StatusCodes.NotAcceptable
            response.discardEntityBytes().future.futureValue shouldBe pekko.Done
          }
        }
      } finally Files.deleteIfExists(path)
    }

    "read requested ranges from the precompressed file without changing its metadata" in {
      val path = Files.createTempFile("pekkoHttpTest", ".svgz")
      try {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 20 20"><rect width="20" height="20"/></svg>"""
        val encoded = new ByteArrayOutputStream()
        val gzip = new GZIPOutputStream(encoded)
        try gzip.write(svg.getBytes(StandardCharsets.UTF_8))
        finally gzip.close()
        val stored = ByteString(encoded.toByteArray)
        Files.write(path, stored.toArray)
        val requested = Range(ByteRange(32, 39), ByteRange(4, 8))
        val route = mapSettings(_ => fileRangeSettings(preserveOrder = true))(getFromFile(path.toFile))
        Get() ~> addHeader(requested) ~> route ~> check {
          status shouldEqual StatusCodes.PartialContent
          header[`Content-Encoding`] shouldEqual Some(`Content-Encoding`(HttpEncodings.gzip))
          val parts =
            responseAs[Multipart.ByteRanges].toStrict(testKitSettings.DefaultTimeout.duration).futureValue.strictParts
          parts.map(_.contentRange) shouldEqual List(ContentRange(32, 39, stored.size), ContentRange(4, 8, stored.size))
          parts.map(_.entity.contentType.mediaType.value) shouldEqual List.fill(2)("image/svg+xml")
          parts.map(_.entity.data) shouldEqual List(stored.slice(32, 40), stored.slice(4, 9))
        }
      } finally Files.deleteIfExists(path)
    }

    "read ordered file ranges through one channel and close it on response cancellation" in {
      val stored = ByteString("ABCDEFGHIJKLMNOPQRSTUVWXYZ".repeat(16384))
      val high = 65536
      val end = 393215
      withRecordedChannels(stored) { (file, channels) =>
        val route = mapSettings(_ => fileRangeSettings(preserveOrder = true))(getFromFile(file))
        Get() ~> addHeader(Range(ByteRange(high, end), ByteRange(0, 15))) ~> route ~> check {
          status shouldEqual StatusCodes.PartialContent
          channels.isEmpty shouldBe true
          assertAllStagesStopped {
            val out = chunksStream.map(_.data).runWith(TestSink[ByteString]())
            out.request(2)
            out.expectNext().utf8String should include(s"Content-Range: bytes $high-$end/${stored.size}")
            val firstBytes = out.expectNext()
            firstBytes shouldEqual stored.slice(high, high + firstBytes.size)
            channels.size() shouldBe 1
            channels.element().isOpen shouldBe true
            out.cancel()
          }
          channels.size() shouldBe 1
          channels.element().isOpen shouldBe false
        }
      }
    }

    "read a single range by position through one channel when request order is configured" in {
      val stored = ByteString("ABCDEFGHIJKLMNOPQRSTUVWXYZ".repeat(16384))
      val first = 65537
      // More than the stream buffers, so that the channel is still open after the first bytes.
      val last = 393215
      withRecordedChannels(stored) { (file, channels) =>
        val route = mapSettings(_ => fileRangeSettings(preserveOrder = true))(getFromFile(file))
        // `check` would read the entity to its end before it can be tested.
        val response = Route.toFunction(route).apply(Get() ~> addHeader(Range(ByteRange(first, last)))).futureValue
        response.status shouldEqual StatusCodes.PartialContent
        response.header[`Content-Range`] shouldEqual Some(`Content-Range`(ContentRange(first, last, stored.size)))
        response.entity.contentLengthOption shouldEqual Some(last - first + 1L)
        channels.isEmpty shouldBe true
        assertAllStagesStopped {
          val out = response.entity.dataBytes.runWith(TestSink[ByteString]())
          val firstBytes = out.requestNext()
          channels.size() shouldBe 1
          // A positional read leaves the position of the channel where it was.
          channels.element().position() shouldBe 0L
          val otherBytes = out.toStrict(testKitSettings.DefaultTimeout.duration)
          otherBytes.fold(firstBytes)(_ ++ _) shouldEqual stored.slice(first, last + 1)
        }
        channels.size() shouldBe 1
        channels.element().isOpen shouldBe false
      }
    }

    "fail the response and close the channel when the file is truncated before an ordered range is read" in {
      val stored = ByteString("0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ")
      withRecordedChannels(stored) { (file, channels) =>
        val route = mapSettings(_ => fileRangeSettings(preserveOrder = true))(getFromFile(file))
        Get() ~> addHeader(Range(ByteRange(20, 35), ByteRange(0, 4))) ~> route ~> check {
          status shouldEqual StatusCodes.PartialContent
          Files.write(new File(file.getPath).toPath, stored.take(25).toArray)
          chunksStream.runWith(Sink.ignore).failed.futureValue shouldBe an[EOFException]
          channels.size() shouldBe 1
          channels.element().isOpen shouldBe false
        }
      }
    }

    "send one part when ordered file ranges coalesce into one range" in {
      val path = Files.createTempFile("pekkoHttpTest", ".txt")
      val stored = ByteString("0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ")
      // Distance between 10-15 and 2-9 is 0 bytes (<= coalescing threshold), so both merge into 2-15.
      val requested = Range(ByteRange(10, 15), ByteRange(2, 9))
      val route = mapSettings(_ => fileRangeSettings(preserveOrder = true))(getFromFile(path.toFile))
      try {
        Files.write(path, stored.toArray)
        Get() ~> addHeader(requested) ~> route ~> check {
          status shouldEqual StatusCodes.PartialContent
          val parts =
            responseAs[Multipart.ByteRanges].toStrict(testKitSettings.DefaultTimeout.duration).futureValue.strictParts
          parts.map(_.contentRange) shouldEqual List(ContentRange(2, 15, stored.size))
          parts.map(_.entity.data) shouldEqual List(stored.slice(2, 16))
        }
      } finally Files.deleteIfExists(path)
    }

    "honor custom MultipartMarshallers boundary hooks for ordered file ranges" in {
      val path = Files.createTempFile("pekkoHttpTest", ".txt")
      val stored = ByteString("0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ")
      try {
        Files.write(path, stored.toArray)
        val ranges = List(ContentRange(20, 25, stored.size), ContentRange(0, 4, stored.size))
        val multipart = PositionalReads.multipart(ContentTypes.`text/plain(UTF-8)`, ranges,
          () => Future.successful(new PositionalReads.FileReader(path)))
        val customMarshallers = new MultipartMarshallers {
          override protected def randomBoundary(): String = "custom-ordered-boundary"
        }
        val entity = Marshal(multipart)
          .to[ResponseEntity](customMarshallers.multipartMarshaller[Multipart.ByteRanges], executor).futureValue
        entity.contentType.mediaType.params.get("boundary") shouldBe Some("custom-ordered-boundary")
        val rendered = entity.toStrict(testKitSettings.DefaultTimeout.duration).futureValue.data.utf8String
        rendered should include("--custom-ordered-boundary\r\n")
        rendered should include("Content-Range: bytes 20-25/36\r\n\r\nKLMNOP")
        rendered should include("Content-Range: bytes 0-4/36\r\n\r\n01234")
        rendered should endWith("\r\n--custom-ordered-boundary--")
      } finally Files.deleteIfExists(path)
    }

    "properly handle zero-byte files" in {
      val file = Files.createTempFile("pekkoHttpTest", null).toFile
      try {
        Get() ~> getFromFile(file) ~> check {
          mediaType shouldEqual NoMediaType
          responseAs[String] shouldEqual ""
        }
      } finally file.delete
    }

    "support precompressed files with registered MediaType" in {
      val file = Files.createTempFile("pekkoHttpTest", ".svgz").toFile
      try {
        writeAllText("123", file)
        Get() ~> getFromFile(file) ~> check {
          mediaType shouldEqual `image/svg+xml`
          header[`Content-Encoding`] shouldEqual Some(`Content-Encoding`(HttpEncodings.gzip))
          responseAs[String] shouldEqual "123"
        }
      } finally file.delete
    }

    for (suffix <- Seq("gz", "GZ")) {
      s"support files with registered MediaType and .$suffix suffix" in {
        val file = Files.createTempFile("pekkoHttpTest", s".js.$suffix").toFile
        try {
          writeAllText("456", file)
          Get() ~> getFromFile(file) ~> check {
            mediaType shouldEqual `text/javascript`
            header[`Content-Encoding`] shouldEqual Some(`Content-Encoding`(HttpEncodings.gzip))
            responseAs[String] shouldEqual "456"
          }
        } finally file.delete
      }
    }
  }

  "getFromDirectory" should {
    def _getFromDirectory(directory: String) = getFromDirectory(new File(testRoot, directory).getCanonicalPath)

    "reject non-GET requests" in {
      Put() ~> _getFromDirectory("someDir") ~> check { handled shouldEqual false }
    }
    "reject requests to non-existing files" in {
      Get("nonExistentFile") ~> _getFromDirectory("subDirectory") ~> check { handled shouldEqual false }
    }
    "reject requests to directories" in {
      Get("sub") ~> _getFromDirectory("someDir") ~> check { handled shouldEqual false }
    }
    "reject path traversal attempts" in {
      def route(uri: String) =
        mapRequestContext(_.withUnmatchedPath(Path("/" + uri))) { _getFromDirectory("someDir/sub") }

      Get() ~> route("file.html") ~> check { handled shouldEqual true }

      def shouldReject(prefix: String, warnings: Int = 1) =
        try {
          EventFilter.warning(
            start = "File-system path for base",
            occurrences = warnings).intercept {
            Get() ~> route(prefix + "fileA.txt") ~> check {
              handled shouldEqual false
            }
          }
        } catch {
          case err: AssertionError => throw new AssertionError(s"Failure for prefix $prefix", err)
        }

      shouldReject("../")
      shouldReject("%5c../")
      shouldReject("%2e%2e%2f")
      shouldReject("%2e%2e/") // resolved
      shouldReject("..%2f")
      shouldReject("%2e%2e%5c")
      shouldReject("%2e%2e\\")
      shouldReject("..\\")
      shouldReject("\\")
      shouldReject("%5c")
      shouldReject("..%5c")

      // FIXME these don't cause log warnings for some reason
      shouldReject("..%255c", warnings = 0)
      shouldReject("..%c0%af", warnings = 0)
      shouldReject("..%c1%9c", warnings = 0)
    }
    "reject requests whose path can never name a file" in {
      // a percent-encoded NUL decodes into the path segment, but no file-system path may contain it, so
      // canonicalization throws; that must surface as a rejection, not as an error escaping to the exception handler
      def route(uri: String) =
        mapRequestContext(_.withUnmatchedPath(Path("/" + uri))) { _getFromDirectory("someDir") }

      EventFilter.warning(pattern = ".* points to a location that is not part of .*", occurrences = 1).intercept {
        Get() ~> route("na%00ive.txt") ~> check {
          handled shouldEqual false
        }
      }
    }
    "return the file content with the MediaType matching the file extension" in {
      Get("fileA.txt") ~> _getFromDirectory("someDir") ~> check {
        mediaType shouldEqual `text/plain`
        charsetOption shouldEqual Some(HttpCharsets.`UTF-8`)
        responseAs[String] shouldEqual "123"
        val lastModified = new File(testRoot, "someDir/fileA.txt").lastModified()
        headers should contain(`Last-Modified`(DateTime(lastModified)))
      }
    }
    "return the file content with the MediaType matching the file extension (unicode chars in filename)" in {
      Get("sample%20sp%c3%a4ce.PDF") ~> _getFromDirectory("sübdir") ~> check {
        mediaType shouldEqual `application/pdf`
        charsetOption shouldEqual None
        responseAs[String] shouldEqual "This is PDF"
        val lastModified = new File(testRoot, "sübdir/sample späce.PDF").lastModified()
        headers should contain(`Last-Modified`(DateTime(lastModified)))
      }
    }
  }

  "automatic response date" should {
    import java.nio.file.attribute.FileTime
    import java.util.concurrent.Executors
    import java.util.concurrent.atomic.AtomicLong

    import pekko.http.impl.engine.http2.{ Http2Blueprint, NoOpTelemetry }
    import pekko.http.impl.engine.rendering.DateHeaderRendering
    import pekko.http.impl.engine.server.HttpServerBluePrint
    import pekko.http.scaladsl.Http
    import pekko.http.scaladsl.model.HttpProtocols.{ `HTTP/1.1`, `HTTP/2.0` }
    import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ServerSettings }
    import pekko.stream.scaladsl.{ Sink, Source, TLSPlacebo }
    import pekko.stream.testkit.Utils.assertAllStagesStopped

    def primedDate(cachedDate: DateTime): (DateHeaderRendering, AtomicLong) = {
      val now = new AtomicLong(cachedDate.clicks)
      val scheduler =
        new ExplicitlyTriggeredScheduler(system.settings.config, system.log, Executors.defaultThreadFactory())
      val rendering = DateHeaderRendering(scheduler, () => now.get())(system.dispatcher)
      rendering.renderHeaderValue() shouldBe cachedDate.toRfc1123DateTimeString
      (rendering, now)
    }

    def receive(protocol: HttpProtocol, rendering: DateHeaderRendering, route: Route,
        request: HttpRequest): (HttpResponse, String) = {
      val serverSettings = ServerSettings(system)
      val connection = if (protocol == `HTTP/2.0`) {
        val server = Http2Blueprint.serverStack(serverSettings, system.log, telemetry = NoOpTelemetry,
          dateHeaderRendering = rendering).reversed
          .join(Http2Blueprint.handleWithStreamIdHeader(1)(Route.toFunction(route))(system.dispatcher))
        Http2Blueprint.clientStack(ClientConnectionSettings(system), system.log, NoOpTelemetry).join(server)
      } else {
        val server = HttpServerBluePrint(serverSettings, system.log, isSecureConnection = false,
          dateHeaderRendering = rendering).atop(TLSPlacebo()).reversed.join(Route.toFlow(route))
        Http().clientLayer(Host("example.org")).atop(TLSPlacebo()).join(server)
      }
      val result = assertAllStagesStopped {
        Source.single(request).via(connection).mapAsync(1) { response =>
          response.entity.toStrict(routeTestTimeout.duration)
            .map(entity => response -> entity.data.utf8String)(system.dispatcher)
        }.runWith(Sink.head).futureValue
      }
      result._1.protocol shouldBe protocol
      result
    }

    def checkDates(response: HttpResponse, lastModified: DateTime, date: DateTime): Unit = {
      response.headers.collect { case Date(value) => value } shouldBe Seq(date)
      response.headers.collect { case `Last-Modified`(value) => value } shouldBe Seq(lastModified)
    }

    "bound Date and Last-Modified for a future-dated static file over HTTP/1.1" in {
      val http = Http()
      val file = Files.createTempFile("pekko-http-future-mtime", ".txt")
      val host = "127.0.0.1"
      val timeout = routeTestTimeout.duration
      val body = "A report copied from a host with a faster clock."
      val expected = pekko.util.ByteString(body)
      val start = java.time.Instant.now()

      try {
        writeAllText(body, file.toFile)
        Files.setLastModifiedTime(file, FileTime.from(start.plusSeconds(86400)))
        val fileTime = file.toFile.lastModified()
        withClue("Future timestamp read back from the filesystem: ") {
          fileTime should be > start.plusSeconds(3600).toEpochMilli
        }

        val binding = http.newServerAt(host, 0)
          .withSettings(ServerSettings(system).withEnableHttp2(false))
          .bind(getFromFile(file.toFile, ContentTypes.`text/plain(UTF-8)`))
          .awaitResult(timeout)
        try {
          // Allow for the existing one-second Date cache. The future file timestamp is far outside this window.
          val earliestSecond = start.getEpochSecond - 3L

          def exchange(request: HttpRequest, expectedStatus: StatusCode, expectedBody: pekko.util.ByteString)
              : HttpResponse = {
            val response = http.singleRequest(request).awaitResult(timeout)
            val bytes = response.entity.toStrict(timeout).awaitResult(timeout).data
            val latestSecond = java.time.Instant.now().getEpochSecond
            response.protocol shouldBe `HTTP/1.1`
            response.status shouldBe expectedStatus
            bytes shouldBe expectedBody

            response.headers.count(_.is("date")) shouldBe 1
            val date = response.header[Date].getOrElse(fail("Expected Date on the wire")).date
            (date.clicks / 1000L) should be >= earliestSecond
            (date.clicks / 1000L) should be <= latestSecond

            val lastModified = response.header[`Last-Modified`]
            response.headers.count(_.is("last-modified")) shouldBe lastModified.size
            // RFC 9110 section 8.8.2.1: the origin must not advertise a modification time after Date.
            lastModified.foreach { header =>
              (header.date.clicks / 1000L) should be >= earliestSecond
              header.date.clicks should be <= date.clicks
            }
            response
          }

          val get = Get(s"http://$host:${binding.localAddress.getPort}/report.txt")
          val original = exchange(get, StatusCodes.OK, expected)
          original.header[`Last-Modified`].nonEmpty shouldBe true
          val tag = original.header[ETag].getOrElse(fail("Expected the file's validator"))
          // The tag is stable even if clipping the future modification time spans different HTTP-date seconds.
          val revalidated = exchange(get.addHeader(`If-None-Match`(tag.etag)), StatusCodes.NotModified,
            pekko.util.ByteString.empty)
          revalidated.header[ETag] shouldBe Some(tag)
        } finally binding.terminate(timeout).awaitResult(timeout + timeout)
      } finally Files.deleteIfExists(file)
    }

    "reuse the automatic Date rendering within a clock second" in {
      val cachedDate = DateTime(2025, 10, 1, 12, 0, 0)
      val lastModified = DateTime(2025, 10, 1, 12, 0, 10)
      val (rendering, clock) = primedDate(cachedDate)
      val cached = DateHeaderRendering.forLastModified(rendering, cachedDate)

      clock.set(cachedDate.clicks + 250L)
      val sameSecond = DateHeaderRendering.forLastModified(rendering, lastModified)
      (sameSecond should be).theSameInstanceAs(cached)
      sameSecond.renderHeaderPair() shouldBe ("date" -> "Wed, 01 Oct 2025 12:00:00 GMT")

      clock.set(cachedDate.clicks + 1250L)
      val nextSecond = DateHeaderRendering.forLastModified(rendering, lastModified)
      nextSecond.renderHeaderPair() shouldBe ("date" -> "Wed, 01 Oct 2025 12:00:01 GMT")
      rendering.renderHeaderPair() shouldBe ("date" -> "Wed, 01 Oct 2025 12:00:00 GMT")
    }

    for (protocol <- Seq(`HTTP/1.1`, `HTTP/2.0`)) {
      for (conditional <- Seq(false, true)) {
        val expectedStatus = if (conditional) StatusCodes.NotModified else StatusCodes.OK
        s"render a fresh Date for a $protocol ${expectedStatus.intValue} file response if the cache predates its validator" in {
          val file = Files.createTempFile("pekko-http-file-date", ".txt")
          try {
            val body = "An ordinary static file."
            writeAllText(body, file.toFile)
            val renderTime = DateTime.now
            Files.setLastModifiedTime(file, FileTime.fromMillis((renderTime - 1.minute.toMillis).clicks))
            val modifiedAt = DateTime(Files.getLastModifiedTime(file).toMillis)
            val cachedDate = modifiedAt - 1.minute.toMillis
            val (rendering, clock) = primedDate(cachedDate)
            clock.set(renderTime.clicks)
            val request = HttpRequest(uri = "http://example.org/file.txt",
              headers = if (conditional) List(`If-Modified-Since`(modifiedAt)) else Nil)
            val (response, receivedBody) = receive(protocol, rendering,
              getFromFile(file.toFile, ContentTypes.`text/plain(UTF-8)`), request)

            response.status shouldBe expectedStatus
            receivedBody shouldBe (if (conditional) "" else body)
            renderTime should be > modifiedAt
            checkDates(response, modifiedAt, renderTime)
          } finally Files.deleteIfExists(file)
        }
      }

      s"sample the render clock on reuse of the same $protocol response without overriding a supplied Date" in {
        val cachedDate = DateTime(2025, 10, 1, 12, 0, 0)
        val modifiedAt = cachedDate + 1.second.toMillis
        val firstTime = modifiedAt + 1.second.toMillis
        val secondTime = firstTime + 1.second.toMillis
        val (rendering, clock) = primedDate(cachedDate)
        val sharedResponse = HttpResponse(StatusCodes.NotModified, headers = List(`Last-Modified`(modifiedAt)))
        val request = HttpRequest(uri = "http://example.org/file.txt",
          headers = List(`If-Modified-Since`(modifiedAt)))

        clock.set(firstTime.clicks)
        checkDates(receive(protocol, rendering, complete(sharedResponse), request)._1, modifiedAt, firstTime)
        clock.set(secondTime.clicks)
        checkDates(receive(protocol, rendering, complete(sharedResponse), request)._1, modifiedAt, secondTime)
        checkDates(receive(protocol, rendering, complete(sharedResponse.addHeader(Date(firstTime))), request)._1,
          modifiedAt, firstTime)
        val olderResponse = sharedResponse.withHeaders(List(`Last-Modified`(cachedDate)))
        checkDates(receive(protocol, rendering, complete(olderResponse), request)._1, cachedDate, cachedDate)
      }
    }
  }

  "getFromResource" should {
    "reject non-GET requests" in {
      Put() ~> getFromResource("some") ~> check { handled shouldEqual false }
    }
    "reject requests to non-existing resources" in {
      Get() ~> getFromResource("nonExistingResource") ~> check { handled shouldEqual false }
    }
    "reject requests to directory resources" in {
      Get() ~> getFromResource("someDir") ~> check { handled shouldEqual false }
    }
    "reject requests to directory resources with trailing slash" in {
      Get() ~> getFromResource("someDir/") ~> check { handled shouldEqual false }
    }
    "reject requests to directory resources from an archive " in {
      Get() ~> getFromResource("com/typesafe/config") ~> check { handled shouldEqual false }
    }
    "reject requests to directory resources from an archive with trailing slash" in {
      Get() ~> getFromResource("com/typesafe/config/") ~> check { handled shouldEqual false }
    }
    "return the resource from an archive with spaces and umlauts" in {
      // contained within lib/jar with späces.jar
      Get() ~> getFromResource("test-resource.txt") ~> check {
        mediaType shouldEqual `text/plain`
        responseAs[String] shouldEqual "I have spaces, too!"
      }
    }
    "return the resource content with the MediaType matching the file extension" in {
      val route = getFromResource("sample.html")

      def runCheck() =
        Get() ~> route ~> check {
          mediaType shouldEqual `text/html`
          forAtLeast(1, headers) { h =>
            inside(h) {
              case `Last-Modified`(dt) =>
                DateTime(2011, 7, 1) should be < dt
                dt.clicks should be < System.currentTimeMillis()
            }
          }
          responseAs[String] shouldEqual "<p>Lorem ipsum!</p>"
        }

      runCheck()
      runCheck() // additional test to check that no internal state is kept
    }
    "return the resource content from an archive" in {
      Get() ~> getFromResource("com/typesafe/config/Config.class") ~> check {
        mediaType shouldEqual `application/octet-stream`
        responseEntity.toStrict(1.second.dilated).awaitResult(
          1.second.dilated).data.asByteBuffer.getInt shouldEqual 0xCAFEBABE
      }
    }
    "return the resource content from an archive with metadata taken from the archive entry" in {
      val route = getFromResource("com/typesafe/config/Config.class")

      def runCheck() =
        Get() ~> route ~> check {
          val entity = responseEntity.toStrict(1.second.dilated).awaitResult(1.second.dilated)
          entity.contentLength shouldEqual entity.data.length
          header[`Last-Modified`] shouldBe defined
        }

      runCheck()
      runCheck() // the archive is shared between requests, so make sure it is still usable afterwards
    }
    "return the resource content from an archive when the jar file cache is disabled" in {
      val route =
        withSettings(RoutingSettings(system).withUseJarFileCache(false)) {
          getFromResource("com/typesafe/config/Config.class")
        }

      def runCheck() =
        Get() ~> route ~> check {
          val entity = responseEntity.toStrict(1.second.dilated).awaitResult(1.second.dilated)
          entity.contentLength shouldEqual entity.data.length
          entity.data.asByteBuffer.getInt shouldEqual 0xCAFEBABE
        }

      runCheck()
      runCheck() // every request opens and closes the jar file of its own, so make sure that is repeatable
    }
    "return the file content with MediaType 'application/octet-stream' on unknown file extensions" in {
      Get() ~> getFromResource("sample.xyz") ~> check {
        mediaType shouldEqual `application/octet-stream`
        responseAs[String] shouldEqual "XyZ"
      }
    }
    "properly handle zero-byte files" in {
      Get() ~> getFromResource("subDirectory/fileA.txt") ~> check {
        mediaType shouldEqual NoMediaType
        responseAs[String] shouldEqual ""
      }
    }
    "reject resource names containing a '..' segment" in {
      // resolves to sample.html against the directory-backed test class path when not rejected
      Get() ~> getFromResource("subDirectory/../sample.html") ~> check { handled shouldEqual false }
      Get() ~> getFromResource("../sample.html")              ~> check { handled shouldEqual false }
      Get() ~> getFromResource("subDirectory/..")             ~> check { handled shouldEqual false }
    }
    "reject resource names containing a backslash or a NUL character" in {
      Get() ~> getFromResource("subDirectory\\..\\sample.html") ~> check { handled shouldEqual false }
      Get() ~> getFromResource("sample.html\u0000")             ~> check { handled shouldEqual false }
    }
    "serve resource names with a '.' segment" in {
      Get() ~> getFromResource("subDirectory/./fileA.txt") ~> check { handled shouldEqual true }
    }
    "pass resource names containing a '..' segment to the class loader when reject-unsafe-resource-names is off" in {
      Get() ~> withSettings(RoutingSettings(system).withRejectUnsafeResourceNames(false)) {
        getFromResource("subDirectory/../sample.html")
      } ~> check {
        mediaType shouldEqual `text/html`
        responseAs[String] shouldEqual "<p>Lorem ipsum!</p>"
      }
    }
    "reject a '..' segment in the directory name given to getFromResourceDirectory" in {
      Get("sample.html") ~> getFromResourceDirectory("subDirectory/..") ~> check { handled shouldEqual false }
    }
  }

  "getFromResourceDirectory" should {
    "reject requests to non-existing resources" in {
      Get("not/found") ~> getFromResourceDirectory("subDirectory") ~> check { handled shouldEqual false }
    }
    val verify = check {
      mediaType shouldEqual `application/pdf`
      responseAs[String] shouldEqual "123"
    }
    "return the resource content with the MediaType matching the file extension - example 1" in {
      Get("empty.pdf") ~> getFromResourceDirectory("subDirectory") ~> verify
    }
    "return the resource content with the MediaType matching the file extension - example 2" in {
      Get("empty.pdf") ~> getFromResourceDirectory("subDirectory/") ~> verify
    }
    "return the resource content with the MediaType matching the file extension - example 3" in {
      Get("subDirectory/empty.pdf") ~> getFromResourceDirectory("") ~> verify
    }
    "return the resource content from an archive" in {
      Get("Config.class") ~> getFromResourceDirectory("com/typesafe/config") ~> check {
        mediaType shouldEqual `application/octet-stream`
        responseEntity.toStrict(1.second.dilated).awaitResult(
          1.second.dilated).data.asByteBuffer.getInt shouldEqual 0xCAFEBABE
      }
    }
    "reject requests to directory resources" in {
      Get() ~> getFromResourceDirectory("subDirectory") ~> check { handled shouldEqual false }
    }
    "reject requests to directory resources with trailing slash" in {
      Get() ~> getFromResourceDirectory("subDirectory/") ~> check { handled shouldEqual false }
    }
    "reject requests to sub directory resources" in {
      Get("sub") ~> getFromResourceDirectory("someDir") ~> check { handled shouldEqual false }
    }
    "reject requests to sub directory resources with trailing slash" in {
      Get("sub/") ~> getFromResourceDirectory("someDir") ~> check { handled shouldEqual false }
    }
    "reject requests to directory resources from an archive" in {
      Get() ~> getFromResourceDirectory("com/typesafe/config") ~> check { handled shouldEqual false }
    }
    "reject requests to directory resources from an archive with trailing slash" in {
      Get() ~> getFromResourceDirectory("com/typesafe/config/") ~> check { handled shouldEqual false }
    }
  }

  "listDirectoryContents" should {
    val base = testRoot.getPath
    new File(base, "subDirectory/emptySub").mkdir()
    def eraseDateTime(s: String) = s.replaceAll("""\d\d\d\d-\d\d-\d\d \d\d:\d\d:\d\d""", "xxxx-xx-xx xx:xx:xx")
    val settings = RoutingSettings.default.withRenderVanityFooter(false)

    "properly render a simple directory" in {
      Get() ~> withSettings(settings)(listDirectoryContents(base + "/someDir")) ~> check {
        eraseDateTime(responseAs[String]) shouldEqual prep {
          """<html>
            |<head><title>Index of /</title></head>
            |<body>
            |<h1>Index of /</h1>
            |<hr>
            |<pre>
            |<a href="/sub/">sub/</a>             xxxx-xx-xx xx:xx:xx
            |<a href="/fileA.txt">fileA.txt</a>        xxxx-xx-xx xx:xx:xx            3  B
            |<a href="/fileB.xml">fileB.xml</a>        xxxx-xx-xx xx:xx:xx            0  B
            |</pre>
            |<hr>
            |</body>
            |</html>
            |"""
        }
      }
    }
    "properly render a sub directory" in {
      Get("/sub/") ~> withSettings(settings)(listDirectoryContents(base + "/someDir")) ~> check {
        eraseDateTime(responseAs[String]) shouldEqual prep {
          """<html>
            |<head><title>Index of /sub/</title></head>
            |<body>
            |<h1>Index of /sub/</h1>
            |<hr>
            |<pre>
            |<a href="/">../</a>
            |<a href="/sub/file.html">file.html</a>        xxxx-xx-xx xx:xx:xx            0  B
            |</pre>
            |<hr>
            |</body>
            |</html>
            |"""
        }
      }
    }
    "properly render the union of several directories" in {
      Get() ~> withSettings(settings)(listDirectoryContents(base + "/someDir", base + "/subDirectory")) ~> check {
        eraseDateTime(responseAs[String]) shouldEqual prep {
          """<html>
            |<head><title>Index of /</title></head>
            |<body>
            |<h1>Index of /</h1>
            |<hr>
            |<pre>
            |<a href="/emptySub/">emptySub/</a>        xxxx-xx-xx xx:xx:xx
            |<a href="/sub/">sub/</a>             xxxx-xx-xx xx:xx:xx
            |<a href="/empty.pdf">empty.pdf</a>        xxxx-xx-xx xx:xx:xx            3  B
            |<a href="/fileA.txt">fileA.txt</a>        xxxx-xx-xx xx:xx:xx            3  B
            |<a href="/fileB.xml">fileB.xml</a>        xxxx-xx-xx xx:xx:xx            0  B
            |</pre>
            |<hr>
            |</body>
            |</html>
            |"""
        }
      }
    }
    "properly render an empty sub directory with vanity footer" in {
      Get("/emptySub/") ~> listDirectoryContents(base + "/subDirectory") ~> check {
        eraseDateTime(responseAs[String]) shouldEqual prep {
          """<html>
            |<head><title>Index of /emptySub/</title></head>
            |<body>
            |<h1>Index of /emptySub/</h1>
            |<hr>
            |<pre>
            |<a href="/">../</a>
            |</pre>
            |<hr>
            |<div style="width:100%;text-align:right;color:gray">
            |<small>rendered by <a href="https://pekko.apache.org">Pekko Http</a> on xxxx-xx-xx xx:xx:xx</small>
            |</div>
            |</body>
            |</html>
            |"""
        }
      }
    }
    "properly render an empty top-level directory" in {
      Get() ~> withSettings(settings)(listDirectoryContents(base + "/subDirectory/emptySub")) ~> check {
        eraseDateTime(responseAs[String]) shouldEqual prep {
          """<html>
            |<head><title>Index of /</title></head>
            |<body>
            |<h1>Index of /</h1>
            |<hr>
            |<pre>
            |(no files)
            |</pre>
            |<hr>
            |</body>
            |</html>
            |"""
        }
      }
    }
    "properly render a simple directory with a path prefix" in {
      Get("/files/") ~> withSettings(settings)(pathPrefix("files")(listDirectoryContents(base + "/someDir"))) ~> check {
        eraseDateTime(responseAs[String]) shouldEqual prep {
          """<html>
            |<head><title>Index of /files/</title></head>
            |<body>
            |<h1>Index of /files/</h1>
            |<hr>
            |<pre>
            |<a href="/files/sub/">sub/</a>             xxxx-xx-xx xx:xx:xx
            |<a href="/files/fileA.txt">fileA.txt</a>        xxxx-xx-xx xx:xx:xx            3  B
            |<a href="/files/fileB.xml">fileB.xml</a>        xxxx-xx-xx xx:xx:xx            0  B
            |</pre>
            |<hr>
            |</body>
            |</html>
            |"""
        }
      }
    }
    "properly render a sub directory with a path prefix" in {
      Get("/files/sub/")                                               ~> withSettings(settings)(
        pathPrefix("files")(listDirectoryContents(base + "/someDir"))) ~> check {
        eraseDateTime(responseAs[String]) shouldEqual prep {
          """<html>
            |<head><title>Index of /files/sub/</title></head>
            |<body>
            |<h1>Index of /files/sub/</h1>
            |<hr>
            |<pre>
            |<a href="/files/">../</a>
            |<a href="/files/sub/file.html">file.html</a>        xxxx-xx-xx xx:xx:xx            0  B
            |</pre>
            |<hr>
            |</body>
            |</html>
            |"""
        }
      }
    }
    "properly render an empty top-level directory with a path prefix" in {
      Get("/files/")                                                                 ~> withSettings(settings)(
        pathPrefix("files")(listDirectoryContents(base + "/subDirectory/emptySub"))) ~> check {
        eraseDateTime(responseAs[String]) shouldEqual prep {
          """<html>
            |<head><title>Index of /files/</title></head>
            |<body>
            |<h1>Index of /files/</h1>
            |<hr>
            |<pre>
            |(no files)
            |</pre>
            |<hr>
            |</body>
            |</html>
            |"""
        }
      }
    }
    "reject requests to file resources" in {
      Get() ~> listDirectoryContents(base + "subDirectory/empty.pdf") ~> check { handled shouldEqual false }
    }

    "reject path traversal attempts" in {
      def _listDirectoryContents(directory: String) =
        listDirectoryContents(new File(testRoot, directory).getCanonicalPath)
      def route(uri: String) =
        mapRequestContext(_.withUnmatchedPath(Path("/" + uri)).mapRequest(_.withUri("/" + uri))) {
          _listDirectoryContents("someDir/sub")
        }

      Get() ~> route("") ~> check {
        handled shouldEqual true
      }

      def shouldReject(prefix: String, warnings: Int = 2) = // FIXME these generate two log entries per request for some reason
        try {
          EventFilter.warning(start = "File-system path for base", occurrences = warnings).intercept {
            Get() ~> route(prefix) ~> check {
              handled shouldEqual false
            }
          }
        } catch {
          case err: AssertionError => throw new AssertionError(s"Failure for prefix $prefix", err)
        }

      shouldReject("../") // resolved
      shouldReject("%5c../")
      shouldReject("%2e%2e%2f")
      shouldReject("%2e%2e/") // resolved
      shouldReject("..%2f")
      shouldReject("%2e%2e%5c")
      shouldReject("%2e%2e\\")
      shouldReject("..\\")
      shouldReject("\\")
      shouldReject("%5c")
      shouldReject("..%5c")

      // FIXME these do not cause log entries for some reason
      shouldReject("..%255c", warnings = 0)
      shouldReject("..%c0%af", warnings = 0)
      shouldReject("..%c1%9c", warnings = 0)
    }

    "escape HTML in directory listing text and quoted link attributes" in {
      // Supply a file name without opening a path: not every filesystem allows all five characters.
      val listingFile = new File("directory-listing-test.txt") {
        override def getName: String = "<b>&\"'.txt"
        override def isDirectory: Boolean = false
        override def lastModified(): Long = 0L
        override def length(): Long = 0L
      }
      val listing = DirectoryListing("/base<&\"'>/nested/", isRoot = false, files = List(listingFile))
      implicit val marshaller = DirectoryListing.directoryMarshaller(renderVanityFooter = false)

      Get() ~> complete(listing) ~> check {
        val body = responseAs[String]
        body should include("<title>Index of /base&lt;&amp;&quot;&#39;&gt;/nested/</title>")
        body should include("<h1>Index of /base&lt;&amp;&quot;&#39;&gt;/nested/</h1>")
        // in a link `<`, `>` and `"` are percent-encoded; `&` and `'` are allowed in a path and are escaped
        body should include("""<a href="/base%3C&amp;%22&#39;%3E/">../</a>""")
        body should include(
          """<a href="/base%3C&amp;%22&#39;%3E/nested/%3Cb%3E&amp;%22&#39;.txt">&lt;b&gt;&amp;&quot;&#39;.txt</a>""")
        (body should not).include("<b>")
      }
    }

    "render links to the same host" in {
      def links = "href=\"([^\"]*)\"".r.findAllMatchIn(responseAs[String]).map(_.group(1)).toList
      def listing = withSettings(settings)(listDirectoryContents(base + "/someDir"))

      // the matched path ends with a slash
      val rootLinks = List("/sub/", "/fileA.txt", "/fileB.xml")
      Get("/")           ~> pathSingleSlash(listing)             ~> check { links shouldEqual rootLinks }
      Get("/files/")     ~> path("files" ~ Slash)(listing)       ~> check { links shouldEqual rootLinks.map("/files" + _) }
      Get("/files/sub/") ~> pathPrefix("files" ~ Slash)(listing) ~> check {
        links shouldEqual List("/files/", "/files/sub/file.html")
      }
      Get("/") ~> pathSingleSlash(withSettings(settings)(getFromBrowseableDirectory(base + "/someDir"))) ~> check {
        links shouldEqual rootLinks
      }

      // the request path starts with two slashes
      Get("http://example.com//sub/") ~> listing ~> check {
        links shouldEqual List("/.//", "/.//sub/file.html")
        links.map(Uri(_).resolvedAgainst("http://example.com//sub/").toString) shouldEqual
        List("http://example.com//", "http://example.com//sub/file.html")
      }
      Get("http://example.com///sub/") ~> listing ~> check {
        links shouldEqual List("/.///", "/.///sub/file.html")
      }
      Get("http://example.com//sub/") ~> rawPathPrefix(Slash)(listing) ~> check {
        links shouldEqual List("/.//", "/.//sub/file.html")
      }
    }

    "percent-encode file names and paths in directory listing links" in {
      // Supply the names without opening a path: `?` is not allowed in file names on every filesystem.
      def entry(name: String, directory: Boolean = false) =
        new File(name) {
          override def getName: String = name
          override def isDirectory: Boolean = directory
          override def lastModified(): Long = 0L
          override def length(): Long = 0L
        }
      val files = List("a#b.txt", "a?b.txt", "a%b.txt", "a%20b.txt", "a b.txt", "\u00e4&b.txt").map(entry(_)) :+
        entry("d#1", directory = true)
      val listing = DirectoryListing("/files/sub dir#1/100%/", isRoot = false, files = files)
      implicit val marshaller = DirectoryListing.directoryMarshaller(renderVanityFooter = false)

      Get() ~> complete(listing) ~> check {
        val body = responseAs[String]
        // the text is not percent-encoded
        body should include("<h1>Index of /files/sub dir#1/100%/</h1>")
        body should include("""<a href="/files/sub%20dir%231/">../</a>""")
        body should include("""<a href="/files/sub%20dir%231/100%25/a%23b.txt">a#b.txt</a>""")
        body should include("""<a href="/files/sub%20dir%231/100%25/a%3Fb.txt">a?b.txt</a>""")
        body should include("""<a href="/files/sub%20dir%231/100%25/a%25b.txt">a%b.txt</a>""")
        body should include("""<a href="/files/sub%20dir%231/100%25/a%2520b.txt">a%20b.txt</a>""")
        body should include("""<a href="/files/sub%20dir%231/100%25/a%20b.txt">a b.txt</a>""")
        body should include("<a href=\"/files/sub%20dir%231/100%25/%C3%A4&amp;b.txt\">\u00e4&amp;b.txt</a>")
        body should include("""<a href="/files/sub%20dir%231/100%25/d%231/">d#1/</a>""")
      }
    }

    "keep the percent-encoding of the matched path in directory listing links" in {
      val listing = DirectoryListing("/my%20files/sub dir/", isRoot = false, files = Nil)
      implicit val marshaller = DirectoryListing.directoryMarshaller(renderVanityFooter = false)

      Get() ~> complete(listing) ~> check {
        responseAs[String] should include("""<a href="/my%20files/">../</a>""")
      }
    }

    "render directory listing links that lead to the listed files and directories" in {
      // Only characters that are valid in file names on Windows, macOS and Linux.
      val dir = Files.createTempDirectory("pekko-listing-links").toFile
      val subDir = new File(dir, "sub #1%")
      try {
        subDir.mkdir() shouldEqual true
        writeAllText("top", new File(dir, "a#b 100%.txt"))
        writeAllText("nested", new File(subDir, "c#d %41.txt"))
        val route = withSettings(settings)(pathPrefix("my files")(getFromBrowseableDirectory(dir.getAbsolutePath)))
        def hrefs(body: String): List[String] = "<a href=\"([^\"]*)\">".r.findAllMatchIn(body).map(_.group(1)).toList

        Get("/my%20files/") ~> route ~> check {
          hrefs(responseAs[String]) shouldEqual List("/my%20files/sub%20%231%25/", "/my%20files/a%23b%20100%25.txt")
        }
        Get("/my%20files/a%23b%20100%25.txt") ~> route ~> check { responseAs[String] shouldEqual "top" }
        Get("/my%20files/sub%20%231%25/")     ~> route ~> check {
          hrefs(responseAs[String]) shouldEqual
          List("/my%20files/", "/my%20files/sub%20%231%25/c%23d%20%2541.txt")
        }
        Get("/my%20files/sub%20%231%25/c%23d%20%2541.txt") ~> route ~> check { responseAs[String] shouldEqual "nested" }
      } finally {
        Option(subDir.listFiles()).foreach(_.foreach(_.delete()))
        subDir.delete()
        Option(dir.listFiles()).foreach(_.foreach(_.delete()))
        dir.delete()
      }
    }

    "escape HTML special characters in file names to prevent XSS" in {
      // Only test characters that are valid in filenames on all platforms (Windows, macOS, Linux).
      // Windows forbids " < > | : * ? \ / in filenames.
      val dir = Files.createTempDirectory("pekko-xss-test").toFile
      try {
        writeAllText("ampersand", new File(dir, "a&b.txt"))
        writeAllText("apostrophe", new File(dir, "a'b.txt"))
        Get() ~> withSettings(settings)(listDirectoryContents(dir.getAbsolutePath)) ~> check {
          val body = responseAs[String]
          body should include("a&amp;b.txt")
          (body should not).include("a&b.txt")
          body should include("a&#39;b.txt")
          (body should not).include("a'b.txt")
        }
      } finally {
        dir.listFiles().foreach(_.delete())
        dir.delete()
      }
    }

  }

  def prep(s: String) = s.stripMarginWithNewline("\n")
}
