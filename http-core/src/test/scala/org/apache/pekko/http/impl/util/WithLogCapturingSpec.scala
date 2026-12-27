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

package org.apache.pekko.http.impl.util

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko
import pekko.actor.{ ActorRef, ExtendedActorSystem, RootActorPath }
import pekko.event.Logging.{ LogEvent, Warning }
import pekko.io.Tcp
import pekko.testkit.EventFilter
import pekko.util.ByteString

class WithLogCapturingSpec extends PekkoSpecWithMaterializer {
  override protected def failOnSevereMessages: Boolean = true

  // no such actor exists, so every message to it becomes a dead letter
  private def stoppedActor(path: String): ActorRef = {
    val provider = system.asInstanceOf[ExtendedActorSystem].provider
    provider.resolveActorRef(RootActorPath(provider.rootPath.address) / path.split('/').toList)
  }

  private def deadLetterWarning(message: Any, recipient: ActorRef): LogEvent = {
    val warning = new AtomicReference[LogEvent]
    EventFilter.custom({
        case w: Warning if w.message == message =>
          warning.set(w)
          true
      }, occurrences = 1).intercept(recipient ! message)
    warning.get
  }

  private val connection = stoppedActor("system/IO-TCP/selectors/a/0")
  private val writes = Seq(Tcp.Write(ByteString.empty), Tcp.Write(ByteString("abc")))

  "WithLogCapturing" should {
    "not consider writes to a closed TCP connection as severe" in {
      writes.foreach(write => isSevere(deadLetterWarning(write, connection)) shouldBe false)
    }

    "still consider other dead letters and warnings as severe" in {
      isSevere(deadLetterWarning("other", connection)) shouldBe true
      writes.foreach(write => isSevere(deadLetterWarning(write, stoppedActor("user/other"))) shouldBe true)
      isSevere(Warning(connection.path.toString, getClass, "message")) shouldBe true
    }
  }
}
