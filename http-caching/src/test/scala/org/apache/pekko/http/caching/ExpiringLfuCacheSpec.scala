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

import java.util.Random
import java.util.concurrent.{ CountDownLatch, TimeUnit, TimeoutException }
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.{ Await, ExecutionContext, Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.http.caching.scaladsl.CachingSettings
import pekko.testkit.TestKit
import pekko.testkit.TestProbe

import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class ExpiringLfuCacheSpec extends AnyWordSpec with Matchers with BeforeAndAfterAll {
  implicit val system: ActorSystem = ActorSystem()
  import system.dispatcher

  "An LfuCache" should {
    "be initially empty" in {
      val cache = lfuCache[String]()
      cache.store.synchronous.asMap().size should be(0)
      cache.size should be(0)
      cache.keys should be(Set())
    }
    "store uncached values" in {
      val cache = lfuCache[String]()
      Await.result(cache.get(1, () => "A"), 3.seconds) should be("A")
      cache.size should be(1)
      cache.keys should be(Set(1))
    }
    "load uncached values with a given function" in {
      val cache = lfuCache[Int]()
      Await.result(cache.getOrLoad(1, key => Future.successful(key * 2)), 3.seconds) should be(2)
      cache.size should be(1)
      cache.keys should be(Set(1))
    }
    "return stored values upon cache hit on existing values" in {
      val cache = lfuCache[String]()
      Await.result(cache.get(1, () => "A"), 3.seconds) should be("A")
      cache.size should be(1)
    }
    "return Futures on uncached values during evaluation and replace these with the value afterwards" in {
      val cache = lfuCache[String]()
      val latch = new CountDownLatch(1)
      val future1 = cache(1,
        { (promise: Promise[String]) =>
          Future {
            latch.await()
            promise.success("A")
          }
          // (block autoformat)
          () // provide Unit result automatically to hand-hold Scala 3 overload selection
        })
      val future2 = cache.get(1, () => "")

      latch.countDown()
      Await.result(future1, 3.seconds) should be("A")
      Await.result(future2, 3.seconds) should be("A")
      cache.size should be(1)
    }
    "put given uncached future value" in {
      val cache = lfuCache[String]()
      val futureValue = "A"
      val done = cache.put(1, Future.successful(futureValue))

      Await.result(done, 3.seconds)
      Await.result(cache.get(1).get, 3.seconds) should be(futureValue)

    }
    "replace existing cache when evaluation of new value completes" in {
      val cache = lfuCache[String]()
      val latch = new CountDownLatch(1)
      val future1 = cache.get(1, () => "A")

      cache.get(1) should be(Some(future1))
      Await.result(future1, 3.seconds)
      val future2 = Future {
        latch.await()
        "B"
      }

      val putFuture = cache.put(1, future2)
      cache.get(1) should be(Some(future1))
      latch.countDown()

      Await.result(putFuture, 3.seconds)
      Await.result(cache.get(1).get, 3.seconds) should be("B")

    }
    "not remove existing cache when evaluation of new value fails" in {
      val cache = lfuCache[String]()
      val latch = new CountDownLatch(1)
      val future1 = cache.get(1, () => "A")
      val future2: Future[String] = Future.failed(new RuntimeException("Failure"))

      cache.get(1) should be(Some(future1))
      Await.result(future1, 3.seconds)
      latch.countDown()

      an[RuntimeException] shouldBe thrownBy {
        Await.result(cache.put(1, future2), 3.seconds)
      }
      cache.get(1) should be(Some(future1))
    }
    "properly limit capacity" in {
      val cache = lfuCache[String](maxCapacity = 3, initialCapacity = 1)
      Await.result(cache.get(1, () => "A"), 3.seconds) should be("A")
      Await.result(cache(2, () => Future.successful("B")), 3.seconds) should be("B")
      Await.result(cache.get(3, () => "C"), 3.seconds) should be("C")
      cache.get(4, () => "D")
      val probe = TestProbe()
      probe.awaitAssert {
        cache.size should be(3)
      }
    }
    "not cache exceptions" in {
      val cache = lfuCache[String]()
      an[RuntimeException] shouldBe thrownBy {
        Await.result(cache(1, () => throw new RuntimeException("Naa")), 5.second)
      }
      Await.result(cache.get(1, () => "A"), 3.seconds) should be("A")
    }
    "not keep a future that has already failed" in {
      val cache = lfuCache[String]()
      (1 to 100).foreach { key =>
        val failure = loadFailure()
        Await.result(cache.getOrLoad(key, _ => Future.failed(failure)).failed, 3.seconds) should be(failure)
        cache.get(key) should be(None)
        Await.result(cache.getOrLoad(key, _ => Future.successful("A")), 3.seconds) should be("A")

        val putKey = -key
        Await.result(cache.put(putKey, Future.failed(failure)).failed, 3.seconds) should be(failure)
        cache.get(putKey) should be(None)
        Await.result(cache.get(putKey, () => "B"), 3.seconds) should be("B")
      }
    }
    "load again when a caller retries in a callback of the failed future" in {
      val cache = lfuCache[String]()
      def retry(future: Future[String], key: Int): Future[String] =
        future.recoverWith { case _ => cache.getOrLoad(key, _ => Future.successful("A")) }(ExecutionContext.parasitic)

      (1 to 100).foreach { key =>
        val loaded = Promise[String]()
        val fromLoad = retry(cache.getOrLoad(key, _ => loaded.future), key)
        // a second caller that got the pending future from the cache
        val fromHit = retry(cache.get(key).get, key)
        loaded.failure(loadFailure())
        Await.result(fromLoad, 3.seconds) should be("A")
        Await.result(fromHit, 3.seconds) should be("A")

        val putKey = -key
        val pending = Promise[String]()
        val fromPut = retry(cache.put(putKey, pending.future), putKey)
        pending.failure(loadFailure())
        Await.result(fromPut, 3.seconds) should be("A")
      }
    }
    "not serve a failure again to concurrent callers that retry" in {
      val cache = lfuCache[String]()
      val threads = 6
      val stale = new AtomicInteger
      val done = Future.traverse(1 to threads) { _ =>
        Future {
          (1 to 2000).foreach { key =>
            val failure = loadFailure()
            cache.getOrLoad(key, _ => Future.failed(failure)).failed.foreach { seen =>
              // every later lookup has to run its own loader or get the result of another one, but not `seen`
              cache.getOrLoad(key, _ => Future.failed(loadFailure())).failed.foreach { next =>
                if (next eq seen) stale.incrementAndGet()
              }(ExecutionContext.parasitic)
            }(ExecutionContext.parasitic)
          }
        }
      }
      Await.result(done, 20.seconds)
      stale.get should be(0)
    }
    "replace a failed entry with a put value" in {
      val cache = lfuCache[String]()
      (1 to 100).foreach { key =>
        val loaded = Promise[String]()
        val retried = cache.getOrLoad(key, _ => loaded.future).recoverWith { case _ =>
          val pending = Promise[String]()
          val put = cache.put(key, pending.future)
          cache.get(key) should not be empty
          pending.success("A")
          put
        }(ExecutionContext.parasitic)
        loaded.failure(loadFailure())
        Await.result(retried, 3.seconds) should be("A")
        Await.result(cache.get(key).get, 3.seconds) should be("A")
      }
    }
    "not lose an entry whose loader looks up a key that has just failed" in {
      // Key(id) and Key(-id) have the same hash code, which puts them into the same bin of the underlying map
      final case class Key(id: Int) { override def hashCode: Int = math.abs(id) }
      val cache = LfuCache[Key, String](system)
      val count = 200
      (1 to count).foreach { id =>
        val failed = Key(-id)
        Await.result(cache.getOrLoad(failed, _ => Future.failed(loadFailure())).failed, 3.seconds)
        val loaded = cache.getOrLoad(Key(id),
          _ => {
            cache.get(failed) should be(None)
            Future.successful("A")
          })
        Await.result(loaded, 3.seconds) should be("A")
      }
      (1 to count).foreach(id => cache.get(Key(id)) should not be empty)
    }
    "not lose an entry when a caller retries another key while it is loaded" in {
      // see above, both keys are in the same bin of the underlying map
      final case class Key(id: Int) { override def hashCode: Int = math.abs(id) }
      val cache = LfuCache[Key, String](system)
      val count = 200
      (1 to count).foreach { id =>
        val pending = Promise[String]()
        val retried = cache.getOrLoad(Key(-id), _ => pending.future).recoverWith { case _ =>
          cache.getOrLoad(Key(-id), _ => Future.successful("B"))
        }(ExecutionContext.parasitic)
        val loaded = cache.getOrLoad(Key(id),
          _ => {
            // runs the retry within the load of the other key
            pending.failure(loadFailure())
            Future.successful("A")
          })
        Await.result(loaded, 3.seconds) should be("A")
        Await.result(retried, 3.seconds) should be("B")
      }
      (1 to count).foreach { id =>
        cache.get(Key(id)) should not be empty
        cache.get(Key(-id)) should not be empty
      }
      cache.size should be(2 * count)
    }
    "run one loader at a time for a key that keeps failing" in {
      val cache = lfuCache[String]()
      val running, overlaps = new AtomicInteger
      val done = Future.traverse(1 to 6) { _ =>
        Future {
          (1 to 5000).foreach { _ =>
            cache.getOrLoad(1,
              _ => {
                if (running.incrementAndGet() != 1) overlaps.incrementAndGet()
                val loaded = Promise[String]()
                Future {
                  running.decrementAndGet()
                  loaded.failure(loadFailure())
                }
                loaded.future
              })
          }
        }
      }
      Await.result(done, 20.seconds)
      overlaps.get should be(0)
    }
    "return the same future for every hit" in {
      val cache = lfuCache[String]()
      val promise = Promise[String]()
      val future = cache.getOrLoad(1, _ => promise.future)
      (cache.get(1).get eq future) should be(true)
      (cache.getOrLoad(1, _ => Future.successful("B")) eq future) should be(true)
      promise.success("A")
      Await.result(future, 3.seconds) should be("A")
      (cache.get(1).get eq future) should be(true)
    }
    "refresh an entries expiration time on cache hit" in {
      val cache = lfuCache[String]()
      Await.result(cache.get(1, () => "A"), 3.seconds) should be("A")
      Await.result(cache.get(2, () => "B"), 3.seconds) should be("B")
      Await.result(cache.get(3, () => "C"), 3.seconds) should be("C")
      Await.result(cache.get(1, () => ""), 3.seconds) should be("A") // refresh
      cache.store.synchronous.asMap.toString should be("{1=A, 2=B, 3=C}")
    }
    "be thread-safe" in {
      val cache = lfuCache[Int](maxCapacity = 1000)
      // exercise the cache from 10 parallel "tracks" (threads)
      val views = Await.result(Future.traverse(Seq.tabulate(10)(identity)) { track =>
          Future {
            val array = Array.fill(1000)(0) // our view of the cache
            val rand = new Random(track)
            (1 to 10000).foreach { i =>
              val ix = rand.nextInt(1000) // for a random index into the cache
              val value = cache.get(ix,
                () => { // get (and maybe set) the cache value
                  Thread.sleep(0)
                  rand.nextInt(1000000) + 1
                }).value.get.get // should always be Future.successful
              if (array(ix) == 0) array(ix) = value // update our view of the cache
              else assert(array(ix) == value,
                "Cache view is inconsistent (track " + track + ", iteration " + i +
                ", index " + ix + ": expected " + array(ix) + " but is " + value)
            }
            array
          }
        }, 10.second)

      views.transpose.foreach { (ints: Seq[Int]) =>
        ints.filter(_ != 0).reduceLeft((a, b) => if (a == b) a else 0) should not be 0
      }
    }
    "keep the sub-millisecond part of the time-to-live and the time-to-idle" in {
      val cache = lfuCache[String](timeToLive = 1500.micros, timeToIdle = 500.micros)
      val policy = cache.store.synchronous().policy()
      policy.expireAfterWrite().get.getExpiresAfter(TimeUnit.NANOSECONDS) should be(1500000L)
      policy.expireAfterAccess().get.getExpiresAfter(TimeUnit.NANOSECONDS) should be(500000L)
    }
    "be created with the same ttl and tti" in {
      lfuCache[Int](timeToLive = 5.seconds, timeToIdle = 5.seconds) shouldBe a[LfuCache[?, ?]]
    }
  }

  // Caffeine logs every other exception of a load with its stack trace
  private def loadFailure() = new TimeoutException("Failure")

  override def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
  }

  def lfuCache[T](maxCapacity: Int = 500, initialCapacity: Int = 16,
      timeToLive: Duration = Duration.Inf, timeToIdle: Duration = Duration.Inf): LfuCache[Int, T] = {
    LfuCache[Int, T] {
      val settings = CachingSettings(system)
      settings.withLfuCacheSettings(
        settings.lfuCacheSettings
          .withMaxCapacity(maxCapacity)
          .withInitialCapacity(initialCapacity)
          .withTimeToLive(timeToLive)
          .withTimeToIdle(timeToIdle))
    }.asInstanceOf[LfuCache[Int, T]]
  }

}
