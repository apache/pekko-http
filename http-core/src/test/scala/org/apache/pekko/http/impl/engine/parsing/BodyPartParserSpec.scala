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

package org.apache.pekko.http.impl.engine.parsing

import org.apache.pekko
import pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class BodyPartParserSpec extends AnyWordSpec with Matchers {
  import BodyPartParser._

  private val boundary = "XYZABC"
  private val undefined = UndefinedEndOfLineConfiguration(boundary)
  private val crlf = DefinedEndOfLineConfiguration("\r\n", boundary)
  private val lf = DefinedEndOfLineConfiguration("\n", boundary)

  private def fragmented(string: String): ByteString =
    string.map(c => ByteString(c.toString)).foldLeft(ByteString.empty)(_ ++ _)

  "The end of line detection of the BodyPartParser" should {
    for ((layout, bytes) <- Seq[(String, String => ByteString)](
        "compact" -> (ByteString(_)),
        "fragmented" -> fragmented)) {
      s"go by the line end after the first boundary line ($layout)" in {
        undefined.defineOnce(bytes("--XYZABC\r\nAge: 12")) shouldEqual crlf
        undefined.defineOnce(bytes("--XYZABC\nAge: 12")) shouldEqual lf
        undefined.defineOnce(bytes("preamble\n--XYZABC\r\n")) shouldEqual crlf
      }

      s"go by the line end after the transport padding of the first boundary line ($layout)" in {
        undefined.defineOnce(bytes("--XYZABC \t\r\nAge: 12")) shouldEqual crlf
        undefined.defineOnce(bytes("--XYZABC\t \nAge: 12")) shouldEqual lf
        undefined.defineOnce(bytes(s"--XYZABC${" " * maxTransportPaddingLength}\nAge: 12")) shouldEqual lf
        undefined.defineOnce(bytes(s"--XYZABC${" " * (maxTransportPaddingLength + 1)}\n--XYZABC\r\n")) shouldEqual crlf
      }

      s"go by a boundary line with transport padding only at the start of a line ($layout)" in {
        undefined.defineOnce(bytes("XYZABC \nnote --XYZABC\t\n--XYZABC \t\r\n")) shouldEqual crlf
        undefined.defineOnce(bytes("XYZABC \r\nnote --XYZABC \r\n--XYZABC\t\n")) shouldEqual lf
        undefined.defineOnce(bytes("XYZABC \r\nnote --XYZABC \r\n")) shouldEqual undefined
        undefined.defineOnce(bytes("--XYZABC \nAge: 12"), entityStart = false) shouldEqual undefined
        undefined.defineOnce(bytes("--XYZABC \n--XYZABC\t\r\n"), entityStart = false) shouldEqual crlf
        // only padding after the boundary: the first line is a boundary line, the line end is its own
        undefined.defineOnce(bytes("--XYZABC \n--XYZABC\r\n")) shouldEqual lf
      }

      s"skip boundaries that no line end follows ($layout)" in {
        // other bytes than a line end after the boundary, a closing delimiter, and a boundary that is only a prefix
        val skipped = "--XYZABCD\n--XYZABC x\n--XYZABC\r \n--XYZABC--\n--XYZAB\n"
        undefined.defineOnce(bytes(skipped + "--XYZABC\r\n")) shouldEqual crlf
        undefined.defineOnce(bytes(skipped + "--XYZABC\n")) shouldEqual lf
      }

      s"skip boundaries that do not start a line ($layout)" in {
        // the boundary without the dashes, and after other text in the line
        undefined.defineOnce(bytes("XYZABC\nnote --XYZABC\n--XYZABC\r\n")) shouldEqual crlf
        undefined.defineOnce(bytes("XYZABC\r\nnote --XYZABC\r\n--XYZABC\n")) shouldEqual lf
        undefined.defineOnce(bytes("XYZABC\r\nnote --XYZABC\r\n")) shouldEqual undefined
      }

      s"only go by a boundary at the start of the input if the entity starts there ($layout)" in {
        undefined.defineOnce(bytes("--XYZABC\nAge: 12"), entityStart = false) shouldEqual undefined
        undefined.defineOnce(bytes("--XYZABC\n--XYZABC\r\n"), entityStart = false) shouldEqual crlf
      }

      s"stay undefined while the line end is not known ($layout)" in {
        for (input <- Seq("", "--XYZAB", "--XYZABC", "--XYZABC\r", "--XYZABC \t", "--XYZABC \r", "--XYZABC--\r\n",
            "preamble\r\n"))
          undefined.defineOnce(bytes(input)) shouldEqual undefined
      }
    }
  }
}
