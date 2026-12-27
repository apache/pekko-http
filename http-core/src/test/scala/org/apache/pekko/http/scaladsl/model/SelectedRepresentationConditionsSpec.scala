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

import org.apache.pekko
import pekko.http.scaladsl.model.HttpMethods._
import pekko.http.scaladsl.model.headers._

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class SelectedRepresentationConditionsSpec extends AnyWordSpec with Matchers {
  import SelectedRepresentationConditions.evaluate
  import SelectedRepresentationDecision._

  private val tag = EntityTag("current")
  private val otherTag = EntityTag("other")
  private val modified = DateTime(2025, 1, 10, 12, 0, 0)
  private val earlier = modified - 1000
  private val later = modified + 1000
  private val range = Range(ByteRange(0, 7))

  private def decide(method: HttpMethod, headers: HttpHeader*): SelectedRepresentationDecision =
    evaluate(method, headers.toList, Some(tag), Some(modified))

  "SelectedRepresentationConditions" should {
    "proceed without preconditions" in {
      for (method <- List(GET, HEAD, PUT)) decide(method) shouldBe Proceed
      decide(GET, range) shouldBe Proceed
    }

    "evaluate If-Match first, with strong comparison, and instead of If-Unmodified-Since" in {
      for (method <- List(GET, HEAD, PUT, DELETE)) {
        decide(method, `If-Match`(otherTag), `If-None-Match`(tag)) shouldBe PreconditionFailed
        decide(method, `If-Match`(tag.copy(weak = true))) shouldBe PreconditionFailed
        decide(method, `If-Match`(tag), `If-Unmodified-Since`(earlier)) shouldBe Proceed
        decide(method, `If-Match`.`*`, `If-Unmodified-Since`(earlier)) shouldBe Proceed
      }
    }

    "evaluate If-Unmodified-Since before If-None-Match" in {
      decide(GET, `If-Unmodified-Since`(earlier), `If-None-Match`(tag)) shouldBe PreconditionFailed
      decide(GET, `If-Unmodified-Since`(modified), `If-None-Match`(tag)) shouldBe NotModified
      decide(PUT, `If-Unmodified-Since`(modified)) shouldBe Proceed
    }

    "answer a matching If-None-Match with NotModified for GET, HEAD and QUERY and PreconditionFailed otherwise" in {
      for (header <- List(`If-None-Match`(tag), `If-None-Match`(tag.copy(weak = true)), `If-None-Match`.`*`)) {
        decide(GET, header, range) shouldBe NotModified
        decide(HEAD, header) shouldBe NotModified
        decide(QUERY, header) shouldBe NotModified
        decide(PUT, header) shouldBe PreconditionFailed
      }
    }

    "evaluate If-Modified-Since only for GET, HEAD and QUERY without If-None-Match" in {
      for (method <- List(GET, HEAD, QUERY)) {
        decide(method, `If-Modified-Since`(modified)) shouldBe NotModified
        decide(method, `If-Modified-Since`(earlier)) shouldBe Proceed
        decide(method, `If-Modified-Since`(modified), `If-None-Match`(otherTag)) shouldBe Proceed
      }
      decide(PUT, `If-Modified-Since`(modified)) shouldBe Proceed
    }

    "combine repeated field lines only when all of them are tag lists" in {
      decide(GET, `If-None-Match`(otherTag), `If-None-Match`(tag)) shouldBe NotModified
      decide(PUT, `If-Match`(otherTag), `If-Match`(tag)) shouldBe Proceed
      decide(GET, `If-None-Match`(otherTag), `If-None-Match`.`*`) shouldBe Proceed
      decide(PUT, `If-Match`(otherTag), `If-Match`.`*`) shouldBe PreconditionFailed
    }

    "skip conditions whose validator is not supplied" in {
      evaluate(PUT, List(`If-Match`(otherTag)), None, Some(modified)) shouldBe Proceed
      evaluate(PUT, List(`If-Unmodified-Since`(earlier)), Some(tag), None) shouldBe Proceed
      evaluate(GET, List(`If-Modified-Since`(later)), Some(tag), None) shouldBe Proceed
    }

    "evaluate only the wildcard of If-Match without an entity tag" in {
      // the wildcard matches the representation that the date shows to exist, and replaces the date condition
      evaluate(PUT, List(`If-Match`.`*`, `If-Unmodified-Since`(earlier)), None, Some(modified)) shouldBe Proceed
      evaluate(PUT, List(`If-Match`.`*`, `If-Unmodified-Since`(earlier), `If-None-Match`.`*`), None,
        Some(modified)) shouldBe PreconditionFailed
      // a tag list cannot be evaluated, so the date still decides
      evaluate(PUT, List(`If-Match`(otherTag), `If-Unmodified-Since`(earlier)), None,
        Some(modified)) shouldBe PreconditionFailed
    }

    "ignore a repeated If-Modified-Since or If-Unmodified-Since" in {
      decide(GET, `If-Modified-Since`(modified), `If-Modified-Since`(modified)) shouldBe Proceed
      decide(GET, `If-Modified-Since`(modified), RawHeader("If-Modified-Since", "yesterday")) shouldBe Proceed
      decide(PUT, `If-Unmodified-Since`(earlier)) shouldBe PreconditionFailed
      decide(PUT, `If-Unmodified-Since`(earlier), `If-Unmodified-Since`(earlier)) shouldBe Proceed
    }

    "evaluate If-None-Match without an entity tag" in {
      // a tag list cannot match, but still replaces the date condition
      evaluate(GET, List(`If-None-Match`(otherTag), `If-Modified-Since`(modified)), None,
        Some(modified)) shouldBe Proceed
      evaluate(GET, List(`If-None-Match`.`*`), None, Some(modified)) shouldBe NotModified
      evaluate(PUT, List(`If-None-Match`.`*`), None, Some(modified)) shouldBe PreconditionFailed
      evaluate(GET, List(`If-None-Match`.`*`), None, None) shouldBe Proceed
    }

    "ignore Range on GET unless If-Range matches strongly and exactly" in {
      decide(GET, range, `If-Range`(tag)) shouldBe Proceed
      decide(GET, range, `If-Range`(otherTag)) shouldBe IgnoreRange
      decide(GET, range, `If-Range`(tag.copy(weak = true))) shouldBe IgnoreRange
      decide(GET, range, `If-Range`(modified)) shouldBe Proceed
      decide(GET, range, `If-Range`(later)) shouldBe IgnoreRange
      decide(GET, `If-Range`(otherTag)) shouldBe Proceed
      decide(HEAD, range, `If-Range`(otherTag)) shouldBe Proceed
    }

    "ignore Range if the validator that If-Range needs is not given" in {
      evaluate(GET, List(range, `If-Range`(tag)), None, Some(modified)) shouldBe IgnoreRange
      evaluate(GET, List(range, `If-Range`(modified)), Some(tag), None) shouldBe IgnoreRange
      evaluate(GET, List(range, `If-Range`(tag)), None, None) shouldBe IgnoreRange
      evaluate(GET, List(range), None, None) shouldBe Proceed
      evaluate(GET, List(`If-Range`(tag)), None, None) shouldBe Proceed
      evaluate(HEAD, List(range, `If-Range`(tag)), None, None) shouldBe Proceed
    }

    "accept only dates before the given time" in {
      def at(now: DateTime, headers: HttpHeader*) =
        evaluate(GET, headers.toList, None, Some(modified), now.clicks, ifRangeNeedsValidator = true)

      at(later + 1000, `If-Modified-Since`(later)) shouldBe NotModified
      at(later, `If-Modified-Since`(later)) shouldBe Proceed
      at(later, range, `If-Range`(modified)) shouldBe Proceed
      at(modified, range, `If-Range`(modified)) shouldBe IgnoreRange
    }

    "use the current time by default" in {
      decide(GET, `If-Modified-Since`(DateTime.now - 2000)) shouldBe NotModified
      decide(GET, `If-Modified-Since`(DateTime.now + 60000)) shouldBe Proceed
    }

    "ignore preconditions of OPTIONS and TRACE" in {
      for (method <- List(OPTIONS, TRACE))
        decide(method, `If-Match`(otherTag), `If-None-Match`.`*`) shouldBe Proceed
    }

    "not parse raw headers" in {
      decide(GET, RawHeader("If-None-Match", "\"current\"")) shouldBe Proceed
    }
  }
}
