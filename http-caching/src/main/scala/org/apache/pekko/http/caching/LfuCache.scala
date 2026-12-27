/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2017-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.caching

import java.util.concurrent.{ CompletableFuture, Executor, TimeUnit }
import java.util.function.BiFunction

import scala.annotation.tailrec
import scala.concurrent.{ ExecutionContext, Future }
import scala.concurrent.duration.Duration
import scala.jdk.CollectionConverters._
import scala.jdk.FunctionConverters._
import scala.jdk.FutureConverters._
import scala.util.Failure

import com.github.benmanes.caffeine.cache.{ AsyncCache, Caffeine }

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.annotation.{ ApiMayChange, InternalApi }
import pekko.http.caching.CacheJavaMapping.Implicits._
import pekko.http.caching.LfuCache.toJavaMappingFunction
import pekko.http.caching.scaladsl.Cache
import pekko.http.impl.util.JavaMapping.Implicits._

@ApiMayChange
object LfuCache {

  def apply[K, V](implicit system: ActorSystem): pekko.http.caching.scaladsl.Cache[K, V] =
    apply(scaladsl.CachingSettings(system))

  /**
   * Creates a new `LfuCache`, with optional expiration depending
   * on whether a non-zero and finite timeToLive and/or timeToIdle is set or not.
   */
  def apply[K, V](cachingSettings: scaladsl.CachingSettings): pekko.http.caching.scaladsl.Cache[K, V] = {
    val settings = cachingSettings.lfuCacheSettings

    require(settings.maxCapacity >= 0, "maxCapacity must not be negative")
    require(settings.initialCapacity <= settings.maxCapacity, "initialCapacity must be <= maxCapacity")

    if (settings.timeToLive.isFinite || settings.timeToIdle.isFinite)
      expiringLfuCache(settings.maxCapacity, settings.initialCapacity, settings.timeToLive, settings.timeToIdle)
    else simpleLfuCache(settings.maxCapacity, settings.initialCapacity)
  }

  /**
   * Java API
   * Creates a new `LfuCache` using configuration of the system,
   * with optional expiration depending on whether a non-zero and finite timeToLive and/or timeToIdle is set or not.
   */
  def create[K, V](system: ActorSystem): pekko.http.caching.javadsl.Cache[K, V] =
    apply(system)

  /**
   * Java API
   * Creates a new `LfuCache`, with optional expiration depending
   * on whether a non-zero and finite timeToLive and/or timeToIdle is set or not.
   */
  def create[K, V](settings: javadsl.CachingSettings): pekko.http.caching.javadsl.Cache[K, V] =
    apply(settings.asScala)

  private def simpleLfuCache[K, V](maxCapacity: Int, initialCapacity: Int): LfuCache[K, V] = {
    val store = Caffeine.newBuilder().asInstanceOf[Caffeine[K, V]]
      .initialCapacity(initialCapacity)
      .maximumSize(maxCapacity)
      .buildAsync[K, V]
    new LfuCache[K, V](store)
  }

  private def expiringLfuCache[K, V](maxCapacity: Long, initialCapacity: Int,
      timeToLive: Duration, timeToIdle: Duration): LfuCache[K, V] = {
    require(
      !timeToLive.isFinite || !timeToIdle.isFinite || timeToLive >= timeToIdle,
      s"timeToLive($timeToLive) must be >= than timeToIdle($timeToIdle)")

    // Nanoseconds, so that the sub-millisecond part of a duration is kept. In milliseconds a duration below one
    // millisecond would become zero, which expires every entry at once.
    def ttl: Caffeine[K, V] => Caffeine[K, V] = { builder =>
      if (timeToLive.isFinite) builder.expireAfterWrite(timeToLive.toNanos, TimeUnit.NANOSECONDS)
      else builder
    }

    def tti: Caffeine[K, V] => Caffeine[K, V] = { builder =>
      if (timeToIdle.isFinite) builder.expireAfterAccess(timeToIdle.toNanos, TimeUnit.NANOSECONDS)
      else builder
    }

    val builder = Caffeine.newBuilder().asInstanceOf[Caffeine[K, V]]
      .initialCapacity(initialCapacity)
      .maximumSize(maxCapacity)

    val store = ttl.andThen(tti)(builder).buildAsync[K, V]
    new LfuCache[K, V](store)
  }

  def toJavaMappingFunction[K, V](genValue: () => Future[V]): BiFunction[K, Executor, CompletableFuture[V]] =
    ((_: K, _: Executor) => genValue().asJava.toCompletableFuture: CompletableFuture[V]).asJava

  def toJavaMappingFunction[K, V](loadValue: K => Future[V]): BiFunction[K, Executor, CompletableFuture[V]] =
    ((k: K, _: Executor) => loadValue(k).asJava.toCompletableFuture: CompletableFuture[V]).asJava
}

/** INTERNAL API */
@InternalApi
private[caching] class LfuCache[K, V](val store: AsyncCache[K, V]) extends Cache[K, V] {

  // A failed future counts as absent. It is not removed here: a loader may look up other keys, and Caffeine runs loaders
  // in a map computation, in which the map must not be changed.
  def get(key: K): Option[Future[V]] = {
    val stored = store.getIfPresent(key)
    if (stored eq null) None
    else {
      val future = stored.asScala
      if (hasFailed(future)) None else Some(future)
    }
  }

  def apply(key: K, genValue: () => Future[V]): Future[V] = get(key) match {
    case Some(future) => future
    case None         => load(key, genValue)
  }

  @tailrec
  private def load(key: K, genValue: () => Future[V]): Future[V] = {
    var loadedByThisCall = false
    val stored = store.get(key,
      toJavaMappingFunction[K, V] { () =>
        loadedByThisCall = true
        genValue()
      })
    val future = stored.asScala
    if (loadedByThisCall || !hasFailed(future)) future
    else {
      // Caffeine removes a failed entry itself, but in an asynchronous callback of the stored future. Until then a caller
      // that retries would get the old failure again. The entry is replaced in place and not removed, because this call
      // may come from the loader of another key, and a removal would then change the map in a map computation.
      val replaced = store.asMap().computeIfPresent(key,
        (_: K, current: CompletableFuture[V]) =>
          if (current eq stored) {
            loadedByThisCall = true
            genValue().asJava.toCompletableFuture
          } else current)
      if (loadedByThisCall) replaced.asScala else load(key, genValue)
    }
  }

  private def hasFailed(future: Future[V]): Boolean = future.value match {
    case Some(Failure(_)) => true
    case _                => false
  }

  /**
   * Multiple call to put method for the same key may result in a race condition,
   * the value yield by the last successful future for that key will replace any previously cached value.
   */
  def put(key: K, mayBeValue: Future[V])(implicit ex: ExecutionContext): Future[V] = {
    get(key) match {
      case None =>
        store.put(key, mayBeValue.asJava.toCompletableFuture)
        mayBeValue
      case _ => mayBeValue.map { value =>
          store.put(key, Future.successful(value).asJava.toCompletableFuture)
          value
        }
    }
  }

  def getOrLoad(key: K, loadValue: K => Future[V]): Future[V] = get(key) match {
    case Some(future) => future
    case None         => load(key, () => loadValue(key))
  }

  def remove(key: K): Unit = store.synchronous().invalidate(key)

  def clear(): Unit = store.synchronous().invalidateAll()

  def keys: Set[K] = store.synchronous().asMap().keySet().asScala.toSet

  override def size: Int = store.synchronous().asMap().size()
}
