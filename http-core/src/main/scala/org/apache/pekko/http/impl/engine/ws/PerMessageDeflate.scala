/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.http.impl.engine.ws

import java.util.Random
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

import scala.collection.immutable
import scala.collection.immutable.ListMap

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.http.impl.settings.WebSocketCompressionSettingsImpl
import pekko.http.impl.util.ByteStringOutputStream
import pekko.http.scaladsl.model.HttpHeader
import pekko.http.scaladsl.model.headers.{ `Sec-WebSocket-Extensions`, WebSocketExtension }
import pekko.stream.scaladsl.BidiFlow
import pekko.stream.scaladsl.Flow
import pekko.stream.stage.GraphStage
import pekko.stream.stage.GraphStageLogic
import pekko.stream.stage.InHandler
import pekko.stream.stage.OutHandler
import pekko.stream.{ Attributes, FlowShape, Inlet, Outlet }
import pekko.util.{ ByteString, ByteStringBuilder }

/**
 * INTERNAL API
 */
@InternalApi
private[http] object PerMessageDeflate {
  val ExtensionName = "permessage-deflate"
  val ClientOffer: WebSocketExtension = WebSocketExtension(ExtensionName, Map.empty)
  private val ClientMaxWindowBits = "client_max_window_bits"
  private val ServerMaxWindowBits = "server_max_window_bits"
  private val ClientNoContextTakeover = "client_no_context_takeover"
  private val ServerNoContextTakeover = "server_no_context_takeover"
  private val EmptyStoredBlock = ByteString(0x00, 0x00, 0xFF.toByte, 0xFF.toByte)
  // Header of an empty non-final stored DEFLATE block. RFC 7692 section 7.2.1 defines the tail removal;
  // section 7.2.3.6 shows the resulting header for an empty final fragment.
  private val EmptyDeflateBlockHeader = ByteString(0x00)
  // The largest LZ77 window of DEFLATE, RFC 1951 section 2.
  private val MaxWindowSize = 32 * 1024

  private[ws] trait CompressionFactory {
    def newInflater(): Inflater
    def newDeflater(compressionLevel: Int): Deflater
  }

  private object DefaultCompressionFactory extends CompressionFactory {
    override def newInflater(): Inflater = new Inflater(true)
    override def newDeflater(compressionLevel: Int): Deflater = new Deflater(compressionLevel, true)
  }

  final case class Negotiated(
      responseExtension: WebSocketExtension,
      serverNoContextTakeover: Boolean,
      clientNoContextTakeover: Boolean,
      settings: WebSocketCompressionSettingsImpl) {
    def bidiFlow: BidiFlow[FrameEventOrError, FrameEventOrError, FrameEvent, FrameEvent, NotUsed] =
      BidiFlow.fromFlows(inflaterFlow, deflaterFlow)

    def clientInflaterFlow: Flow[FrameEventOrError, FrameEventOrError, NotUsed] =
      createInflaterFlow(serverNoContextTakeover, settings, DefaultCompressionFactory)

    def clientDeflaterFlow: Flow[FrameEvent, FrameEvent, NotUsed] =
      createDeflaterFlow(clientNoContextTakeover, settings, DefaultCompressionFactory)

    /** Compresses only the messages that the message renderer has marked with RSV1. */
    def clientMessageDeflaterFlow: Flow[FrameEvent, FrameEvent, NotUsed] =
      selectiveDeflaterFlow(clientNoContextTakeover, _.header.rsv1, rsv1IndicatesCompression = true)

    def messageBidiFlow: BidiFlow[FrameEventOrError, FrameEventOrError, FrameEvent, FrameEvent, NotUsed] =
      BidiFlow.fromFlows(
        inflaterFlow,
        selectiveDeflaterFlow(serverNoContextTakeover, _.header.rsv1, rsv1IndicatesCompression = true))

    def frameEventBidiFlow(
        maskRandom: () => Random): BidiFlow[FrameEvent, FrameEvent, FrameEvent, FrameEvent, NotUsed] =
      frameEventBidiFlow(maskRandom, _ => true)

    def frameEventBidiFlow(
        maskRandom: () => Random,
        shouldCompress: FrameStart => Boolean): BidiFlow[FrameEvent, FrameEvent, FrameEvent, FrameEvent, NotUsed] =
      BidiFlow.fromFlows(
        Flow[FrameEvent]
          .via(Masking.unmaskIf(condition = true))
          .via(inflaterFlow)
          .map {
            case frame: FrameEvent => frame
            case FrameError(ex)    => throw ex
          }
          .via(Masking.maskIf(condition = true, maskRandom)),
        selectiveDeflaterFlow(serverNoContextTakeover, shouldCompress, rsv1IndicatesCompression = false))

    private def inflaterFlow: Flow[FrameEventOrError, FrameEventOrError, NotUsed] =
      createInflaterFlow(clientNoContextTakeover, settings, DefaultCompressionFactory)

    private def deflaterFlow: Flow[FrameEvent, FrameEvent, NotUsed] =
      createDeflaterFlow(serverNoContextTakeover, settings, DefaultCompressionFactory)

    private def selectiveDeflaterFlow(
        noContextTakeover: Boolean,
        shouldCompress: FrameStart => Boolean,
        rsv1IndicatesCompression: Boolean): Flow[FrameEvent, FrameEvent, NotUsed] =
      Flow.fromGraph(new LifecycleMapConcatStage(
        "PerMessageDeflate.deflater",
        () =>
          new DeflaterFlow(
            noContextTakeover,
            settings,
            DefaultCompressionFactory,
            shouldCompress,
            rsv1IndicatesCompression)))
  }

  private[ws] def createInflaterFlow(
      noContextTakeover: Boolean,
      settings: WebSocketCompressionSettingsImpl,
      compressionFactory: CompressionFactory): Flow[FrameEventOrError, FrameEventOrError, NotUsed] =
    Flow.fromGraph(new LifecycleMapConcatStage(
      "PerMessageDeflate.inflater",
      () => new InflaterFlow(noContextTakeover, settings, compressionFactory)))

  private[ws] def createDeflaterFlow(
      noContextTakeover: Boolean,
      settings: WebSocketCompressionSettingsImpl,
      compressionFactory: CompressionFactory): Flow[FrameEvent, FrameEvent, NotUsed] =
    Flow.fromGraph(new LifecycleMapConcatStage(
      "PerMessageDeflate.deflater",
      () =>
        new DeflaterFlow(
          noContextTakeover,
          settings,
          compressionFactory,
          _ => true,
          rsv1IndicatesCompression = false)))

  def negotiateClient(
      headers: Seq[HttpHeader],
      settings: WebSocketCompressionSettingsImpl): Either[String, Option[Negotiated]] = {
    val extensionHeaders = headers.filter(_.is("sec-websocket-extensions"))
    if (extensionHeaders.exists {
        case header: `Sec-WebSocket-Extensions` => header.invalidPerMessageDeflateParameterSyntax
        case _                                  => true // The generic parser fell back to a raw header.
      })
      Left("response with invalid WebSocket extension syntax.")
    else {
      val selected = extensionHeaders.collect {
        case header: `Sec-WebSocket-Extensions` => header.extensions
      }.flatten
      negotiateClientExtension(selected, settings)
    }
  }

  private def negotiateClientExtension(
      selected: Seq[WebSocketExtension],
      settings: WebSocketCompressionSettingsImpl): Either[String, Option[Negotiated]] =
    selected.filter(_.name.equalsIgnoreCase(ExtensionName)) match {
      case Seq() => Right(None)
      case Seq(extension) if extension.params.forall {
            case (ServerNoContextTakeover | ClientNoContextTakeover, "") => true
            case (ServerMaxWindowBits, bits)                             =>
              bits == "8" || bits == "9" ||
              (bits.length == 2 && bits.head == '1' && bits(1) >= '0' && bits(1) <= '5')
            // The stock JDK Deflater cannot select a smaller client window, so the bare offer did not include it.
            case _ => false
          } =>
        Right(Some(Negotiated(extension,
          extension.params.contains(ServerNoContextTakeover),
          extension.params.contains(ClientNoContextTakeover),
          settings)))
      case _ => Left("response with unsupported permessage-deflate parameters.")
    }

  def negotiate(
      requested: Seq[WebSocketExtension],
      settings: WebSocketCompressionSettingsImpl): Option[Negotiated] = {
    if (!settings.enabled) None
    else {
      requested.collectFirst(Function.unlift { extension =>
        if (extension.name.equalsIgnoreCase(ExtensionName)) negotiate(extension, settings) else None
      })
    }
  }

  private def negotiate(
      extension: WebSocketExtension,
      settings: WebSocketCompressionSettingsImpl): Option[Negotiated] = {
    var responseParams = ListMap.empty[String, String]
    var clientNoContext = false
    var serverNoContext = false
    var accepted = true

    extension.params.foreach {
      case (ClientMaxWindowBits, value) =>
        if (value.isEmpty) responseParams += ClientMaxWindowBits -> settings.preferredClientWindowSize.toString
        else if (validWindowBits(value)) responseParams += ClientMaxWindowBits -> value
        else accepted = false
      case (ServerMaxWindowBits, value) =>
        if (value == "15") responseParams += ServerMaxWindowBits -> value
        else accepted = false
      case (ClientNoContextTakeover, "") =>
        clientNoContext = settings.preferredClientNoContext
        if (clientNoContext) responseParams += ClientNoContextTakeover -> ""
      case (ServerNoContextTakeover, "") =>
        if (settings.allowServerNoContext) {
          serverNoContext = true
          responseParams += ServerNoContextTakeover -> ""
        } else accepted = false
      case _ =>
        accepted = false
    }

    if (accepted) {
      Some(Negotiated(WebSocketExtension(ExtensionName, responseParams), serverNoContext, clientNoContext, settings))
    } else None
  }

  private def validWindowBits(value: String): Boolean =
    // RFC 7692 section 7.1.2.2 requires a decimal integer between 8 and 15 without leading zeroes.
    value == "8" || value == "9" ||
    (value.length == 2 && value.charAt(0) == '1' && value.charAt(1) >= '0' && value.charAt(1) <= '5')

  private final class InflaterFlow(
      noContextTakeover: Boolean,
      settings: WebSocketCompressionSettingsImpl,
      compressionFactory: CompressionFactory)
      extends LifecycleMapConcat[FrameEventOrError, FrameEventOrError] {
    private var inflater = compressionFactory.newInflater()
    private var compressedFrame: Option[CompressedFrame] = None
    private var compressedMessageInProgress = false
    private var decompressedMessageBytes = 0L
    private var bypassFrameInProgress = false
    // The last (up to 4) compressed bytes of the message received so far, to detect whether the previous
    // fragment of the message already ended with a complete sync flush.
    private var messageTail = ByteString.empty
    // The inflater writes to this ring, so that it always holds the last 32 KB of inflated data. These are the LZ77
    // window that the next compressed data can refer back to, see `restartInflater`.
    private val window = new Array[Byte](MaxWindowSize)
    private var windowPosition = 0
    private var windowFilled = false

    override def apply(event: FrameEventOrError): immutable.Iterable[FrameEventOrError] = event match {
      case start @ FrameStart(header, data)
          if header.rsv1 &&
          (header.opcode == Protocol.Opcode.Text ||
          header.opcode == Protocol.Opcode.Binary) =>
        if (compressedMessageInProgress || compressedFrame.isDefined)
          throw new ProtocolException("Unexpected data frame while fragmented message is open")
        if (header.rsv2 || header.rsv3) throw new ProtocolException("Unexpected reserved bit for compressed message")
        compressedMessageInProgress = !header.fin
        compressedFrame = Some(new CompressedFrame(header.copy(rsv1 = false, length = 0), appendTail = header.fin))
        inflateFramePart(data)
        if (start.lastPart) finishFrame() else Nil
      case start @ FrameStart(header, _) if bypassFrameInProgress =>
        throw new ProtocolException(s"Unexpected frame ${header.opcode} while frame data is open")
      case start @ FrameStart(header, _)
          if (compressedFrame.isDefined || compressedMessageInProgress) && header.opcode.isControl =>
        bypassFrameInProgress = !start.lastPart
        start :: Nil
      case start @ FrameStart(header, data)
          if compressedMessageInProgress && header.opcode == Protocol.Opcode.Continuation =>
        if (header.rsv1 || header.rsv2 || header.rsv3)
          throw new ProtocolException("Unexpected reserved bit for continuation frame")
        compressedMessageInProgress = !header.fin
        compressedFrame = Some(new CompressedFrame(header.copy(length = 0), appendTail = header.fin))
        inflateFramePart(data)
        if (start.lastPart) finishFrame() else Nil
      case start @ FrameStart(header, _) if compressedFrame.isDefined || compressedMessageInProgress =>
        throw new ProtocolException(s"Unexpected frame ${header.opcode} while fragmented message is open")
      case data: FrameData if bypassFrameInProgress =>
        bypassFrameInProgress = !data.lastPart
        data :: Nil
      case data: FrameData if compressedFrame.isDefined =>
        inflateFramePart(data.data)
        if (data.lastPart) finishFrame() else Nil
      case other => other :: Nil
    }

    // The compressed data of a frame is inflated as it arrives instead of being collected until the frame is
    // complete: what is kept for the frame is then its inflated data only, which `max-allocation` limits, and that
    // limit applies while the frame is still being received.
    private def inflateFramePart(data: ByteString): Unit =
      if (data.nonEmpty) {
        val frame = compressedFrame.get
        frame.isEmpty = false
        inflate(data, frame.inflated)
        if (!frame.appendTail) messageTail = (messageTail ++ data).takeRight(EmptyStoredBlock.length)
      }

    private def finishFrame(): immutable.Iterable[FrameEventOrError] = {
      val frame = compressedFrame.get
      compressedFrame = None
      if (frame.appendTail) {
        // Some peers (including Pekko HTTP before this was fixed) send an empty final fragment after a fragment
        // that already ended with a complete sync flush. Appending the tail there would be read as the start of a
        // stored block and corrupt the following messages, so there is nothing left to inflate instead. The same goes
        // for a message whose data ends right after a final block.
        if (!inflater.finished() && !(frame.isEmpty && messageTail == EmptyStoredBlock))
          inflate(EmptyStoredBlock, frame.inflated)
        messageTail = ByteString.empty
        decompressedMessageBytes = 0L
        if (noContextTakeover) {
          inflater.end()
          inflater = compressionFactory.newInflater()
          windowPosition = 0
          windowFilled = false
        }
      }
      val inflated = frame.inflated.takeByteString()
      FrameStart(frame.header.copy(length = inflated.length), inflated) :: Nil
    }

    private def inflate(data: ByteString, output: ByteStringOutputStream): Unit =
      try {
        val input = data.toArrayUnsafe()
        var remaining = input.length
        while (remaining > 0) {
          if (inflater.finished()) restartInflater()
          inflater.setInput(input, input.length - remaining, remaining)
          var count = inflateToWindow()
          while (count > 0) {
            decompressedMessageBytes += count
            if (settings.maxAllocation > 0 && decompressedMessageBytes > settings.maxAllocation)
              throw new ProtocolException("WebSocket decompressed message exceeds configured maximum allocation")
            output.write(window, windowPosition, count)
            windowPosition += count
            if (windowPosition == window.length) {
              windowPosition = 0
              windowFilled = true
            }
            count = inflateToWindow()
          }
          remaining = if (inflater.finished()) inflater.getRemaining else 0
        }
      } catch {
        case ex: DataFormatException =>
          throw new ProtocolException(s"Invalid WebSocket compressed message: ${ex.getMessage}")
      }

    private def inflateToWindow(): Int =
      inflater.inflate(window, windowPosition, window.length - windowPosition)

    // A sender can end the data of a message with a final block (BFINAL = 1, RFC 7692 section 7.2.3.4). The inflater
    // does not read past that block until it is reset, which also clears its LZ77 window. A final block does not end the
    // context, though: the data after it can refer back to the data before it (section 7.2.2), so restore the window.
    private def restartInflater(): Unit = {
      inflater.reset()
      // oldest data first, the second call amends the dictionary of the first one
      if (windowFilled) inflater.setDictionary(window, windowPosition, window.length - windowPosition)
      inflater.setDictionary(window, 0, windowPosition)
    }

    // Nothing has been passed on of a frame that is not complete yet, so the stages after this one cannot detect that it
    // was truncated.
    override def onUpstreamFinish(): Unit =
      if (compressedFrame.isDefined)
        throw new ProtocolException("Truncated frame, peer closed connection in the middle of a compressed frame.")

    override def close(): Unit =
      inflater.end()
  }

  private final class DeflaterFlow(
      noContextTakeover: Boolean,
      settings: WebSocketCompressionSettingsImpl,
      compressionFactory: CompressionFactory,
      shouldCompress: FrameStart => Boolean,
      rsv1IndicatesCompression: Boolean)
      extends LifecycleMapConcat[FrameEvent, FrameEvent] {
    private var deflater = compressionFactory.newDeflater(settings.compressionLevel)
    private var frame: Option[UncompressedFrame] = None
    private var messageInProgress = false
    private var compressFragmentedMessage = false
    private var bypassFrameInProgress = false
    private val buffer = new Array[Byte](8192)

    override def apply(event: FrameEvent): immutable.Iterable[FrameEvent] = event match {
      case FrameStart(header, _)
          if (header.opcode == Protocol.Opcode.Text ||
          header.opcode == Protocol.Opcode.Binary) &&
          (header.rsv2 || header.rsv3 || (header.rsv1 && !rsv1IndicatesCompression)) =>
        throw new ProtocolException("Unexpected reserved bit for outbound WebSocket message")
      case FrameStart(header, _)
          if header.opcode == Protocol.Opcode.Continuation &&
          (header.rsv1 || header.rsv2 || header.rsv3) =>
        throw new ProtocolException("Unexpected reserved bit for outbound WebSocket continuation frame")
      case start @ FrameStart(header, data)
          if header.opcode == Protocol.Opcode.Text ||
          header.opcode == Protocol.Opcode.Binary =>
        if (messageInProgress || frame.isDefined)
          throw new ProtocolException("Unexpected data frame while fragmented message is open")
        val compress = if (rsv1IndicatesCompression) header.rsv1 else shouldCompress(start)
        messageInProgress = !header.fin
        compressFragmentedMessage = compress && messageInProgress
        if (compress) {
          frame = Some(UncompressedFrame(header.copy(length = 0, rsv1 = true), data, removeTail = header.fin))
          if (start.lastPart) finishFrame() else Nil
        } else {
          bypassFrameInProgress = !start.lastPart
          start :: Nil
        }
      case start @ FrameStart(header, _) if bypassFrameInProgress =>
        throw new ProtocolException(s"Unexpected frame ${header.opcode} while frame data is open")
      case start @ FrameStart(header, _) if (frame.isDefined || messageInProgress) && header.opcode.isControl =>
        bypassFrameInProgress = !start.lastPart
        start :: Nil
      case start @ FrameStart(header, data) if messageInProgress && header.opcode == Protocol.Opcode.Continuation =>
        val compress = compressFragmentedMessage
        messageInProgress = !header.fin
        if (!messageInProgress) compressFragmentedMessage = false
        if (compress) {
          frame = Some(UncompressedFrame(header.copy(length = 0), data, removeTail = header.fin))
          if (start.lastPart) finishFrame() else Nil
        } else {
          bypassFrameInProgress = !start.lastPart
          start :: Nil
        }
      case start @ FrameStart(header, _) if frame.isDefined || messageInProgress =>
        throw new ProtocolException(s"Unexpected frame ${header.opcode} while fragmented message is open")
      case data: FrameData if bypassFrameInProgress =>
        bypassFrameInProgress = !data.lastPart
        data :: Nil
      case data: FrameData if frame.isDefined =>
        frame = frame.map(_.append(data.data))
        if (data.lastPart) finishFrame() else Nil
      case other => other :: Nil
    }

    private def finishFrame(): immutable.Iterable[FrameEvent] = {
      val current = frame.get
      frame = None
      val compressed = deflate(current.data, current.removeTail)
      if (current.removeTail && noContextTakeover) {
        deflater.end()
        deflater = compressionFactory.newDeflater(settings.compressionLevel)
      }
      FrameStart(current.header.copy(length = compressed.length), compressed) :: Nil
    }

    private def deflate(data: ByteString, removeTail: Boolean): ByteString = {
      deflater.setInput(data.toArrayUnsafe())
      val output = new ByteStringOutputStream(1024)
      var count = deflater.deflate(buffer, 0, buffer.length, Deflater.SYNC_FLUSH)
      while (count > 0) {
        output.write(buffer, 0, count)
        count = deflater.deflate(buffer, 0, buffer.length, Deflater.SYNC_FLUSH)
      }
      val bytes = output.takeByteString()
      // An empty final fragment still needs a DEFLATE block header before the peer restores the tail
      // (RFC 7692, section 7.2.3.6). SYNC_FLUSH may produce nothing after a previous fragment's flush.
      if (removeTail && bytes.isEmpty) EmptyDeflateBlockHeader
      else if (removeTail && bytes.endsWith(EmptyStoredBlock)) bytes.dropRight(EmptyStoredBlock.length)
      else bytes
    }

    override def close(): Unit =
      deflater.end()
  }

  private trait LifecycleMapConcat[-In, +Out] extends (In => immutable.Iterable[Out]) {

    /** Called when there is no more input. Can throw to fail the stream instead of completing it. */
    def onUpstreamFinish(): Unit = ()
    def close(): Unit
  }

  private final class LifecycleMapConcatStage[In, Out](
      name: String,
      create: () => LifecycleMapConcat[In, Out])
      extends GraphStage[FlowShape[In, Out]] {
    private val in = Inlet[In](s"$name.in")
    private val out = Outlet[Out](s"$name.out")
    override val shape: FlowShape[In, Out] = FlowShape(in, out)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler {
        private val handler = create()
        private var pending = Iterator.empty[Out]
        private var upstreamFinished = false

        override def onPush(): Unit = {
          pending = handler(grab(in)).iterator
          pushOrPull()
        }

        override def onPull(): Unit =
          pushOrPull()

        override def onUpstreamFinish(): Unit = {
          handler.onUpstreamFinish()
          upstreamFinished = true
          if (!pending.hasNext) completeStage()
        }

        override def postStop(): Unit =
          handler.close()

        private def pushOrPull(): Unit =
          if (pending.hasNext) push(out, pending.next())
          else if (upstreamFinished) completeStage()
          else if (!hasBeenPulled(in)) pull(in)

        setHandler(in, this)
        setHandler(out, this)
      }
  }

  /** A compressed frame that is being received: `inflated` is what its data received so far inflates to. */
  private final class CompressedFrame(val header: FrameHeader, val appendTail: Boolean) {
    val inflated = new ByteStringOutputStream(1024)
    // whether the frame has carried no compressed data so far
    var isEmpty = true
  }

  private final case class UncompressedFrame(
      header: FrameHeader,
      fragments: Vector[ByteString],
      length: Int,
      removeTail: Boolean) {
    def data: ByteString = compact(fragments, length)
    def append(next: ByteString): UncompressedFrame = copy(fragments = fragments :+ next, length = length + next.length)
  }

  private object UncompressedFrame {
    def apply(header: FrameHeader, data: ByteString, removeTail: Boolean): UncompressedFrame =
      UncompressedFrame(header, Vector(data), data.length, removeTail)
  }

  private def compact(fragments: Vector[ByteString], length: Int): ByteString =
    if (fragments.lengthCompare(1) == 0) fragments.head
    else {
      val builder = new ByteStringBuilder
      builder.sizeHint(length)
      fragments.foreach(builder.append)
      builder.result()
    }
}
