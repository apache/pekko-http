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

package org.apache.pekko.http.impl.util

import org.apache.pekko
import pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class BoundedSliceSpec extends AnyWordSpec with Matchers {

  private def bytes(length: Int): ByteString = ByteString.fromArrayUnsafe(Array.tabulate(length)(_.toByte))

  /** The size of the arrays that `bytes` keeps alive */
  private def retained(bytes: ByteString): Int = bytes.asByteBuffersUnsafe.map(_.array.length).sum

  private def shareArray(a: ByteString, b: ByteString): Boolean =
    a.asByteBuffersUnsafe.exists(x => b.asByteBuffersUnsafe.exists(_.array eq x.array))

  "BoundedSlice" should {
    "return the requested bytes and keep at most twice their size alive" in {
      val read = bytes(24)
      val inputs = Seq(
        "a read" -> read,
        "a read of odd length" -> bytes(23),
        "the rest of a read" -> read.drop(3),
        "the start of a read" -> read.take(20),
        "two reads" -> (read ++ read),
        "the rest of a read and another read" -> (read.drop(20) ++ read),
        "three reads" -> (read ++ read ++ read),
        "nothing" -> ByteString.empty)
      for {
        (name, input) <- inputs
        start <- 0 to input.length
        end <- start to input.length
      } withClue(s"$start until $end of $name: ") {
        val slice = BoundedSlice(input, start, end)
        slice shouldEqual input.slice(start, end)
        retained(slice) should be <= 2 * slice.length
      }
    }

    "not copy bytes that make up at least half of a read" in {
      val read = bytes(100)
      shareArray(BoundedSlice(read, 0, 100), read) shouldBe true
      shareArray(BoundedSlice(read, 5, 98), read) shouldBe true
      shareArray(BoundedSlice(read, 50, 100), read) shouldBe true
    }

    "copy bytes that make up less than half of a read" in {
      val read = bytes(100)
      shareArray(BoundedSlice(read, 51, 100), read) shouldBe false
      shareArray(BoundedSlice(read, 5, 6), read) shouldBe false
    }

    "copy bytes out of input that may keep more alive than its own size" in {
      val read = bytes(100)
      val rest = read.drop(90)
      shareArray(BoundedSlice(rest, 1, 10), read) shouldBe false
      shareArray(BoundedSlice(rest ++ bytes(5), 1, 10), read) shouldBe false
    }
  }
}
