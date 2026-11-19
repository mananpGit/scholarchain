package scholarchain.storage.retry

import scholarchain.storage.StorageError
import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.core.exception.SdkClientException

import java.io.IOException
import scala.annotation.tailrec
import scala.concurrent.duration.*
import scala.util.control.NonFatal

/** A failure that the caller (or a fake) marks as transient, for example simulated throttling. */
final class TransientStoreFailure(message: String) extends RuntimeException(message)

/** Which failures are retried. One classifier is shared by every adapter.
  *
  * Retryable:
  *   - AWS service errors that the SDK marks as throttling, or with HTTP status 429 or any 5xx
  *     (S3 Vectors `TooManyRequestsException` and `ServiceUnavailableException`, DynamoDB
  *     `ProvisionedThroughputExceededException` and `ThrottlingException`, S3 `SlowDown`).
  *   - S3 `409 ConditionalRequestConflict` (a concurrent conditional write on the same key; S3
  *     documents a retry).
  *   - SDK client errors caused by an I/O failure (connection reset, timeout), or that the SDK
  *     itself marks retryable.
  *   - [[TransientStoreFailure]].
  *
  * Never retried: every other 4xx (validation, conditional-check failure, access denied, not
  * found), and every non-AWS exception. A conditional-check failure is an answer, not a fault.
  */
object RetryClassifier:
  def isRetryable(t: Throwable): Boolean = t match
    case _: TransientStoreFailure => true
    case e: AwsServiceException =>
      e.isThrottlingException || e.statusCode == 429 || e.statusCode >= 500 ||
      (e.statusCode == 409 && errorCode(e).contains("ConditionalRequestConflict"))
    case e: SdkClientException =>
      e.retryable || causedByIo(e)
    case _ => false

  private def errorCode(e: AwsServiceException): Option[String] =
    Option(e.awsErrorDetails()).flatMap(d => Option(d.errorCode()))

  private def causedByIo(t: Throwable): Boolean =
    Iterator
      .iterate(t)(_.getCause)
      .takeWhile(_ != null)
      .take(16)
      .exists(_.isInstanceOf[IOException])

/** Sleeping is injected so tests run without real delays. */
trait Sleeper:
  def sleep(d: FiniteDuration): Unit

object Sleeper:
  val real: Sleeper = d => if d.toMillis > 0 then Thread.sleep(d.toMillis)

/** A source of uniform doubles in [0, 1), injected for deterministic jitter in tests. */
trait JitterSource:
  def next(): Double

object JitterSource:
  def random(): JitterSource =
    val r = new java.util.Random()
    () => r.nextDouble()

  def fixed(v: Double): JitterSource = () => v

/** Capped exponential backoff with full jitter, shared by every adapter.
  *
  * Attempt `n` (1-based) that fails with a retryable error waits
  * `min(maxDelay, baseDelay * 2^(n-1)) * (1 - jitter + jitter * u)` with `u` uniform in [0, 1), so
  * `jitter = 1` is full jitter and `jitter = 0` is no jitter. After `maxAttempts` attempts the call
  * fails with [[StorageError.RetriesExhausted]]. Non-retryable failures fail at once with
  * [[StorageError.ServiceFailure]].
  *
  * The AWS SDK clients are built with their own retries switched off (see `AwsClients`), so this is
  * the only retry layer and the attempt count in a report is the real one.
  */
final case class RetryPolicy(
    maxAttempts: Int,
    baseDelay: FiniteDuration,
    maxDelay: FiniteDuration,
    jitter: Double
):
  require(maxAttempts >= 1, "maxAttempts must be >= 1")
  require(baseDelay >= Duration.Zero && maxDelay >= baseDelay, "need 0 <= baseDelay <= maxDelay")
  require(jitter >= 0.0 && jitter <= 1.0, "jitter must be in [0, 1]")

  /** The wait after failed attempt `attempt` (1-based), for a jitter draw `u` in [0, 1). */
  def delayFor(attempt: Int, u: Double): FiniteDuration =
    val exponent = math.min(attempt - 1, 30)
    val raw = baseDelay.toMillis.toDouble * math.pow(2.0, exponent.toDouble)
    val capped = math.min(raw, maxDelay.toMillis.toDouble)
    val factor = 1.0 - jitter + jitter * u
    math.max(0L, (capped * factor).toLong).millis

  /** Runs `op`, retrying retryable failures. Returns the value and the number of attempts used. */
  def runCounted[A](operation: String)(op: => A)(using
      sleeper: Sleeper,
      jitterSource: JitterSource
  ): Either[StorageError, (A, Int)] =
    @tailrec
    def loop(attempt: Int): Either[StorageError, (A, Int)] =
      val result =
        try Right(op)
        catch case NonFatal(e) => Left(e)
      result match
        case Right(a) => Right((a, attempt))
        case Left(e) if RetryClassifier.isRetryable(e) && attempt < maxAttempts =>
          sleeper.sleep(delayFor(attempt, jitterSource.next()))
          loop(attempt + 1)
        case Left(e) if RetryClassifier.isRetryable(e) =>
          Left(StorageError.RetriesExhausted(operation, attempt, RetryPolicy.message(e)))
        case Left(e) => Left(StorageError.ServiceFailure(operation, RetryPolicy.message(e)))
    loop(1)

  def run[A](operation: String)(op: => A)(using Sleeper, JitterSource): Either[StorageError, A] =
    runCounted(operation)(op).map(_._1)

object RetryPolicy:
  /** The default for every adapter: 6 attempts, 100 ms base, 5 s cap, full jitter. The worst-case
    * total wait is 0.1 + 0.2 + 0.4 + 0.8 + 1.6 = 3.1 s before the sixth attempt.
    */
  val Default: RetryPolicy = RetryPolicy(6, 100.millis, 5.seconds, 1.0)

  /** No retries, for tests and for calls where a retry would be wrong. */
  val NoRetry: RetryPolicy = RetryPolicy(1, Duration.Zero, Duration.Zero, 0.0)

  private[retry] def message(e: Throwable): String =
    val m = Option(e.getMessage).getOrElse("")
    s"${e.getClass.getSimpleName}: $m".take(1000)
