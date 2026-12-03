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

package docs.http.javadsl;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.ServerBinding;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.HttpResponse;

public class VirtualThreadServerExample {
  // #direct-style
  static CompletionStage<ServerBinding> bind(
      ActorSystem system,
      int port,
      ExecutorService requests,
      Function<HttpRequest, HttpResponse> handleSync) {
    return Http.get(system)
        .newContextualServerAt("127.0.0.1", port)
        .bindWithHandlerFactory(
            requests,
            binding -> request -> CompletableFuture.completedFuture(handleSync.apply(request)));
  }

  public static void main(String[] args) throws Exception {
    ActorSystem system = ActorSystem.create("direct-style");
    try (ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor()) {
      ServerBinding server =
          bind(
                  system,
                  8080,
                  requests,
                  request -> {
                    request.discardEntityBytes(system);
                    // Ordinary synchronous calls here stay on this request's virtual thread.
                    return HttpResponse.create()
                        .withEntity("Hello from " + request.getUri().path());
                  })
              .toCompletableFuture()
              .join();
      try {
        System.out.println("Listening on http://127.0.0.1:8080/; press Enter to stop.");
        System.in.read();
      } finally {
        server.terminate(Duration.ofSeconds(10)).toCompletableFuture().join();
      }
    } finally {
      system.terminate();
    }
  }
  // #direct-style
}
