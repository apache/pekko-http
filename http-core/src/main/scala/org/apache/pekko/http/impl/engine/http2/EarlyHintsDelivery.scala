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

  // Tracks pushed Early Hints substreams in FIFO order across the boundary between the demux and
  // response parser, whether fused or separated by an async buffer (for example with auto-fusing = off).
  final class Handoff {
    // Only the demux accesses this flag; the ordinary path need not inspect response attributes.
    private var tracking = false
    private val pending = new java.util.ArrayDeque[Http2SubStream]()
    private var stopped = false

    def newReceipt(): Receipt = {
      tracking = true
      new Receipt(this)
    }

    def isTracking: Boolean = tracking

    def transfer(subStream: Http2SubStream): Boolean = synchronized {
      if (stopped) false
      else {
        pending.addLast(subStream)
        true
      }
    }

    def claim(subStream: Http2SubStream): Boolean = synchronized {
      if (pending.peekFirst() eq subStream) {
        pending.removeFirst()
        true
      } else {
        val it = pending.iterator()
        var found = false
        while (it.hasNext && !found) {
          if (it.next() eq subStream) {
            it.remove()
            found = true
          }
        }
        found
      }
    }

    def stop(): Unit = {
      val abandoned = synchronized {
        stopped = true
        if (pending.isEmpty) null
        else {
          val snapshot = new java.util.ArrayList[Http2SubStream](pending)
          pending.clear()
          snapshot
        }
      }
      if (abandoned ne null) {
        val it = abandoned.iterator()
        while (it.hasNext) {
          val receipt = receiptOf(it.next())
          if (receipt ne null) receipt.settle()
        }
      }
    }
  }
}
