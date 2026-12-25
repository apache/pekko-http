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

package org.apache.pekko.http.javadsl.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.EOFException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.apache.pekko.http.javadsl.model.ContentTypes;
import org.apache.pekko.http.javadsl.model.DateTime;
import org.apache.pekko.http.javadsl.model.HttpHeader;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.Multipart;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.model.headers.ByteRange;
import org.apache.pekko.http.javadsl.model.headers.EntityTag;
import org.apache.pekko.http.javadsl.model.headers.Range;
import org.apache.pekko.http.javadsl.model.headers.RangeUnits;
import org.apache.pekko.http.javadsl.testkit.JUnitJupiterRouteTest;
import org.apache.pekko.http.javadsl.testkit.TestRouteResult;
import org.apache.pekko.http.javadsl.unmarshalling.Unmarshaller;
import org.apache.pekko.stream.javadsl.Source;
import org.apache.pekko.util.ByteString;
import org.junit.jupiter.api.Test;

public class RangeResourceTest extends JUnitJupiterRouteTest {
  private static final String CONTENT = "abcdefghijklmnopqrstuvwxyz";

  private final List<String> calls = Collections.synchronizedList(new ArrayList<>());

  private final class StringReader implements RangeResource.Reader {
    private final String content;

    StringReader(String content) {
      this.content = content;
    }

    @Override
    public Source<ByteString, ?> read(long offset, long length) {
      calls.add("read " + offset + "+" + length);
      int end = (int) Math.min(offset + length, content.length());
      return Source.single(ByteString.fromString(content.substring((int) offset, end)));
    }

    @Override
    public void close() {
      calls.add("close");
    }
  }

  private RangeResource resource(long length, String content) {
    Supplier<CompletableFuture<StringReader>> openReader =
        () -> CompletableFuture.completedFuture(new StringReader(content));
    return RangeResource.create(ContentTypes.TEXT_PLAIN_UTF8, length, openReader);
  }

  private final RangeResource resource = resource(CONTENT.length(), CONTENT);

  private static HttpRequest get(ByteRange... ranges) {
    return HttpRequest.GET("/").addHeader(Range.create(RangeUnits.BYTES, ranges));
  }

  private static final ByteRange HIGH = ByteRange.createSlice(18, 20);
  private static final ByteRange LOW = ByteRange.createSlice(2, 4);

  private void assertPartial(RangeResource resource, String ifRange) {
    runRoute(
            getFromRangeResource(resource),
            get(HIGH).addHeader(HttpHeader.parse("If-Range", ifRange)))
        .assertStatusCode(StatusCodes.PARTIAL_CONTENT)
        .assertHeaderExists("Content-Range", "bytes 18-20/26")
        .assertEntity("stu");
  }

  private void assertFull(RangeResource resource, String ifRange) {
    runRoute(
            getFromRangeResource(resource),
            get(HIGH).addHeader(HttpHeader.parse("If-Range", ifRange)))
        .assertStatusCode(StatusCodes.OK)
        .assertHeaderKindNotExists("Content-Range")
        .assertEntity(CONTENT);
  }

  @Test
  public void readsOnlyTheRequestedRange() {
    runRoute(getFromRangeResource(resource), get(HIGH))
        .assertStatusCode(StatusCodes.PARTIAL_CONTENT)
        .assertHeaderExists("Content-Range", "bytes 18-20/26")
        .assertEntity("stu");
    awaitCalls("read 18+3", "close");
  }

  @Test
  public void sendsMultipartRangesInTheConfiguredOrder() throws Exception {
    Route route = getFromRangeResource(resource);
    assertEquals(
        List.of("bytes 2-4/26 cde", "bytes 18-20/26 stu"),
        parts(mapSettings(s -> s.withRangeCoalescingThreshold(0), () -> route)));
    awaitCalls("read 2+3", "read 18+3", "close");
    calls.clear();

    assertEquals(
        List.of("bytes 18-20/26 stu", "bytes 2-4/26 cde"),
        parts(
            mapSettings(
                s -> s.withRangeCoalescingThreshold(0).withPreserveRangeRequestOrder(true),
                () -> route)));
    awaitCalls("read 18+3", "read 2+3", "close");
  }

  private List<String> parts(Route route) throws Exception {
    TestRouteResult result =
        runRoute(route, get(HIGH, LOW)).assertStatusCode(StatusCodes.PARTIAL_CONTENT);
    Multipart.ByteRanges.Strict multipart =
        result
            .entity(Unmarshaller.entityToMultipartByteRangesUnmarshaller())
            .toStrict(3000, materializer())
            .toCompletableFuture()
            .get();
    return StreamSupport.stream(multipart.getStrictParts().spliterator(), false)
        .map(
            part ->
                part.getHeaders().iterator().next().value()
                    + " "
                    + part.getEntity().getData().utf8String())
        .collect(Collectors.toList());
  }

  @Test
  public void evaluatesIfRangeAgainstTheValidators() {
    DateTime date = DateTime.create(2025, 1, 2, 3, 4, 5);
    RangeResource tagged = resource.withEntityTag(EntityTag.create("v1", false));
    RangeResource dated = resource.withLastModified(date);

    assertPartial(tagged, "\"v1\"");
    assertFull(tagged, "\"v2\"");
    assertFull(tagged, date.toRfc1123DateTimeString());
    assertPartial(dated, date.toRfc1123DateTimeString());
    assertFull(dated, date.plus(1000).toRfc1123DateTimeString());
    assertFull(dated, "\"v1\"");
  }

  @Test
  public void answersNotModifiedWithoutAReader() {
    RangeResource tagged = resource.withEntityTag(EntityTag.create("v1", false));
    runRoute(
            getFromRangeResource(tagged),
            HttpRequest.GET("/").addHeader(HttpHeader.parse("If-None-Match", "\"v1\"")))
        .assertStatusCode(StatusCodes.NOT_MODIFIED)
        .assertHeaderExists("ETag", "\"v1\"");
    awaitCalls();
  }

  @Test
  public void rejectsUnsatisfiableAndTooManyRanges() {
    Route route = getFromRangeResource(resource);
    runRoute(route, get(ByteRange.createSlice(26, 30)))
        .assertStatusCode(StatusCodes.RANGE_NOT_SATISFIABLE)
        .assertHeaderExists("Content-Range", "bytes */26");
    runRoute(mapSettings(s -> s.withRangeCountLimit(1), () -> route), get(HIGH, LOW))
        .assertStatusCode(StatusCodes.RANGE_NOT_SATISFIABLE)
        .assertEntity("Request contains too many ranges");
    awaitCalls();
  }

  @Test
  public void answersASuffixRangeOfAnEmptyResourceWithTheEmptyContent() {
    runRoute(getFromRangeResource(resource(0, "")), get(ByteRange.createSuffix(5)))
        .assertStatusCode(StatusCodes.OK)
        .assertEntity("");
    awaitCalls();
  }

  @Test
  public void failsTheResponseWhenTheReaderSuppliesTooFewBytes() {
    TestRouteResult result =
        runRoute(
            getFromRangeResource(resource(CONTENT.length(), "abcdefghijklmnopqrs")), get(HIGH));
    Throwable failure = assertThrows(RuntimeException.class, result::entity);
    assertInstanceOf(EOFException.class, failure.getCause());
    awaitCalls("read 18+3", "close");
  }

  private void awaitCalls(String... expected) {
    new org.apache.pekko.testkit.javadsl.TestKit(system())
        .awaitAssert(
            () -> {
              assertEquals(List.of(expected), List.copyOf(calls));
              return null;
            });
  }
}
