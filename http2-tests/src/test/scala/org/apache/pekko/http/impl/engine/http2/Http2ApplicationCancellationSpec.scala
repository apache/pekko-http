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

package org.apache.pekko.http.impl.engine.http2

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.util.Using

import org.apache.pekko
import pekko.Done
import pekko.http.impl.engine.ws.ByteStringSinkProbe
import pekko.http.impl.util.{ ExampleHttpContexts, PekkoSpecWithMaterializer }
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.coding.Coders
import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpProtocols, HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.model.headers.{ `Accept-Encoding`, `Content-Encoding`, HttpEncodings }
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.http.scaladsl.unmarshalling.Unmarshal
import pekko.stream.scaladsl.{ Keep, Sink, Source }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.Utils.assertAllStagesStopped
import pekko.testkit.TestProbe
import pekko.util.ByteString

import org.scalatest.concurrent.ScalaFutures

class Http2ApplicationCancellationSpec extends PekkoSpecWithMaterializer with ScalaFutures {
  override protected def failOnSevereMessages: Boolean = true

  "A direct HTTP/2 connection" should {
    "remain usable after the client cancels a streamed response entity" in assertAllStagesStopped {
      val before = ByteString("summary so far")
      val inFlight = ByteString("summary continued")
      val emitted = Promise[Done]()
      val producer = TestPublisher.probe[ByteString]()
      val streamed = HttpEntity(ContentTypes.`application/octet-stream`,
        Source.fromPublisher(producer).map { data =>
          if (data == inFlight) emitted.success(Done)
          data
        })
      val incoming = TestProbe()
      val binding = Http().newServerAt("127.0.0.1", 0)
        .enableHttps(ExampleHttpContexts.exampleServerContext)
        .bindSync { request =>
          incoming.ref ! request
          if (request.uri.path.toString == "/streamed-summary") HttpResponse(entity = streamed)
          else HttpResponse(entity = "next summary")
        }.futureValue
      val requests = TestPublisher.probe[HttpRequest]()
      val responses = TestSubscriber.probe[HttpResponse]()

      try {
        val connection = Http().connectionTo("pekko.example.org")
          .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)
          .withClientConnectionSettings(
            ClientConnectionSettings(system).withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress)))
          .http2()
        Source.fromPublisher(requests).via(connection).runWith(Sink.fromSubscriber(responses))

        requests.sendNext(HttpRequest(uri = "/streamed-summary"))
        val first = incoming.expectMsgType[HttpRequest]
        first.protocol shouldBe HttpProtocols.`HTTP/2.0`
        first.attribute(Http2.streamId) shouldBe Some(1)
        val response = responses.requestNext()
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.status shouldBe StatusCodes.OK
        val bytes = ByteStringSinkProbe(response.entity.dataBytes)
        try {
          producer.sendNext(before)
          bytes.expectBytes(before)
          // Let a second ordinary chunk enter the response pipeline while the entity remains open.
          producer.sendNext(inFlight)
          emitted.future.futureValue
        } finally bytes.cancel()
        producer.expectCancellation()

        requests.sendNext(HttpRequest(uri = "/next-summary"))
        val second = incoming.expectMsgType[HttpRequest]
        second.uri.path.toString shouldBe "/next-summary"
        second.attribute(Http2.streamId) shouldBe Some(3)
        val next = responses.requestNext()
        next.protocol shouldBe HttpProtocols.`HTTP/2.0`
        next.status shouldBe StatusCodes.OK
        Unmarshal(next.entity).to[String].futureValue shouldBe "next summary"

        requests.sendComplete()
        responses.expectComplete()
      } finally {
        try responses.cancel()
        finally binding.terminate(1.second).futureValue
      }
    }

    "finish a live gzip response after cancelling another decoded response on the same TCP connection" in
    assertAllStagesStopped {
      def gzipParts(plain: ByteString*): Vector[ByteString] = {
        val out = new ByteArrayOutputStream()
        val flushed = Using.resource(new GZIPOutputStream(out, true)) { gzip =>
          val parts = plain.init.iterator.map { part =>
            gzip.write(part.toArray)
            // Sync flush lets the real decoder emit each part before the gzip member finishes.
            gzip.flush()
            val compressed = ByteString(out.toByteArray)
            out.reset()
            compressed
          }.toVector
          gzip.write(plain.last.toArray)
          parts
        }
        flushed :+ ByteString(out.toByteArray)
      }

      val cancelledPrefix = ByteString("summary so far")
      val cancelledMiddle = ByteString(" and the latest news")
      val cancelledMember = gzipParts(cancelledPrefix, cancelledMiddle, ByteString(" and the rest of the summary"))
      val siblingPrefix = ByteString("report so far")
      val siblingSuffix = ByteString(" and the rest of the report")
      val siblingMember = gzipParts(siblingPrefix, siblingSuffix)
      val cancelledProducer = TestPublisher.probe[ByteString]()
      val siblingProducer = TestPublisher.probe[ByteString]()
      val incoming = TestProbe()

      def gzipResponse(producer: TestPublisher.Probe[ByteString]): HttpResponse =
        HttpResponse(headers = List(`Content-Encoding`(HttpEncodings.gzip)),
          entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(producer)))

      val binding = Http().newServerAt("127.0.0.1", 0).bindSync { request =>
        incoming.ref ! request
        request.uri.path.toString match {
          case "/summary" => gzipResponse(cancelledProducer)
          case "/report"  => gzipResponse(siblingProducer)
          case _          => HttpResponse(StatusCodes.NotFound)
        }
      }.futureValue
      val requests = TestPublisher.probe[HttpRequest]()
      val responses = TestSubscriber.probe[HttpResponse]()

      def open(path: String): (Int, Source[ByteString, Any]) = {
        requests.sendNext(HttpRequest(uri = path, headers = List(`Accept-Encoding`(HttpEncodings.gzip))))
        val request = incoming.expectMsgType[HttpRequest]
        request.uri.path.toString shouldBe path
        request.protocol shouldBe HttpProtocols.`HTTP/2.0`
        val streamId = request.attribute(Http2.streamId).getOrElse(fail("expected an HTTP/2 stream ID"))
        val response = responses.requestNext()
        response.protocol shouldBe HttpProtocols.`HTTP/2.0`
        response.status shouldBe StatusCodes.OK
        response.header[`Content-Encoding`] shouldBe Some(`Content-Encoding`(HttpEncodings.gzip))
        streamId -> Coders.Gzip.decodeMessage(response).entity.dataBytes
      }

      try {
        val port = binding.localAddress.getPort
        val connection = Http().connectionTo("127.0.0.1").toPort(port).http2WithPriorKnowledge()
        val connected = Source.fromPublisher(requests)
          .viaMat(connection)(Keep.right)
          .to(Sink.fromSubscriber(responses))
          .run()
        connected.futureValue.remoteAddress.getPort shouldBe port

        val (firstId, cancelledData) = open("/summary")
        val cancelledBytes = ByteStringSinkProbe(cancelledData)
        val siblingDecoded = try {
          cancelledProducer.sendNext(cancelledMember.head)
          cancelledBytes.expectBytes(cancelledPrefix)

          val (siblingId, siblingData) = open("/report")
          siblingId should be > firstId
          val siblingStarted = Promise[ByteString]()
          val decoded = siblingData.runFold(ByteString.empty) { (seen, part) =>
            val all = seen ++ part
            if (all.size >= siblingPrefix.size) {
              val _ = siblingStarted.trySuccess(all)
            }
            all
          }

          siblingProducer.sendNext(siblingMember.head)
          siblingStarted.future.futureValue shouldBe siblingPrefix

          // The first decoder must still make progress with the sibling open, before cancelling it.
          cancelledProducer.sendNext(cancelledMember(1))
          cancelledBytes.expectBytes(cancelledMiddle)
          decoded
        } finally cancelledBytes.cancel()

        // RFC 9113 sections 5.1 and 6.4: cancellation closes one stream, not its active sibling.
        cancelledProducer.expectCancellation()
        siblingProducer.sendNext(siblingMember.last)
        siblingProducer.sendComplete()
        siblingDecoded.futureValue shouldBe (siblingPrefix ++ siblingSuffix)

        requests.sendComplete()
        responses.expectComplete()
      } finally {
        try responses.cancel()
        finally binding.terminate(1.second).futureValue
      }
    }
  }
}
