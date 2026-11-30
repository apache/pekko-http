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

import java.util.Iterator;
import org.apache.pekko.http.javadsl.model.HttpHeader;
import org.apache.pekko.http.javadsl.model.MediaRange;
import org.junit.jupiter.api.Test;

public class AcceptQuotedParametersTest {
  @Test
  public void preservesSpacesInQuotedMediaRangeParameters() {
    String value = "text/plain; label=\"spring  edition\",\t  text/plain; label=\"spring edition\"";
    Accept header = assertInstanceOf(Accept.class, HttpHeader.parse("Accept", value));
    Iterator<MediaRange> ranges = header.getMediaRanges().iterator();

    assertEquals("spring  edition", ranges.next().getParams().get("label"));
    assertEquals("spring edition", ranges.next().getParams().get("label"));
    assertFalse(ranges.hasNext());
    assertEquals(
        "text/plain; label=\"spring  edition\", text/plain; label=\"spring edition\"",
        header.value());
  }
}
