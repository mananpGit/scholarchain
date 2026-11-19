package scholarchain.storage.loader

import scholarchain.core.config.S3Prefixes
import scholarchain.core.model.{RunStatus, TimeWindow}
import scholarchain.core.wire.Wire
import scholarchain.storage.dynamodb.{Stores, TableSchemas}
import scholarchain.storage.fakes.{InMemoryKvTable, InMemoryObjectStore}
import scholarchain.storage.ports.*
import scholarchain.storage.provenance.LoadRecorder
import scholarchain.storage.s3.{RunManifest, S3Layout}
import scholarchain.storage.testkit.FixtureExport
import scholarchain.storage.testkit.FixtureIds.*
import scholarchain.storage.{StorageError, orThrow}

import java.nio.file.Files
import java.time.Instant

/** RESOLVES_TO to EntityLinkCache + S3, DERIVED_FROM to S3, windowed metrics to
  * ResearcherMetricCache, with provenance (RunLedger, ArtifactRegistry, `_provenance.json`,
  * `_manifest.json`), mapped evidence pointers, failure recording, and idempotent reloads.
  */
class Phase6LoadsSuite extends munit.FunSuite:
  private val Commit = "0123456789abcdef0123456789abcdef01234567"
  private val windows = Seq(TimeWindow(1000, 2027), TimeWindow(2016, 2020))
  private val researchers = Set("alice", "bob", "carol").map(res(_).value)
  private val works = Set("w1", "w2", "w3").map(work(_).value)

  private lazy val dir =
    val d = Files.createTempDirectory("phase6-loads")
    FixtureExport.build(d)
    d

  private final class Env:
    val tables = scala.collection.mutable.Map.empty[String, InMemoryKvTable]
    def tableFor(spec: TableSpec) = tables.getOrElseUpdate(spec.logicalName, InMemoryKvTable(spec))
    val stores: Stores = Stores.from(tableFor)
    val objects = InMemoryObjectStore("example-runtime-bucket")
    val layout = S3Layout(
      S3Prefixes("raw", "curated", "graph", "semantic-context", "reports", "logs")
    )
    var clock = Instant.parse("2026-11-17T10:00:00Z")
    def recorder(s: Stores = stores) = LoadRecorder(
      objects,
      layout,
      s.runLedger,
      s.artifacts,
      () => { clock = clock.plusSeconds(1); clock }
    )

  private def withReader[A](name: String)(
      f: (ParquetExportReader, scholarchain.storage.phase6.ExportManifest) => A
  ): A =
    val m = FixtureExport.manifest(dir.resolve(name))
    val reader = ParquetExportReader.open(ExportRoot.parse(dir.toString).orThrow, m).orThrow
    try f(reader, m)
    finally reader.close()

  private def load(env: Env, stores: Stores) =
    withReader("_m") { (reader, m) =>
      Phase6Loads(reader, m, stores, env.objects, env.layout, env.recorder(stores))
        .load(researchers, works, windows, 4, "dblp", Commit, Actual)
    }

  test("loads entity links, windowed metrics and lineage, with rejections and full provenance") {
    val env = Env()
    val r = load(env, env.stores).orThrow
    assertEquals(r.entityLinksWritten, 2)
    assertEquals(
      env.stores.entityLinks.get(mnt("m1")).orThrow.map(_.researcherId),
      Some(res("alice"))
    )
    assertEquals(
      env.stores.researcherMetrics.allWindows(res("alice")).orThrow.map(_.window).toSet,
      windows.toSet
    )
    assertEquals(
      env.stores.researcherMetrics
        .get(res("alice"), TimeWindow(2016, 2020))
        .orThrow
        .flatMap(_.communityId),
      Some("com-7")
    )
    assertEquals(r.metricsCreated, 3)
    val sources = r.rejected.map(x => (x.source, x.reasons.head.takeWhile(_ != ':'))).toSet
    assertEquals(
      sources,
      Set(
        ("resolves_to", "edge-id-mismatch"),
        ("researcher_metrics", "invalid-metrics"),
        ("work_member", "malformed-workId")
      )
    )
    // Provenance: ledger succeeded, provenance object valid, artifacts registered.
    assertEquals(r.ledger.status, RunStatus.Succeeded)
    val provKey = env.objects.keyOf(r.ledger.provenanceUri.get).get
    val prov = Wire
      .decode[scholarchain.core.model.Provenance](
        new String(env.objects.get(provKey).orThrow.get, "UTF-8")
      )
      .orThrow2
    assertEquals(prov.runId, r.ledger.runId)
    assertEquals(prov.rejectedRecordCount, 3L)
    assertEquals(prov.gitCommit, Commit)
    assert(prov.manifestChecksum.exists(_.startsWith("sha256:")))
    assert(prov.inputUris.exists(_.endsWith("primary-refined/resolves_to")))
    assert(
      prov.inputUris.forall(_.startsWith(Actual + "/")),
      "provenance names the actual export root"
    )
    assertEquals(env.stores.artifacts.byRun(r.ledger.runId, 10).orThrow.size, 4)
    assertEquals(
      env.stores.runLedger.get(r.ledger.runId).orThrow.map(_.status),
      Some(RunStatus.Succeeded)
    )
    val lineage = new String(
      env.objects.get(r.lineageObjects.find(_._1.contains("derived-from")).get._1).orThrow.get,
      "UTF-8"
    )
    assertEquals(lineage.linesIterator.size, 2)
    assert(lineage.contains(work("w1").value))
  }

  test(
    "provenance: rejection counters, and every manifest entry has a real hash (items digested, no bytes=-1)"
  ) {
    val env = Env()
    val r = load(env, env.stores).orThrow
    val provKey = env.objects.keyOf(r.ledger.provenanceUri.get).get
    val prov = Wire
      .decode[scholarchain.core.model.Provenance](
        new String(env.objects.get(provKey).orThrow.get, "UTF-8")
      )
      .orThrow2
    val counters = prov.counters.map(c => c.name -> c.value).toMap
    assertEquals(counters.get("rejected.resolves_to:edge-id-mismatch"), Some(1L))
    assertEquals(counters.get("rejected.work_member:malformed-workId"), Some(1L))
    val manifestKey = provKey.replace("_provenance.json", "_manifest.json")
    val manifest =
      RunManifest.parse(new String(env.objects.get(manifestKey).orThrow.get, "UTF-8")).orThrow
    assert(
      manifest.entries.forall(e => scholarchain.core.ids.StableHash.isSha256Ref(e.sha256)),
      manifest.entries.toString
    )
    val metricsEntry = manifest.entries.find(_.key == "dynamodb://ResearcherMetricCache").get
    assertEquals((metricsEntry.bytes, metricsEntry.records), (None, Some(3L)))
    val digest = scholarchain.storage.Sha256.ofText(
      env
        .tables("ResearcherMetricCache")
        .all
        .flatMap(_.string(Item.ContentHashAttr))
        .sorted
        .mkString("\n")
    )
    assertEquals(metricsEntry.sha256, digest, "the digest is of the items actually written")
    assert(manifest.entries.filter(_.key.startsWith("s3://")).forall(_.bytes.exists(_ > 0)))
  }

  test(
    "evidence pointers: cached metrics hold the actual export root, never the manifest target root"
  ) {
    val env = Env()
    load(env, env.stores).orThrow
    val stored = env.tables("ResearcherMetricCache").all.flatMap(_.string("maximumTeamWorksUri"))
    assertEquals(
      stored.toSet,
      Set(actual(mturi("alice", 1000, 2027)), actual(mturi("alice", 2016, 2020)))
    )
    assert(stored.forall(!_.contains("scholarchain/phase-06/export/")))
  }

  test(
    "evidence pointers: a maximumTeamWorksUri naming another researcher is rejected, not cached"
  ) {
    val d = Files.createTempDirectory("phase6-team")
    FixtureExport.build(
      d,
      edits = Map(
        "researcher_metrics" -> (_.replace("{{mturi|alice|2016|2020}}", "{{mturi|bob|2016|2020}}"))
      )
    )
    val env = Env()
    val m = FixtureExport.manifest(d.resolve("_mt"))
    val reader = ParquetExportReader.open(ExportRoot.parse(d.toString).orThrow, m).orThrow
    try
      val r = Phase6Loads(reader, m, env.stores, env.objects, env.layout, env.recorder())
        .load(researchers, works, windows, 4, "dblp", Commit, Actual)
        .orThrow
      assert(
        r.rejected.exists(x =>
          x.source == "researcher_metrics" && x.reasons.head
            .startsWith("maximum-team-works-uri-mismatch")
        ),
        r.rejected.toString
      )
      assertEquals(
        env.stores.researcherMetrics.get(res("alice"), TimeWindow(2016, 2020)).orThrow,
        None
      )
    finally reader.close()
  }

  test(
    "nothing durable is written under logs/: rejected records go to reports/ next to the provenance"
  ) {
    val env = Env()
    val r = load(env, env.stores).orThrow
    assertEquals(env.objects.list("logs/", 100).orThrow, Nil, "logs/ expires after 90 days")
    val provKey = env.objects.keyOf(r.ledger.provenanceUri.get).get
    assert(provKey.startsWith("reports/"))
    val prov = Wire
      .decode[scholarchain.core.model.Provenance](
        new String(env.objects.get(provKey).orThrow.get, "UTF-8")
      )
      .orThrow2
    assert(prov.rejectedRecordUris.nonEmpty)
    assert(
      prov.rejectedRecordUris.forall(_.startsWith("s3://example-runtime-bucket/reports/")),
      prov.rejectedRecordUris.toString
    )
    assert(
      prov.rejectedRecordUris.forall(u =>
        env.objects.keyOf(u).flatMap(k => env.objects.get(k).toOption.flatten).isDefined
      )
    )
  }

  test("idempotent reload: a succeeded run is not repeated; a lost ledger rewrites nothing") {
    val env = Env()
    load(env, env.stores).orThrow
    assert(load(env, env.stores).left.exists {
      case StorageError.Conflict(_, _, msg) => msg.contains("already succeeded"); case _ => false
    })
    // Same data stores and bucket, but a fresh ledger and registry (for example a crash before the
    // ledger was written): every data write is a no-op.
    val fresh = scala.collection.mutable.Map.empty[String, InMemoryKvTable]
    val mixed = Stores.from(spec =>
      if spec == TableSchemas.RunLedger || spec == TableSchemas.ArtifactRegistry then
        fresh.getOrElseUpdate(spec.logicalName, InMemoryKvTable(spec))
      else env.tableFor(spec)
    )
    val again = load(env, mixed).orThrow
    assertEquals((again.metricsCreated, again.metricsUpdated, again.metricsUnchanged), (0, 0, 3))
    assert(again.lineageObjects.forall(_._2 == PutOutcome.Unchanged))
    assertEquals(env.tables("EntityLinkCache").size, 2)
  }

  test("a failed load is recorded as failed in the ledger") {
    val env = Env()
    withReader("_m2") { (reader, m) =>
      // A conflicting metric already stored at a newer data version makes the load fail midway.
      env.stores.researcherMetrics
        .put(
          scholarchain.storage.testkit.Records
            .metric(version = 99)
            .copy(researcherId = res("alice"), window = TimeWindow(2016, 2020))
        )
        .orThrow
      val r = Phase6Loads(reader, m, env.stores, env.objects, env.layout, env.recorder())
        .load(researchers, works, windows, 4, "dblp", Commit, Actual)
      assert(r.isLeft)
      val entries = env.tables("RunLedger").all
      assertEquals(entries.flatMap(_.string("status")), Seq("failed"))
    }
  }

  /** A ledger table whose state transitions always fail (an outage of the ledger itself). */
  private final class BrokenFinish(inner: KeyValueTable) extends KeyValueTable:
    def spec = inner.spec
    def put(item: Item, c: WriteCondition) = c match
      case _: WriteCondition.Transition =>
        Left(StorageError.ServiceFailure("dynamodb:PutItem", "simulated outage"))
      case _ => inner.put(item, c)
    def get(k: ItemKey) = inner.get(k)
    def query(p: String, s: Option[String], l: Int, o: SortOrder) = inner.query(p, s, l, o)
    def queryIndex(i: String, p: String, l: Int, o: SortOrder) = inner.queryIndex(i, p, l, o)
    def batchPut(items: Seq[Item]) = inner.batchPut(items)

  test("a failure to record a failure is returned with the original error, never swallowed") {
    val env = Env()
    val stores = Stores.from(spec =>
      if spec == TableSchemas.RunLedger then BrokenFinish(env.tableFor(spec))
      else env.tableFor(spec)
    )
    withReader("_m3") { (reader, m) =>
      env.stores.researcherMetrics
        .put(
          scholarchain.storage.testkit.Records
            .metric(version = 99)
            .copy(researcherId = res("alice"), window = TimeWindow(2016, 2020))
        )
        .orThrow
      Phase6Loads(reader, m, stores, env.objects, env.layout, env.recorder(stores))
        .load(researchers, works, windows, 4, "dblp", Commit, Actual) match
        case Left(StorageError.RecordingFailed(original, ledger)) =>
          assert(original.isInstanceOf[StorageError.Conflict], original.toString)
          assert(ledger.toString.contains("simulated outage"))
        case other => fail(s"expected RecordingFailed, got $other")
    }
  }

  extension [A](e: Either[List[scholarchain.core.CoreError], A])
    private def orThrow2: A = e.fold(x => throw AssertionError(x.toString), identity)
