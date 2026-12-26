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

package org.apache.pekko.http.cors.scaladsl

import org.apache.pekko
import pekko.http.cors.javadsl
import pekko.http.cors.scaladsl.model.HttpOriginMatcher
import pekko.http.cors.scaladsl.settings.CorsSettings
import pekko.http.scaladsl.model.{ HttpHeader, HttpMethod, HttpResponse, StatusCodes }
import pekko.http.scaladsl.model.HttpMethods._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.server._
import pekko.http.scaladsl.server.directives._

/**
 * Provides directives that implement the CORS mechanism, enabling cross origin requests.
 *
 * @see
 *   [[https://fetch.spec.whatwg.org/#http-cors-protocol Fetch Standard: CORS protocol]]
 * @see
 *   [[https://www.ietf.org/rfc/rfc6454.txt RFC 6454]]
 */
trait CorsDirectives {
  import BasicDirectives._
  import RouteDirectives._

  /**
   * Wraps its inner route with support for the CORS mechanism, enabling cross origin requests.
   *
   * See the [[https://fetch.spec.whatwg.org/#http-cors-protocol CORS protocol in the Fetch Standard]].
   *
   * The settings are loaded from the Actor System configuration.
   */
  def cors(): Directive0 = {
    extractActorSystem.flatMap { system =>
      cors(CorsSettings(system))
    }
  }

  /**
   * Wraps its inner route with support for the CORS mechanism, enabling cross origin requests.
   *
   * See the [[https://fetch.spec.whatwg.org/#http-cors-protocol CORS protocol in the Fetch Standard]].
   *
   * @param settings
   *   the settings used by the CORS filter
   */
  def cors(settings: CorsSettings): Directive0 = {
    import settings._

    // Return the invalid origins, or `Nil` if they are all valid. Every origin has to match, not just one of them:
    // the response echoes back every origin given, so accepting on a single match would echo an origin that was
    // never allowed when a request lists a permitted origin alongside a disallowed one.
    def validateOrigins(origins: Seq[HttpOrigin]): List[CorsRejection.Cause] =
      if (allowedOrigins == HttpOriginMatcher.* || (origins.nonEmpty && origins.forall(allowedOrigins.matches))) {
        Nil
      } else {
        CorsRejection.InvalidOrigin(origins) :: Nil
      }

    // Return the method if invalid, `Nil` otherwise.
    def validateMethod(method: HttpMethod): List[CorsRejection.Cause] =
      if (allowedMethods.contains(method)) {
        Nil
      } else {
        CorsRejection.InvalidMethod(method) :: Nil
      }

    // Return the list of invalid headers, or `Nil` if they are all valid.
    def validateHeaders(headers: Seq[String]): List[CorsRejection.Cause] = {
      val invalidHeaders = headers.filterNot(allowedHeaders.matches)
      if (invalidHeaders.isEmpty) {
        Nil
      } else {
        CorsRejection.InvalidHeaders(invalidHeaders) :: Nil
      }
    }

    // Even wildcard responses depend on Origin being present: generic requests do not receive CORS headers.
    // Preserve existing Vary fields and avoid adding a redundant Origin when Origin or * is already listed.
    val varyByOrigin = mapResponseHeaders { headers =>
      val variesByOrigin = headers.exists { header =>
        header.is("vary") && header.value.split(',').exists { field =>
          val name = field.trim
          name == "*" || name.equalsIgnoreCase("Origin")
        }
      }
      if (variesByOrigin) headers else RawHeader("Vary", "Origin") +: headers
    }

    varyByOrigin & extractRequest.flatMap[Unit] { request =>
      import request._

      (method, header[Origin].map(_.origins.toSeq), header[`Access-Control-Request-Method`].map(_.method)) match {
        case (OPTIONS, Some(_), _) if request.headers.exists(CorsDirectives.isUnparseableRequestField) =>
          // Case 0: pre-flight CORS request with a field that cannot be validated

          reject(CorsRejection(CorsRejection.Malformed))

        case (OPTIONS, Some(origins), Some(requestMethod)) if origins.lengthCompare(1) <= 0 =>
          // Case 1: pre-flight CORS request

          val headers = header[`Access-Control-Request-Headers`].map(_.headers.toSeq).getOrElse(Seq.empty)

          validateOrigins(origins) ::: validateMethod(requestMethod) ::: validateHeaders(headers) match {
            case Nil    => complete(HttpResponse(StatusCodes.OK, preflightResponseHeaders(origins, headers)))
            case causes => reject(causes.map(CorsRejection(_)): _*)
          }

        case (_, Some(origins), None) =>
          // Case 2: simple/actual CORS request

          validateOrigins(origins) match {
            case Nil =>
              mapResponseHeaders { oldHeaders =>
                actualResponseHeaders(origins) ++ oldHeaders.filterNot(h => CorsDirectives.headersToClean.exists(h.is))
              }
            case causes =>
              reject(causes.map(CorsRejection(_)): _*)
          }

        case _ if allowGenericHttpRequests =>
          // Case 3a: not a valid CORS request, but allowed

          pass

        case _ =>
          // Case 3b: not a valid CORS request, forbidden

          reject(CorsRejection(CorsRejection.Malformed))
      }
    }
  }
}

object CorsDirectives extends CorsDirectives {
  import RouteDirectives._

  private val headersToClean: List[String] = List(
    `Access-Control-Allow-Origin`,
    `Access-Control-Expose-Headers`,
    `Access-Control-Allow-Credentials`,
    `Access-Control-Allow-Methods`,
    `Access-Control-Allow-Headers`,
    `Access-Control-Max-Age`).map(_.lowercaseName)

  // A modeled header with a value that cannot be parsed reaches the route as a `RawHeader`.
  private def isUnparseableRequestField(header: HttpHeader): Boolean =
    header.isInstanceOf[RawHeader] &&
    (header.is(`Access-Control-Request-Method`.lowercaseName) ||
    header.is(`Access-Control-Request-Headers`.lowercaseName))

  def corsRejectionHandler: RejectionHandler =
    RejectionHandler
      .newBuilder()
      .handleAll[javadsl.CorsRejection] { rejections =>
        val causes = rejections.map(_.cause.description).mkString(", ")
        complete((StatusCodes.BadRequest, s"CORS: $causes"))
      }
      .result()
}
