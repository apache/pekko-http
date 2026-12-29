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
import org.openjdk.jmh.infra.Blackhole

import org.apache.pekko
import pekko.event.NoLogging
import pekko.http.CommonBenchmark
import pekko.http.impl.engine.parsing.ParserOutput.{ EntityChunk, NeedMoreData, ResponseStart }
import pekko.http.impl.settings.ParserSettingsImpl
import pekko.http.scaladsl.model.HttpMethods
import pekko.util.ByteString

import com.typesafe.config.ConfigFactory

/**
 * Parses the chunks of a chunked HTTP/1.1 response that never ends.
 *
 * One operation is one network read, which holds `chunksPerRead` complete chunks. Like the reads that the TCP and TLS
 * stages hand out, it is a ByteString that is backed by an array of just its size.
 */
class ChunkParsingBenchmark extends CommonBenchmark {

  @Param(Array("64", "1024", "16384", "65536"))
  var chunkSize: Int = 0

  // 1: the chunk makes up nearly all of the read, 8: it makes up less than half of it
  @Param(Array("1", "8"))
  var chunksPerRead: Int = 0

  private var parser: HttpResponseParser = null
  private var read: ByteString = null

  // The parser fails after `max-chunk-count` chunks of one response. A new one per iteration keeps long runs below that.
  @Setup(Level.Iteration)
  def setup(): Unit = {
    val root = ConfigFactory.load()
    val settings = ParserSettingsImpl.fromSubConfig(root, root.getConfig("pekko.http.client.parsing"))
      .withMaxChunkCount(Int.MaxValue)
    parser = new HttpResponseParser(settings, HttpHeaderParser(settings, NoLogging))
    parser.setContextForNextResponse(HttpResponseParser.ResponseContext(HttpMethods.GET, None))
    val start = parser.parseBytes(ByteString("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"))
    require(start.isInstanceOf[ResponseStart], s"Unexpected $start")
    require(parser.onPull() == NeedMoreData)

    val data = "x" * chunkSize
    read = ByteString(s"${chunkSize.toHexString}\r\n$data\r\n" * chunksPerRead)
    require(read.isCompact)
    var output = parser.parseBytes(read)
    var chunks = 0
    while (output != NeedMoreData) {
      output match {
        case EntityChunk(chunk) => require(chunk.data.utf8String == data)
        case other              => throw new IllegalStateException(s"Unexpected $other")
      }
      chunks += 1
      output = parser.onPull()
    }
    require(chunks == chunksPerRead, s"Got $chunks chunks")
  }

  @Benchmark
  def parseRead(blackhole: Blackhole): Unit = {
    var output = parser.parseBytes(read)
    while (output.isInstanceOf[EntityChunk]) {
      blackhole.consume(output)
      output = parser.onPull()
    }
    if (output ne NeedMoreData) throw new IllegalStateException(s"Unexpected $output")
  }
}
