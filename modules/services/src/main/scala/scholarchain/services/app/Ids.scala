package scholarchain.services.app

import java.security.SecureRandom
import java.time.Instant

/** Server-generated identifiers. Clients never supply a request, query or job ID: the workflow
  * audit is create-once by `queryId`, so a client-chosen ID could collide with, or probe, another
  * client's audit record.
  *
  * Shapes (all match the workflow's `requestId` rule `[A-Za-z0-9_-]{8,128}`):
  *   - `req_<32 hex>`: one HTTP request (`X-Request-Id`);
  *   - `qry_<32 hex>`: one query (the workflow `requestId` and the audit key);
  *   - `job_<32 hex>`: the job that runs the query;
  *   - `trc_<32 hex>`: a trace ID, when the client sent none.
  */
trait IdGenerator:
  def requestId(): String
  def queryId(): String
  def jobId(): String
  def traceId(): String

object IdGenerator:
  val RequestIdShape: scala.util.matching.Regex = "^req_[0-9a-f]{32}$".r
  val QueryIdShape: scala.util.matching.Regex = "^qry_[0-9a-f]{32}$".r
  val JobIdShape: scala.util.matching.Regex = "^job_[0-9a-f]{32}$".r

  /** 128 random bits per ID from [[SecureRandom]]. */
  def secure(): IdGenerator = new IdGenerator:
    private val random = SecureRandom()
    private def hex(): String =
      val b = new Array[Byte](16)
      random.nextBytes(b)
      b.map(x => f"${x & 0xff}%02x").mkString
    def requestId(): String = "req_" + hex()
    def queryId(): String = "qry_" + hex()
    def jobId(): String = "job_" + hex()
    def traceId(): String = "trc_" + hex()

  /** Sequential IDs (tests): `req_000..1`, `qry_000..1`, ... */
  def sequential(): IdGenerator = new IdGenerator:
    private val n = java.util.concurrent.atomic.AtomicLong(0)
    private def next(prefix: String) = f"$prefix%s_${n.incrementAndGet()}%032x"
    def requestId(): String = next("req")
    def queryId(): String = next("qry")
    def jobId(): String = next("job")
    def traceId(): String = next("trc")

/** Time sources: a monotonic millisecond clock for timeouts and breakers, and wall time for the
  * timestamps the API reports.
  */
trait ServiceClock:
  def monotonicMillis(): Long
  def now(): Instant

object ServiceClock:
  val system: ServiceClock = new ServiceClock:
    def monotonicMillis(): Long = System.nanoTime() / 1000000L
    def now(): Instant = Instant.now()

/** A clock the tests move by hand. */
final class ManualClock(start: Instant = Instant.parse("2026-11-22T00:00:00Z"))
    extends ServiceClock:
  private val offset = java.util.concurrent.atomic.AtomicLong(0)
  def monotonicMillis(): Long = offset.get
  def now(): Instant = start.plusMillis(offset.get)
  def advance(millis: Long): Unit = offset.addAndGet(millis)
