package scholarchain.storage.vectors

import scholarchain.storage.StorageError
import scholarchain.storage.ports.{MetadataFilter, VectorStore}
import scholarchain.storage.retry.{MonotonicClock, RateLimiter}

/** Latency of a bounded series of `VectorStore.query` calls on one index. Times are wall time
  * around each call as seen by the caller (including the adapter's own retries), in
  * milliseconds. Percentiles use the nearest-rank method over successful calls only; failed calls
  * are counted in `errors` with their messages (at most 20 kept).
  */
final case class LatencySummary(
    index: String,
    topK: Int,
    filtered: Boolean,
    queries: Int,
    succeeded: Int,
    errors: Int,
    p50Millis: Option[Double],
    p95Millis: Option[Double],
    maxMillis: Option[Double],
    meanHits: Double,
    errorMessages: Seq[String]
):
  def toJson: ujson.Obj = ujson.Obj(
    "index" -> index,
    "topK" -> topK,
    "filtered" -> filtered,
    "queries" -> queries,
    "succeeded" -> succeeded,
    "errors" -> errors,
    "p50Millis" -> p50Millis.fold[ujson.Value](ujson.Null)(ujson.Num(_)),
    "p95Millis" -> p95Millis.fold[ujson.Value](ujson.Null)(ujson.Num(_)),
    "maxMillis" -> maxMillis.fold[ujson.Value](ujson.Null)(ujson.Num(_)),
    "meanHits" -> meanHits,
    "errorMessages" -> ujson.Arr.from(errorMessages.map(ujson.Str(_)))
  )

/** Times `VectorStore.query` for rag's smoke tests and the runbook. Bounded: at most
  * [[QueryLatencySampler.MaxQueries]] queries per call and an optional rate limit, so it cannot
  * become an unbounded load test (a larger profile is an expensive-scale change).
  */
object QueryLatencySampler:
  val MaxQueries: Int = 200
  val MaxTopK: Int = 100

  /** Nearest-rank percentile `p` (0 < p <= 1) of a non-empty sorted sequence. */
  def percentile(sorted: IndexedSeq[Double], p: Double): Double =
    require(sorted.nonEmpty, "percentile of an empty sample")
    require(p > 0.0 && p <= 1.0, "p must be in (0, 1]")
    sorted(math.min(sorted.size - 1, math.max(0, math.ceil(p * sorted.size).toInt - 1)))

  def sample(
      store: VectorStore,
      index: String,
      queries: Seq[Array[Float]],
      topK: Int,
      filter: Option[MetadataFilter] = None,
      clock: MonotonicClock = MonotonicClock.system,
      limiter: Option[RateLimiter] = None
  ): Either[StorageError, LatencySummary] =
    if queries.isEmpty || queries.size > MaxQueries then
      Left(StorageError.Unsupported(s"queries must number 1 to $MaxQueries, got ${queries.size}"))
    else if topK < 1 || topK > MaxTopK then
      Left(StorageError.Unsupported(s"topK must be 1 to $MaxTopK, got $topK"))
    else
      val times = Vector.newBuilder[Double]
      val errors = Vector.newBuilder[String]
      var hits = 0L
      var ok = 0
      queries.foreach { q =>
        limiter.foreach(_.acquire())
        val start = clock.nanos()
        val r =
          try store.query(index, q, topK, filter)
          catch
            case scala.util.control.NonFatal(e) =>
              Left(
                StorageError.ServiceFailure(
                  "query",
                  s"${e.getClass.getSimpleName}: ${e.getMessage}"
                )
              )
        val ms = (clock.nanos() - start) / 1e6
        r match
          case Right(hs) =>
            times += ms
            hits += hs.size
            ok += 1
          case Left(e) => errors += e.describe.take(300)
      }
      val sorted = times.result().sorted
      val errs = errors.result()
      Right(
        LatencySummary(
          index,
          topK,
          filter.isDefined,
          queries.size,
          ok,
          errs.size,
          Option.when(sorted.nonEmpty)(percentile(sorted, 0.50)),
          Option.when(sorted.nonEmpty)(percentile(sorted, 0.95)),
          sorted.lastOption,
          if ok == 0 then 0.0 else hits.toDouble / ok,
          errs.take(20)
        )
      )
