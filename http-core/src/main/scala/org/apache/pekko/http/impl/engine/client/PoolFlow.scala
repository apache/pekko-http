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

package org.apache.pekko.http.impl.engine.client

import scala.concurrent.{ Future, Promise }
import scala.util.Try

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.scaladsl.model._

/** Internal API */
@InternalApi
private[client] object PoolFlow {

  case class RequestContext(request: HttpRequest, responsePromise: Promise[HttpResponse], retriesLeft: Int) {
    require(retriesLeft >= 0)

    def canBeRetried: Boolean = retriesLeft > 0
  }

  /**
   * @param entityCompleted completed when the connection is done with the response entity: the application has read it
   *                        or the connection does not wait for that any more. Already completed if there is nothing to read.
   */
  case class ResponseContext(
      rc: RequestContext,
      response: Try[HttpResponse],
      entityCompleted: Future[Unit] = Future.unit)
}
