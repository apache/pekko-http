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

package org.apache.pekko.http

import java.util.Objects
import java.util.concurrent.Executor

import scala.annotation.nowarn
import scala.concurrent.{ ExecutionContext, ExecutionContextExecutor, Future }

import org.apache.pekko
import pekko.actor.ClassicActorSystemProvider
import pekko.annotation.{ ApiMayChange, InternalApi }
import pekko.http.scaladsl.ServerBuilder.BindingAwareHandler
import pekko.http.scaladsl.model.{ HttpRequest, HttpResponse }
import pekko.http.scaladsl.settings.ServerSettings
import pekko.stream.Materializer

/**
 * The context supplied once to a handler factory by a server builder.
 *
 * The context exposes the binding's materializer and the execution context selected for the handler.
 * The caller retains ownership of any custom executor or materializer.
 *
 * @since 2.1.0
 */
@ApiMayChange
final class ServerBindingContext private[http] (
    val system: ClassicActorSystemProvider,
    val materializer: Materializer,
    val executionContext: ExecutionContextExecutor,
    javaExecutor: Executor) {
  def getSystem(): ClassicActorSystemProvider = system
  def getMaterializer(): Materializer = materializer
  def getExecutor(): Executor = javaExecutor
}

/** INTERNAL API */
@InternalApi
private[http] object ContextualRequestBinding {
  def fromScala(context: ExecutionContext): ExecutionContextExecutor =
    Objects.requireNonNull(context, "executionContext") match {
      case executor: ExecutionContextExecutor => executor
      case plain                              =>
        new ExecutionContextExecutor {
          override def execute(runnable: Runnable): Unit = plain.execute(runnable)
          override def reportFailure(cause: Throwable): Unit = plain.reportFailure(cause)
          @nowarn("cat=deprecation")
          override def prepare(): ExecutionContext = plain.prepare()
        }
    }

  def fromJava(executor: Executor, reportFailure: Throwable => Unit): ExecutionContextExecutor =
    Objects.requireNonNull(executor, "executor") match {
      case context: ExecutionContextExecutor => context
      case plain                             => ExecutionContext.fromExecutor(plain, reportFailure)
    }

  def schedule(
      handler: HttpRequest => Future[HttpResponse],
      executionContext: ExecutionContextExecutor): HttpRequest => Future[HttpResponse] =
    handler match {
      case aware: BindingAwareHandler =>
        new (HttpRequest => Future[HttpResponse]) with BindingAwareHandler {
          override def forBinding(settings: ServerSettings): HttpRequest => Future[HttpResponse] = {
            val adapted = aware.forBinding(settings)
            if (adapted eq handler) this
            else schedule(adapted, executionContext)
          }

          override def apply(request: HttpRequest): Future[HttpResponse] =
            Future.unit.flatMap(_ => handler(request))(executionContext)
        }
      case _ =>
        request => Future.unit.flatMap(_ => handler(request))(executionContext)
    }
}
