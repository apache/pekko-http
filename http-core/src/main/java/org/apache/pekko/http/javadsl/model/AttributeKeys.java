/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2019-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.javadsl.model;

import org.apache.pekko.annotation.ApiMayChange;
import org.apache.pekko.http.javadsl.model.ws.WebSocketUpgrade;

@SuppressWarnings("unchecked")
public final class AttributeKeys {
  public static final AttributeKey<RemoteAddress> remoteAddress =
      (AttributeKey<RemoteAddress>)
          (Object) org.apache.pekko.http.scaladsl.model.AttributeKeys.remoteAddress();
  public static final AttributeKey<WebSocketUpgrade> webSocketUpgrade =
      (AttributeKey<WebSocketUpgrade>)
          (Object) org.apache.pekko.http.scaladsl.model.AttributeKeys.webSocketUpgrade();
  public static final AttributeKey<SslSessionInfo> sslSession =
      (AttributeKey<SslSessionInfo>)
          (Object) org.apache.pekko.http.scaladsl.model.AttributeKeys.sslSession();
  public static final AttributeKey<Trailer> trailer =
      (AttributeKey<Trailer>) (Object) org.apache.pekko.http.scaladsl.model.AttributeKeys.trailer();

  /**
   * The original asterisk target of an accepted server-wide HTTP/2 OPTIONS request.
   *
   * @since 2.1.0
   */
  public static final AttributeKey<String> asteriskRequestTarget =
      org.apache.pekko.http.scaladsl.model.AttributeKeys.asteriskRequestTarget();

  /**
   * The Content-Length advertised by the peer in a final HEAD response that permits this field or
   * in a conditional HTTP/2 GET 304 response. This is received metadata, not a body length to read
   * or a verified size.
   *
   * @since 2.1.0
   */
  @ApiMayChange
  public static final AttributeKey<Long> representationContentLength =
      (AttributeKey<Long>)
          (Object) org.apache.pekko.http.scaladsl.model.AttributeKeys.representationContentLength();
}
