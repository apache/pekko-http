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

import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.util.{ Failure, Success, Try }
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.Done
import pekko.actor.{
  Actor,
  ActorLogging,
  ActorRef,
  DeadLetterSuppression,
  Deploy,
  ExtendedActorSystem,
  NoSerializationVerificationNeeded,
  Props
}
import pekko.annotation.InternalApi
import pekko.http.impl.engine.client.PoolInterface.ShutdownReason
import pekko.http.scaladsl.model.{ HttpRequest, HttpResponse }
import pekko.stream.Materializer

/**
 * INTERNAL API
 *
 * API for accessing the global pool master actor.
 */
@InternalApi
private[http] class PoolMaster(val ref: ActorRef) {
  import PoolMasterActor._

  /**
   * Send a request through the corresponding pool. If the pool is not running, it will be started
   * automatically. If it is shutting down, it will restart as soon as the shutdown operation is
   * complete and serve this request.
   *
   * @param request the request
   * @return the response
   */
  def dispatchRequest(poolId: PoolId, request: HttpRequest)(implicit fm: Materializer): Future[HttpResponse] = {
    val responsePromise = Promise[HttpResponse]()
    ref ! SendRequest(poolId, request, responsePromise, fm)
    responsePromise.future
  }

  /**
   * Start the corresponding pool to make it ready to serve requests. If the pool is already started,
   * this does nothing. If it is being shutdown, it will restart as soon as the shutdown operation
   * is complete.
   *
   * @return the gateway itself
   */
  def startPool(poolId: PoolId)(implicit fm: Materializer): Unit = ref ! StartPool(poolId, fm)

  /**
   * Shutdown the corresponding pool and signal its termination. If the pool is not running or is
   * being shutting down, this does nothing.
   *
   * The shutdown will wait for all ongoing requests to be completed.
   *
   * @return a Future completed when the pool has been shutdown.
   */
  def shutdown(poolId: PoolId): Future[Done] = {
    val shutdownCompletedPromise = Promise[Done]()
    ref ! Shutdown(poolId, shutdownCompletedPromise)
    shutdownCompletedPromise.future
  }

  /**
   * Triggers an orderly shutdown of all host connections pools currently maintained by the [[pekko.actor.ActorSystem]].
   * The returned future is completed when all pools that were live at the time of this method call
   * have completed their shutdown process.
   *
   * If existing pool client flows are re-used or new ones materialized concurrently with or after this
   * method call the respective connection pools will be restarted and not contribute to the returned future.
   */
  def shutdownAll(): Future[Done] = {
    val shutdownCompletedPromise = Promise[Done]()
    ref ! ShutdownAll(shutdownCompletedPromise)
    shutdownCompletedPromise.future
  }

  /**
   * For testing only
   */
  def poolSize(): Future[Int] = {
    val sizePromise = Promise[Int]()
    ref ! PoolSize(sizePromise)
    sizePromise.future
  }
}
private[http] object PoolMaster {
  def apply()(implicit system: ExtendedActorSystem): PoolMaster =
    new PoolMaster(system.systemActorOf(PoolMasterActor.props, "pool-master"))
}

/**
 * INTERNAL API
 *
 * Manages access to a host connection pool or rather: a sequence of pool incarnations.
 *
 * A host connection pool for a given [[HostConnectionPoolSetup]] is a running stream, whose outside interface is
 * provided by its [[PoolInterface]] actor. The actor accepts [[PoolInterface.PoolRequest]] messages
 * and completes their `responsePromise` whenever the respective response has been received (or an error occurred).
 *
 * The [[PoolMasterActor]] provides a layer of indirection between a [[PoolId]], which represents a pool,
 * and the [[PoolInterface]] instances which are created on-demand and stopped after an idle-timeout.
 *
 * Several [[PoolId]] objects may be mapped to the same pool if they have the same [[HostConnectionPoolSetup]]
 * and are marked as being shared. This is the case for example for gateways obtained through
 * [[HttpExt.cachedHostConnectionPool]]. Some other gateways are not shared, such as those obtained through
 * [[HttpExt.newHostConnectionPool]], and will have their dedicated restartable pool.
 */
@InternalApi
private[http] final class PoolMasterActor extends Actor with ActorLogging {
  private val thisMaster: PoolMaster = new PoolMaster(self)

  import PoolMasterActor._

  private var statusById = Map[PoolId, PoolInterfaceStatus]()
  private var idByPool = Map[PoolInterface, PoolId]()

  /**
   * Start a new pool interface actor, register it in our maps, and watch its death. No actor should
   * currently exist for this pool.
   * <p>
   *   Opentelemetry Java Instrumentation relies on this method so avoid changing it. The agent matches
   *   the mangled name `org$apache$pekko$http$impl$engine$client$PoolMasterActor$$startPoolInterface`,
   *   which only exists in the bytecode because the closure below captures this method.
   *   See https://github.com/apache/pekko-http/issues/1241
   * </p>
   * @param poolId the pool id this pool corresponds to
   * @param fm the materializer to use for this pool
   * @return the newly created actor ref
   */
  // see https://github.com/open-telemetry/opentelemetry-java-instrumentation/blob/6f9ca5672ce84edbbe36ce0e14386c31d68f479f/instrumentation/pekko/pekko-http-1.0/javaagent/src/main/java/io/opentelemetry/javaagent/instrumentation/pekkohttp/v1_0/client/PoolMasterActorInstrumentation.java
  @noinline // Not inlined so that the agent can match the method in the bytecode
  private def startPoolInterface(poolId: PoolId)(implicit fm: Materializer): PoolInterface = {
    if (statusById.contains(poolId)) {
      throw new IllegalStateException(s"pool interface actor for $poolId already exists")
    }
    val interface = PoolInterface(poolId, context, thisMaster)
    statusById += poolId -> PoolInterfaceRunning(interface)
    idByPool += interface -> poolId
    interface.whenShutdown.onComplete { reason => self ! HasBeenShutdown(interface, reason) }(context.dispatcher)
    interface
  }

  def receive = {

    // Start or restart a pool without sending it a request. This is used to ensure that
    // freshly created pools will be ready to serve requests immediately.
    case s @ StartPool(poolId, materializer) =>
      statusById.get(poolId) match {
        case Some(PoolInterfaceRunning(_))                             =>
        case Some(PoolInterfaceShuttingDown(shutdownCompletedPromise)) =>
          // Pool is being shutdown. When this is done, start the pool again.
          shutdownCompletedPromise.future.onComplete(_ => self ! s)(context.dispatcher)
        case None =>
          // Building the pool runs code of the `ClientTransport`. If that throws, this actor must not be restarted,
          // because it would forget all the other pools.
          try startPoolInterface(poolId)(materializer)
          catch {
            case NonFatal(ex) =>
              log.error(ex, "connection pool for {} could not be started",
                PoolInterface.PoolLogSource.genString(poolId))
          }
      }

    // Send a request to a pool. If needed, the pool will be started or restarted.
    case s @ SendRequest(poolId, request, responsePromise, materializer) =>
      statusById.get(poolId) match {
        case Some(PoolInterfaceRunning(pool)) =>
          pool.request(request, responsePromise)(materializer)
        case Some(PoolInterfaceShuttingDown(shutdownCompletedPromise)) =>
          // The request will be resent when the pool shutdown is complete (the first
          // request will recreate the pool). The pool is also gone if its shutdown failed.
          shutdownCompletedPromise.future.onComplete(_ => self ! s)(context.dispatcher)
        case None =>
          try startPoolInterface(poolId)(materializer).request(request, responsePromise)(materializer)
          catch { case NonFatal(ex) => responsePromise.tryFailure(ex) }
      }

    // Shutdown a pool and signal its termination.
    case Shutdown(poolId, shutdownCompletedPromise) =>
      statusById.get(poolId) match {
        case Some(PoolInterfaceRunning(pool)) =>
          // Ask the pool to shutdown itself. Queued connections will be resent here
          // to this actor by the pool actor, they will be retried once the shutdown
          // has completed.
          val completed = pool.shutdown()(context.dispatcher)
          shutdownCompletedPromise.completeWith(
            completed.map(_ => Done)(ExecutionContext.parasitic))
          statusById += poolId -> PoolInterfaceShuttingDown(shutdownCompletedPromise)
        case Some(PoolInterfaceShuttingDown(formerPromise)) =>
          // Pool is already shutting down, mirror the existing promise.
          shutdownCompletedPromise.completeWith(formerPromise.future)
        case None =>
          // Pool does not exist, shutdown is not needed.
          shutdownCompletedPromise.trySuccess(Done)
      }

    // Shutdown all known pools and signal their termination.
    case ShutdownAll(shutdownCompletedPromise) =>
      import context.dispatcher
      // FIXME: shutdown pools directly without going through message, https://github.com/akka/akka-http/issues/3184
      Future.traverse(statusById.keys)(thisMaster.shutdown)
        .onComplete(_ => shutdownCompletedPromise.trySuccess(Done))

    case HasBeenShutdown(pool, reason) =>
      idByPool.get(pool).foreach { poolId =>
        statusById.get(poolId) match {
          case Some(PoolInterfaceRunning(_)) =>
            import PoolInterface.ShutdownReason._
            reason match {
              case Success(IdleTimeout) =>
                log.debug("connection pool for {} was shut down because of idle timeout",
                  PoolInterface.PoolLogSource.genString(poolId))
              case Success(ShutdownRequested) =>
                log.debug("connection pool for {} has shut down as requested",
                  PoolInterface.PoolLogSource.genString(poolId))
              case Failure(ex) =>
                log.error(ex, "connection pool for {} has shut down unexpectedly",
                  PoolInterface.PoolLogSource.genString(poolId))
            }

          case Some(PoolInterfaceShuttingDown(shutdownCompletedPromise)) =>
            shutdownCompletedPromise.trySuccess(Done)
          case None =>
          // This will never happen as poolInterfaces and poolStatus are modified
          // together. If there is no status then there is no poolId to start with.
        }
        statusById -= poolId
        idByPool -= pool
      }

    // Testing only.
    case PoolStatus(poolId, statusPromise) =>
      statusPromise.success(statusById.get(poolId))

    // Testing only.
    case PoolSize(sizePromise) =>
      sizePromise.success(statusById.size)
  }

}

private[http] object PoolMasterActor {

  val props = Props[PoolMasterActor]().withDeploy(Deploy.local)

  sealed trait PoolInterfaceStatus
  final case class PoolInterfaceRunning(interface: PoolInterface) extends PoolInterfaceStatus
  final case class PoolInterfaceShuttingDown(shutdownCompletedPromise: Promise[Done]) extends PoolInterfaceStatus

  final case class StartPool(poolId: PoolId, materializer: Materializer) extends NoSerializationVerificationNeeded
  final case class SendRequest(poolId: PoolId, request: HttpRequest, responsePromise: Promise[HttpResponse],
      materializer: Materializer)
      extends NoSerializationVerificationNeeded
  final case class Shutdown(poolId: PoolId, shutdownCompletedPromise: Promise[Done])
      extends NoSerializationVerificationNeeded with DeadLetterSuppression
  final case class ShutdownAll(shutdownCompletedPromise: Promise[Done]) extends NoSerializationVerificationNeeded
      with DeadLetterSuppression

  final case class HasBeenShutdown(interface: PoolInterface, reason: Try[ShutdownReason])
      extends NoSerializationVerificationNeeded with DeadLetterSuppression

  final case class PoolStatus(poolId: PoolId, statusPromise: Promise[Option[PoolInterfaceStatus]])
      extends NoSerializationVerificationNeeded
  final case class PoolSize(sizePromise: Promise[Int]) extends NoSerializationVerificationNeeded

}
