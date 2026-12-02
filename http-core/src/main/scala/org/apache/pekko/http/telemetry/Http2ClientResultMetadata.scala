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

package org.apache.pekko.http.telemetry

import java.net.InetSocketAddress

import org.apache.pekko.annotation.InternalApi
import org.apache.pekko.http.javadsl.model.{ HttpMethod, HttpProtocol, StatusCode, Uri }

/**
 * INTERNAL API
 */
@InternalApi
private[http] object Http2ClientResultMetadata {
  def request(
      method: HttpMethod,
      uri: Uri,
      target: InetSocketAddress,
      secure: Boolean): Http2ClientResultTelemetry.RequestMetadata =
    new Http2ClientResultTelemetry.RequestMetadata(method, uri, target, secure)

  def response(status: StatusCode, protocol: HttpProtocol): Http2ClientResultTelemetry.ResponseMetadata =
    new Http2ClientResultTelemetry.ResponseMetadata(status, protocol)
}
