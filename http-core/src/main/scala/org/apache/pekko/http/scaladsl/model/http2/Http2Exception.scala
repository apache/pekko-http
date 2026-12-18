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

package org.apache.pekko.http.scaladsl.model.http2

import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.http.impl.engine.http2.Http2Protocol.ErrorCode

/**
 * Base class for HTTP2 exceptions.
 */
@ApiMayChange
class Http2Exception(msg: String) extends RuntimeException(msg)

/**
 * Exception that will be reported on the request entity stream when the peer closed the stream.
 */
@ApiMayChange
class PeerClosedStreamException(val streamId: Int, val errorCode: String, val numericErrorCode: Int)
    extends Http2Exception(
      f"Stream with ID [$streamId%d] was closed by peer with code $errorCode%s(0x$numericErrorCode%02x)")
    with NoStackTrace {
  private[http] def this(streamId: Int, errorCode: ErrorCode) = this(streamId, errorCode.toString, errorCode.id)
}

/**
 * Exception reported for an admitted stream that the peer excluded with a graceful `GOAWAY`
 * (its stream ID is above the peer's last-stream-ID processing boundary). Per RFC 9113 section 6.8
 * the peer guarantees it did not process such a stream, so the request is safe to retry elsewhere.
 */
@ApiMayChange
class GoAwayExcludedStreamException(val streamId: Int)
    extends Http2Exception(
      f"Stream with ID [$streamId%d] was excluded by the peer's GOAWAY and was not processed by the peer")
    with NoStackTrace

/**
 * Exception reported for an admitted stream that was cut off by connection closure after graceful
 * retirement began, without final response headers arriving. Unlike
 * [[GoAwayExcludedStreamException]], the peer may have processed this stream inside its
 * last-stream-ID boundary, so the outcome is uncertain and replay is not guaranteed safe.
 */
@ApiMayChange
class UncertainStreamException(val streamId: Int)
    extends Http2Exception(
      f"Stream with ID [$streamId%d] was cut off before a final response; the peer may have processed it")
    with NoStackTrace

/**
 * Exception reported for a stream that was reset locally before its final response headers were received,
 * for example because a peer `WINDOW_UPDATE` overflowed the stream window.
 */
@ApiMayChange
class LocallyResetStreamException(val streamId: Int, val errorCode: String, val numericErrorCode: Int)
    extends Http2Exception(
      f"Stream with ID [$streamId%d] was reset locally with code $errorCode%s(0x$numericErrorCode%02x)")
    with NoStackTrace {
  private[http] def this(streamId: Int, errorCode: ErrorCode) = this(streamId, errorCode.toString, errorCode.id)
}
