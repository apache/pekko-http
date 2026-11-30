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

package org.apache.pekko.http.scaladsl.model.headers

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import org.apache.pekko
import pekko.http.scaladsl.model.MediaTypes

class AcceptQuotedParametersSpec extends AnyFreeSpec with Matchers {
  "Public Accept parsing should preserve and distinguish quoted parameter values" in {
    val value = "text/plain; label=\"spring  edition\",\t  text/plain; label=\"spring edition\""
    val header = Accept.parseFromValueString(value).fold(errors => fail(errors.mkString(", ")), identity)
    val doubleSpace = MediaTypes.`text/plain`.withParams(Map("label" -> "spring  edition"))
    val singleSpace = MediaTypes.`text/plain`.withParams(Map("label" -> "spring edition"))

    header.mediaRanges.map(_.params("label")) shouldEqual Seq("spring  edition", "spring edition")
    header.mediaRanges.head.matches(doubleSpace) shouldBe true
    header.mediaRanges.head.matches(singleSpace) shouldBe false
    header.mediaRanges(1).matches(singleSpace) shouldBe true
    header.mediaRanges(1).matches(doubleSpace) shouldBe false
    header.value shouldEqual """text/plain; label="spring  edition", text/plain; label="spring edition""""
  }
}
