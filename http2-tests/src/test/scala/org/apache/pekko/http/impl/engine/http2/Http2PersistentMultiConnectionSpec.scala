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

import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.{ Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.engine.http2.client.PersistentConnection
import pekko.http.impl.util.{ ExampleHttpContexts, PekkoSpecWithMaterializer }
import pekko.http.scaladsl.{ ClientTransport, Http }
import pekko.http.scaladsl.Http.OutgoingConnection
import pekko.http.scaladsl.model.{
  AttributeKey,
  HttpRequest,
  HttpResponse,
  RequestResponseAssociation,
  StatusCode,
  StatusCodes
}
import pekko.http.scaladsl.settings.{ ClientConnectionSettings, Http2ClientSettings }
import pekko.stream.StreamTcpException
import pekko.stream.scaladsl.{ Flow, Sink, Source }
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.testkit.TestProbe

import org.scalatest.concurrent.{ Eventually, ScalaFutures }

/** Runs the managed flow over connections that are under the control of the test */
class Http2PersistentMultiConnectionSpec extends PekkoSpecWithMaterializer("""
    pekko.scheduler.implementation = "org.apache.pekko.http.impl.engine.http2.Http2PersistentRetrySpec$RetryScheduler"
  """) {
  import Http2PersistentRetrySpec.RetryScheduler

  private case class RequestId(id: String) extends RequestResponseAssociation
  private val requestId = AttributeKey[RequestId]("multi-connection-request-id")

  private val defaultSettings = Http2ClientSettings(system)
    .withBaseConnectionBackoff(1.second)
    .withMaxConnectionBackoff(2.seconds)

  private class TestConnection(retirement: Http2Demux.RequestAdmissionRetirement) {
    val established = Promise[OutgoingConnection]()
    val requests = TestSubscriber.probe[HttpRequest]()
    val responses = TestPublisher.probe[HttpResponse]()

    /** The managed flow has seen this before it sees any request that is sent afterwards. */
    def establish(demand: Int = 100): this.type = {
      requests.request(demand)
      val endpoint = InetSocketAddress.createUnresolved("example.test", 443)
      established.success(OutgoingConnection(endpoint, endpoint))
      this
    }
    def refuse(): Unit = {
      established.failure(new StreamTcpException("connection refused"))
      ()
    }
    def retire(): Unit = retirement.retire()

    def expectRequest(path: String): HttpRequest = {
      val request = requests.expectNext()
      request.uri.path.toString shouldBe path
      request
    }
    def respondTo(request: HttpRequest): Unit = {
      responses.sendNext(HttpResponse().withAttributes(request.attributes))
      ()
    }
  }

  private class Setup(connections: Int, settings: Http2ClientSettings = defaultSettings, demand: Int = 100) {
    val input = TestPublisher.probe[HttpRequest]()
    val output = TestSubscriber.probe[HttpResponse]()
    private val attempts = TestProbe()
    private val dispatched = TestProbe()

    private val connectionFlow = Flow.fromMaterializer { (_, attributes) =>
      val connection = new TestConnection(attributes.get[Http2Demux.RequestAdmissionRetirement].get)
      attempts.ref ! connection
      val requests = Flow[HttpRequest].map { request =>
        dispatched.ref ! connection
        request
      }.to(Sink.fromSubscriber(connection.requests))
      Flow.fromSinkAndSource(requests, Source.fromPublisher(connection.responses))
        .mapMaterializedValue(_ => connection.established.future)
    }.mapMaterializedValue(_.flatten)

    Source.fromPublisher(input)
      .via(PersistentConnection.managedConnections(connections, connectionFlow, settings))
      .runWith(Sink.fromSubscriber(output))
    if (demand > 0) output.request(demand)

    def send(path: String): Unit = {
      input.sendNext(HttpRequest(uri = path).addAttribute(requestId, RequestId(path)))
      ()
    }

    /** The next connection that is set up. For connections that are opened together, the order is not defined. */
    def expectAttempt(): TestConnection = attempts.expectMsgType[TestConnection]

    /** The connection that gets the next request */
    def expectDispatch(): TestConnection = dispatched.expectMsgType[TestConnection]
    def expectNoAttempt(): Unit = attempts.expectNoMessage(100.millis)

    def expectResponse(path: String, status: StatusCode = StatusCodes.OK): HttpResponse = {
      val response = output.expectNext()
      response.status shouldBe status
      response.attribute(requestId) shouldBe Some(RequestId(path))
      response
    }
    def roundTrip(path: String, connection: TestConnection): Unit = {
      send(path)
      connection.respondTo(connection.expectRequest(path))
      expectResponse(path)
      ()
    }

    /** Opens all connections with a request to `/connect`, which the first one answers. */
    def establishAll(): Vector[TestConnection] = {
      send("/connect")
      val all = Vector.fill(connections)(expectAttempt())
      all.head.establish()
      expectDispatch() shouldBe all.head
      all.head.respondTo(all.head.expectRequest("/connect"))
      expectResponse("/connect")
      all.tail.foreach(_.establish())
      all
    }
  }

  private def expireBackoff(): Unit = {
    val scheduler = system.scheduler.asInstanceOf[RetryScheduler]
    scheduler.timePasses(scheduler.expectBackoff())
  }

  "A managed HTTP/2 client with several connections" should {
    "open all of them with the first request and not before" in assertAllStagesStopped {
      val setup = new Setup(connections = 3)
      import setup._
      expectNoAttempt()

      send("/1")
      val connections = Vector.fill(3)(expectAttempt())
      connections(1).establish()
      connections(1).respondTo(connections(1).expectRequest("/1"))
      expectResponse("/1")
      expectNoAttempt()
      output.cancel()
    }

    "let equally loaded connections take turns" in assertAllStagesStopped {
      val setup = new Setup(connections = 3)
      import setup._
      establishAll()
      val rounds = Seq.tabulate(3, 3) { (round, n) =>
        val path = s"/$round/$n"
        send(path)
        val connection = expectDispatch()
        connection.respondTo(connection.expectRequest(path))
        expectResponse(path)
        connection
      }
      rounds.head.toSet should have size 3
      rounds.distinct should have size 1
      expectNoAttempt()
      output.cancel()
    }

    "prefer the connection with the fewest requests that wait for a response" in assertAllStagesStopped {
      val setup = new Setup(connections = 2)
      import setup._
      val Vector(first, second) = establishAll(): @unchecked

      send("/1")
      val request1 = second.expectRequest("/1")
      send("/2")
      first.expectRequest("/2")
      send("/3")
      val request3 = second.expectRequest("/3")
      send("/4")
      first.expectRequest("/4")

      second.respondTo(request3)
      expectResponse("/3")
      second.respondTo(request1)
      expectResponse("/1")
      send("/5")
      second.expectRequest("/5")
      send("/6")
      second.expectRequest("/6")
      output.cancel()
    }

    "only use connections that have demand" in assertAllStagesStopped {
      val setup = new Setup(connections = 2)
      import setup._
      send("/1")
      val first = expectAttempt().establish(demand = 1)
      val second = expectAttempt().establish(demand = 1)
      first.expectRequest("/1")
      send("/2")
      second.expectRequest("/2")
      send("/3")
      first.requests.expectNoMessage(100.millis)
      second.requests.expectNoMessage(100.millis)

      second.requests.request(1)
      second.expectRequest("/3")
      output.cancel()
    }

    "not send requests to a connection that cannot be established while another one is up" in assertAllStagesStopped {
      val setup = new Setup(connections = 2)
      import setup._
      send("/1")
      val healthy = expectAttempt()
      val broken = expectAttempt()
      broken.refuse()
      healthy.establish()
      healthy.expectRequest("/1")
      for (n <- 2 to 5) {
        send(s"/$n")
        healthy.expectRequest(s"/$n")
      }
      expectNoAttempt()

      expireBackoff()
      val recovered = expectAttempt()
      send("/6")
      healthy.expectRequest("/6")
      recovered.establish()
      send("/7")
      recovered.expectRequest("/7")
      output.cancel()
    }

    "hold a request back while no connection can be established" in assertAllStagesStopped {
      val setup = new Setup(connections = 2, defaultSettings.withBaseConnectionBackoff(Duration.Zero))
      import setup._
      send("/1")
      expectAttempt().refuse()
      expectAttempt().refuse()
      expectAttempt().refuse()
      val connection = expectAttempt()
      output.expectNoMessage(100.millis)

      connection.establish()
      connection.respondTo(connection.expectRequest("/1"))
      expectResponse("/1")
      output.cancel()
    }

    "keep the requests on the other connections if one is lost" in assertAllStagesStopped {
      val setup = new Setup(connections = 2)
      import setup._
      val Vector(first, second) = establishAll(): @unchecked
      send("/1")
      val request1 = second.expectRequest("/1")
      send("/2")
      first.expectRequest("/2")
      send("/3")
      val request3 = second.expectRequest("/3")
      send("/4")
      first.expectRequest("/4")

      first.responses.sendError(new StreamTcpException("connection reset"))
      Set(output.expectNext(), output.expectNext()).map { response =>
        response.status shouldBe StatusCodes.BadGateway
        response.attribute(requestId).get.id
      } shouldBe Set("/2", "/4")
      // as with a single connection, it needs a request to reconnect
      expectNoAttempt()

      send("/5")
      val request5 = second.expectRequest("/5")
      val reconnected = expectAttempt()
      Seq(request1, request3, request5).foreach { request =>
        second.respondTo(request)
        expectResponse(request.uri.path.toString)
      }

      send("/6")
      second.expectRequest("/6")
      reconnected.establish()
      send("/7")
      reconnected.expectRequest("/7")
      output.cancel()
    }

    "answer a request without an association attribute if its connection is lost" in assertAllStagesStopped {
      val setup = new Setup(connections = 2)
      import setup._
      val connections = establishAll()
      input.sendNext(HttpRequest(uri = "/plain"))
      connections(1).expectRequest("/plain")
      connections(1).responses.sendComplete()

      val response = output.expectNext()
      response.status shouldBe StatusCodes.BadGateway
      response.attributes shouldBe empty
      roundTrip("/1", connections(0))
      output.cancel()
    }

    "not send requests to a connection that is being retired" in assertAllStagesStopped {
      val setup = new Setup(connections = 2)
      import setup._
      val Vector(first, second) = establishAll(): @unchecked
      send("/1")
      val request1 = second.expectRequest("/1")

      second.retire()
      for (n <- 2 to 4) {
        send(s"/$n")
        first.expectRequest(s"/$n")
      }
      second.respondTo(request1)
      expectResponse("/1")
      second.responses.sendComplete()
      expectNoAttempt()

      send("/5")
      first.expectRequest("/5")
      val replacement = expectAttempt().establish()
      send("/6")
      replacement.expectRequest("/6")
      output.cancel()
    }

    "continue with the other connections if one has used up its attempts" in assertAllStagesStopped {
      val setup = new Setup(connections = 2, defaultSettings.withMaxPersistentAttempts(1))
      import setup._
      send("/1")
      val healthy = expectAttempt()
      expectAttempt().refuse()
      output.expectNoMessage(100.millis)
      healthy.establish()
      healthy.respondTo(healthy.expectRequest("/1"))
      expectResponse("/1")
      roundTrip("/2", healthy)
      expectNoAttempt()

      // the last connection may be lost and come back
      healthy.responses.sendComplete()
      send("/3")
      val reconnected = expectAttempt().establish()
      reconnected.respondTo(reconnected.expectRequest("/3"))
      expectResponse("/3")

      // the flow fails when it cannot be established again
      reconnected.responses.sendComplete()
      send("/4")
      expectAttempt().refuse()
      expectResponse("/4", StatusCodes.ServiceUnavailable)
      output.expectError().getMessage should startWith("Connection failed after")
      input.expectCancellation()
    }

    "fail the waiting request and the flow if all connections have used up their attempts" in assertAllStagesStopped {
      val setup = new Setup(connections = 2,
        defaultSettings.withMaxPersistentAttempts(2).withBaseConnectionBackoff(Duration.Zero))
      import setup._
      send("/1")
      for (_ <- 1 to 4) expectAttempt().refuse()
      expectResponse("/1", StatusCodes.ServiceUnavailable)
      output.expectError().getMessage should startWith("Connection failed after")
      input.expectCancellation()
      expectNoAttempt()
    }

    "deliver responses on demand and in the order of their arrival" in assertAllStagesStopped {
      val setup = new Setup(connections = 2, demand = 1)
      import setup._
      send("/1")
      val first = expectAttempt().establish()
      val second = expectAttempt().establish()
      val request1 = first.expectRequest("/1")
      send("/2")
      val request2 = second.expectRequest("/2")
      send("/3")
      val request3 = first.expectRequest("/3")
      send("/4")
      val request4 = second.expectRequest("/4")

      first.respondTo(request1)
      first.respondTo(request3)
      expectResponse("/1")
      second.respondTo(request2)
      second.respondTo(request4)
      output.expectNoMessage(100.millis)

      // each connection can have one response waiting, the others are only pulled when these are delivered
      output.request(1)
      expectResponse("/2")
      output.expectNoMessage(100.millis)
      output.request(2)
      Set(output.expectNext(), output.expectNext()).map(_.attribute(requestId).get.id) shouldBe Set("/3", "/4")
      output.cancel()
    }

    "complete after the outstanding responses if the requests are completed" in assertAllStagesStopped {
      val setup = new Setup(connections = 3)
      import setup._
      send("/1")
      val first = expectAttempt().establish()
      val second = expectAttempt().establish()
      val connecting = expectAttempt()
      val request1 = first.expectRequest("/1")
      send("/2")
      val request2 = second.expectRequest("/2")

      input.sendComplete()
      connecting.responses.expectCancellation()
      first.requests.expectComplete()
      second.requests.expectComplete()

      second.respondTo(request2)
      second.responses.sendComplete()
      expectResponse("/2")
      output.expectNoMessage(100.millis)
      first.respondTo(request1)
      first.responses.sendComplete()
      expectResponse("/1")
      output.expectComplete()
    }

    "deliver the responses that wait for demand before it completes, in the order of their arrival" in
    assertAllStagesStopped {
      val setup = new Setup(connections = 3, demand = 1)
      import setup._
      send("/1")
      val connections = Vector.fill(3)(expectAttempt().establish())
      val Vector((first, request1), (second, request2), (third, request3)) = Vector("/1", "/2", "/3").map { path =>
        if (path != "/1") send(path)
        val connection = expectDispatch()
        connection -> connection.expectRequest(path)
      }: @unchecked
      Set(first, second, third) shouldBe connections.toSet

      first.respondTo(request1)
      expectResponse("/1")
      third.respondTo(request3)
      second.respondTo(request2)
      input.sendComplete()
      connections.foreach(_.requests.expectComplete())
      connections.foreach(_.responses.sendComplete())
      output.expectNoMessage(100.millis)

      output.request(1)
      expectResponse("/3")
      output.request(1)
      expectResponse("/2")
      output.expectComplete()
    }

    "still send a request that waits for a connection when the requests are completed" in assertAllStagesStopped {
      val setup = new Setup(connections = 2)
      import setup._
      send("/1")
      val connection = expectAttempt()
      expectAttempt().refuse()
      input.sendComplete()
      output.expectNoMessage(100.millis)

      connection.establish()
      connection.respondTo(connection.expectRequest("/1"))
      connection.requests.expectComplete()
      connection.responses.sendComplete()
      expectResponse("/1")
      // the other connection does not wait for its next attempt
      output.expectComplete()
    }

    "complete at once if there was no request" in assertAllStagesStopped {
      val setup = new Setup(connections = 2)
      import setup._
      input.sendComplete()
      output.expectComplete()
      expectNoAttempt()
    }

    "close all connections if the responses are cancelled" in assertAllStagesStopped {
      val setup = new Setup(connections = 3)
      import setup._
      send("/1")
      val connections = Vector.fill(3)(expectAttempt())
      connections.take(2).foreach(_.establish())
      connections.head.expectRequest("/1")

      output.cancel()
      input.expectCancellation()
      connections.foreach(_.responses.expectCancellation())
    }

    "fail all connections if the requests fail" in assertAllStagesStopped {
      val setup = new Setup(connections = 3)
      import setup._
      val connections = establishAll()

      val failure = new RuntimeException("no more requests")
      input.sendError(failure)
      output.expectError(failure)
      connections.foreach(_.requests.expectError(failure))
      connections.foreach(_.responses.expectCancellation())
    }

    "work like the flow for a single connection if there is only one" in assertAllStagesStopped {
      val setup = new Setup(connections = 1, defaultSettings.withMaxPersistentAttempts(1))
      import setup._
      send("/1")
      val connection = expectAttempt().establish()
      connection.expectRequest("/1")
      send("/2")
      connection.expectRequest("/2")
      expectNoAttempt()
      connection.responses.sendComplete()
      Set(output.expectNext(), output.expectNext()).map(_.attribute(requestId).get.id) shouldBe Set("/1", "/2")

      send("/3")
      expectAttempt().refuse()
      expectResponse("/3", StatusCodes.ServiceUnavailable)
      output.expectError()
      input.expectCancellation()
    }

    "require at least one connection" in {
      val builder = Http().connectionTo("example.test")
      for (connections <- Seq(0, -1)) {
        val expected = s"requirement failed: connections must be greater than 0, but was $connections"
        intercept[IllegalArgumentException](builder.managedPersistentHttp2(connections)).getMessage shouldBe expected
        intercept[IllegalArgumentException](
          builder.managedPersistentHttp2WithPriorKnowledge(connections)).getMessage shouldBe expected
      }
    }
  }
}

class Http2PersistentMultiConnectionTcpSpec extends PekkoSpecWithMaterializer with ScalaFutures with Eventually {
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(5.seconds, 10.millis)

  "A managed HTTP/2 client with several connections" should {
    for (tls <- Seq(true, false))
      s"spread requests over the addresses that a custom resolver returns (tls = $tls)" in assertAllStagesStopped {
        val bindings = Vector.tabulate(2) { n =>
          val server = Http().newServerAt("localhost", 0)
          (if (tls) server.enableHttps(ExampleHttpContexts.exampleServerContext) else server)
            .bindSync(_ => HttpResponse(entity = n.toString)).futureValue
        }
        val lookups = new AtomicInteger
        val transport = ClientTransport.withCustomResolver { (_, _) =>
          Future.successful(bindings(lookups.getAndIncrement() % bindings.size).localAddress)
        }
        val builder = Http().connectionTo("pekko.example.org")
          .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)
          .withClientConnectionSettings(ClientConnectionSettings(system).withTransport(transport))
        val client = if (tls) builder.managedPersistentHttp2(2) else builder.managedPersistentHttp2WithPriorKnowledge(2)

        val requests = TestPublisher.probe[HttpRequest]()
        val responses = TestSubscriber.probe[String]()
        Source.fromPublisher(requests).via(client)
          .mapAsync(1)(_.entity.toStrict(3.seconds).map(_.data.utf8String)(system.dispatcher))
          .runWith(Sink.fromSubscriber(responses))
        def servedBy(): String = {
          requests.sendNext(HttpRequest())
          responses.requestNext()
        }

        val first = servedBy()
        // the other connection may take longer to get ready
        eventually(servedBy() should not be first)
        Seq.fill(6)(servedBy()).count(_ == first) shouldBe 3
        lookups.get shouldBe 2

        requests.sendComplete()
        responses.expectComplete()
        bindings.foreach(_.terminate(1.second).futureValue)
      }
  }
}
