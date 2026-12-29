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

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.http.impl.engine.parsing.HttpMessageParser.StateResult
import pekko.http.impl.engine.parsing.ParserOutput.{ NeedMoreData, RemainingBytes, ResponseStart }
import pekko.http.impl.engine.parsing.{ HttpHeaderParser, HttpResponseParser, ParserOutput }
import pekko.http.impl.util.ByteStringRendering
import pekko.http.impl.util.Rendering.CrLf
import pekko.http.scaladsl.model.headers.{ HttpCredentials, `Proxy-Authorization` }
import pekko.http.scaladsl.model.{ HttpMethods, HttpProtocol, HttpProtocols, StatusCode, StatusCodes, Uri }
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.stream.scaladsl.BidiFlow
import pekko.stream.stage._
import pekko.stream.{ Attributes, BidiShape, Inlet, Outlet }
import pekko.util.ByteString

/** INTERNAL API */
@InternalApi
private[http] object HttpsProxyGraphStage {
  sealed trait State
  // Entry state
  case object Starting extends State

  // State after CONNECT messages has been sent to Proxy and before Proxy responded back
  case object Connecting extends State

  // State after Proxy responded  back
  case object Connected extends State

  def apply(targetHostName: String, targetPort: Int, settings: ClientConnectionSettings,
      proxyAuth: Option[HttpCredentials]): BidiFlow[ByteString, ByteString, ByteString, ByteString, NotUsed] =
    BidiFlow.fromGraph(new HttpsProxyGraphStage(targetHostName, targetPort, settings, proxyAuth))
}

/** INTERNAL API */
@InternalApi
private final class HttpsProxyGraphStage(
    targetHostName: String, targetPort: Int,
    settings: ClientConnectionSettings,
    proxyAuthorization: Option[HttpCredentials])
    extends GraphStage[BidiShape[ByteString, ByteString, ByteString, ByteString]] {

  import HttpsProxyGraphStage._

  val bytesIn: Inlet[ByteString] = Inlet("OutgoingTCP.in")
  val bytesOut: Outlet[ByteString] = Outlet("OutgoingTCP.out")

  val sslIn: Inlet[ByteString] = Inlet("OutgoingSSL.in")
  val sslOut: Outlet[ByteString] = Outlet("OutgoingSSL.out")

  override def shape: BidiShape[ByteString, ByteString, ByteString, ByteString] =
    BidiShape.apply(sslIn, bytesOut, bytesIn, sslOut)

  // The host name is rendered verbatim into the CONNECT request line and the Host header, so
  // whitespace or control characters in it would change the structure of the request. The renderer
  // writes one byte per char, dropping the high byte, so a non-ASCII char such as '\u010a' would
  // come out as a control character: only visible ASCII is allowed. An internationalized domain
  // name has to be given in its ASCII (punycode) form.
  require(
    targetHostName.nonEmpty && targetHostName.forall(c => c > ' ' && c < '\u007f'),
    "The target host name of an HTTP(S) proxy connection must not be empty and must only contain visible ASCII " +
    "characters")
  private val authority = {
    // The transport supplies a host and port separately. Parse IP literals as hosts,
    // not as authorities, and let Uri.Host render the IPv6 brackets.
    val host =
      if (targetHostName.indexOf(':') >= 0 || targetHostName.startsWith("[")) Uri.Host(targetHostName).toString
      else targetHostName
    s"$host:$targetPort"
  }

  private val connectMsg = {
    val r = new ByteStringRendering(256)

    r ~~ "CONNECT " ~~ authority ~~ " HTTP/1.1" ~~ CrLf
    r ~~ "Host: " ~~ authority ~~ CrLf
    proxyAuthorization.foreach { creds =>
      r ~~ `Proxy-Authorization`(creds)
    }
    r ~~ CrLf
    r.get
  }

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with StageLogging {
      private var state: State = Starting

      lazy val parser = {
        val p = new HttpResponseParser(settings.parserSettings, HttpHeaderParser(settings.parserSettings, log)) {
          override def handleInformationalResponses = false

          // RFC 9110 section 15.2: a client has to be able to parse 1xx responses that come before the final
          // response, even if it does not expect one. Ignore the interim responses and their fields, and wait for
          // the final response to CONNECT. A 101 is not interim, the stage reports it as a rejection.
          override protected def ignoreBodylessInformationalResponse(status: StatusCode, protocol: HttpProtocol)
              : Boolean =
            status != StatusCodes.SwitchingProtocols && protocol == HttpProtocols.`HTTP/1.1`

          override protected def parseMessage(input: ByteString, offset: Int): StateResult = {
            // parse until the final response is complete, in however many fragments it and the interim responses
            // before it arrive
            if (hasPendingResponse) {
              super.parseMessage(input, offset)
            } else {
              if (input.size > offset) {
                emit(RemainingBytes(input.drop(offset)))
              } else {
                emit(NeedMoreData)
              }
              terminate()
            }
          }
        }
        p.setContextForNextResponse(HttpResponseParser.ResponseContext(HttpMethods.CONNECT, None))
        p
      }

      setHandler(sslIn,
        new InHandler {
          override def onPush() = {
            state match {
              case Starting =>
                throw new IllegalStateException("inlet OutgoingSSL.in unexpectedly pushed in Starting state")
              case Connecting =>
                throw new IllegalStateException("inlet OutgoingSSL.in unexpectedly pushed in Connecting state")
              case Connected =>
                push(bytesOut, grab(sslIn))
            }
          }

          override def onUpstreamFinish(): Unit = {
            complete(bytesOut)
          }

        })

      setHandler(bytesIn,
        new InHandler {
          override def onPush() = {
            state match {
              case Starting =>
              // that means that proxy had sent us something even before CONNECT to proxy was sent, therefore we just ignore it
              case Connecting =>
                val proxyResponse = grab(bytesIn)
                parser.parseBytes(proxyResponse) match {
                  case NeedMoreData =>
                    pull(bytesIn)
                  case ResponseStart(_: StatusCodes.Success, _, _, _, _, _) =>
                    var pushed = false
                    val parseResult = parser.onPull()
                    require(parseResult == ParserOutput.MessageEnd,
                      s"parseResult should be MessageEnd but was $parseResult")
                    parser.onPull() match {
                      // NeedMoreData is what we emit in overridden `parseMessage` in case input.size == offset
                      case NeedMoreData          =>
                      case RemainingBytes(bytes) =>
                        push(sslOut, bytes) // parser already read more than expected, forward that data directly
                        pushed = true
                      case other =>
                        throw new IllegalStateException(s"unexpected element of type ${other.getClass}")
                    }
                    parser.onUpstreamFinish()

                    log.debug("HTTP(S) proxy connection to {} established. Now forwarding data.", authority)

                    state = Connected
                    if (isAvailable(bytesOut)) pull(sslIn)
                    if (isAvailable(sslOut)) pull(bytesIn)
                  case ResponseStart(statusCode, _, _, _, _, _) =>
                    failStage(new ProxyConnectionFailedException(
                      s"The HTTP(S) proxy rejected to open a connection to $authority with status code: $statusCode"))
                  case other =>
                    throw new IllegalStateException(s"unexpected element of type $other")
                }

              case Connected =>
                push(sslOut, grab(bytesIn))
            }
          }

          override def onUpstreamFinish(): Unit = complete(sslOut)

        })

      setHandler(bytesOut,
        new OutHandler {
          override def onPull() = {
            state match {
              case Starting =>
                log.debug(
                  "TCP connection to HTTP(S) proxy established. Sending CONNECT {} to HTTP(S) proxy.",
                  authority)
                push(bytesOut, connectMsg)
                state = Connecting
              case Connecting =>
              // don't need to do anything
              case Connected =>
                pull(sslIn)
            }
          }

          override def onDownstreamFinish(cause: Throwable): Unit = cancel(sslIn, cause)

        })

      setHandler(sslOut,
        new OutHandler {
          override def onPull() = {
            pull(bytesIn)
          }

          override def onDownstreamFinish(cause: Throwable): Unit = cancel(bytesIn)

        })

    }

}

final case class ProxyConnectionFailedException(msg: String) extends RuntimeException(msg)
