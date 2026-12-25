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

package org.apache.pekko.http.impl.server

import java.io.{ EOFException, IOException }
import java.util.concurrent.ConcurrentLinkedQueue

import scala.concurrent.{ Future, Promise }
import scala.jdk.CollectionConverters._

import org.apache.pekko
import pekko.http.impl.util.PekkoSpecWithMaterializer
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.server.RangeResource
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.stream.testkit.scaladsl.TestSink
import pekko.util.ByteString

class PositionalReadsSpec extends PekkoSpecWithMaterializer {
  private val content = ByteString("abcdefghijklmnopqrstuvwxyz")
  private val high = ContentRange(18, 20, content.size)
  private val low = ContentRange(2, 4, content.size)

  /** Records every call. `supply` is the source for a read, by default exactly the requested bytes. */
  private class TestReader(supply: (Long, Long) => Source[ByteString, Any] = slice) extends RangeResource.Reader {
    val calls = new ConcurrentLinkedQueue[String]
    val threads = new ConcurrentLinkedQueue[String]
    def open(): Future[RangeResource.Reader] = {
      record("open")
      Future.successful(this)
    }
    override def read(offset: Long, length: Long): Source[ByteString, Any] = {
      record(s"read $offset+$length")
      supply(offset, length)
    }
    override def close(): Unit = record("close")

    private def record(call: String): Unit = {
      threads.add(Thread.currentThread.getName)
      calls.add(call)
    }
    def shouldHaveCalls(expected: String*): Unit = {
      awaitAssert(calls.asScala.toList shouldEqual expected)
      all(threads.asScala) should include("blocking-io-dispatcher")
    }
  }

  private def slice(offset: Long, length: Long): Source[ByteString, Any] =
    Source.single(content.slice(offset.toInt, (offset + length).toInt))

  private def body(ranges: ContentRange.Default*)(open: () => Future[RangeResource.Reader]): Source[ByteString, Any] =
    PositionalReads.multipart(ContentTypes.`text/plain(UTF-8)`, ranges, open).toEntity("sep").dataBytes

  "PositionalReads.multipart" should {
    "read all parts in the given order through one reader" in assertAllStagesStopped {
      val reader = new TestReader
      val rendered = body(high, low)(() => reader.open()).runFold(ByteString.empty)(_ ++ _).futureValue
      rendered.utf8String shouldEqual
      """--sep
        |Content-Type: text/plain; charset=UTF-8
        |Content-Range: bytes 18-20/26
        |
        |stu
        |--sep
        |Content-Type: text/plain; charset=UTF-8
        |Content-Range: bytes 2-4/26
        |
        |cde
        |--sep--""".stripMargin.replace("\n", "\r\n")
      reader.shouldHaveCalls("open", "read 18+3", "read 2+3", "close")
    }

    "open one reader for every materialization" in assertAllStagesStopped {
      val reader = new TestReader
      val source = body(high)(() => reader.open())
      reader.calls.isEmpty shouldBe true
      source.runWith(Sink.ignore).futureValue
      reader.shouldHaveCalls("open", "read 18+3", "close")
      source.runWith(Sink.ignore).futureValue
      reader.shouldHaveCalls("open", "read 18+3", "close", "open", "read 18+3", "close")
    }

    "end a read after the last requested byte and only then start the next one" in assertAllStagesStopped {
      val rest = Promise[ByteString]()
      val reader = new TestReader((offset, length) =>
        // An empty chunk is skipped, and a source that stays open is cancelled.
        if (offset == 18) Source(List(ByteString("st"), ByteString.empty)).concat(Source.future(rest.future))
          .concat(Source.maybe[ByteString])
        else slice(offset, length))
      val out = body(high, low)(() => reader.open()).runWith(TestSink[ByteString]())
      out.request(100)
      out.expectNext()
      out.expectNext(ByteString("st")).expectNoMessage()
      reader.shouldHaveCalls("open", "read 18+3")
      rest.success(ByteString("u"))
      out.expectNext(ByteString("u"))
      out.expectNext()
      out.expectNext(ByteString("cde"))
      out.expectNext().utf8String shouldEqual "\r\n--sep--"
      out.expectComplete()
      reader.shouldHaveCalls("open", "read 18+3", "read 2+3", "close")
    }

    "fail and close the reader when a read has the wrong length or fails" in assertAllStagesStopped {
      def failureOf(supplied: => Source[ByteString, Any]): Throwable = {
        val reader = new TestReader((_, _) => supplied)
        val failure = body(high, low)(() => reader.open()).runWith(Sink.ignore).failed.futureValue
        reader.shouldHaveCalls("open", "read 18+3", "close")
        failure
      }
      failureOf(Source.single(ByteString("st"))) shouldBe an[EOFException]
      failureOf(Source(List(ByteString("st"), ByteString("uv")))) shouldBe an[IllegalStateException]
      failureOf(Source.failed(new IOException("disk"))).getMessage shouldEqual "disk"
      failureOf(throw new IOException("disk")).getMessage shouldEqual "disk"
    }

    "fail when the reader cannot be opened" in assertAllStagesStopped {
      def failureOf(open: () => Future[RangeResource.Reader]) = body(high)(open).runWith(Sink.ignore).failed.futureValue
      failureOf(() => Future.failed(new IOException("closed"))).getMessage shouldEqual "closed"
      failureOf(() => throw new IOException("closed")).getMessage shouldEqual "closed"
    }

    "cancel the active read and close the reader on cancellation" in {
      val cancelled = Promise[Any]()
      val reader = new TestReader((_, _) =>
        Source.single(ByteString("s")).concat(Source.maybe[ByteString])
          .watchTermination((_, done) => cancelled.completeWith(done)))
      assertAllStagesStopped {
        val out = body(high)(() => reader.open()).runWith(TestSink[ByteString]())
        out.request(2).expectNextN(2)
        out.cancel()
      }
      cancelled.future.futureValue
      reader.shouldHaveCalls("open", "read 18+3", "close")
    }

    "close a reader that arrives after the body was cancelled" in {
      val reader = new TestReader
      val opening = Promise[RangeResource.Reader]()
      val started = Promise[Unit]()
      assertAllStagesStopped {
        val out = body(high) { () =>
          started.success(())
          opening.future
        }.runWith(TestSink[ByteString]())
        out.request(1)
        started.future.futureValue
        out.cancel()
      }
      opening.success(reader)
      reader.shouldHaveCalls("close")
    }
  }
}
