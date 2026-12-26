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

package org.apache.pekko.http
package scaladsl
package unmarshalling
package sse

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.event.Logging
import pekko.http.scaladsl.model.sse.ServerSentEvent
import pekko.http.scaladsl.settings.OversizedSseStrategy
import pekko.stream.{ Attributes, FlowShape, Inlet, Outlet }
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }

/** INTERNAL API */
@InternalApi
private object ServerSentEventParser {

  object Digits {
    // A `retry` value that has anything but ASCII digits is to be ignored. `toInt` alone also takes a sign and
    // non-ASCII digits.
    def unapply(s: String): Option[Int] =
      if (s.nonEmpty && s.forall(c => c >= '0' && c <= '9'))
        try Some(s.toInt)
        catch { case _: NumberFormatException => None } // too large
      else None
  }

  final class Builder {

    private var data = Vector.empty[String]

    private var eventType = Option.empty[String]

    private var id = Option.empty[String]

    private var retry = Option.empty[Int]

    // Whether `id` and `retry` were set by the event that is being collected and so are part of `_size`. They are not
    // when they are kept from an earlier event that was not dispatched, see `resetDataAndType`.
    private var idCounted = false

    private var retryCounted = false

    // The size of the event that is being collected, which is what `max-event-size` limits.
    private var _size = 0

    def appendData(value: String): Unit = appendData(value, Data.length + 1)

    def appendData(value: String, prefixLength: Int): Unit = {
      _size += prefixLength + value.length
      data :+= value
    }

    def setType(value: String): Unit = {
      val oldSize = eventType.fold(0)(6 + _.length)
      _size += 6 + value.length - oldSize
      eventType = Some(value)
    }

    // An empty `event` field sets the event type back to the default.
    def clearType(): Unit = {
      _size -= eventType.fold(0)(6 + _.length)
      eventType = None
    }

    def setId(value: String): Unit = {
      val oldSize = if (idCounted) id.fold(0)(3 + _.length) else 0
      _size += 3 + value.length - oldSize
      id = Some(value)
      idCounted = true
    }

    def setRetry(value: Int, length: Int): Unit = {
      val oldSize = if (retryCounted) retry.fold(0)(6 + _.toString.length) else 0
      _size += 6 + length - oldSize
      retry = Some(value)
      retryCounted = true
    }

    def hasData: Boolean =
      data.nonEmpty

    // A single empty data field is a heartbeat; two empty fields already represent a newline.
    def shouldEmit(emitEmptyEvents: Boolean): Boolean =
      hasData && (emitEmptyEvents || data.size > 1 || data.head.nonEmpty)

    def size: Int =
      _size

    def build(): ServerSentEvent =
      ServerSentEvent(data.mkString("\n"), eventType, id, retry)

    def reset(): Unit = {
      data = Vector.empty[String]
      eventType = None
      id = None
      retry = None
      idCounted = false
      retryCounted = false
      _size = 0
    }

    // Ends an event that is not dispatched. Its data and type are dropped. Its id and retry still take effect in an
    // event stream, so they are kept and reported with the next event that is dispatched. They are not counted
    // towards the size of that event: the limit applies to each event as it is received, so a kept field cannot
    // make an event oversized. What is kept is one id and one retry, each of which was within the limit itself.
    def resetDataAndType(): Unit = {
      data = Vector.empty[String]
      eventType = None
      idCounted = false
      retryCounted = false
      _size = 0
    }
  }

  private final val Data = "data"

  private final val EventType = "event"

  private final val Id = "id"

  private final val Retry = "retry"

  private val Field = """(?s)([^:]+): ?(.*)""".r
}

case class OversizedSseEvent(event: ServerSentEvent)

/** INTERNAL API */
@InternalApi
private final class ServerSentEventParser(
    maxEventSize: Int,
    emitEmptyEvents: Boolean,
    oversizedStrategy: OversizedSseStrategy = OversizedSseStrategy.FailStream)
    extends GraphStage[FlowShape[String, ServerSentEvent]] {

  def this(maxEventSize: Int, emitEmptyEvents: Boolean) =
    this(maxEventSize, emitEmptyEvents, OversizedSseStrategy.FailStream)

  override val shape =
    FlowShape(Inlet[String]("ServerSentEventParser.in"), Outlet[ServerSentEvent]("ServerSentEventParser.out"))

  override def createLogic(attributes: Attributes) =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      import ServerSentEventParser._
      import shape._

      private val builder = new Builder()
      private lazy val log = Logging(materializer.system, classOf[ServerSentEventParser])
      @volatile private var shouldSkipUntilEventEnd = false

      setHandlers(in, out, this)

      override def onPush(): Unit = {
        val line = grab(in)
        if (shouldSkipUntilEventEnd) { // Max event size was previously reached. Skip successive lines until event ends
          if (line.isEmpty) shouldSkipUntilEventEnd = false // Stop skipping when end of event (empty line) is reached
          pull(in) // Already reported oversized event (below). Drop and continue to next line.
        } else if (maxEventSize > 0 && builder.size + line.length > maxEventSize) { // Next line exceeds the size limit
          shouldSkipUntilEventEnd = true
          oversizedStrategy match {
            case OversizedSseStrategy.FailStream =>
              builder.appendData(line)
              val event = builder.build()
              failStage(new IllegalStateException(
                s"Oversized SSE Event ${event.id.fold("") { id => s"at ID: $id " }}" +
                s"with size: ${builder.size} exceeds max-event-size: $maxEventSize." +
                s" Configure pekko.http.sse.max-event-size or use another oversized-message-handling setting."))
            case OversizedSseStrategy.LogAndSkip =>
              builder.appendData(line)
              val event = builder.build()
              log.warning(
                "Oversized SSE Event {}with size: {} exceeds max-event-size: {}.",
                event.id.fold("") { id => s"at ID: $id " }, builder.size, maxEventSize)
              pull(in)
            case OversizedSseStrategy.Truncate =>
              // Because truncating some field types can categorically change the meaning of the event or stream
              // (e.g. `id:` or `event:` or `retry:`), Truncating an event (as opposed to a single line) is interpreted
              // as dropping the entire line which would exceed the message size length. So throw away `line`.
              val event = builder.build()
              log.info(
                "Oversized SSE Event {}with size: {} exceeds max-event-size: {}." +
                " Truncating event to last completed line at event size: {}.",
                event.id.fold("") { id => s"at ID: $id " }, builder.size + line.length, maxEventSize, builder.size)
              push(out, event)
            case OversizedSseStrategy.DeadLetter =>
              builder.appendData(line)
              val event = builder.build()
              materializer.system.deadLetters ! OversizedSseEvent(event)
              pull(in)
          }
          // A skipped event is not dispatched, so the id and retry that were read up to here stay for the next event
          // that is, as for an event without data. A truncated event is dispatched and has reported them.
          oversizedStrategy match {
            case OversizedSseStrategy.LogAndSkip | OversizedSseStrategy.DeadLetter => builder.resetDataAndType()
            case _                                                                 => builder.reset()
          }
        } else if (line.isEmpty) { // An event is terminated with a new line. Complete what has been collected and publish.
          if (builder.shouldEmit(emitEmptyEvents)) {
            val event = builder.build()
            push(out, event)
            builder.reset()
          } else {
            builder.resetDataAndType()
            pull(in)
          }
        } else { // Size is under limit. keep building event
          line match {
            case Id                          => builder.setId("")
            case EventType                   => builder.clearType()
            case Data                        => builder.appendData("", Data.length)
            case Field(Data, data)           => builder.appendData(data)
            case Field(EventType, t)         => if (t.nonEmpty) builder.setType(t) else builder.clearType()
            case Field(Id, id)               => if (id.indexOf('\u0000') < 0) builder.setId(id) // else ignored
            case Field(Retry, s @ Digits(r)) => builder.setRetry(r, s.length)
            case _                           => // ignore according to spec
          }
          pull(in)
        }
      }

      override def onPull(): Unit = pull(in)
    }
}
