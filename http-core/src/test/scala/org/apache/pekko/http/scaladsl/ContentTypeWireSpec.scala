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

import java.io.{ BufferedReader, BufferedWriter, InputStreamReader, OutputStreamWriter }
import java.net.Socket
import java.nio.charset.StandardCharsets.US_ASCII

import scala.concurrent.Await
import scala.concurrent.duration._

import org.apache.pekko
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.model.{ ContentType, HttpCharsets, HttpResponse, StatusCodes }
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.testkit.Utils
import pekko.testkit.{ TestDuration, TestProbe }
import pekko.util.ByteString

class ContentTypeWireSpec extends PekkoSpecWithMaterializer {
  import system.dispatcher

  "HTTP/1.1 Content-Type" should {
    "preserve quoted parameter text across requests on one TCP connection" in Utils.assertAllStagesStopped {
      val timeout = 3.seconds.dilated
      val host = "127.0.0.1"
      val requests = TestProbe()
      val binding = Await.result(
        Http().newServerAt(host, 0).withSettings(ServerSettings(system).withEnableHttp2(false)).bind { request =>
          request.entity.toStrict(timeout).map { entity =>
            val rawLabel =
              request.headers.collectFirst { case header: RawHeader if header.is("x-label") => header.value }
            requests.ref ! ((entity.contentType, entity.data, rawLabel))
            HttpResponse(StatusCodes.NoContent)
          }
        },
        timeout)

      try {
        val peer = new Socket
        try {
          peer.connect(binding.localAddress, timeout.toMillis.toInt)
          peer.setSoTimeout(timeout.toMillis.toInt)
          val requestOut = new BufferedWriter(new OutputStreamWriter(peer.getOutputStream, US_ASCII))
          val responseIn = new BufferedReader(new InputStreamReader(peer.getInputStream, US_ASCII))
          val authority = host + ":" + binding.localAddress.getPort

          def post(contentType: String): Unit = {
            requestOut.write(
              s"POST /note HTTP/1.1\r\nHost: $authority\r\nContent-Type: $contentType\r\n" +
              "X-Label: ordinary\tlabel\r\nContent-Length: 1\r\n\r\nx")
            requestOut.flush()
            responseIn.readLine() shouldBe "HTTP/1.1 204 No Content"
            var line = responseIn.readLine()
            while (line != null && line.nonEmpty) line = responseIn.readLine()
            line shouldBe ""
          }

          def quotedLabel(label: String): String =
            s"Application/Vnd.Example.Notes;\tCharset=\"LaTiN1\"; label=\"$label\"\t "

          val plain = """application/vnd.example.notes; label="plain edition"; charset=ISO-8859-1""" -> "plain edition"
          val space = quotedLabel("spring edition") -> "spring edition"
          val tab = quotedLabel("spring\tedition") -> "spring\tedition"
          // Repeat both spellings on the same connection to exercise distinct header cache keys.
          List(plain, space, tab, space, tab).foreach { case (value, expectedLabel) =>
            post(value)
            val (contentType, body, rawLabel) =
              requests.expectMsgType[(ContentType, ByteString, Option[String])](timeout)
            contentType.mediaType.mainType shouldBe "application"
            contentType.mediaType.subType shouldBe "vnd.example.notes"
            contentType.mediaType.params shouldBe Map("label" -> expectedLabel)
            contentType.charsetOption shouldBe Some(HttpCharsets.`ISO-8859-1`)
            body shouldBe ByteString("x")
            rawLabel shouldBe Some("ordinary label")
          }
        } finally peer.close()
      } finally {
        val _ = Await.result(binding.terminate(1.second.dilated), timeout)
      }
    }
  }
}
