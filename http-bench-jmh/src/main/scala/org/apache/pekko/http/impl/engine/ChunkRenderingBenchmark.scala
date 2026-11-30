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

package org.apache.pekko.http.impl.engine

import java.util.concurrent.TimeUnit

import scala.concurrent.{ Await, Future }
import scala.concurrent.duration.DurationInt

import org.openjdk.jmh.annotations.{
  Benchmark,
  BenchmarkMode,
  Mode,
  OperationsPerInvocation,
  OutputTimeUnit,
  Param,
  Scope,
  Setup,
  State,
  TearDown
}

import org.apache.pekko
import pekko.BenchTestSourceSameElement
import pekko.actor.ActorSystem
import pekko.http.impl.engine.rendering.RenderSupport
import pekko.http.scaladsl.model.HttpEntity
import pekko.stream.scaladsl.{ Keep, RunnableGraph, Sink, Source }
import pekko.util.ByteString

object ChunkRenderingBenchmark {
  final val ChunksPerInvocation = 64
}

@State(Scope.Thread)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
class ChunkRenderingBenchmark {
  import ChunkRenderingBenchmark.ChunksPerInvocation

  @Param(Array("128", "8192", "65536"))
  var chunkSize: Int = 0

  @Param(Array("single", "split"))
  var payloadShape: String = null

  private implicit var system: ActorSystem = null
  private var render: RunnableGraph[Future[Long]] = null

  @Setup
  def setup(): Unit = {
    system = ActorSystem("ChunkRenderingBenchmark")
    def bytes(size: Int): ByteString = ByteString.fromArrayUnsafe(new Array[Byte](size))

    val payload =
      if (payloadShape == "split") bytes(chunkSize / 2) ++ bytes(chunkSize - chunkSize / 2)
      else bytes(chunkSize)
    val chunk: HttpEntity.ChunkStreamPart = HttpEntity.Chunk(payload)

    render = Source.fromGraph(new BenchTestSourceSameElement(ChunksPerInvocation, chunk))
      .via(RenderSupport.ChunkTransformer.flow)
      .toMat(Sink.fold[Long, ByteString](0L)((total, chunk) => total + chunk.size))(Keep.right)
  }

  @Benchmark
  @OperationsPerInvocation(ChunksPerInvocation)
  def renderChunks(): Long = Await.result(render.run(), 10.seconds)

  @TearDown
  def shutdown(): Unit = {
    Await.result(system.terminate(), 10.seconds)
  }
}
