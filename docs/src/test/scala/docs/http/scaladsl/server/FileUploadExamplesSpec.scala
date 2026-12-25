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

package docs.http.scaladsl.server

import java.io.File
import java.nio.file.Files

import org.apache.pekko
import pekko.Done
import pekko.actor.ActorRef
import pekko.http.scaladsl.model.Multipart.FormData.BodyPart
import pekko.stream.scaladsl.Framing
import pekko.stream.scaladsl._
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, Multipart, StatusCodes }
import pekko.http.scaladsl.server.{ Route, RoutingSpec }
import pekko.http.scaladsl.testkit.RouteTestTimeout
import pekko.testkit.TestDuration
import pekko.util.ByteString
import docs.CompileOnlySpec

import scala.concurrent.duration._
import scala.concurrent.Future

class FileUploadExamplesSpec extends RoutingSpec with CompileOnlySpec {

  // test touches disk, so give it some time
  implicit val routeTimeout: RouteTestTimeout = RouteTestTimeout(7.seconds.dilated)

  case class Video(file: File, title: String, author: String)
  object db {
    @volatile var createResult: Future[Unit] = Future.successful(())
    def create(video: Video): Future[Unit] = {
      // do not leave the uploaded temporary file behind when the example is run as a test
      video.file.delete()
      createResult
    }
  }

  "simple-upload" in {
    // #simple-upload
    val uploadVideo =
      path("video") {
        entity(as[Multipart.FormData]) { formData =>
          // collect all parts of the multipart as it arrives into a map
          val allPartsF: Future[Map[String, Any]] = formData.parts.mapAsync[(String, Any)](1) {

            case b: BodyPart if b.name == "file" =>
              // stream into a file as the chunks of it arrives and return a future
              // file to where it got stored
              val file = Files.createTempFile("upload", "tmp").toFile
              b.entity.dataBytes.runWith(FileIO.toPath(file.toPath)).map(_ =>
                b.name -> file)

            case b: BodyPart =>
              // collect form field values
              b.toStrict(2.seconds).map(strict =>
                b.name -> strict.entity.data.utf8String)

          }.runFold(Map.empty[String, Any])((map, tuple) => map + tuple)

          val done: Future[Unit] = allPartsF.flatMap { allParts =>
            // You would have some better validation/unmarshalling here
            db.create(Video(
              file = allParts("file").asInstanceOf[File],
              title = allParts("title").asInstanceOf[String],
              author = allParts("author").asInstanceOf[String]))
          }

          // when processing and the database write have finished create a response for the user
          onSuccess(done) {
            complete {
              "ok!"
            }
          }
        }
      }
    // #simple-upload

    val upload = Multipart.FormData(
      BodyPart.Strict("title", HttpEntity("A title")),
      BodyPart.Strict("author", HttpEntity("An author")),
      BodyPart.Strict("file", HttpEntity(ContentTypes.`application/octet-stream`, ByteString("video")),
        Map("filename" -> "video.mp4")))

    Post("/video", upload) ~> uploadVideo ~> check {
      responseAs[String] shouldEqual "ok!"
    }

    // the response depends on the database write: a failed write is not answered with "ok!"
    db.createResult = Future.failed(new RuntimeException("write failed"))
    try
      Post("/video", upload) ~> Route.seal(uploadVideo) ~> check {
        status shouldEqual StatusCodes.InternalServerError
      }
    finally db.createResult = Future.successful(())
  }

  object MetadataActor {
    case class Entry(id: Long, values: Seq[String])
  }
  val metadataActor: ActorRef = system.deadLetters

  "stream-csv-upload" in {
    // #stream-csv-upload
    val splitLines = Framing.delimiter(ByteString("\n"), 256)

    val csvUploads =
      path("metadata" / LongNumber) { id =>
        entity(as[Multipart.FormData]) { formData =>
          val done: Future[Done] = formData.parts.mapAsync(1) {
            case b: BodyPart if b.filename.exists(_.endsWith(".csv")) =>
              b.entity.dataBytes
                .via(splitLines)
                .map(_.utf8String.split(",").toVector)
                .runForeach(csv =>
                  metadataActor ! MetadataActor.Entry(id, csv))
            case _ => Future.successful(Done)
          }.runWith(Sink.ignore)

          // when processing have finished create a response for the user
          onSuccess(done) { _ =>
            complete {
              "ok!"
            }
          }
        }
      }
    // #stream-csv-upload
  }

}
