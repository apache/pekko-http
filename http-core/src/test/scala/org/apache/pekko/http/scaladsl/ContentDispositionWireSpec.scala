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

package org.apache.pekko.http.scaladsl

import java.io.{ BufferedInputStream, ByteArrayOutputStream }
import java.net.Socket
import java.nio.charset.StandardCharsets.US_ASCII

import scala.collection.immutable.ListMap
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util._
import pekko.http.scaladsl.model.{ HttpProtocols, HttpRequest, HttpResponse, StatusCodes }
import pekko.http.scaladsl.model.headers.{ `Content-Disposition`, ContentDispositionTypes }
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.testkit._
import pekko.util.ByteString

class ContentDispositionWireSpec extends PekkoSpecWithMaterializer {
  import system.dispatcher

  "An HTTP/1.1 attachment response" should {
    "preserve the ASCII fallback on the wire and select the extended filename in the client" in {
      val host = "127.0.0.1"
      val timeout = 3.seconds.dilated
      val disposition = `Content-Disposition`(ContentDispositionTypes.attachment,
        ListMap("filename*" -> "résumé.txt", "filename" -> "resume.txt"))
      val response = HttpResponse(headers = List(disposition), entity = "Quarterly summary")
      val binding = Http().newServerAt(host, 0).bindSync(_ => response).awaitResult(timeout)
      val port = binding.localAddress.getPort

      try {
        // Inspect the original field before the modeled client deliberately normalizes it.
        val socket = new Socket()
        val (rawHead, rawBody) = try {
          socket.connect(binding.localAddress, timeout.toMillis.toInt)
          socket.setSoTimeout(timeout.toMillis.toInt)
          val request = s"GET /download HTTP/1.1\r\nHost: $host:$port\r\n\r\n"
          socket.getOutputStream.write(request.getBytes(US_ASCII))

          val input = new BufferedInputStream(socket.getInputStream)
          val headerBytes = new ByteArrayOutputStream
          val endOfHeaders = 0x0D0A0D0A // CRLF CRLF
          var lastFour = 0
          while (lastFour != endOfHeaders && headerBytes.size() < 4096) {
            val next = input.read()
            if (next < 0) fail("Connection closed before the response headers ended")
            headerBytes.write(next)
            lastFour = (lastFour << 8) | next
          }
          lastFour shouldBe endOfHeaders
          (new String(headerBytes.toByteArray, US_ASCII), ByteString(input.readNBytes(17)))
        } finally socket.close()

        val lines = rawHead.split("\r\n")
        lines.head should startWith("HTTP/1.1 200 ")
        val fieldName = "Content-Disposition"
        val fields = lines.iterator.drop(1)
          .filter(_.takeWhile(_ != ':').equalsIgnoreCase(fieldName))
          .map(_.drop(fieldName.length + 1))
          .toList
        fields shouldBe List(""" attachment; filename="resume.txt"; filename*=UTF-8''r%C3%A9sum%C3%A9.txt""")
        rawBody shouldBe ByteString("Quarterly summary")

        val (received, body) = Source.single(HttpRequest(uri = "/download"))
          .via(Http().connectionTo(host).toPort(port).http())
          .mapAsync(1) { result =>
            result.entity.toStrict(timeout).map(strict => result -> strict.data)
          }
          .runWith(Sink.head)
          .awaitResult(timeout)

        received.protocol shouldBe HttpProtocols.`HTTP/1.1`
        received.status shouldBe StatusCodes.OK
        received.header[`Content-Disposition`].map(_.dispositionType) shouldBe Some(ContentDispositionTypes.attachment)
        received.header[`Content-Disposition`].flatMap(_.params.get("filename")) shouldBe Some("résumé.txt")
        body shouldBe ByteString("Quarterly summary")
      } finally binding.terminate(1.second.dilated).awaitResult(timeout)
    }
  }
}
