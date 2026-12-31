/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.engine.http2.hpack

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.http.impl.engine.http2.FrameEvent._
import pekko.http.impl.engine.http2.Http2Protocol.SettingIdentifier
import pekko.http.impl.engine.http2._
import pekko.http.impl.util.ByteStringOutputStream
import pekko.http.javadsl.settings.HpackIndexingPolicy
import pekko.http.scaladsl.settings.Http2CommonSettings
import pekko.http.scaladsl.settings.Http2CommonSettings.HpackPolicyOptions
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler, StageLogging }
import pekko.stream.{ Attributes, FlowShape, Graph, Inlet, Outlet }
import pekko.util.ByteString

/**
 * INTERNAL API
 */
@InternalApi
private[http2] object HeaderCompression extends GraphStage[FlowShape[FrameEvent, FrameEvent]] {
  val eventsIn = Inlet[FrameEvent]("HeaderCompression.eventsIn")
  val eventsOut = Outlet[FrameEvent]("HeaderCompression.eventsOut")

  val shape = FlowShape(eventsIn, eventsOut)

  private final case class Policy(options: HpackPolicyOptions) extends Attributes.Attribute

  private final case class NeverIndexedHeaders(names: Set[String]) extends Attributes.Attribute

  private final case class InitialRemoteSettings(settings: Seq[Setting]) extends Attributes.Attribute

  /**
   * @param initialRemoteSettings settings of the peer that are in effect from the start of the connection: those of
   *                              the `HTTP2-Settings` field of an h2c upgrade request. They are not acknowledged with
   *                              a SETTINGS frame, which is what otherwise carries the settings to this stage.
   * @param neverIndexedHeaders   lower-case names of the fields to encode as never-indexed literals
   */
  def withPolicy(options: Option[HpackPolicyOptions], initialRemoteSettings: Seq[Setting] = Nil,
      neverIndexedHeaders: Set[String] = Set.empty): Graph[FlowShape[FrameEvent, FrameEvent], NotUsed] = {
    val attributes = options.map(Policy(_)).toList ++
      Option.when(initialRemoteSettings.nonEmpty)(InitialRemoteSettings(initialRemoteSettings)) ++
      Option.when(neverIndexedHeaders.nonEmpty)(NeverIndexedHeaders(neverIndexedHeaders))
    if (attributes.isEmpty) this else addAttributes(Attributes(attributes))
  }

  /** RFC 9113 8.2.1: NUL, CR and LF are never valid in an HTTP/2 field name or value. */
  private[http2] def hasIllegalChar(s: String): Boolean =
    s.indexOf('\r') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\u0000') >= 0

  /**
   * RFC 9113 8.2.1: an HTTP/2 field name must not contain characters in the ranges 0x00-0x20, 0x41-0x5a or
   * 0x7f-0xff, i.e. no control characters, SP, uppercase characters or non-ASCII characters. Anything above 0xff
   * is rejected too, since such a character can only come from a non-ASCII octet sequence.
   */
  private[http2] def hasInvalidFieldNameChar(s: String): Boolean =
    s.exists(c => c <= 0x20 || (c >= 'A' && c <= 'Z') || c >= 0x7F)

  /** RFC 9113 8.2.1: an HTTP/2 field value must not start or end with SP or HTAB. */
  private[http2] def hasSurroundingWhitespace(s: String): Boolean =
    s.nonEmpty && (isWhitespace(s.charAt(0)) || isWhitespace(s.charAt(s.length - 1)))

  private def isWhitespace(c: Char): Boolean = c == ' ' || c == '\t'

  def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with StageLogging with InHandler with OutHandler { logic =>
      setHandlers(eventsIn, eventsOut, this)
      private val currentMaxFrameSize = Http2Protocol.InitialMaxFrameSize

      private val policy: HpackIndexingPolicy = inheritedAttributes.get[Policy].map(_.options.policy).orNull
      // null if nothing is configured, so that the default costs one null check per field
      private val neverIndexedHeaders: Set[String] = inheritedAttributes.get[NeverIndexedHeaders].map(_.names).orNull

      val encoder = new pekko.http.shaded.com.twitter.hpack.Encoder(Http2Protocol.InitialMaxHeaderTableSize)
      val os = new ByteStringOutputStream(128)
      private var smallestPendingTableSize = Int.MaxValue
      private var pendingTableSize = -1
      // true while a header block that was split into CONTINUATION frames has not been emitted completely
      private var continuationPending = false

      // RFC 7540, section 3.2.1: the 101 response acknowledges the settings of an h2c upgrade request, so the first
      // header block already has to follow them.
      override def preStart(): Unit =
        inheritedAttributes.get[InitialRemoteSettings].foreach(initial => recordSettings(initial.settings))

      def onPull(): Unit = pull(eventsIn)
      // A header block must reach the peer whole: when upstream completes while CONTINUATION fragments are still
      // waiting for downstream demand, the stage completes after the fragment that carries END_HEADERS.
      override def onUpstreamFinish(): Unit = if (!continuationPending) completeStage()
      def onPush(): Unit = grab(eventsIn) match {
        case ack @ SettingsAckFrame(s) =>
          recordSettings(s)
          push(eventsOut, ack)
        case ParsedHeadersFrame(streamId, endStream, kvs, prioInfo, _) =>
          // When ending the stream without any payload, use a DATA frame rather than
          // a HEADERS frame to work around https://github.com/golang/go/issues/47851.
          if (endStream && kvs.isEmpty) push(eventsOut, DataFrame(streamId, endStream, ByteString.empty))
          else {
            applyPendingTableSize()
            kvs.foreach {
              case (key, value: String) =>
                // RFC 9113 8.2.1: a field name or value carrying a NUL, CR or LF is malformed and must not be sent.
                // The value can be attacker-controlled (a RawHeader, CustomHeader or a response trailer), so drop the
                // offending field instead of encoding it, mirroring the HTTP/1.1 renderer's CR/LF guard.
                if (HeaderCompression.hasIllegalChar(key) || HeaderCompression.hasIllegalChar(value))
                  // debug, not warning: the value can be attacker-influenced (reflected into a header), so a warning
                  // here would be a log-flooding vector; the HTTP/1.1 renderer drops such headers silently too
                  log.debug("Dropping HTTP/2 header [{}] because its name or value contains a CR, LF or NUL", key)
                else {
                  val neverIndexed = (neverIndexedHeaders ne null) &&
                    Http2CommonSettings.matchesHeaderName(neverIndexedHeaders, key)
                  encoder.encodeHeader(os, key, value, neverIndexed, policy)
                }
              case (key, value) =>
                throw new IllegalStateException(
                  s"Didn't expect key-value-pair [$key] -> [$value](${value.getClass}) here.")
            }
            val result = os.takeByteString() // hands the array over without copying and starts a new block
            if (result.size <= currentMaxFrameSize)
              push(eventsOut, HeadersFrame(streamId, endStream, endHeaders = true, result, prioInfo))
            else {
              val first =
                HeadersFrame(streamId, endStream, endHeaders = false, result.take(currentMaxFrameSize), prioInfo)

              push(eventsOut, first)
              continuationPending = true
              setHandler(eventsOut,
                new OutHandler {
                  private var remainingData = result.drop(currentMaxFrameSize)

                  def onPull(): Unit = {
                    val thisFragment = remainingData.take(currentMaxFrameSize)
                    val rest = remainingData.drop(currentMaxFrameSize)
                    val last = rest.isEmpty

                    push(eventsOut, ContinuationFrame(streamId, endHeaders = last, thisFragment))
                    if (last) {
                      continuationPending = false
                      if (isClosed(eventsIn)) completeStage()
                      else setHandler(eventsOut, logic)
                    } else remainingData = rest
                  }
                })
            }
          }
        case x => push(eventsOut, x)
      }

      // RFC 7541 section 4.2 requires preserving the intervening minimum as well as the final size.
      // Keep only those sizes instead of accumulating encoded updates while no headers are being sent.
      def recordSettings(s: Seq[Setting]): Unit =
        s.foreach {
          case Setting(SettingIdentifier.SETTINGS_HEADER_TABLE_SIZE, size) =>
            log.debug("Received SETTINGS_HEADER_TABLE_SIZE({}) in header compression", size)
            // The setting is only an upper limit (RFC 7541 section 4.2), an unsigned number that can exceed Int.MaxValue.
            // Use at most the default size.
            val tableSize =
              if (size >= 0) math.min(size, Http2Protocol.InitialMaxHeaderTableSize)
              else Http2Protocol.InitialMaxHeaderTableSize
            smallestPendingTableSize = math.min(smallestPendingTableSize, tableSize)
            pendingTableSize = tableSize
          case _ => // ignore, not applicable to this stage
        }

      def applyPendingTableSize(): Unit =
        if (pendingTableSize >= 0) {
          // Eviction is deferred until this header block, but applying the minimum first prevents regrowth
          // from retaining entries that the peer must have evicted. An idle connection keeps its old table.
          encoder.setMaxHeaderTableSize(os, smallestPendingTableSize)
          if (pendingTableSize != smallestPendingTableSize)
            encoder.setMaxHeaderTableSize(os, pendingTableSize)
          smallestPendingTableSize = Int.MaxValue
          pendingTableSize = -1
        }
    }
}
