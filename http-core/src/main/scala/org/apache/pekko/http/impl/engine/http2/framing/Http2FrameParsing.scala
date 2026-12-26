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

package org.apache.pekko.http.impl.engine.http2
package framing

import scala.annotation.tailrec

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import FrameEvent._
import pekko.http.impl.engine.http2.Http2Compliance.Http2ProtocolException
import Http2Protocol.{ ErrorCode, Flags, FrameType, SettingIdentifier }
import pekko.stream.Attributes
import pekko.stream.impl.io.ByteStringParser
import pekko.stream.impl.io.ByteStringParser.ByteReader
import pekko.stream.stage.GraphStageLogic
import pekko.util.{ ByteString, OptionVal }

/** INTERNAL API */
@InternalApi
private[http] object Http2FrameParsing {

  def readSettings(payload: ByteStringParser.ByteReader, log: LoggingAdapter): Seq[Setting] = {
    @tailrec def readSettings(read: List[Setting]): Seq[Setting] =
      if (payload.hasRemaining) {
        val id = payload.readShortBE()
        val value = payload.readIntBE()
        val read0 = SettingIdentifier.byId(id) match {
          case OptionVal.Some(s) =>
            Setting(s, value) :: read
          case OptionVal.None =>
            log.debug("Ignoring unknown setting identifier {}", id)
            read
        }
        readSettings(read0)
      } else read.reverse

    readSettings(Nil)
  }

  /**
   * What is left of a HEADERS or PUSH_PROMISE payload once its fixed fields were read: the field block fragment,
   * followed by `paddingLength` octets of padding.
   *
   * RFC 9113, sections 6.2 and 6.6: padding that exceeds the size remaining for the field block fragment is a
   * connection error of type PROTOCOL_ERROR. Without the check the fragment length would be negative, which reads as
   * an empty fragment and silently drops the frame's content.
   */
  private def fieldBlockFragment(payload: ByteReader, paddingLength: Int, frameName: String): ByteString = {
    val fragmentLength = payload.remainingSize - paddingLength
    if (fragmentLength < 0)
      throw new Http2ProtocolException(ErrorCode.PROTOCOL_ERROR,
        s"HTTP/2 $frameName padding exceeds the frame payload")
    payload.take(fragmentLength)
  }

  def parseFrame(
      tpe: FrameType, flags: ByteFlag, streamId: Int, payload: ByteReader, log: LoggingAdapter): FrameEvent = {
    // TODO: add @switch? seems non-trivial for now
    tpe match {
      case FrameType.GOAWAY =>
        Http2Compliance.requireZeroStreamId(streamId)
        // RFC 9113 section 6.8: Last-Stream-ID is 31 bits, preceded by a reserved bit that is ignored on receipt.
        val lastStreamId = payload.readIntBE() & 0x7FFFFFFF
        GoAwayFrame(lastStreamId, ErrorCode.byId(payload.readIntBE()), payload.takeAll())

      case FrameType.HEADERS =>
        val pad = Flags.PADDED.isSet(flags)
        val endStream = Flags.END_STREAM.isSet(flags)
        val endHeaders = Flags.END_HEADERS.isSet(flags)
        val priority = Flags.PRIORITY.isSet(flags)

        val paddingLength =
          if (pad) payload.readByte() & 0xFF
          else 0

        val priorityInfo =
          if (priority) {
            val dependencyAndE = payload.readIntBE()
            val weight = payload.readByte() & 0xFF

            val exclusiveFlag = (dependencyAndE >>> 31) == 1 // most significant bit for exclusive flag
            val dependencyId = dependencyAndE & 0x7FFFFFFF // remaining 31 bits for the dependency part
            Http2Compliance.requireNoSelfDependency(streamId, dependencyId)
            Some(PriorityFrame(streamId, exclusiveFlag, dependencyId, weight))
          } else
            None

        HeadersFrame(streamId, endStream, endHeaders, fieldBlockFragment(payload, paddingLength, "HEADERS"),
          priorityInfo)

      case FrameType.DATA =>
        // RFC 9113, section 6.1: DATA frames must be associated with a stream, a stream identifier of 0x0 is a
        // connection error of type PROTOCOL_ERROR. Without the check the frame is taken for one on a closed stream:
        // dropped, with its length handed back to the peer as connection-level flow-control credit.
        Http2Compliance.requireNonZeroStreamId(streamId)
        val endStream = Flags.END_STREAM.isSet(flags)
        if (Flags.PADDED.isSet(flags)) {
          val paddingLength = payload.readByte() & 0xFF
          val dataLength = payload.remainingSize - paddingLength
          // RFC 9113, section 6.1: the padding must fit after the Pad Length field.
          if (dataLength < 0)
            throw new Http2ProtocolException(ErrorCode.PROTOCOL_ERROR, "HTTP/2 DATA padding exceeds the frame payload")
          PaddedDataFrame(streamId, endStream, payload.take(dataLength), paddingLength + 1)
        } else DataFrame(streamId, endStream, payload.takeAll())

      case FrameType.SETTINGS =>
        val ack = Flags.ACK.isSet(flags)
        Http2Compliance.requireZeroStreamId(streamId)

        if (ack) {
          // validate that payload is empty: (6.5)
          if (payload.hasRemaining)
            throw new Http2Compliance.IllegalPayloadInSettingsAckFrame(payload.remainingSize,
              s"SETTINGS ACK frame MUST NOT contain payload (spec 6.5)!")

          SettingsAckFrame(Nil) // TODO if we were to send out settings, here would be the spot to include the acks for the ones we've sent out
        } else {

          if (payload.remainingSize % 6 != 0) throw new Http2Compliance.IllegalPayloadLengthInSettingsFrame(
            payload.remainingSize, "SETTINGS payload MUST be a multiple of multiple of 6 octets")
          SettingsFrame(readSettings(payload, log))
        }

      case FrameType.WINDOW_UPDATE =>
        // RFC 9113, section 6.9: a WINDOW_UPDATE frame with a length other than 4 octets is a connection error of
        // type FRAME_SIZE_ERROR. Checked before the increment is looked at, so that what follows the first 4 octets
        // of an overlong frame is not silently dropped.
        Http2Compliance.requireFrameSize(payload.remainingSize, 4)
        // TODO: check flags
        // The increment is 31 bits, preceded by a reserved bit that is ignored on receipt, like the reserved bits
        // of the stream identifier and of the GOAWAY Last-Stream-ID. Without masking it a positive increment whose
        // reserved bit is set reads as a negative value and is rejected.
        val increment = payload.readIntBE() & 0x7FFFFFFF
        Http2Compliance.requirePositiveWindowUpdateIncrement(streamId, increment)

        WindowUpdateFrame(streamId, increment)

      case FrameType.CONTINUATION =>
        val endHeaders = Flags.END_HEADERS.isSet(flags)

        ContinuationFrame(streamId, endHeaders, payload.remainingData)

      case FrameType.PING =>
        // see 6.7
        Http2Compliance.requireFrameSize(payload.remainingSize, 8)
        Http2Compliance.requireZeroStreamId(streamId)
        val ack = Flags.ACK.isSet(flags)
        PingFrame(ack, payload.remainingData)

      case FrameType.RST_STREAM =>
        Http2Compliance.requireFrameSize(payload.remainingSize, 4)
        Http2Compliance.requireNonZeroStreamId(streamId)
        RstStreamFrame(streamId, ErrorCode.byId(payload.readIntBE()))

      case FrameType.PRIORITY =>
        Http2Compliance.requireFrameSize(payload.remainingSize, 5)
        // RFC 9113, section 6.3: a PRIORITY frame with a stream identifier of 0x0 is a connection error of type
        // PROTOCOL_ERROR.
        Http2Compliance.requireNonZeroStreamId(streamId)
        val streamDependency = payload.readIntBE() // whole word
        val exclusiveFlag = (streamDependency >>> 31) == 1 // most significant bit for exclusive flag
        val dependencyId = streamDependency & 0x7FFFFFFF // remaining 31 bits for the dependency part
        val priority = payload.readByte() & 0xFF
        Http2Compliance.requireNoSelfDependency(streamId, dependencyId)
        PriorityFrame(streamId, exclusiveFlag, dependencyId, priority)

      case FrameType.PUSH_PROMISE =>
        val pad = Flags.PADDED.isSet(flags)
        val endHeaders = Flags.END_HEADERS.isSet(flags)

        val paddingLength =
          if (pad) payload.readByte() & 0xFF
          else 0

        val promisedStreamId = payload.readIntBE()

        PushPromiseFrame(streamId, endHeaders, promisedStreamId,
          fieldBlockFragment(payload, paddingLength, "PUSH_PROMISE"))

      case tpe => // TODO: remove once all stream types are defined
        UnknownFrameEvent(tpe, flags, streamId, payload.remainingData)
    }
  }
}

/** INTERNAL API */
@InternalApi
private[http2] class Http2FrameParsing(
    shouldReadPreface: Boolean, log: LoggingAdapter,
    maxFrameSize: Int = Http2Protocol.InitialMaxFrameSize,
    requireInitialSettings: Boolean = false) extends ByteStringParser[FrameEvent] {
  import ByteStringParser._
  import Http2FrameParsing._

  abstract class Step extends ParseStep[FrameEvent]

  def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new ParsingLogic {
      private var expectInitialSettings = requireInitialSettings
      // whether the last frame was a HEADERS, PUSH_PROMISE or CONTINUATION frame without the END_HEADERS flag
      private var inFieldBlock = false

      startWith {
        if (shouldReadPreface) ReadPreface
        else ReadFrame
      }

      object ReadPreface extends Step {
        override def parse(reader: ByteReader): ParseResult[FrameEvent] =
          if (reader.remainingSize < 24) throw NeedMoreData
          else if (reader.take(24) == Http2Protocol.ClientConnectionPreface)
            ParseResult(None, ReadFrame, acceptUpstreamFinish = false)
          else
            throw new Http2ProtocolException("Expected ConnectionPreface!")
      }

      object ReadFrame extends Step {
        override def parse(reader: ByteReader): ParseResult[FrameEvent] = {
          val length = reader.readShortBE() << 8 | reader.readByte()
          // Reject before `reader.take(length)` below buffers the payload: the length field allows up to 16 MiB, so
          // without this a peer could make the parser hold that much for a single frame. FRAME_SIZE_ERROR is what
          // RFC 9113, section 4.2 asks for; we accept up to `maxFrameSize` rather than the 16 KiB default the peer
          // is expected to keep to, so this only rejects a peer that already exceeds what it was told.
          if (length > maxFrameSize)
            throw new Http2Compliance.IllegalHttp2FrameSize(length, s"exceeds the maximum frame size of $maxFrameSize")
          val tpe = reader.readByte()
          val flags = new ByteFlag(reader.readByte())
          // RFC 9113 5.1.1: the high bit of the stream identifier is reserved and MUST be ignored when receiving.
          // Without masking it a peer that sets it yields a negative stream id, which never matches the stream the
          // frame is really for and fails the connection instead.
          val streamId = reader.readIntBE() & 0x7FFFFFFF
          if (expectInitialSettings && (tpe != FrameType.SETTINGS.id || Flags.ACK.isSet(flags)))
            throw new Http2Compliance.InvalidConnectionPreface
          val payload = reader.take(length)
          val maybeframe = FrameType.byId(tpe) match {
            case OptionVal.Some(ft) =>
              // The payload is complete here, so running out of bytes means the frame is too short for the fields
              // its type and flags require (RFC 9113, section 4.2). Waiting for more data could never resolve that.
              try Some(parseFrame(ft, flags, streamId, new ByteReader(payload), log))
              catch {
                case NeedMoreData =>
                  throw new Http2Compliance.IllegalHttp2FrameSize(length, "is too small for the fields of this frame")
              }
            case OptionVal.None =>
              // RFC 9113, section 5.5: frames of an unknown type are ignored, but in the middle of a field block they
              // are a connection error of type PROTOCOL_ERROR. They are dropped here, so `HeaderDecompression`, which
              // rejects any other frame in that place, never sees them.
              if (inFieldBlock)
                throw new Http2ProtocolException(ErrorCode.PROTOCOL_ERROR,
                  s"Received frame of unknown type ${tpe & 0xFF} in the middle of a field block")
              log.debug("Ignoring unknown frame type {}", tpe)
              None
          }
          // Update only after the entire frame was parsed: incomplete payloads retry this step.
          if (tpe == FrameType.HEADERS.id || tpe == FrameType.PUSH_PROMISE.id || tpe == FrameType.CONTINUATION.id)
            inFieldBlock = !Flags.END_HEADERS.isSet(flags)
          expectInitialSettings = false
          ParseResult(maybeframe, ReadFrame, acceptUpstreamFinish = true)
        }
      }

    }
}
