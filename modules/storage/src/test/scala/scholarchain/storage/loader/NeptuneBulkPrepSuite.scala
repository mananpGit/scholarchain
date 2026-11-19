package scholarchain.storage.loader

import scholarchain.core.model.TimeWindow
import scholarchain.storage.neptune.CsvFile
import scholarchain.storage.ports.*
import scholarchain.storage.testkit.FixtureExport
import scholarchain.storage.testkit.FixtureIds.*
import scholarchain.storage.{StorageError, orThrow}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** Neptune bulk-load preparation over the fixture export: subset selection and seeds, ID equality
  * with the Spark/core IDs, COAUTHORED_WITH endpoint and evidence validation, evidence-pointer
  * mapping, CSV format, rejected records, input accounting, and idempotent re-runs.
  */
class NeptuneBulkPrepSuite extends munit.FunSuite:
  private val Commit = "0123456789abcdef0123456789abcdef01234567"
  private val NoTopSeeds = TopMetricSeeds(SeedMetric.Degree, 0)
  private val Policy =
    NeptuneSubsetPolicy(1, 2, 50, Seq(TimeWindow(1000, 2027), TimeWindow(2016, 2020)), NoTopSeeds)

  private lazy val exportDir: Path =
    val d = Files.createTempDirectory("phase6-prep")
    FixtureExport.build(d)
    d

  private def run(
      policy: NeptuneSubsetPolicy = Policy,
      manifest: Path = exportDir.resolve("_manifest/export-manifest.json"),
      actualUri: String = Actual
  ): Either[StorageError, (Path, BulkLoadPrepResult)] =
    val out = Files.createTempDirectory("neptune-out")
    NeptuneBulkPrep()
      .prepare(
        BulkLoadPrepRequest(exportDir.toString, manifest, out, policy, "dblp", Commit, actualUri)
      )
      .map(out -> _)

  private lazy val first = run().orThrow

  private def csvAt(out: Path, rel: String): Seq[Map[String, String]] =
    val rows = CsvFile.parse(new String(Files.readAllBytes(out.resolve(rel)), UTF_8))
    val header = rows.head
    rows.tail.map(r => header.zip(r).toMap)

  private def csv(rel: String) = csvAt(first._1, rel)

  private def rejectedOf(r: BulkLoadPrepResult): Seq[ujson.Value] =
    new String(Files.readAllBytes(r.rejectedRecordsFile), UTF_8).linesIterator
      .filter(_.nonEmpty)
      .map(ujson.read(_))
      .toSeq

  private def rejected = rejectedOf(first._2)

  private def reasonsFor(key: String): Seq[String] =
    rejected.filter(_("key").str == key).flatMap(_("reasons").arr.map(_.str))

  private def manifestWith(edit: String => String): Path =
    val p = Files.createTempDirectory("manifest").resolve("export-manifest.json")
    Files.write(
      p,
      edit(FixtureExport.resource("/fixtures/phase6/export-manifest.json")).getBytes(UTF_8)
    )
    p

  test(
    "subset: seeds from benchmark_pair and path_hop, one capped hop, out-of-subset researchers excluded"
  ) {
    val ids = csv("nodes/researcher.csv").map(_(":ID")).toSet
    val names = Seq("alice", "bob", "carol", "dave", "erin", "frank", "gina", "zed")
    assertEquals(
      names.filter(n => ids(res(n).value)),
      Seq("alice", "bob", "carol", "dave", "erin", "frank")
    )
    assert(!ids.contains(res("gina").value), "gina ranks below the per-researcher cap")
    assertEquals(first._2.counters("subset.seeds"), 5L) // alice, bob, carol, dave, zed
  }

  test(
    "seeds: top-K by the configured metric are added, deduplicated, with reasons in the report"
  ) {
    val (out, r) = run(Policy.copy(topMetric = TopMetricSeeds(SeedMetric.Degree, 1))).orThrow
    assertEquals(r.seeds(res("gina").value), Seq("top-metric:degree"))
    assertEquals(
      r.seeds(res("alice").value),
      Seq("benchmark", "path"),
      "deduplicated across sources"
    )
    assertEquals(r.seeds(res("dave").value), Seq("benchmark"))
    assertEquals(r.seeds.size, 6)
    assert(csvAt(out, "nodes/researcher.csv").exists(_(":ID") == res("gina").value))
    val report = ujson.read(Files.readAllBytes(r.reportFile))
    val listed =
      report("seeds").arr.map(s => s("researcherId").str -> s("reasons").arr.map(_.str).toSeq).toMap
    assertEquals(listed(res("gina").value), Seq("top-metric:degree"))
    assertEquals(report("policy")("topMetric")("k").num, 1.0)
  }

  test(
    "seeds: the default top-metric is degree, 25; seeds over the cap fail instead of truncating"
  ) {
    assertEquals(NeptuneSubsetPolicy.Default.topMetric, TopMetricSeeds(SeedMetric.Degree, 25))
    run(Policy.copy(topMetric = TopMetricSeeds(SeedMetric.Degree, 25), maxResearchers = 4)) match
      case Left(StorageError.Unsupported(msg)) => assert(msg.contains("exceed maxResearchers"), msg)
      case other => fail(s"expected the cap to fail, got $other")
  }

  test("node files carry core IDs, core labels, and baseline metrics; CSV escaping round-trips") {
    val alice = csv("nodes/researcher.csv").find(_(":ID") == res("alice").value).get
    assertEquals(alice(":LABEL"), "RESEARCHER")
    assertEquals(alice("displayName:String"), "Alice \"Al\" Smith, Jr.")
    assertEquals(alice("publicationCount:Long"), "3")
    assertEquals(alice("metricsWindowStart:Int"), "1000")
    assertEquals(alice("communityId:String"), "com-1")
    assertEquals(alice("institutionIds:String"), inst("i1").value)
    assertEquals(alice("maximumTeamWorksUri:String"), actual(mturi("alice", 1000, 2027)))
    val w5 = csv("nodes/work.csv").find(_(":ID") == work("w5").value).get
    assertEquals(w5("title:String"), "Fifth Work\nwith a newline")
    val w2 = csv("nodes/work.csv").find(_(":ID") == work("w2").value).get
    assertEquals(w2("year:Int"), "", "null year is an empty field")
    assertEquals(csv("nodes/work.csv").map(_(":LABEL")).distinct, Seq("WORK"))
    assertEquals(csv("nodes/venue.csv").map(_(":ID")), Seq(ven("v1").value))
    assertEquals(csv("nodes/topic.csv").map(_(":ID")), Seq(topic("t1").value))
    assertEquals(csv("nodes/institution.csv").map(_(":ID")), Seq(inst("i1").value))
  }

  test(
    "COAUTHORED_WITH: one edge per pair and window, canonical endpoints, IDs equal Spark/core IDs"
  ) {
    val edges = csv("edges/coauthored_with.csv")
    val expected = Set(
      ("alice", "bob", 1000, 2027),
      ("bob", "carol", 1000, 2027),
      ("alice", "dave", 1000, 2027),
      ("carol", "erin", 1000, 2027),
      ("dave", "frank", 1000, 2027),
      ("alice", "bob", 2016, 2020)
    )
    assertEquals(edges.map(_(":ID")).toSet, expected.map((a, b, s, e) => coedge(a, b, s, e).value))
    edges.foreach { e =>
      assert(e(":START_ID") < e(":END_ID"), "low researcher ID is the start node")
      assertEquals(e(":TYPE"), "COAUTHORED_WITH")
      assert(
        e("supportingWorksUri:String").endsWith(s"#edgeId=${e(":ID")}"),
        "evidence pointer names this edge"
      )
    }
    val ab = edges.find(_(":ID") == coedge("alice", "bob", 2016, 2020).value).get
    assertEquals(ab("jointPublicationCount:Long"), "3")
    assertEquals(ab("firstCollaborationYear:Int"), "2016")
    assertEquals(ab("lastCollaborationYear:Int"), "2019")
    assertEquals(ab("windowStart:Int"), "2016")
    assertEquals(ab("windowEnd:Int"), "2020")
    assertEquals(ab("policyVersion:String"), "pv1")
    assertEquals(ab("supportingWorksUri:String"), actual(swuri("alice", "bob", 2016, 2020)))
  }

  test(
    "evidence pointers: no stored pointer keeps the manifest target root; originals are provenance only"
  ) {
    val targetRoot = "scholarchain/phase-06/export/"
    def files(dir: Path) =
      Using.resource(Files.walk(dir))(_.iterator.asScala.filter(Files.isRegularFile(_)).toSeq)
    val loadFiles = files(first._1.resolve("nodes")) ++ files(first._1.resolve("edges"))
    loadFiles.foreach { f =>
      val t = new String(Files.readAllBytes(f), UTF_8)
      assert(!t.contains(targetRoot), s"$f still holds a manifest target-root pointer")
    }
    val edges = csv("edges/coauthored_with.csv")
    assert(
      edges.forall(
        _("supportingWorksUri:String").startsWith(
          Actual + "/primary-refined/coauthor_supporting_work/"
        )
      )
    )
    val prov = new String(
      Files.readAllBytes(first._1.resolve(NeptuneBulkPrep.PointerProvenanceFile)),
      UTF_8
    ).linesIterator.map(ujson.read(_)).toSeq
    assertEquals(prov.size, edges.size)
    val ab = prov.find(_("edgeId").str == coedge("alice", "bob", 2016, 2020).value).get
    assertEquals(ab("inputSupportingWorksUri").str, swuri("alice", "bob", 2016, 2020))
    assertEquals(ab("supportingWorksUri").str, actual(swuri("alice", "bob", 2016, 2020)))
    val report = ujson.read(Files.readAllBytes(first._2.reportFile))
    assertEquals(report("pointerMapping")("actualExportRoot").str, Actual)
    assertEquals(
      report("pointerMapping")("manifestTargetRoot").str,
      "s3://example-phase6-bucket/scholarchain/phase-06/export"
    )
  }

  test("evidence pointers: a pointer outside the manifest target root is rejected, never stored") {
    val other = manifestWith(
      _.replace(
        "\"targetUri\": \"s3a://example-phase6-bucket/scholarchain/phase-06/export\"",
        "\"targetUri\": \"s3a://example-phase6-bucket/somewhere-else\""
      )
    )
    val (out, r) = run(manifest = other).orThrow
    assertEquals(csvAt(out, "edges/coauthored_with.csv"), Nil)
    assert(
      rejectedOf(r).exists(
        _("reasons").arr.exists(_.str.startsWith("supporting-works-uri-unmapped"))
      )
    )
    assert(
      rejectedOf(r).exists(x =>
        x("key").str == res("alice").value && x("reasons").arr.exists(
          _.str.startsWith("maximum-team-works-uri-unmapped")
        )
      )
    )
    assert(
      run(actualUri = "s3a://example-phase6-bucket/scholarchain/phase-06/export").isLeft,
      "actual root must differ from targetUri"
    )
    assert(run(actualUri = "/local/path").isLeft)
  }

  test("COAUTHORED_WITH validation rejects bad endpoints, counts, years, and evidence pointers") {
    def key(a: String, b: String, s: Int, e: Int) = s"${coedge(a, b, s, e).value}@$s-$e"
    def has(k: String, prefix: String) =
      assert(
        reasonsFor(k).exists(_.startsWith(prefix)),
        s"$k: expected $prefix in ${reasonsFor(k)}"
      )
    has(key("dave", "zed", 1000, 2027), "endpoint-not-in-load-set")
    has(key("bob", "carol", 2016, 2020), "supporting-works-count-mismatch")
    has(key("carol", "erin", 2016, 2020), "non-positive-joint-publication-count")
    has(key("alice", "dave", 2016, 2020), "first-after-last")
    has(key("bob", "dave", 2016, 2020), "year-outside-window")
    has(key("dave", "erin", 2016, 2020), "malformed-supporting-works-uri")
    has(key("alice", "carol", 2016, 2020), "missing-supporting-works-uri")
    has(key("alice", "erin", 2016, 2020), "supporting-works-uri-mismatch")
    has(key("bob", "erin", 2016, 2020), "non-canonical-pair")
    assertEquals(rejected.count(_("source").str == "coauthor_edge"), 9)
  }

  test("other edges: IDs recomputed, endpoints must be in the load set") {
    val authored = csv("edges/authored.csv")
    assertEquals(authored.size, 8)
    authored.foreach(e => assertEquals(e(":TYPE"), "AUTHORED"))
    assert(authored.exists(_(":ID") == edge("AUTHORED", "res", "alice", "work", "w1").value))
    assert(
      reasonsFor(edge("AUTHORED", "res", "dave", "work", "wmissing").value)
        .exists(_.startsWith("endpoint-not-in-load-set"))
    )
    assert(
      reasonsFor(edge("AUTHORED", "res", "alice", "work", "w1").value)
        .exists(_.startsWith("edge-id-mismatch"))
    )
    assertEquals(csv("edges/published_in.csv").size, 2)
    assertEquals(csv("edges/has_topic.csv").size, 1)
    assertEquals(csv("edges/affiliated_with.csv").map(_("mentionCount:Long")), Seq("1"))
    assert(reasonsFor("pair-03").exists(_.startsWith("malformed-researcher-id")))
  }

  test("a list element with a comma rejects its row with a reason and a count, never silently") {
    assert(reasonsFor(work("w10").value).exists(_.startsWith("list-element-contains-comma: dois")))
    assert(!csv("nodes/work.csv").exists(_(":ID") == work("w10").value))
    assert(
      reasonsFor(edge("AUTHORED", "res", "erin", "work", "w10").value)
        .exists(_.startsWith("endpoint-not-in-load-set"))
    )
    assertEquals(first._2.counters("rejected.work"), 1L)
  }

  test("input accounting counts each distinct row once, even when a table is read twice") {
    val coauthorRows = FixtureExport
      .resource("/fixtures/phase6/rows/coauthor_edge.jsonl")
      .linesIterator
      .count(_.nonEmpty)
    assertEquals(first._2.counters("read.coauthor_edge"), coauthorRows.toLong)
    val readSum = first._2.counters.collect { case (k, v) if k.startsWith("read.") => v }.sum
    assertEquals(first._2.inputRecordCount, readSum)
  }

  test("report: counts, hashes, codec allowlist, and the not-bulk-loaded records") {
    val report = ujson.read(Files.readAllBytes(first._2.reportFile))
    assertEquals(report("rejectedRecordCount").num.toLong, first._2.rejectedRecordCount)
    assertEquals(report("files").arr.size, 10)
    assertEquals(
      report("parquetCodecAllowlist").arr.map(_.str).toSet,
      Set("SNAPPY", "UNCOMPRESSED")
    )
    assertEquals(
      report("notBulkLoaded").obj.keySet.toSet,
      Set("RESOLVES_TO", "DERIVED_FROM", "SUPPORTED_BY")
    )
    assert(first._2.files.forall(_.sha256.startsWith("sha256:")))
  }

  test("idempotent reload: a second run writes byte-identical files") {
    val second = run().orThrow
    assertEquals(second._2.files, first._2.files)
    assertEquals(
      new String(Files.readAllBytes(second._2.rejectedRecordsFile), UTF_8),
      new String(Files.readAllBytes(first._2.rejectedRecordsFile), UTF_8)
    )
  }

  test("hop 0 keeps only the seeds; exceeding the researcher cap fails instead of truncating") {
    val (out, _) = run(Policy.copy(coauthorHops = 0)).orThrow
    val rows =
      CsvFile.parse(new String(Files.readAllBytes(out.resolve("nodes/researcher.csv")), UTF_8)).tail
    assertEquals(rows.map(_.head).toSet, Set("alice", "bob", "carol", "dave").map(res(_).value))
    run(Policy.copy(maxResearchers = 6)) match
      case Left(StorageError.Unsupported(msg)) => assert(msg.contains("human approval"), msg)
      case other => fail(s"expected the cap to fail, got $other")
  }

  test("a manifest missing a required column is refused before any row is read") {
    val p = manifestWith(_.replace("\"supportingWorksUri:string\", ", ""))
    run(manifest = p) match
      case Left(StorageError.InputFailure(_, msg)) =>
        assert(msg.contains("coauthor_edge.supportingWorksUri"), msg)
      case other => fail(s"expected refusal, got $other")
  }

  test("a brotli export is refused for the whole preparation") {
    val d = Files.createTempDirectory("phase6-brotli")
    FixtureExport.build(d, "brotli")
    val out = Files.createTempDirectory("neptune-out")
    val r = NeptuneBulkPrep().prepare(
      BulkLoadPrepRequest(
        d.toString,
        d.resolve("_manifest/export-manifest.json"),
        out,
        Policy,
        "dblp",
        Commit,
        Actual
      )
    )
    assert(r.left.exists(_.toString.contains("CVE-2026-111497")), r.toString)
    assert(!Files.exists(out.resolve("nodes/researcher.csv")), "nothing is written")
  }

  test("the CLI requires the actual export root and parses the seed options") {
    val base = Seq(
      "--export-root",
      "/x",
      "--export-manifest",
      "/m.json",
      "--out",
      "/o",
      "--dataset-id",
      "dblp",
      "--git-commit",
      Commit
    )
    assert(NeptunePrepMain.parseArgs(base).left.exists(_.contains("actual-export-uri")))
    val req = NeptunePrepMain
      .parseArgs(
        base ++ Seq("--actual-export-uri", Actual, "--seed-metric", "bridge", "--seed-top-k", "7")
      )
      .orThrowS
    assertEquals(req.policy.topMetric, TopMetricSeeds(SeedMetric.Bridge, 7))
    assert(
      NeptunePrepMain
        .parseArgs(base ++ Seq("--actual-export-uri", Actual, "--seed-metric", "pagerank"))
        .isLeft
    )
  }

  private def runVariant(edits: Map[String, String => String]): (Path, BulkLoadPrepResult) =
    val d = Files.createTempDirectory("phase6-variant")
    FixtureExport.build(d, edits = edits)
    val out = Files.createTempDirectory("neptune-out")
    NeptuneBulkPrep()
      .prepare(
        BulkLoadPrepRequest(
          d.toString,
          d.resolve("_manifest/export-manifest.json"),
          out,
          Policy,
          "dblp",
          Commit,
          Actual
        )
      )
      .map(out -> _)
      .orThrow

  private def aliceTeamUri(replacement: String): Map[String, String => String] =
    Map("researcher_metrics" -> (_.replace("{{mturi|alice|1000|2027}}", replacement)))

  test("maximumTeamWorksUri: the fragment must name the row's researcher") {
    val (out, r) = runVariant(aliceTeamUri("{{mturi|bob|1000|2027}}"))
    val reasons =
      rejectedOf(r).filter(_("key").str == res("alice").value).flatMap(_("reasons").arr.map(_.str))
    assert(
      reasons.exists(_.startsWith("maximum-team-works-uri-mismatch: fragment researcherId=")),
      reasons.toString
    )
    assert(!csvAt(out, "nodes/researcher.csv").exists(_(":ID") == res("alice").value))
  }

  test("maximumTeamWorksUri: the window must be the row's window, and '..' segments are refused") {
    val (_, r1) = runVariant(aliceTeamUri("{{mturi|alice|2016|2020}}"))
    assert(rejectedOf(r1).exists(_("reasons").arr.exists(_.str.contains("window 2016-2020"))))
    val dotted =
      Target + "/primary-refined/../escape/researcher_max_team_work/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027#researcherId={{res|alice}}"
    val (_, r2) = runVariant(aliceTeamUri(dotted))
    assert(
      rejectedOf(r2).exists(_("reasons").arr.exists(_.str.contains("'..' segment"))),
      rejectedOf(r2).toString
    )
  }

  test("maximumTeamWorksUri: the original manifest value is recorded only as provenance") {
    val prov = new String(
      Files.readAllBytes(first._1.resolve(NeptuneBulkPrep.TeamPointerProvenanceFile)),
      UTF_8
    ).linesIterator.map(ujson.read(_)).toSeq
    val alice = prov.find(_("researcherId").str == res("alice").value).get
    assertEquals(alice("inputMaximumTeamWorksUri").str, mturi("alice", 1000, 2027))
    assertEquals(alice("maximumTeamWorksUri").str, actual(mturi("alice", 1000, 2027)))
    val report = ujson.read(Files.readAllBytes(first._2.reportFile))
    assertEquals(report("teamPointerProvenanceFile").str, NeptuneBulkPrep.TeamPointerProvenanceFile)
  }

  test("input accounting counts true duplicate rows twice (per file and row index, not row text)") {
    val dup: String => String = s =>
      val ls = s.linesIterator.filter(_.nonEmpty).toSeq
      (ls.head +: ls).mkString("", "\n", "\n")
    val (_, r) = runVariant(Map("coauthor_edge" -> dup))
    val lines = FixtureExport
      .resource("/fixtures/phase6/rows/coauthor_edge.jsonl")
      .linesIterator
      .count(_.nonEmpty)
    assertEquals(r.counters("read.coauthor_edge"), lines.toLong + 1)
  }

  extension [A](e: Either[String, A])
    private def orThrowS: A = e.fold(m => throw AssertionError(m), identity)
