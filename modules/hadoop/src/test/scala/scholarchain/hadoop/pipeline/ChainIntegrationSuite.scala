package scholarchain.hadoop.pipeline

import munit.FunSuite
import org.apache.hadoop.conf.Configuration
import scholarchain.core.model.*
import scholarchain.core.wire.Wire
import scholarchain.hadoop.common.*
import scholarchain.hadoop.testsupport.{Fixtures, LocalHadoop}

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import scala.jdk.CollectionConverters.*

/** Real Hadoop jobs through LocalJobRunner: real input formats, shuffle, partitioners, comparators,
  * and output committers, with nothing replaced by a collection operation. Every test here runs
  * under `sbt check`.
  */
class ChainIntegrationSuite extends FunSuite:
  /** "the output does not depend on input splits" runs a whole chain at 700-byte splits: about 2,180
    * map tasks (J09 alone about 1,220), which measured 31.6 s on an otherwise idle machine, plus 5 s
    * for the unsplit chain it compares with. That is the size of the work, not a slow step: the scanner
    * takes 11 to 25 ms over all 50 of J01's splits. Under `sbt check`, other forked suites share the
    * machine. So munit's default of 30 s has no margin, and this allows for three times the idle time.
    */
  override val munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(120, "s")

  private val samples = Paths.get("../../datasets/samples").toAbsolutePath.normalize
  private val manifest = Paths.get("../../datasets/dataset-manifest.yaml").toAbsolutePath.normalize

  /** A run's inputs need the explicit route unless each dataset has its real, listed sample. */
  private def generated(inputs: Map[String, Seq[String]]): Boolean =
    inputs.values.exists { uris =>
      !uris.forall(_.contains("/datasets/samples/")) || uris.forall(_.contains("/synthetic/"))
    }

  private def args(root: Path, inputs: Map[String, Seq[String]], extra: String*): Seq[String] =
    Seq(
      "--output-root",
      LocalHadoop.uri(root),
      "--manifest",
      LocalHadoop.uri(manifest),
      "--git-commit",
      Fixtures.Commit,
      "--reducers",
      "3"
    ) ++ (if generated(inputs) then Seq("--unverified-inputs") else Nil) ++
      (if extra.contains("--git-dirty") then Nil else Seq("--git-dirty", "true")) ++
      inputs.toSeq.flatMap((id, uris) => Seq("--input", s"$id=${uris.mkString(",")}")) ++ extra

  private def runChain(
      conf: Configuration,
      root: Path,
      inputs: Map[String, Seq[String]],
      extra: String*
  ): Seq[JobResult] =
    PipelineDriver.runChain(
      conf,
      PipelineConfig
        .parse(args(root, inputs, extra*))
        .fold(m => throw IllegalArgumentException(m), identity)
    )

  private def sample(p: String): String = LocalHadoop.uri(samples.resolve(p))

  private def dblpOnly(path: Path): Map[String, Seq[String]] =
    Map("dblp" -> Seq(LocalHadoop.uri(path)))

  private val allSamples = Map(
    "dblp" -> Seq(sample("dblp/dblp-sample.xml"), sample("synthetic/dblp-edge-cases.xml")),
    "openalex" -> Seq(
      sample("openalex/openalex-works-sample.jsonl"),
      sample("synthetic/openalex-edge-cases.jsonl")
    ),
    "crossref" -> Seq(sample("crossref/crossref-works-sample.jsonl")),
    "opencitations" -> Seq(sample("opencitations/opencitations-references-sample.jsonl")),
    "ror" -> Seq(sample("ror/ror-organizations-sample.jsonl"))
  )

  private def stage(results: Seq[JobResult], name: String, dataset: String = ""): JobResult =
    results.find(r => r.stage == name && (dataset.isEmpty || r.datasetId == dataset)).get

  private def linesOf(r: JobResult, output: String): Vector[String] =
    val dir = Paths.get(java.net.URI.create(s"${r.outputUri}/$output"))
    LocalHadoop.partLines(dir)

  private def counter(r: JobResult, group: String, name: String): Long =
    r.provenance.counters.find(c => c.group == group && c.name == name).fold(0L)(_.value)

  private def scholar(r: JobResult, name: String): Long = counter(r, Counters.Group, name)

  private def rejects(r: JobResult): Vector[RejectedRecord] =
    linesOf(r, Outputs.RejectedDir).map(j => Wire.decode[RejectedRecord](j).toOption.get)

  private lazy val scratch = Fixtures.tempDir("chain")
  private lazy val sampleRoot = scratch.resolve("samples/pipeline")
  private lazy val sampleConf = LocalHadoop.conf(scratch.resolve("samples/scratch"))
  private lazy val sampleResults: Seq[JobResult] = runChain(sampleConf, sampleRoot, allSamples)

  test("the chain runs every stage on the real samples through real Hadoop jobs") {
    assertEquals(
      sampleResults.map(_.stage).distinct,
      Seq(
        "J01-DblpExtract",
        "J02-SourceNormalize",
        "J03-ExactIdentifierIndex",
        "J04a-ExactClaimAttach",
        "J04b-ExactIdentifierJoin",
        "J05a-BlockMembers",
        "J05b-BlockingKey",
        "J06a-CandidatePairs",
        "J06b-CandidateJoin",
        "J07-PublicationTeam",
        "J08-CoauthorPairExpansion",
        "J09-GraphCandidateExport"
      )
    )
    assert(sampleResults.forall(!_.reused))
    sampleResults.foreach { r =>
      assert(counter(r, "hadoop.task", "MAP_INPUT_RECORDS") > 0, s"${r.stage} mapped nothing")
      assert(counter(r, "hadoop.task", "REDUCE_INPUT_GROUPS") > 0, s"${r.stage} reduced nothing")
    }
  }

  test(
    "J01 applies the synthetic expectations: rejects with reasons and offsets, duplicate handling"
  ) {
    val j01 = stage(sampleResults, "J01-DblpExtract")
    assertEquals(scholar(j01, Counters.Input), 76L, "63 sample records plus 13 synthetic records")
    assertEquals(
      scholar(j01, Counters.Input),
      scholar(j01, Counters.Accepted) + scholar(j01, Counters.Rejected),
      "input = accepted + rejected"
    )
    assertEquals(scholar(j01, Counters.Duplicate), 1L)
    val rs = rejects(j01)
    def reasonsFor(key: String) = rs.filter(_.raw.contains(s"""key="$key"""")).map(_.reason)
    assertEquals(reasonsFor("synthetic/dblp/MissingTitle01"), Vector("missing-title"))
    assertEquals(reasonsFor("synthetic/dblp/MissingYear01"), Vector("missing-year"))
    assertEquals(reasonsFor("synthetic/dblp/YearOutOfRange01"), Vector("year-out-of-range"))
    assertEquals(reasonsFor("synthetic/dblp/UndefinedEntity01"), Vector("undefined-entity"))
    assertEquals(reasonsFor("synthetic/dblp/InvalidDoi01"), Vector("invalid-identifier"))
    assertEquals(reasonsFor("synthetic/dblp/BadOrcidChecksum01"), Vector("invalid-identifier"))
    val duplicate = rs.find(_.reason == "duplicate-superseded").get
    assert(duplicate.raw.contains("Older Version"), "the earlier mdate is the one refused")
    assert(duplicate.sourceOffset > 0)
    assert(duplicate.sourceUri.startsWith("file:///"))
    assert(
      rs.forall(r => r.schemaVersion == 1 && r.job == "J01-DblpExtract" && r.datasetId == "dblp")
    )

    val works = linesOf(j01, Outputs.Works).map(j => Wire.decode[WorkRecord](j).toOption.get)
    assert(works.exists(_.title.contains("Newer")))
    assert(!works.exists(_.title.contains("Older")))
    assertEquals(
      works
        .filter(_.sourceWorkKey == "synthetic/dblp/DuplicateKey01")
        .map(_.provenance.inputRecordCount),
      Vector(2L)
    )
    val mentionsOfDuplicate = linesOf(j01, Outputs.Mentions)
      .map(j => Wire.decode[AuthorMention](j).toOption.get)
      .filter(_.sourceWorkKey == "synthetic/dblp/DuplicateKey01")
    assertEquals(mentionsOfDuplicate.size, 1, "a superseded version leaves no second mention")
  }

  test("J02 runs one normalizer per dataset and rejects the OpenAlex synthetic lines") {
    Seq("openalex", "crossref", "opencitations", "ror").foreach(d =>
      assertEquals(stage(sampleResults, "J02-SourceNormalize", d).datasetId, d)
    )
    val openalex = stage(sampleResults, "J02-SourceNormalize", "openalex")
    assertEquals(scholar(openalex, Counters.Input), 47L, "41 sample lines plus 6 synthetic lines")
    assertEquals(scholar(openalex, Counters.Rejected), 2L)
    assertEquals(scholar(openalex, Counters.MissingKey) > 0, true)
    assertEquals(counter(openalex, Counters.RejectedByReason, "malformed-json"), 1L)
    assertEquals(
      scholar(stage(sampleResults, "J02-SourceNormalize", "opencitations"), Counters.Input),
      248L
    )
    assertEquals(
      scholar(stage(sampleResults, "J02-SourceNormalize", "crossref"), Counters.Input),
      10L
    )
    assertEquals(scholar(stage(sampleResults, "J02-SourceNormalize", "ror"), Counters.Input), 15L)
    assert(linesOf(openalex, Outputs.Topics).nonEmpty)
    assert(linesOf(openalex, Outputs.Institutions).nonEmpty)
    assert(
      linesOf(
        stage(sampleResults, "J02-SourceNormalize", "opencitations"),
        Outputs.Citations
      ).nonEmpty
    )
    assert(
      linesOf(stage(sampleResults, "J02-SourceNormalize", "ror"), Outputs.Attributes).exists(
        _.contains("ror-grid")
      )
    )
  }

  test("every output is sorted within a part file and consolidated enrichment counts its group") {
    val openalex = stage(sampleResults, "J02-SourceNormalize", "openalex")
    val dir = Paths.get(java.net.URI.create(s"${openalex.outputUri}/${Outputs.Topics}"))
    val parts =
      Files.list(dir).iterator.asScala.toVector.filter(_.getFileName.toString.startsWith("part-"))
    assert(parts.exists(p => Files.readAllLines(p, UTF_8).size > 1), "a part holds enough to sort")
    parts.foreach { part =>
      val keys = Files
        .readAllLines(part, UTF_8)
        .asScala
        .toVector
        .map(j => s"C|${Outputs.Topics}|${Wire.decode[Topic](j).toOption.get.sourceTopicKey}")
      val sorted = keys.sortWith { (a, b) =>
        java.util.Arrays.compareUnsigned(a.getBytes(UTF_8), b.getBytes(UTF_8)) < 0
      }
      assertEquals(keys, sorted, s"$part")
    }
    val topics = linesOf(openalex, Outputs.Topics).map(j => Wire.decode[Topic](j).toOption.get)
    assertEquals(topics.map(_.topicId).distinct.size, topics.size)
    assert(
      topics.exists(_.provenance.inputRecordCount > 1),
      "a shared topic records its group size"
    )
    assert(counter(openalex, Counters.Detail, "ENRICHMENT_CONSOLIDATED") > 0)
  }

  test("J04 finds cross-source exact matches, in a join carrying every participating dataset") {
    val j04 = stage(sampleResults, "J04b-ExactIdentifierJoin")
    assertEquals(j04.datasetId, "crossref+dblp+openalex+opencitations+ror")
    val matches =
      linesOf(j04, Outputs.ExactMatches).map(j => Wire.decode[ExactIdentifierMatch](j).toOption.get)
    assert(
      matches.exists(m =>
        m.identifierType == IdentifierType.Doi && m.members
          .map(_.source)
          .toSet
          .contains(SourceType.Dblp) &&
          m.members.map(_.source).toSet.contains(SourceType.OpenAlex)
      )
    )
    val orcid = matches.filter(_.identifierType == IdentifierType.Orcid)
    assert(
      orcid.exists(_.identifierValue == "0000-0002-1825-0097"),
      "the synthetic ORCID aliases meet"
    )
    assert(matches.forall(_.provenance.inputRecordCount >= 2))
    assertEquals(
      scholar(j04, Counters.Conflict),
      matches.count(_.outcome == ExactMatchOutcome.Conflict).toLong
    )
  }

  test("J05 and J06 produce valid candidates with features and no judgement") {
    val j05 = stage(sampleResults, "J05b-BlockingKey")
    assertEquals(j05.datasetId, "crossref+dblp+openalex")
    assert(linesOf(j05, Outputs.BlockKeys).forall(j => Wire.decode[BlockingKeyRecord](j).isRight))
    val j06 = stage(sampleResults, "J06b-CandidateJoin")
    val candidates =
      linesOf(j06, Outputs.Candidates).map(j => Wire.decode[MatchCandidate](j).toOption.get)
    assert(candidates.nonEmpty)
    assertEquals(
      candidates.map(_.candidateId).distinct.size,
      candidates.size,
      "one candidate per pair"
    )
    assert(candidates.forall(_.featureSetVersion == "hadoop-candidate-features-v1"))
    assert(candidates.exists(c => c.entityKind == MatchEntityKind.Researcher))
    val raw = linesOf(j06, Outputs.Candidates).mkString("\n")
    assert(
      !raw.contains("\"score\"") && !raw.contains("\"decision\"") && !raw.contains("\"outcome\"")
    )
  }

  test("J07 and J08: team counts and pair counts agree with n * (n - 1) / 2, for every real team") {
    Seq("dblp", "openalex", "crossref").foreach { d =>
      val j07 = stage(sampleResults, "J07-PublicationTeam", d)
      val j08 = stage(sampleResults, "J08-CoauthorPairExpansion", d)
      val teams =
        linesOf(j07, Outputs.Teams).map(j => Wire.decode[MentionTeamRecord](j).toOption.get)
      val pairs =
        linesOf(j08, Outputs.Pairs).map(j => Wire.decode[MentionPairCandidate](j).toOption.get)
      val expected = teams.map(t => t.teamSize.toLong * (t.teamSize - 1) / 2).sum
      assertEquals(pairs.size.toLong, expected, d)
      assertEquals(scholar(j08, Counters.EmittedPair), expected, d)
      assertEquals(
        linesOf(j07, Outputs.AuthorPapers).size.toLong,
        teams.map(_.teamSize.toLong).sum,
        d
      )
      assert(pairs.forall(p => p.left.position < p.right.position), d)
      // Every pair states its work's year, including no year for an enrichment work with none.
      val teamYears = teams.map(t => t.sourceWorkKey -> t.year).toMap
      pairs.foreach(p => assertEquals(p.year, teamYears(p.sourceWorkKey), p.sourceWorkKey))
      if d == "dblp" then assert(pairs.forall(_.year.isDefined), d)
      val byWork = pairs.groupBy(p => p.sourceWorkKey)
      teams.foreach { t =>
        val mine = byWork.getOrElse(t.sourceWorkKey, Vector.empty)
        assertEquals(mine.size.toLong, t.teamSize.toLong * (t.teamSize - 1) / 2, t.sourceWorkKey)
      }
    }
  }

  test("J09 exports partitioned files, and passes records through with their own provenance") {
    val j09 = stage(sampleResults, "J09-GraphCandidateExport")
    Seq(
      "work",
      "author-mention",
      "team",
      "author-paper",
      "pair-candidate",
      "topic",
      "institution",
      "venue",
      "citation",
      "enrichment-attribute",
      "enrichment-mention-institution"
    ).foreach { d =>
      assert(linesOf(j09, d).nonEmpty, d)
      assert(j09.partFiles.get(d).exists(_ > 0), d)
    }
    val works = linesOf(j09, "work").map(j => Wire.decode[WorkRecord](j).toOption.get)
    assert(works.exists(_.provenance.stage == "J01-DblpExtract"))
    assert(works.exists(_.provenance.stage == "J02-SourceNormalize"))
    val institutions =
      linesOf(j09, "institution").map(j => Wire.decode[Institution](j).toOption.get)
    assertEquals(
      institutions.map(_.institutionId).distinct.size,
      institutions.size,
      "kept once across datasets"
    )
    assertEquals(
      counter(j09, "hadoop.task", "MAP_INPUT_RECORDS"),
      scholar(j09, Counters.Accepted) + scholar(j09, Counters.Duplicate) + scholar(
        j09,
        Counters.Rejected
      )
    )
  }

  test("every job has a valid sidecar with real counters, and required counters are present") {
    sampleResults.foreach { r =>
      val dir = Paths.get(java.net.URI.create(r.outputUri))
      val text = new String(Files.readAllBytes(dir.resolve(JobRunner.JobSidecar)), UTF_8)
      val p = Wire.decode[Provenance](text).toOption.get
      assertEquals(p.runId, r.provenance.runId)
      assertEquals(p.gitCommit, Fixtures.Commit)
      // Read here without the parser, so this still fails if the sidecar states the wrong manifest.
      val manifestBytes = Files.readAllBytes(manifest)
      val manifestVersion = new String(manifestBytes, UTF_8).linesIterator
        .collectFirst { case l if l.startsWith("manifest_version:") => l.split('"')(1) }
      assert(
        manifestVersion.exists(_.matches("""\d{4}-\d{2}-\d{2}\.\d+""")),
        manifestVersion.toString
      )
      assertEquals(p.manifestVersion, manifestVersion)
      assertEquals(
        p.manifestChecksum,
        Some(
          "sha256:" + java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(manifestBytes)
            .map(b => f"${b & 0xff}%02x")
            .mkString
        )
      )
      assert(
        p.counters.exists(c =>
          c.group == "scholarchain.parameters" && c.name == "git-dirty" && c.value == 1L
        )
      )
      Counters.Required.foreach(n =>
        assert(
          p.counters.exists(c => c.group == Counters.Group && c.name == n),
          s"${r.stage} misses $n"
        )
      )
      assert(Files.exists(dir.resolve(JobRunner.ParameterFile)))
      assert(
        r.outputUri.contains(s"/snapshot=${r.snapshot}/run=${JobRunner.runHex(p.runId.value)}")
      )
      if p.rejectedRecordCount > 0 then assert(p.rejectedRecordUris.nonEmpty)
      r.outputs.foreach(o =>
        assert(Files.exists(dir.resolve(o).resolve(JobRunner.JobSidecar)), s"$o sidecar")
      )
    }
  }

  test("counters balance: every input record of every job is accepted, rejected, or a duplicate") {
    sampleResults.foreach { r =>
      val input = scholar(r, Counters.Input)
      val accepted = scholar(r, Counters.Accepted)
      val rejected = scholar(r, Counters.Rejected)
      val duplicate = scholar(r, Counters.Duplicate)
      r.stage match
        case "J01-DblpExtract" | "J02-SourceNormalize" =>
          // A superseded duplicate is also a rejected record in these jobs.
          assertEquals(input, accepted + rejected, s"${r.stage} ${r.datasetId}")
        case "J09-GraphCandidateExport" =>
          assertEquals(input, accepted + rejected + duplicate, r.stage)
        case "J05b-BlockingKey" =>
          assertEquals(input, accepted + scholar(r, Counters.RejectedField), r.stage)
        case _ => assertEquals(input, accepted + rejected, s"${r.stage} ${r.datasetId}")
      assertEquals(
        input,
        counter(r, "hadoop.task", "MAP_INPUT_RECORDS"),
        s"${r.stage} ${r.datasetId}"
      )
    }
  }

  test("largest-value metrics are in the sidecar") {
    assert(
      counter(
        stage(sampleResults, "J07-PublicationTeam", "dblp"),
        "scholarchain.max",
        "max-team-size"
      ) > 0
    )
    assert(
      counter(
        stage(sampleResults, "J08-CoauthorPairExpansion", "dblp"),
        "scholarchain.max",
        "largest-pair-expansion"
      ) > 0
    )
    assert(
      counter(
        stage(sampleResults, "J05b-BlockingKey"),
        "scholarchain.max",
        "largest-blocking-group"
      ) > 0
    )
  }

  test("a rerun over the same inputs does no new work, and reuses each finished job") {
    val conf = LocalHadoop.conf(scratch.resolve("clean-rerun/s"))
    val root = scratch.resolve("clean-rerun/pipeline")
    val before = runChain(conf, root, allSamples, "--git-dirty", "false")
    assert(before.forall(!_.reused))
    val again = runChain(conf, root, allSamples, "--git-dirty", "false")
    assert(again.forall(_.reused))
    assertEquals(again.map(_.outputUri), before.map(_.outputUri))
    assertEquals(again.map(_.provenance), before.map(_.provenance))
  }

  test("M1 a second dirty run at the same path refuses reuse, and leaves the output alone") {
    val conf = LocalHadoop.conf(scratch.resolve("dirty-rerun/s"))
    val root = scratch.resolve("dirty-rerun/pipeline")
    val input = dblpOnly(samples.resolve("synthetic/dblp-edge-cases.xml"))
    val first = runChain(conf, root, input)
    val j01 = Paths.get(java.net.URI.create(stage(first, "J01-DblpExtract").outputUri))
    val sums = LocalHadoop.checksums(j01)
    val refusal = intercept[IllegalStateException](runChain(conf, root, input))
    assert(refusal.getMessage.contains("tree is dirty"), refusal.getMessage)
    assertEquals(LocalHadoop.checksums(j01), sums)
  }

  test("M3 a changed task setting changes the output path, and is in the job's parameters") {
    val base = scratch.resolve("task-setting")
    val input = dblpOnly(samples.resolve("synthetic/dblp-edge-cases.xml"))
    def j01With(key: String, value: Int, name: String) =
      val conf = LocalHadoop.conf(base.resolve(s"s-$name"))
      conf.setInt(key, value)
      stage(runChain(conf, base.resolve(s"p-$name"), input), "J01-DblpExtract").outputUri
        .replace(s"p-$name", "p")
    val plain = stage(
      runChain(LocalHadoop.conf(base.resolve("s")), base.resolve("p"), input),
      "J01-DblpExtract"
    ).outputUri
    val keys = Seq(ConfKeys.MaxRecordBytes, ConfKeys.MaxPrologBytes, ConfKeys.MaxLineBytes)
    val changed = keys.zipWithIndex.map((k, i) => j01With(k, 200000 + i, s"v$i"))
    assertEquals((plain +: changed).distinct.size, 1 + keys.size, "one path per value")
    val parameters = ujson.read(
      new String(
        Files.readAllBytes(Paths.get(java.net.URI.create(plain)).resolve(JobRunner.ParameterFile)),
        UTF_8
      )
    )
    keys.foreach(k => assert(parameters.obj.contains(k), k))
  }

  test("a changed parameter gets a different output path") {
    val conf = LocalHadoop.conf(scratch.resolve("param/scratch"))
    val root = scratch.resolve("param/pipeline")
    val one = runChain(conf, root, dblpOnly(samples.resolve("synthetic/dblp-edge-cases.xml")))
    val two = runChain(
      conf,
      root,
      dblpOnly(samples.resolve("synthetic/dblp-edge-cases.xml")),
      "--max-block-size",
      "2"
    )
    assertNotEquals(
      stage(one, "J01-DblpExtract").outputUri,
      stage(two, "J01-DblpExtract").outputUri
    )
  }

  test("a job refuses an upstream output with no sidecar") {
    val conf = LocalHadoop.conf(scratch.resolve("nosidecar/scratch"))
    val root = scratch.resolve("nosidecar/pipeline")
    val results = runChain(conf, root, dblpOnly(samples.resolve("synthetic/dblp-edge-cases.xml")))
    val j01 = stage(results, "J01-DblpExtract")
    val works = Paths.get(java.net.URI.create(j01.outputUri)).resolve(Outputs.Works)
    Files.delete(works.resolve(JobRunner.JobSidecar))
    val config = PipelineConfig
      .parse(args(root, dblpOnly(samples.resolve("synthetic/dblp-edge-cases.xml"))))
      .toOption
      .get
    val manifestInfo = ManifestInfo("m", Fixtures.Manifest, Map("dblp" -> "dblp-2026-10-03"))
    val runner = new JobRunner(conf, config, manifestInfo)
    val spec = JobSpec(
      "J03-ExactIdentifierIndex",
      "dblp",
      "dblp-2026-10-03",
      Nil,
      Seq(JobInput(j01, Outputs.Works)),
      scholarchain.hadoop.pipeline.JobInputs.Text,
      classOf[scholarchain.hadoop.jobs.ExactIndexMapper],
      classOf[scholarchain.hadoop.jobs.ExactIndexReducer]
    )
    val failure = intercept[IllegalStateException](runner.run(spec))
    assert(failure.getMessage.contains("not a valid input"), failure.getMessage)
  }

  test("an interrupted output, with no sidecar, stops the run rather than being overwritten") {
    val conf = LocalHadoop.conf(scratch.resolve("partial/scratch"))
    val root = scratch.resolve("partial/pipeline")
    val input = dblpOnly(samples.resolve("synthetic/dblp-edge-cases.xml"))
    val results = runChain(conf, root, input)
    val j01 = Paths.get(java.net.URI.create(stage(results, "J01-DblpExtract").outputUri))
    Files.delete(j01.resolve(JobRunner.JobSidecar))
    val failure = intercept[IllegalStateException](runChain(conf, root, input))
    assert(failure.getMessage.contains("interrupted run"), failure.getMessage)
    assert(Files.exists(j01.resolve(Outputs.Works)), "existing output is untouched")
  }

  // ---- Determinism ----------------------------------------------------------------------------

  /** Runs a chain to a root, then moves it aside, so that the next run writes the same URIs. */
  private def runAndKeep(
      conf: Configuration,
      root: Path,
      keep: Path,
      inputs: Map[String, Seq[String]],
      extra: String*
  ): Map[String, String] =
    runChain(conf, root, inputs, extra*)
    Files.createDirectories(keep.getParent)
    Files.move(root, keep, StandardCopyOption.ATOMIC_MOVE)
    LocalHadoop.checksums(keep)

  test("two runs of the whole chain give byte-identical output, sidecars, and counters") {
    val base = scratch.resolve("determinism")
    val root = base.resolve("pipeline")
    val first =
      runAndKeep(LocalHadoop.conf(base.resolve("s1")), root, base.resolve("run1"), allSamples)
    val second =
      runAndKeep(LocalHadoop.conf(base.resolve("s2")), root, base.resolve("run2"), allSamples)
    assert(first.nonEmpty)
    assertEquals(second, first)
    assert(first.keys.exists(_.endsWith(JobRunner.JobSidecar)))
    assert(first.keys.exists(_.contains("part-r-")))
  }

  test("the output does not depend on input splits, or on parallel task timing") {
    val base = scratch.resolve("splits")
    val root = base.resolve("pipeline")
    val input = dblpOnly(samples.resolve("dblp/dblp-sample.xml"))
    val whole = runAndKeep(LocalHadoop.conf(base.resolve("s1")), root, base.resolve("whole"), input)
    val conf = LocalHadoop.conf(base.resolve("s2"))
    conf.setLong("mapreduce.input.fileinputformat.split.maxsize", 700L)
    conf.setLong("mapreduce.input.fileinputformat.split.minsize", 1L)
    conf.setLong("fs.local.block.size", 700L)
    conf.setInt("mapreduce.local.map.tasks.maximum", 4)
    val split = runAndKeep(conf, root, base.resolve("split"), input)
    assertEquals(split, whole)
  }

  test("the record reader splits a real file: the split job maps more than one task") {
    val base = scratch.resolve("task-count")
    val conf = LocalHadoop.conf(base.resolve("s"))
    conf.setLong("mapreduce.input.fileinputformat.split.maxsize", 700L)
    conf.setLong("fs.local.block.size", 700L)
    val root = base.resolve("pipeline")
    val job = org.apache.hadoop.mapreduce.Job.getInstance(conf)
    org.apache.hadoop.mapreduce.lib.input.FileInputFormat
      .addInputPath(
        job,
        new org.apache.hadoop.fs.Path(LocalHadoop.uri(samples.resolve("dblp/dblp-sample.xml")))
      )
    val splits = new scholarchain.hadoop.dblp.DblpXmlInputFormat().getSplits(job)
    assert(splits.size > 10, s"only ${splits.size} splits")
    // Only J01 is asserted on. Running the whole chain here took 2,180 map tasks for its 2 s of J01.
    val config = PipelineConfig
      .parse(args(root, dblpOnly(samples.resolve("dblp/dblp-sample.xml"))))
      .fold(m => throw IllegalArgumentException(m), identity)
    val j01 =
      new JobRunner(
        conf,
        config,
        ManifestInfo("m", Fixtures.Manifest, Map("dblp" -> "dblp-sample"))
      )
        .run(
          JobSpec(
            "J01-DblpExtract",
            "dblp",
            "dblp-sample",
            config.inputs("dblp"),
            Nil,
            classOf[scholarchain.hadoop.dblp.DblpXmlInputFormat],
            classOf[scholarchain.hadoop.jobs.DblpExtractMapper],
            classOf[scholarchain.hadoop.jobs.NormalizeReducer]
          )
        )
    assertEquals(scholar(j01, Counters.Input), 63L, "no record lost or repeated across many splits")
    assertEquals(counter(j01, "hadoop.task", "MAP_INPUT_RECORDS"), 63L)
  }

  // ---- Shuffle behaviour, read back from the files that a real job wrote -------------------------

  test("each line is in the partition its group hashes to, and each part file is sorted") {
    val j03 = stage(sampleResults, "J03-ExactIdentifierIndex", "dblp")
    val dir = Paths.get(java.net.URI.create(s"${j03.outputUri}/${Outputs.Entries}"))
    val parts =
      Files.list(dir).iterator.asScala.toVector.filter(_.getFileName.toString.startsWith("part-r-"))
    assert(parts.nonEmpty)
    parts.foreach { part =>
      val number = part.getFileName.toString.stripPrefix("part-r-").toInt
      val groups = Files
        .readAllLines(part, UTF_8)
        .asScala
        .toVector
        .map(j => Wire.decode[ExactIdentifierEntry](j).toOption.get)
        .map(scholarchain.hadoop.jobs.IdentifierIndex.joinGroup("E", _))
      groups.foreach { g =>
        assertEquals(StableKeyHash.partition(StableKeyHash.fnv1a64(g), 3), number, g)
      }
      val bytes = groups.map(_.getBytes(UTF_8).toVector.map(_ & 0xff))
      val sorted = bytes.sortWith { (a, b) =>
        a.zip(b).collectFirst { case (x, y) if x != y => x < y }.getOrElse(a.length < b.length)
      }
      assertEquals(bytes, sorted, s"$part")
    }
  }

  test("map output really is compressed: a codec that does not exist fails the job") {
    val base = scratch.resolve("codec")
    val failure = intercept[Exception] {
      runChain(
        LocalHadoop.conf(base.resolve("s")),
        base.resolve("pipeline"),
        dblpOnly(samples.resolve("synthetic/dblp-edge-cases.xml")),
        "--map-output-codec",
        "no.such.Codec"
      )
    }
    assert(failure.getMessage.nonEmpty)
  }

  test("map output really is compressed: fewer materialized bytes than raw, per job") {
    val base = scratch.resolve("compressed")
    Files.createDirectories(base)
    val input = base.resolve("input.xml")
    Files.write(input, gzipFixture(400))
    val j01 = stage(
      runChain(LocalHadoop.conf(base.resolve("s")), base.resolve("pipeline"), dblpOnly(input)),
      "J01-DblpExtract"
    )
    assert(j01.mapOutputBytes > 100000L, s"${j01.mapOutputBytes}")
    assert(
      j01.mapOutputMaterializedBytes * 3 < j01.mapOutputBytes,
      s"${j01.mapOutputMaterializedBytes} of ${j01.mapOutputBytes}"
    )
  }

  // ---- Record reader, through a real job ---------------------------------------------------------

  private def gzip(bytes: Array[Byte]): Array[Byte] =
    val out = new java.io.ByteArrayOutputStream()
    val gz = new java.util.zip.GZIPOutputStream(out)
    gz.write(bytes)
    gz.close()
    out.toByteArray

  /** Many records with a mixture of text, so gzip output is long enough to cut in the middle. */
  private def gzipFixture(records: Int): Array[Byte] =
    val body = (1 to records).map { i =>
      s"""<article mdate="2020-01-01" key="g/R$i"><author>Author ${i * 7919}</author><title>Paper number ${i * 104729}.</title><year>2020</year></article>"""
    }
    ("<dblp>\n" + body.mkString("\n") + "\n</dblp>\n").getBytes(ISO_8859_1)

  test("gzip input is one split and reads every record") {
    val base = scratch.resolve("gzip")
    Files.createDirectories(base)
    val input = base.resolve("whole.xml.gz")
    Files.write(input, gzip(gzipFixture(50)))
    val results =
      runChain(LocalHadoop.conf(base.resolve("s")), base.resolve("pipeline"), dblpOnly(input))
    assertEquals(scholar(stage(results, "J01-DblpExtract"), Counters.Accepted), 50L)
  }

  test("a cut gzip prefix needs an explicit flag, and then its cut record is rejected, not lost") {
    val base = scratch.resolve("gzip-cut")
    Files.createDirectories(base)
    val compressed = gzip(gzipFixture(2000))
    val input = base.resolve("dump.xml.gz.bytes-0-999")
    Files.write(input, compressed.take(compressed.length / 2))

    val refused = intercept[IllegalStateException] {
      runChain(LocalHadoop.conf(base.resolve("s1")), base.resolve("refused"), dblpOnly(input))
    }
    assert(refused.getMessage.contains("failed"), refused.getMessage)

    val results = runChain(
      LocalHadoop.conf(base.resolve("s2")),
      base.resolve("accepted"),
      dblpOnly(input),
      "--allow-truncated-gzip"
    )
    val j01 = stage(results, "J01-DblpExtract")
    assert(scholar(j01, Counters.Accepted) > 100L)
    assertEquals(counter(j01, Counters.Detail, "DBLP_GZIP_TRUNCATED_TAIL"), 1L)
    assertEquals(counter(j01, Counters.RejectedByReason, "truncated-record"), 1L)
    assertEquals(scholar(j01, Counters.Rejected), 1L)
    assertEquals(scholar(j01, Counters.Input), scholar(j01, Counters.Accepted) + 1L)
  }

  test("a record over the size limit is rejected, and the records around it survive") {
    val base = scratch.resolve("big-record")
    Files.createDirectories(base)
    val input = base.resolve("big.xml")
    val xml =
      s"""<dblp>
         |<article key="ok/1"><title>One.</title><year>2020</year></article>
         |<article key="big/1"><title>${"long " * 200}.</title><year>2020</year></article>
         |<article key="ok/2"><title>Two.</title><year>2020</year></article>
         |</dblp>""".stripMargin
    Files.write(input, xml.getBytes(ISO_8859_1))
    val conf = LocalHadoop.conf(base.resolve("s"))
    conf.setInt(ConfKeys.MaxRecordBytes, 200)
    val results = runChain(conf, base.resolve("pipeline"), dblpOnly(input))
    val j01 = stage(results, "J01-DblpExtract")
    assertEquals(scholar(j01, Counters.Input), 3L)
    assertEquals(scholar(j01, Counters.Accepted), 2L)
    assertEquals(counter(j01, Counters.RejectedByReason, "record-too-large"), 1L)
  }

  test("an entity declared in the prolog resolves in records that land in later splits") {
    val base = scratch.resolve("declared-entity")
    Files.createDirectories(base)
    val input = base.resolve("entities.xml")
    val padding = (1 to 60).map { i =>
      s"""<article key="p/$i"><author>Name $i</author><title>Paper $i.</title><year>2020</year></article>"""
    }
    val xml =
      s"""<?xml version="1.0" encoding="ISO-8859-1"?>
         |<!DOCTYPE dblp SYSTEM "dblp.dtd" [ <!ENTITY conf "Declared Conference"> ]>
         |<dblp>
         |${padding.mkString("\n")}
         |<inproceedings key="late/1"><title>Late.</title><year>2020</year><booktitle>&conf;</booktitle></inproceedings>
         |</dblp>""".stripMargin
    Files.write(input, xml.getBytes(ISO_8859_1))
    val conf = LocalHadoop.conf(base.resolve("s"))
    conf.setLong("mapreduce.input.fileinputformat.split.maxsize", 600L)
    conf.setLong("fs.local.block.size", 600L)
    val results = runChain(conf, base.resolve("pipeline"), dblpOnly(input))
    val j01 = stage(results, "J01-DblpExtract")
    assertEquals(scholar(j01, Counters.Input), 61L)
    assertEquals(scholar(j01, Counters.Rejected), 0L)
    val venues = linesOf(j01, Outputs.Venues).map(j => Wire.decode[Venue](j).toOption.get)
    assert(venues.exists(_.name == "Declared Conference"))
  }

  // ---- Core pre-resolution contracts, through real jobs -------------------------------------------

  /** A refused slot leaves a position gap, one person is listed twice, and there is an abstract. */
  private lazy val preResolutionResults: Seq[JobResult] =
    val base = scratch.resolve("pre-resolution")
    Files.createDirectories(base)
    val input = base.resolve("works.jsonl")
    val line =
      """{"id":"https://openalex.org/W1","title":"Gap Paper","publication_year":2020,""" +
        """"abstract_inverted_index":{"hello":[0],"world":[1]},"authorships":[""" +
        """{"author":{"id":null,"display_name":null}},""" +
        """{"author":{"id":"https://openalex.org/A1","display_name":"Ann Lee"},""" +
        """"institutions":[{"id":"https://openalex.org/I1","display_name":"Uni"}]},""" +
        """{"author":{"id":"https://openalex.org/A2","display_name":"Bo Wu"}},""" +
        """{"author":{"id":"https://openalex.org/A1","display_name":"Ann Lee"}}]}"""
    Files.write(input, (line + "\n").getBytes(UTF_8))
    runChain(
      LocalHadoop.conf(base.resolve("s")),
      base.resolve("pipeline"),
      Map("openalex" -> Seq(LocalHadoop.uri(input)))
    )

  test("a refused slot leaves a gap: three mentions at 1, 2, 3 give three pairs, by hand") {
    val j07 = stage(preResolutionResults, "J07-PublicationTeam")
    val team = linesOf(j07, Outputs.Teams).map(j => Wire.decode[MentionTeamRecord](j).toOption.get)
    assertEquals(team.map(_.teamSize), Vector(3))
    assertEquals(team.head.members.map(_.position), Seq(1, 2, 3))
    val j08 = stage(preResolutionResults, "J08-CoauthorPairExpansion")
    val pairs =
      linesOf(j08, Outputs.Pairs).map(j => Wire.decode[MentionPairCandidate](j).toOption.get)
    assertEquals(
      pairs.map(p => p.left.position -> p.right.position),
      Vector(1 -> 2, 1 -> 3, 2 -> 3)
    )
    assertEquals(scholar(j08, Counters.EmittedPair), 3L)
  }

  test("a person listed twice is a valid pair through a real job, flagged and not dropped") {
    val j08 = stage(preResolutionResults, "J08-CoauthorPairExpansion")
    val pairs =
      linesOf(j08, Outputs.Pairs).map(j => Wire.decode[MentionPairCandidate](j).toOption.get)
    assertEquals(
      pairs.map(p => (p.left.position, p.right.position, p.sameAuthorKey)),
      Vector((1, 2, false), (1, 3, true), (2, 3, false))
    )
  }

  test("every export file decodes under its core contract, with embedded provenance intact") {
    val j09 = stage(preResolutionResults, "J09-GraphCandidateExport")
    val team = linesOf(j09, "team").map(j => Wire.decode[MentionTeamRecord](j))
    val papers = linesOf(j09, "author-paper").map(j => Wire.decode[AuthorPaperRecord](j))
    val pairs = linesOf(j09, "pair-candidate").map(j => Wire.decode[MentionPairCandidate](j))
    val attributes =
      linesOf(j09, "enrichment-attribute").map(j => Wire.decode[SourceAttributeRecord](j))
    val abstracts = linesOf(j09, "enrichment-abstract").map(j => Wire.decode[AbstractTextRecord](j))
    val links =
      linesOf(j09, "enrichment-mention-institution").map(j =>
        Wire.decode[MentionInstitutionRecord](j)
      )
    Seq(
      "team" -> team,
      "author-paper" -> papers,
      "pair-candidate" -> pairs,
      "enrichment-abstract" -> abstracts,
      "enrichment-mention-institution" -> links
    ).foreach { (name, decoded) =>
      assert(decoded.nonEmpty, name)
      assert(decoded.forall(_.isRight), s"$name: ${decoded.filter(_.isLeft).take(1)}")
    }
    assert(attributes.forall(_.isRight))
    assertEquals(team.size, 1)
    assertEquals(papers.size, 3)
    assertEquals(pairs.size, 3)
    assertEquals(abstracts.flatMap(_.toOption).map(_.text), Vector("hello world"))
    assertEquals(
      team.flatMap(_.toOption).map(_.provenance.inputRecordCount),
      Vector(4L),
      "a work and its 3 mentions"
    )
    assertEquals(pairs.flatMap(_.toOption).map(_.provenance.inputRecordCount).distinct, Vector(3L))
    assert(pairs.flatMap(_.toOption).forall(_.provenance.outputRecordCount == 1L))
    assertEquals(scholar(j09, Counters.SchemaFailure), 0L)
  }

  // ---- Oversize policies, on a fixture small enough to check by hand ---------------------------

  /** Twelve papers by one common name, plus teams of 1, 2, 3, 5, and 7 authors. */
  private def fixture(path: Path): Unit =
    val common = (1 to 12).map { i =>
      s"""<inproceedings mdate="2020-01-01" key="c/Common$i"><author>Wei Wang</author><title>Common $i.</title><year>2020</year></inproceedings>"""
    }
    val teams = Seq(1, 2, 3, 5, 7).map { n =>
      val authors = (1 to n).map(i => s"<author>Team$n Member$i</author>").mkString
      s"""<article mdate="2020-01-01" key="t/Team$n">$authors<title>Team of $n.</title><year>2021</year></article>"""
    }
    val xml = "<dblp>\n" + (common ++ teams).mkString("\n") + "\n</dblp>\n"
    Files.write(path, xml.getBytes(ISO_8859_1))

  private lazy val oversizeResults: Seq[JobResult] =
    val base = scratch.resolve("oversize")
    Files.createDirectories(base)
    val input = base.resolve("fixture.xml")
    fixture(input)
    runChain(
      LocalHadoop.conf(base.resolve("s")),
      base.resolve("pipeline"),
      dblpOnly(input),
      "--max-block-size",
      "4",
      "--oversize-team-threshold",
      "3",
      "--team-expansion-limit",
      "5"
    )

  test("hand-checked pairs: teams of 1, 2, 3, 5 give 0, 1, 3, 10; a team of 7 is over the limit") {
    val j08 = stage(oversizeResults, "J08-CoauthorPairExpansion")
    val pairs =
      linesOf(j08, Outputs.Pairs).map(j => Wire.decode[MentionPairCandidate](j).toOption.get)
    val counts = pairs.groupBy(_.sourceWorkKey).view.mapValues(_.size).toMap
    assertEquals(counts.get("t/Team1"), None)
    assertEquals(counts.get("t/Team2"), Some(1))
    assertEquals(counts.get("t/Team3"), Some(3))
    assertEquals(counts.get("t/Team5"), Some(10))
    assertEquals(counts.get("t/Team7"), None)
    assertEquals(scholar(j08, Counters.EmittedPair), 14L)
    assertEquals(counter(j08, "scholarchain.max", "largest-pair-expansion"), 10L)
  }

  test("oversize teams: both are counted; the one over the limit is reported, and stays in teams") {
    val j07 = stage(oversizeResults, "J07-PublicationTeam")
    val j08 = stage(oversizeResults, "J08-CoauthorPairExpansion")
    assertEquals(
      scholar(j07, Counters.OversizeAuthorTeam),
      2L,
      "teams of 5 and 7 pass the threshold of 3"
    )
    assertEquals(scholar(j08, Counters.OversizeAuthorTeam), 2L)
    assertEquals(counter(j07, "scholarchain.max", "max-team-size"), 7L)
    val teams = linesOf(j07, Outputs.Teams).map(j => Wire.decode[MentionTeamRecord](j).toOption.get)
    assertEquals(teams.find(_.sourceWorkKey == "t/Team7").map(_.teamSize), Some(7))
    val rs = rejects(j08)
    assertEquals(rs.map(_.reason), Vector("oversize-team-not-expanded"))
    assert(rs.head.detail.contains("21 pairs"), rs.head.detail)
    assertEquals(scholar(j08, Counters.RejectedField), 1L)
    val pairs =
      linesOf(j08, Outputs.Pairs).map(j => Wire.decode[MentionPairCandidate](j).toOption.get)
    assert(
      pairs.filter(_.sourceWorkKey == "t/Team5").forall(_.oversizeTeam),
      "a team of 5 is expanded and flagged"
    )
    assert(pairs.filter(_.sourceWorkKey == "t/Team3").forall(!_.oversizeTeam))
  }

  test(
    "a common name passes the maximum: audited, fully recorded, and never expanded under that key"
  ) {
    val j05 = stage(oversizeResults, "J05b-BlockingKey")
    val blocks =
      linesOf(j05, Outputs.OversizeBlocks).map(j => Wire.decode[OversizeBlock](j).toOption.get)
    val name = blocks.find(b => b.key == BlockKey(BlockingKeyType.NormalizedName, "wei wang")).get
    assertEquals(name.memberCount, 12L)
    assertEquals(name.maxBlockSize, 4L)
    assertEquals(name.disposition, OversizeBlockDisposition.FallbackKeys)
    assert(name.membersUri.startsWith(j05.outputUri))
    val keyRecords =
      linesOf(j05, Outputs.BlockKeys).map(j => Wire.decode[BlockingKeyRecord](j).toOption.get)
    assertEquals(keyRecords.count(_.key == name.key), 12, "the audit artifact holds every member")
    assertEquals(scholar(j05, Counters.OversizeBlock), blocks.size.toLong)
    assert(counter(j05, "scholarchain.max", "largest-blocking-group") >= 12L)
  }

  test("fallback keys that are still oversize end as not-expanded, and generate no pair") {
    val fallback = stage(oversizeResults, "J05c-BlockingKeyFallback")
    val blocks =
      linesOf(fallback, Outputs.OversizeBlocks).map(j => Wire.decode[OversizeBlock](j).toOption.get)
    assert(blocks.nonEmpty)
    assert(blocks.forall(_.disposition == OversizeBlockDisposition.NotExpanded))
    assert(blocks.exists(_.key.keyValue == "normalized-name:wei wang|year=2020"))
    assertEquals(scholar(fallback, Counters.OversizeBlock), blocks.size.toLong)
    val candidates = linesOf(stage(oversizeResults, "J06b-CandidateJoin"), Outputs.Candidates)
      .map(j => Wire.decode[MatchCandidate](j).toOption.get)
    val keys = candidates.flatMap(_.blockingKeys).toSet
    assert(!keys.contains(BlockKey(BlockingKeyType.NormalizedName, "wei wang")))
    assert(!keys.exists(_.keyValue == "normalized-name:wei wang|year=2020"))
  }

  test("a block within the maximum expands to s * (s - 1) / 2 pairs") {
    val j06a = stage(oversizeResults, "J06a-CandidatePairs")
    val ready = linesOf(stage(oversizeResults, "J05b-BlockingKey"), Outputs.ReadyBlocks)
      .map(j => upickle.default.read[KeyedMember](j))
    val expected = ready.groupBy(_.key).values.map(g => g.size.toLong * (g.size - 1) / 2).sum
    val fallbackReady =
      linesOf(stage(oversizeResults, "J05c-BlockingKeyFallback"), Outputs.ReadyBlocks)
        .map(j => upickle.default.read[KeyedMember](j))
    val expectedFallback =
      fallbackReady.groupBy(_.key).values.map(g => g.size.toLong * (g.size - 1) / 2).sum
    assertEquals(linesOf(j06a, Outputs.KeyedPairs).size.toLong, expected + expectedFallback)
    assert(ready.map(_.key).distinct.nonEmpty)
    ready.groupBy(_.key).values.foreach(g => assert(g.size <= 4))
  }
