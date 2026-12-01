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

package org.apache.pekko.http.scaladsl.model

import java.time.Instant

import org.apache.pekko
import pekko.http.impl.model.{ ConditionalCacheValidation, SelectedRepresentationConditionEvaluator }
import pekko.http.scaladsl.model.HttpMethods.{ GET, HEAD, OPTIONS }
import pekko.http.scaladsl.model.headers.{
  ByteRange,
  EntityTag,
  `If-Match`,
  `If-Modified-Since`,
  `If-None-Match`,
  `If-Range`,
  `If-Unmodified-Since`,
  Range,
  RawHeader
}

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class SelectedRepresentationConditionsSpec extends AnyWordSpec with Matchers {
  import SelectedRepresentationConditions.evaluate
  import SelectedRepresentationDecision._

  private val selectedTag = EntityTag("coded-r1")
  private val otherTag = EntityTag("identity-r1")
  private val modified = DateTime(2025, 1, 10, 12, 0, 0)
  private val later = DateTime(2025, 1, 10, 12, 0, 1)
  private val range = Range(ByteRange(0, 7))

  private def model(raw: RawHeader): HttpHeader =
    HttpHeader.parse(raw.name, raw.value) match {
      case HttpHeader.ParsingResult.Ok(header, Nil) => header
      case other                                    => fail(s"Expected a modeled header without warnings, got $other")
    }

  "Selected representation conditions" should {
    "validate the selected variant before considering Range" in {
      val weakSelected = selectedTag.copy(weak = true)
      val ifNoneMatch = `If-None-Match`(selectedTag)
      val result: SelectedRepresentationDecision = evaluate(GET, List(range, ifNoneMatch), Some(weakSelected), None)
      result shouldBe NotModified
      evaluate(HEAD, List(ifNoneMatch), Some(weakSelected), None) shouldBe NotModified
      evaluate(GET, List(ifNoneMatch), Some(otherTag), None) shouldBe Proceed
      evaluate(GET, List(`If-None-Match`.`*`), None, None) shouldBe NotModified
    }

    "prefer If-None-Match over the selected representation date" in {
      val ifModifiedSince = `If-Modified-Since`(later)
      evaluate(GET, List(ifModifiedSince), None, Some(modified)) shouldBe NotModified
      evaluate(GET, List(ifModifiedSince), None, None) shouldBe Proceed
      evaluate(GET, List(`If-None-Match`(otherTag), ifModifiedSince), None, Some(modified)) shouldBe Proceed
    }

    "delegate a well-formed raw If-None-Match until it has been modeled" in {
      val raw = RawHeader("If-None-Match", "\"identity-r1\"")
      val ifModifiedSince = `If-Modified-Since`(later)
      evaluate(GET, List(raw, ifModifiedSince), Some(selectedTag), Some(modified)) shouldBe Delegate

      val modeled = model(raw)
      modeled shouldBe `If-None-Match`(otherTag)
      evaluate(GET, List(modeled, ifModifiedSince), Some(selectedTag), Some(modified)) shouldBe Proceed
    }

    "delegate a well-formed raw If-Modified-Since until it has been modeled" in {
      val raw = RawHeader("If-Modified-Since", "Fri, 10 Jan 2025 12:00:01 GMT")
      evaluate(GET, List(raw), None, Some(modified)) shouldBe Delegate

      val modeled = model(raw)
      modeled shouldBe `If-Modified-Since`(later)
      evaluate(GET, List(modeled), None, Some(modified)) shouldBe NotModified
    }

    "delegate an earlier If-Match in either raw or modeled form" in {
      val raw = RawHeader("If-Match", "\"coded-r1\"")
      val ifNoneMatch = `If-None-Match`(selectedTag)
      evaluate(GET, List(ifNoneMatch), Some(selectedTag), None) shouldBe NotModified
      evaluate(GET, List(raw, ifNoneMatch), Some(selectedTag), None) shouldBe Delegate

      val modeled = model(raw)
      modeled shouldBe `If-Match`(selectedTag)
      evaluate(GET, List(modeled, ifNoneMatch), Some(selectedTag), None) shouldBe Delegate
    }

    "consider both modeled If-None-Match list field lines before the date" in {
      val selected = `If-None-Match`(selectedTag)
      val other = `If-None-Match`(otherTag)
      val ifModifiedSince = `If-Modified-Since`(later)

      evaluate(GET, List(other, selected, ifModifiedSince), Some(selectedTag), Some(modified)) shouldBe NotModified
      evaluate(GET, List(selected, other, ifModifiedSince), Some(selectedTag), Some(modified)) shouldBe NotModified
      evaluate(GET, List(other, `If-None-Match`(EntityTag("identity-r2")), ifModifiedSince),
        Some(selectedTag), Some(modified)) shouldBe Proceed
    }

    "delegate duplicate modeled If-Modified-Since without overriding If-None-Match" in {
      val earlierDate = `If-Modified-Since`(DateTime(2025, 1, 10, 11, 59, 59))
      val laterDate = `If-Modified-Since`(later)
      val lastModified = Some(modified)

      evaluate(GET, List(earlierDate), None, lastModified) shouldBe Proceed
      evaluate(GET, List(laterDate), None, lastModified) shouldBe NotModified
      evaluate(GET, List(earlierDate, laterDate), None, lastModified) shouldBe Delegate
      evaluate(GET, List(laterDate, earlierDate), None, lastModified) shouldBe Delegate

      evaluate(GET, List(earlierDate, laterDate, `If-None-Match`(selectedTag)),
        Some(selectedTag), lastModified) shouldBe NotModified
      evaluate(GET, List(earlierDate, laterDate, `If-None-Match`(otherTag)),
        Some(selectedTag), lastModified) shouldBe Proceed
    }

    "compare selected dates without applying a routing wall-clock cutoff" in {
      val requestDate = `If-Modified-Since`(DateTime(2100, 1, 1))
      evaluate(GET, List(requestDate), None, Some(modified)) shouldBe NotModified
      evaluate(GET, List(`If-None-Match`(otherTag), requestDate), None, Some(modified)) shouldBe Proceed
    }

    "apply an explicit origin cutoff only when evaluating If-Modified-Since" in {
      import SelectedRepresentationConditionEvaluator.{ NotModified => Unchanged, Proceed => Continue }

      val ifModifiedSince = `If-Modified-Since`(later)
      val boundary = Instant.parse("2025-01-10T12:00:01Z").toEpochMilli

      def decisionWithClockCalls(
          originNow: Long,
          headers: List[HttpHeader],
          lastModified: Option[DateTime] = Some(modified)) = {
        var clockCalls = 0
        val decision = SelectedRepresentationConditionEvaluator.evaluateWithDatePolicy(GET, headers.iterator,
          Some(selectedTag), lastModified, strongLastModified = false,
          acceptIfModifiedSince = date => {
            clockCalls += 1
            ConditionalCacheValidation.isBeforeOrigin(date, originNow)
          })
        decision -> clockCalls
      }

      decisionWithClockCalls(boundary - 1, List(ifModifiedSince)) shouldBe (Continue -> 1)
      decisionWithClockCalls(boundary, List(ifModifiedSince)) shouldBe (Continue -> 1)
      decisionWithClockCalls(boundary + 1, List(ifModifiedSince)) shouldBe (Unchanged -> 1)
      decisionWithClockCalls(boundary, List(`If-None-Match`(selectedTag), ifModifiedSince)) shouldBe (Unchanged -> 0)
      decisionWithClockCalls(boundary + 1, List(`If-None-Match`(otherTag), ifModifiedSince)) shouldBe (Continue -> 0)
      decisionWithClockCalls(boundary + 1, List(ifModifiedSince), lastModified = None) shouldBe (Continue -> 0)
    }

    "allow range evaluation only on a strong match for a supplied tag" in {
      val requestHeaders = List(range, `If-Range`(selectedTag))
      evaluate(GET, requestHeaders, Some(selectedTag), None) shouldBe EvaluateRange
      evaluate(GET, requestHeaders, Some(otherTag), None) shouldBe Proceed
      evaluate(GET, requestHeaders, Some(selectedTag.copy(weak = true)), None) shouldBe Proceed
      evaluate(GET, requestHeaders, None, None) shouldBe Proceed
    }

    "leave Range unapplied with two modeled Range fields" in {
      val otherRange = Range(ByteRange(8, 15))

      evaluate(GET, List(range), None, None) shouldBe EvaluateRange
      evaluate(GET, List(otherRange), None, None) shouldBe EvaluateRange
      evaluate(GET, List(range, otherRange), None, None) shouldBe Proceed
      evaluate(GET, List(otherRange, range), None, None) shouldBe Proceed
    }

    "leave Range unapplied with two individually matching modeled If-Range values" in {
      val tag = `If-Range`(selectedTag)
      val date = `If-Range`(modified)
      val entityTag = Some(selectedTag)
      val lastModified = Some(modified)

      evaluate(GET, List(range, tag), entityTag, lastModified, strongLastModified = true) shouldBe EvaluateRange
      evaluate(GET, List(range, date), entityTag, lastModified, strongLastModified = true) shouldBe EvaluateRange
      evaluate(GET, List(range, tag, date), entityTag, lastModified, strongLastModified = true) shouldBe Proceed
      evaluate(GET, List(range, date, tag), entityTag, lastModified, strongLastModified = true) shouldBe Proceed
    }

    "consider a well-formed Range only when it is modeled" in {
      val raw = RawHeader("Range", "bytes=0-7")
      evaluate(GET, List(raw), None, None) shouldBe Proceed

      val modeled = model(raw)
      modeled shouldBe range
      evaluate(GET, List(modeled), None, None) shouldBe EvaluateRange
    }

    "leave Range unapplied when a well-formed If-Range is still raw" in {
      val raw = RawHeader("If-Range", "\"coded-r1\"")
      evaluate(GET, List(range, raw), Some(selectedTag), None) shouldBe Proceed

      val modeled = model(raw)
      modeled shouldBe `If-Range`(selectedTag)
      evaluate(GET, List(range, modeled), Some(selectedTag), None) shouldBe EvaluateRange
    }

    "match only the exact selected date when the origin attests its strength" in {
      val requestHeaders = List(range, `If-Range`(modified))
      evaluate(GET, requestHeaders, None, Some(modified)) shouldBe Proceed
      evaluate(GET, requestHeaders, None, Some(modified), strongLastModified = true) shouldBe EvaluateRange
      evaluate(GET, requestHeaders, None, None, strongLastModified = true) shouldBe Proceed
      evaluate(GET, List(range, `If-Range`(later)), None, Some(modified), strongLastModified = true) shouldBe Proceed
    }

    "use Range only on GET and leave earlier origin preconditions to the caller" in {
      evaluate(GET, List(range), None, None) shouldBe EvaluateRange
      evaluate(HEAD, List(range), None, None) shouldBe Proceed
      evaluate(GET, List(`If-Unmodified-Since`(modified)), None, Some(modified)) shouldBe Delegate
      evaluate(OPTIONS, Nil, None, None) shouldBe Delegate
    }
  }
}
