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

package docs.http.scaladsl

import java.util.concurrent.{ Executor, ExecutorService }

import scala.concurrent.{ Await, ExecutionContext, Future }
import scala.concurrent.duration._
import scala.io.StdIn

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ HttpRequest, HttpResponse }

object ContextualServerExample {
  // #direct-style
  def bind(host: String, port: Int, executor: Executor)(
      handleSynchronously: HttpRequest => HttpResponse)(implicit system: ActorSystem): Future[Http.ServerBinding] = {
    val businessEc = ExecutionContext.fromExecutor(executor, system.log.error(_, "Unhandled request executor failure"))
    Http().newContextualServerAt(host, port).bindWithHandlerFactory(
      businessEc,
      _ => request => Future.successful(handleSynchronously(request)))
  }

  // On JDK 21+, pass Executors.newVirtualThreadPerTaskExecutor() as `executor`.
  def run(executor: ExecutorService): Unit = {
    implicit val system: ActorSystem = ActorSystem("direct-style")
    try {
      val binding = Await.result(bind("127.0.0.1", 8080, executor) { request =>
          request.discardEntityBytes()
          // Ordinary synchronous calls here stay on this request's worker thread.
          HttpResponse(entity = s"Hello from ${request.uri.path}")
        }, Duration.Inf)
      try StdIn.readLine(s"Listening on ${binding.localAddress}. Press ENTER to stop.\n")
      finally Await.result(binding.terminate(10.seconds), Duration.Inf)
    } finally {
      executor.shutdown()
      Await.result(system.terminate(), Duration.Inf)
    }
  }
  // #direct-style
}
