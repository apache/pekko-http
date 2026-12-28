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
package directives

import scala.concurrent.Future
import scala.reflect.ClassTag
import scala.util.Success

import org.apache.pekko
import pekko.http.impl.model.parser.CharacterClasses
import pekko.http.impl.util._
import pekko.http.scaladsl.model.HttpRequest
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.server.AuthenticationFailedRejection.{ CredentialsMissing, CredentialsRejected }
import pekko.http.scaladsl.util.FastFuture
import pekko.http.scaladsl.util.FastFuture._

/**
 * Provides directives for securing an inner route using the standard Http authentication headers `WWW-Authenticate`
 * and `Authorization`. The supported schemes include HTTP Basic authentication (RFC 7617)
 * and OAuth 2.0 bearer token authentication (RFC 6750).
 *
 * See: <a href="https://www.rfc-editor.org/rfc/rfc7617.html">RFC 7617</a>.
 * See: <a href="https://www.rfc-editor.org/rfc/rfc6750.html">RFC 6750</a>.
 *
 * @groupname security Security directives
 * @groupprio security 220
 */
trait SecurityDirectives {
  import BasicDirectives._
  import FutureDirectives._
  import HeaderDirectives._
  import RouteDirectives._

  // #authentication-result
  /**
   * The result of an HTTP authentication attempt is either the user object or
   * an HttpChallenge to present to the browser.
   *
   * @group security
   */
  type AuthenticationResult[+T] = Either[HttpChallenge, T]
  // #authentication-result

  // #authenticator
  /**
   * @group security
   */
  type Authenticator[T] = Credentials => Option[T]
  // #authenticator
  // #async-authenticator
  /**
   * @group security
   */
  type AsyncAuthenticator[T] = Credentials => Future[Option[T]]
  // #async-authenticator
  // #authenticator-pf
  /**
   * @group security
   */
  type AuthenticatorPF[T] = PartialFunction[Credentials, T]
  // #authenticator-pf
  // #async-authenticator-pf
  /**
   * @group security
   */
  type AsyncAuthenticatorPF[T] = PartialFunction[Credentials, Future[T]]
  // #async-authenticator-pf

  /**
   * Extracts the potentially present `HttpCredentials` provided with the request's `Authorization` header.
   *
   * @group security
   */
  def extractCredentials: Directive1[Option[HttpCredentials]] =
    optionalHeaderValueByType(Authorization).map(_.map(_.credentials))

  /**
   * Wraps the inner route with Http Basic authentication support using a given `Authenticator[T]`.
   * The given authenticator determines whether the credentials in the request are valid
   * and, if so, which user object to supply to the inner route.
   *
   * @group security
   */
  def authenticateBasic[T](realm: String, authenticator: Authenticator[T]): AuthenticationDirective[T] =
    authenticateBasicAsync(realm, cred => FastFuture.successful(authenticator(cred)))

  /**
   * Wraps the inner route with Http Basic authentication support.
   * The given authenticator determines whether the credentials in the request are valid
   * and, if so, which user object to supply to the inner route.
   *
   * @group security
   */
  def authenticateBasicAsync[T](realm: String, authenticator: AsyncAuthenticator[T]): AuthenticationDirective[T] =
    extractExecutionContext.flatMap { implicit ec =>
      authenticateOrRejectWithChallenge[BasicHttpCredentials, T] { cred =>
        authenticator(Credentials(cred)).fast.map {
          case Some(t) => AuthenticationResult.success(t)
          case None    => AuthenticationResult.failWithChallenge(HttpChallenges.basic(realm))
        }
      }
    }

  /**
   * A directive that wraps the inner route with Http Basic authentication support.
   * The given authenticator determines whether the credentials in the request are valid
   * and, if so, which user object to supply to the inner route.
   *
   * @group security
   */
  def authenticateBasicPF[T](realm: String, authenticator: AuthenticatorPF[T]): AuthenticationDirective[T] =
    authenticateBasic(realm, authenticator.lift)

  /**
   * A directive that wraps the inner route with Http Basic authentication support.
   * The given authenticator determines whether the credentials in the request are valid
   * and, if so, which user object to supply to the inner route.
   *
   * @group security
   */
  def authenticateBasicPFAsync[T](realm: String, authenticator: AsyncAuthenticatorPF[T]): AuthenticationDirective[T] =
    extractExecutionContext.flatMap { implicit ec =>
      authenticateBasicAsync(realm,
        credentials =>
          if (authenticator.isDefinedAt(credentials)) authenticator(credentials).fast.map(Some(_))
          else FastFuture.successful(None))
    }

  /**
   * A directive that wraps the inner route with OAuth2 Bearer Token authentication support.
   * The given authenticator determines whether the credentials in the request are valid
   * and, if so, which user object to supply to the inner route.
   *
   * If no `Authorization: Bearer &lt;token&gt;` header is present, this directive falls back to
   * extracting the token from the `access_token` query parameter. Per RFC 6750 Section 2.3,
   * bearer tokens transmitted via query parameters may be leaked in server logs, browser history,
   * HTTP Referer headers, and proxy logs. For browser-facing APIs, prefer requiring the
   * `Authorization` header.
   *
   * @group security
   */
  def authenticateOAuth2[T](realm: String, authenticator: Authenticator[T]): AuthenticationDirective[T] =
    authenticateOAuth2Async(realm, cred => FastFuture.successful(authenticator(cred)))

  /**
   * A directive that wraps the inner route with OAuth2 Bearer Token authentication support.
   * The given authenticator determines whether the credentials in the request are valid
   * and, if so, which user object to supply to the inner route.
   *
   * If no `Authorization: Bearer &lt;token&gt;` header is present, this directive falls back to
   * extracting the token from the `access_token` query parameter. Per RFC 6750 Section 2.3,
   * bearer tokens transmitted via query parameters may be leaked in server logs, browser history,
   * HTTP Referer headers, and proxy logs. For browser-facing APIs, prefer requiring the
   * `Authorization` header.
   *
   * @group security
   */
  def authenticateOAuth2Async[T](realm: String, authenticator: AsyncAuthenticator[T]): AuthenticationDirective[T] =
    extractExecutionContext.flatMap { implicit ec =>
      def extractAccessTokenParameterAsBearerToken = {
        import pekko.http.scaladsl.server.Directives._
        parameter("access_token".optional).map(_.map(OAuth2BearerToken.apply))
      }
      val extractCreds: Directive1[Option[OAuth2BearerToken]] =
        extractCredentials.flatMap {
          case Some(c: OAuth2BearerToken) => provide(Some(c))
          case _                          => extractAccessTokenParameterAsBearerToken
        }

      extractCredentialsAndAuthenticateOrRejectWithChallenge[OAuth2BearerToken, T](extractCreds,
        { cred =>
          authenticator(Credentials(cred)).fast.map {
            case Some(t) => AuthenticationResult.success(t)
            case None    => AuthenticationResult.failWithChallenge(HttpChallenges.oAuth2(realm))
          }
        })
    }

  /**
   * A directive that wraps the inner route with OAuth2 Bearer Token authentication support.
   * The given authenticator determines whether the credentials in the request are valid
   * and, if so, which user object to supply to the inner route.
   *
   * Falls back to extracting the token from the `access_token` query parameter if no
   * `Authorization` header is present. See [[authenticateOAuth2]] for security considerations.
   *
   * @group security
   */
  def authenticateOAuth2PF[T](realm: String, authenticator: AuthenticatorPF[T]): AuthenticationDirective[T] =
    authenticateOAuth2(realm, authenticator.lift)

  /**
   * A directive that wraps the inner route with OAuth2 Bearer Token authentication support.
   * The given authenticator determines whether the credentials in the request are valid
   * and, if so, which user object to supply to the inner route.
   *
   * Falls back to extracting the token from the `access_token` query parameter if no
   * `Authorization` header is present. See [[authenticateOAuth2]] for security considerations.
   *
   * @group security
   */
  def authenticateOAuth2PFAsync[T](realm: String, authenticator: AsyncAuthenticatorPF[T]): AuthenticationDirective[T] =
    extractExecutionContext.flatMap { implicit ec =>
      authenticateOAuth2Async(realm,
        credentials =>
          if (authenticator.isDefinedAt(credentials)) authenticator(credentials).fast.map(Some(_))
          else FastFuture.successful(None))
    }

  /**
   * Lifts an authenticator function into a directive. The authenticator function gets passed in credentials from the
   * `Authorization` header of the request. If the function returns `Right(user)` the user object is provided
   * to the inner route. If the function returns `Left(challenge)` the request is rejected with an
   * [[AuthenticationFailedRejection]] that contains this challenge to be added to the response.
   *
   * You can supply a directive to extract the credentials (to support alternative ways of providing credentials).
   *
   * @group security
   */
  private def extractCredentialsAndAuthenticateOrRejectWithChallenge[C <: HttpCredentials, T](
      extractCredentials: Directive1[Option[C]],
      authenticator: Option[C] => Future[AuthenticationResult[T]]): AuthenticationDirective[T] =
    extractCredentials.flatMap { cred =>
      onSuccess(authenticator(cred)).flatMap {
        case Right(user)     => provide(user)
        case Left(challenge) =>
          if (cred.isDefined) reject(AuthenticationFailedRejection(CredentialsRejected, challenge)): Directive1[T]
          else
            extractRequest.flatMap { request =>
              val cause =
                if (hasUnusableCredentials(request, challenge.scheme)) CredentialsRejected else CredentialsMissing
              reject(AuthenticationFailedRejection(cause, challenge)): Directive1[T]
            }
      }
    }

  /**
   * Whether credentials for the given scheme were supplied, although no usable ones could be extracted. This looks
   * at the same header as `extractCredentials`. Only if there is none, it looks at `Authorization` headers that could
   * not be parsed: those name the scheme, or do not start with a scheme name. A header with another scheme is left to
   * a directive for that scheme.
   */
  private def hasUnusableCredentials(request: HttpRequest, scheme: String): Boolean =
    request.header[Authorization] match {
      case Some(Authorization(credentials)) => credentials.scheme.equalsIgnoreCase(scheme)
      case None                             =>
        request.headers.exists { header =>
          header.is("authorization") && {
            val received = header.value.trim.takeWhile(c => c != ' ' && c != '\t')
            received.isEmpty || received.equalsIgnoreCase(scheme) || !CharacterClasses.tchar.matchesAll(received)
          }
        }
    }

  /**
   * Lifts an authenticator function into a directive. The authenticator function gets passed in credentials from the
   * `Authorization` header of the request. If the function returns `Right(user)` the user object is provided
   * to the inner route. If the function returns `Left(challenge)` the request is rejected with an
   * [[AuthenticationFailedRejection]] that contains this challenge to be added to the response.
   *
   * An `Authorization` header that could not be parsed is passed to the function as `None`. The cause of a
   * resulting rejection is then `CredentialsMissing` if the header names another scheme than the challenge, and
   * `CredentialsRejected` otherwise.
   *
   * @group security
   */
  def authenticateOrRejectWithChallenge[T](
      authenticator: Option[HttpCredentials] => Future[AuthenticationResult[T]]): AuthenticationDirective[T] =
    extractCredentialsAndAuthenticateOrRejectWithChallenge(extractCredentials, authenticator)

  /**
   * Lifts an authenticator function into a directive. Same as `authenticateOrRejectWithChallenge`
   * but only applies the authenticator function with a certain type of credentials.
   *
   * Credentials of another type, and an `Authorization` header that could not be parsed, are passed to the function
   * as `None`. The cause of a resulting rejection is then `CredentialsMissing` if the header names another scheme
   * than the challenge, and `CredentialsRejected` otherwise.
   *
   * @group security
   */
  def authenticateOrRejectWithChallenge[C <: HttpCredentials: ClassTag, T](
      authenticator: Option[C] => Future[AuthenticationResult[T]]): AuthenticationDirective[T] =
    extractCredentialsAndAuthenticateOrRejectWithChallenge(extractCredentials.map(_.collect { case c: C => c }),
      authenticator)

  /**
   * Applies the given authorization check to the request.
   * If the check fails the route is rejected with an [[AuthorizationFailedRejection]].
   *
   * @group security
   */
  def authorize(check: => Boolean): Directive0 = authorize(_ => check)

  /**
   * Applies the given authorization check to the request.
   * If the check fails the route is rejected with an [[AuthorizationFailedRejection]].
   *
   * @group security
   */
  def authorize(check: RequestContext => Boolean): Directive0 =
    authorizeAsync(ctx => Future.successful(check(ctx)))

  /**
   * Asynchronous version of `authorize`.
   * If the `Future` fails or is completed with `false`
   * authorization fails and the route is rejected with an [[AuthorizationFailedRejection]].
   *
   * @group security
   */
  def authorizeAsync(check: => Future[Boolean]): Directive0 =
    authorizeAsync(ctx => check)

  /**
   * Asynchronous version of `authorize`.
   * If the `Future` fails or is completed with `false`
   * authorization fails and the route is rejected with an [[AuthorizationFailedRejection]].
   *
   * @group security
   */
  def authorizeAsync(check: RequestContext => Future[Boolean]): Directive0 =
    extract(check).flatMap[Unit] { fa =>
      onComplete(fa).flatMap {
        case Success(true) => pass
        case _             => reject(AuthorizationFailedRejection)
      }
    }
}

object SecurityDirectives extends SecurityDirectives

/**
 * Represents authentication credentials supplied with a request. Credentials can either be
 * [[Credentials.Missing]] or can be [[Credentials.Provided]] in which case an identifier is
 * supplied and a function to check the known secret against the provided one in a secure fashion.
 */
sealed trait Credentials
object Credentials {
  case object Missing extends Credentials
  abstract case class Provided(identifier: String) extends Credentials {

    /**
     * First applies the passed in `hasher` function to the received secret part of the Credentials
     * and then safely compares the passed in `secret` with the hashed received secret.
     * This method can be used if the secret is not stored in plain text.
     * Use of this method instead of manual String equality testing is recommended in order to guard against timing attacks.
     *
     * See also `org.apache.pekko.http.impl.util.EnhancedString#secure_==`, for more information.
     */
    def verify(secret: String, hasher: String => String): Boolean

    /**
     * Safely compares the passed in `secret` with the received secret part of the Credentials.
     * Use of this method instead of manual String equality testing is recommended in order to guard against timing attacks.
     *
     * See also `org.apache.pekko.http.impl.util.EnhancedString#secure_==`, for more information.
     */
    def verify(secret: String): Boolean = verify(secret, x => x)

    /**
     * Compares with custom 'verifier' the received secret part of the Credentials.
     * Use of this method only if custom String equality testing is required, not recommended.
     */
    def provideVerify(verifier: String => Boolean): Boolean

    /**
     * Compares with custom 'verifier' and the passed secret with the received secret part of the Credentials.
     * Use of this method only if custom String equality testing is required, not recommended.
     */
    def provideVerify(secret: String, verifier: (String, String) => Boolean): Boolean =
      provideVerify(verifier.curried(secret))
  }

  def apply(cred: Option[HttpCredentials]): Credentials = {
    cred match {
      case Some(BasicHttpCredentials(username, receivedSecret)) =>
        new Credentials.Provided(username) {
          def verify(secret: String, hasher: String => String): Boolean = secret.secure_==(hasher(receivedSecret))
          def provideVerify(verifier: String => Boolean): Boolean = verifier(receivedSecret)
        }
      case Some(OAuth2BearerToken(token)) =>
        new Credentials.Provided(token) {
          def verify(secret: String, hasher: String => String): Boolean = secret.secure_==(hasher(token))
          def provideVerify(verifier: String => Boolean): Boolean = verifier(token)
        }
      case Some(c) =>
        throw new UnsupportedOperationException(s"Credentials does not support scheme '${c.scheme}'.")
      case None => Credentials.Missing
    }
  }
}

import SecurityDirectives._

object AuthenticationResult {
  def success[T](user: T): AuthenticationResult[T] = Right(user)
  def failWithChallenge(challenge: HttpChallenge): AuthenticationResult[Nothing] = Left(challenge)
}

trait AuthenticationDirective[T] extends Directive1[T] {
  import BasicDirectives._
  import RouteDirectives._

  /**
   * Returns a copy of this [[AuthenticationDirective]] that will provide `Some(user)` if credentials
   * were supplied and otherwise `None`.
   *
   * A request without an `Authorization` header, or with credentials of another scheme, counts as a request
   * without credentials. A request whose `Authorization` header names the scheme of this directive without usable
   * credentials, or does not start with a scheme name, is rejected like a request with wrong credentials.
   */
  def optional: Directive1[Option[T]] =
    this.map(Some(_): Option[T]).recover { rejections =>
      // With alternatives (`a | b`) every one of them adds its rejections. The request had credentials if any
      // of the alternatives rejected them, not only the first one.
      val credentialsRejected = rejections.exists {
        case AuthenticationFailedRejection(CredentialsRejected, _) => true
        case _                                                     => false
      }
      rejections match {
        case AuthenticationFailedRejection(CredentialsMissing, _) +: _ if !credentialsRejected => provide(None)
        case _                                                                                 => reject(rejections: _*)
      }
    }

  /**
   * Returns a copy of this [[AuthenticationDirective]] that uses the given object as the
   * anonymous user which will be used if no credentials were supplied in the request.
   */
  def withAnonymousUser(anonymous: T): Directive1[T] = optional.map(_.getOrElse(anonymous))
}
object AuthenticationDirective {
  implicit def apply[T](other: Directive1[T]): AuthenticationDirective[T] =
    new AuthenticationDirective[T] { def tapply(inner: Tuple1[T] => Route) = other.tapply(inner) }
}
