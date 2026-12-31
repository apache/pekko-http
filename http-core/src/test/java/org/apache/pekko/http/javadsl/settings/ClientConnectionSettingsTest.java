/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.javadsl.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.io.Inet;
import org.apache.pekko.io.TcpSO;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.api.Test;

public class ClientConnectionSettingsTest {

  @Test
  public void testConfigureHpackIndexingPolicy() {
    HpackIndexingPolicy policy = (name, value) -> name.equals("x-label") && value.equals("test");
    ClientConnectionSettings client = ClientConnectionSettings.create("");
    assertTrue(client.getHttp2Settings().getHpackIndexingPolicy().isEmpty());
    Http2ClientSettings clientHttp2 = client.getHttp2Settings().withHpackIndexingPolicy(policy);
    assertSame(policy, clientHttp2.getHpackIndexingPolicy().orElseThrow());
    assertSame(clientHttp2, client.withHttp2Settings(clientHttp2).getHttp2Settings());

    ServerSettings server = ServerSettings.create("");
    assertTrue(server.getHttp2Settings().getHpackIndexingPolicy().isEmpty());
    Http2ServerSettings serverHttp2 = server.getHttp2Settings().withHpackIndexingPolicy(policy);
    assertSame(policy, serverHttp2.getHpackIndexingPolicy().orElseThrow());
    assertSame(serverHttp2, server.withHttp2Settings(serverHttp2).getHttp2Settings());
  }

  @Test
  public void testReadHpackIndexingPoliciesFromConfiguredNames() {
    String config =
        "pekko.http.client.http2.hpack-no-index-headers = [\"X-Client-Label\"]\n"
            + "pekko.http.server.http2.hpack-no-index-headers = [\"X-Server-Label\"]";
    Http2ClientSettings client = ClientConnectionSettings.create(config).getHttp2Settings();
    Http2ServerSettings server = ServerSettings.create(config).getHttp2Settings();
    HpackIndexingPolicy clientPolicy = client.getHpackIndexingPolicy().orElseThrow();
    HpackIndexingPolicy serverPolicy = server.getHpackIndexingPolicy().orElseThrow();

    assertTrue(clientPolicy.skipInsertion("x-client-label", "ordinary"));
    assertFalse(clientPolicy.skipInsertion("x-server-label", "ordinary"));
    assertTrue(serverPolicy.skipInsertion("x-server-label", "ordinary"));
    assertFalse(serverPolicy.skipInsertion("x-client-label", "ordinary"));

    // A framework can extend the user policy without replacing its decisions.
    Http2ServerSettings adapted =
        server.withHpackIndexingPolicy(
            (name, value) ->
                serverPolicy.skipInsertion(name, value)
                    || (name.equals("x-framework-label") && value.equals("generated")));
    HpackIndexingPolicy adaptedPolicy = adapted.getHpackIndexingPolicy().orElseThrow();
    assertTrue(adaptedPolicy.skipInsertion("x-server-label", "ordinary"));
    assertTrue(adaptedPolicy.skipInsertion("x-framework-label", "generated"));
    assertFalse(adaptedPolicy.skipInsertion("x-framework-label", "ordinary"));

    HpackIndexingPolicy explicit = (name, value) -> false;
    assertSame(
        explicit, client.withHpackIndexingPolicy(explicit).getHpackIndexingPolicy().orElseThrow());
    assertSame(
        explicit, server.withHpackIndexingPolicy(explicit).getHpackIndexingPolicy().orElseThrow());
  }

  @Test
  public void testCreateWithActorSystem() {
    ActorSystem sys = ActorSystem.create("test");
    try {
      ClientConnectionSettings settings = ClientConnectionSettings.create(sys);
    } finally {
      TestKit.shutdownActorSystem(sys);
    }
  }

  @Test
  public void testLegacyConfigDefaultsHttp1FieldSectionSizeToUnlimited() {
    String key = "max-http1-field-section-size";
    String commonPath = "pekko.http.parsing." + key;
    String serverPath = "pekko.http.server.parsing." + key;
    String clientPath = "pekko.http.client.parsing." + key;
    Config legacy =
        ConfigFactory.defaultReference()
            .withoutPath(commonPath)
            .withoutPath(serverPath)
            .withoutPath(clientPath);
    assertFalse(legacy.hasPathOrNull(commonPath));
    assertFalse(legacy.hasPathOrNull(serverPath));
    assertFalse(legacy.hasPathOrNull(clientPath));
    assertEquals(
        Long.MAX_VALUE,
        ServerSettings.create(legacy).getParserSettings().getMaxHttp1FieldSectionSize());
    assertEquals(
        Long.MAX_VALUE,
        ClientConnectionSettings.create(legacy).getParserSettings().getMaxHttp1FieldSectionSize());
  }

  @Test
  public void testNullParserFieldSectionSizeInheritsConfiguredSharedLimit() {
    Config config =
        ConfigFactory.parseString(
                "pekko.http.parsing.max-http1-field-section-size = 64\n"
                    + "pekko.http.client.parsing.max-http1-field-section-size = null")
            .withFallback(ConfigFactory.defaultReference())
            .resolve();

    assertEquals(
        64L,
        ClientConnectionSettings.create(config).getParserSettings().getMaxHttp1FieldSectionSize());
  }

  @Test
  public void testReadBackManagedWebSocketCompressionSetting() {
    ClientConnectionSettings original = ClientConnectionSettings.create("");
    ClientConnectionSettings enabled =
        original.withWebsocketSettings(
            original.getWebsocketSettings().withClientCompressionEnabled(true));

    assertTrue(enabled.getWebsocketSettings().getClientCompressionEnabled());
    assertFalse(original.getWebsocketSettings().getClientCompressionEnabled());
    assertFalse(
        enabled
            .getWebsocketSettings()
            .withClientCompressionEnabled(false)
            .getClientCompressionEnabled());
  }

  @Test
  public void testConfigureManagedWebSocketCompressionProgrammatically() {
    ClientConnectionSettings original = ClientConnectionSettings.create("");
    WebSocketSettings websocket = original.getWebsocketSettings();
    WebSocketSettings tuned = websocket.withClientCompressionSettings(4096L, 3);
    ClientConnectionSettings updated = original.withWebsocketSettings(tuned);

    assertEquals(4096L, updated.getWebsocketSettings().getClientCompressionMaxAllocation());
    assertEquals(3, updated.getWebsocketSettings().getClientCompressionLevel());
    assertFalse(tuned.getClientCompressionEnabled());
    assertEquals(256L * 1024, websocket.getClientCompressionMaxAllocation());
    assertEquals(6, websocket.getClientCompressionLevel());
    WebSocketSettings enabled = tuned.withClientCompressionEnabled(true);
    assertTrue(enabled.getClientCompressionEnabled());
    assertEquals(4096L, enabled.getClientCompressionMaxAllocation());
    assertEquals(3, enabled.getClientCompressionLevel());
    assertTrue(enabled.withClientCompressionSettings(8192L, 4).getClientCompressionEnabled());
  }

  @Test
  public void testServerWideOptionsUsesConfigAndConnectionOverride() {
    Config reference = ConfigFactory.defaultReference();
    ClientConnectionSettings defaults = ClientConnectionSettings.create(reference);
    ClientConnectionSettings configured =
        ClientConnectionSettings.create(
            ConfigFactory.parseString("pekko.http.client.http2.send-asterisk-options = on")
                .withFallback(reference)
                .resolve());

    ClientConnectionSettings optedIn =
        defaults.withHttp2Settings(defaults.getHttp2Settings().withSendAsteriskOptions(true));
    ClientConnectionSettings optedOut =
        configured.withHttp2Settings(configured.getHttp2Settings().withSendAsteriskOptions(false));

    assertFalse(defaults.getHttp2Settings().getSendAsteriskOptions());
    assertTrue(configured.getHttp2Settings().getSendAsteriskOptions());
    assertTrue(optedIn.getHttp2Settings().getSendAsteriskOptions());
    assertFalse(optedOut.getHttp2Settings().getSendAsteriskOptions());
  }

  @Test
  public void testWithSocketOptionsAcceptsIterableOfSocketOptionSubtype() {
    // TcpSO factories return concrete subtypes such as Tcp.SO.KeepAlive
    List<? extends Inet.SocketOption> options =
        List.of(TcpSO.keepAlive(true), TcpSO.receiveBufferSize(1024));

    ClientConnectionSettings updated =
        ClientConnectionSettings.create("").withSocketOptions(options);

    List<Inet.SocketOption> actual = new ArrayList<>();
    updated.getSocketOptions().forEach(actual::add);
    assertEquals(options, actual);
  }

  @Test
  public void testWithSocketOptionsAcceptsAnyIterable() {
    List<Inet.SocketOption> options = List.of(TcpSO.keepAlive(true), TcpSO.receiveBufferSize(1024));

    iterablesOf(options)
        .forEach(
            (shape, iterable) ->
                assertEquals(
                    options,
                    listOf(
                        ClientConnectionSettings.create("")
                            .withSocketOptions(iterable)
                            .getSocketOptions()),
                    "withSocketOptions(" + shape + ")"));
  }

  @Test
  public void testWithSocketOptionsReplacesExistingOptions() {
    ClientConnectionSettings settings =
        ClientConnectionSettings.create("").withSocketOptions(List.of(TcpSO.keepAlive(true)));

    assertEquals(
        List.of(TcpSO.tcpNoDelay(true)),
        listOf(settings.withSocketOptions(Set.of(TcpSO.tcpNoDelay(true))).getSocketOptions()));
    assertEquals(
        List.of(),
        listOf(
            settings
                .withSocketOptions(Collections.<Inet.SocketOption>emptySet())
                .getSocketOptions()));
  }

  @Test
  public void testWithSocketOptionsTraversesTheIterableOnce() {
    List<Inet.SocketOption> options = List.of(TcpSO.keepAlive(true));

    assertEquals(
        options,
        listOf(
            ClientConnectionSettings.create("")
                .withSocketOptions(oneShot(options))
                .getSocketOptions()));
  }

  /** The same elements as different kinds of {@link Iterable}, keyed by a description. */
  private static <T> Map<String, Iterable<T>> iterablesOf(List<T> items) {
    Map<String, Iterable<T>> shapes = new LinkedHashMap<>();
    shapes.put("ArrayList", new ArrayList<>(items));
    shapes.put("LinkedHashSet", new LinkedHashSet<>(items));
    shapes.put("ArrayDeque", new ArrayDeque<>(items));
    shapes.put("unmodifiable Collection", Collections.unmodifiableCollection(items));
    // not a java.util.Collection at all, only an Iterable
    shapes.put("non-Collection Iterable", items::iterator);
    return shapes;
  }

  /** An {@link Iterable} that fails if it is traversed more than once. */
  private static <T> Iterable<T> oneShot(List<T> items) {
    AtomicBoolean traversed = new AtomicBoolean();
    return () -> {
      if (traversed.getAndSet(true)) {
        throw new IllegalStateException("Iterable traversed more than once");
      }
      return items.iterator();
    };
  }

  private static <T> List<T> listOf(Iterable<? extends T> iterable) {
    List<T> list = new ArrayList<>();
    iterable.forEach(list::add);
    return list;
  }
}
