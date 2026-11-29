/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2021-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.impl.engine.rendering

import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.ExecutionContext
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.{ ClassicActorSystemProvider, Scheduler }
import pekko.annotation.InternalApi
import pekko.http.impl.util.Rendering.CrLf
import pekko.http.impl.util.ByteArrayRendering
import pekko.http.scaladsl.model.{ DateTime, headers }

/** INTERNAL API */
@InternalApi private[http] trait DateHeaderRendering {
  def renderHeaderPair(): (String, String)
  def renderHeaderBytes(): Array[Byte]
  def renderHeaderValue(): String
}

/** INTERNAL API */
@InternalApi private[http] object DateHeaderRendering {
  private trait CachedRendering extends DateHeaderRendering {
    def forLastModified(lastModified: DateTime): DateHeaderRendering
  }

  // This only affects automatically generated Date. Never use Last-Modified itself as a clock sample.
  def forLastModified(rendering: DateHeaderRendering, lastModified: DateTime): DateHeaderRendering =
    if (lastModified eq null) rendering
    else
      rendering match {
        case cached: CachedRendering => cached.forLastModified(lastModified)
        case _                       => rendering
      }

  def apply(now: () => Long = () => System.currentTimeMillis())(
      implicit system: ClassicActorSystemProvider): DateHeaderRendering =
    apply(system.classicSystem.scheduler, now)(system.classicSystem.dispatcher)

  def apply(scheduler: Scheduler, now: () => Long)(implicit ec: ExecutionContext): DateHeaderRendering = {
    def sampleDate(): DateTime = DateTime(now())

    sealed trait DateState

    // Date has not been used for a while
    case object Idle extends DateState
    case class AutoUpdated(date: DateTime) extends DateState with DateHeaderRendering {
      var wasUsed: Boolean = false
      val value: String = date.toRfc1123DateTimeString
      val headerPair: (String, String) = "date" -> value
      val headerBytes: Array[Byte] = (new ByteArrayRendering(48) ~~ headers.Date ~~ value ~~ CrLf).get
      override def renderHeaderPair(): (String, String) = headerPair
      override def renderHeaderBytes(): Array[Byte] = headerBytes
      override def renderHeaderValue(): String = value
    }
    val dateState = new AtomicReference[DateState](Idle)
    val updateInterval = 1.second
    def scheduleAutoUpdate(): Unit =
      try scheduler.scheduleOnce(updateInterval)(autoUpdate())
      catch {
        case _: IllegalStateException =>
          // can fail during shutdown, no need to be noisy here
          dateState.set(Idle)
      }

    def autoUpdate(): Unit =
      dateState.get() match {
        case a: AutoUpdated =>
          if (a.wasUsed) {
            dateState.set(AutoUpdated(sampleDate()))
            scheduleAutoUpdate()
          } else
            dateState.set(Idle) // wasn't retrieved, no reason to continue autoupdating
        case Idle =>
          new IllegalStateException("Should not happen, invariant is either state == Idle or scheduled both never both")
      }

    def get(rendered: DateTime): AutoUpdated =
      dateState.get() match {
        case a: AutoUpdated =>
          // might not be instantly visible on updater thread
          // which might prevent automatic rescheduling in the worst case
          a.wasUsed = true
          a
        case s @ Idle =>
          val r = if (rendered ne null) rendered else sampleDate()
          val newValue = AutoUpdated(r)
          newValue.wasUsed = true
          // use CAS to avoid that multiple accessing threads schedule multiple timers
          if (!dateState.compareAndSet(s, newValue)) get(rendered)
          else {
            scheduleAutoUpdate()
            newValue
          }
      }

    new CachedRendering {
      override def renderHeaderPair(): (String, String) = get(null).headerPair
      override def renderHeaderBytes(): Array[Byte] = get(null).headerBytes
      override def renderHeaderValue(): String = get(null).value

      override def forLastModified(lastModified: DateTime): DateHeaderRendering = {
        val cached = get(null)
        if (cached.date >= lastModified) cached
        else {
          val sampled = sampleDate()
          // A fresh clock reading can still be within the cached second.
          if (sampled.clicks == cached.date.clicks) cached
          else AutoUpdated(sampled)
        }
      }
    }
  }

  val Unavailable = new DateHeaderRendering {
    override def renderHeaderPair(): (String, String) =
      throw new IllegalStateException("DateHeaderRendering is not available here")
    override def renderHeaderBytes(): Array[Byte] =
      throw new IllegalStateException("DateHeaderRendering is not available here")
    override def renderHeaderValue(): String =
      throw new IllegalStateException("DateHeaderRendering is not available here")
  }
}
