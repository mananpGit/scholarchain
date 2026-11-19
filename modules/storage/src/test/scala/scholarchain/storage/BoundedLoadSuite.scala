package scholarchain.storage

import scholarchain.core.config.DistanceMetric
import scholarchain.storage.dynamodb.Stores
import scholarchain.storage.fakes.{InMemoryKvTable, InMemoryObjectStore, InMemoryVectorStore}
import scholarchain.storage.ports.IndexDescription
import scholarchain.storage.retry.*
import scholarchain.storage.testkit.FixtureIds
import scholarchain.storage.testkit.Records.*
import scholarchain.storage.vectors.{VectorBatchWriter, VectorDocument, VectorMetadataCodec}

import scala.concurrent.duration.*

/** Bounded local load test of the write paths on the in-memory fakes (no AWS, no Docker).
  *
  * Profile (documented in STORAGE-DESIGN.md, "Bounded load test"):
  *   - vectors: 2,000 items, 1,024 dimensions, batches of 100, rate-limited to 20 PutVectors calls
  *     per second (real clock), so at least 0.95 s and 20 calls;
  *   - DynamoDB: 500 versioned conditional writes to ResearcherMetricCache, then the same 500 again
  *     (idempotent replay);
  *   - hard bound: the whole suite must finish within 60 s.
  * It measures the storage layer's own overhead (validation, hashing, encoding, batching), not
  * service latency. Larger profiles are an expensive-scale change and need human approval.
  */
class BoundedLoadSuite extends munit.FunSuite:
  override val munitTimeout: Duration = 60.seconds

  private val MaxItems = 2000
  private val RatePerSecond = 20.0

  private def pct(xs: Seq[Long], p: Double): Long =
    val s = xs.sorted
    s(math.min(s.size - 1, math.max(0, math.ceil(p * s.size).toInt - 1)))

  test("vectors: 2,000 items at <= 20 PutVectors/s, then an idempotent replay") {
    given Sleeper = Sleeper.real
    given JitterSource = JitterSource.random()
    val v = InMemoryVectorStore()
    v.declare(
      IndexDescription(
        "researcher-profile-v1",
        1024,
        "cosine",
        VectorMetadataCodec.NonFilterableKeys.toSet,
        Some("float32"),
        Some("ENHANCED")
      )
    )
    val o = InMemoryObjectStore(TextBucket)
    val docs = (0 until MaxItems).map { i =>
      val text = s"profile $i"
      val (uri, sha) = VectorBatchWriter
        .storeText(o, s"semantic-context/researcher-profile-v1/run-x/r$i.txt", text)
        .orThrow
      VectorDocument(vectorMetadata(FixtureIds.res(s"load$i"), sha, uri), fakeVector(i))
    }
    val w = VectorBatchWriter(
      v,
      o,
      "semantic-context",
      indexSpec("researcher-profile-v1", 1024, DistanceMetric.Cosine),
      RetryPolicy.Default,
      RateLimiter(RatePerSecond, MonotonicClock.system, Sleeper.real),
      100
    )
    val t0 = System.nanoTime()
    val r = w.write(docs)
    val seconds = (System.nanoTime() - t0) / 1e9
    assertEquals(r.failure, None)
    assertEquals((r.written, r.rejected.size, r.putCalls), (MaxItems, 0, 20))
    assert(seconds >= 0.9, s"rate limit held: $seconds s")
    val t1 = System.nanoTime()
    val replay = w.write(docs)
    assertEquals(replay.failure, None)
    val replaySeconds = (System.nanoTime() - t1) / 1e9
    assertEquals((replay.written, replay.skippedUnchanged), (0, MaxItems))
    println(
      f"bounded-load vectors: items=$MaxItems calls=${r.putCalls} seconds=$seconds%.3f throughput=${MaxItems / seconds}%.0f vectors/s errors=${r.rejected.size}; replay seconds=$replaySeconds%.3f skipped=${replay.skippedUnchanged}"
    )
  }

  test("DynamoDB: 500 conditional writes and an idempotent replay, with latency percentiles") {
    val stores = Stores.from(InMemoryKvTable(_))
    def run(): (Seq[Long], Int) =
      val lat = (0 until 500).map { i =>
        val t = System.nanoTime()
        stores.researcherMetrics
          .put(metric().copy(researcherId = FixtureIds.res(s"load$i")))
          .orThrow
        System.nanoTime() - t
      }
      (lat, 0)
    val (first, _) = run()
    val (second, _) = run()
    println(
      s"bounded-load dynamodb(in-memory): writes=500 p50=${pct(first, 0.5) / 1000}us p95=${pct(first, 0.95) / 1000}us; replay p50=${pct(second, 0.5) / 1000}us errors=0"
    )
    assertEquals(stores.researcherMetrics.allWindows(FixtureIds.res("load0")).orThrow.size, 1)
  }
