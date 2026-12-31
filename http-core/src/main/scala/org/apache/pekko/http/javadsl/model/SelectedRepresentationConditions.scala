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

package org.apache.pekko.http.javadsl.model

import java.util.Optional

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.http.impl.util.JavaMapping.Implicits._
import pekko.http.javadsl.model.headers.EntityTag
import pekko.http.scaladsl.{ model => sm }

/**
 * The preconditions of https://www.rfc-editor.org/rfc/rfc9110.html#section-13, for servers that do not use the
 * routing DSL.
 *
 * @since 2.1.0
 */
@ApiMayChange
object SelectedRepresentationConditions {

  /**
   * Evaluates the preconditions of a request against the validators of the selected representation and the current
   * time, in the order of https://www.rfc-editor.org/rfc/rfc9110.html#section-13.2.2. The `conditional` directive
   * evaluates them in the same way, except for an `If-Range` without the validator that it needs, see below.
   *
   * Call it only if the response would be successful without the preconditions, and with the validators of the
   * representation that this response would contain or change. As with `conditional`, headers that are not modeled are
   * ignored. Without an entity tag, `If-Match` is evaluated only if it is `*` and a modification date is given. The
   * caller creates the response.
   *
   * A `Range` header with an `If-Range` that cannot be compared, because the entity tag or the modification date that
   * it needs is not given, has to be ignored (https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.5). The
   * `conditional` directive leaves such a `Range` to its inner route instead.
   *
   * @since 2.1.0
   */
  def evaluate(
      method: HttpMethod,
      requestHeaders: java.lang.Iterable[? <: HttpHeader],
      eTag: Optional[? <: EntityTag],
      lastModified: Optional[? <: DateTime]): SelectedRepresentationDecision = {
    java.util.Objects.requireNonNull(method, "method must not be null")
    sm.SelectedRepresentationConditions.evaluate(
      method.asScala,
      requestHeaders.asScala.iterator.map((header: HttpHeader) => header.asScala).toVector,
      eTag.toScala.map((tag: EntityTag) => tag.asScala),
      lastModified.toScala.map((date: DateTime) => date.asScala)) match {
      case sm.SelectedRepresentationDecision.Proceed            => SelectedRepresentationDecision.PROCEED
      case sm.SelectedRepresentationDecision.IgnoreRange        => SelectedRepresentationDecision.IGNORE_RANGE
      case sm.SelectedRepresentationDecision.NotModified        => SelectedRepresentationDecision.NOT_MODIFIED
      case sm.SelectedRepresentationDecision.PreconditionFailed => SelectedRepresentationDecision.PRECONDITION_FAILED
    }
  }
}
