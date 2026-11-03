package scholarchain.tests.hadoop

import scholarchain.core.model.{Provenance, WorkRecord}
import scholarchain.core.wire.Wire
import scholarchain.hadoop.common.Counters
import scholarchain.hadoop.pipeline.*
import scholarchain.hadoop.testsupport.{Fixtures, LocalHadoop}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** The manifest check through `PipelineDriver.runChain`, without the `--unverified-inputs` flag that
  * every other suite here uses, and what keeps an unverified run from passing for a verified one.
  */
class InputVerificationThroughDriverSuite extends AdversarialSuite:
  private val repo = AdversarialSuite.manifest.getParent.getParent
  private val sample = repo.resolve("datasets/samples/dblp/dblp-sample.xml")

  private def config(root: Path, manifest: Path, input: Path, extra: String*): PipelineConfig =
    PipelineConfig
      .parse(
        Seq(
          "--output-root",
          LocalHadoop.uri(root),
          "--manifest",
          LocalHadoop.uri(manifest),
          "--git-commit",
          Fixtures.Commit,
          "--git-dirty",
          "false",
          "--reducers",
          "2",
          "--input",
          s"dblp=${LocalHadoop.uri(input)}"
        ) ++ extra
      )
      .fold(m => throw IllegalArgumentException(m), identity)

  /** The refusal message, having checked that no job ran and no output exists. */
  private def refusal(base: Path, manifest: Path, input: Path): String =
    val root = base.resolve("pipeline")
    val failure = intercept[IllegalArgumentException] {
      PipelineDriver.runChain(conf(base), config(root, manifest, input))
    }
    assert(!Files.exists(root), s"no job may run, but $root exists")
    assert(failure.getMessage.contains("no job ran"), failure.getMessage)
    failure.getMessage

  private def sha(p: Path): String = "sha256:" + LocalHadoop.sha256(p)

  /** A repository of its own, whose manifest lists one dblp file at the checksum given. */
  private def repository(base: Path, text: String, checksum: Path => String): (Path, Path) =
    Files.createDirectories(base.resolve("datasets/samples"))
    val file = base.resolve("datasets/samples/in.xml")
    Files.write(file, text.getBytes(UTF_8))
    val manifest = base.resolve("datasets/dataset-manifest.yaml")
    val body =
      s"""manifest_version: "fixture"
         |datasets:
         |  - id: dblp
         |    snapshot:
         |      id: upstream
         |    samples:
         |      - path: datasets/samples/in.xml
         |        sha256: "${checksum(file)}"
         |        snapshot_label: fixture-label
         |        parent_snapshot: null
         |        synthetic: false
         |""".stripMargin
    Files.write(manifest, body.getBytes(UTF_8))
    (manifest, file)

  private val Record = dblp(art("v/1"))

  test("verification: an unlisted path is refused through the driver, naming it, before any job") {
    val base = fresh("unlisted")
    val stray = write(base, "stray.xml", Record)
    val message = refusal(base, AdversarialSuite.manifest, stray)
    assert(message.contains(LocalHadoop.uri(stray)), message)
    assert(message.contains("no manifest entry"), message)
    assert(message.contains(s"actual: ${sha(stray)}"), message)
  }

  test("verification: a wrong checksum is refused through the driver, with both values") {
    val base = fresh("wrong-checksum")
    val wrong = "sha256:" + "0" * 64
    val (manifest, file) = repository(base, Record, _ => wrong)
    val message = refusal(base, manifest, file)
    assert(message.contains(LocalHadoop.uri(file)), message)
    assert(message.contains(s"expected: $wrong"), message)
    assert(message.contains(s"actual: ${sha(file)}"), message)
  }

  test("verification: a file edited after it was listed is refused through the driver") {
    val base = fresh("edited")
    val (manifest, file) = repository(base, Record, sha)
    Files.write(file, dblp(art("v/edited")).getBytes(UTF_8))
    val message = refusal(base, manifest, file)
    assert(message.contains("checksum differs"), message)
  }

  test("verification: a listed file at its checksum runs, filed under its label, as verified") {
    val base = fresh("listed")
    val (manifest, file) = repository(base, Record, sha)
    val results =
      PipelineDriver.runChain(conf(base), config(base.resolve("pipeline"), manifest, file))
    val j01 = results.find(_.stage == "J01-DblpExtract").get
    assertEquals(j01.snapshot, "fixture-label")
    assertEquals(Out.scholar(j01, Counters.Accepted), 1L)
    assertEquals(Out.decoded[WorkRecord](j01, "works").map(_.sourceWorkKey), Vector("v/1"))
  }

  // ---- An unverified run cannot pass for a verified one -------------------------------------------

  private def sidecars(r: JobResult): Vector[Provenance] =
    val root = Paths.get(java.net.URI.create(r.outputUri))
    Using
      .resource(Files.walk(root))(_.iterator.asScala.toVector)
      .filter(_.getFileName.toString == JobRunner.JobSidecar)
      .map { p =>
        Wire
          .decode[Provenance](new String(Files.readAllBytes(p), UTF_8))
          .fold(e => throw AssertionError(s"$p: $e"), identity)
      }

  private def verifiedCounter(p: Provenance): Option[Long] =
    p.counters
      .find(c => c.group == "scholarchain.parameters" && c.name == "inputs-verified")
      .map(_.value)

  private lazy val pair: (Seq[JobResult], Seq[JobResult]) =
    val base = fresh("verified-and-not")
    val root = base.resolve("pipeline")
    val verified =
      PipelineDriver.runChain(conf(base), config(root, AdversarialSuite.manifest, sample))
    val unverified = PipelineDriver.runChain(
      conf(base),
      config(root, AdversarialSuite.manifest, sample, "--unverified-inputs")
    )
    (verified, unverified)

  test("verification: every sidecar of every job states inputs-verified, as 1 and as 0") {
    val (verified, unverified) = pair
    assertEquals(verified.map(_.stage), unverified.map(_.stage))
    verified.foreach { r =>
      val all = sidecars(r)
      assert(all.size > 1, s"${r.stage} has its job sidecar and one per output")
      all.foreach(p => assertEquals(verifiedCounter(p), Some(1L), r.stage))
    }
    unverified.foreach { r =>
      val all = sidecars(r)
      assert(all.size > 1, s"${r.stage} has its job sidecar and one per output")
      all.foreach(p => assertEquals(verifiedCounter(p), Some(0L), r.stage))
    }
  }

  test("verification: an unverified run has its own configHash, run ID, and output path, per job") {
    val (verified, unverified) = pair
    verified.zip(unverified).foreach { (a, b) =>
      assertNotEquals(a.provenance.configHash, b.provenance.configHash, a.stage)
      assertNotEquals(a.provenance.runId, b.provenance.runId, a.stage)
      assertNotEquals(a.outputUri, b.outputUri, a.stage)
    }
  }

  test("verification: an unverified run over a verified run's own root reuses none of its output") {
    val (verified, unverified) = pair
    assert(verified.forall(!_.reused))
    assert(
      unverified.forall(!_.reused),
      unverified.filter(_.reused).map(_.stage).toString
    )
  }

  test(
    "verification: each run lists its input as listed or not, and the two state the same facts"
  ) {
    val (verified, unverified) = pair
    def inputCounter(r: JobResult) =
      r.provenance.counters.filter(_.group == InputVerification.CounterGroup).map(_.name)
    val listed = inputCounter(verified.find(_.stage == "J01-DblpExtract").get)
    val notListed = inputCounter(unverified.find(_.stage == "J01-DblpExtract").get)
    assertEquals(listed.size, 1)
    assert(listed.head.contains("listed=true"), listed.head)
    assert(listed.head.contains(sha(sample)), listed.head)
    assertEquals(notListed.size, 1)
    assert(notListed.head.contains("listed=false"), notListed.head)
    assert(notListed.head.contains(sha(sample)), s"still hashed and recorded: ${notListed.head}")
    val a = verified.find(_.stage == "J01-DblpExtract").get
    val b = unverified.find(_.stage == "J01-DblpExtract").get
    assertEquals(Out.logicalView(Seq(b)).values.toSet, Out.logicalView(Seq(a)).values.toSet)
  }

  test("verification: the chain report states which route each run took") {
    val (verified, unverified) = pair
    val root = Paths
      .get(java.net.URI.create(verified.head.outputUri))
      .getParent
      .getParent
      .getParent
      .getParent
    val reports = Using
      .resource(Files.list(root))(_.iterator.asScala.toVector)
      .filter(_.getFileName.toString.startsWith("_pipeline-run-"))
      .map(p => ujson.read(new String(Files.readAllBytes(p), UTF_8)))
    assertEquals(reports.size, 2)
    assertEquals(reports.map(_("inputsVerified").bool).toSet, Set(true, false))
    assertEquals(verified.size, unverified.size)
  }
