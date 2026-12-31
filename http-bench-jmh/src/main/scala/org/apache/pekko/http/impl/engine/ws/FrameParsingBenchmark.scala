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

package org.apache.pekko.http.impl.engine.ws

import scala.concurrent.{ Await, Future }
import scala.concurrent.duration._

import org.openjdk.jmh.annotations._

import org.apache.pekko
import pekko.{ BenchTestSourceSameElement, Done }
import pekko.actor.ActorSystem
import pekko.http.CommonBenchmark
import pekko.stream.scaladsl.{ Keep, RunnableGraph, Sink, Source }
import pekko.util.ByteString

object FrameParsingBenchmark {
  final val FramesPerInvocation = 1000
}

/**
 * Parses WebSocket frames, and unmasks them if they are masked.
 *
 * One operation is one network read, which holds one complete frame. Like the reads that the TCP and TLS stages hand
 * out, it is a ByteString that is backed by an array of just its size.
 */
class FrameParsingBenchmark extends CommonBenchmark {
  import FrameParsingBenchmark.FramesPerInvocation

  @Param(Array("64", "1024", "16384", "65536"))
  var frameSize: Int = 0

  // false: what a client receives, true: what a server receives
  @Param(Array("false", "true"))
  var masked: Boolean = false

  private implicit var system: ActorSystem = null
  private var frames: RunnableGraph[Future[Done]] = null

  @Setup
  def setup(): Unit = {
    system = ActorSystem("FrameParsingBenchmark")

    val data = ByteString("x" * frameSize)
    val mask = if (masked) Some(0xFEDCBA09) else None
    val frame = FrameEvent.fullFrame(Protocol.Opcode.Binary, mask, FrameEventParser.mask(data, mask), fin = true)
    val read = Await.result(
      Source.single(frame).via(new FrameEventRenderer).runWith(Sink.fold(ByteString.empty)(_ ++ _)), 5.seconds).compact

    val parsed = Source.fromGraph(new BenchTestSourceSameElement(FramesPerInvocation, read))
      .via(FrameEventParser)
      .via(Masking.unmaskIf(masked))
    val received = Await.result(parsed.collect { case f: FrameStart => f.data }.runWith(Sink.seq), 5.seconds)
    require(received.size == FramesPerInvocation && received.forall(_ == data))

    frames = parsed.toMat(Sink.ignore)(Keep.right)
  }

  @Benchmark
  @OperationsPerInvocation(FramesPerInvocation)
  def parseFrames(): Done = Await.result(frames.run(), 10.seconds)

  @TearDown
  def tearDown(): Unit =
    Await.result(system.terminate(), 5.seconds)
}
