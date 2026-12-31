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

package org.apache.pekko.http.telemetry;

import java.net.InetSocketAddress;
import org.apache.pekko.annotation.ApiMayChange;
import org.apache.pekko.http.javadsl.model.HttpMethod;
import org.apache.pekko.http.javadsl.model.HttpProtocol;
import org.apache.pekko.http.javadsl.model.StatusCode;
import org.apache.pekko.http.javadsl.model.Uri;

/**
 * Optional capability of the configured HTTP/2 telemetry provider for the result-returning client
 * flows. The provider still implements {@link org.apache.pekko.http.impl.engine.http2.TelemetrySpi
 * TelemetrySpi} for legacy flows, but its legacy client BidiFlow is not run on a result-returning
 * flow.
 *
 * <p>Calls are synchronous and must not block. A provider instance may receive calls from several
 * materialized flows concurrently. This observes logical requests and emitted results, not bytes
 * sent, retry attempts, connection termination, or response entities. Every returned token is
 * released with exactly one {@link #onResponse} or {@link #onFailure} callback: if the flow
 * terminates before a result is emitted, the pending tokens receive {@code onFailure} with the
 * termination cause (a {@link java.util.concurrent.CancellationException} for cancellation or
 * completion without a result). Non-fatal exceptions from hooks do not replace application
 * responses or failures; a throwing request hook receives no later callback.
 *
 * @param <Token> the provider's type for lightweight request correlation metadata
 * @since 2.1.0
 */
@ApiMayChange
public interface Http2ClientResultTelemetry<Token> {

  /**
   * Observes entry into the result flow, before transport admission. The returned token is released
   * with exactly one terminal callback ({@link #onResponse} or {@link #onFailure}), including when
   * the flow terminates before a result is emitted.
   *
   * @param request the logical request metadata
   * @return lightweight correlation metadata, or {@code null} to observe results without a token
   */
  Token onRequest(RequestMetadata request);

  /**
   * Observes emitted final response metadata, before downstream delivery.
   *
   * @param token the value returned by {@link #onRequest(RequestMetadata)}, possibly {@code null}
   * @param response the emitted response metadata
   */
  void onResponse(Token token, ResponseMetadata response);

  /**
   * Observes the cause carried by an emitted request failure, before downstream delivery.
   *
   * @param token the value returned by {@link #onRequest(RequestMetadata)}, possibly {@code null}
   * @param cause the cause carried by the emitted failure
   */
  void onFailure(Token token, Throwable cause);

  /**
   * Read-only request metadata; the HTTP request and its entity are not exposed.
   *
   * @since 2.1.0
   */
  @ApiMayChange
  final class RequestMetadata {
    private final HttpMethod method;
    private final Uri uri;
    private final InetSocketAddress target;
    private final boolean secure;

    RequestMetadata(HttpMethod method, Uri uri, InetSocketAddress target, boolean secure) {
      this.method = method;
      this.uri = uri;
      this.target = target;
      this.secure = secure;
    }

    public HttpMethod getMethod() {
      return method;
    }

    /** The application request URI, which may be relative. */
    public Uri getUri() {
      return uri;
    }

    /** The configured client destination, not the address of a proxy or physical socket. */
    public InetSocketAddress getTarget() {
      return target;
    }

    public boolean isSecure() {
      return secure;
    }
  }

  /**
   * Read-only final response status and protocol; no entity or header mutation is possible.
   *
   * @since 2.1.0
   */
  @ApiMayChange
  final class ResponseMetadata {
    private final StatusCode status;
    private final HttpProtocol protocol;

    ResponseMetadata(StatusCode status, HttpProtocol protocol) {
      this.status = status;
      this.protocol = protocol;
    }

    public StatusCode getStatus() {
      return status;
    }

    public HttpProtocol getProtocol() {
      return protocol;
    }
  }
}
