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

package org.apache.pekko.http.javadsl.server.directives;

import static org.apache.pekko.http.javadsl.server.Directives.*;

import org.apache.pekko.http.javadsl.model.DateTime;
import org.apache.pekko.http.javadsl.model.HttpHeader;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.model.headers.ByteRange;
import org.apache.pekko.http.javadsl.model.headers.EntityTag;
import org.apache.pekko.http.javadsl.model.headers.EntityTagRange;
import org.apache.pekko.http.javadsl.model.headers.EntityTagRanges;
import org.apache.pekko.http.javadsl.model.headers.IfMatch;
import org.apache.pekko.http.javadsl.model.headers.IfUnmodifiedSince;
import org.apache.pekko.http.javadsl.model.headers.Range;
import org.apache.pekko.http.javadsl.model.headers.RangeUnits;
import org.apache.pekko.http.javadsl.testkit.JUnitJupiterRouteTest;
import org.apache.pekko.http.javadsl.testkit.TestRoute;
import org.junit.jupiter.api.Test;

public class CacheConditionDirectivesTest extends JUnitJupiterRouteTest {
  @Test
  public void testConditionalWithoutEntityTagEvaluatesIfMatchExplicitly() {
    DateTime lastModified = DateTime.create(2024, 6, 3, 0, 0, 0);
    DateTime staleDate = DateTime.create(2024, 6, 2, 0, 0, 0);
    IfMatch concreteIfMatch = IfMatch.create(EntityTagRange.create(EntityTag.create("v1", false)));
    TestRoute explicitRoute =
        testRoute(conditionalWithoutEntityTag(lastModified, () -> complete("OK")));
    TestRoute legacyRoute = testRoute(conditional(lastModified, () -> complete("OK")));

    // Existing conditional(lastModified) skips a concrete If-Match for backwards compatibility.
    legacyRoute
        .run(HttpRequest.PUT("/report").addHeader(concreteIfMatch))
        .assertStatusCode(StatusCodes.OK);

    // Explicit conditionalWithoutEntityTag rejects concrete If-Match with 412.
    explicitRoute
        .run(
            HttpRequest.PUT("/report")
                .addHeader(concreteIfMatch)
                .addHeader(IfUnmodifiedSince.create(lastModified)))
        .assertStatusCode(StatusCodes.PRECONDITION_FAILED);

    // Wildcard If-Match: * matches the date-only representation and skips If-Unmodified-Since.
    explicitRoute
        .run(
            HttpRequest.PUT("/report")
                .addHeader(IfMatch.create(EntityTagRanges.ALL))
                .addHeader(IfUnmodifiedSince.create(staleDate)))
        .assertStatusCode(StatusCodes.OK)
        .assertEntity("OK");

    TestRoute rangedRoute =
        testRoute(
            conditionalWithoutEntityTag(
                lastModified, () -> withRangeSupport(() -> complete("0123456789"))));
    rangedRoute
        .run(
            HttpRequest.GET("/report")
                .addHeader(Range.create(RangeUnits.BYTES, ByteRange.createSlice(0, 3)))
                .addHeader(HttpHeader.parse("If-Range", "\"v1\"")))
        .assertStatusCode(StatusCodes.OK)
        .assertEntity("0123456789");
  }
}
