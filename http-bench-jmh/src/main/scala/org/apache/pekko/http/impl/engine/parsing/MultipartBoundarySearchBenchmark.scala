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

import org.openjdk.jmh.annotations._

import org.apache.pekko
import pekko.http.CommonBenchmark
import pekko.util.ByteString

/**
 * Measures how the multipart parser finds the boundary to detect which line end an entity uses.
 *
 * `detectLineEnd` runs the parser's own code, so it can be compared between versions. The other benchmarks compare the
 * ways to search for the boundary within one run:
 *
 *  - `searchNewByteString` encodes the boundary into a new `ByteString` for each search
 *  - `searchByteString` searches for a `ByteString` that is created once
 *  - `searchByteArray` searches for an `Array[Byte]` that is created once
 */
class MultipartBoundarySearchBenchmark extends CommonBenchmark {
  import BodyPartParser._

  @Param(Array("compact", "fragmented"))
  var layout: String = null

  // start: the entity starts with the boundary line, as is usual
  // preamble: 1 KB of text comes before the boundary line
  // near-misses: 1 KB of boundaries that differ in the last character comes before the boundary line
  @Param(Array("start", "preamble", "near-misses"))
  var content: String = null

  private val boundary = "gc0p4Jq0M2Yt08jU534c0pAb"
  private val boundaryByteString = ByteString(boundary)
  private val boundaryBytes = boundary.getBytes("US-ASCII")

  private var undefined: UndefinedEndOfLineConfiguration = null
  private var input: ByteString = null

  @Setup
  def setup(): Unit = {
    val before = content match {
      case "start"       => ""
      case "preamble"    => "this is the preamble, to be ignored\r\n" * 28
      case "near-misses" => (boundary.init + "X") * 42 + "\r\n"
    }
    val bytes = ByteString(
      before + s"--$boundary\r\nContent-Disposition: form-data; name=field\r\n\r\nvalue\r\n--$boundary--")
    input = layout match {
      case "compact"    => bytes
      case "fragmented" => bytes.grouped(64).map(_.compact).foldLeft(ByteString.empty)(_ ++ _)
    }
    undefined = UndefinedEndOfLineConfiguration(boundary)

    val expected = before.length + 2
    require(undefined.defineOnce(input) == DefinedEndOfLineConfiguration("\r\n", boundary))
    require(searchNewByteString() == expected)
    require(searchByteString() == expected)
    require(searchByteArray() == expected)
  }

  // includes creating the configuration for the line end that was found
  @Benchmark
  def detectLineEnd(): Any = undefined.defineOnce(input)

  @Benchmark
  def searchNewByteString(): Int = input.indexOfSlice(ByteString(boundary), 0)

  @Benchmark
  def searchByteString(): Int = input.indexOfSlice(boundaryByteString, 0)

  @Benchmark
  def searchByteArray(): Int = input.indexOfSlice(boundaryBytes, 0)
}
