package scholarchain.storage.loader

import scholarchain.core.model.{Provenance, RunStatus, TimeWindow}
import scholarchain.core.wire.Wire
import scholarchain.storage.orThrow
import scholarchain.storage.ports.collab.NeighbourCommunity
import scholarchain.storage.snapshot.{SnapshotCollaboration, SnapshotKind}
import scholarchain.storage.testkit.FixtureIds.*
import scholarchain.storage.testkit.{FixtureExport, IngestEnv}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

/** Collaboration snapshot extraction from the fixture export (real Parquet, read by the production
  * reader), loaded back by the runtime adapter: directory entries with institution names,
  * communities with neighbours from `cross_community_edge` (window-local labels respected),
  * researcher metrics, rejections, bounded parts, idempotent re-runs and provenance.
  */
class CollaborationSnapshotExtractSuite extends munit.FunSuite:
  private lazy val dir =
    val d = Files.createTempDirectory("collaboration-snapshot")
    FixtureExport.build(
      d,
      tables = FixtureExport.Tables ++ Seq("community", "cross_community_edge")
    )
    d

  private val subset: ProfileSlice.Subset = ProfileSlice.Subset(
    "test-subset",
    Set("alice", "bob", "carol").map(res(_).value),
    Set.empty
  )

  private def run(env: IngestEnv, maxPerPart: Int = 5000) =
    val m = FixtureExport.manifest(dir.resolve(s"_m-${System.nanoTime()}"))
    val reader = ParquetExportReader.open(ExportRoot.parse(dir.toString).orThrow, m).orThrow
    try
      CollaborationSnapshotExtract(reader, m, env.objects, env.layout, env.recorder)
        .run(
          CollaborationSnapshotRequest(
            subset,
            "dblp",
            env.Commit,
            Actual,
            maxRecordsPerPart = maxPerPart
          )
        )
    finally reader.close()

  test("snapshot: directory, communities with neighbours, metrics; loadable by the runtime") {
    val env = IngestEnv()
    val r = run(env).orThrow
    val s = SnapshotCollaboration.load(env.objects, r.manifestKey).orThrow
    // Directory: alice and bob; carol has no anchorKey and is rejected with the reason.
    // The export's display name; the lookup normalises it the same way (core personName).
    val alice = s.exact("Alice \"Al\" Smith, Jr.", 10).orThrow
    assertEquals(alice.map(_.researcherId), Seq(res("alice")))
    assertEquals(alice.head.institutionIds, Seq(inst("i1")))
    assertEquals(alice.head.institutionNames, Seq("Example University"))
    assertEquals((alice.head.anchorSource, alice.head.anchorKey), ("dblp", "homepages/alice"))
    assertEquals(s.exact("bob jones", 5).orThrow.map(_.researcherId), Seq(res("bob")))
    assertEquals(s.directoryCount, 2)
    assert(
      r.rejected.exists(x => x.source == "researcher" && x.reasons.head == "missing-anchorKey"),
      r.rejected.toString
    )
    // Communities: only the slice's (ID, window) pairs; neighbours from cross edges.
    val c7 = s.community("com-7", TimeWindow(2016, 2020)).orThrow.get
    assertEquals(c7.neighbours, Seq(NeighbourCommunity("com-9", 2), NeighbourCommunity("com-3", 1)))
    assertEquals(c7.crossCommunityEdgeCount, Some(3L))
    assertEquals((c7.size, c7.internalEdgeCount, c7.componentId), (2L, Some(1L), Some("comp-7")))
    assertEquals(c7.algorithm, "label-propagation")
    val c1 = s.community("com-1", TimeWindow(1000, 2027)).orThrow.get
    assertEquals(c1.neighbours, Seq(NeighbourCommunity("com-2", 1)))
    // com-7 in 2011-2015 is another community (labels are window-local); com-9 has no slice member.
    assertEquals(s.community("com-7", TimeWindow(2011, 2015)), Right(None))
    assertEquals(s.community("com-9", TimeWindow(2016, 2020)), Right(None))
    assertEquals(s.communityCount, 2)
    // Metrics: alice (two windows) and bob; carol's negative count is rejected; gina is outside.
    assertEquals(s.metricCount, 3)
    val top = s.top("publicationCount", TimeWindow(1000, 2027), 10).orThrow
    assertEquals(top.map(_.researcherId), Seq(res("bob"), res("alice")))
    assertEquals(top.find(_.researcherId == res("alice")).flatMap(_.communityId), Some("com-1"))
    assert(r.rejected.exists(_.source == "researcher_metrics"), r.rejected.toString)
    assertEquals(
      r.manifest.counts,
      Map("directory-entry" -> 2, "community" -> 2, "researcher-metric" -> 3)
    )
    assertEquals(r.manifest.rejectedRecords, r.rejected.size)
    assertEquals(r.manifest.slice.researcherCount, 3)
  }

  test("parts are bounded and keyed under semantic-context/collaboration-snapshot/run-<hex>/") {
    val env = IngestEnv()
    val r = run(env, maxPerPart = 1).orThrow
    assert(r.manifest.parts.forall(_.records == 1))
    assertEquals(r.manifest.parts.count(_.kind == SnapshotKind.Metric), 3)
    r.manifest.parts.foreach { p =>
      assert(
        p.key.matches(
          s"semantic-context/collaboration-snapshot/run-[0-9a-f]{32}/${p.kind.wire}/part-\\d{5}\\.jsonl"
        ),
        p.key
      )
    }
    assert(SnapshotCollaboration.load(env.objects, r.manifestKey).isRight)
  }

  test("re-run writes nothing; provenance cites the export, the six tables and the counts") {
    val env = IngestEnv()
    val first = run(env).orThrow
    val size = env.objects.size
    val again = run(env).orThrow
    assert(again.alreadyExtracted)
    assertEquals(again.manifest, first.manifest)
    assertEquals(env.objects.size, size)
    assertEquals(first.ledger.status, RunStatus.Succeeded)
    val prov = Wire
      .decode[Provenance](
        new String(
          env.objects.get(env.objects.keyOf(first.ledger.provenanceUri.get).get).orThrow.get,
          UTF_8
        )
      )
      .toOption
      .get
    assertEquals(prov.inputUris.size, CollaborationSnapshotExtract.Tables.size)
    assert(prov.inputUris.forall(_.startsWith(Actual)), prov.inputUris.toString)
    assertEquals(prov.manifestChecksum, Some(first.manifest.exportManifestSha256))
    assertEquals(prov.outputRecordCount, first.manifest.counts.values.sum.toLong)
    assertEquals(prov.rejectedRecordCount, first.rejected.size.toLong)
    assert(prov.inputRecordCount > 0)
  }

  test("main: strict arguments, dry run by default") {
    val ok = CollaborationSnapshotMain
      .parseArgs(
        Seq(
          "--export-root",
          "/tmp/x",
          "--export-manifest",
          "/tmp/m.json",
          "--actual-export-uri",
          Actual,
          "--dataset-id",
          "dblp",
          "--git-commit",
          "0123456789abcdef0123456789abcdef01234567",
          "--subset-dir",
          "/tmp/prep"
        )
      )
      .toOption
      .get
    assert(ok.dryRun)
    assertEquals(ok.maxRecordsPerPart, 5000)
    assert(CollaborationSnapshotMain.parseArgs(Seq("--mode", "full")).isLeft)
    assert(CollaborationSnapshotMain.parseArgs(Seq("--dry-run", "maybe")).isLeft)
    assert(CollaborationSnapshotMain.parseArgs(Seq("--subset-dir")).isLeft)
  }
