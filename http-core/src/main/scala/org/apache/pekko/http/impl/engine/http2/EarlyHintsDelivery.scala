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

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.scaladsl.model.{ AttributeKey, EarlyHintsObserver }

/** INTERNAL API */
@InternalApi
private[http2] object EarlyHintsDelivery {
  val receiptKey: AttributeKey[Receipt] = AttributeKey("pekko.http.internal.http2.early-hints-receipt")

  def receiptOf(subStream: Http2SubStream): Receipt =
    subStream.correlationAttributes.get(receiptKey) match {
      case Some(receipt: Receipt) => receipt
      case _                      => null
    }

  // Demux reserves and retires; the parser can settle from a different interpreter.
  // Retain the observer only when the request has no more hints to send.
  final class Receipt(val handoff: Handoff) {
    private var outstanding = 0
    private var retired = false
    private var finishing: EarlyHintsObserver = null

    def reserve(): Unit = synchronized { outstanding += 1 }

    def retire(observer: EarlyHintsObserver): Unit = {
      val drained = synchronized {
        if (retired) false
        else {
          retired = true
          if (outstanding == 0) true
          else {
            finishing = observer
            false
          }
        }
      }
      if (drained) observer.complete()
    }

    def settle(): Unit = {
      val observer = synchronized {
        require(outstanding > 0, "Early Hints receipt already settled")
        outstanding -= 1
        if (outstanding == 0) {
          val result = finishing
          finishing = null
          result
        } else null
      }
      if (observer ne null) observer.complete()
    }
  }

  // Attach the endpoints once per materialization, including if the parser already stopped.
  final class ParserLifetime {
    private var handoff: Handoff = null
    private var stopped = false

    def attach(peer: Handoff): Unit = {
      val alreadyStopped = synchronized {
        if (stopped) true
        else {
          handoff = peer
          false
        }
      }
      if (alreadyStopped) peer.stop()
    }

    def stop(): Unit = {
      val peer = synchronized {
        stopped = true
        val result = handoff
        handoff = null
        result
      }
      if (peer ne null) peer.stop()
    }
  }

  // Exactly one outlet slot connects the actual demux and response parser. Once pushed,
  // only the parser can claim or abandon the model: an ordinary demux completion is
  // not evidence that the parser has received or discarded the last element.
  final class Handoff {
    // Only the demux accesses this flag; the ordinary path need not inspect response attributes.
    private var tracking = false
    private var pending: Http2SubStream = null
    private var stopped = false

    def newReceipt(): Receipt = {
      tracking = true
      new Receipt(this)
    }

    def isTracking: Boolean = tracking

    def transfer(subStream: Http2SubStream): Boolean = synchronized {
      if (stopped) false
      else {
        require(pending eq null, "The previous Early Hints input was not claimed")
        pending = subStream
        true
      }
    }

    def claim(subStream: Http2SubStream): Boolean = synchronized {
      if (pending eq subStream) {
        pending = null
        true
      } else false
    }

    def stop(): Unit = {
      val abandoned = synchronized {
        stopped = true
        val result = pending
        pending = null
        result
      }
      if (abandoned ne null) receiptOf(abandoned).settle()
    }
  }
}
