package scholarchain.services.app

import java.util.concurrent.{
  ArrayBlockingQueue,
  Callable,
  ExecutionException,
  RejectedExecutionException,
  ThreadFactory,
  ThreadPoolExecutor,
  TimeUnit,
  TimeoutException
}
import java.util.concurrent.atomic.AtomicInteger

/** States of a [[CircuitBreaker]], as reported by readiness and metrics. */
enum BreakerState(val wire: String):
  case Closed extends BreakerState("closed")
  case Open extends BreakerState("open")
  case HalfOpen extends BreakerState("half-open")

/** A consecutive-failure circuit breaker (`services.circuit-breaker`).
  *
  *   - closed: calls pass; `failureThreshold` consecutive failures open it;
  *   - open: calls are refused without touching the dependency until `openMillis` have passed;
  *   - half-open: exactly one trial call passes; its success closes the breaker, its failure opens
  *     it again for another `openMillis`. Other calls are refused while the trial runs.
  *
  * Every call admitted by [[tryAcquire]] gets a [[BreakerPermit]] and reports through it.
  */
final class CircuitBreaker(
    val name: String,
    failureThreshold: Int,
    openMillis: Long,
    clock: ServiceClock
):
  require(failureThreshold >= 1 && openMillis >= 1)
  private var st: BreakerState = BreakerState.Closed
  private var failures = 0
  private var openUntil = 0L
  private var trialInFlight = false
  private var opened = 0L

  def state: BreakerState = synchronized {
    if st == BreakerState.Open && clock.monotonicMillis() >= openUntil then BreakerState.HalfOpen
    else st
  }

  /** How many times the breaker has opened (metrics). */
  def timesOpened: Long = synchronized(opened)

  /** Seconds until a trial call is admitted (at least 1), for `Retry-After`. */
  def retryAfterSeconds: Long = synchronized {
    math.max(1L, (openUntil - clock.monotonicMillis() + 999) / 1000)
  }

  /** The generation of the current half-open trial; a trial permit is valid only for it. */
  private var trialGeneration = 0L

  /** An admission, or `None` when the breaker refuses the call. */
  def tryAcquire(): Option[BreakerPermit] = synchronized {
    st match
      case BreakerState.Closed => Some(BreakerPermit(this, trial = false, 0L))
      case BreakerState.Open =>
        if clock.monotonicMillis() >= openUntil then
          st = BreakerState.HalfOpen
          Some(startTrial())
        else None
      case BreakerState.HalfOpen =>
        if trialInFlight then None else Some(startTrial())
  }

  private def startTrial(): BreakerPermit =
    trialInFlight = true
    trialGeneration += 1
    BreakerPermit(this, trial = true, trialGeneration)

  /** Whether `p` is the half-open trial in flight now (review m-5: only that permit may resolve
    * or release the trial).
    */
  private def isCurrentTrial(p: BreakerPermit): Boolean =
    p.trial && st == BreakerState.HalfOpen && trialInFlight && p.generation == trialGeneration

  private[app] def release(p: BreakerPermit): Unit = synchronized {
    if isCurrentTrial(p) then trialInFlight = false
  }

  private[app] def succeeded(p: BreakerPermit): Unit = synchronized {
    if isCurrentTrial(p) then
      st = BreakerState.Closed
      failures = 0
      trialInFlight = false
    else if !p.trial && st == BreakerState.Closed then failures = 0
  }

  private[app] def failed(p: BreakerPermit): Unit = synchronized {
    if isCurrentTrial(p) then open()
    else if !p.trial && st == BreakerState.Closed then
      failures += 1
      if failures >= failureThreshold then open()
  }

  private def open(): Unit =
    st = BreakerState.Open
    openUntil = clock.monotonicMillis() + openMillis
    trialInFlight = false
    failures = 0
    opened += 1

/** One admission by a [[CircuitBreaker]]. Exactly one of [[success]], [[failure]] or
  * [[release]] should be called; later calls are ignored.
  *
  *   - A closed-state permit counts towards (or resets) the consecutive-failure count only while
  *     the breaker is still closed; once it has opened, a late report changes nothing.
  *   - A trial permit is the only one that can close the breaker, re-open it, or free the trial
  *     slot, and only for its own trial (its generation).
  *   - [[release]] gives back an admission whose call never reached the dependency (a full queue,
  *     a queued timeout): a trial slot is freed; nothing is counted.
  */
final class BreakerPermit private[app] (
    breaker: CircuitBreaker,
    val trial: Boolean,
    private[app] val generation: Long
):
  private val used = java.util.concurrent.atomic.AtomicBoolean(false)
  private def once(f: => Unit): Unit = if used.compareAndSet(false, true) then f
  def success(): Unit = once(breaker.succeeded(this))
  def failure(): Unit = once(breaker.failed(this))
  def release(): Unit = once(breaker.release(this))

/** Why a [[BoundedCalls]] call produced no value. */
enum CallFailure:
  /** The pool and its queue were full; nothing was started. */
  case Rejected

  /** The call did not finish in time. It was interrupted and is no longer waited on. */
  case TimedOut

  /** The call threw. Only the exception class is kept (messages can hold resource names). */
  case Threw(exceptionClass: String)

/** A bounded pool for calls that must not hold a request thread past a deadline: at most
  * `threads` calls run and at most `queue` wait; anything more is refused at once. A call is
  * waited on for at most its timeout and then interrupted and abandoned (its daemon thread may
  * finish later; the storage adapters bound every call by `total-budget`).
  */
final class BoundedCalls(threads: Int, queue: Int, threadName: String):
  require(threads >= 1 && queue >= 1)
  private val counter = AtomicInteger(0)
  private val pool = ThreadPoolExecutor(
    threads,
    threads,
    30,
    TimeUnit.SECONDS,
    ArrayBlockingQueue[Runnable](queue),
    (r => {
      val t = Thread(r, s"$threadName-${counter.incrementAndGet()}")
      t.setDaemon(true)
      t
    }): ThreadFactory,
    ThreadPoolExecutor.AbortPolicy()
  )
  pool.allowCoreThreadTimeOut(true)

  def call[A](timeoutMillis: Long)(f: => A): Either[CallFailure, A] =
    if timeoutMillis <= 0 then Left(CallFailure.TimedOut)
    else
      val future =
        try Some(pool.submit((() => f): Callable[A]))
        catch case _: RejectedExecutionException => None
      future match
        case None => Left(CallFailure.Rejected)
        case Some(fu) =>
          try Right(fu.get(timeoutMillis, TimeUnit.MILLISECONDS))
          catch
            case _: TimeoutException =>
              fu.cancel(true)
              Left(CallFailure.TimedOut)
            case e: ExecutionException =>
              Left(CallFailure.Threw(Option(e.getCause).getOrElse(e).getClass.getSimpleName))
            case _: InterruptedException =>
              fu.cancel(true)
              Thread.currentThread().interrupt()
              Left(CallFailure.TimedOut)

  def shutdown(): Unit = pool.shutdownNow()
