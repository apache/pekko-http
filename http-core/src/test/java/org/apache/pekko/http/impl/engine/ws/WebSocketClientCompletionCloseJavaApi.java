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

import java.util.Optional;
import java.util.concurrent.CompletionStage;
import org.apache.pekko.NotUsed;
import org.apache.pekko.event.LoggingAdapter;
import org.apache.pekko.http.javadsl.ConnectionContext;
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.model.ws.Message;
import org.apache.pekko.http.javadsl.model.ws.WebSocketRequest;
import org.apache.pekko.http.javadsl.model.ws.WebSocketUpgradeResponse;
import org.apache.pekko.http.javadsl.settings.ClientConnectionSettings;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.stream.Materializer;
import org.apache.pekko.stream.javadsl.Flow;

public final class WebSocketClientCompletionCloseJavaApi {
  private WebSocketClientCompletionCloseJavaApi() {}

  public static Pair<CompletionStage<WebSocketUpgradeResponse>, NotUsed> request(
      Http client,
      WebSocketRequest request,
      Flow<Message, Message, NotUsed> handler,
      ClientConnectionSettings settings,
      int closeCode,
      String closeReason,
      LoggingAdapter log,
      Materializer materializer) {
    Flow<Object, Message, NotUsed> widened =
        Flow.of(Object.class).collectType(Message.class).via(handler);
    return client.singleWebSocketRequest(
        request,
        widened,
        ConnectionContext.noEncryption(),
        Optional.empty(),
        settings.withWebsocketSettings(
            settings.getWebsocketSettings().withClientCompletionClose(closeCode, closeReason)),
        log,
        materializer);
  }
}
