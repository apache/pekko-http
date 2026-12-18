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

package docs.http.scaladsl

import org.apache.pekko
import pekko.http.impl.util.ExampleHttpContexts
import pekko.http.scaladsl.model.{ HttpRequest, HttpResponse, StatusCodes }

//#bindAndHandleSecure
import scala.concurrent.Future

//#bindAndHandleSecure

//#bindAndHandleSecure
//#bindAndHandlePlain
import org.apache.pekko
import pekko.http.scaladsl.Http
//#bindAndHandlePlain
//#bindAndHandleSecure

//#bindAndHandleSecure
import pekko.http.scaladsl.HttpsConnectionContext
//#bindAndHandleSecure

// #http2ClientWithPriorKnowledge
// #http2Client
import org.apache.pekko.http.scaladsl.Http

// #http2Client
// #http2ClientWithPriorKnowledge

//#bindAndHandlePlain
import pekko.http.scaladsl.HttpConnectionContext

//#bindAndHandlePlain

import pekko.actor.ActorSystem

object Http2Spec {
  implicit val system: ActorSystem = ActorSystem()

  {
    val asyncHandler: HttpRequest => Future[HttpResponse] =
      _ => Future.successful(HttpResponse(status = StatusCodes.ImATeapot))
    val httpsServerContext: HttpsConnectionContext = ExampleHttpContexts.exampleServerContext

    // #bindAndHandleSecure
    Http().newServerAt(interface = "localhost", port = 8443).enableHttps(httpsServerContext).bind(asyncHandler)
    // #bindAndHandleSecure
  }

  {
    import pekko.http.scaladsl.server.Route
    import pekko.http.scaladsl.server.directives.RouteDirectives.complete

    val handler: HttpRequest => Future[HttpResponse] =
      Route.toFunction(complete(StatusCodes.ImATeapot))
    // #bindAndHandlePlain
    Http().newServerAt("localhost", 8080).bind(handler)
    // #bindAndHandlePlain
  }

  {
    // #http2Client
    Http().connectionTo("localhost").toPort(8443).http2()
    // #http2Client
    // #http2ClientWithPriorKnowledge
    Http().connectionTo("localhost").toPort(8080).http2WithPriorKnowledge()
    // #http2ClientWithPriorKnowledge
  }

  {
    // #trailingHeaders
    import org.apache.pekko
    import pekko.http.scaladsl.model.ContentTypes
    import pekko.http.scaladsl.model.HttpEntity
    import pekko.http.scaladsl.model.Trailer
    import pekko.http.scaladsl.model.AttributeKeys.trailer
    import pekko.http.scaladsl.model.headers.RawHeader
    import pekko.util.ByteString

    HttpResponse(StatusCodes.OK, entity = HttpEntity.Strict(ContentTypes.`text/plain(UTF-8)`, ByteString("Tralala")))
      .addAttribute(trailer, Trailer(RawHeader("name", "value")))
    // #trailingHeaders
  }
}

private[scaladsl] object Http2EarlyHintsExample {
  // #http2EarlyHintsObserver
  import scala.concurrent.Future
  import scala.util.Failure

  import org.apache.pekko.Done
  import org.apache.pekko.actor.ActorSystem
  import org.apache.pekko.http.scaladsl.OutgoingConnectionBuilder
  import org.apache.pekko.http.scaladsl.model.{ EarlyHintsObserver, HttpRequest, StatusCode }
  import org.apache.pekko.stream.scaladsl.{ Keep, Sink, Source }
  import org.apache.pekko.util.ByteString

  def observeEarlyHints(
      connection: OutgoingConnectionBuilder,
      entitySink: Sink[ByteString, Future[Done]])(
      implicit system: ActorSystem): (Future[StatusCode], Future[Done]) = {
    import system.dispatcher

    val (observer, hintsDone) = EarlyHintsObserver.source(8)
      .toMat(Sink.foreach(hint => println(hint.headers)))(Keep.both)
      .run()
    val request = HttpRequest(uri = "/").addAttribute(EarlyHintsObserver.attributeKey, observer)

    val responseStatus = Source.single(request)
      .via(connection.http2())
      .mapAsync(1) { response =>
        response.entity.dataBytes.runWith(entitySink).map(_ => response.status)
      }
      .runWith(Sink.head)
      .andThen { case Failure(_) => observer.complete() }

    (responseStatus, hintsDone)
  }
  // #http2EarlyHintsObserver
}

class Http2EarlyHintsExampleSpec extends org.apache.pekko.testkit.PekkoSpec with org.scalatest.concurrent.ScalaFutures {
  import scala.concurrent.Promise
  import scala.concurrent.duration._
  import scala.jdk.FutureConverters._

  import pekko.Done
  import pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpProtocol, HttpProtocols }
  import pekko.http.scaladsl.settings.{ ClientConnectionSettings, ServerSettings }
  import pekko.stream.scaladsl.{ Sink, Source }
  import pekko.util.ByteString

  import org.scalatest.time.{ Millis, Seconds, Span }

  override implicit val patience: PatienceConfig = PatienceConfig(Span(5, Seconds), Span(15, Millis))

  "The HTTP/2 Early Hints guide" should {
    for (language <- Seq("Scala", "Java")) {
      s"complete the $language observer before the streamed response entity finishes" in {
        import system.dispatcher

        val requestProtocol = Promise[HttpProtocol]()
        val bodyTail = Promise[ByteString]()
        val binding = Http().newServerAt("127.0.0.1", 0)
          .enableHttps(ExampleHttpContexts.exampleServerContext)
          .withSettings(ServerSettings(system).withEnableHttp2(true))
          .bindSync { request =>
            val _ = requestProtocol.trySuccess(request.protocol)
            val body = Source.single(ByteString("early ")).concat(Source.future(bodyTail.future))
            HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, 10L, body))
          }
          .futureValue

        try {
          val host = "pekko.example.org"
          val port = binding.localAddress.getPort
          val context = ExampleHttpContexts.exampleClientContext
          val settings = ClientConnectionSettings(system)
            .withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress))
          val receivedBody = Promise[ByteString]()
          val entitySink: Sink[ByteString, Future[Done]] = Sink.fold[ByteString, ByteString](ByteString.empty)(_ ++ _)
            .mapMaterializedValue { consumed =>
              val _ = receivedBody.completeWith(consumed)
              consumed.map(_ => Done)
            }

          val observation: (Future[pekko.http.javadsl.model.StatusCode], Future[Done]) =
            if (language == "Scala") {
              val connection = Http().connectionTo(host).toPort(port)
                .withCustomHttpsConnectionContext(context).withClientConnectionSettings(settings)
              Http2EarlyHintsExample.observeEarlyHints(connection, entitySink)
            } else {
              val connection = pekko.http.javadsl.Http.get(system).connectionTo(host).toPort(port)
                .withCustomHttpsConnectionContext(context).withClientConnectionSettings(settings)
              val javaSink = entitySink.mapMaterializedValue(_.asJava).asJava[ByteString]
              val result = docs.http.javadsl.Http2Test.observeEarlyHints(system, connection, javaSink)
              (result.first.asScala, result.second.asScala)
            }

          val (status, hintsDone) = observation
          requestProtocol.future.futureValue shouldBe HttpProtocols.`HTTP/2.0`
          // The client must settle the hint sink while the response entity is still streaming.
          hintsDone.futureValue shouldBe Done
          bodyTail.success(ByteString("body"))
          status.futureValue.intValue() shouldBe 200
          receivedBody.future.futureValue shouldBe ByteString("early body")
        } finally {
          val _ = bodyTail.trySuccess(ByteString("body"))
          binding.terminate(1.second).futureValue
        }
      }
    }
  }
}
