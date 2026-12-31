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

import javax.net.ssl.SSLEngine

import scala.concurrent.duration.Duration
import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.util.control.NonFatal
import scala.util.{ Failure, Success }

import org.apache.pekko
import pekko.{ Done, NotUsed }
import pekko.actor.{
  ActorSystem,
  ClassicActorSystemProvider,
  ExtendedActorSystem,
  Extension,
  ExtensionId,
  ExtensionIdProvider
}
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.impl.engine.HttpConnectionIdleTimeoutBidi
import pekko.http.impl.engine.parsing.ParserOutput
import pekko.http.impl.engine.server.{
  GracefulTerminatorStage,
  Http2UpgradeResponseHeader,
  MasterServerTerminator,
  ServerTerminator
}
import pekko.http.impl.util.LogByteStringTools
import pekko.http.scaladsl.Http.OutgoingConnection
import pekko.http.scaladsl.Http.ServerBinding
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.{ Connection, RawHeader, Upgrade, UpgradeProtocol }
import pekko.http.scaladsl.model.http2.Http2SettingsHeader
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.http.scaladsl.settings.ServerSettings
import pekko.http.scaladsl.{ ConnectionContext, Http, Http2ClientConnection, HttpsConnectionContext }
import pekko.stream.Attributes
import pekko.stream.TLSClosing
import pekko.stream.TLSProtocol.{ SslTlsInbound, SslTlsOutbound }
import pekko.stream.scaladsl.{ BidiFlow, Flow, Keep, Sink, Source, TLS, TLSPlacebo, Tcp }
import pekko.stream.Materializer
import pekko.util.ByteString

/**
 * INTERNAL API
 *
 * Internal entry points for Http/2 server
 *
 * <p>
 *   Opentelemetry Java Instrumentation relies on this class so avoid changing it. Besides
 *   [[Http2Ext.bindAndHandleAsync]] the agent also reads the `system` member to obtain a dispatcher for
 *   the response future, so keep that accessor around too.
 *   See https://github.com/apache/pekko-http/issues/1241
 * </p>
 */
@InternalApi
private[http] final class Http2Ext(implicit val system: ActorSystem)
    extends pekko.actor.Extension {
  // FIXME: won't having the same package as top-level break osgi?

  import Http2._

  private final val DefaultPortForProtocol = -1 // any negative value

  val http = Http(system)
  val telemetry = TelemetrySpi.create(system)

  // TODO: split up similarly to what `Http` does into `serverLayer`, `bindAndHandle`, etc.
  /**
   * <p>
   *   Opentelemetry Java Instrumentation relies on this method so avoid changing it. HTTP/2 bindings do
   *   not go through `HttpExt`, so this is the only server entry point the agent can hook for HTTP/2.
   *   See https://github.com/apache/pekko-http/issues/1241
   * </p>
   */
  @noinline // Not inlined to permit instrumentation to pass params (interface, port) as context to constructed implementation flows
  def bindAndHandleAsync(
      handler: HttpRequest => Future[HttpResponse],
      interface: String, port: Int = DefaultPortForProtocol,
      connectionContext: ConnectionContext,
      settings: ServerSettings = ServerSettings(system),
      log: LoggingAdapter = system.log)(implicit fm: Materializer): Future[ServerBinding] = {

    val httpPlusSwitching: HttpPlusSwitching =
      if (connectionContext.isSecure) httpsWithAlpn(connectionContext.asInstanceOf[HttpsConnectionContext])
      else priorKnowledge

    val effectivePort =
      if (port >= 0) port
      else if (connectionContext.isSecure) settings.defaultHttpsPort
      else settings.defaultHttpPort

    // Shared by connections that start as HTTP/2 and by those that upgrade to it from HTTP/1.1
    val http2Handler: Flow[HttpRequest, HttpResponse, NotUsed] =
      Http2Blueprint.handleWithStreamIdHeader(settings.http2Settings.maxConcurrentStreams)(
        withErrorHandling(log, handler))(fm.executionContext)

    val http1: HttpImplementation =
      Flow[HttpRequest].mapAsync(settings.pipeliningLimit)(handleUpgradeRequests(handler, http2Handler, settings, log))
        .joinMat(GracefulTerminatorStage(system, settings).atop(http.serverLayer(settings, log = log)))(Keep.right)
    val http2: HttpImplementation =
      http2Handler
        .joinMat(Http2Blueprint.serverStackTls(settings, log, telemetry, Http().dateHeaderRendering))(Keep.right)

    val masterTerminator = new MasterServerTerminator(log)

    Tcp(system).bind(interface, effectivePort, settings.backlog, settings.socketOptions, halfClose = false,
      Duration.Inf) // we knowingly disable idle-timeout on TCP level, as we handle it explicitly in Pekko HTTP itself
      .via(if (telemetry == NoOpTelemetry) Flow[Tcp.IncomingConnection] else telemetry.serverBinding)
      .mapAsyncUnordered(settings.maxConnections) {
        (incoming: Tcp.IncomingConnection) =>
          try {
            httpPlusSwitching(http1, http2).addAttributes(prepareServerAttributes(settings, incoming))
              .watchTermination {
                case (connectionTerminator, future) =>
                  masterTerminator.registerConnection(connectionTerminator)(fm.executionContext)
                  future.onComplete(_ => masterTerminator.removeConnection(connectionTerminator))(fm.executionContext)
                  future // drop the terminator matValue, we already registered is which is all we need to do here
              }
              .join(HttpConnectionIdleTimeoutBidi(settings.idleTimeout, Some(incoming.remoteAddress)).join(
                incoming.flow))
              .addAttributes(Http.cancellationStrategyAttributeForDelay(settings.streamCancellationDelay))
              .run().recover {
                // Ignore incoming errors from the connection as they will cancel the binding.
                // As far as it is known currently, these errors can only happen if a TCP error bubbles up
                // from the TCP layer through the HTTP layer to the Http.IncomingConnection.flow.
                // See https://github.com/akka/akka/issues/17992
                case NonFatal(ex) =>
                  Done
              }(ExecutionContext.parasitic)
          } catch {
            case NonFatal(e) =>
              log.error(e, "Could not materialize handling flow for {}", incoming)
              throw e
          }
      }.mapMaterializedValue {
        _.map(tcpBinding =>
          ServerBinding(tcpBinding.localAddress)(
            () => tcpBinding.unbind(),
            timeout => masterTerminator.terminate(timeout)(fm.executionContext)))(fm.executionContext)
      }.to(Sink.ignore).run()
  }

  private def withErrorHandling(
      log: LoggingAdapter,
      handler: HttpRequest => Future[HttpResponse]): HttpRequest => Future[HttpResponse] = { request =>
    try {
      handler(request).recover {
        case NonFatal(ex) => handleHandlerError(log, ex)
      }(ExecutionContext.parasitic)
    } catch {
      case NonFatal(ex) => Future.successful(handleHandlerError(log, ex))
    }
  }

  private def handleHandlerError(log: LoggingAdapter, ex: Throwable): HttpResponse = {
    log.error(ex, "Internal server error, sending 500 response")
    HttpResponse(StatusCodes.InternalServerError)
  }

  private def prepareServerAttributes(settings: ServerSettings, incoming: Tcp.IncomingConnection) = {
    val attrs = Http.prepareAttributes(settings, incoming)
    if (telemetry == NoOpTelemetry) attrs
    else {
      // transfer attributes allowing context propagation from serverBinding interceptor to request-response interceptor
      attrs.and(incoming.flow.traversalBuilder.attributes)
    }
  }

  private def handleUpgradeRequests(
      handler: HttpRequest => Future[HttpResponse],
      http2Handler: Flow[HttpRequest, HttpResponse, NotUsed],
      settings: ServerSettings,
      log: LoggingAdapter): HttpRequest => Future[HttpResponse] = { req =>
    req.header[Upgrade] match {
      // RFC 9110, section 7.8: a server has to ignore `Upgrade` in an HTTP/1.0 request.
      case Some(upgrade)
          if upgrade.protocols.exists(_.name.equalsIgnoreCase("h2c")) && req.protocol == HttpProtocols.`HTTP/1.0` =>
        log.debug("Ignoring h2c upgrade of an HTTP/1.0 request")
        handler(req)

      // The upgrade request becomes stream 1, and HTTP/2 takes over the connection right after the 101 response. The
      // content of a request with a body is still arriving as HTTP/1.1 at that point: it would not reach the handler
      // of stream 1, and the HTTP/2 layer would read it as the connection preface and frames - content that an
      // intermediary forwarded as the body of one request would then be taken for further requests. Such a request
      // is not upgraded and is handled as a regular HTTP/1.1 request instead.
      case Some(upgrade) if upgrade.protocols.exists(_.name.equalsIgnoreCase("h2c")) && !req.entity.isKnownEmpty =>
        log.debug("Ignoring h2c upgrade of a request with a body, continuing with HTTP/1.1")
        handler(req)

      // RFC 7540, section 3.2.1 and RFC 9110, section 7.8: the sender of `Upgrade` and `HTTP2-Settings` has to list
      // both as connection options, so that an intermediary does not forward them. Without the options the fields may
      // not come from the peer of this connection, which then does not expect HTTP/2 on it: such a request is not
      // upgraded and is handled as a regular HTTP/1.1 request instead.
      case Some(upgrade)
          if upgrade.protocols.exists(_.name.equalsIgnoreCase("h2c")) && !hasUpgradeConnectionOptions(req) =>
        log.debug("Ignoring h2c upgrade of a request without the connection options 'upgrade' and " +
          "'http2-settings', continuing with HTTP/1.1")
        handler(req)

      // RFC 9112, section 9.6: the server has to close the connection after the response to a request with the `close`
      // connection option, so the connection cannot go on with HTTP/2. The HTTP/1.1 layer would close it right after
      // the 101 response, before the request is answered. RFC 9110, section 7.8 allows a server to ignore `Upgrade`:
      // such a request is not upgraded and is handled as a regular HTTP/1.1 request instead.
      case Some(upgrade) if upgrade.protocols.exists(_.name.equalsIgnoreCase("h2c")) && hasCloseConnectionOption(req) =>
        log.debug("Ignoring h2c upgrade of a request with the connection option 'close', continuing with HTTP/1.1")
        handler(req)

      case Some(upgrade) if upgrade.protocols.exists(_.name.equalsIgnoreCase("h2c")) =>
        log.debug("Got h2c upgrade request from HTTP/1.1 to HTTP2")

        // https://http2.github.io/http2-spec/#Http2SettingsHeader 3.2.1 HTTP2-Settings Header Field
        val upgradeSettings = req.headers.collect {
          case raw: RawHeader if raw.lowercaseName == Http2SettingsHeader.name =>
            // A value that is not valid for a setting fails here, like a field that cannot be parsed. After the 101 it
            // could only be reported as a connection error, as for a SETTINGS frame, and the request would be lost.
            Http2SettingsHeader.parse(raw.value, log).map { settings =>
              Http2Compliance.validateUpgradeSettings(settings)
              settings
            }
        }

        upgradeSettings match {
          // Must be exactly one
          case Seq(Success(settingsFromHeader)) =>
            // inject the actual upgrade request with a stream identifier of 1
            // https://http2.github.io/http2-spec/#rfc.section.3.2
            val injectedRequest = Source.single(req.addAttribute(Http2.streamId, 1))
            // with `transparent-head-requests` the handler gets a HEAD request as a GET request
            val isHeadRequest =
              req.method == HttpMethods.HEAD || req.attribute(ParserOutput.TranslatedHeadRequest).isDefined

            // The terminator of the HTTP/1.1 stages passes a termination of the binding on to the HTTP/2 stages.
            val terminator = Promise[ServerTerminator]()

            val serverLayer: Flow[ByteString, ByteString, Any] = Flow.fromGraph(
              Flow[HttpRequest]
                .prepend(injectedRequest)
                .via(http2Handler)
                // the settings from the header are injected into the blueprint as initial demuxer settings
                .joinMat(Http2Blueprint.serverStack(settings, log, settingsFromHeader, true, telemetry,
                  Http().dateHeaderRendering, isHeadRequest))(Keep.right)
                .mapMaterializedValue(terminator.success))

            Future.successful(
              HttpResponse(
                StatusCodes.SwitchingProtocols,
                Seq[HttpHeader](
                  ConnectionUpgradeHeader,
                  UpgradeHeader,
                  new Http2UpgradeResponseHeader(serverLayer, terminator.future))))
          case Seq(Failure(e)) =>
            log.warning("Invalid http2-settings header in upgrade [{}], continuing with HTTP/1.1", e.getMessage)
            handler(req)
          // A server MUST NOT upgrade the connection to HTTP/2 if this header field
          // is not present or if more than one is present
          case _ =>
            log.debug("Invalid upgrade request (http2-settings header missing or repeated)")
            handler(req)
        }

      case _ =>
        handler(req)
    }
  }

  /** Whether the `Connection` fields of the request, taken together, list both `upgrade` and `http2-settings`. */
  private def hasUpgradeConnectionOptions(req: HttpRequest): Boolean = {
    var upgrade = false
    var http2Settings = false
    req.headers.foreach {
      case connection: Connection =>
        upgrade ||= connection.hasUpgrade
        http2Settings ||= connection.tokens.exists(_.equalsIgnoreCase(Http2SettingsHeader.name))
      case _ =>
    }
    upgrade && http2Settings
  }

  private def hasCloseConnectionOption(req: HttpRequest): Boolean =
    req.headers.exists {
      case connection: Connection => connection.hasClose
      case _                      => false
    }

  val ConnectionUpgradeHeader = Connection(List("upgrade"))
  val UpgradeHeader = Upgrade(List(UpgradeProtocol("h2c")))

  def httpsWithAlpn(httpsContext: HttpsConnectionContext)(
      http1: HttpImplementation, http2: HttpImplementation): Flow[ByteString, ByteString, ServerTerminator] = {
    // Mutable cell to transport the chosen protocol from the SSLEngine to
    // the switch stage.
    // Doesn't need to be volatile because there's a happens-before relationship (enforced by memory barriers)
    // between the SSL handshake and sending out the first SessionBytes, and receiving the first SessionBytes
    // and reading out the variable.
    var chosenProtocol: Option[String] = None
    def setChosenProtocol(protocol: String): Unit =
      if (chosenProtocol.isEmpty) chosenProtocol = Some(protocol)
      else throw new IllegalStateException("ChosenProtocol was set twice. Http2.serverLayer is not reusable.")
    // default to http/1.1 when the peer did not negotiate a protocol over ALPN
    def getChosenProtocol(): String = chosenProtocol.getOrElse(Http2AlpnSupport.HTTP11)

    var eng: Option[SSLEngine] = None
    def createEngine(): SSLEngine = {
      val engine = httpsContext.engineCreator(None)
      eng = Some(engine)
      engine.setUseClientMode(false)
      Http2AlpnSupport.enableForServer(engine, setChosenProtocol)
    }
    // TODO find an alternative way to do this
    // `eagerClose`, as for a server without HTTP/2: the client has to see the end of the connection when the server has
    // sent its last response, even though the server goes on reading for the linger timeout.
    val tls = TLS(() => createEngine(), _ => Success(()), TLSClosing.eagerClose)

    ProtocolSwitch(_ => getChosenProtocol(), http1, http2).join(
      tls)
  }

  def outgoingConnection(host: String, port: Int, connectionContext: HttpsConnectionContext,
      clientConnectionSettings: ClientConnectionSettings, log: LoggingAdapter)
      : Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]] =
    joinClientStack(
      Http2Blueprint.clientStack(clientConnectionSettings, log, telemetry, "https",
        connectionAuthority(host, port, "https")),
      clientTls(host, port, connectionContext),
      host, port, clientConnectionSettings)

  private[http2] def outgoingConnectionWithResult(host: String, port: Int, connectionContext: HttpsConnectionContext,
      clientConnectionSettings: ClientConnectionSettings, log: LoggingAdapter)
      : Flow[HttpRequest, Http2Blueprint.ClientResult, Future[OutgoingConnection]] = {
    checkClientResultTelemetry()
    joinClientStack(
      Http2Blueprint.clientResultStack(
        clientConnectionSettings, log, "https", connectionAuthority(host, port, "https")),
      clientTls(host, port, connectionContext),
      host, port, clientConnectionSettings)
  }

  def outgoingConnectionPriorKnowledge(host: String, port: Int, clientConnectionSettings: ClientConnectionSettings,
      log: LoggingAdapter): Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]] =
    joinClientStack(
      Http2Blueprint.clientStack(clientConnectionSettings, log, telemetry, "http",
        connectionAuthority(host, port, "http")),
      TLSPlacebo(),
      host, port, clientConnectionSettings)

  private[http2] def outgoingConnectionPriorKnowledgeWithResult(host: String, port: Int,
      clientConnectionSettings: ClientConnectionSettings,
      log: LoggingAdapter): Flow[HttpRequest, Http2Blueprint.ClientResult, Future[OutgoingConnection]] = {
    checkClientResultTelemetry()
    joinClientStack(
      Http2Blueprint.clientResultStack(
        clientConnectionSettings, log, "http", connectionAuthority(host, port, "http")),
      TLSPlacebo(),
      host, port, clientConnectionSettings)
  }

  def outgoingConnectionWithRetirement(host: String, port: Int, connectionContext: HttpsConnectionContext,
      clientConnectionSettings: ClientConnectionSettings, log: LoggingAdapter)
      : Flow[HttpRequest, HttpResponse, Http2ClientConnection] =
    joinClientStackMat(
      Http2Blueprint.clientStack(clientConnectionSettings, log, telemetry, "https",
        connectionAuthority(host, port, "https")),
      clientTls(host, port, connectionContext),
      host, port, clientConnectionSettings)(withRetirement)

  def outgoingConnectionPriorKnowledgeWithRetirement(host: String, port: Int,
      clientConnectionSettings: ClientConnectionSettings,
      log: LoggingAdapter): Flow[HttpRequest, HttpResponse, Http2ClientConnection] =
    joinClientStackMat(
      Http2Blueprint.clientStack(clientConnectionSettings, log, telemetry, "http",
        connectionAuthority(host, port, "http")),
      TLSPlacebo(),
      host, port, clientConnectionSettings)(withRetirement)

  private def withRetirement(
      control: Http2ConnectionControl, connection: Future[OutgoingConnection]): Http2ClientConnection =
    new Http2ClientConnection(connection, control.retirement)

  private def checkClientResultTelemetry(): Unit = {
    // The existing SPI observes HttpResponse, not request-correlated failures. Do not bypass a configured SPI.
    if (telemetry ne NoOpTelemetry)
      throw new UnsupportedOperationException("HTTP/2 client results do not support custom telemetry")
  }

  private def clientTls(host: String, port: Int, connectionContext: HttpsConnectionContext)
      : BidiFlow[SslTlsOutbound, ByteString, ByteString, SslTlsInbound, NotUsed] = {
    // TODO find an alternative way to do this
    def createEngine(): SSLEngine = {
      val engine = connectionContext.engineCreator(Some((host, port)))
      engine.setUseClientMode(true)
      Http2AlpnSupport.clientSetApplicationProtocols(engine, Array("h2"))
      engine
    }

    TLS(createEngine _, closing = TLSClosing.eagerClose)
  }

  private def joinClientStack[Out](
      clientStack: BidiFlow[HttpRequest, ByteString, ByteString, Out, Any],
      tls: BidiFlow[SslTlsOutbound, ByteString, ByteString, SslTlsInbound, NotUsed],
      host: String, port: Int, settings: ClientConnectionSettings)
      : Flow[HttpRequest, Out, Future[OutgoingConnection]] =
    joinClientStackMat(clientStack, tls, host, port, settings)(Keep.right)

  private def joinClientStackMat[Out, Control, Mat](
      clientStack: BidiFlow[HttpRequest, ByteString, ByteString, Out, Control],
      tls: BidiFlow[SslTlsOutbound, ByteString, ByteString, SslTlsInbound, NotUsed],
      host: String, port: Int, settings: ClientConnectionSettings)(
      combine: (Control, Future[OutgoingConnection]) => Mat): Flow[HttpRequest, Out, Mat] = {
    val stack = clientStack.addAttributes(prepareClientAttributes(host, port)).atop(
      Http2Blueprint.unwrapTls).atop(
      LogByteStringTools.logTLSBidiBySetting("client-plain-text", settings.logUnencryptedNetworkBytes)).atop(tls)
    stack.joinMat(settings.transport.connectTo(host, port, settings)(system.classicSystem))(combine)
      .addAttributes(Http.cancellationStrategyAttributeForDelay(settings.streamCancellationDelay))
  }

  // the port is left out when it is the scheme's default, as a `Host` header for the same target would leave it out
  private def connectionAuthority(host: String, port: Int, scheme: String): Uri.Authority =
    Uri.Authority(Uri.Host(host), Uri.normalizePort(port, scheme))

  private def prepareClientAttributes(serverHost: String, port: Int): Attributes =
    if (telemetry == NoOpTelemetry) Attributes.none
    else TelemetryAttributes.prepareClientFlowAttributes(serverHost, port)

}

/** INTERNAL API */
@InternalApi
private[http] object Http2 extends ExtensionId[Http2Ext] with ExtensionIdProvider {

  /**
   * <p>
   *   Opentelemetry Java Instrumentation relies on this attribute key so avoid changing it. The agent uses
   *   it to recognise a request that was replayed through the HTTP/2 stack after an h2c upgrade.
   *   See https://github.com/apache/pekko-http/issues/1241
   * </p>
   */
  val streamId = AttributeKey[Int]("x-http2-stream-id")

  override def get(system: ActorSystem): Http2Ext = super.get(system)
  override def get(system: ClassicActorSystemProvider): Http2Ext = super.get(system)
  def apply()(implicit system: ClassicActorSystemProvider): Http2Ext = super.apply(system)
  override def apply(system: ActorSystem): Http2Ext = super.apply(system)
  def lookup: ExtensionId[? <: Extension] = Http2
  def createExtension(system: ExtendedActorSystem): Http2Ext = new Http2Ext()(system)

  private[http] type HttpImplementation = Flow[SslTlsInbound, SslTlsOutbound, ServerTerminator]
  private[http] type HttpPlusSwitching =
    (HttpImplementation, HttpImplementation) => Flow[ByteString, ByteString, ServerTerminator]

  private[http] def priorKnowledge(
      http1: HttpImplementation, http2: HttpImplementation): Flow[ByteString, ByteString, ServerTerminator] =
    TLSPlacebo().reversed.joinMat(
      ProtocolSwitch.byPreface(http1, http2))(Keep.right)
}
