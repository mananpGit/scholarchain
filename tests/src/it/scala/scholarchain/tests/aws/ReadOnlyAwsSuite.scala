package scholarchain.tests.aws

import com.typesafe.config.Config
import scholarchain.core.config.{
  AwsConfig,
  ConfigLoader,
  DynamoDbTables,
  RequestPathConfig,
  S3Config,
  S3VectorsConfig
}
import scholarchain.core.ids.{ResearcherId, StableHash, VectorKey}
import scholarchain.core.model.{TimeWindow, VectorDocumentType}
import scholarchain.storage.runtime.RequestPathReads

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import scala.util.Try

/** Runbook section A (test-engineer): read-only checks against resources that already exist from
  * the Phase 7 and Phase 8 live runs (S3 Vectors indexes, the runtime S3 bucket, DynamoDB tables).
  * Results of a run are labelled REAL-AWS.
  *
  * Gate: the shared [[AwsGuardedSuite]] guard. Every test is skipped before its body runs, so
  * before any configuration is read or client is built, unless `SCHOLARCHAIN_TESTS_AWS_IT=1`.
  * `sbt check` compiles this file (It/compile) and never runs it. Credentials come only from the
  * AWS SDK default chain (the human sets `AWS_PROFILE` to the approved read-only profile).
  * Resource names come from the normal ScholarChain configuration (environment variables or the
  * external config file), never from this file.
  *
  * Required when the gate is open: `SCHOLARCHAIN_TESTS_AWS_EXPECTED_MODEL_VERSION`, the embedding
  * model version every sampled vector must carry (A0 and A2 fail if it is missing or blank).
  * Optional: `SCHOLARCHAIN_TESTS_AWS_PROBE_RESEARCHER_ID` (A4 is skipped without it).
  *
  * What A2 shows: the top-3 hits of one locally built probe vector per index decode, are unique,
  * and carry the expected model version. It samples; it does not prove that every vector in an
  * index has one model version.
  *
  * Read-only: S3 Vectors GetIndex, QueryVectors, GetVectors; S3 GetObject (size-capped); DynamoDB
  * GetItem. No write, no delete, no embedding or model call: the query vector is built locally.
  * Bounds per index: A1 one GetIndex; A2 one QueryVectors of topK 3 and one GetVectors request of
  * at most 6 keys (the at most 3 hit keys, each sent twice, to check that a duplicated key comes
  * back once); A3 one QueryVectors of topK 3 and at most 3 S3 reads of at most 64 KiB. A4 at most
  * 1 DynamoDB GetItem in total.
  */
class ReadOnlyAwsSuite extends AwsGuardedSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(120, "s")

  private val ProbeResearcher = "SCHOLARCHAIN_TESTS_AWS_PROBE_RESEARCHER_ID"
  private val ExpectedModel = "SCHOLARCHAIN_TESTS_AWS_EXPECTED_MODEL_VERSION"
  private val MaxBytes = 64L * 1024
  private val TopK = 3

  private lazy val config: Config =
    ConfigLoader
      .load(sys.env, p => Try(Files.readString(Paths.get(p))).toEither.left.map(_.getMessage))
      .fold(e => fail(s"configuration: $e"), identity)

  private def section[A](name: String)(f: Config => Either[List[?], A]): A =
    f(config).fold(e => fail(s"$name configuration: ${e.mkString("; ")}"), identity)

  private lazy val aws = section("aws")(AwsConfig.from)
  private lazy val vectorsCfg = section("s3-vectors")(S3VectorsConfig.from)
  private lazy val s3Cfg = section("s3")(S3Config.from)
  private lazy val tables = section("dynamodb")(DynamoDbTables.from)
  private lazy val rp = section("request-path")(RequestPathConfig.from)

  private def ok[A](what: String)(e: Either[?, A]): A = e.fold(x => fail(s"$what: $x"), identity)

  /** The required expected model version; fails the calling test when missing or blank. */
  private def expectedModelVersion(): String =
    sys.env
      .get(ExpectedModel)
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse(
        fail(
          s"$ExpectedModel is required when ${AwsGate.EnvVar}=1: set it to the embedding model " +
            "version the indexes were built with"
        )
      )

  /** A deterministic unit vector, built locally (no embedding call). */
  private def probeVector(dim: Int): Array[Float] =
    val v = Array.tabulate(dim)(i => ((i % 7) - 3).toFloat)
    val n = math.sqrt(v.map(x => x * x).sum.toDouble).toFloat
    v.map(_ / n)

  test("A0 required inputs: the expected embedding model version is set") {
    expectedModelVersion(): Unit
  }

  test("A1 S3 Vectors: every configured index exists with the configured dimension and metric") {
    val port = ok("vector store")(RequestPathReads.vectorStore(aws, vectorsCfg, rp))
    try
      VectorDocumentType.all.foreach { t =>
        val name = vectorsCfg.indexFor(t)
        val d = ok(s"describe ${t.wire}")(port.port.describe(name))
        assert(d.isDefined, s"index for ${t.wire} is missing")
        assertEquals(d.get.dimension, vectorsCfg.dimension, t.wire)
        assertEquals(d.get.distanceMetric, vectorsCfg.distanceMetric.wire, t.wire)
      }
    finally port.close()
  }

  test("A2 S3 Vectors: sampled top-3 hits decode, carry the expected model version, keys unique") {
    val expected = expectedModelVersion()
    val port = ok("vector store")(RequestPathReads.vectorStore(aws, vectorsCfg, rp))
    try
      VectorDocumentType.all.foreach { t =>
        val name = vectorsCfg.indexFor(t)
        val hits = ok(s"query ${t.wire}")(
          port.port.query(name, probeVector(vectorsCfg.dimension), TopK, None)
        )
        assert(
          hits.nonEmpty,
          s"${t.wire}: the probe query on index $name returned 0 hits, so nothing was checked"
        )
        assert(hits.size <= TopK, s"${t.wire}: ${hits.size} hits for topK $TopK")
        assertEquals(hits.map(_.key).distinct.size, hits.size, s"${t.wire}: duplicate keys")
        val metas = hits.map(h => h.metadata.fold(e => fail(s"${t.wire} ${h.key}: $e"), identity))
        val versions = metas.map(_.embeddingModelVersion).distinct
        assertEquals(versions.size, 1, s"${t.wire}: sampled hits carry mixed versions $versions")
        assertEquals(versions.head, expected, s"${t.wire}: stale or unexpected model version")
        // Each hit key is sent twice; a duplicated key must come back once.
        val keys = hits.map(h => ok("vector key")(VectorKey.parse(h.key)))
        val got = ok(s"get ${t.wire}")(port.port.get(name, keys ++ keys))
        assertEquals(got.map(_.key).sorted, hits.map(_.key).sorted, t.wire)
      }
    finally port.close()
  }

  test("A3 S3: each hit's text object is at most 64 KiB and matches its textSha256") {
    val vectors = ok("vector store")(RequestPathReads.vectorStore(aws, vectorsCfg, rp))
    val objects = ok("object store")(RequestPathReads.objects(aws, s3Cfg, rp))
    try
      VectorDocumentType.all.foreach { t =>
        val name = vectorsCfg.indexFor(t)
        val hits = ok(s"query ${t.wire}")(
          vectors.port.query(name, probeVector(vectorsCfg.dimension), TopK, None)
        )
        assert(
          hits.nonEmpty,
          s"${t.wire}: the probe query on index $name returned 0 hits, so nothing was checked"
        )
        val failures = hits.collect { case h if h.metadata.isLeft => s"${h.key}: ${h.metadata}" }
        assertEquals(
          failures.size,
          0,
          s"${t.wire}: ${failures.size} of ${hits.size} hits have metadata that does not decode: " +
            failures.mkString("; ")
        )
        hits.flatMap(_.metadata.toOption).foreach { m =>
          val key = objects.port.keyOf(m.textUri)
          assert(key.isDefined, s"${t.wire}: textUri is not in the configured runtime bucket")
          val bytes = ok(s"getAtMost ${t.wire}")(objects.port.getAtMost(key.get, MaxBytes))
          assert(bytes.isDefined, s"${t.wire}: text object missing")
          assertEquals(StableHash.textSha256(new String(bytes.get, UTF_8)), m.textSha256, t.wire)
        }
      }
    finally
      vectors.close()
      objects.close()
  }

  test("A4 DynamoDB: one ResearcherMetricCache read returns a typed result (item or absent)") {
    val id = sys.env.get(ProbeResearcher)
    assume(id.isDefined, s"$ProbeResearcher is not set; A4 skipped")
    val rid = ok("researcher id")(ResearcherId.parse(id.get))
    val port = ok("metric cache")(RequestPathReads.metricCache(aws, tables, rp))
    try
      val r = port.port.get(rid, TimeWindow(1000, 2027))
      assert(r.isRight, s"metric cache read failed: $r")
    finally port.close()
  }
