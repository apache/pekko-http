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

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.impl.engine.http2.Http2Protocol.ErrorCode

/** INTERNAL API */
@InternalApi
private[http2] object Http2Compliance {

  final class IllegalHttp2StreamIdException(id: Int, expected: String)
      extends Http2ProtocolException(s"Illegal HTTP/2 stream id: [$id]. $expected!")

  final class MissingHttpIdHeaderException
      extends Http2ProtocolException("Expected `Http2StreamIdHeader` header to be present but was missing!")

  final class IllegalHttp2StreamDependency(id: Int)
      extends Http2ProtocolException(s"Illegal self dependency of stream for id: [$id]!")

  final class IllegalPayloadInSettingsAckFrame(size: Int, expected: String)
      extends IllegalHttp2FrameSize(size, expected)

  final class IllegalPayloadLengthInSettingsFrame(size: Int, expected: String)
      extends IllegalHttp2FrameSize(size, expected)

  final def missingHttpIdHeaderException = throw new MissingHttpIdHeaderException

  private[pekko] sealed class IllegalHttp2FrameSize(size: Int, expected: String)
      extends Http2ProtocolException(ErrorCode.FRAME_SIZE_ERROR, s"Illegal HTTP/2 frame size: [$size]. $expected!")

  // require methods use `if` because `require` allocates

  /** Validate value of MAX_FRAME_SIZE setting. */
  def validateMaxFrameSize(value: Int): Unit = {
    import Http2Protocol.MinFrameSize
    import Http2Protocol.MaxFrameSize
    if (value < MinFrameSize) throw new Http2ProtocolException(ErrorCode.PROTOCOL_ERROR,
      s"MAX_FRAME_SIZE MUST NOT be < than $MinFrameSize, attempted setting to: $value!")
    if (value > MaxFrameSize) throw new Http2ProtocolException(ErrorCode.PROTOCOL_ERROR,
      s"MAX_FRAME_SIZE MUST NOT be > than $MaxFrameSize, attempted setting to: $value!")
  }

  /**
   * Validate the values of the settings a client sends in the `HTTP2-Settings` field of an h2c upgrade request.
   *
   * RFC 9113, section 6.5.2 defines the valid values. In a SETTINGS frame any other value is a connection error. The
   * upgrade request is checked before the connection is switched, so that it can be declined instead.
   */
  def validateUpgradeSettings(settings: Seq[FrameEvent.Setting]): Unit = {
    import Http2Protocol.SettingIdentifier._
    settings.foreach {
      case FrameEvent.Setting(SETTINGS_ENABLE_PUSH, value) =>
        if (value != 0 && value != 1)
          throw new Http2ProtocolException(ErrorCode.PROTOCOL_ERROR, s"Invalid value for SETTINGS_ENABLE_PUSH: $value")
      case FrameEvent.Setting(SETTINGS_INITIAL_WINDOW_SIZE, value) =>
        // the value is unsigned on the wire: a negative one is above the maximum window size of 2^31-1
        if (value < 0)
          throw new Http2ProtocolException(ErrorCode.FLOW_CONTROL_ERROR,
            s"Invalid value for SETTINGS_INITIAL_WINDOW_SIZE: $value")
      case FrameEvent.Setting(SETTINGS_MAX_FRAME_SIZE, value) => validateMaxFrameSize(value)
      case _                                                  => // every value is valid
    }
  }

  /**
   * @param lastStreamId the last-stream-id reported in the GOAWAY frame that `Http2Blueprint.errorHandling` sends when
   *                     this exception fails the connection
   */
  class Http2ProtocolException(val errorCode: ErrorCode, message: String, val lastStreamId: Int)
      extends IllegalStateException(message) {
    def this(errorCode: ErrorCode, message: String) = this(errorCode, message, 0)
    def this(message: String) = this(ErrorCode.PROTOCOL_ERROR, message)
  }

  /**
   * A connection error raised while handling the frames of the peer. Its message describes what the peer did wrong and
   * is sent along as the debug data of the GOAWAY frame.
   */
  final class Http2ConnectionErrorException(errorCode: ErrorCode, message: String, lastStreamId: Int)
      extends Http2ProtocolException(errorCode, message, lastStreamId)

  final class InvalidConnectionPreface
      extends Http2ProtocolException(ErrorCode.PROTOCOL_ERROR, "Expected initial non-ACK SETTINGS frame")

  class Http2ProtocolStreamException(val streamId: Int, val errorCode: ErrorCode, message: String)
      extends IllegalStateException(message)

  final def requireZeroStreamId(id: Int): Unit =
    if (id != 0) throw new IllegalHttp2StreamIdException(id, "MUST BE == 0.")

  final def requireNonZeroStreamId(id: Int): Unit =
    if (id == 0) throw new Http2ProtocolException(ErrorCode.PROTOCOL_ERROR, "Stream ID MUST be > 0") // cause GOAWAY

  final def requirePositiveWindowUpdateIncrement(streamId: Int, increment: Int): Unit =
    if (increment <= 0)
      if (streamId == 0)
        throw new Http2ProtocolException(ErrorCode.PROTOCOL_ERROR, "WINDOW_UPDATE MUST be > 0, was: " + increment) // cause GOAWAY
      else throw new Http2ProtocolStreamException(streamId, ErrorCode.PROTOCOL_ERROR,
        "WINDOW_UPDATE MUST be > 0, was: " + increment) // cause RST_STREAM

  /** checks if the stream id was client initiated, by checking if the stream id was odd-numbered */
  final def isClientInitiatedStreamId(id: Int): Boolean = id % 2 != 0

  final def requireFrameSize(size: Int, max: Int): Unit =
    if (size != max) throw new IllegalHttp2FrameSize(size, s"MUST BE == $max.")

  final def requireNoSelfDependency(id: Int, dependency: Int): Unit =
    if (id == dependency) throw new IllegalHttp2StreamDependency(id)
}
