package scholarchain.services.app

import scholarchain.rag.workflow.WorkflowRequest
import scholarchain.services.api.{ApiError, ErrorCode}

import java.util.concurrent.{
  ArrayBlockingQueue,
  RejectedExecutionException,
  ScheduledThreadPoolExecutor,
  ThreadFactory,
  ThreadPoolExecutor,
  TimeUnit
}
import java.util.concurrent.atomic.AtomicInteger
import scala.util.control.NonFatal

/** What a finished job tells the query circuit breaker. */
enum BreakerSignal:
  /** The dependencies answered (an answer or a content abstention). */
  case Success

  /** A dependency failed or the running workflow timed out. */
  case Failure

  /** Neither: the job never reached a dependency (it timed out in the queue). A half-open trial
    * slot it held is freed without closing the breaker.
    */
  case Neutral

/** In-memory jobs of this instance, by job ID and by query ID (not shared between instances).
  *
  * Every operation holds one lock, so add, lookup and eviction cannot interleave. Eviction looks
  * at every job, not only the oldest, so a running job never blocks the eviction of finished
  * ones:
  *   - a finished job is dropped `retentionMillis` (the idempotency TTL) after it finished; the
  *     full expiry scan runs at most once per [[ScanIntervalMillis]];
  *   - above `maxRetained` jobs, the oldest finished jobs are dropped first; queued and running
  *     jobs are never dropped (their number is bounded by the executor).
  */
final class JobRegistry(maxRetained: Int, retentionMillis: Long, clock: ServiceClock):
  private val byId = scala.collection.mutable.LinkedHashMap.empty[String, Job]
  private val byQuery = scala.collection.mutable.HashMap.empty[String, String]
  private var lastScan = Long.MinValue

  val ScanIntervalMillis: Long = 1000

  def add(job: Job): Unit = synchronized {
    byId.update(job.jobId, job)
    byQuery.update(job.queryId, job.jobId)
    evict(force = false)
  }

  def get(jobId: String): Option[Job] = synchronized {
    evict(force = false)
    byId.get(jobId)
  }

  def byQueryId(queryId: String): Option[Job] = synchronized {
    evict(force = false)
    byQuery.get(queryId).flatMap(byId.get)
  }

  def size: Int = synchronized(byId.size)

  /** Runs the expiry scan now (tests). */
  def evictNow(): Unit = synchronized(evict(force = true))

  private def drop(j: Job): Unit =
    byId.remove(j.jobId)
    byQuery.remove(j.queryId)

  private def evict(force: Boolean): Unit =
    val now = clock.monotonicMillis()
    if force || lastScan == Long.MinValue || now - lastScan >= ScanIntervalMillis then
      lastScan = now
      byId.values
        .filter(j => j.state.terminal && j.finishedMonotonic.exists(f => now - f > retentionMillis))
        .toList
        .foreach(drop)
    if byId.size > maxRetained then
      byId.values
        .filter(_.state.terminal)
        .take(byId.size - maxRetained)
        .toList
        .foreach(drop)

/** Runs jobs on a bounded pool (`services.jobs`): at most `maxConcurrent` workflows run and at
  * most `queueCapacity` wait. [[submit]] refuses at once when both are full (503
  * `JOB_QUEUE_FULL`).
  *
  * Timeout (`requestTimeoutMillis`, `services.query.request-timeout`, above the workflow worst
  * case) is measured from submission: a watchdog scheduled at submission marks the job
  * TIMED_OUT (504 `JOB_TIMEOUT`) when it has not finished by then.
  *   - Still queued: it is reported at once (not left QUEUED until a worker frees up) and is
  *     never started. A queue backlog is overload, not a dependency failure, so it is reported
  *     as [[BreakerSignal.Neutral]]: it neither opens nor closes the circuit breaker.
  *   - Running: its thread is interrupted (only while it is still in the workflow call) and it
  *     counts as a downstream failure. A workflow result that arrives later is discarded.
  *
  * `report(job, state, outcome, signal)` is called exactly once per job, by whichever transition
  * finishes it, before that state is visible to readers.
  */
final class JobExecutor(
    maxConcurrent: Int,
    queueCapacity: Int,
    requestTimeoutMillis: Long,
    runner: QueryRunner,
    clock: ServiceClock,
    report: (Job, JobState, JobOutcome, BreakerSignal) => Unit
):
  private val log = org.slf4j.LoggerFactory.getLogger(classOf[JobExecutor])
  private val counter = AtomicInteger(0)
  private val daemon: ThreadFactory = r =>
    val t = Thread(r, s"scholarchain-query-job-${counter.incrementAndGet()}")
    t.setDaemon(true)
    t
  private val pool = ThreadPoolExecutor(
    maxConcurrent,
    maxConcurrent,
    60,
    TimeUnit.SECONDS,
    ArrayBlockingQueue[Runnable](queueCapacity),
    daemon,
    ThreadPoolExecutor.AbortPolicy()
  )
  private val watchdog = ScheduledThreadPoolExecutor(1, daemon)
  watchdog.setRemoveOnCancelPolicy(true)

  /** Jobs waiting for a worker. */
  def queued: Int = pool.getQueue.size
  def running: Int = pool.getActiveCount

  private def timeoutError(job: Job, queued: Boolean) = JobOutcome.Failed(
    ApiError(
      ErrorCode.JobTimeout,
      if queued then "the job waited in the queue longer than the request timeout"
      else "the job did not finish within the request timeout",
      ujson.Obj("jobId" -> job.jobId, "queryId" -> job.queryId)
    ),
    None
  )

  /** Test hook: runs after `report` (evidence indexed) and before the outcome is published. */
  @volatile private[app] var beforePublish: (Job, JobOutcome) => Unit = (_, _) => ()

  /** Finishes `job` unless another transition already claimed it; the previous state for the
    * winner. Order (review MAJOR-2): claim (first terminal transition wins; a late workflow result
    * after a timeout loses here and indexes nothing), cancel the timer and free a queue slot,
    * `report` (breaker, metrics, evidence index), then publish the terminal state, then wake the
    * waiters. A client that observes a terminal state can therefore read everything `report`
    * recorded.
    */
  private def finish(
      job: Job,
      s: JobState,
      o: JobOutcome,
      signal: JobState => BreakerSignal
  ): Option[JobState] =
    val previous = job.claim()
    previous.foreach { p =>
      // Review m-3: a finished job's timeout is cancelled, so the scheduler keeps no reference.
      job.timer.foreach(_.cancel(false))
      // Review m-4: a job finished while queued gives its queue slot back at once.
      if p == JobState.Queued then job.task.foreach(pool.remove)
      try
        try report(job, s, o, signal(p))
        finally beforePublish(job, o)
      finally
        job.publish(s, o, clock.now(), clock.monotonicMillis())
        job.signal()
    }
    previous

  /** Timeout watchdogs still scheduled (tests and metrics). */
  def pendingTimers: Int = watchdog.getQueue.size

  /** Whether the job was accepted. A refused job is never started, timed or reported. */
  def submit(job: Job): Boolean =
    val task: Runnable = () => runJob(job)
    job.task = Some(task)
    val accepted =
      try
        pool.execute(task)
        true
      catch case _: RejectedExecutionException => false
    if !accepted then job.task = None
    else
      val left = requestTimeoutMillis - (clock.monotonicMillis() - job.createdMonotonic)
      job.timer = Some(
        watchdog.schedule(
          (() => {
            val queuedTimeout = job.state == JobState.Queued
            finish(
              job,
              JobState.TimedOut,
              timeoutError(job, queuedTimeout),
              previous =>
                if previous == JobState.Running then BreakerSignal.Failure
                else BreakerSignal.Neutral
            ).foreach(p => if p == JobState.Running then job.interruptWorker())
          }): Runnable,
          math.max(0L, left),
          TimeUnit.MILLISECONDS
        )
      )
      // The job may have finished before its timer was stored.
      if job.state.terminal then job.timer.foreach(_.cancel(false))
    accepted

  private def runJob(job: Job): Unit =
    if job.start(clock.now(), Thread.currentThread()) then
      try
        val response =
          try runner.run(WorkflowRequest(job.queryId, job.question))
          finally job.detach()
        val (outcome, downstream) = Outcomes.classify(response)
        val s = outcome match
          case _: JobOutcome.Succeeded => JobState.Succeeded
          case _ => JobState.Failed
        val signal = if downstream then BreakerSignal.Failure else BreakerSignal.Success
        finish(job, s, outcome, _ => signal): Unit
      catch
        // An interrupt (the timeout or shutdown) is handled like any other failure; if the
        // watchdog already marked the job TIMED_OUT, `finish` keeps that state.
        case e if NonFatal(e) || e.isInstanceOf[InterruptedException] =>
          // The exception class only: messages can hold resource names or provider text.
          val won = finish(
            job,
            JobState.Failed,
            JobOutcome.Failed(
              ApiError(
                ErrorCode.WorkflowFailed,
                "the query workflow failed unexpectedly",
                ujson.Obj("jobId" -> job.jobId, "queryId" -> job.queryId)
              ),
              None
            ),
            _ => BreakerSignal.Failure
          )
          if won.isDefined then
            log.warn(s"job ${job.jobId} failed with ${e.getClass.getSimpleName}")
      finally Thread.interrupted(): Unit

  def shutdown(): Unit =
    pool.shutdownNow()
    watchdog.shutdownNow()
