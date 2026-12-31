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

package org.apache.pekko.http.javadsl.model;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Optional;
import org.apache.pekko.http.javadsl.model.headers.ByteRange;
import org.apache.pekko.http.javadsl.model.headers.EntityTag;
import org.apache.pekko.http.javadsl.model.headers.EntityTagRange;
import org.apache.pekko.http.javadsl.model.headers.IfMatch;
import org.apache.pekko.http.javadsl.model.headers.IfModifiedSince;
import org.apache.pekko.http.javadsl.model.headers.IfNoneMatch;
import org.apache.pekko.http.javadsl.model.headers.Range;
import org.apache.pekko.http.javadsl.model.headers.RangeUnits;
import org.junit.jupiter.api.Test;

public class SelectedRepresentationConditionsTest {
  private static final EntityTag TAG = EntityTag.create("current", false);
  private static final EntityTag OTHER_TAG = EntityTag.create("other", false);
  private static final DateTime MODIFIED = DateTime.create(2025, 1, 10, 12, 0, 0);

  private static SelectedRepresentationDecision decide(HttpMethod method, HttpHeader... headers) {
    return SelectedRepresentationConditions.evaluate(
        method, List.of(headers), Optional.of(TAG), Optional.of(MODIFIED));
  }

  @Test
  void mapsEveryDecision() {
    Range range = Range.create(RangeUnits.BYTES, ByteRange.createSlice(0, 2));
    IfNoneMatch ifNoneMatch = IfNoneMatch.create(EntityTagRange.create(TAG));

    assertEquals(
        SelectedRepresentationDecision.PROCEED,
        decide(HttpMethods.GET, range, HttpHeader.parse("If-Range", "\"current\"")));
    assertEquals(
        SelectedRepresentationDecision.IGNORE_RANGE,
        decide(HttpMethods.GET, range, HttpHeader.parse("If-Range", "\"other\"")));
    assertEquals(
        SelectedRepresentationDecision.NOT_MODIFIED, decide(HttpMethods.HEAD, ifNoneMatch));
    assertEquals(
        SelectedRepresentationDecision.PRECONDITION_FAILED,
        decide(HttpMethods.PUT, IfMatch.create(EntityTagRange.create(OTHER_TAG))));
  }

  @Test
  void acceptsSubtypesAndAbsentValidators() {
    List<IfModifiedSince> headers = List.of(IfModifiedSince.create(MODIFIED));
    Optional<org.apache.pekko.http.scaladsl.model.headers.EntityTag> noTag = Optional.empty();

    assertEquals(
        SelectedRepresentationDecision.NOT_MODIFIED,
        SelectedRepresentationConditions.evaluate(
            HttpMethods.GET, headers, noTag, Optional.of(MODIFIED)));
    assertEquals(
        SelectedRepresentationDecision.PROCEED,
        SelectedRepresentationConditions.evaluate(
            HttpMethods.GET, headers, noTag, Optional.empty()));
    assertEquals(
        SelectedRepresentationDecision.IGNORE_RANGE,
        SelectedRepresentationConditions.evaluate(
            HttpMethods.GET,
            List.of(
                Range.create(RangeUnits.BYTES, ByteRange.createSlice(0, 2)),
                HttpHeader.parse("If-Range", "\"current\"")),
            noTag,
            Optional.of(MODIFIED)));
  }
}
