package scholarchain.storage.loader

import scholarchain.core.model.{Provenance, RunStatus}
import scholarchain.core.wire.Wire
import scholarchain.storage.ingest.*
import scholarchain.storage.orThrow
import scholarchain.storage.testkit.FixtureIds.*
import scholarchain.storage.testkit.{FixtureExport, IngestEnv}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

/** Profile-source extraction from the fixture export (real Parquet, read by the production reader):
  * the five record types, the bounded slice and full mode, rejections, bounded shards, the source
  * manifest that rag reads, idempotent re-runs, and provenance.
  */
class ProfileSourceExtractSuite extends munit.FunSuite:
  private lazy val dir =
    val d = Files.createTempDirectory("profile-source")
    FixtureExport.build(d)
    d

  private val subset: ProfileSlice.Subset = ProfileSlice.Subset(
    "test-subset",
    Set("alice", "bob", "carol").map(res(_).value),
    Set("w1", "w2", "w3").map(work(_).value)
  )

  private def run(env: IngestEnv, slice: ProfileSlice, maxPerShard: Int = 5000) =
    val m = FixtureExport.manifest(dir.resolve(s"_m-${System.nanoTime()}"))
    val reader = ParquetExportReader.open(ExportRoot.parse(dir.toString).orThrow, m).orThrow
    try
      ProfileSourceExtract(reader, m, env.objects, env.layout, env.recorder)
        .run(
          ProfileSourceRequest(slice, "dblp", env.Commit, Actual, maxRecordsPerShard = maxPerShard)
        )
    finally reader.close()

  test("subset: five record types, rejections recorded, manifest and shards readable by rag") {
    val env = IngestEnv()
    val r = run(env, subset).orThrow
    val m = r.manifest
    assertEquals(m.slice.mode, "subset")
    assertEquals(m.slice.researcherCount, Some(3))
    val store = ProfileSourceStore(env.objects)
    assertEquals(store.manifest(r.manifestUri).orThrow, m)
    def recs(t: ProfileSourceType) = store.records(m, t).orThrow
    val researchers = recs(ProfileSourceType.ResearcherFacts).collect { case x: ResearcherFacts =>
      x
    }
    assertEquals(researchers.map(_.researcherId).toSet, Set(res("alice").value, res("bob").value))
    val alice =
      researchers.find(x => x.researcherId == res("alice").value && x.windowStart == 2016).get
    assertEquals(alice.communityId, Some("com-7"))
    assert(alice.displayName.exists(_.startsWith("Alice")))
    assertEquals(alice.institutions.map(_.id), Seq(inst("i1").value))
    val communities = recs(ProfileSourceType.CommunityFacts).collect { case x: CommunityFacts => x }
    assertEquals(communities.map(_.communityId).toSet, Set("com-1", "com-7"))
    val works = recs(ProfileSourceType.WorkFacts).collect { case x: WorkFacts => x }
    val w1 = works.find(_.workId == work("w1").value).get
    assert(w1.title.exists(_.contains("Quoted")))
    assertEquals(w1.authors.map(_.researcherId).take(2), Seq(res("alice").value, res("bob").value))
    assertEquals(w1.citationCount, None)
    assertEquals((w1.windowStart, w1.windowEnd), (1000, 2027))
    val paths = recs(ProfileSourceType.CollaborationPathFacts).collect {
      case x: CollaborationPathFacts => x
    }
    assert(paths.exists(_.pairId == "pair-01"), paths.map(_.pairId).toString)
    assert(
      paths.forall(p => subset.researcherIds(p.source.id) || subset.researcherIds(p.target.id))
    )
    val ti = recs(ProfileSourceType.TopicInstitutionFacts).collect {
      case x: TopicInstitutionFacts => x
    }
    assert(ti.exists(x => x.subjectKind == "topic" && x.subjectId == topic("t1").value))
    assert(ti.exists(x => x.subjectKind == "institution" && x.subjectId == inst("i1").value))
    assert(ti.forall(_.countScope == "slice:test-subset"))
    // carol's metrics row has a negative publication count: rejected with its reason, not dropped.
    assert(
      r.rejected.exists(x =>
        x.source == "researcher_metrics" && x.reasons.head.startsWith("negative-metric")
      )
    )
    assertEquals(m.rejectedRecords, r.rejected.size)
    assert(
      env.objects.keyOf(m.rejectedUri.get).get.startsWith("reports/storage-profile-source/run-")
    )
    assertEquals(m.counts.values.sum, m.shards.map(_.records).sum)
  }

  test("shards are bounded and keyed under semantic-context/profile-source/run-<hex>/<type>/") {
    val env = IngestEnv()
    val r = run(env, subset, maxPerShard = 1).orThrow
    assert(r.manifest.shards.forall(_.records == 1))
    r.manifest.shards.foreach { s =>
      assert(
        s.key.matches(
          s"semantic-context/profile-source/run-[0-9a-f]{32}/${s.sourceType.wire}/part-\\d{5}\\.jsonl"
        ),
        s.key
      )
    }
  }

  test("re-run of the same request writes nothing; provenance cites the export and the counts") {
    val env = IngestEnv()
    val first = run(env, subset).orThrow
    val size = env.objects.size
    val again = run(env, subset).orThrow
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
    assert(
      prov.inputUris.forall(_.startsWith(Actual.replace("s3a://", "s3://"))),
      prov.inputUris.toString
    )
    assertEquals(prov.manifestChecksum, Some(first.manifest.exportManifestSha256))
    assertEquals(prov.outputRecordCount, first.manifest.counts.values.sum.toLong)
    assertEquals(prov.rejectedRecordCount, first.rejected.size.toLong)
    assert(prov.inputRecordCount > 0)
  }

  test("full mode reads every researcher, and is a different run from the subset") {
    val env = IngestEnv()
    val sub = run(env, subset).orThrow
    val full = run(env, ProfileSlice.Full).orThrow
    assertNotEquals(full.manifest.runId, sub.manifest.runId)
    assertEquals(full.manifest.slice.mode, "full")
    val ids = ProfileSourceStore(env.objects)
      .records(full.manifest, ProfileSourceType.ResearcherFacts)
      .orThrow
      .map(_.entityId)
      .toSet
    assert(ids.contains(res("gina").value), ids.toString)
  }

  test("the Neptune subset slice is read from the prepared node files") {
    val d = Files.createTempDirectory("neptune-prep")
    Files.createDirectories(d.resolve("nodes"))
    Files.writeString(
      d.resolve("nodes/researcher.csv"),
      s""":ID,:LABEL,displayName:String\n"${res("alice").value}","RESEARCHER","Alice, Jr."\n"""
    )
    Files.writeString(
      d.resolve("nodes/work.csv"),
      s""":ID,:LABEL\n"${work("w1").value}","WORK"\n"""
    )
    val s = ProfileSlice.fromNeptunePrep(d).orThrow
    assertEquals(s.researcherIds, Set(res("alice").value))
    assertEquals(s.workIds, Set(work("w1").value))
    assert(ProfileSlice.fromNeptunePrep(d.resolve("missing")).isLeft)
  }
