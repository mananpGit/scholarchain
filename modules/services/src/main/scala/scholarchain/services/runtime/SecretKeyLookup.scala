package scholarchain.services.runtime

import scholarchain.rag.embedding.{ApiKey, ApiKeyLookup}
import scholarchain.storage.ports.SecretSource

import java.util.concurrent.{CompletableFuture, ExecutionException, Executor, Executors}
import java.util.concurrent.atomic.AtomicReference
import scala.util.control.NonFatal

/** The embedding API key from Secrets Manager (reviews m9 and m-6).
  *
  *   - Fresh: a key younger than `ttlMillis` is returned at once.
  *   - Stale-while-revalidate: a key older than `ttlMillis` but younger than `ttlMillis +
  *     maxStaleMillis` is still returned at once, and one background refresh is started; no
  *     embedding call waits on Secrets Manager while a usable key is held. A failed refresh keeps
  *     the old key until it is too stale.
  *   - No usable key: the caller waits for the lookup. Waiting is on a future, so the job-timeout
  *     interrupt ends the wait at once (the lookup itself runs on the refresher thread).
  *   - Single flight: at most one lookup runs at a time; concurrent callers share its future.
  *   - Negative cache: after a failed lookup, callers without a usable key get `None` for
  *     `negativeTtlMillis` without a new call, and no refresh is started in that time.
  *
  * The key never leaves the [[ApiKey]] wrapper and is never logged.
  */
final class SecretKeyLookup(
    source: SecretSource,
    secretId: String,
    ttlMillis: Long,
    negativeTtlMillis: Long = SecretKeyLookup.NegativeTtlMillis,
    clock: () => Long = () => System.nanoTime() / 1000000L,
    maxStaleMillis: Long = SecretKeyLookup.MaxStaleMillis,
    refresher: Executor = SecretKeyLookup.daemonExecutor
) extends ApiKeyLookup:
  private final case class State(key: Option[ApiKey], keyAt: Long, failedAt: Option[Long])
  private val state = AtomicReference(State(None, Long.MinValue, None))
  private val inflight = AtomicReference[Option[CompletableFuture[Option[ApiKey]]]](None)

  private def fetch(): Option[ApiKey] =
    try source.secretString(secretId).toOption.flatMap(s => ApiKey.of(s.reveal))
    catch case NonFatal(_) => None

  /** The lookup in flight, started if none is. */
  @scala.annotation.tailrec
  private def refresh(): CompletableFuture[Option[ApiKey]] =
    val mine = CompletableFuture[Option[ApiKey]]()
    val current = inflight.get
    if current.isDefined then current.get
    else if inflight.compareAndSet(None, Some(mine)) then
      try
        refresher.execute(() =>
          val k = fetch()
          val now = clock()
          state.updateAndGet(s =>
            k match
              case Some(key) => State(Some(key), now, None)
              case None => s.copy(failedAt = Some(now))
          )
          inflight.set(None)
          mine.complete(k): Unit
        )
      catch
        case NonFatal(_) =>
          inflight.set(None)
          mine.complete(None)
      mine
    else refresh()

  def lookup(): Option[ApiKey] =
    val now = clock()
    val s = state.get
    def recentlyFailed = s.failedAt.exists(at => now - at < negativeTtlMillis)
    s.key match
      case Some(k) if now - s.keyAt < ttlMillis => Some(k)
      case Some(k) if now - s.keyAt < ttlMillis + maxStaleMillis =>
        if !recentlyFailed then refresh(): Unit
        Some(k)
      case _ if recentlyFailed => None
      case _ =>
        try refresh().get()
        catch
          case _: InterruptedException =>
            Thread.currentThread().interrupt()
            None
          case _: ExecutionException => None

  override def toString: String = "SecretKeyLookup(<redacted>)"

object SecretKeyLookup:
  val NegativeTtlMillis: Long = 30 * 1000L

  /** How long past its TTL a key is still served while a refresh runs. */
  val MaxStaleMillis: Long = 10 * 60 * 1000L

  lazy val daemonExecutor: Executor = Executors.newSingleThreadExecutor(r =>
    val t = Thread(r, "scholarchain-embedding-key-refresh")
    t.setDaemon(true)
    t
  )
