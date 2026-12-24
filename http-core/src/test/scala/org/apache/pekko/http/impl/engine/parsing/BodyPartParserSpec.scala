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

      s"skip boundaries that no line end follows ($layout)" in {
        undefined.defineOnce(bytes("XYZABC XYZABC\rXYZABC-- XYZAB XYZABC\r\n")) shouldEqual crlf
        undefined.defineOnce(bytes("XYZABC XYZABC\rXYZABC-- XYZAB XYZABC\n")) shouldEqual lf
      }

      s"stay undefined while the line end is not known ($layout)" in {
        for (input <- Seq("", "--XYZAB", "--XYZABC", "--XYZABC\r", "--XYZABC--\r\n", "preamble\r\n"))
          undefined.defineOnce(bytes(input)) shouldEqual undefined
      }
    }
  }
}
