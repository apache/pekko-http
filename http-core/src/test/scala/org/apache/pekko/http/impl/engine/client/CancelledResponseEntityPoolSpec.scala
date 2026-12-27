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

import java.net.InetSocketAddress

import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.{ Success, Try }
import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.http.impl.engine.ws.ByteStringSinkProbe
import pekko.http.impl.util._
import pekko.http.scaladsl.{ ClientTransport, Http }
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ConnectionPoolSettings }
import pekko.stream.Materializer
import pekko.stream.scaladsl._
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.scaladsl.StreamTestKit
import pekko.testkit._
import pekko.util.ByteString

/** Tests which connection a pool uses after the application has cancelled the entity of a response. */
class CancelledResponseEntityPoolSpec extends PekkoSpecWithMaterializer("""
    pekko.http.client.user-agent-header = test
    # Timing out is tested separately. Everything else must not depend on the time.
    pekko.http.client.cancelled-response-entity-drain-timeout = 1 hour
    pekko.http.client.cancelled-response-entity-drain-max-bytes = 20
    pekko.http.host-connection-pool.max-connections = 1
    """) {

  "A host connection pool" should {

    "reuse the connection once the rest of an entity with Content-Length has been read" in new TestSetup {
      sendRequest(1)
      val connection = expectConnection()
      connection.expectRequest(1)
      connection.sendBytes(responseHead("Content-Length: 25") + "1234567890")
      cancelAfterFirstElement(expectResponse(1))
      connection.sendBytes("12345")

      sendRequest(2)
      connection.fromClient.expectNoBytes(100.millis)

      connection.sendBytes("1234567890")
      connection.expectRequestAndRespond(2)
    }

    "reuse the connection once the rest of a chunked entity with a trailer has been read" in new TestSetup {
      sendRequest(1)
      val connection = expectConnection()
      connection.expectRequest(1)
      connection.sendBytes(responseHead("Transfer-Encoding: chunked") + "3\r\nabc\r\n")
      cancelAfterFirstElement(expectResponse(1))
      connection.sendBytes("a\r\n1234567890\r\n0\r\nX-Trailer: value\r\n")

      sendRequest(2)
      connection.fromClient.expectNoBytes(100.millis)

      connection.sendBytes("\r\n")
      connection.expectRequestAndRespond(2)
    }

    "reuse the connection if the entity had already been received completely" in new TestSetup {
      sendRequest(1)
      val connection = expectConnection()
      connection.expectRequest(1)
      connection.sendBytes(responseHead("Transfer-Encoding: chunked") + "3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n")
      expectResponse(1).entity.dataBytes.runWith(Sink.cancelled)

      sendRequest(2)
      connection.expectRequestAndRespond(2)
    }

    "use a new connection if there are too many bytes" in new TestSetup {
      sendRequest(1)
      val connection = expectConnection()
      connection.expectRequest(1)
      connection.sendBytes(responseHead("Transfer-Encoding: chunked") + "3\r\nabc\r\n")
      cancelAfterFirstElement(expectResponse(1))
      sendRequest(2)
      connection.sendBytes("14\r\n12345678901234567890\r\n")
      connection.sendBytes("1\r\n1\r\n")

      connection.toClient.expectCancellation()
      expectConnection().expectRequestAndRespond(2)
    }

    "use a new connection at once if Content-Length shows that there are too many bytes" in new TestSetup {
      sendRequest(1)
      val connection = expectConnection()
      connection.expectRequest(1)
      connection.sendBytes(responseHead("Content-Length: 31") + "1234567890")
      cancelAfterFirstElement(expectResponse(1))
      sendRequest(2)

      connection.toClient.expectCancellation()
      expectConnection().expectRequestAndRespond(2)
    }

    "use a new connection if reading the rest takes too long" in new TestSetup(
      _.withCancelledResponseEntityDrainTimeout(1.milli)) {
      sendRequest(1)
      val connection = expectConnection()
      connection.expectRequest(1)
      connection.sendBytes(responseHead("Content-Length: 20") + "1234567890")
      cancelAfterFirstElement(expectResponse(1))
      sendRequest(2)

      connection.toClient.expectCancellation()
      expectConnection().expectRequestAndRespond(2)
    }

    "use a new connection at once if draining is switched off" in {
      val switchOffs = Seq[ClientConnectionSettings => ClientConnectionSettings](
        _.withCancelledResponseEntityDrainTimeout(Duration.Zero), _.withCancelledResponseEntityDrainMaxBytes(0))
      for (switchOff <- switchOffs) new TestSetup(switchOff) {
        sendRequest(1)
        val connection = expectConnection()
        connection.expectRequest(1)
        connection.sendBytes(responseHead("Content-Length: 20") + "1234567890")
        cancelAfterFirstElement(expectResponse(1))
        sendRequest(2)

        connection.toClient.expectCancellation()
        expectConnection().expectRequestAndRespond(2)
      }
    }

    "use a new connection if the server closes the connection before the end of the entity" in {
      val closes = Seq[TestPublisher.Probe[ByteString] => Unit](
        _.sendComplete(), _.sendError(new RuntimeException("Connection reset by peer") with NoStackTrace))
      for (close <- closes) new TestSetup {
        sendRequest(1)
        val connection = expectConnection()
        connection.expectRequest(1)
        connection.sendBytes(responseHead("Content-Length: 20") + "1234567890")
        cancelAfterFirstElement(expectResponse(1))
        // is not retried, so a failure would be visible
        sendRequest(2, HttpMethods.POST)
        close(connection.toClient)

        expectConnection().expectRequestAndRespond(2, HttpMethods.POST)
      }
    }

    "use a new connection at once if the request entity is still being sent" in new TestSetup {
      val requestEntity = TestPublisher.probe[ByteString]()
      requests.sendNext(HttpRequest(HttpMethods.POST, "/1",
        entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`,
          Source.fromPublisher(requestEntity))) -> 1)
      val connection = expectConnection()
      connection.expectChunkedPost(1)
      requestEntity.sendNext(ByteString("abc"))
      connection.fromClient.expectUtf8EncodedString("3\r\nabc\r\n")
      connection.sendBytes(responseHead("Content-Length: 20") + "1234567890")
      cancelAfterFirstElement(expectResponse(1))
      sendRequest(2)

      requestEntity.expectCancellation()
      expectConnection().expectRequestAndRespond(2)
    }

    "reuse the connection if the request entity contains the response entity of another connection" in new TestSetup {
      requests.sendNext(HttpRequest(HttpMethods.POST, "/1",
        entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`,
          Source.single(HttpRequest(uri = "/3"))
            .via(Http().outgoingConnection("example.com", settings = connectionSettings))
            .flatMapConcat(_.entity.dataBytes))) -> 1)
      val connection = expectConnection()
      connection.expectChunkedPost(1)
      val otherConnection = expectConnection()
      otherConnection.expectRequest(3)

      connection.sendBytes(responseHead("Content-Length: 20") + "1234567890")
      val response = expectResponse(1)
      otherConnection.sendBytes(responseHead("Content-Length: 6") + "abc")
      connection.fromClient.expectUtf8EncodedString("3\r\nabc\r\n")
      otherConnection.sendBytes("def")
      connection.fromClient.expectUtf8EncodedString("3\r\ndef\r\n0\r\n\r\n")

      cancelAfterFirstElement(response)
      sendRequest(2)
      connection.fromClient.expectNoBytes(100.millis)

      connection.sendBytes("1234567890")
      connection.expectRequestAndRespond(2)
    }

    "shut down once the rest of the entity has been read" in new TestSetup {
      sendRequest(1)
      val connection = expectConnection()
      connection.expectRequest(1)
      connection.sendBytes(responseHead("Content-Length: 20") + "1234567890")
      cancelAfterFirstElement(expectResponse(1))

      val whenShutdown = pool.shutdown()
      connection.sendBytes("12345")
      whenShutdown.isCompleted shouldBe false
      connection.sendBytes("12345")
      whenShutdown.awaitResult(3.seconds.dilated)
    }

    "shut down if the end of the entity is not reached" in new TestSetup(
      _.withCancelledResponseEntityDrainTimeout(1.milli)) {
      sendRequest(1)
      val connection = expectConnection()
      connection.expectRequest(1)
      connection.sendBytes(responseHead("Content-Length: 20") + "1234567890")
      cancelAfterFirstElement(expectResponse(1))

      pool.shutdown().awaitResult(3.seconds.dilated)
    }
  }

  class TestSetup(changeSettings: ClientConnectionSettings => ClientConnectionSettings = identity) {
    private val connections = TestProbe()

    private object TestTransport extends ClientTransport {
      override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(
          implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] =
        Flow.fromMaterializer { (_, _) => // once per connection
          val connection = new Connection
          connections.ref ! connection
          Flow.fromSinkAndSource(connection.fromClient.sink, Source.fromPublisher(connection.toClient))
        }.mapMaterializedValue { _ =>
          val address = InetSocketAddress.createUnresolved(host, port)
          Future.successful(Http.OutgoingConnection(address, address))
        }
    }

    class Connection {
      val fromClient = ByteStringSinkProbe()
      val toClient = TestPublisher.probe[ByteString]()

      def expectRequest(id: Int, method: HttpMethod = HttpMethods.GET): Unit = {
        val contentLength = if (method == HttpMethods.POST) "Content-Length: 0\r\n" else ""
        fromClient.expectUtf8EncodedString(
          s"${method.value} /$id HTTP/1.1\r\nHost: example.com\r\nUser-Agent: test\r\n$contentLength\r\n")
      }
      def expectChunkedPost(id: Int): Unit =
        fromClient.expectUtf8EncodedString(
          s"POST /$id HTTP/1.1\r\nHost: example.com\r\nUser-Agent: test\r\n" +
          "Transfer-Encoding: chunked\r\nContent-Type: application/octet-stream\r\n\r\n")
      def expectRequestAndRespond(id: Int, method: HttpMethod = HttpMethods.GET): Unit = {
        expectRequest(id, method)
        sendBytes(responseHead("Content-Length: 0"))
        expectResponse(id)
        pool.shutdown().awaitResult(3.seconds.dilated)
      }
      def sendBytes(data: String): Unit = toClient.sendNext(ByteString(data))
    }

    val requests = TestPublisher.probe[(HttpRequest, Int)]()
    val responses = TestSubscriber.probe[(Try[HttpResponse], Int)]()

    val connectionSettings: ClientConnectionSettings =
      changeSettings(ClientConnectionSettings(system).withTransport(TestTransport))

    val pool: Http.HostConnectionPool =
      Source.fromPublisher(requests)
        .viaMat(Http().newHostConnectionPool[Int]("example.com", 80,
          ConnectionPoolSettings(system).withConnectionSettings(connectionSettings)))(Keep.right)
        .to(Sink.fromSubscriber(responses))
        .run()

    responses.request(10)

    def responseHead(header: String): String = s"HTTP/1.1 200 OK\r\n$header\r\n\r\n"

    def sendRequest(id: Int, method: HttpMethod = HttpMethods.GET): Unit =
      requests.sendNext(HttpRequest(method, s"/$id") -> id)
    def expectConnection(): Connection = connections.expectMsgType[Connection]
    def expectResponse(id: Int): HttpResponse = {
      val (Success(response), `id`) = responses.expectNext(): @unchecked
      response
    }
    def cancelAfterFirstElement(response: HttpResponse): Unit = {
      // when all stages have stopped, the connection has been told about the cancellation
      val entityMaterializer = Materializer(system)
      StreamTestKit.assertAllStagesStopped {
        response.entity.dataBytes.runWith(Sink.head)(entityMaterializer).awaitResult(3.seconds.dilated)
      }(entityMaterializer)
      entityMaterializer.shutdown()
    }
  }
}
