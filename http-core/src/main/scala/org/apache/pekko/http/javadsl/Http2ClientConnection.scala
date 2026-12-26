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

package org.apache.pekko.http.javadsl

import java.util.concurrent.CompletionStage

import scala.concurrent.ExecutionContext
import scala.jdk.FutureConverters._

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.http.scaladsl
import pekko.http.scaladsl.Http2ClientConnectionRetirement.{ GoAwayReceived, NotRetired, StreamIdsExhausted }

/**
 * Materialized value of the direct HTTP/2 client flows that report connection retirement, see
 * [[OutgoingConnectionBuilder.http2WithRetirement]].
 *
 * @since 2.1.0
 */
@ApiMayChange
final class Http2ClientConnection private[http] (delegate: scaladsl.Http2ClientConnection) {

  /** Completed when the physical transport connects, or failed if it cannot connect. */
  val connection: CompletionStage[OutgoingConnection] =
    delegate.connection.map(new OutgoingConnection(_))(ExecutionContext.parasitic).asJava

  /**
   * Completed when the last local stream identifier has been used, when the server sends a graceful `GOAWAY`, or
   * when the connection terminates before that; this is independent of the response status or the completion of any
   * entity stream.
   */
  val retirement: CompletionStage[Http2ClientConnectionRetirement] =
    delegate.retirement.map {
      case StreamIdsExhausted => Http2ClientConnectionRetirement.STREAM_IDS_EXHAUSTED
      case GoAwayReceived     => Http2ClientConnectionRetirement.GO_AWAY_RECEIVED
      case NotRetired         => Http2ClientConnectionRetirement.NOT_RETIRED
    }(ExecutionContext.parasitic).asJava
}
