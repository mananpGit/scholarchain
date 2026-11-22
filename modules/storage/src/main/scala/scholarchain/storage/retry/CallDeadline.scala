package scholarchain.storage.retry

import scholarchain.storage.StorageError
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration

import scala.concurrent.duration.*

/** The per-port-call bound `B` of a request-path adapter: the wall-clock time one port call may
  * take, every store sub-call (attempts and backoff) included. Request-path builds take it from
  * the request-path retry policy ([[CallBound.of]]), so `B` is `scholarchain.storage.request-path
  * .total-budget` and the clock is the policy's clock. See STORAGE-DESIGN.md section 17.1.
  */
final case class CallBound(total: FiniteDuration, clock: MonotonicClock = MonotonicClock.system):
  require(total > Duration.Zero, "total must be > 0")

  /** A deadline `total` from now. Call once at the start of a port call. */
  def start(): CallDeadline = CallDeadline(total, clock, clock.nanos())

object CallBound:
  /** The bound of a policy with a [[RetryBudget]] (the request-path policy): its `total` on its
    * clock. A policy without a budget (batch and loader paths, `NoRetry`) has no per-call bound.
    */
  def of(retry: RetryPolicy): Option[CallBound] = retry.budget.map(b => CallBound(b.total, b.clock))

/** One port call's deadline, shared by all of its store sub-calls. A sub-call is not started once
  * the deadline has passed, and a started one is given at most [[remaining]].
  */
final class CallDeadline private[retry] (
    val total: FiniteDuration,
    val clock: MonotonicClock,
    startedAt: Long
):
  def elapsed: FiniteDuration = (clock.nanos() - startedAt).nanos

  /** Time left; zero or negative once the deadline has passed. */
  def remaining: FiniteDuration = total - elapsed

  def expired: Boolean = remaining <= Duration.Zero

  override def toString: String = s"CallDeadline(total = $total)"

object CallDeadline:
  /** The fixed `lastError` text of a sub-call refused or failed after the deadline. Names no key,
    * value or SDK message.
    */
  val Exceeded: String = "per-call deadline exceeded"

  /** The error of a sub-call `operation` that was refused, or ended, at or after the deadline:
    * [[StorageError.RetriesExhausted]] with `attempts` attempts made (0 if it was not started)
    * and the fixed [[Exceeded]] text. `operation` must hold fixed text only (an API name and a
    * logical table name).
    */
  def exceeded(operation: String, attempts: Int): StorageError =
    StorageError.RetriesExhausted(operation, attempts, Exceeded)

  /** Runs `op` unless `deadline` has passed; a service failure (`RetriesExhausted`,
    * `ServiceFailure`) that ends at or after the deadline becomes [[exceeded]]. An answer (a
    * `Conflict`, `NotFound`, a refused record) is kept. For sub-calls that cannot be interrupted
    * (the in-memory fake); the DynamoDB adapter also hands the remaining time to the SDK.
    */
  def guard[A](deadline: CallDeadline, operation: String)(
      op: => Either[StorageError, A]
  ): Either[StorageError, A] =
    if deadline.expired then Left(exceeded(operation, 0))
    else
      op match
        case Left(e @ (_: StorageError.RetriesExhausted | _: StorageError.ServiceFailure))
            if deadline.expired =>
          Left(exceeded(operation, attemptsOf(e)))
        case r => r

  /** The fixed error of a paged or batched request-path port call that would need more than
    * `cap` pages or batches. Never a silently truncated result. `fixedOp` must hold fixed text
    * only (an API name and a logical store name).
    */
  def capExceeded(fixedOp: String, cap: Int): StorageError =
    StorageError.Unsupported(s"$fixedOp: more than $cap pages or batches in one request-path call")

  /** A request-level override giving one attempt at most `perAttempt` and at most the time
    * `deadline` has left (at least 1 ms; the SDK needs a positive timeout).
    */
  def attemptOverride(
      perAttempt: FiniteDuration,
      deadline: CallDeadline
  ): AwsRequestOverrideConfiguration =
    val ms = math.max(1L, perAttempt.min(deadline.remaining).toMillis)
    AwsRequestOverrideConfiguration
      .builder()
      .apiCallTimeout(java.time.Duration.ofMillis(ms))
      .build()

  /** Runs one SDK request (one page, one batch, one item) of a port call bounded by `deadline`:
    *   - not started once the deadline has passed ([[exceeded]] with 0 attempts);
    *   - retried by `retry` [[RetryPolicy.within]] the deadline, so a retry starts only if it can
    *     end before it;
    *   - every attempt is handed a request-level `apiCallTimeout` of `min(call-timeout, time
    *     left)` ([[attemptOverride]]), computed when that attempt starts;
    *   - a failure that ends at or after the deadline is [[exceeded]] with the fixed `fixedOp`.
    *
    * `operation` (which may name a key) is used only for a failure before the deadline, exactly
    * as the unbounded path reports it.
    */
  def runSdk[A](
      retry: RetryPolicy,
      deadline: CallDeadline,
      operation: String,
      fixedOp: String,
      describe: Throwable => String = RetryPolicy.message
  )(op: AwsRequestOverrideConfiguration => A)(using
      Sleeper,
      JitterSource
  ): Either[StorageError, A] =
    retry.within(deadline) match
      case None => Left(exceeded(fixedOp, 0))
      case Some(p) =>
        val perAttempt = p.budget.map(_.perAttempt).getOrElse(deadline.total)
        p.run(operation, describe)(op(attemptOverride(perAttempt, deadline))) match
          case Left(e) if deadline.expired => Left(exceeded(fixedOp, attemptsOf(e)))
          case r => r

  private[storage] def attemptsOf(e: StorageError): Int = e match
    case StorageError.RetriesExhausted(_, n, _) => n
    case _ => 1
