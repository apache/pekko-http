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

package org.apache.pekko.http.scaladsl.server

import scala.annotation.tailrec
import scala.collection.immutable
import scala.reflect.ClassTag

import org.apache.pekko
import pekko.http.impl.engine.ws.Handshake
import pekko.http.scaladsl.marshalling.ToResponseMarshallable
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.StatusCodes._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.server.AuthenticationFailedRejection._
import pekko.http.scaladsl.server.directives.BasicDirectives

trait RejectionHandler extends (Seq[Rejection] => Option[Route]) { self =>
  import RejectionHandler._

  /** Map any HTTP response which was returned by this RejectionHandler to a different one before rendering it. */
  def mapRejectionResponse(map: HttpResponse => HttpResponse): RejectionHandler = {
    this match {
      case a: BuiltRejectionHandler =>
        new BuiltRejectionHandler(
          a.cases.map { handler => handler.mapResponse(map) },
          a.notFound.map { route => BasicDirectives.mapResponse(map)(route) },
          isDefault = false)

      case other =>
        throw new IllegalArgumentException("Can only mapRejectionResponse on BuiltRejectionHandler " +
          s"(e.g. obtained by calling `.result()` on the `RejectionHandler` builder). Type was: ${other.getClass}")
    }
  }

  /**
   * Creates a new [[RejectionHandler]] which uses the given one as fallback for this one.
   */
  def withFallback(that: RejectionHandler): RejectionHandler =
    (this, that) match {
      case (a: BuiltRejectionHandler, _) if a.isDefault         => this // the default handler already handles everything
      case (a: BuiltRejectionHandler, b: BuiltRejectionHandler) =>
        new BuiltRejectionHandler(a.cases ++ b.cases, a.notFound.orElse(b.notFound), b.isDefault)
      case _ => new RejectionHandler {
          def apply(rejections: Seq[Rejection]): Option[Route] =
            self(rejections).orElse(that(rejections))
        }
    }

  /**
   * "Seals" this handler by attaching a default handler as fallback if necessary.
   */
  def seal: RejectionHandler =
    this match {
      case x: BuiltRejectionHandler if x.isDefault => x
      case _                                       => withFallback(default)
    }
}

object RejectionHandler {

  /**
   * Creates a new [[RejectionHandler]] builder.
   */
  def newBuilder(): Builder = new Builder(isDefault = false)

  final class Builder private[RejectionHandler] (isDefault: Boolean) {
    private val cases = new immutable.VectorBuilder[Handler]
    private var notFound: Option[Route] = None

    /**
     * Handles a single [[Rejection]] with the given partial function.
     */
    def handle(pf: PartialFunction[Rejection, Route]): this.type = {
      cases += CaseHandler(pf)
      this
    }

    /**
     * Handles several Rejections of the same type at the same time.
     * The seq passed to the given function is guaranteed to be non-empty.
     */
    def handleAll[T <: Rejection](f: Seq[T] => Route)(implicit ct: ClassTag[T]): this.type = {
      val runtimeClass = ct.runtimeClass
      cases += TypeHandler[T](runtimeClass, f)
      this
    }

    /**
     * Handles the special "not found" case using the given [[Route]].
     */
    def handleNotFound(route: Route): this.type = {
      notFound = Some(route)
      this
    }

    /**
     * Convenience method for handling rejections created by the onCompleteWithBreaker directive.
     * Signals that the request was rejected because the supplied circuit breaker is open and requests are failing fast.
     *
     * Use to customise the error response being written instead of the default `ServiceUnavailable` response.
     */
    def handleCircuitBreakerOpenRejection(handler: CircuitBreakerOpenRejection => Route): this.type =
      handle { case r: CircuitBreakerOpenRejection => handler(r) }

    def result(): RejectionHandler =
      new BuiltRejectionHandler(cases.result(), notFound, isDefault)
  }

  private sealed abstract class Handler {
    def mapResponse(map: HttpResponse => HttpResponse): Handler
  }
  private final case class CaseHandler(pf: PartialFunction[Rejection, Route]) extends Handler {
    override def mapResponse(map: HttpResponse => HttpResponse): CaseHandler = {
      copy(pf.andThen(route => BasicDirectives.mapResponse(map)(route)))
    }
  }
  private final case class TypeHandler[T <: Rejection](
      runtimeClass: Class[?], f: Seq[T] => Route) extends Handler with PartialFunction[Rejection, T] {
    def isDefinedAt(rejection: Rejection): Boolean = runtimeClass.isInstance(rejection)
    def apply(rejection: Rejection): T = rejection.asInstanceOf[T]

    override def mapResponse(map: HttpResponse => HttpResponse): TypeHandler[T] = {
      copy(f = f.andThen(route => BasicDirectives.mapResponse(map)(route)))
    }
  }

  private class BuiltRejectionHandler(
      val cases: Vector[Handler],
      val notFound: Option[Route],
      val isDefault: Boolean) extends RejectionHandler {
    def apply(rejections: Seq[Rejection]): Option[Route] =
      if (rejections.nonEmpty) {
        @tailrec def rec(ix: Int): Option[Route] =
          if (ix < cases.length) {
            cases(ix) match {
              case CaseHandler(pf) =>
                val route = rejections.collectFirst(pf)
                if (route.isEmpty) rec(ix + 1) else route
              case x @ TypeHandler(_, f) =>
                val rejs = rejections.collect(x)
                if (rejs.isEmpty) rec(ix + 1) else Some(f(rejs))
            }
          } else None
        rec(0)
      } else notFound
  }

  import Directives._

  // Accept-Patch lists media types, so media ranges such as `application/*` are left out.
  private def acceptPatch(rejections: Seq[UnsupportedRequestContentTypeRejection]): List[HttpHeader] = {
    val mediaTypes = rejections.flatMap(_.supported).collect {
      case ContentTypeRange(MediaRange.One(mediaType: MediaType.WithOpenCharset, _),
            HttpCharsetRange.One(charset, _)) =>
        mediaType.withParams(mediaType.params.updated("charset", charset.value))
      case ContentTypeRange(MediaRange.One(mediaType, _), _) => mediaType
    }.distinct
    if (mediaTypes.isEmpty) Nil else List(`Accept-Patch`(mediaTypes))
  }

  private def rejectRequestEntityAndComplete(m: => ToResponseMarshallable) = {
    extractRequest { request =>
      extractMaterializer { implicit mat =>
        request.discardEntityBytes()
        complete(m)
      }
    }
  }

  // On the default rejection path only, recognize an ordinary version offer from the modeled headers.
  // The normal WebSocket upgrade validation and all application route selection stay unchanged.
  private def shouldAdvertiseWebSocketVersion(request: HttpRequest): Boolean =
    request.method == HttpMethods.GET &&
    request.protocol == HttpProtocols.`HTTP/1.1` &&
    request.entity.isKnownEmpty &&
    request.headers.exists {
      case upgrade: Upgrade => upgrade.hasWebSocket
      case _                => false
    } &&
    request.header[Connection].exists(_.hasUpgrade) &&
    request.header[Host].exists(!_.isEmpty) &&
    (request.headers.filter(_.is(`Sec-WebSocket-Version`.lowercaseName)) match {
      // RFC 6455 sections 4.3 and 11.3.5: clients offer one version; servers can advertise several.
      case Seq(version: `Sec-WebSocket-Version`)
          if version.versions.size == 1 && !version.hasVersion(Handshake.CurrentWebSocketVersion) =>
        request.headers.filter(_.is(`Sec-WebSocket-Key`.lowercaseName)) match {
          case Seq(key: `Sec-WebSocket-Key`) => key.isValid
          case _                             => false
        }
      case _ => false
    })

  /**
   * Default [[RejectionHandler]] instance.
   */
  final val default =
    new Builder(isDefault = true)
      .handleAll[SchemeRejection] { rejections =>
        val schemes = rejections.map(_.supported).mkString(", ")
        rejectRequestEntityAndComplete((BadRequest, "Uri scheme not allowed, supported schemes: " + schemes))
      }
      .handleAll[MethodRejection] { rejections => ctx =>
        {
          val methods = rejections.map(_.supported)
          // RFC 9110 section 15.5.6: the default 405 advertises methods the resource can serve.
          val allowedMethods = ctx match {
            case impl: RequestContextImpl
                if impl.transparentHeadRequests && methods.contains(HttpMethods.GET) &&
                !methods.exists(_.name == HttpMethods.HEAD.name) =>
              methods :+ HttpMethods.HEAD
            case _ => methods
          }
          rejectRequestEntityAndComplete((MethodNotAllowed, List(Allow(allowedMethods)),
            "HTTP method not allowed, supported methods: " + allowedMethods.iterator.map(_.name).mkString(", ")))(ctx)
        }
      }
      .handle {
        case AuthorizationFailedRejection =>
          rejectRequestEntityAndComplete((Forbidden,
            "The supplied authentication is not authorized to access this resource"))
      }
      .handle {
        case MalformedFormFieldRejection(name, msg, _) =>
          rejectRequestEntityAndComplete((BadRequest, "The form field '" + name + "' was malformed:\n" + msg))
      }
      .handle {
        case MalformedHeaderRejection(headerName, msg, _) =>
          rejectRequestEntityAndComplete((BadRequest, s"The value of HTTP header '$headerName' was malformed:\n" + msg))
      }
      .handle {
        case MalformedQueryParamRejection(name, msg, _) =>
          rejectRequestEntityAndComplete((BadRequest, "The query parameter '" + name + "' was malformed:\n" + msg))
      }
      .handle {
        case MalformedRequestContentRejection(msg, throwable) => {
          val rejectionMessage = "The request content was malformed:\n" + msg
          throwable match {
            case _: EntityStreamSizeException => rejectRequestEntityAndComplete((ContentTooLarge, rejectionMessage))
            case _                            => rejectRequestEntityAndComplete((BadRequest, rejectionMessage))
          }
        }
      }
      .handle {
        case MissingCookieRejection(cookieName) =>
          rejectRequestEntityAndComplete((BadRequest, "Request is missing required cookie '" + cookieName + '\''))
      }
      .handle {
        case MissingFormFieldRejection(fieldName) =>
          rejectRequestEntityAndComplete((BadRequest, "Request is missing required form field '" + fieldName + '\''))
      }
      .handle {
        case MissingHeaderRejection(headerName) =>
          rejectRequestEntityAndComplete((BadRequest, "Request is missing required HTTP header '" + headerName + '\''))
      }
      .handle {
        case MissingAttributeRejection(_) =>
          rejectRequestEntityAndComplete((InternalServerError, InternalServerError.defaultMessage))
      }
      .handle {
        case InvalidOriginRejection(allowedOrigins) =>
          rejectRequestEntityAndComplete((Forbidden,
            s"Allowed `Origin` header values: ${allowedOrigins.mkString(", ")}"))
      }
      .handle {
        case MissingQueryParamRejection(paramName) =>
          rejectRequestEntityAndComplete((NotFound, "Request is missing required query parameter '" + paramName + '\''))
      }
      .handle {
        case InvalidRequiredValueForQueryParamRejection(paramName, requiredValue, _) =>
          rejectRequestEntityAndComplete((NotFound,
            s"Request is missing required value '$requiredValue' for query parameter '$paramName'"))
      }
      .handle {
        case RequestEntityExpectedRejection =>
          rejectRequestEntityAndComplete((BadRequest, "Request entity expected but not supplied"))
      }
      .handle {
        case TooManyRangesRejection(_) =>
          rejectRequestEntityAndComplete((RangeNotSatisfiable, "Request contains too many ranges"))
      }
      .handle {
        case CircuitBreakerOpenRejection(_) =>
          rejectRequestEntityAndComplete(ServiceUnavailable)
      }
      .handle {
        case UnsatisfiableRangeRejection(unsatisfiableRanges, actualEntityLength) =>
          // An unsatisfied byte Content-Range requires the complete length of the selected representation.
          val contentRangeHeaders =
            if (actualEntityLength >= 0) List(`Content-Range`(ContentRange.Unsatisfiable(actualEntityLength)))
            else Nil
          rejectRequestEntityAndComplete((RangeNotSatisfiable,
            contentRangeHeaders,
            unsatisfiableRanges.mkString("None of the following requested Ranges were satisfiable:\n", "\n", "")))
      }
      .handleAll[AuthenticationFailedRejection] { rejections =>
        val rejectionMessage = rejections.head.cause match {
          case CredentialsMissing  => "The resource requires authentication, which was not supplied with the request"
          case CredentialsRejected => "The supplied authentication is invalid"
        }
        // Multiple challenges per WWW-Authenticate header are allowed per spec,
        // however, it seems many browsers will ignore all challenges but the first.
        // Therefore, multiple WWW-Authenticate headers are rendered, instead.
        //
        // See https://code.google.com/p/chromium/issues/detail?id=103220
        // and https://bugzilla.mozilla.org/show_bug.cgi?id=669675
        val authenticateHeaders = rejections.map(r => `WWW-Authenticate`(r.challenge))
        rejectRequestEntityAndComplete((Unauthorized, authenticateHeaders, rejectionMessage))
      }
      .handleAll[UnacceptedResponseContentTypeRejection] { rejections =>
        val supported = rejections.flatMap(_.supported)
        val msg =
          supported.map(_.format).mkString("Resource representation is only available with these types:\n", "\n", "")
        rejectRequestEntityAndComplete((NotAcceptable, msg))
      }
      .handleAll[UnacceptedResponseEncodingRejection] { rejections =>
        val supported = rejections.flatMap(_.supported)
        rejectRequestEntityAndComplete((NotAcceptable,
          "Resource representation is only available with these Content-Encodings:\n" +
          supported.map(_.value).mkString("\n")))
      }
      .handleAll[UnsupportedRequestContentTypeRejection] { rejections =>
        val unsupported = rejections.find(_.contentType.isDefined).flatMap(_.contentType).fold("")(" [" + _ + "]")
        val supported = rejections.flatMap(_.supported).mkString(" or ")
        val expected =
          if (supported.isEmpty) ""
          else " Expected:\n" + supported

        extractMethod { method =>
          // RFC 5789, Section 2.2: a 415 response to PATCH should list the supported patch formats in Accept-Patch.
          val headers = if (method == HttpMethods.PATCH) acceptPatch(rejections) else Nil
          rejectRequestEntityAndComplete((UnsupportedMediaType, headers,
            s"The request's Content-Type$unsupported is not supported.$expected"))
        }
      }
      .handleAll[UnsupportedRequestEncodingRejection] { rejections =>
        val supported = rejections.map(_.supported)
        // RFC 9110, Section 12.5.3: advertise only the codings reported by the surviving rejections.
        // A literal "*" is not representable here: in Accept-Encoding it means any other coding.
        val advertised = supported.filterNot(_.value == "*").distinctBy(_.value.map { c =>
          if (c >= 'A' && c <= 'Z') (c + ('a' - 'A')).toChar else c
        }).map(encoding => HttpEncodingRange(encoding))
        val headers =
          if (advertised.isEmpty) Nil
          else {
            // Unencoded request content would otherwise be implicitly accepted.
            val ranges =
              if (advertised.exists(_.matches(HttpEncodings.identity))) advertised
              else advertised :+ HttpEncodings.identity.withQValue(0f)
            List(`Accept-Encoding`(ranges))
          }
        rejectRequestEntityAndComplete((UnsupportedMediaType, headers,
          "The request's Content-Encoding is not supported. Expected:\n" + supported.map(_.value).mkString(" or ")))
      }
      .handle { case ExpectedWebSocketRequestRejection =>
        extractRequest { request =>
          // RFC 6455 sections 4.2.2 and 4.4: advertise supported versions for an unsupported offer.
          val headers = if (shouldAdvertiseWebSocketVersion(request)) List(Handshake.SecWebSocketVersionHeader) else Nil
          rejectRequestEntityAndComplete((BadRequest, headers, "Expected WebSocket Upgrade request"))
        }
      }
      .handleAll[UnsupportedWebSocketSubprotocolRejection] { rejections =>
        val supported = rejections.map(_.supportedProtocol)
        rejectRequestEntityAndComplete(HttpResponse(
          BadRequest,
          entity =
            s"None of the websocket subprotocols offered in the request are supported. Supported are ${supported.map(
                "'" + _ + "'").mkString(",")}.",
          headers = `Sec-WebSocket-Protocol`(supported) :: Nil))
      }
      .handle { case ValidationRejection(msg, _) => rejectRequestEntityAndComplete((BadRequest, msg)) }
      .handle { case x => sys.error("Unhandled rejection: " + x) }
      .handleNotFound { rejectRequestEntityAndComplete((NotFound, "The requested resource could not be found.")) }
      .result()

  /**
   * Filters out all TransformationRejections from the given sequence and applies them (in order) to the
   * remaining rejections.
   */
  def applyTransformations(rejections: Seq[Rejection]): Seq[Rejection] = {
    val (transformations, rest) = rejections.partition(_.isInstanceOf[TransformationRejection])
    transformations.asInstanceOf[Seq[TransformationRejection]].foldLeft(rest.distinct) {
      case (remaining, transformation) => transformation.transform(remaining)
    }
  }
}
