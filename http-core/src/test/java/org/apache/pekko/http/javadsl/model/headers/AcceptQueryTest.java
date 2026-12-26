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

package org.apache.pekko.http.javadsl.model.headers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.apache.pekko.http.javadsl.model.HttpHeader;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.http.javadsl.model.MediaRange;
import org.apache.pekko.http.javadsl.model.MediaRanges;
import org.apache.pekko.http.javadsl.model.MediaTypes;
import org.junit.jupiter.api.Test;

public class AcceptQueryTest {
  @Test
  public void returnsEmptyWhenNoAcceptQueryHeadersArePresent() {
    assertEquals(Optional.empty(), AcceptQuery.combinedMediaRanges(HttpResponse.create()));
    assertEquals(
        Optional.empty(), AcceptQuery.combinedMediaRanges(Collections.<HttpHeader>emptyList()));
  }

  @Test
  public void combinesMultipleAcceptQueryHeadersInOrder() {
    HttpResponse response =
        HttpResponse.create()
            .addHeaders(
                Arrays.asList(
                    AcceptQuery.create(MediaRanges.create(MediaTypes.TEXT_XML)),
                    RawHeader.create("Accept-Query", "application/json"),
                    AcceptQuery.create(MediaRanges.ALL_TEXT)));

    Optional<List<MediaRange>> combined = AcceptQuery.combinedMediaRanges(response);
    assertTrue(combined.isPresent());
    assertEquals(
        Arrays.asList(
            MediaRanges.create(MediaTypes.TEXT_XML),
            MediaRanges.create(MediaTypes.APPLICATION_JSON),
            MediaRanges.ALL_TEXT),
        combined.get());
  }

  @Test
  public void acceptsPretypedHeaderSubtypeCollections() {
    List<AcceptQuery> pretyped =
        Arrays.asList(
            AcceptQuery.create(MediaRanges.create(MediaTypes.TEXT_XML)),
            AcceptQuery.create(MediaRanges.create(MediaTypes.APPLICATION_JSON)));

    Optional<List<MediaRange>> combined = AcceptQuery.combinedMediaRanges(pretyped);
    assertTrue(combined.isPresent());
    assertEquals(
        Arrays.asList(
            MediaRanges.create(MediaTypes.TEXT_XML),
            MediaRanges.create(MediaTypes.APPLICATION_JSON)),
        combined.get());
  }

  @Test
  public void returnsEmptyWhenAnyAcceptQueryLineIsInvalid() {
    HttpResponse response =
        HttpResponse.create()
            .addHeader(AcceptQuery.create(MediaRanges.create(MediaTypes.TEXT_XML)))
            .addHeader(RawHeader.create("Accept-Query", "application/json;q=0.8"));

    assertEquals(Optional.empty(), AcceptQuery.combinedMediaRanges(response));
  }

  @Test
  public void rejectsNullInputs() {
    assertThrows(
        NullPointerException.class, () -> AcceptQuery.combinedMediaRanges((HttpResponse) null));
    assertThrows(
        NullPointerException.class,
        () -> AcceptQuery.combinedMediaRanges((Iterable<HttpHeader>) null));
    assertThrows(
        NullPointerException.class,
        () -> AcceptQuery.combinedMediaRanges(Collections.<HttpHeader>singletonList(null)));
  }
}
