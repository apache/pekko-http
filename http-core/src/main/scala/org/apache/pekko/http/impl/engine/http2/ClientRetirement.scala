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
import pekko.stream.Attributes

/** INTERNAL API: the managed connection consumes exactly one outcome per physical connection. */
@InternalApi
private[http2] object ClientRetirement {
  sealed trait Outcome
  case object StreamIdsExhausted extends Outcome
  case object NotRetired extends Outcome

  final class Timeout(timeout: FiniteDuration)
      extends java.util.concurrent.TimeoutException(s"HTTP/2 client connection retirement timed out after [$timeout]")
      with scala.util.control.NoStackTrace
}

/**
 * INTERNAL API: shared only by the lanes of one physical connection.
 *
 * Thread ownership and happens-before invariants:
 * - `exhaustion` and `signal`: written once by `Http2Demux` after scheduling `CompletionTimeout` in
 *   `admitOutgoingSubstream` (or `stopped()` in `postStop()`). The `@volatile` write to `exhaustion`
 *   publishes the immutable `Exhaustion` fields before `signal.trySuccess(...)` so `PersistentConnection.Connected`
 *   readers (`isExhausted`, `deadline`) never observe exhaustion without a scheduled drain deadline.
 * - `expired`: written at most once inside `synchronized markDeadlineExpired()`, callable from either
 *   `Http2Demux` or `PersistentConnection.Connected` (telemetry drain deadline); `@volatile` read via
 *   `deadlineExpiryCause` ensures either stage observes the recorded `Timeout`.
 */
@InternalApi
private[http2] final class ClientRetirement extends Attributes.Attribute {
  private final class Exhaustion(val deadline: Deadline, val timeout: FiniteDuration)

  private val signal = Promise[ClientRetirement.Outcome]()
  @volatile private var exhaustion: Exhaustion = null
  @volatile private var expired: ClientRetirement.Timeout = null

  def result: Future[ClientRetirement.Outcome] = signal.future

  def exhausted(deadline: Deadline, timeout: FiniteDuration): Unit = {
    exhaustion = new Exhaustion(deadline, timeout)
    val _ = signal.trySuccess(ClientRetirement.StreamIdsExhausted)
  }

  def stopped(): Unit = {
    val _ = signal.trySuccess(ClientRetirement.NotRetired)
  }

  def deadline: Option[Deadline] = {
    val current = exhaustion
    if (current eq null) None else Some(current.deadline)
  }

  def isExhausted: Boolean = exhaustion ne null

  // The codec and a telemetry boundary may observe the same deadline in either order. Record the
  // cause before closing either lane so the codec can recover it even if telemetry redirects termination.
  def markDeadlineExpired(): ClientRetirement.Timeout = synchronized {
    if (expired eq null) {
      val current = exhaustion
      if (current eq null) throw new IllegalStateException("Cannot expire retirement before stream ID exhaustion")
      expired = new ClientRetirement.Timeout(current.timeout)
    }
    expired
  }

  def deadlineExpiryCause: Option[ClientRetirement.Timeout] = Option(expired)
}
