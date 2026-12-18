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

package org.apache.pekko.http.scaladsl

import scala.concurrent.Future

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.http.impl.engine.http2.OutgoingConnectionBuilderImpl
import pekko.http.scaladsl.Http.OutgoingConnection
import pekko.http.scaladsl.model.{ HttpRequest, HttpResponse }
import pekko.stream.scaladsl.Flow

/**
 * Materialized value of a direct HTTP/2 client flow that reports connection retirement.
 *
 * @param connection completed when the physical transport connects, or failed if it cannot connect
 * @param retirement completed when admission retires or when the flow terminates without exhausting its IDs;
 *                  this is independent of the response status or the completion of any entity stream
 * @since 2.1.0
 */
@ApiMayChange
final class Http2ClientConnection private[http] (
    val connection: Future[OutgoingConnection],
    val retirement: Future[Http2ClientConnection.Retirement])

@ApiMayChange
object Http2ClientConnection {

  /**
   * Direct HTTP/2 over TLS, with a fresh retirement result per materialization.
   * Returns None for a builder not supplied by Pekko HTTP.
   *
   * @since 2.1.0
   */
  def http2(builder: OutgoingConnectionBuilder): Option[Flow[HttpRequest, HttpResponse, Http2ClientConnection]] =
    OutgoingConnectionBuilderImpl.observing(builder, priorKnowledge = false)

  /**
   * Direct plaintext HTTP/2 with prior knowledge and a fresh retirement result per materialization.
   * Returns None for a builder not supplied by Pekko HTTP.
   *
   * @since 2.1.0
   */
  def http2WithPriorKnowledge(builder: OutgoingConnectionBuilder)
      : Option[Flow[HttpRequest, HttpResponse, Http2ClientConnection]] =
    OutgoingConnectionBuilderImpl.observing(builder, priorKnowledge = true)

  /** Why the connection stopped admitting HTTP/2 requests. */
  @ApiMayChange
  sealed trait Retirement

  /** The connection used its last local stream identifier. Previously admitted requests can still complete. */
  @ApiMayChange
  case object StreamIdsExhausted extends Retirement

  /** The connection terminated without exhausting its local identifiers. Check the connection and response outcomes. */
  @ApiMayChange
  case object NotRetired extends Retirement
}
