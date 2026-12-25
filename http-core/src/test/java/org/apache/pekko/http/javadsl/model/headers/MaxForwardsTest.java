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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Optional;
import org.apache.pekko.http.javadsl.model.HttpHeader;
import org.apache.pekko.http.javadsl.model.HttpMethods;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.junit.jupiter.api.Test;

public class MaxForwardsTest {
  @Test
  public void maxForwardsCanBeCreatedParsedAndReadByType() {
    MaxForwards maxForwards = MaxForwards.create(5);
    assertEquals("Max-Forwards", maxForwards.name());
    assertEquals("5", maxForwards.value());
    assertEquals(5L, maxForwards.count());

    MaxForwards parsed = assertInstanceOf(MaxForwards.class, HttpHeader.parse("Max-Forwards", "5"));
    assertEquals(maxForwards, parsed);
    assertEquals(0L, ((MaxForwards) HttpHeader.parse("max-forwards", "0")).count());

    HttpRequest request = HttpRequest.create().withMethod(HttpMethods.TRACE).addHeader(parsed);
    assertEquals(Optional.of(maxForwards), request.getHeader(MaxForwards.class));
    assertEquals(maxForwards, request.getHeader("max-forwards").get());
    assertFalse(HttpRequest.create().getHeader(MaxForwards.class).isPresent());
  }

  @Test
  public void maxForwardsRejectsANegativeCountAndKeepsAnInvalidFieldRaw() {
    assertThrows(IllegalArgumentException.class, () -> MaxForwards.create(-1));
    assertInstanceOf(RawHeader.class, HttpHeader.parse("Max-Forwards", "five"));
    assertInstanceOf(RawHeader.class, HttpHeader.parse("Max-Forwards", "-1"));
  }
}
