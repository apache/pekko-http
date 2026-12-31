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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.typesafe.config.ConfigFactory;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.api.Test;

@SuppressWarnings("deprecation")
public class ParserSettingsTest {

  @Test
  public void testCreateWithActorSystem() {
    ActorSystem sys = ActorSystem.create("test");
    try {
      ParserSettings settings = ParserSettings.forServer(sys);
      assertEquals(Long.MAX_VALUE, settings.getMaxHttp1FieldSectionSize());
      ParserSettings updated = settings.withMaxHttp1FieldSectionSize(24L).withMaxHeaderCount(8);
      assertEquals(24L, updated.getMaxHttp1FieldSectionSize());
      assertEquals(
          Long.MAX_VALUE,
          updated.withMaxHttp1FieldSectionSize(Long.MAX_VALUE).getMaxHttp1FieldSectionSize());
      assertEquals(Long.MAX_VALUE, ParserSettings.forClient(sys).getMaxHttp1FieldSectionSize());
    } finally {
      TestKit.shutdownActorSystem(sys);
    }
  }

  @Test
  public void testStrictLineParsing() {
    ActorSystem sys = ActorSystem.create("test");
    try {
      ParserSettings server = ParserSettings.forServer(sys);
      ParserSettings client = ParserSettings.forClient(sys);
      // CRLF line ends are required by default, on both sides
      assertTrue(server.getStrictLineParsing());
      assertTrue(client.getStrictLineParsing());

      ParserSettings lenient = server.withStrictLineParsing(false);
      assertFalse(lenient.getStrictLineParsing());
      assertTrue(lenient.withStrictLineParsing(true).getStrictLineParsing());
      // the other settings are kept
      assertEquals(server.getMaxUriLength(), lenient.getMaxUriLength());
      assertEquals(server.getModeledHeaderParsing(), lenient.getModeledHeaderParsing());
    } finally {
      TestKit.shutdownActorSystem(sys);
    }
  }

  @Test
  public void testStrictLineParsingFromConfig() {
    ActorSystem sys =
        ActorSystem.create(
            "test",
            ConfigFactory.parseString("pekko.http.parsing.strict-line-parsing = off")
                .withFallback(ConfigFactory.load()));
    try {
      assertFalse(ParserSettings.forServer(sys).getStrictLineParsing());
      assertFalse(ParserSettings.forClient(sys).getStrictLineParsing());
    } finally {
      TestKit.shutdownActorSystem(sys);
    }
  }
}
