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

package org.apache.pekko.http.scaladsl.server
package directives

import java.io.EOFException
import java.util.concurrent.ConcurrentLinkedQueue

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

import org.apache.pekko
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.StatusCodes._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.scaladsl.Source
import pekko.testkit._
import pekko.util.ByteString

class RangeResourceSpec extends RoutingSpec {
  private val content = ByteString("abcdefghijklmnopqrstuvwxyz")

  /** Records the calls of the readers. `supply` is the source for a read, by default exactly the requested bytes. */
  private class TestResource(
      content: ByteString = content,
      supply: Option[Source[ByteString, Any]] = None) {
    val calls = new ConcurrentLinkedQueue[String]

    val resource = RangeResource(ContentTypes.`text/plain(UTF-8)`, content.size) { () =>
      calls.add("open")
      Future.successful(new RangeResource.Reader {
        override def read(offset: Long, length: Long): Source[ByteString, Any] = {
          calls.add(s"read $offset+$length")
          supply.getOrElse(Source.single(content.slice(offset.toInt, (offset + length).toInt)))
        }
        override def close(): Unit = calls.add("close")
      })
    }

    val route = getFromRangeResource(resource)

    def shouldHaveCalls(expected: String*): Unit =
      awaitAssert(calls.asScala.toList shouldEqual expected)
  }

  private def fullResponse() = {
    status shouldEqual OK
    header[`Content-Range`] shouldBe None
    responseAs[String] shouldEqual content.utf8String
  }

  private def partialResponse(first: Int, last: Int) = {
    status shouldEqual PartialContent
    header[`Content-Range`] shouldEqual Some(`Content-Range`(ContentRange(first, last, content.size)))
    responseAs[String] shouldEqual content.slice(first, last + 1).utf8String
  }

  private def parts: Seq[(ContentRange, String)] =
    responseAs[Multipart.ByteRanges].toStrict(testKitSettings.DefaultTimeout.duration).futureValue.strictParts
      .map(part => part.contentRange -> part.entity.data.utf8String)

  "getFromRangeResource" should {
    "send the full content" in {
      val test = new TestResource
      Get() ~> test.route ~> check {
        fullResponse()
        contentType shouldEqual ContentTypes.`text/plain(UTF-8)`
        header[`Accept-Ranges`] shouldEqual Some(`Accept-Ranges`(RangeUnits.Bytes))
      }
      test.shouldHaveCalls("open", "read 0+26", "close")
    }

    "read only the bytes of a single range" in {
      val test = new TestResource
      Get() ~> addHeader(Range(ByteRange(4, 7))) ~> test.route ~> check(partialResponse(4, 7))
      test.shouldHaveCalls("open", "read 4+4", "close")

      val toTheEnd = new TestResource
      Get() ~> addHeader(Range(ByteRange(20, Long.MaxValue))) ~> toTheEnd.route ~> check(partialResponse(20, 25))
      toTheEnd.shouldHaveCalls("open", "read 20+6", "close")
    }

    "read the parts of a multipart response in offset order, or in request order if configured" in {
      val requested = Range(ByteRange(18, 20), ByteRange(2, 4), ByteRange(5, 6))
      val high = ContentRange(18, 20, content.size) -> "stu"
      val low = ContentRange(2, 6, content.size) -> "cdefg"

      def routeFor(test: TestResource, requestOrder: Boolean) =
        mapSettings(_.withRangeCoalescingThreshold(0).withPreserveRangeRequestOrder(requestOrder))(test.route)

      val byOffset = new TestResource
      Get() ~> addHeader(requested) ~> routeFor(byOffset, requestOrder = false) ~> check {
        status shouldEqual PartialContent
        header[`Content-Range`] shouldBe None
        parts shouldEqual Seq(low, high)
      }
      byOffset.shouldHaveCalls("open", "read 2+5", "read 18+3", "close")

      val byRequest = new TestResource
      Get() ~> addHeader(requested) ~> routeFor(byRequest, requestOrder = true) ~> check {
        status shouldEqual PartialContent
        parts shouldEqual Seq(high, low)
      }
      byRequest.shouldHaveCalls("open", "read 18+3", "read 2+5", "close")
    }

    "reject unsatisfiable and too many ranges without opening a reader" in {
      val test = new TestResource
      Get() ~> addHeader(Range(ByteRange(26, 30))) ~> test.route ~> check {
        rejection shouldEqual UnsatisfiableRangeRejection(Seq(ByteRange(26, 30)), content.size)
      }
      Get() ~> addHeader(Range(ByteRange(26, 30))) ~> Route.seal(test.route) ~> check {
        status shouldEqual RangeNotSatisfiable
        header[`Content-Range`] shouldEqual Some(`Content-Range`(ContentRange.Unsatisfiable(content.size)))
      }
      val limited = mapSettings(_.withRangeCountLimit(1))(test.route)
      Get() ~> addHeader(Range(ByteRange(0, 1), ByteRange(3, 4))) ~> limited ~> check {
        rejection shouldEqual TooManyRangesRejection(1)
      }
      test.shouldHaveCalls()
    }

    "answer a range of an empty resource like withRangeSupport" in {
      val test = new TestResource(ByteString.empty)
      val empty = HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`)
      for (route <- Seq(test.route, withRangeSupport(complete(empty)))) {
        Get() ~> addHeader(Range(ByteRange.suffix(5))) ~> route ~> check {
          status shouldEqual OK
          header[`Content-Range`] shouldBe None
          responseEntity shouldEqual empty
        }
        Get() ~> addHeader(Range(ByteRange(0, 5))) ~> route ~> check {
          rejection shouldEqual UnsatisfiableRangeRejection(Seq(ByteRange(0, 5)), 0)
        }
      }
      test.shouldHaveCalls()
    }

    "send a range only if the If-Range condition is met" in {
      val tag = EntityTag("v1")
      val date = DateTime(2025, 1, 2, 3, 4, 5)
      def route(tag: Option[EntityTag], date: Option[DateTime]) = {
        val tagged = tag.foldLeft(new TestResource().resource)(_.withEntityTag(_))
        getFromRangeResource(date.foldLeft(tagged)(_.withLastModified(_)))
      }
      def request(ifRange: HttpHeader) = Get() ~> addHeader(Range(ByteRange(4, 7))) ~> addHeader(ifRange)

      val both = route(Some(tag), Some(date))
      request(`If-Range`(tag))                          ~> both ~> check(partialResponse(4, 7))
      request(`If-Range`(date))                         ~> both ~> check(partialResponse(4, 7))
      request(`If-Range`(EntityTag("v2")))              ~> both ~> check(fullResponse())
      request(`If-Range`(EntityTag("v1", weak = true))) ~> both ~> check(fullResponse())
      request(`If-Range`(date + 1000))                  ~> both ~> check(fullResponse())
      request(RawHeader("If-Range", "not-a-validator")) ~> both ~> check(fullResponse())

      // The resource has no such validator, or only a weak one.
      request(`If-Range`(tag))  ~> route(None, Some(date)) ~> check(fullResponse())
      request(`If-Range`(date)) ~> route(Some(tag), None)  ~> check(fullResponse())
      val weak = EntityTag("v1", weak = true)
      request(`If-Range`(weak)) ~> route(Some(weak), None) ~> check(fullResponse())
    }

    "not open a reader for a response without a body" in {
      val test = new TestResource
      val tag = EntityTag("v1")
      val route = getFromRangeResource(test.resource.withEntityTag(tag))
      Get() ~> addHeader(`If-None-Match`(tag)) ~> route ~> check {
        status shouldEqual NotModified
        header[ETag] shouldEqual Some(ETag(tag))
      }
      Head() ~> route ~> check(handled shouldBe false)

      implicit val settings: ServerSettings = ServerSettings(system).withTransparentHeadRequests(true)
      Head() ~!> route ~> check {
        status shouldEqual OK
        header[`Accept-Ranges`] shouldEqual Some(`Accept-Ranges`(RangeUnits.Bytes))
        responseEntity.contentLengthOption shouldEqual Some(content.size.toLong)
      }
      test.shouldHaveCalls()
    }

    "fail the response if a read supplies the wrong number of bytes" in {
      def failureOf(supplied: ByteString, requested: Range): Throwable = {
        val test = new TestResource(supply = Some(Source.single(supplied)))
        Get() ~> addHeader(requested) ~> mapSettings(_.withRangeCoalescingThreshold(0))(test.route) ~> check {
          status shouldEqual PartialContent
          // The testkit reads the whole entity on first access.
          val failure = (the[RuntimeException] thrownBy responseEntity).getCause
          test.shouldHaveCalls("open", "read 4+4", "close")
          failure
        }
      }
      for (requested <- Seq(Range(ByteRange(4, 7)), Range(ByteRange(4, 7), ByteRange(20, 21)))) {
        failureOf(ByteString("efg"), requested) shouldBe an[EOFException]
        failureOf(ByteString("efghi"), requested) shouldBe an[IllegalStateException]
      }
    }
  }
}
