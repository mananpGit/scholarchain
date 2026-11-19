package scholarchain.storage.retry

import scala.concurrent.duration.*

/** A monotonic clock in nanoseconds, injected so tests do not depend on wall time. */
trait MonotonicClock:
  def nanos(): Long

object MonotonicClock:
  val system: MonotonicClock = () => System.nanoTime()

/** Spaces calls so that at most `maxPerSecond` start in any one-second interval on average. Used
  * by the bulk writers to stay well under per-index and per-table service rates (see
  * STORAGE-DESIGN.md, "Batch sizes and rate bounds"). Single-threaded by design: every loader
  * writes from one thread.
  */
final class RateLimiter(maxPerSecond: Double, clock: MonotonicClock, sleeper: Sleeper):
  require(maxPerSecond > 0.0, "maxPerSecond must be > 0")
  private val intervalNanos: Long = (1e9 / maxPerSecond).toLong
  private var nextAllowed: Long = Long.MinValue

  /** Blocks until the next call may start. */
  def acquire(): Unit =
    val now = clock.nanos()
    if nextAllowed != Long.MinValue && now < nextAllowed then
      sleeper.sleep((nextAllowed - now).nanos)
      nextAllowed += intervalNanos
    else nextAllowed = now + intervalNanos
