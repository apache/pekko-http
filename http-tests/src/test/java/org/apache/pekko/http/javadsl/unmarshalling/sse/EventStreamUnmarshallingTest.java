/*
 * Copyright 2015 Heiko Seeberger
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.http.javadsl.unmarshalling.sse;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.http.javadsl.model.HttpEntities;
import org.apache.pekko.http.javadsl.model.HttpEntity;
import org.apache.pekko.http.javadsl.model.MediaTypes;
import org.apache.pekko.http.javadsl.model.sse.ServerSentEvent;
import org.apache.pekko.http.scaladsl.settings.ServerSentEventSettings;
import org.apache.pekko.http.scaladsl.unmarshalling.sse.EventStreamUnmarshallingSpec;
import org.apache.pekko.stream.javadsl.Sink;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class EventStreamUnmarshallingTest {

  @Test
  public void testFromEventsStream() throws Exception {
    ActorSystem system = ActorSystem.create();
    try {
      List<ServerSentEvent> events = EventStreamUnmarshallingSpec.eventsAsJava();
      HttpEntity entity = EventStreamUnmarshallingSpec.entity();

      // #event-stream-unmarshalling-example
      List<ServerSentEvent> unmarshalledEvents =
          EventStreamUnmarshalling.fromEventsStream(system)
              .unmarshal(entity, system)
              .thenCompose(source -> source.runWith(Sink.seq(), system))
              .toCompletableFuture()
              .get(3000, TimeUnit.SECONDS);
      // #event-stream-unmarshalling-example

      Assertions.assertEquals(events, unmarshalledEvents);
    } finally {
      system.terminate();
      system.getWhenTerminated().toCompletableFuture().get(42, TimeUnit.SECONDS);
    }
  }

  @Test
  public void testPreserveBlankDataLines() throws Exception {
    ActorSystem system = ActorSystem.create();
    try {
      String payload =
          ": comment\r\n\r\n"
              + "data\r\n\r\n"
              + "data:\r\n\r\n"
              + "data\r\ndata: first\r\ndata:\r\ndata: second\r\ndata\r\n\r\n"
              + "data:\r\ndata\r\n\r\n";
      HttpEntity entity =
          HttpEntities.create(MediaTypes.TEXT_EVENT_STREAM.toContentType(), payload);

      List<ServerSentEvent> filtered =
          EventStreamUnmarshalling.fromEventsStream(system)
              .unmarshal(entity, system)
              .thenCompose(source -> source.runWith(Sink.seq(), system))
              .toCompletableFuture()
              .get(30, TimeUnit.SECONDS);

      List<ServerSentEvent> expectedNonEmpty =
          Arrays.asList(
              ServerSentEvent.create("\nfirst\n\nsecond\n"), ServerSentEvent.create("\n"));
      Assertions.assertEquals(expectedNonEmpty, filtered);

      ServerSentEventSettings emitEmptySettings =
          ServerSentEventSettings.apply(system.settings().config()).withEmitEmptyEvents(true);
      List<ServerSentEvent> all =
          EventStreamUnmarshalling.fromEventsStream(emitEmptySettings)
              .unmarshal(entity, system)
              .thenCompose(source -> source.runWith(Sink.seq(), system))
              .toCompletableFuture()
              .get(30, TimeUnit.SECONDS);

      List<ServerSentEvent> expectedAll =
          Arrays.asList(
              ServerSentEvent.heartbeat(),
              ServerSentEvent.heartbeat(),
              ServerSentEvent.create("\nfirst\n\nsecond\n"),
              ServerSentEvent.create("\n"));
      Assertions.assertEquals(expectedAll, all);
    } finally {
      system.terminate();
      system.getWhenTerminated().toCompletableFuture().get(42, TimeUnit.SECONDS);
    }
  }
}
