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

package org.apache.pekko.http.scaladsl.model

import org.apache.pekko.annotation.{ ApiMayChange, InternalApi }
import org.apache.pekko.http.scaladsl.model.ws.WebSocketUpgrade

object AttributeKeys {
  val remoteAddress = AttributeKey[RemoteAddress]("remote-address")
  val webSocketUpgrade = AttributeKey[WebSocketUpgrade](name = "upgrade-to-websocket")
  val sslSession = AttributeKey[SslSessionInfo](name = "ssl-session")
  val trailer = AttributeKey[Trailer](name = "trailer")

  /**
   * The original asterisk target of an accepted server-wide HTTP/2 OPTIONS request.
   *
   * @since 2.1.0
   */
  val asteriskRequestTarget = AttributeKey[String](name = "asterisk-request-target")

  /**
   * The Content-Length advertised by the peer in a final HEAD response that permits this field or in
   * a 304 response to any request. This is received metadata, not a body length to read or a verified size.
   *
   * @since 2.1.0
   */
  @ApiMayChange
  val representationContentLength: AttributeKey[Long] = AttributeKey[Long]("representation-content-length")

  /** INTERNAL API */
  @InternalApi
  private[http] def withRepresentationLength(attributes: Map[AttributeKey[?], Any], isHeadResponse: Boolean,
      status: StatusCode, length: Long): Map[AttributeKey[?], Any] =
    // RFC 9110 §§8.6, 15.3.5-15.3.6, 15.4.5: a 304 never has content, whatever the request method, so its length can
    // only be that of the selected representation. Informational, 204, 205 and other non-entity statuses have none.
    if (length >= 0 && (status == StatusCodes.NotModified || (isHeadResponse && status.allowsEntity)))
      attributes.updated(representationContentLength, length)
    else attributes
}
