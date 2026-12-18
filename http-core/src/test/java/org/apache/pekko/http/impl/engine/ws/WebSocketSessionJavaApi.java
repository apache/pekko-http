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

package org.apache.pekko.http.impl.engine.ws;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import org.apache.pekko.NotUsed;
import org.apache.pekko.event.LoggingAdapter;
import org.apache.pekko.http.javadsl.ConnectionContext;
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.http.javadsl.model.ws.Message;
import org.apache.pekko.http.javadsl.model.ws.WebSocket;
import org.apache.pekko.http.javadsl.model.ws.WebSocketClientSession;
import org.apache.pekko.http.javadsl.model.ws.WebSocketCommand;
import org.apache.pekko.http.javadsl.model.ws.WebSocketPeerClose;
import org.apache.pekko.http.javadsl.model.ws.WebSocketRequest;
import org.apache.pekko.http.javadsl.model.ws.WebSocketUpgrade;
import org.apache.pekko.http.javadsl.settings.ClientConnectionSettings;
import org.apache.pekko.stream.javadsl.Flow;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;

public final class WebSocketSessionJavaApi {
  private WebSocketSessionJavaApi() {}

  public static Flow<WebSocketCommand, Message, WebSocketClientSession> clientSessionFlow(
      Http http,
      WebSocketRequest request,
      ConnectionContext connectionContext,
      ClientConnectionSettings settings,
      LoggingAdapter log) {
    return http.webSocketClientSessionFlow(
        request, connectionContext, Optional.empty(), settings, log);
  }

  public static HttpResponse serverSessionResponse(
      WebSocketUpgrade upgrade,
      List<Message> messages,
      int closeCode,
      String closeReason,
      Consumer<CompletionStage<? extends Optional<WebSocketPeerClose>>> observePeerClose,
      AtomicInteger compressionChecks) {
    List<WebSocketCommand> commands = new ArrayList<>(messages.size() + 1);
    for (Message message : messages) {
      commands.add(WebSocketCommand.message(message));
    }
    commands.add(WebSocketCommand.close(closeCode, closeReason));

    Function<
            CompletionStage<? extends Optional<WebSocketPeerClose>>,
            Flow<Object, WebSocketCommand, NotUsed>>
        createHandler =
            peerClose -> {
              observePeerClose.accept(peerClose);
              // Keep the application source open so the explicit command drives closing.
              return Flow.fromSinkAndSource(
                  Sink.<Object>ignore(),
                  Source.from(commands).concat(Source.<WebSocketCommand>maybe()));
            };
    Predicate<Object> shouldCompress =
        message -> {
          compressionChecks.incrementAndGet();
          return false;
        };

    return WebSocket.handleCommandsWith(
        upgrade, createHandler, Optional.empty(), true, shouldCompress);
  }
}
