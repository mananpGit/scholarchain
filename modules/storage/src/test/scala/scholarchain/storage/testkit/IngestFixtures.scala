package scholarchain.storage.testkit

import scholarchain.core.config.{DistanceMetric, S3Prefixes, S3VectorsConfig}
import scholarchain.core.model.{TimeWindow, VectorDocumentType}
import scholarchain.storage.dynamodb.Stores
import scholarchain.storage.fakes.{InMemoryKvTable, InMemoryObjectStore, InMemoryVectorStore}
import scholarchain.storage.ingest.*
import scholarchain.storage.ports.{IndexDescription, TableSpec, TextEmbedder, VectorStore}
import scholarchain.storage.provenance.LoadRecorder
import scholarchain.storage.retry.{JitterSource, MonotonicClock, RetryPolicy, Sleeper}
import scholarchain.storage.s3.S3Layout
import scholarchain.storage.vectors.VectorMetadataCodec
import scholarchain.storage.orThrow

import java.time.Instant

/** In-memory environment for the embedding queue and the ingestion driver: object store, vector
  * store with the five indexes declared (as Terraform creates them), DynamoDB fakes, layout and
  * recorder with a stepping clock.
  */
final class IngestEnv(val dimension: Int = 8):
  given Sleeper = _ => ()
  given JitterSource = JitterSource.fixed(0.0)

  val Commit = "0123456789abcdef0123456789abcdef01234567"
  val tables = scala.collection.mutable.Map.empty[String, InMemoryKvTable]
  def tableFor(spec: TableSpec) = tables.getOrElseUpdate(spec.logicalName, InMemoryKvTable(spec))
  val stores: Stores = Stores.from(tableFor)
  val objects = InMemoryObjectStore(Records.TextBucket)
  val layout = S3Layout(
    S3Prefixes("raw", "curated", "graph", "semantic-context", "reports", "logs")
  )
  val vectorsConfig = S3VectorsConfig(
    "example-vectors",
    VectorDocumentType.values.map(t => t -> t.defaultIndexName).toMap,
    dimension,
    DistanceMetric.Cosine
  )
  val vectors = InMemoryVectorStore()
  VectorDocumentType.values.foreach(t =>
    vectors.declare(
      IndexDescription(
        t.defaultIndexName,
        dimension,
        "cosine",
        VectorMetadataCodec.NonFilterableKeys.toSet,
        Some("float32"),
        Some("ENHANCED")
      )
    )
  )
  var now: Instant = Instant.parse("2026-11-19T10:00:00Z")
  val recorder = LoadRecorder(
    objects,
    layout,
    stores.runLedger,
    stores.artifacts,
    () => { now = now.plusSeconds(1); now }
  )
  val queue = EmbeddingQueue(objects, layout, vectorsConfig, recorder)

  /** A clock that advances 1 ms per reading, so throughput is finite and positive. */
  val clock: MonotonicClock = new MonotonicClock:
    private var t = 0L
    def nanos(): Long = { t += 1000000L; t }

  def driver(
      embedder: TextEmbedder,
      options: IngestOptions = IngestOptions(attemptBackoff = RetryPolicy.NoRetry),
      store: VectorStore = vectors
  ): VectorIngestionDriver =
    VectorIngestionDriver(
      objects,
      store,
      embedder,
      layout,
      vectorsConfig,
      recorder,
      options,
      clock,
      () => now
    )

  def request(label: String = "all", maxPerShard: Int = 3): EnqueueRequest =
    EnqueueRequest(
      "dblp",
      Commit,
      Seq("s3://example-runtime-bucket/semantic-context/profile-source/run-x/source-manifest.json"),
      "sha256:" + "a" * 64,
      "renderer-v1",
      label,
      maxPerShard
    )

  def enqueue(docs: Seq[RenderedDocument], maxPerShard: Int = 3, label: String = "all") =
    queue.enqueue(request(label, maxPerShard), docs).orThrow

object IngestFixtures:
  val Baseline: TimeWindow = TimeWindow(1000, 2027)

  def researcherDoc(name: String, text: String, window: TimeWindow = TimeWindow(2016, 2020)) =
    val r = FixtureIds.res(name).value
    RenderedDocument(
      VectorFacets(
        VectorDocumentType.ResearcherProfile,
        r,
        Some(r),
        Some("com-7"),
        window,
        Seq(FixtureIds.topic("t1").value),
        Seq(FixtureIds.inst("i1").value),
        "dblp"
      ),
      0,
      text,
      s"s3://example-runtime-bucket/semantic-context/profile-source/run-x/researcher-facts/part-00000.jsonl#$r"
    )

  def workDoc(name: String, text: String) =
    val w = FixtureIds.work(name).value
    RenderedDocument(
      VectorFacets(VectorDocumentType.PaperAbstract, w, None, None, Baseline, Nil, Nil, "dblp"),
      0,
      text,
      s"s3://example-runtime-bucket/semantic-context/profile-source/run-x/work-facts/part-00000.jsonl#$w"
    )

  /** `n` researcher documents with distinct texts. */
  def researchers(n: Int, prefix: String = "r"): Seq[RenderedDocument] =
    (1 to n).map(i =>
      researcherDoc(s"$prefix$i", s"Profile of researcher $prefix$i: graph mining.")
    )
