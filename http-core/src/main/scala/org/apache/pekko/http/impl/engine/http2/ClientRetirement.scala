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

package org.apache.pekko.http.impl.engine.http2

import scala.concurrent.{ Future, Promise }
import scala.concurrent.duration.{ Deadline, FiniteDuration }

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.impl.engine.server.ServerTerminator
import pekko.http.scaladsl.Http2ClientConnection
import pekko.http.scaladsl.model.http2.Http2RetirementTimeoutException
import pekko.stream.Attributes

/** INTERNAL API */
@InternalApi
private[http2] trait Http2ConnectionControl extends ServerTerminator {
  def retirement: Future[Http2ClientConnection.Retirement]
  def retirementState: ClientRetirement
}

/** INTERNAL API: shared only by the lanes of one physical connection. The codec owns the decision. */
@InternalApi
private[http2] final class ClientRetirement extends Attributes.Attribute {
  private final class Exhaustion(val deadline: Deadline, val timeout: FiniteDuration) {
    @volatile var prefinalResponseFailure: Throwable = null
  }

  private val signal = Promise[Http2ClientConnection.Retirement]()
  @volatile private var exhaustion: Exhaustion = null
  @volatile private var expired: Http2RetirementTimeoutException = null

  def result: Future[Http2ClientConnection.Retirement] = signal.future

  def exhausted(deadline: Deadline, timeout: FiniteDuration): Unit = {
    exhaustion = new Exhaustion(deadline, timeout)
    val _ = signal.trySuccess(Http2ClientConnection.StreamIdsExhausted)
  }

  def stopped(): Unit = {
    val _ = signal.trySuccess(Http2ClientConnection.NotRetired)
  }

  def deadline: Option[Deadline] = {
    val current = exhaustion
    if (current eq null) None else Some(current.deadline)
  }

  def isExhausted: Boolean = exhaustion ne null

  // The codec and a telemetry boundary may observe the same deadline in either order. Record the
  // cause before closing either lane so the codec can recover it even if telemetry redirects termination.
  def markDeadlineExpired(): Http2RetirementTimeoutException = synchronized {
    if (expired eq null) {
      val current = exhaustion
      if (current eq null) throw new IllegalStateException("Cannot expire retirement before stream ID exhaustion")
      expired = new Http2RetirementTimeoutException(current.timeout)
    }
    expired
  }

  def deadlineExpiryCause: Option[Http2RetirementTimeoutException] = Option(expired)

  // Published only when the codec selects this exact error as the ordered response-lane terminal.
  def markPrefinalResponseFailure(cause: Throwable): Unit = {
    val current = exhaustion
    if (current ne null) current.prefinalResponseFailure = cause
  }

  def prefinalResponseFailure: Option[Throwable] = {
    val current = exhaustion
    if (current eq null) None else Option(current.prefinalResponseFailure)
  }
}
