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

package org.apache.pekko.http.impl.engine.ws

import java.nio.charset.StandardCharsets

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import Protocol.Opcode
import pekko.http.scaladsl.model.ws._
import pekko.stream.{ Attributes, FlowShape, Inlet, Outlet }
import pekko.stream.scaladsl.{ Flow, Source }
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }
import pekko.util.ByteString

/**
 * Renders messages to full frames. A successfully completed empty stream is rendered as an empty
 * message of its original type; a failed stream is not completed with a final frame.
 *
 * INTERNAL API
 */
@InternalApi
private[http] object MessageToFrameRenderer {
  def create(serverSide: Boolean): Flow[Message, FrameStart, NotUsed] =
    create(serverSide, None)

  def create(serverSide: Boolean, shouldCompress: Message => Boolean): Flow[Message, FrameStart, NotUsed] =
    create(serverSide, Some(shouldCompress))

  private def create(
      serverSide: Boolean,
      shouldCompress: Option[Message => Boolean]): Flow[Message, FrameStart, NotUsed] =
    Flow[Message].flatMapConcat(message => render(message, shouldCompress))

  def createWithCommands(
      serverSide: Boolean,
      shouldCompress: Option[Message => Boolean]): Flow[WebSocketCommand, FrameOutHandler.Input, NotUsed] =
    // Keep a Close on the same rendering lane so it follows preceding streamed messages.
    Flow[WebSocketCommand]
      .takeWhile(!_.isInstanceOf[WebSocketCommand.SendClose], inclusive = true)
      .flatMapConcat {
        case command: WebSocketCommand.SendMessage => render(command.message, shouldCompress)
        case command: WebSocketCommand.SendClose   =>
          val frame = command.code match {
            case Some(code) => FrameOutHandler.completionFrame(code, command.reason, serverSide)
            case None       => FrameEvent.emptyCloseFrame
          }
          Source.single(FrameOutHandler.ApplicationClose(frame))
      }

  private def render(
      message: Message,
      shouldCompress: Option[Message => Boolean]): Source[FrameStart, ?] = {
    def strictFrames(opcode: Opcode, data: ByteString, compress: Boolean): Source[FrameStart, NotUsed] =
      Source.single(FrameEvent.fullFrame(opcode, None, data, fin = true, rsv1 = compress))

    def streamedFrames[M](opcode: Opcode, data: Source[ByteString, M], compress: Boolean): Source[FrameStart, M] =
      data.via(new StreamedFrames(opcode, compress))

    val compress = shouldCompress.exists(_(message))
    message match {
      case BinaryMessage.Strict(data) => strictFrames(Opcode.Binary, data, compress)
      case bm: BinaryMessage          => streamedFrames(Opcode.Binary, bm.dataStream, compress)
      case TextMessage.Strict(text)   => strictFrames(Opcode.Text, ByteString(text, StandardCharsets.UTF_8), compress)
      case tm: TextMessage            => streamedFrames(Opcode.Text, tm.textStream.via(Utf8Encoder), compress)
    }
  }

  // statefulMap can emit its completion value on failure. Only finish a frame on successful upstream completion.
  private final class StreamedFrames(opcode: Opcode, compress: Boolean)
      extends GraphStage[FlowShape[ByteString, FrameStart]] {
    private val in = Inlet[ByteString]("StreamedFrames.in")
    private val out = Outlet[FrameStart]("StreamedFrames.out")
    override val shape: FlowShape[ByteString, FrameStart] = FlowShape(in, out)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler {
        private var first = true
        setHandlers(in, out, this)

        override def onPull(): Unit = pull(in)

        override def onPush(): Unit = {
          val data = grab(in)
          val frameOpcode = if (first) opcode else Opcode.Continuation
          val frame = FrameEvent.fullFrame(frameOpcode, None, data, fin = false, rsv1 = first && compress)
          first = false
          push(out, frame)
        }

        override def onUpstreamFinish(): Unit = {
          val frame =
            if (first) FrameEvent.fullFrame(opcode, None, ByteString.empty, fin = true, rsv1 = compress)
            else FrameEvent.emptyLastContinuationFrame
          emit(out, frame, () => completeStage())
        }
      }
  }

}
