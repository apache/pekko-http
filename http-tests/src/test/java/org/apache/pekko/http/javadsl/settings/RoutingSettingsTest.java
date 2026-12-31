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

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.api.Test;

public class RoutingSettingsTest {

  @Test
  public void testPreserveRangeRequestOrder() {
    String key = "pekko.http.routing.preserve-range-request-order";
    Config legacyConfig = ConfigFactory.load().withoutPath(key);
    RoutingSettings defaults = RoutingSettings.create(legacyConfig);
    RoutingSettings enabled = defaults.withPreserveRangeRequestOrder(true);

    assertFalse(defaults.getPreserveRangeRequestOrder());
    assertTrue(enabled.getPreserveRangeRequestOrder());
    assertTrue(enabled.withRangeCountLimit(8).getPreserveRangeRequestOrder());
    assertEquals(defaults, enabled.withPreserveRangeRequestOrder(false));
    assertTrue(RoutingSettings.create(key + " = on").getPreserveRangeRequestOrder());
  }

  @Test
  public void testCreateWithActorSystem() {
    Config config = ConfigFactory.load().resolve();
    ActorSystem sys = ActorSystem.create("test", config);
    try {
      RoutingSettings settings = RoutingSettings.create(sys);
    } finally {
      TestKit.shutdownActorSystem(sys);
    }
  }
}
