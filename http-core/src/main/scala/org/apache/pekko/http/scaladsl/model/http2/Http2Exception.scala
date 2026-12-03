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

import scala.concurrent.duration.FiniteDuration
import scala.jdk.DurationConverters._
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
 * An HTTP/2 client connection could not finish draining before its completion timeout.
 *
 * @since 2.1.0
 */
@ApiMayChange
final class Http2RetirementTimeoutException(val timeout: FiniteDuration)
    extends Http2Exception(s"HTTP/2 client connection retirement did not finish within [$timeout]")
    with NoStackTrace {
  def getTimeout: java.time.Duration = timeout.toJava
}
