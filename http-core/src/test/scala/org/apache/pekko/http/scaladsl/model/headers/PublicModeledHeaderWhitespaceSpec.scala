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
import pekko.http.scaladsl.model.{ ContentType, HttpHeader }

class PublicModeledHeaderWhitespaceSpec extends AnyFreeSpec with Matchers {
  "Public modeled header parsing should" - {
    "preserve the exact quoted multipart boundary" in {
      val value = """multipart/form-data; boundary="spring  edition""""
      val contentType = ContentType.parse(value).fold(errors => fail(errors.mkString(", ")), identity)
      contentType.mediaType.params("boundary") shouldEqual "spring  edition"
      contentType.value shouldEqual value
      pekko.http.javadsl.model.ContentTypes.parse(value).value shouldEqual value
    }

    "keep the spaces in a quoted Content-Disposition filename" in {
      val value = """attachment; filename="spring  edition.txt""""
      val header =
        `Content-Disposition`.parseFromValueString(value).fold(errors => fail(errors.mkString(", ")), identity)
      header.params("filename") shouldEqual "spring  edition.txt"
    }

    "keep quoted Link title data around quoted pairs" in {
      val value = "</next>; rel=next; title=\"café\t  \\\"edition\\\"  \\\\ copy\""
      val header = Link.parseFromValueString(value).fold(errors => fail(errors.mkString(", ")), identity)
      header.values.head.params should contain(LinkParams.title("café\t  \"edition\"  \\ copy"))
    }

    "keep the whole space run when a quoted pair consumes the first space" in {
      // A quoted-pair can quote SP; the next literal SP remains part of the same value.
      val value = "</next>; rel=next; title=\"spring\\  edition\""
      val header = Link.parseFromValueString(value).fold(errors => fail(errors.mkString(", ")), identity)
      header.values.head.params should contain(LinkParams.title("spring  edition"))
    }

    "keep spaces in a quoted Accept-Query parameter" in {
      val value = """application/json; label="spring  edition""""
      val header = `Accept-Query`.parseFromValueString(value).fold(errors => fail(errors.mkString(", ")), identity)
      header.mediaRanges.head.params("label") shouldEqual "spring  edition"
    }

    "retain existing normalization in comments with quote characters" in {
      val value = """Service/1.0 ("spring  edition")"""
      val header = `User-Agent`.parseFromValueString(value).fold(errors => fail(errors.mkString(", ")), identity)
      header.products.head.comment shouldEqual "\"spring edition\""
    }

    "retain opaque entity tag semantics when normalizing list separators" in {
      val value = "\"edition\\\",  W/\"preview\""
      `If-Match`.parseFromValueString(value) shouldEqual
      Right(`If-Match`(EntityTag("edition\\"), EntityTag("preview", weak = true)))
    }

    "retain existing normalization for an unmodeled field" in {
      val value = """label="spring  edition""""
      val normalized = """label="spring edition""""
      HttpHeader.parse("X-Example", value) shouldEqual
      HttpHeader.ParsingResult.Ok(RawHeader("X-Example", normalized), Nil)
    }
  }
}
