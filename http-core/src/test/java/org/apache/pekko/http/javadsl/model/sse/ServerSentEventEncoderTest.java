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

package org.apache.pekko.http.javadsl.model.sse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.pekko.util.ByteString;
import org.junit.jupiter.api.Test;

public class ServerSentEventEncoderTest {
  @Test
  public void encodeCommentRecordsAndACombinedRecord() {
    assertEquals(ByteString.fromString(":\n\n"), ServerSentEventEncoder.encodeComment(""));
    assertEquals(
        ByteString.fromString(":a\n:b\n:\n\n"), ServerSentEventEncoder.encodeComment("a\r\nb\r"));
    assertEquals(
        ByteString.fromString(": keep\n:next\ndata:ok\nevent:status\nid:7\n\n"),
        ServerSentEventEncoder.encode(
            ServerSentEvent.create("ok", "status", "7"), " keep\r\nnext"));
  }

  @Test
  public void encodeAnEmptyCommentInTheSameRecordAsTheEvent() {
    // An empty comment on its own is a record terminator (":\n\n"); combined with an event it
    // must be a single comment line directly followed by the event bytes in the same record.
    assertEquals(
        ByteString.fromString(":\ndata:ok\n\n"),
        ServerSentEventEncoder.encode(ServerSentEvent.create("ok"), ""));
  }

  @Test
  public void rejectNullArgumentsWithTheParameterName() {
    NullPointerException commentFailure =
        assertThrows(NullPointerException.class, () -> ServerSentEventEncoder.encodeComment(null));
    assertTrue(commentFailure.getMessage().contains("comment"));

    NullPointerException eventFailure =
        assertThrows(NullPointerException.class, () -> ServerSentEventEncoder.encode(null, "note"));
    assertTrue(eventFailure.getMessage().contains("event"));

    NullPointerException encodeCommentFailure =
        assertThrows(
            NullPointerException.class,
            () -> ServerSentEventEncoder.encode(ServerSentEvent.create("ok"), null));
    assertTrue(encodeCommentFailure.getMessage().contains("comment"));
  }

  @Test
  public void preserveTheOrdinaryEventEncodingAfterTheComment() {
    assertEquals(
        ByteString.fromString(":note\ndata:  leading\n\n"),
        ServerSentEventEncoder.encode(ServerSentEvent.create(" leading"), "note"));
  }
}
