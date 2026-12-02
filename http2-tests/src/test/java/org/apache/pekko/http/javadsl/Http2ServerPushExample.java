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

package org.apache.pekko.http.javadsl;

import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.http.javadsl.model.Uri;

public final class Http2ServerPushExample {

  private Http2ServerPushExample() {}

  // #http2-server-push-response
  public static HttpResponse withStylesheetPush(
      HttpResponse page, HttpRequest request, String css) {
    HttpResponse.Http2ServerPushPlan plan =
        HttpResponse.Http2ServerPushPlan.create(
            Uri.create("/assets/site.css"), HttpResponse.create().withEntity(css));
    return page.withHttp2ServerPush(request, plan);
  }
  // #http2-server-push-response
}
