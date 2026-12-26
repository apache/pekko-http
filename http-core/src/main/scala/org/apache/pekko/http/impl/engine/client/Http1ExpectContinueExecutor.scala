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

package org.apache.pekko.http.impl.engine.client

import java.util.Objects
import java.util.concurrent.TimeoutException

import scala.concurrent.duration.{ Duration, FiniteDuration }
import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.util.Failure
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.impl.engine.parsing.HttpResponseParser
import pekko.http.scaladsl.model.headers.Expect
import pekko.http.scaladsl.model.{ AttributeKey, HttpRequest, HttpResponse, StatusCodes, Uri }
import pekko.http.{ ExpectContinuePolicy, ExpectContinuePolicySupport }
import pekko.stream.Materializer
import pekko.stream.scaladsl.Sink

/**
 * INTERNAL API
 *
 * A request function with one optional HTTP/1.1 Expect fallback for a fixed origin. It sends every request, and the
 * retry, with the given `dispatch` function. So both use the connection pool, its settings and its instrumentation.
 */
@InternalApi
private[http] object Http1ExpectContinueExecutor {

  def wrap(
      dispatch: HttpRequest => Future[HttpResponse],
      origin: Uri,
      clientPolicy: ExpectContinuePolicy,
      budget: FiniteDuration,
      log: LoggingAdapter)(implicit materializer: Materializer): HttpRequest => Future[HttpResponse] = {
    Objects.requireNonNull(origin, "retryOrigin")
    Objects.requireNonNull(clientPolicy, "policy")
    Objects.requireNonNull(budget, "retryBudget")
    val host = origin.authority.host
    require((origin.scheme.equalsIgnoreCase("https") || origin.scheme.equalsIgnoreCase("http")) && !host.isEmpty,
      "Expected an HTTP or HTTPS origin")
    require(budget > Duration.Zero, "Expected a positive HTTP/1.1 Expect retry budget")
    if (clientPolicy eq ExpectContinuePolicy.disabled) dispatch
    else {
      val port = origin.effectivePort
      request => {
        val uri = request.uri
        if (!request.method.isIdempotent || !uri.scheme.equalsIgnoreCase(origin.scheme) ||
          uri.authority.host != host || uri.effectivePort != port ||
          request.headers.exists(header => header.is("host") || header.is("raw-request-uri")))
          // Do not retry a non-idempotent request or assume authority over an application-supplied target.
          dispatch(request)
        else Http1ExpectContinueAttempt.prepare(request, clientPolicy) match {
          case Some((prepared, attempt)) =>
            dispatch(prepared).flatMap { response =>
              if (attempt.rejectedBeforeBody(response) && isRetryAllowed(request, attempt.policy, log))
                retry(dispatch, request, response, budget)
              else Future.successful(response)
            }(materializer.executionContext)
          case None => dispatch(request)
        }
      }
    }
  }

  private def isRetryAllowed(request: HttpRequest, policy: ExpectContinuePolicy, log: LoggingAdapter): Boolean =
    try ExpectContinuePolicySupport.retryContext(request, request.protocol, policy).exists(policy.shouldRetry)
    catch {
      case NonFatal(cause) =>
        log.debug("HTTP/1.1 Expect retry decision not available: {}", cause.getClass.getSimpleName)
        false
    }

  /** From here on the rejection is ours to discard. Never hand out a partly consumed response. */
  private def retry(
      dispatch: HttpRequest => Future[HttpResponse],
      request: HttpRequest,
      rejection: HttpResponse,
      budget: FiniteDuration)(implicit materializer: Materializer): Future[HttpResponse] = {
    implicit val ec: ExecutionContext = materializer.executionContext
    val deadline = budget.fromNow
    val discarded =
      if (rejection.entity.isStrict) Future.unit
      else rejection.entity.dataBytes.completionTimeout(budget).runWith(Sink.ignore)
    discarded.flatMap { _ =>
      val result = Promise[HttpResponse]()
      val remaining = deadline.timeLeft
      if (remaining <= Duration.Zero) result.failure(retryTimeout())
      else {
        val timer = materializer.scheduleOnce(remaining, () => { result.tryFailure(retryTimeout()); () })
        dispatch(request.withHeaders(request.headers.filterNot(_ eq Expect.`100-continue`))).onComplete { outcome =>
          timer.cancel()
          // The caller never sees a response that arrives too late, so release its connection here.
          if (!result.tryComplete(outcome)) outcome.foreach(_.discardEntityBytes())
        }
      }
      result.future
    }
  }

  private def retryTimeout(): TimeoutException =
    new TimeoutException("HTTP/1.1 Expect retry budget expired before the final response of the retry")
}

/**
 * INTERNAL API
 *
 * Observes whether the connection withheld the entity of one request with `Expect: 100-continue`. It travels with the
 * request as an attribute. This does not run a policy, own an entity, or submit another request.
 */
@InternalApi
private[http] final class Http1ExpectContinueAttempt private (val policy: ExpectContinuePolicy) {
  // The pool dispatches a request again after a connection failure. Its response belongs to the last dispatch.
  @volatile private var gate: Future[NotUsed] = Future.never

  private def capture(gate: Future[NotUsed]): Unit = this.gate = gate

  /** The response parser fails the gate if a final response arrives while the entity is still withheld. */
  def rejectedBeforeBody(finalResponse: HttpResponse): Boolean =
    finalResponse.status == StatusCodes.ExpectationFailed &&
    (gate.value match {
      case Some(Failure(HttpResponseParser.OneHundredContinueError)) => true
      case _                                                         => false
    })
}

/** INTERNAL API */
@InternalApi
private[http] object Http1ExpectContinueAttempt {
  private val key = AttributeKey[Http1ExpectContinueAttempt]("pekko.http.client.http1-expect-attempt")

  /** Prepare one internal dispatch; no request attributes are created for an ineligible or disabled request. */
  def prepare(request: HttpRequest, clientPolicy: ExpectContinuePolicy)
      : Option[(HttpRequest, Http1ExpectContinueAttempt)] = {
    val policy = ExpectContinuePolicySupport.forRequest(request, clientPolicy)
    if (ExpectContinuePolicySupport.eligibleContentLength(request, request.protocol, policy).isDefined &&
      request.attribute(key).isEmpty) {
      val attempt = new Http1ExpectContinueAttempt(policy)
      Some(request.addAttribute(key, attempt) -> attempt)
    } else None
  }

  private[client] def captureNativeGate(request: HttpRequest, gate: Future[NotUsed]): Unit =
    request.attribute(key).foreach(_.capture(gate))
}
