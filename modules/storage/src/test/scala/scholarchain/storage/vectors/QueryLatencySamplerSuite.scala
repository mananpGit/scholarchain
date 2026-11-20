package scholarchain.storage.vectors

import scholarchain.core.ids.VectorKey
import scholarchain.storage.StorageError
import scholarchain.storage.ports.*
import scholarchain.storage.retry.MonotonicClock
import scholarchain.storage.orThrow

/** The query-latency sampler: nearest-rank p50/p95/max on a controlled clock, error counting,
  * and the bounds.
  */
class QueryLatencySamplerSuite extends munit.FunSuite:
  /** A store whose i-th query takes `latenciesMs(i)` on the shared fake clock. */
  private final class TimedStore(latenciesMs: Seq[Long], failAt: Set[Int] = Set.empty)
      extends VectorStore:
    var now = 0L
    var i = 0
    val clock: MonotonicClock = () => now
    def put(index: String, vectors: Seq[VectorRecord]) = Right(())
    def get(index: String, keys: Seq[VectorKey]) = Right(Nil)
    def describe(index: String) = Right(None)
    def query(index: String, v: Array[Float], topK: Int, f: Option[MetadataFilter]) =
      now += latenciesMs(i) * 1000000L
      i += 1
      if failAt(i) then Left(StorageError.ServiceFailure("query", "ThrottlingException"))
      else Right(Seq(VectorHit("k", Some(0.1), Left(Nil))))

  private val q = Array(1f, 0f)

  test("p50, p95 and max by nearest rank over successful queries") {
    val s = TimedStore((1L to 20L).toSeq)
    val r = QueryLatencySampler
      .sample(s, "researcher-profile-v1", Seq.fill(20)(q), 5, None, s.clock)
      .orThrow
    assertEquals(r.queries, 20)
    assertEquals(r.succeeded, 20)
    assertEquals(r.p50Millis, Some(10.0))
    assertEquals(r.p95Millis, Some(19.0))
    assertEquals(r.maxMillis, Some(20.0))
    assertEquals(r.meanHits, 1.0)
  }

  test("failed queries are counted with their messages, not timed") {
    val s = TimedStore(Seq(5L, 100L, 7L), failAt = Set(2))
    val r = QueryLatencySampler.sample(s, "ix", Seq.fill(3)(q), 5, None, s.clock).orThrow
    assertEquals((r.succeeded, r.errors), (2, 1))
    assertEquals(r.maxMillis, Some(7.0))
    assert(r.errorMessages.head.contains("ThrottlingException"))
    assertEquals(r.toJson("errors").num, 1.0)
  }

  test("bounded: 1 to 200 queries and topK 1 to 100") {
    val s = TimedStore(Seq.fill(300)(1L))
    assert(QueryLatencySampler.sample(s, "ix", Nil, 5).isLeft)
    assert(QueryLatencySampler.sample(s, "ix", Seq.fill(201)(q), 5).isLeft)
    assert(QueryLatencySampler.sample(s, "ix", Seq(q), 0).isLeft)
    assert(QueryLatencySampler.sample(s, "ix", Seq(q), 101).isLeft)
    assertEquals(s.i, 0, "nothing is queried when the bounds refuse the request")
  }

  test("embedding batches respect both the size and the character limits") {
    assertEquals(
      TextEmbedder.batches(Seq(1, 1, 1, 1, 1), 2, 100),
      Seq(Seq(0, 1), Seq(2, 3), Seq(4))
    )
    assertEquals(
      TextEmbedder.batches(Seq(60, 50, 10, 200), 10, 100),
      Seq(Seq(0), Seq(1, 2), Seq(3))
    )
  }
