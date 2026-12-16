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

package org.apache.pekko.http.impl.engine.client

import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.{ Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util._
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{
  ContentTypes,
  HttpEntity,
  HttpProtocols,
  HttpRequest,
  HttpResponse,
  RequestEntity,
  StatusCode,
  StatusCodes
}
import pekko.http.scaladsl.model.HttpMethods.{ GET, POST }
import pekko.http.scaladsl.settings.ConnectionPoolSettings
import pekko.stream.scaladsl.{ Keep, Sink, Source }
import pekko.testkit._
import pekko.util.ByteString

class Http1PoolPersistenceSpec extends PekkoSpecWithMaterializer {
  import system.dispatcher

  "The HTTP/1.1 host connection pool" should {
    "reuse the connection after an application conflict with a completed upload" in {
      // A strict upload bypasses the pool's streamed request completion bookkeeping.
      checkReuseAfterUpload(HttpEntity("draft update"), StatusCodes.Conflict, "version conflict", expectChunked = false)
    }

    "reuse the connection after fully consuming a chunked upload" in {
      // The server must receive the request before the client can finish its entity.
      val suffix = Promise[ByteString]()
      val upload = HttpEntity.Chunked.fromData(
        ContentTypes.`application/octet-stream`,
        Source.single(ByteString("draft ")).concat(Source.future(suffix.future)))
      checkReuseAfterUpload(upload, StatusCodes.OK, "draft saved", expectChunked = true,
        onUploadStarted = () => { val _ = suffix.success(ByteString("update")) })
    }

    def checkReuseAfterUpload(
        uploadEntity: RequestEntity,
        uploadStatus: StatusCode,
        uploadReply: String,
        expectChunked: Boolean,
        onUploadStarted: () => Unit = () => ()): Unit = {
      val http = Http()
      val host = "127.0.0.1"
      val timeout = 5.seconds.dilated
      val acceptedConnections = new AtomicInteger
      val receivedUpload = Promise[(Boolean, ByteString)]()

      def handleRequest(request: HttpRequest): Future[HttpResponse] =
        (request.method, request.uri.path.toString) match {
          case (POST, "/draft") =>
            val uploaded = request.entity.toStrict(timeout)
            onUploadStarted()
            uploaded.map { entity =>
              receivedUpload.success((request.entity.isChunked, entity.data))
              HttpResponse(uploadStatus, entity = uploadReply)
            }
          case (GET, "/health") =>
            Future.successful(HttpResponse(entity = "ready"))
          case _ =>
            Future.successful(HttpResponse(StatusCodes.NotFound))
        }

      val binding = http.newServerAt(host, 0).connectionSource()
        .to(Sink.foreach[Http.IncomingConnection] { connection =>
          val _ = acceptedConnections.incrementAndGet()
          connection.handleWithAsyncHandler(handleRequest)
        })
        .run()
        .awaitResult(timeout)
      try {
        val settings = ConnectionPoolSettings(system).withMaxConnections(1).withMaxRetries(0)
        val upload = HttpRequest(POST, "/draft", entity = uploadEntity)
        val nextRequest = Promise[HttpRequest]()
        val (pool, results) = Source.single(upload).concat(Source.future(nextRequest.future))
          .map(_ -> ())
          .viaMat(http.newHostConnectionPool[Unit](host, binding.localAddress.getPort, settings))(Keep.right)
          .mapAsync(1) {
            case (result, _) =>
              val response = result.get
              response.entity.toStrict(timeout).map(entity => (response.protocol, response.status, entity.data))
          }
          .toMat(Sink.queue())(Keep.both)
          .run()
        try {
          results.pull().awaitResult(timeout) shouldBe Some(
            (HttpProtocols.`HTTP/1.1`, uploadStatus, ByteString(uploadReply)))
          receivedUpload.future.awaitResult(timeout) shouldBe ((expectChunked, ByteString("draft update")))

          nextRequest.success(HttpRequest(GET, "/health"))
          results.pull().awaitResult(timeout) shouldBe Some(
            (HttpProtocols.`HTTP/1.1`, StatusCodes.OK, ByteString("ready")))
          results.pull().awaitResult(timeout) shouldBe None
          acceptedConnections.get() shouldBe 1
        } finally {
          results.cancel()
          pool.shutdown().awaitResult(timeout)
        }
      } finally binding.unbind().awaitResult(timeout)
    }
  }
}
