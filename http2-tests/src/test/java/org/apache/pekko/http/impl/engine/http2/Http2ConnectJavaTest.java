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

package org.apache.pekko.http.impl.engine.http2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.http.javadsl.model.AttributeKeys;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.settings.ServerSettings;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.api.Test;

class Http2ConnectJavaTest {
  @Test
  void configuresAcceptConnectRequestsInJavaServerSettings() {
    ActorSystem system = ActorSystem.create("http2-connect-java-test");
    try {
      assertFalse(ServerSettings.create(system).getHttp2Settings().getAcceptConnectRequests());
      ServerSettings enabled = Http2ConnectJavaHandler.settings(system, 131072);
      assertTrue(enabled.getHttp2Settings().getAcceptConnectRequests());
      assertEquals(131072, enabled.getHttp2Settings().getIncomingConnectionLevelBufferSize());
      assertTrue(HttpRequest.GET("/").getAttribute(AttributeKeys.http2ConnectData).isEmpty());
    } finally {
      TestKit.shutdownActorSystem(system);
    }
  }
}
