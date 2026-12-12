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

import java.util.Optional
import java.util.concurrent.CompletionStage

import scala.concurrent.ExecutionContext
import scala.jdk.FutureConverters._
import scala.jdk.OptionConverters._

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.http.impl.engine.http2.OutgoingConnectionBuilderImpl
import pekko.http.javadsl.model.{ HttpRequest, HttpResponse }
import pekko.http.scaladsl
import pekko.stream.javadsl.Flow

/**
 * Materialized value of a direct HTTP/2 client flow that reports connection retirement.
 *
 * @since 2.1.0
 */
@ApiMayChange
final class Http2ClientConnection private[http] (delegate: scaladsl.Http2ClientConnection) {
  val connection: CompletionStage[OutgoingConnection] =
    delegate.connection.map(new OutgoingConnection(_))(ExecutionContext.parasitic).asJava

  val retirement: CompletionStage[Http2ClientConnectionRetirement] =
    delegate.retirement.map {
      case scaladsl.Http2ClientConnection.StreamIdsExhausted => Http2ClientConnectionRetirement.STREAM_IDS_EXHAUSTED
      case scaladsl.Http2ClientConnection.NotRetired         => Http2ClientConnectionRetirement.NOT_RETIRED
    }(ExecutionContext.parasitic).asJava
}

@ApiMayChange
object Http2ClientConnection {

  /**
   * Direct HTTP/2 over TLS, with a fresh retirement result per materialization.
   * Returns empty for a builder not supplied by Pekko HTTP.
   */
  def http2(builder: OutgoingConnectionBuilder): Optional[Flow[HttpRequest, HttpResponse, Http2ClientConnection]] =
    OutgoingConnectionBuilderImpl.observingJava(builder, priorKnowledge = false).toJava

  /**
   * Direct plaintext HTTP/2 with prior knowledge and a fresh retirement result per materialization.
   * Returns empty for a builder not supplied by Pekko HTTP.
   */
  def http2WithPriorKnowledge(builder: OutgoingConnectionBuilder)
      : Optional[Flow[HttpRequest, HttpResponse, Http2ClientConnection]] =
    OutgoingConnectionBuilderImpl.observingJava(builder, priorKnowledge = true).toJava
}
