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

package org.apache.pekko.http.scaladsl.server.directives

import java.io.File
import java.nio.file.{ Files, NoSuchFileException, Path }
import java.util.Comparator

import scala.concurrent.{ Await, Future }
import scala.concurrent.duration._
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.NotUsed
import pekko.http.scaladsl.model.{ Multipart, _ }
import pekko.http.scaladsl.server.{ ExceptionHandler, MissingFormFieldRejection, Route, RoutingSpec }
import pekko.http.scaladsl.testkit.RouteTestTimeout
import pekko.stream.IOOperationIncompleteException
import pekko.stream.scaladsl.Source
import pekko.testkit._
import pekko.util.ByteString

import org.scalatest.concurrent.Eventually
import org.scalatest.time.{ Seconds, Span }

class FileUploadDirectivesSpec extends RoutingSpec with Eventually {

  import pekko.http.ccompat.ImplicitUtils._

  // tests touches filesystem, so reqs may take longer than the default of 1.second to complete
  implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(6.seconds.dilated)

  // an empty upload and a one-byte control case, which shows that the streamed body is actually consumed
  private val SmallPayloads = Seq("an empty" -> ByteString.empty, "a one-byte" -> ByteString("x"))
  private val SmallFileInfo = FileInfo("fieldName", "small.txt", ContentTypes.`text/plain(UTF-8)`)

  "the storeUploadedFile directive" should {
    val data = s"<int>${"42" * 1000000}</int>" // ~2MB of data

    for {
      (description, payload) <- SmallPayloads
      entityType <- Seq("strict", "streamed")
    } s"store $description file from a $entityType multipart input" in withTempDirectory { directory =>
      val destination = directory.resolve("upload.dat")
      Post("/", smallFileUpload(entityType, payload)) ~>
      storeUploadedFile("fieldName", _ => destination.toFile) { (info, file) =>
        complete(s"$info stored at ${file.getPath}")
      } ~> check {
        status shouldEqual StatusCodes.OK
        responseAs[String] shouldEqual s"$SmallFileInfo stored at $destination"
        Files.isRegularFile(destination) shouldEqual true
        ByteString.fromArray(Files.readAllBytes(destination)) shouldEqual payload
      }
    }

    "propagate the I/O failure when the destination cannot be opened" in {
      checkMissingDestination { file =>
        storeUploadedFile(SmallFileInfo.fieldName, _ => file) { (_, _) => complete(StatusCodes.OK) }
      }
    }

    def withUpload(entityType: String, formDataUpload: Multipart.FormData) =
      s"for $entityType" should {
        s"write a posted file to a temporary file on disk from $entityType entity" in {
          @volatile var file: Option[File] = None

          def tempDest(fileInfo: FileInfo): File = {
            val dest = Files.createTempFile("http-FileUploadDirectivesSpec", ".tmp").toFile
            file = Some(dest)
            dest
          }

          try {
            Post("/", formDataUpload) ~>
            storeUploadedFile("fieldName", tempDest) { (info, tmpFile) =>
              complete(info.toString)
            } ~> check {
              file.isDefined shouldEqual true
              responseAs[String] shouldEqual FileInfo("fieldName", "age.xml", ContentTypes.`text/xml(UTF-8)`).toString
              read(file.get) shouldEqual data
            }
          } finally {
            file.foreach(_.delete())
          }
        }

        "fail when file cannot be written" in {
          val path = new MockFailingWritePath

          val route =
            storeUploadedFile("fieldName", _ => path.toFile) { (info, tmpFile) =>
              complete(info.toString)
            }
          Post("/", formDataUpload) ~> Route.seal(route) ~> check {
            status shouldEqual StatusCodes.InternalServerError
          }
        }
      }

    withUpload(
      "strict",
      Multipart.FormData(Multipart.FormData.BodyPart.Strict(
        "fieldName",
        HttpEntity(ContentTypes.`text/xml(UTF-8)`, data),
        Map("filename" -> "age.xml"))))

    withUpload(
      "streamed",
      Multipart.FormData(Multipart.FormData.BodyPart(
        "fieldName",
        HttpEntity.IndefiniteLength(ContentTypes.`text/xml(UTF-8)`, inChunks(data)),
        Map("filename" -> "age.xml"))))
  }

  "the storeUploadedFiles directive" should {
    val txt = "42" * 1000000 // ~2MB of data
    val xml = s"<int>$txt</int>" // ~2MB of data

    for {
      (description, payload) <- SmallPayloads
      entityType <- Seq("strict", "streamed")
    } s"store $description file from a $entityType multipart input" in withTempDirectory { directory =>
      val destination = directory.resolve(SmallFileInfo.fileName)
      Post("/", smallFileUpload(entityType, payload)) ~>
      storeUploadedFiles("fieldName", info => directory.resolve(info.fileName).toFile) { files =>
        complete(files.map { case (info, file) => s"$info stored at ${file.getPath}" }.mkString("\n"))
      } ~> check {
        status shouldEqual StatusCodes.OK
        responseAs[String] shouldEqual s"$SmallFileInfo stored at $destination"
        Files.isRegularFile(destination) shouldEqual true
        ByteString.fromArray(Files.readAllBytes(destination)) shouldEqual payload
      }
    }

    "propagate the I/O failure when the destination cannot be opened" in {
      checkMissingDestination { file =>
        storeUploadedFiles(SmallFileInfo.fieldName, _ => file) { _ => complete(StatusCodes.OK) }
      }
    }

    for (entityType <- Seq("strict", "streamed"))
      s"reject a $entityType multipart input if the field name is missing" in {
        Post("/", smallFileUpload(entityType, ByteString("x"))) ~>
        storeUploadedFiles("missing", _ => fail("no file should be stored")) { _ =>
          complete(StatusCodes.OK)
        } ~> check {
          rejection shouldEqual MissingFormFieldRejection("missing")
        }
      }

    def withUpload(entityType: String, formDataUpload: Multipart.FormData) = {
      s"for $entityType" should {
        s"write all posted files to a temporary file on disk from $entityType entity" in {
          @volatile var files: Seq[File] = Nil

          def tempDest(fileInfo: FileInfo): File = {
            val dest = Files.createTempFile("http-FileUploadDirectivesSpec", ".tmp").toFile
            files = files :+ dest
            dest
          }

          try {
            Post("/", formDataUpload) ~> {
              storeUploadedFiles("fieldName", tempDest) { fields =>
                val content = fields.foldLeft("") {
                  case (acc, (fileInfo, tmpFile)) =>
                    acc + read(tmpFile)
                }
                complete(content)
              }
            } ~> check {
              val response = responseAs[String]
              response shouldEqual files.map(read).mkString
              response shouldEqual txt + xml
            }
          } finally {
            files.foreach(_.delete())
          }
        }

        "fail when file cannot be written" in {
          val path = new MockFailingWritePath

          val route =
            storeUploadedFiles("fieldName", _ => path.toFile) { infos =>
              complete(infos.mkString(", "))
            }
          Post("/", formDataUpload) ~> Route.seal(route) ~> check {
            status shouldEqual StatusCodes.InternalServerError
          }
        }

      }
    }

    withUpload(
      "strict",
      Multipart.FormData(
        Multipart.FormData.BodyPart.Strict(
          "fieldName",
          HttpEntity(ContentTypes.`text/plain(UTF-8)`, txt),
          Map("filename" -> "age.txt")),
        Multipart.FormData.BodyPart.Strict(
          "fieldName",
          HttpEntity(ContentTypes.`text/xml(UTF-8)`, xml),
          Map("filename" -> "age.xml"))))

    withUpload(
      "streamed",
      Multipart.FormData(
        Multipart.FormData.BodyPart(
          "fieldName",
          HttpEntity.IndefiniteLength(ContentTypes.`text/plain(UTF-8)`, inChunks(txt)),
          Map("filename" -> "age.txt")),
        Multipart.FormData.BodyPart(
          "fieldName",
          HttpEntity.IndefiniteLength(ContentTypes.`text/xml(UTF-8)`, inChunks(xml)),
          Map("filename" -> "age.xml"))))
  }

  "the fileUpload directive" should {

    def echoAsAService =
      extractRequestContext { ctx =>
        fileUpload("field1") {
          case (info, bytes) =>
            // stream the bytes somewhere
            val allBytesF = bytes.runFold(ByteString.empty) { (all, bytes) => all ++ bytes }

            // sum all individual file sizes
            onSuccess(allBytesF) { allBytes =>
              complete(allBytes)
            }
        }
      }

    def streamingEcho =
      fileUpload("field2") {
        case (_, bytes) =>
          complete(HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, bytes))
      }

    "echo a strict file upload" in {
      val route = echoAsAService

      val str1 = "some data"
      val multipartForm =
        Multipart.FormData(Multipart.FormData.BodyPart.Strict(
          "field1",
          HttpEntity(ContentTypes.`text/plain(UTF-8)`, str1),
          Map("filename" -> "data1.txt")))

      Post("/", multipartForm) ~> route ~> check {
        status shouldEqual StatusCodes.OK
        responseAs[String] shouldEqual str1
      }
    }

    "echo a streaming file upload" in {
      val snip = "Asdfasdfasdfasdf"
      val payload = Source(List.fill(100)(ByteString(snip)))

      val multipartForm =
        Multipart.FormData(
          Multipart.FormData.BodyPart(
            "field2",
            HttpEntity.IndefiniteLength(ContentTypes.`text/plain(UTF-8)`, payload),
            Map("filename" -> "data2.txt")))

      Post("/", multipartForm) ~> streamingEcho ~> check {
        status shouldEqual StatusCodes.OK
        responseAs[String] shouldEqual (snip * 100)
      }
    }

    "echo a streaming file upload when there are other parts before and after it" in {
      val snip = "Asdfasdfasdfasdf"
      val payload = Source(List.fill(100)(ByteString(snip)))

      val multipartForm =
        Multipart.FormData(
          Multipart.FormData.BodyPart(
            "field1",
            HttpEntity.IndefiniteLength(ContentTypes.`text/plain(UTF-8)`,
              Source(List.fill(100)(ByteString("field1data")))),
            Map("filename" -> "data1.txt")),
          Multipart.FormData.BodyPart(
            "field2",
            HttpEntity.IndefiniteLength(ContentTypes.`text/plain(UTF-8)`, payload),
            Map("filename" -> "data2.txt")),
          Multipart.FormData.BodyPart(
            "field3",
            HttpEntity.IndefiniteLength(ContentTypes.`text/plain(UTF-8)`,
              Source(List.fill(100)(ByteString("field3data")))),
            Map("filename" -> "data3.txt")))

      Post("/", multipartForm) ~> streamingEcho ~> check {
        status shouldEqual StatusCodes.OK
        responseAs[String] shouldEqual (snip * 100)
      }
    }

    "echo the first file upload if multiple with the same name are posted" in {
      val route = echoAsAService

      val str1 = "some data"
      val str2 = "other data"
      val multipartForm =
        Multipart.FormData(
          Multipart.FormData.BodyPart.Strict(
            "field1",
            HttpEntity(ContentTypes.`text/plain(UTF-8)`, str1),
            Map("filename" -> "data1.txt")),
          Multipart.FormData.BodyPart.Strict(
            "field1",
            HttpEntity(ContentTypes.`text/plain(UTF-8)`, str2),
            Map("filename" -> "data2.txt")))

      Post("/", multipartForm) ~> route ~> check {
        status shouldEqual StatusCodes.OK
        responseAs[String] shouldEqual str1
      }

    }

    "reject the file upload if the field name is missing" in {
      val route =
        extractRequestContext { ctx =>
          fileUpload("missing") {
            case (info, bytes) =>
              // stream the bytes somewhere
              val allBytesF = bytes.runFold(ByteString.empty) { (all, bytes) => all ++ bytes }

              // sum all individual file sizes
              onSuccess(allBytesF) { allBytes =>
                complete(allBytes)
              }
          }
        }

      val str1 = "some data"
      val multipartForm =
        Multipart.FormData(Multipart.FormData.BodyPart.Strict(
          "field1",
          HttpEntity(ContentTypes.`text/plain(UTF-8)`, str1),
          Map("filename" -> "data1.txt")))

      Post("/", multipartForm) ~> route ~> check {
        rejection shouldEqual MissingFormFieldRejection("missing")
      }

    }

    "not cancel the stream after providing the expected part" in {
      val route = echoAsAService
      val str1 = "some data"

      @volatile var secondWasFullyRead = false
      val secondSource =
        Source.fromIterator(() => Iterator.from(1))
          .take(100)
          .map { i =>
            if (i == 100) secondWasFullyRead = true
            pekko.util.ByteString("abcdefghij")
          }

      val multipartForm =
        Multipart.FormData(
          Source(
            Vector(
              Multipart.FormData.BodyPart.Strict(
                "field1",
                HttpEntity(str1),
                Map("filename" -> "data1.txt")),
              Multipart.FormData.BodyPart(
                "field2",
                HttpEntity.IndefiniteLength(ContentTypes.`application/octet-stream`, secondSource)))))

      Post("/", multipartForm) ~> route ~> check {
        status shouldEqual StatusCodes.OK
        responseAs[String] shouldEqual str1
        eventually {
          secondWasFullyRead shouldEqual true
        }
      }
    }

    "not be head-of-line-blocked if there is another big part before the part we are interested in" in {
      val route = echoAsAService
      val str1 = "some data"

      val firstSource =
        Source.repeat(ByteString("abcdefghij" * 100))
          .take(1000) // 1MB

      val multipartForm =
        Multipart.FormData(
          Source(
            Vector(
              // big part comes before the one we are interested in
              Multipart.FormData.BodyPart(
                "field2",
                HttpEntity.IndefiniteLength(ContentTypes.`application/octet-stream`, firstSource)),
              Multipart.FormData.BodyPart.Strict(
                "field1",
                HttpEntity(str1),
                Map("filename" -> "data1.txt")))))

      Post("/", multipartForm) ~> route ~> check {
        status shouldEqual StatusCodes.OK
        responseAs[String] shouldEqual str1
      }
    }
  }

  "the fileUploadAll directive" should {

    def echoAsAService =
      extractRequestContext { ctx =>
        fileUploadAll("field1") { files =>
          complete {
            Future.traverse(files) { // all the files can be processed in parallel because they are buffered on disk
              case (info, bytes) =>
                // concatenate all data from a single
                bytes.runFold(ByteString.empty)(_ ++ _)
            }.map(_.reduce(_ ++ _)) // and then from all files
          }
        }
      }

    "stream the file upload" in {
      val route = echoAsAService

      val str1 = "some data"
      val multipartForm =
        Multipart.FormData(Multipart.FormData.BodyPart.Strict(
          "field1",
          HttpEntity(ContentTypes.`text/plain(UTF-8)`, str1),
          Map("filename" -> "data1.txt")))

      Post("/", multipartForm) ~> route ~> check {
        status shouldEqual StatusCodes.OK
        responseAs[String] shouldEqual str1
      }

    }

    "remove the buffered file after its source is consumed while the actor system is running" in {
      val separateSystem = pekko.actor.ActorSystem("file-upload-all-consumption-spec")
      try {
        val marker = UploadTempFiles(separateSystem).create()
        val directory = marker.getParentFile
        Files.delete(marker.toPath)

        val payload = ByteString("small upload")
        val route = fileUploadAll(SmallFileInfo.fieldName) { files =>
          files should have size 1
          val (info, bytes) = files.head
          info shouldEqual SmallFileInfo
          complete(HttpEntity(info.contentType, bytes))
        }
        val waitTime = 6.seconds.dilated
        val send = Route.toFunction(route)(separateSystem)
        val response = Await.result(send(Post("/", smallFileUpload("strict", payload))), waitTime)
        response.status shouldEqual StatusCodes.OK

        // The response source has not been materialized, so the upload must still be on disk.
        val buffered = Option(directory.listFiles()).toList.flatten
        buffered should have size 1
        val file = buffered.head
        file.isFile shouldBe true

        val mat = pekko.stream.SystemMaterializer(separateSystem).materializer
        Await.result(response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _)(mat), waitTime) shouldEqual payload
        eventually(timeout(waitTime)) {
          file.exists() shouldBe false
        }
        separateSystem.whenTerminated.isCompleted shouldBe false
      } finally Await.ready(separateSystem.terminate(), 10.seconds.dilated)
    }

    val str1 = "42" * 1000000 // ~2MB of data
    val str2 = "23" * 1000000 // ~2MB of data

    def withUpload(entityType: String, formDataUpload: Multipart.FormData) =
      s"stream all file uploads if multiple with the same name are posted as $entityType entities" in {
        val route = echoAsAService

        Post("/", formDataUpload) ~> route ~> check {
          status shouldEqual StatusCodes.OK
          responseAs[String] shouldEqual (str1 + str2)
        }
      }
    withUpload(
      "strict",
      Multipart.FormData(
        Multipart.FormData.BodyPart.Strict(
          "field1",
          HttpEntity(ContentTypes.`text/plain(UTF-8)`, str1),
          Map("filename" -> "data1.txt")),
        Multipart.FormData.BodyPart.Strict(
          "field1",
          HttpEntity(ContentTypes.`text/plain(UTF-8)`, str2),
          Map("filename" -> "data2.txt"))))

    withUpload(
      "streamed",
      Multipart.FormData(
        Multipart.FormData.BodyPart(
          "field1",
          HttpEntity.IndefiniteLength(ContentTypes.`text/plain(UTF-8)`, inChunks(str1)),
          Map("filename" -> "data1.txt")),
        Multipart.FormData.BodyPart(
          "field1",
          HttpEntity.IndefiniteLength(ContentTypes.`text/plain(UTF-8)`, inChunks(str2)),
          Map("filename" -> "data2.txt"))))

    "reject the file upload if the field name is missing" in {
      val route = fileUploadAll("missing") { files =>
        complete(files.size.toString)
      }

      val str1 = "some data"
      val multipartForm =
        Multipart.FormData(Multipart.FormData.BodyPart.Strict(
          "field1",
          HttpEntity(ContentTypes.`text/plain(UTF-8)`, str1),
          Map("filename" -> "data1.txt")))

      Post("/", multipartForm) ~> route ~> check {
        rejection shouldEqual MissingFormFieldRejection("missing")
      }

    }

    "collect its temporary files in a single directory" in {
      // the directory is removed by a CoordinatedShutdown task when the actor system terminates, instead of
      // registering every single uploaded file with `File.deleteOnExit`, which the JVM would remember for the
      // lifetime of the process
      val uploadTempFiles = UploadTempFiles(system)
      val first = uploadTempFiles.create()
      val second = uploadTempFiles.create()
      try {
        first.getParentFile.getName should startWith("pekko-http-uploads")
        second.getParentFile shouldEqual first.getParentFile
        (first should not).equal(second)
      } finally {
        first.delete()
        second.delete()
      }
    }

    "recreate its temporary directory when it was removed while the server runs" in {
      val uploadTempFiles = UploadTempFiles(system)
      val first = uploadTempFiles.create()
      val directory = first.getParentFile
      first.delete()
      Files.delete(directory.toPath) // a temp-file reaper may remove the directory whenever it is empty
      val second = uploadTempFiles.create()
      second.getParentFile shouldEqual directory
      second.delete()
    }

    "remove its temporary directory when the actor system terminates" in {
      val separateSystem = pekko.actor.ActorSystem("upload-temp-files-cleanup-spec")
      val file = UploadTempFiles(separateSystem).create()
      val directory = file.getParentFile
      directory.exists() shouldBe true
      Await.ready(separateSystem.terminate(), 10.seconds.dilated)
      eventually(timeout(Span(3, Seconds))) {
        directory.exists() shouldBe false
      }
    }

  }

  private def checkMissingDestination(routeFor: File => Route): Unit =
    withTempDirectory { directory =>
      val destination = directory.resolve("missing-directory").resolve("upload.dat")
      val handleFailure = handleExceptions(ExceptionHandler {
        case e: IOOperationIncompleteException if e.getCause.isInstanceOf[NoSuchFileException] =>
          complete(StatusCodes.ServiceUnavailable)
      })
      Post("/", smallFileUpload("strict", ByteString("x"))) ~> handleFailure(routeFor(destination.toFile)) ~> check {
        status shouldEqual StatusCodes.ServiceUnavailable
      }
    }

  private def smallFileUpload(entityType: String, payload: ByteString): Multipart.FormData = {
    val contentType = SmallFileInfo.contentType
    val entity: BodyPartEntity = entityType match {
      case "strict"   => HttpEntity.Strict(contentType, payload)
      case "streamed" =>
        HttpEntity.IndefiniteLength(contentType, if (payload.isEmpty) Source.empty else Source.single(payload))
    }
    Multipart.FormData(
      Multipart.FormData.BodyPart(SmallFileInfo.fieldName, entity, Map("filename" -> SmallFileInfo.fileName)))
  }

  /** Runs `body` with a fresh temporary directory; cleanup errors never hide a failure of `body`. */
  private def withTempDirectory[T](body: Path => T): T = {
    val directory = Files.createTempDirectory("http-FileUploadDirectivesSpec")
    var failure: Throwable = null
    try body(directory)
    catch {
      case t: Throwable =>
        failure = t
        throw t
    } finally {
      try deleteRecursively(directory)
      catch {
        case NonFatal(e) => if (failure ne null) failure.addSuppressed(e) else throw e
      }
    }
  }

  private def deleteRecursively(directory: Path): Unit = {
    val paths = Files.walk(directory)
    try {
      val deepestFirst = paths.sorted(Comparator.reverseOrder[Path]()).iterator()
      while (deepestFirst.hasNext) Files.deleteIfExists(deepestFirst.next())
    } finally paths.close()
  }

  private def read(file: File): String = {
    val source = scala.io.Source.fromFile(file, "UTF-8")
    try {
      source.mkString
    } finally {
      source.close()
    }
  }

  private def inChunks(input: String, chunkSize: Int = 10000): Source[ByteString, NotUsed] =
    Source.fromIterator(() => input.grouped(10000).map(ByteString(_)))
}

/** Mock Path implementation that allows to create a FileChannel that fails writes */
class MockFailingWritePath extends java.nio.file.Path { selfPath =>
  import java.{ lang, util }
  import java.net.URI
  import java.nio.{ ByteBuffer, MappedByteBuffer }
  import java.nio.channels.{ FileChannel, FileLock, ReadableByteChannel, SeekableByteChannel, WritableByteChannel }
  import java.nio.file.{
    AccessMode,
    CopyOption,
    DirectoryStream,
    FileStore,
    FileSystem,
    LinkOption,
    OpenOption,
    Path,
    PathMatcher,
    WatchEvent,
    WatchKey,
    WatchService
  }
  import java.nio.file.attribute.{ BasicFileAttributes, FileAttribute, FileAttributeView, UserPrincipalLookupService }
  import java.nio.file.spi.FileSystemProvider

  override def getFileSystem: FileSystem =
    new FileSystem {
      override def provider(): FileSystemProvider = new FileSystemProvider {
        override def getScheme: String = ???
        override def newFileSystem(uri: URI, env: util.Map[String, ?]): FileSystem = ???
        override def getFileSystem(uri: URI): FileSystem = ???
        override def getPath(uri: URI): Path = ???
        override def newByteChannel(
            path: Path, options: util.Set[? <: OpenOption], attrs: FileAttribute[?]*): SeekableByteChannel = ???
        override def newDirectoryStream(dir: Path, filter: DirectoryStream.Filter[? >: Path]): DirectoryStream[Path] =
          ???
        override def createDirectory(dir: Path, attrs: FileAttribute[?]*): Unit = ???
        override def delete(path: Path): Unit = ()
        override def copy(source: Path, target: Path, options: CopyOption*): Unit = ???
        override def move(source: Path, target: Path, options: CopyOption*): Unit = ???
        override def isSameFile(path: Path, path2: Path): Boolean = ???
        override def isHidden(path: Path): Boolean = ???
        override def getFileStore(path: Path): FileStore = ???
        override def checkAccess(path: Path, modes: AccessMode*): Unit = ???
        override def getFileAttributeView[V <: FileAttributeView](
            path: Path, `type`: Class[V], options: LinkOption*): V = ???
        override def readAttributes[A <: BasicFileAttributes](path: Path, `type`: Class[A], options: LinkOption*): A =
          ???
        override def readAttributes(path: Path, attributes: String, options: LinkOption*): util.Map[String, AnyRef] =
          ???
        override def setAttribute(path: Path, attribute: String, value: Any, options: LinkOption*): Unit = ???
        override def newFileChannel(
            path: Path, options: util.Set[? <: OpenOption], attrs: FileAttribute[?]*): FileChannel =
          new FileChannel {
            override def read(dst: ByteBuffer): Int = ???
            override def read(dsts: Array[ByteBuffer], offset: Int, length: Int): Long = ???
            override def write(src: ByteBuffer): Int = throw new RuntimeException
            override def write(srcs: Array[ByteBuffer], offset: Int, length: Int): Long = throw new RuntimeException
            override def position(): Long = ???
            override def position(newPosition: Long): FileChannel = ???
            override def size(): Long = ???
            override def truncate(size: Long): FileChannel = ???
            override def force(metaData: Boolean): Unit = ???
            override def transferTo(position: Long, count: Long, target: WritableByteChannel): Long = ???
            override def transferFrom(src: ReadableByteChannel, position: Long, count: Long): Long = ???
            override def read(dst: ByteBuffer, position: Long): Int = ???
            override def write(src: ByteBuffer, position: Long): Int = ???
            override def map(mode: FileChannel.MapMode, position: Long, size: Long): MappedByteBuffer = ???
            override def lock(position: Long, size: Long, shared: Boolean): FileLock = ???
            override def tryLock(position: Long, size: Long, shared: Boolean): FileLock = ???
            override def implCloseChannel(): Unit = throw new RuntimeException
          }
      }
      override def close(): Unit = ???
      override def isOpen: Boolean = ???
      override def isReadOnly: Boolean = ???
      override def getSeparator: String = ???
      override def getRootDirectories: lang.Iterable[Path] = ???
      override def getFileStores: lang.Iterable[FileStore] = ???
      override def supportedFileAttributeViews(): util.Set[String] = ???
      override def getPath(first: String, more: String*): Path = ???
      override def getPathMatcher(syntaxAndPattern: String): PathMatcher = ???
      override def getUserPrincipalLookupService: UserPrincipalLookupService = ???
      override def newWatchService(): WatchService = ???
    }
  override def isAbsolute: Boolean = ???
  override def getRoot: Path = ???
  override def getFileName: Path = ???
  override def getParent: Path = ???
  override def getNameCount: Int = ???
  override def getName(index: Int): Path = ???
  override def subpath(beginIndex: Int, endIndex: Int): Path = ???
  override def startsWith(other: Path): Boolean = ???
  override def startsWith(other: String): Boolean = ???
  override def endsWith(other: Path): Boolean = ???
  override def endsWith(other: String): Boolean = ???
  override def normalize(): Path = ???
  override def resolve(other: Path): Path = ???
  override def resolve(other: String): Path = ???
  override def resolveSibling(other: Path): Path = ???
  override def resolveSibling(other: String): Path = ???
  override def relativize(other: Path): Path = ???
  override def toUri: URI = ???
  override def toAbsolutePath: Path = ???
  override def toRealPath(options: LinkOption*): Path = ???
  override def toFile: File = new File("") {
    override def toPath: Path = selfPath
  }
  override def register(
      watcher: WatchService, events: Array[WatchEvent.Kind[?]], modifiers: WatchEvent.Modifier*): WatchKey = ???
  override def register(watcher: WatchService, events: WatchEvent.Kind[?]*): WatchKey = ???
  override def iterator(): util.Iterator[Path] = ???
  override def compareTo(other: Path): Int = ???
}
