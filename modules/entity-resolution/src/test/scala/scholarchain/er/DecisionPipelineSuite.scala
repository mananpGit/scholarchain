package scholarchain.er

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.Wire
import scholarchain.er.io.{JsonLines, Tsv}
import scholarchain.er.llm.FakeLlmClient
import scholarchain.er.pipeline.{DecisionPipeline, PipelineArgs, QueueStaging, RunLayout}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/** End-to-end run of the decision stage on a tiny synthetic run directory laid out like a Hadoop
  * run (core records only). Synthetic data; nothing here is gold.
  */
class DecisionPipelineSuite extends munit.FunSuite:
  import ErFixtures.*

  val O1 = "0000-0002-1825-0097"
  val O2 = "0000-0001-5109-3700"
  val O3 = "0000-0002-1694-233X"

  def stageDir(root: Path, stage: String, output: String): Path =
    val d = root
      .resolve(stage)
      .resolve("dataset=syn")
      .resolve("snapshot=syn")
      .resolve("run=0")
      .resolve(output)
    Files.createDirectories(d)
    d

  def write(
      root: Path,
      stage: String,
      output: String,
      lines: Seq[String],
      sidecar: Option[Provenance] = None
  ): Unit =
    val d = stageDir(root, stage, output)
    Files.write(d.resolve("part-r-00000"), (lines.mkString("\n") + "\n").getBytes(UTF_8))
    sidecar.foreach(p => Files.write(d.resolve("_provenance.json"), Wire.encode(p).getBytes(UTF_8)))

  def work(
      source: SourceType,
      key: String,
      title: String,
      year: Option[Int],
      doi: Option[String] = None
  ): WorkRecord =
    val sk = SourceKey.of(source, key).orFail
    WorkRecord(
      scholarchain.core.wire.SchemaVersions.WorkRecord.current,
      StableIds.workIdFor(sk, doi).orFail,
      source,
      key,
      doi,
      None,
      title,
      Normalization.title(title).orFail,
      year,
      None,
      None,
      Nil,
      Nil,
      provenance("J02")
    )

  def mention(
      w: WorkRecord,
      pos: Int,
      name: String,
      orcid: Option[String],
      authorKey: Option[String]
  ): AuthorMention =
    val sk = SourceKey.of(w.source, w.sourceWorkKey).orFail
    AuthorMention(
      scholarchain.core.wire.SchemaVersions.AuthorMention.current,
      StableIds.mentionId(sk, pos).orFail,
      w.workId,
      w.source,
      w.sourceWorkKey,
      pos,
      name,
      orcid,
      authorKey,
      Nil,
      provenance("J02")
    )

  def ref(m: AuthorMention) = RecordRef.ofMention(m)

  /** Builds the synthetic run and returns its root. */
  def buildRun(root: Path): Unit =
    val w1 = work(SourceType.Dblp, "conf/a/X20", "Learning to Rank Things", Some(2020))
    val w2 = work(SourceType.OpenAlex, "W100", "Learning to rank things", Some(2020))
    val w3 = work(SourceType.Dblp, "conf/b/Y21", "Another Paper", None) // carry-over 1: null year
    val w4 = work(SourceType.OpenAlex, "W200", "Another paper", Some(2021))
    val m1 = mention(w1, 0, "Ann Lee", Some(O1), Some("Ann Lee"))
    val m2 = mention(w2, 0, "Ann Lee", Some(O1), Some("A1"))
    val m3 = mention(w3, 0, "Ann Lee", None, Some("Ann Lee"))
    val m4 = mention(w4, 0, "Bob Stone", None, Some("A2"))
    val m5 = mention(w3, 1, "Carl Ray", Some(O2), Some("Carl Ray"))
    val m6 = mention(w4, 1, "Carl Ray", Some(O2), Some("A3"))
    val m7 = mention(w2, 1, "Dee Park", Some(O3), Some("A7"))
    val m8 = mention(w4, 2, "Dee Park", Some(O3), Some("A8"))
    // v2: a coauthor of m3 on the same record with the same name (same-record rule).
    val m9 = mention(w3, 2, "Ann Lee", None, Some("Ann Lee"))
    // v2: an arXiv preprint and its published version (preprint-version rule).
    val w5 = work(
      SourceType.Dblp,
      "journals/corr/abs-2007-06334",
      "Active Crowd Counting with Limited Supervision.",
      Some(2020),
      Some("10.48550/arxiv.2007.06334")
    )
    val w6 = work(
      SourceType.OpenAlex,
      "W3108659450",
      "Active Crowd Counting with Limited Supervision",
      Some(2020),
      Some("10.1007/978-3-030-58565-5_34")
    )
    val m10 = mention(w5, 0, "Zhen Zhao", None, Some("Zhen Zhao"))
    val m11 = mention(w6, 0, "Zhen Zhao", None, Some("A11"))
    write(
      root,
      "J09-GraphCandidateExport",
      "work",
      Seq(w1, w2, w3, w4, w5, w6).map(Wire.encode(_))
    )
    write(
      root,
      "J09-GraphCandidateExport",
      "author-mention",
      Seq(m1, m2, m3, m4, m5, m6, m7, m8, m9, m10, m11).map(Wire.encode(_))
    )
    val ap = provenance("J09", "dblp+openalex")
    write(
      root,
      "J09-GraphCandidateExport",
      "enrichment-attribute",
      Seq(
        SourceAttributeRecord(
          1,
          RecordRef.ofWork(w3),
          "dblp-ee",
          "http://www.example.org/paper/3/",
          ap
        ),
        SourceAttributeRecord(
          1,
          RecordRef.ofWork(w4),
          "openalex-landing-page",
          "https://example.org/paper/3",
          ap
        ),
        SourceAttributeRecord(
          1,
          RecordRef.ofWork(w5),
          "dblp-ee",
          "https://doi.org/10.48550/arXiv.2007.06334",
          ap
        )
      ).map(Wire.encode(_))
    )
    write(root, "J09-GraphCandidateExport", "venue", Nil)
    write(root, "J09-GraphCandidateExport", "citation", Nil)

    val jp = provenance("J04b-ExactIdentifierJoin", "dblp+openalex")
    val g1 = ExactIdentifierMatch
      .create(MatchEntityKind.Researcher, IdentifierType.Orcid, O1, Seq(ref(m1), ref(m2)), Nil, jp)
      .orFail
    val g2 = ExactIdentifierMatch
      .create(MatchEntityKind.Researcher, IdentifierType.Orcid, O2, Seq(ref(m5), ref(m6)), Nil, jp)
      .orFail
    val g3 = ExactIdentifierMatch
      .create(
        MatchEntityKind.Researcher,
        IdentifierType.Orcid,
        O3,
        Seq(ref(m7), ref(m8)),
        Seq(
          IdentifierClaim(IdentifierType.OpenAlex, "A7", ref(m7)),
          IdentifierClaim(IdentifierType.OpenAlex, "A8", ref(m8))
        ),
        jp
      )
      .orFail
    write(
      root,
      "J04b-ExactIdentifierJoin",
      "exact-matches",
      Seq(g1, g2, g3).map(Wire.encode(_)),
      Some(provenance("J04b-ExactIdentifierJoin", "crossref+dblp+openalex+opencitations+ror", 9))
    )

    val cp = provenance("J06b-CandidateJoin", "crossref+dblp+openalex")
    def cand(
        kind: MatchEntityKind,
        a: RecordRef,
        b: RecordRef,
        n: Map[String, Double],
        c: Map[String, String]
    ) =
      Wire.encode(
        MatchCandidate
          .create(
            kind,
            a,
            b,
            Seq(BlockKey(BlockingKeyType.NormalizedName, "k")),
            "hadoop-candidate-features-v1",
            n,
            c + ("source_pair" -> Seq(a.source.wire, b.source.wire).sorted.mkString("+")),
            cp
          )
          .orFail
      )
    val researcherNum = Map(
      "name_token_jaccard" -> 1.0,
      "peer_surname_jaccard" -> 0.0,
      "affiliation_token_jaccard" -> 0.0
    )
    val candidates = Seq(
      cand(
        MatchEntityKind.Researcher,
        ref(m1),
        ref(m3),
        researcherNum,
        Map(
          "source_author_key" -> "agree",
          "surname" -> "agree",
          "initials" -> "agree",
          "orcid" -> "missing"
        )
      ),
      cand(
        MatchEntityKind.Researcher,
        ref(m1),
        ref(m2),
        researcherNum,
        Map("orcid" -> "agree", "surname" -> "agree")
      ),
      cand(
        MatchEntityKind.Researcher,
        ref(m3),
        ref(m4),
        researcherNum + ("name_token_jaccard" -> 0.0),
        Map("surname" -> "disagree", "initials" -> "disagree", "orcid" -> "missing")
      ),
      cand(
        MatchEntityKind.Researcher,
        ref(m7),
        ref(m8),
        researcherNum,
        Map("orcid" -> "agree", "surname" -> "agree")
      ),
      cand(
        MatchEntityKind.Work,
        RecordRef.ofWork(w1),
        RecordRef.ofWork(w2),
        Map("title_token_jaccard" -> 1.0, "author_surname_jaccard" -> 1.0, "year_gap" -> 0.0),
        Map("doi" -> "missing")
      ),
      cand(
        MatchEntityKind.Work,
        RecordRef.ofWork(w3),
        RecordRef.ofWork(w4),
        Map("title_token_jaccard" -> 1.0, "author_surname_jaccard" -> 0.5),
        Map("doi" -> "missing")
      ),
      cand(
        MatchEntityKind.Researcher,
        ref(m3),
        ref(m9),
        researcherNum + ("peer_surname_jaccard" -> 1.0),
        Map("surname" -> "agree", "initials" -> "agree", "source_author_key" -> "agree")
      ),
      cand(
        MatchEntityKind.Work,
        RecordRef.ofWork(w5),
        RecordRef.ofWork(w6),
        Map("title_token_jaccard" -> 1.0, "author_surname_jaccard" -> 1.0, "year_gap" -> 0.0),
        Map("doi" -> "disagree")
      ),
      "{\"schemaVersion\":1,\"broken\":true}"
    )
    write(
      root,
      "J06b-CandidateJoin",
      "match-candidates",
      candidates,
      Some(provenance("J06b-CandidateJoin", "crossref+dblp+openalex", 9))
    )

    // Blocking: m5 and m6 share only an oversize key, so hadoop made no candidate for them.
    val bp = provenance("J05b-BlockingKey", "crossref+dblp+openalex")
    val key = BlockKey(BlockingKeyType.Initials, "c ray")
    val oversize = OversizeBlock(
      1,
      MatchEntityKind.Researcher,
      key,
      60,
      50,
      OversizeBlockDisposition.FallbackKeys,
      "file:///tmp/members",
      bp
    )
    write(root, "J05b-BlockingKey", "oversize-blocks", Seq(Wire.encode(oversize)))
    write(
      root,
      "J05b-BlockingKey",
      "block-keys",
      Seq(m5, m6).map(m =>
        Wire.encode(BlockingKeyRecord(1, MatchEntityKind.Researcher, key, ref(m), bp))
      )
    )
    write(root, "J05c-BlockingKeyFallback", "oversize-blocks", Nil)
    write(root, "J05c-BlockingKeyFallback", "block-keys", Nil)

  def args(root: Path, out: Path) = PipelineArgs(
    runDir = root,
    outDir = out,
    evidenceDir = out.resolve("evidence"),
    gitCommit = GitCommit,
    gitDirty = true,
    decidedAt = DecidedAt,
    parallelism = 2,
    checksumsFile = None,
    limitPerPart = None,
    skipRecall = false
  )

  def files(dir: Path): Seq[Path] =
    val walk = Files.walk(dir)
    try walk.iterator.asScala.filter(Files.isRegularFile(_)).toSeq.sortBy(_.toString)
    finally walk.close()

  lazy val (root, out, runRoot) =
    val tmp = Files.createTempDirectory("er-pipeline")
    val r = tmp.resolve("run2")
    buildRun(r)
    val o = tmp.resolve("out")
    assertEquals(DecisionPipeline.run(args(r, o), loaded, FakeLlmClient(), _ => ()), 0)
    val rr = Files.list(o.resolve("er-run")).iterator.asScala.toSeq.head
    (r, o, rr)

  def decisions(set: String): Seq[MatchDecision] =
    val d = runRoot.resolve("decisions").resolve(set)
    if !Files.isDirectory(d) then Nil
    else
      files(d).filter(_.toString.endsWith(".gz")).flatMap { f =>
        val b = Seq.newBuilder[MatchDecision]
        JsonLines.foreachLine(f)((l, _) => b += Wire.decode[MatchDecision](l).orFail)
        b.result()
      }

  test("writes accepted, rejected, unresolved, and conflict sets of core MatchDecisions") {
    val acc = decisions("accepted")
    val conf = decisions("conflict")
    val rej = decisions("rejected")
    assert(acc.nonEmpty && conf.nonEmpty && rej.nonEmpty)
    val all = acc ++ conf ++ rej ++ decisions("unresolved")
    assert(all.forall(_.policyVersion == "er-policy-v2"))
    assert(all.forall(d => d.rulesFired.headOption.exists(_.startsWith("path:"))))
    assert(all.forall(_.features.contains("score")))
    assertEquals(all.map(_.decisionId.value).distinct.size, all.size)
  }

  test("exact identifiers are resolved first: the ORCID pair is accepted once, by the exact path") {
    val acc = decisions("accepted")
    val m = Seq(
      acc
        .filter(_.rulesFired.contains("path:exact-id"))
        .map(d => Set(d.sourceId.value, d.targetId.value))
    ).flatten
    assert(m.nonEmpty)
    val counters = String(Files.readAllBytes(runRoot.resolve("metrics/counters.tsv")), UTF_8)
    assert(counters.contains("skipped/candidate-duplicate-of-exact-pair/researcher-identity\t2"))
    val paths = Files
      .readAllLines(runRoot.resolve("metrics/match-path-metrics.tsv"))
      .asScala
      .toSeq
      .drop(1)
      .map(_.split("\t").toSeq)
    assertEquals(
      paths.take(4).map(_(2)).toList,
      List("exact-id", "deterministic-bibliographic", "probabilistic", "llm-adjudicated")
    )
  }

  test(
    "carry-over 5: the ORCID group with two OpenAlex author IDs appears in both conflict outputs"
  ) {
    val conf = decisions("conflict")
    assert(conf.exists(_.reasonCodes.contains("B-orcid-shared-openalex-author-ids-differ")))
    val report =
      Files.readAllLines(runRoot.resolve("conflict-report/identifier-conflicts.jsonl")).asScala
    assertEquals(report.size, 1)
    assert(report.head.contains("\"blocking\":true"))
  }

  test("each set has a valid provenance sidecar with counts, commit, and input and output URIs") {
    Seq("accepted", "rejected", "unresolved", "conflict").foreach { s =>
      val p = Wire
        .decode[Provenance](
          String(Files.readAllBytes(runRoot.resolve(s"decisions/$s/_provenance.json")), UTF_8)
        )
        .orFail
      assertEquals(p.stage, DecisionPipeline.Stage)
      assertEquals(p.gitCommit, GitCommit)
      assertEquals(p.rejectedRecordCount, 1L) // the broken candidate line
      assert(p.rejectedRecordUris.nonEmpty)
      assert(p.inputUris.exists(_.contains("J06b-CandidateJoin")))
      assertEquals(p.outputUris, Seq(RunLayout.uri(runRoot.resolve(s"decisions/$s"))))
      assertEquals(p.manifestChecksum, Some(ManifestChecksum))
    }
    val acc = Wire
      .decode[Provenance](
        String(Files.readAllBytes(runRoot.resolve("decisions/accepted/_provenance.json")), UTF_8)
      )
      .orFail
    assertEquals(acc.outputRecordCount, decisions("accepted").size.toLong)
  }

  test("carry-over 1: the work with a null year is decided without a guessed year") {
    val all =
      decisions("accepted") ++ decisions("rejected") ++ decisions("unresolved") ++ decisions(
        "conflict"
      )
    val w = all.filter(d =>
      d.sourceId.value.startsWith("work:") && d.features.get("year_missing").contains(1.0)
    )
    assertEquals(w.size, 1)
    assert(!w.head.features.contains("year_proximity"))
  }

  def table(rel: String): (Seq[String], Seq[Map[String, String]]) =
    val lines = Seq.newBuilder[String]
    JsonLines.foreachLine(runRoot.resolve(rel))((l, _) => lines += l)
    Tsv.parse(lines.result().mkString("\n")).toOption.get

  test("review queue v1: evidence-only template, decisions keyed by row_id, strata, checksums") {
    val (lh, lrows) = table("review-queue/review-queue-v1-labeling.tsv")
    val (_, drows) = table("review-queue/review-queue-v1-decisions.tsv")
    val (_, srows) = table("review-queue/review-queue-v1-strata.tsv")
    assertEquals(lh, scholarchain.er.review.ReviewQueue.LabelingColumns)
    assert(lrows.nonEmpty)
    assert(lrows.forall(r => r("label").isEmpty && r("left_record_id").nonEmpty))
    assert(lrows.forall(r => Set("calibration", "held-out")(r("split"))))
    assertEquals(lrows.map(_("row_id")).toSet, drows.map(_("row_id")).toSet)
    assert(lrows.exists(_("resolution_kind") == "work"))
    assert(lrows.exists(_("left_name").contains("Ann Lee")))
    // Every decision is in exactly one stratum: the populations add up to the decisions written.
    val written = Seq("accepted", "rejected", "unresolved", "conflict").map(decisions(_).size).sum
    assertEquals(srows.map(_("population").toLong).sum, written.toLong)
    val sums =
      Files.readAllLines(runRoot.resolve("review-queue/review-queue-v1-checksums.txt")).asScala
    assertEquals(sums.size, QueueStaging.QueueFiles.size)
    sums.foreach { l =>
      val Array(sha, f) = l.split("  ")
      assertEquals(DecisionPipeline.sha256File(runRoot.resolve("review-queue").resolve(f)), sha)
    }
    val manifest =
      ujson.read(Files.readAllBytes(runRoot.resolve("review-queue/review-queue-v1-manifest.json")))
    assertEquals(manifest("splitSeed").num.toLong, scholarchain.er.review.ReviewQueue.SplitSeed)
    assert(manifest("frozen").bool)
  }

  test("v2 same-record rule: the two Ann Lee coauthors of one record are rejected and kept apart") {
    val rej = decisions("rejected").filter(_.reasonCodes.contains("same-record-coauthors"))
    assertEquals(rej.size, 1)
    assert(rej.head.rulesFired.contains("path:deterministic-bibliographic"))
    val counters = String(Files.readAllBytes(runRoot.resolve("metrics/counters.tsv")), UTF_8)
    assert(counters.contains("rule-impact/same-record-coauthors/researcher-identity/"))
    val (_, rows) = table("resolved-entities/researcher-clusters.tsv.gz")
    val cluster = rows.map(r => r("mention_id") -> r("cluster_id")).toMap
    assertNotEquals(cluster(rej.head.sourceId.value), cluster(rej.head.targetId.value))
  }

  test("v2 preprint-version rule: the arXiv and published records are one work") {
    val acc = decisions("accepted").filter(_.reasonCodes.contains("preprint-version"))
    assertEquals(acc.size, 1)
    assertEquals(acc.head.features("preprint_version"), 1.0)
    val (_, rows) = table("resolved-entities/work-clusters.tsv.gz")
    val ids = rows.filter(_("source_work_key").contains("2007-06334")) ++ rows.filter(
      _("source_work_key") == "W3108659450"
    )
    assertEquals(ids.map(_("cluster_id")).distinct.size, 1)
  }

  test("v2 repository URL: http and www spellings of one landing page agree") {
    val all = Seq("accepted", "rejected", "unresolved", "conflict").flatMap(decisions)
    val w = all.filter(_.features.contains("repository_url_agreement"))
    assertEquals(w.size, 1)
    assertEquals(w.head.features("repository_url_agreement"), 1.0)
  }

  test("clusters: resolved-entity dataset, size distribution, top clusters, conflict clusters") {
    Seq(
      "resolved-entities/researcher-clusters.tsv.gz",
      "resolved-entities/work-clusters.tsv.gz",
      "resolved-entities/_provenance.json",
      "metrics/cluster-size-distribution.tsv",
      "metrics/top-clusters.tsv",
      "metrics/conflict-edge-clusters.tsv"
    ).foreach(f => assert(Files.exists(runRoot.resolve(f)), f))
    val r = ujson.read(Files.readAllBytes(runRoot.resolve("metrics/run-report.json")))
    val c = r("clusters")("researcherIdentity")
    assertEquals(c("nodes").num.toInt, 11)
    assertEquals(c("conflictPairsInOneClusterWithConstraints").num.toInt, 0)
    val (_, conf) = table("metrics/conflict-edge-clusters.tsv")
    assert(conf.nonEmpty)
    assert(conf.forall(x => x("left_cluster_id") != x("right_cluster_id")))
  }

  test("carry-over 3: a silver pair lost to an oversize block is attributed to it") {
    val lines = Files
      .readAllLines(runRoot.resolve("metrics/blocking-recall.tsv"))
      .asScala
      .map(_.split("\t"))
      .map(a => a(0) -> a(1))
      .toMap
    assertEquals(lines("silver-pairs"), "3")
    assertEquals(lines("missed-lost-to-oversize-block"), "1")
    val limits = Files
      .readAllLines(runRoot.resolve("metrics/block-size-limits.tsv"))
      .asScala
      .drop(1)
      .map(_.split("\t"))
    val at100 = limits.find(_(0) == "100").get
    assertEquals(at100(3), "1")
  }

  test("a rerun with the same inputs gives byte-identical decisions and hits the LLM cache") {
    val first = files(runRoot.resolve("decisions")).map(f =>
      f.getFileName.toString -> DecisionPipeline.sha256File(f)
    )
    val client = FakeLlmClient()
    assertEquals(DecisionPipeline.run(args(root, out), loaded, client, _ => ()), 0)
    val second = files(runRoot.resolve("decisions")).map(f =>
      f.getFileName.toString -> DecisionPipeline.sha256File(f)
    )
    assertEquals(second, first)
    assertEquals(client.calls, 0L)
  }

  test("the run report writes counts as JSON numbers") {
    val r = ujson.read(Files.readAllBytes(runRoot.resolve("metrics/run-report.json")))
    Seq(
      "inputRecordCount",
      "candidatesRead",
      "rejectedInputRecords",
      "outputRecordCount",
      "inputFiles"
    )
      .foreach(k => assert(r(k).numOpt.isDefined, k))
    assert(r("setCounts")("accepted").numOpt.isDefined)
    assert(r("decisionsByKindPathOutcome")("work")("exact-id")("ACCEPTED").numOpt.isDefined)
    assert(r("blockingRecall")("fuzzyPathSilverRecall").numOpt.isDefined)
    assert(r("blockingRecall")("personLevelConnectivity").numOpt.isDefined)
  }

  test("evidence files are staged for the human, including the frozen queue and changelog") {
    val ev = out.resolve("evidence")
    (Seq(
      "run-report.json",
      "match-path-metrics.tsv",
      "rule-impact.tsv",
      "identifier-conflicts.jsonl",
      "cluster-size-distribution.tsv",
      "top-clusters.tsv",
      "conflict-edge-clusters.tsv",
      "work-shared-identifier-audit.tsv",
      "er-policy-v1.json",
      "er-policy-v2.json",
      "POLICY-CHANGELOG.md",
      "outputs-sha256.txt",
      QueueStaging.QueueChecksums
    ) ++ QueueStaging.QueueFiles)
      .foreach(f => assert(Files.exists(ev.resolve(f)), f))
  }

  test("M2: a human-labeled queue file in the evidence folder survives an identical rerun") {
    val ev = Files.createTempDirectory("er-labeled")
    val o1 = Files.createTempDirectory("er-out-l1")
    assertEquals(
      DecisionPipeline.run(args(root, o1).copy(evidenceDir = ev), loaded, FakeLlmClient(), _ => ()),
      0
    )
    val labeling = ev.resolve("review-queue-v1-labeling.tsv")
    val sums = ev.resolve(QueueStaging.QueueChecksums)
    val sumsBefore = Files.readAllBytes(sums)
    // A human fills in the label of the first row (the label column is blank in the template).
    val lines = Files.readAllLines(labeling, UTF_8).asScala.toVector
    val header = lines.head.split("\t", -1).toVector
    val li = header.indexOf("label")
    assert(li >= 0)
    val first = lines(1).split("\t", -1).toVector
    assertEquals(first(li), "")
    val labeled = (lines.head +: first.updated(li, "match").mkString("\t") +: lines.drop(2))
      .map(_ + "\n")
      .mkString
    Files.write(labeling, labeled.getBytes(UTF_8))
    val others = QueueStaging.QueueFiles.filterNot(_ == "review-queue-v1-labeling.tsv")
    val othersBefore = others.map(f => DecisionPipeline.sha256File(ev.resolve(f)))
    // An identical rerun (same inputs, so the same queue and the same checksum list).
    val o2 = Files.createTempDirectory("er-out-l2")
    val msgs = scala.collection.mutable.ArrayBuffer.empty[String]
    assertEquals(
      DecisionPipeline
        .run(args(root, o2).copy(evidenceDir = ev), loaded, FakeLlmClient(), msgs += _),
      0
    )
    assertEquals(String(Files.readAllBytes(labeling), UTF_8), labeled)
    assertEquals(others.map(f => DecisionPipeline.sha256File(ev.resolve(f))), othersBefore)
    assert(java.util.Arrays.equals(Files.readAllBytes(sums), sumsBefore))
    assert(msgs.exists(m => m.contains("review-queue-v1-labeling.tsv") && m.contains("kept")))
  }

  test("human decision 1: exact-id work accepts kept apart by clustering are annotated") {
    import DecisionPipeline.{ExactWorkAccept, clusterBlockedAccepts, ClusterBlockedColumns}
    val shared = "10.1007/978-3-031-01527-4"
    val a = workRef(SourceType.OpenAlex, "W4288859837", Some(shared))
    val b = workRef(SourceType.Dblp, "series/synthesis/2018Kumar", Some("10.2200/s00886ed1v01y"))
    val c = workRef(SourceType.Crossref, "10.1000/x", Some("10.1000/x"))
    val d = workRef(SourceType.Dblp, "conf/x/Y20", Some("10.1000/x"))
    val accepts = Seq(
      ExactWorkAccept("mdec:blocked", a, b, shared, "10.2200/s00886ed1v01y", shared),
      ExactWorkAccept("mdec:merged", c, d, "10.1000/x", "10.1000/x", "10.1000/x")
    )
    val clusters = Map(
      a.recordId.value -> "wcl:1",
      b.recordId.value -> "wcl:2",
      c.recordId.value -> "wcl:3",
      d.recordId.value -> "wcl:3"
    )
    val rows = clusterBlockedAccepts(accepts, clusters.get, "10.48550/arxiv.")
    assertEquals(rows.size, 1)
    val r = ClusterBlockedColumns.zip(rows.head).toMap
    assertEquals(r("pair_id"), "mdec:blocked")
    assertEquals(r("decision_outcome"), "ACCEPTED")
    assertEquals(r("cluster_status"), "cluster-blocked")
    assertEquals(r("reason"), "publisher-doi-differs")
    assertEquals(r("shared_j04b_doi"), shared)
    assertEquals((r("left_primary_doi"), r("right_primary_doi")), (shared, "10.2200/s00886ed1v01y"))
    // The fixture run writes the annotation file and the run-report count.
    assert(Files.exists(runRoot.resolve("resolved-entities/cluster-blocked-accepts.tsv")))
    val report = ujson.read(Files.readAllBytes(runRoot.resolve("metrics/run-report.json")))
    assert(report("clusterBlockedAccepts")("count").numOpt.isDefined)
    assertEquals(report("clusterBlockedAccepts")("status").str, "accepted, cluster-blocked")
  }

  test("M2: freezeInto creates absent files, leaves identical ones, keeps differing ones") {
    import QueueStaging.QueueCopy
    val rq = Files.createTempDirectory("er-rq")
    QueueStaging.QueueFiles.foreach(f => Files.write(rq.resolve(f), s"new $f".getBytes(UTF_8)))
    val ev = Files.createTempDirectory("er-ev")
    assert(
      QueueStaging.freezeInto(rq, ev, _ => ()).forall(_._2 == QueueCopy.Created)
    )
    val lab = ev.resolve(QueueStaging.QueueFiles.head)
    Files.write(lab, "labeled by a human".getBytes(UTF_8))
    val again = QueueStaging.freezeInto(rq, ev, _ => ()).toMap
    assertEquals(again(QueueStaging.QueueFiles.head), QueueCopy.KeptDiffers)
    assert(QueueStaging.QueueFiles.tail.forall(f => again(f) == QueueCopy.Identical))
    assertEquals(String(Files.readAllBytes(lab), UTF_8), "labeled by a human")
  }

  test("a frozen queue in the evidence folder is never overwritten by a different queue") {
    val ev = Files.createTempDirectory("er-frozen")
    val sums = ev.resolve(QueueStaging.QueueChecksums)
    Files.write(sums, "0000  review-queue-v1-labeling.tsv\n".getBytes(UTF_8))
    val o2 = Files.createTempDirectory("er-out2")
    assertEquals(
      DecisionPipeline.run(args(root, o2).copy(evidenceDir = ev), loaded, FakeLlmClient(), _ => ()),
      0
    )
    assertEquals(String(Files.readAllBytes(sums), UTF_8), "0000  review-queue-v1-labeling.tsv\n")
    assert(!Files.exists(ev.resolve("review-queue-v1-labeling.tsv")))
  }

  // ---- code-review findings 2 and 3: staging when the checksum list is absent ----

  /** A run's review-queue folder holding the five queue files, each with `tag` in its content. */
  def queueDir(tag: String): Path =
    val rq = Files.createTempDirectory("er-rq")
    QueueStaging.QueueFiles.foreach(f => Files.write(rq.resolve(f), s"$tag $f".getBytes(UTF_8)))
    rq

  def expectedSums(rq: Path): String =
    QueueStaging.QueueFiles
      .map(f => s"${DecisionPipeline.sha256File(rq.resolve(f))}  $f\n")
      .mkString

  def text(p: Path): String = String(Files.readAllBytes(p), UTF_8)

  test("finding 2: no checksum list and matching files: left as is, and the list is written") {
    import QueueStaging.QueueCopy
    val rq = queueDir("new")
    val ev = Files.createTempDirectory("er-ev")
    QueueStaging.QueueFiles.foreach(f => Files.copy(rq.resolve(f), ev.resolve(f)))
    val out = QueueStaging.freezeInto(rq, ev, _ => ())
    assert(out.forall(_._2 == QueueCopy.Identical), out.toString)
    assertEquals(text(ev.resolve(QueueStaging.QueueChecksums)), expectedSums(rq))
  }

  test("finding 2: no checksum list and a different queue's files: nothing copied, no list") {
    import QueueStaging.QueueCopy
    val rq = queueDir("new")
    val ev = Files.createTempDirectory("er-ev")
    val old = queueDir("old")
    QueueStaging.QueueFiles.foreach(f => Files.copy(old.resolve(f), ev.resolve(f)))
    val msgs = scala.collection.mutable.ArrayBuffer.empty[String]
    val out = QueueStaging.freezeInto(rq, ev, msgs += _)
    assert(out.forall(_._2 == QueueCopy.SkippedOtherQueue), out.toString)
    QueueStaging.QueueFiles.foreach(f => assertEquals(text(ev.resolve(f)), s"old $f"))
    assert(!Files.exists(ev.resolve(QueueStaging.QueueChecksums)))
    assert(msgs.exists(_.contains("no checksum list")), msgs.toString)
  }

  test("finding 2: no checksum list and a mixed queue: no absent file is created, no list") {
    import QueueStaging.QueueCopy
    val rq = queueDir("new")
    val ev = Files.createTempDirectory("er-ev")
    val labeling = QueueStaging.Labeling
    val decisionsFile = QueueStaging.QueueFiles(1)
    // The labeling template matches this run's, the decisions file is another queue's.
    Files.copy(rq.resolve(labeling), ev.resolve(labeling))
    Files.write(ev.resolve(decisionsFile), s"old $decisionsFile".getBytes(UTF_8))
    val out = QueueStaging.freezeInto(rq, ev, _ => ())
    assert(out.forall(_._2 == QueueCopy.SkippedOtherQueue), out.toString)
    assertEquals(text(ev.resolve(decisionsFile)), s"old $decisionsFile")
    (QueueStaging.QueueFiles.drop(2) :+ QueueStaging.QueueChecksums)
      .foreach(f => assert(!Files.exists(ev.resolve(f)), f))
  }

  test("finding 2: no checksum list, labels in the labeling file, others match: labels kept") {
    import QueueStaging.QueueCopy
    val rq = queueDir("new")
    val ev = Files.createTempDirectory("er-ev")
    QueueStaging.QueueFiles.foreach(f => Files.copy(rq.resolve(f), ev.resolve(f)))
    val lab = ev.resolve(QueueStaging.Labeling)
    Files.write(lab, "labeled by a human".getBytes(UTF_8))
    val out = QueueStaging.freezeInto(rq, ev, _ => ()).toMap
    assertEquals(out(QueueStaging.Labeling), QueueCopy.KeptDiffers)
    assert(QueueStaging.QueueFiles.tail.forall(f => out(f) == QueueCopy.Identical), out.toString)
    assertEquals(text(lab), "labeled by a human")
    // The list describes the queue as generated (the template), as in the M2 rerun case.
    assertEquals(text(ev.resolve(QueueStaging.QueueChecksums)), expectedSums(rq))
  }

  test("finding 2: no checksum list and only a labeled labeling file: nothing staged") {
    import QueueStaging.QueueCopy
    val rq = queueDir("new")
    val ev = Files.createTempDirectory("er-ev")
    val lab = ev.resolve(QueueStaging.Labeling)
    Files.write(lab, "labeled by a human".getBytes(UTF_8))
    val out = QueueStaging.freezeInto(rq, ev, _ => ())
    assert(out.forall(_._2 == QueueCopy.SkippedOtherQueue), out.toString)
    assertEquals(text(lab), "labeled by a human")
    (QueueStaging.QueueFiles.tail :+ QueueStaging.QueueChecksums)
      .foreach(f => assert(!Files.exists(ev.resolve(f)), f))
  }

  test("finding 3: copyNew and writeNew never write an existing file; digests decide") {
    import QueueStaging.QueueCopy
    val d = Files.createTempDirectory("er-race")
    val src = d.resolve("src")
    Files.write(src, "abc".getBytes(UTF_8))
    val same = d.resolve("same")
    Files.write(same, "abc".getBytes(UTF_8))
    val other = d.resolve("other")
    Files.write(other, "xyz".getBytes(UTF_8))
    // An existing target is what a racing writer leaves between a check and a write: the old
    // exists-then-copy code threw FileAlreadyExistsException there and aborted the run.
    assertEquals(QueueStaging.copyNew(src, d.resolve("fresh")), QueueCopy.Created)
    assertEquals(text(d.resolve("fresh")), "abc")
    assertEquals(QueueStaging.copyNew(src, same), QueueCopy.Identical)
    assertEquals(QueueStaging.copyNew(src, other), QueueCopy.KeptDiffers)
    assertEquals(text(other), "xyz")
    val bytes = "abc".getBytes(UTF_8)
    assertEquals(QueueStaging.writeNew(d.resolve("list"), bytes), QueueCopy.Created)
    assertEquals(QueueStaging.writeNew(d.resolve("list"), bytes), QueueCopy.Identical)
    assertEquals(QueueStaging.writeNew(other, bytes), QueueCopy.KeptDiffers)
    assertEquals(text(other), "xyz")
  }

  // ---- code-review finding 5: the evidence folder must not overlap the run's review queue ----

  test("finding 5: an evidence folder overlapping the run's review-queue folder is refused") {
    val o = Files.createTempDirectory("er-out-overlap")
    val ev0 = Files.createTempDirectory("er-ev-overlap")
    assertEquals(
      DecisionPipeline.run(args(root, o).copy(evidenceDir = ev0), loaded, FakeLlmClient(), _ => ()),
      0
    )
    val rr = Files.list(o.resolve("er-run")).iterator.asScala.toSeq.head
    val rq = rr.resolve("review-queue")
    val lab = rq.resolve(QueueStaging.Labeling)
    Files.write(lab, "labeled by a human".getBytes(UTF_8))
    val before = files(o).map(f => f.toString -> DecisionPipeline.sha256File(f))
    Seq(rq, rq.resolve("sub"), rr, o).foreach { ev =>
      val msgs = scala.collection.mutable.ArrayBuffer.empty[String]
      assertEquals(
        DecisionPipeline
          .run(args(root, o).copy(evidenceDir = ev), loaded, FakeLlmClient(), msgs += _),
        7,
        ev.toString
      )
      assert(msgs.exists(_.contains("overlaps")), msgs.toString)
    }
    assertEquals(text(lab), "labeled by a human")
    assertEquals(files(o).map(f => f.toString -> DecisionPipeline.sha256File(f)), before)
    assert(!Files.exists(rq.resolve("sub")))
    assert(!DecisionPipeline.evidenceOverlapsQueue(ev0, rq))
    assert(!DecisionPipeline.evidenceOverlapsQueue(o.resolve("phase-05-evidence"), rq))
  }

  // ---- code-review finding 7: Inspect never reports UNCHANGED without records ----

  test("finding 7: compareDecisions reports MISSING and EMPTY sets instead of UNCHANGED") {
    import scholarchain.er.pipeline.Inspect
    val a = Files.createTempDirectory("er-cmp-a")
    val b = Files.createTempDirectory("er-cmp-b")
    val (l1, same1) = Inspect.compareDecisions(a, b)
    assert(!same1)
    assertEquals(l1.count(_.contains(": MISSING")), 4, l1.toString)
    assert(l1.last.contains("INCOMPLETE") && !l1.last.contains("UNCHANGED"), l1.last)
    def put(run: Path, set: String, lines: Seq[String]): Unit =
      val d = run.resolve("decisions").resolve(set)
      Files.createDirectories(d)
      if lines.nonEmpty then JsonLines.writeLines(d.resolve("part-00000.jsonl.gz"), lines)
    Seq("accepted", "rejected", "conflict").foreach { s =>
      put(a, s, Seq(s"""{"set":"$s","decidedAt":"x"}"""))
      put(b, s, Seq(s"""{"set":"$s","decidedAt":"y"}"""))
    }
    put(a, "unresolved", Nil)
    put(b, "unresolved", Nil)
    val (l2, same2) = Inspect.compareDecisions(a, b)
    assert(!same2)
    assert(l2.exists(_.startsWith("unresolved: EMPTY")), l2.toString)
    assert(l2.last.contains("INCOMPLETE"), l2.last)
    put(a, "unresolved", Seq("""{"set":"unresolved"}"""))
    put(b, "unresolved", Seq("""{"set":"unresolved"}"""))
    val (l3, same3) = Inspect.compareDecisions(a, b)
    assert(same3, l3.toString)
    assertEquals(l3.last, "[compare] decision sets UNCHANGED")
    put(b, "conflict", Seq("""{"set":"other"}"""))
    val (l4, same4) = Inspect.compareDecisions(a, b)
    assert(!same4)
    assertEquals(l4.last, "[compare] decision sets CHANGED")
  }

  // ---- code-review finding 9: M3 conflict ordering at pipeline level ----

  /** A run with one blocking ORCID conflict group (kind B) of four OpenAlex mentions in two parts
    * (OpenAlex author IDs A1 and A2), an OpenAlex exact-match group that links the two part
    * representatives (the bypass), and one candidate between the two non-representatives.
    * Returns the ER run root, the representatives, and the candidate pair.
    */
  lazy val conflictFixture: (Path, (RecordRef, RecordRef), (RecordRef, RecordRef)) =
    val tmp = Files.createTempDirectory("er-m3")
    val r = tmp.resolve("run")
    val ws = (1 to 4).map(i => work(SourceType.OpenAlex, s"W90$i", s"Paper number $i", Some(2020)))
    val ms = ws.map(w => mention(w, 0, "Ann Lee", None, None))
    write(r, "J09-GraphCandidateExport", "work", ws.map(Wire.encode(_)))
    write(r, "J09-GraphCandidateExport", "author-mention", ms.map(Wire.encode(_)))
    write(r, "J09-GraphCandidateExport", "venue", Nil)
    write(r, "J09-GraphCandidateExport", "citation", Nil)
    val refs = ms.map(ref)
    val jp = provenance("J04b-ExactIdentifierJoin", "dblp+openalex")
    val claims = Seq(
      IdentifierClaim(IdentifierType.OpenAlex, "A1", refs(0)),
      IdentifierClaim(IdentifierType.OpenAlex, "A2", refs(1)),
      IdentifierClaim(IdentifierType.OpenAlex, "A1", refs(2)),
      IdentifierClaim(IdentifierType.OpenAlex, "A2", refs(3))
    )
    val conflict = ExactIdentifierMatch
      .create(MatchEntityKind.Researcher, IdentifierType.Orcid, O1, refs, claims, jp)
      .orFail
    val part0 = Seq(refs(0), refs(2)).sortBy(_.recordId.value)
    val part1 = Seq(refs(1), refs(3)).sortBy(_.recordId.value)
    val link = ExactIdentifierMatch
      .create(
        MatchEntityKind.Researcher,
        IdentifierType.OpenAlex,
        "A9",
        Seq(part0.head, part1.head),
        Nil,
        jp
      )
      .orFail
    write(
      r,
      "J04b-ExactIdentifierJoin",
      "exact-matches",
      Seq(conflict, link).map(Wire.encode(_)),
      Some(provenance("J04b-ExactIdentifierJoin", "dblp+openalex", 2))
    )
    val cp = provenance("J06b-CandidateJoin", "openalex")
    val cand = MatchCandidate
      .create(
        MatchEntityKind.Researcher,
        part0(1),
        part1(1),
        Seq(BlockKey(BlockingKeyType.NormalizedName, "k")),
        "hadoop-candidate-features-v1",
        Map(
          "name_token_jaccard" -> 1.0,
          "peer_surname_jaccard" -> 0.0,
          "affiliation_token_jaccard" -> 0.0
        ),
        Map("surname" -> "agree", "initials" -> "agree", "source_pair" -> "openalex+openalex"),
        cp
      )
      .orFail
    write(
      r,
      "J06b-CandidateJoin",
      "match-candidates",
      Seq(Wire.encode(cand)),
      Some(provenance("J06b-CandidateJoin", "openalex", 1))
    )
    val o = tmp.resolve("out")
    assertEquals(
      DecisionPipeline.run(args(r, o).copy(skipRecall = true), loaded, FakeLlmClient(), _ => ()),
      0
    )
    val rr = Files.list(o.resolve("er-run")).iterator.asScala.toSeq.head
    (rr, (part0.head, part1.head), (part0(1), part1(1)))

  def decisionsIn(rr: Path, set: String): Seq[MatchDecision] =
    val d = rr.resolve("decisions").resolve(set)
    if !Files.isDirectory(d) then Nil
    else
      files(d).filter(_.toString.endsWith(".gz")).flatMap { f =>
        val b = Seq.newBuilder[MatchDecision]
        JsonLines.foreachLine(f)((l, _) => b += Wire.decode[MatchDecision](l).orFail)
        b.result()
      }

  def pairsIn(rr: Path, set: String): Seq[Set[String]] =
    decisionsIn(rr, set).map(d => Set(d.sourceId.value, d.targetId.value))

  test("finding 9 (M3, pipeline): a candidate across bypassed conflict parts is CONFLICT") {
    val (rr, (rep0, rep1), (x0, x1)) = conflictFixture
    val cand = Set(x0.recordId.value, x1.recordId.value)
    val c = decisionsIn(rr, "conflict").filter(d => Set(d.sourceId.value, d.targetId.value) == cand)
    assertEquals(c.size, 1)
    assertEquals(c.head.reasonCodes.toList, List("exact-group-identifier-disagreement"))
    assert(c.head.rulesFired.contains("path:exact-id"), c.head.rulesFired.toString)
    assert(!pairsIn(rr, "accepted").contains(cand))
    // The exact stage's CONFLICT between the part representatives is written as well.
    assert(pairsIn(rr, "conflict").contains(Set(rep0.recordId.value, rep1.recordId.value)))
    // The conflict report and the run report record the bypass by transitivity.
    val report = text(rr.resolve("conflict-report/identifier-conflicts.jsonl"))
    assert(report.contains("\"bypassedByTransitivity\":true"), report)
    val run = ujson.read(Files.readAllBytes(rr.resolve("metrics/run-report.json")))
    assertEquals(run("conflictBypassedByTransitivity").num, 1.0)
  }

  // Code-review finding 1 (Major), fixed in repair-11. Before the fix, ACCEPTED exact pairs from
  // other identifier groups were emitted without a conflictBetween check, so the representative
  // pair here was both ACCEPTED (from the OpenAlex A9 group) and CONFLICT (from the ORCID group).
  test("known open: finding 1: no record pair is both ACCEPTED and CONFLICT") {
    val (rr, _, _) = conflictFixture
    val accepted = pairsIn(rr, "accepted").toSet
    val both = pairsIn(rr, "conflict").filter(accepted)
    assertEquals(both, Nil)
  }

  test("finding 1 (pipeline): the bypassing exact pair is one CONFLICT decision, counted") {
    val (rr, (rep0, rep1), _) = conflictFixture
    val reps = Set(rep0.recordId.value, rep1.recordId.value)
    val c = decisionsIn(rr, "conflict").filter(d => Set(d.sourceId.value, d.targetId.value) == reps)
    assertEquals(c.size, 1)
    assert(c.head.rulesFired.contains("path:exact-id"), c.head.rulesFired.toString)
    val all = decisionsIn(rr, "conflict")
    assertEquals(all.map(_.decisionId).distinct.size, all.size)
    val counters = text(rr.resolve("metrics/counters.tsv"))
    assert(counters.contains("exact/accepted-held-back-by-conflict\t1"), counters)
  }
