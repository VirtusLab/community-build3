package triage

import java.util.concurrent.{Executors, Semaphore, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.util.control.NonFatal

import dashboard.core.CaseUpdate

/** Leases cases from the dashboard and processes up to `parallel-cases` of them concurrently */
final class Worker(config: TriageConfig, dashboard: DashboardClient, pipeline: Pipeline):

  /** Process cases until none are left (or `maxCases` were started). Returns the number of processed cases.
    * With `targets`, only those cases are processed (each if it is runnable and not leased by another worker).
    */
  def drain(maxCases: Option[Int], targets: List[Long] = Nil): Int =
    val remaining = collection.mutable.Queue.from(targets)
    val slots = Semaphore(config.parallelCases)
    val started = AtomicInteger(0)
    val executor = Executors.newVirtualThreadPerTaskExecutor()
    val heartbeats = Executors.newSingleThreadScheduledExecutor()
    try
      var more = true
      while more && maxCases.forall(started.get() < _) do
        slots.acquire()
        val target = Option.when(targets.nonEmpty)(remaining.dequeueFirst(_ => true)).flatten
        val leased =
          if targets.nonEmpty && target.isEmpty then None
          else try dashboard.lease(target)
          catch
            case NonFatal(e) =>
              scribe.error(s"Cannot lease a case: ${e.getMessage}")
              None
        leased match
          case None if target.isDefined =>
            scribe.warn(s"Case ${target.get} is not runnable (finished, or leased by another worker) - skipping")
            slots.release()
          case None =>
            slots.release()
            more = false
          case Some(lease) if target.exists(_ != lease.triageCase.id) =>
            // A dashboard without case targeting hands out the next case instead - give it back
            scribe.error(s"Asked for case ${target.get} but got ${lease.triageCase.id}: restart the dashboard to enable --case / --project")
            dashboard.update(lease.triageCase.id, CaseUpdate(config.workerId, releaseLease = true))
            slots.release()
            more = false
          case Some(lease) =>
            started.incrementAndGet()
            val beat = heartbeats.scheduleAtFixedRate(
              () =>
                try dashboard.heartbeat(lease.triageCase.id)
                catch case NonFatal(e) => scribe.warn(s"Heartbeat of case ${lease.triageCase.id} failed: ${e.getMessage}"),
              config.leaseSeconds / 3L,
              config.leaseSeconds / 3L,
              TimeUnit.SECONDS
            )
            val task: Runnable = () =>
              try pipeline.process(lease)
              catch case NonFatal(e) => scribe.error(s"Case ${lease.triageCase.id} crashed: ${e.getMessage}", e)
              finally
                beat.cancel(false)
                slots.release()
            executor.submit(task)
    finally
      executor.shutdown()
      executor.awaitTermination(Long.MaxValue, TimeUnit.DAYS)
      heartbeats.shutdownNow()
    started.get()
