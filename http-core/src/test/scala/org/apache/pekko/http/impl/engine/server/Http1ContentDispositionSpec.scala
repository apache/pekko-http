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

package org.apache.pekko.http.impl.engine.server

import java.io.{ BufferedReader, InputStreamReader, StringWriter }
import java.net.Socket
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.LinkedHashMap

import scala.collection.immutable.TreeMap
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.Using

import org.apache.pekko
import pekko.http.impl.util._
import pekko.http.javadsl.model.headers.{
  ContentDisposition => JavaContentDisposition,
  ContentDispositionTypes => JavaDispositionTypes
}
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{
  HttpEntity,
  HttpHeader,
  HttpRequest,
  HttpResponse,
  MediaTypes,
  Multipart,
  StatusCodes
}
import pekko.http.scaladsl.model.headers.{ `Content-Disposition`, ContentDispositionTypes }
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.testkit._

class Http1ContentDispositionSpec extends PekkoSpecWithMaterializer {
  private val host = "127.0.0.1"
  private val expectedMultipartBody =
    "--report-boundary\r\nContent-Type: text/plain; charset=UTF-8\r\n" +
    "Content-Disposition: attachment; FiLeNaMe=\"report.txt\"\r\n\r\n" +
    "ready\r\n--report-boundary--"

  "The HTTP/1.1 server" should {
    "derive an extended filename from a mixed-case Scala filename parameter" in {
      val automatic = `Content-Disposition`(ContentDispositionTypes.attachment, Map("FiLeNaMe" -> "€ rates.txt"))
      check(automatic, """attachment; filename="? rates.txt"; filename*=UTF-8''%E2%82%AC%20rates.txt""")
    }

    "honor filename keys from a Scala map with case-insensitive ordering" in {
      implicit val keyOrdering: Ordering[String] = Ordering.comparatorToOrdering(String.CASE_INSENSITIVE_ORDER)
      val params = TreeMap("FiLeNaMe" -> "100% complete.txt")
      val disposition = `Content-Disposition`(ContentDispositionTypes.attachment, params)
      check(disposition, """attachment; filename="100? complete.txt"; filename*=UTF-8''100%25%20complete.txt""")
      disposition.params.keys.toList shouldBe List("FiLeNaMe")
    }

    "not synthesize a filename from a differently named parameter with an equivalent map key" in {
      implicit val keyOrdering: Ordering[String] = Ordering.by[String, Int](_.length)
      val params = TreeMap("document" -> "100% complete.txt")
      check(`Content-Disposition`(ContentDispositionTypes.attachment, params),
        """attachment; document="100% complete.txt"""")
    }

    "preserve a mixed-case Java extended filename and order its fallback first" in {
      val pair = new LinkedHashMap[String, String]
      val _ = pair.put("FiLeNaMe*", "café + rates.txt")
      val _ = pair.put("FiLeNaMe", "euro-rates.txt")
      val explicit = JavaContentDisposition.create(JavaDispositionTypes.ATTACHMENT, pair)
      explicit.getParams shouldBe pair
      check(explicit, """attachment; filename="euro-rates.txt"; filename*=UTF-8''caf%C3%A9%20+%20rates.txt""")
    }

    "not synthesize a second extended filename when filename aliases conflict alongside an explicit FiLeNaMe*" in {
      val pair = new LinkedHashMap[String, String]
      val _ = pair.put("filename", "€ rates.txt")
      val _ = pair.put("FILENAME", "other.txt")
      val _ = pair.put("FiLeNaMe*", "café.txt")
      val explicit = JavaContentDisposition.create(JavaDispositionTypes.ATTACHMENT, pair)
      check(explicit,
        """attachment; FILENAME="other.txt"; filename="? rates.txt"; filename*=UTF-8''caf%C3%A9.txt""")
    }

    "leave attachment parameter spelling unchanged inside a multipart body" in {
      val header = `Content-Disposition`(ContentDispositionTypes.attachment, Map("FiLeNaMe" -> "report.txt"))
      val part = Multipart.General.BodyPart.Strict(HttpEntity("ready"), List(header))
      val multipart = Multipart.General.Strict(MediaTypes.`multipart/mixed`, List(part)).toEntity("report-boundary")

      withResponse(HttpResponse(entity = multipart)) { (lines, body) =>
        dispositions(lines) shouldBe empty
        body shouldBe expectedMultipartBody
      }
    }

    "leave attachment parameter spelling unchanged inside a streamed multipart body" in {
      val header = `Content-Disposition`(ContentDispositionTypes.attachment, Map("FiLeNaMe" -> "report.txt"))
      val part = Multipart.General.BodyPart(HttpEntity("ready"), List(header))
      val multipart = Multipart.General(MediaTypes.`multipart/mixed`, Source.single(part)).toEntity("report-boundary")

      withBinding(HttpResponse(entity = multipart)) { (binding, timeout) =>
        val body = Source.single(HttpRequest(uri = "/download"))
          .via(Http().outgoingConnection(host, binding.localAddress.getPort))
          .mapAsync(1) { response =>
            response.status shouldBe StatusCodes.OK
            response.headers.exists(_.is("content-disposition")) shouldBe false
            response.entity.isChunked shouldBe true
            response.entity.toStrict(timeout)
          }
          .runWith(Sink.head)
          .awaitResult(timeout)
        body.data.utf8String shouldBe expectedMultipartBody
      }
    }
  }

  private def dispositions(lines: List[String]): List[String] = {
    val prefix = "Content-Disposition:"
    lines.filter(_.regionMatches(true, 0, prefix, 0, prefix.length)).map(_.substring(prefix.length).trim)
  }

  private def check(disposition: HttpHeader, expected: String): Unit =
    withResponse(HttpResponse(headers = List(disposition), entity = "ready")) { (lines, body) =>
      dispositions(lines) shouldBe List(expected)
      body shouldBe "ready"
    }

  private def withResponse(response: HttpResponse)(verify: (List[String], String) => Unit): Unit =
    withBinding(response) { (binding, timeout) =>
      Using.resource(new Socket()) { peer =>
        peer.connect(binding.localAddress, timeout.toMillis.toInt)
        peer.setSoTimeout(timeout.toMillis.toInt)
        val out = peer.getOutputStream
        out.write(
          s"GET /download HTTP/1.1\r\nHost: $host:${binding.localAddress.getPort}\r\nConnection: close\r\n\r\n"
            .getBytes(US_ASCII))
        out.flush()

        val reader = new BufferedReader(new InputStreamReader(peer.getInputStream, US_ASCII))
        reader.readLine() should startWith("HTTP/1.1 200 ")
        val lines = Iterator.continually(reader.readLine()).takeWhile(line => line != null && line.nonEmpty).toList
        val body = new StringWriter
        val _ = reader.transferTo(body)
        verify(lines, body.toString)
      }
    }

  private def withBinding(response: HttpResponse)(verify: (Http.ServerBinding, FiniteDuration) => Unit): Unit =
    assertAllStagesStopped {
      val timeout = 5.seconds.dilated
      val binding = Http().newServerAt(host, 0).bind(_ => Future.successful(response)).awaitResult(timeout)

      try verify(binding, timeout)
      finally {
        val _ = binding.terminate(1.second.dilated).awaitResult(timeout)
      }
    }
}
