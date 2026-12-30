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
 * Exception that is reported on an entity stream when the peer closed the stream. An entity that is being received
 * fails with it. An entity that is still being sent is cancelled with it, unless the code is `NO_ERROR` or `CANCEL`.
 * These only tell that the rest is not needed, so that is a regular cancellation.
 */
@ApiMayChange
class PeerClosedStreamException(val streamId: Int, val errorCode: String, val numericErrorCode: Int)
    extends Http2Exception(
      f"Stream with ID [$streamId%d] was closed by peer with code $errorCode%s(0x$numericErrorCode%02x)")
    with NoStackTrace {
  private[http] def this(streamId: Int, errorCode: ErrorCode) = this(streamId, errorCode.toString, errorCode.id)
}

/**
 * Exception reported for a request that the peer excluded with a `GOAWAY`: its stream ID is above the
 * peer's last-stream-ID processing boundary, or the client had not opened the stream yet. Per RFC 9113 section 6.8
 * the peer guarantees it did not process such a stream, so after a graceful `GOAWAY` the request is safe to retry
 * elsewhere.
 *
 * After a `GOAWAY` with an error code, retry only a request that is safe to repeat: a server that fails unexpectedly
 * can report an ID that is too low. This exception does not carry the error code.
 *
 * @since 2.1.0
 */
@ApiMayChange
class GoAwayExcludedStreamException(val streamId: Int)
    extends Http2Exception(
      f"Stream with ID [$streamId%d] was excluded by the peer's GOAWAY and was not processed by the peer")
    with NoStackTrace

/**
 * Exception reported for a request that a `GOAWAY` did not exclude, when the peer then closed the connection
 * before the response could be delivered. Unlike with [[GoAwayExcludedStreamException]], the stream ID is within the
 * peer's last-stream-ID processing boundary. The peer may have processed the request, so it is not known to be safe
 * to retry.
 *
 * A `GOAWAY` with an error code and the last stream ID 0 excludes nothing: a server that fails unexpectedly can report
 * 0 although it has processed requests.
 *
 * It is specific to a `GOAWAY`. A peer that closes the connection without one fails the connection as a whole.
 *
 * @since 2.1.0
 */
@ApiMayChange
class GoAwayUncertainStreamException(val streamId: Int)
    extends Http2Exception(
      f"Stream with ID [$streamId%d] was cut off after the peer's GOAWAY, the peer may have processed it")
    with NoStackTrace

/**
 * Exception reported for a stream that was reset locally before its final response headers were received,
 * for example because a peer `WINDOW_UPDATE` overflowed the stream window. An entity that is still being sent on the
 * stream is cancelled with it as well.
 *
 * On a server, a request entity fails with it if the stream is reset in that way.
 */
@ApiMayChange
class LocallyResetStreamException(val streamId: Int, val errorCode: String, val numericErrorCode: Int)
    extends Http2Exception(
      f"Stream with ID [$streamId%d] was reset locally with code $errorCode%s(0x$numericErrorCode%02x)")
    with NoStackTrace {
  private[http] def this(streamId: Int, errorCode: ErrorCode) = this(streamId, errorCode.toString, errorCode.id)
}
