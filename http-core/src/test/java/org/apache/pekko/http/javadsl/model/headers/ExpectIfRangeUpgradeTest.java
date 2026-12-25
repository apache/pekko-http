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
import static org.junit.jupiter.api.Assertions.assertIterableEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.apache.pekko.http.javadsl.model.DateTime;
import org.apache.pekko.http.javadsl.model.HttpHeader;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.junit.jupiter.api.Test;

public class ExpectIfRangeUpgradeTest {
  @Test
  public void expectCanBeCreatedParsedAndReadByType() {
    Expect expect = Expect.create100Continue();
    assertEquals("Expect", expect.name());
    assertEquals("100-continue", expect.value());
    assertSame(expect, Expect.create100Continue());

    Expect parsed = assertInstanceOf(Expect.class, HttpHeader.parse("Expect", "100-Continue"));
    assertEquals(expect, parsed);

    HttpRequest request = HttpRequest.create().addHeader(expect);
    assertEquals(Optional.of(expect), request.getHeader(Expect.class));
    assertFalse(HttpRequest.create().getHeader(Expect.class).isPresent());
  }

  @Test
  public void ifRangeWithAnEntityTagCanBeCreatedParsedAndReadByType() {
    EntityTag tag = EntityTag.create("xyzzy", false);
    IfRange ifRange = IfRange.create(tag);
    assertEquals("If-Range", ifRange.name());
    assertEquals("\"xyzzy\"", ifRange.value());
    assertEquals(Optional.of(tag), ifRange.getEntityTag());
    assertFalse(ifRange.getDateTime().isPresent());

    IfRange parsed = assertInstanceOf(IfRange.class, HttpHeader.parse("If-Range", "\"xyzzy\""));
    assertEquals(ifRange, parsed);
    assertEquals("xyzzy", parsed.getEntityTag().get().tag());
    assertFalse(parsed.getEntityTag().get().weak());

    HttpRequest request = HttpRequest.create().addHeader(ifRange);
    assertEquals(Optional.of(ifRange), request.getHeader(IfRange.class));
  }

  @Test
  public void ifRangeKeepsAWeakEntityTagWeak() {
    EntityTag tag = EntityTag.create("xyzzy", true);
    IfRange ifRange = IfRange.create(tag);
    assertEquals("W/\"xyzzy\"", ifRange.value());
    assertEquals(Optional.of(tag), ifRange.getEntityTag());

    IfRange parsed = assertInstanceOf(IfRange.class, HttpHeader.parse("If-Range", "W/\"xyzzy\""));
    assertEquals(ifRange, parsed);
    assertEquals("xyzzy", parsed.getEntityTag().get().tag());
    assertTrue(parsed.getEntityTag().get().weak());
    assertNotEquals(IfRange.create(EntityTag.create("xyzzy", false)), parsed);
  }

  @Test
  public void ifRangeWithADateCanBeCreatedParsedAndReadByType() {
    DateTime date = DateTime.create(2015, 10, 21, 7, 28, 0);
    IfRange ifRange = IfRange.create(date);
    assertEquals("Wed, 21 Oct 2015 07:28:00 GMT", ifRange.value());
    assertEquals(Optional.of(date), ifRange.getDateTime());
    assertFalse(ifRange.getEntityTag().isPresent());

    IfRange parsed =
        assertInstanceOf(
            IfRange.class, HttpHeader.parse("If-Range", "Wed, 21 Oct 2015 07:28:00 GMT"));
    assertEquals(ifRange, parsed);
    assertEquals(date, parsed.getDateTime().get());
  }

  @Test
  public void upgradeCanBeCreatedParsedAndReadByType() {
    UpgradeProtocol webSocket = UpgradeProtocol.create("websocket");
    UpgradeProtocol http2 = UpgradeProtocol.create("HTTP", "2.0");
    assertEquals("websocket", webSocket.name());
    assertFalse(webSocket.getVersion().isPresent());
    assertEquals("HTTP", http2.name());
    assertEquals(Optional.of("2.0"), http2.getVersion());

    Upgrade upgrade = Upgrade.create(webSocket, http2);
    assertEquals("Upgrade", upgrade.name());
    assertEquals("websocket, HTTP/2.0", upgrade.value());
    assertIterableEquals(List.of(webSocket, http2), upgrade.getProtocols());
    assertTrue(upgrade.hasWebSocket());
    assertFalse(Upgrade.create(http2).hasWebSocket());

    Upgrade parsed =
        assertInstanceOf(Upgrade.class, HttpHeader.parse("Upgrade", "websocket, HTTP/2.0"));
    assertEquals(upgrade, parsed);
    assertIterableEquals(List.of(webSocket, http2), parsed.getProtocols());

    HttpRequest request = HttpRequest.create().addHeader(upgrade);
    assertEquals(Optional.of(upgrade), request.getHeader(Upgrade.class));
    assertEquals(upgrade, request.getHeader("upgrade").get());
  }

  @Test
  public void upgradeProtocolWithANullVersionHasNoVersion() {
    UpgradeProtocol protocol = UpgradeProtocol.create("websocket", null);
    assertEquals(UpgradeProtocol.create("websocket"), protocol);
    assertFalse(protocol.getVersion().isPresent());
    assertEquals("websocket", Upgrade.create(protocol).value());
  }
}
