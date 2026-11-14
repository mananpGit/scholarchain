package scholarchain.hadoop.pipeline

import munit.FunSuite
import org.apache.hadoop.conf.Configuration
import scholarchain.core.ids.StableIds
import scholarchain.core.model.Provenance
import scholarchain.core.wire.Wire
import scholarchain.hadoop.testsupport.{Fixtures, LocalHadoop}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

/** The driver's check of every input against the manifest, before any job. */
class InputVerificationSuite extends FunSuite:
  /** "a real run files outputs..." runs the whole DBLP chain of 11 LocalJobRunner jobs, and as the
    * first test in the forked JVM to start Hadoop it also pays class loading and JIT warm-up. It
    * measured 5.2 to 5.5 s on an idle machine and 6.3 s alongside a second hadoop/test, and timed out
    * at munit's default of 30 s once under a loaded `sbt check` on 2026-11-12. Under `sbt check`,
    * other forked suites share the machine, so this allows 120 s, matching ChainIntegrationSuite.
    */
  override val munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(120, "s")

  private val repo = Paths.get("../..").toAbsolutePath.normalize
  private val manifestPath = repo.resolve("datasets/dataset-manifest.yaml")
  private lazy val realText = new String(Files.readAllBytes(manifestPath), UTF_8)
  private lazy val real = ManifestInfo.parse(realText, Fixtures.Manifest).toOption.get
  private lazy val scratch: Path = Fixtures.tempDir("input-verification")

  private val dblpSample = "datasets/samples/dblp/dblp-sample.xml"
  private val dblpSynthetic = "datasets/samples/synthetic/dblp-edge-cases.xml"
  private val rawPrefix =
    "datasets/raw/dblp/dblp-2026-10-03/dblp-2026-10-03.xml.gz.bytes-0-33554431"

  private def conf(name: String): Configuration = LocalHadoop.conf(scratch.resolve(name))

  private def config(
      name: String,
      manifest: Path,
      inputs: Map[String, Seq[String]],
      extra: String*
  ): PipelineConfig =
    PipelineConfig
      .parse(
        Seq(
          "--output-root",
          LocalHadoop.uri(scratch.resolve(name).resolve("out")),
          "--manifest",
          LocalHadoop.uri(manifest),
          "--git-commit",
          Fixtures.Commit,
          "--git-dirty",
          "true"
        ) ++ inputs.toSeq.flatMap((id, u) => Seq("--input", s"$id=${u.mkString(",")}")) ++ extra
      )
      .fold(m => throw IllegalArgumentException(m), identity)

  private def verify(c: PipelineConfig, m: ManifestInfo = real): Map[String, DatasetInputs] =
    InputVerification.verify(conf("v"), c, m)

  private def inRepo(path: String): String = LocalHadoop.uri(repo.resolve(path))

  /** A small repository of its own, whose manifest is entirely this test's. */
  private def fixture(name: String, entries: (String, String, String)*): (Path, ManifestInfo) =
    val root = scratch.resolve(name)
    Files.createDirectories(root.resolve("datasets"))
    val body = entries
      .map((path, text, label) =>
        val file = root.resolve(path)
        Files.createDirectories(file.getParent)
        Files.write(file, text.getBytes(UTF_8))
        val sum = "sha256:" + LocalHadoop.sha256(file)
        s"""      - path: $path
           |        sha256: "$sum"
           |        snapshot_label: $label
           |        parent_snapshot: null
           |        synthetic: false
           |""".stripMargin
      )
      .mkString
    val text =
      s"""manifest_version: "fixture"
         |datasets:
         |  - id: dblp
         |    snapshot:
         |      id: upstream
         |    samples:
         |$body""".stripMargin
    val manifest = root.resolve("datasets/dataset-manifest.yaml")
    Files.write(manifest, text.getBytes(UTF_8))
    (manifest, ManifestInfo.parse(text, Fixtures.Manifest).toOption.get)

  private def refusal(body: => Any): String =
    intercept[IllegalArgumentException](body).getMessage

  // ---- Reading the manifest -----------------------------------------------------------------------

  test(
    "the real manifest gives all eight inputs, each with its checksum, label, and synthetic mark"
  ) {
    def row(id: String, path: String) =
      val i = real.inputFor(id, path).get
      (i.snapshotLabel, i.synthetic, i.parentSnapshot.isDefined)
    assertEquals(
      row("dblp", rawPrefix),
      (Some("dblp-2026-10-03-prefix-33554431"), false, true)
    )
    assertEquals(row("dblp", dblpSample), (Some("dblp-2026-10-03-sample-63"), false, true))
    assertEquals(row("dblp", dblpSynthetic), (Some("dblp-synthetic-13"), true, false))
    assertEquals(
      row("openalex", "datasets/samples/openalex/openalex-works-sample.jsonl"),
      (Some("openalex-api-2026-10-27-sample-41"), false, true)
    )
    assertEquals(
      row("openalex", "datasets/samples/synthetic/openalex-edge-cases.jsonl"),
      (Some("openalex-synthetic-6"), true, false)
    )
    assertEquals(
      row("crossref", "datasets/samples/crossref/crossref-works-sample.jsonl"),
      (Some("crossref-api-2026-10-27-sample-10"), false, true)
    )
    assertEquals(
      row("opencitations", "datasets/samples/opencitations/opencitations-references-sample.jsonl"),
      (Some("opencitations-api-2026-10-28-sample-248"), false, true)
    )
    assertEquals(
      row("ror", "datasets/samples/ror/ror-organizations-sample.jsonl"),
      (Some("ror-api-2026-10-27-sample-15"), false, true)
    )
    real.inputs.foreach(i => assert(i.sha256.matches("sha256:[0-9a-f]{64}"), i.path))
  }

  test("every sample on disk matches the real manifest") {
    real.inputs.filter(_.path.startsWith("datasets/samples/")).foreach { i =>
      assertEquals("sha256:" + LocalHadoop.sha256(repo.resolve(i.path)), i.sha256, i.path)
    }
  }

  test("input_sha256 and inventory_sha256 are never taken for an entry's sha256") {
    val text =
      """manifest_version: "x"
        |datasets:
        |  - id: d
        |    snapshot:
        |      id: u
        |    acquisitions:
        |      - path: raw/dir/
        |        inventory_sha256: "sha256:1111111111111111111111111111111111111111111111111111111111111111"
        |        input_sha256: "sha256:2222222222222222222222222222222222222222222222222222222222222222"
        |      - path: raw/file
        |        input_sha256: "sha256:3333333333333333333333333333333333333333333333333333333333333333"
        |        sha256: "sha256:4444444444444444444444444444444444444444444444444444444444444444"
        |        snapshot_label: late-label
        |    other:
        |      sha256: "sha256:5555555555555555555555555555555555555555555555555555555555555555"
        |""".stripMargin
    val m = ManifestInfo.parse(text, Fixtures.Manifest).toOption.get
    assertEquals(m.inputs.map(_.path), Vector("raw/file"))
    assertEquals(m.inputs.head.sha256, "sha256:" + "4" * 64)
    assertEquals(m.inputs.head.snapshotLabel, Some("late-label"))
    assertEquals(m.inputFor("d", "raw/dir/"), None)
  }

  test("a later section's sha256 does not fill an entry that has none") {
    val text =
      """manifest_version: "x"
        |datasets:
        |  - id: d
        |    acquisitions:
        |      - path: raw/dir/
        |    other:
        |      sha256: "sha256:5555555555555555555555555555555555555555555555555555555555555555"
        |""".stripMargin
    assertEquals(ManifestInfo.parse(text, Fixtures.Manifest).toOption.get.inputs, Vector.empty)
  }

  test("an entry is found by dataset and path, not by position, and not under another dataset") {
    assert(real.inputFor("dblp", dblpSample).isDefined)
    assertEquals(real.inputFor("openalex", dblpSample), None)
  }

  // ---- The check ----------------------------------------------------------------------------------

  test(
    "listed samples pass, and the sample's label is the dataset's snapshot, with its input synthetic"
  ) {
    val r = verify(
      config(
        "ok",
        manifestPath,
        Map("dblp" -> Seq(inRepo(dblpSample), inRepo(dblpSynthetic)))
      )
    )
    assertEquals(r("dblp").snapshot, "dblp-2026-10-03-sample-63")
    assertEquals(
      r("dblp").inputs.map(i => i.entry.get.path -> i.synthetic).toMap,
      Map(dblpSample -> false, dblpSynthetic -> true)
    )
    r("dblp").inputs.foreach { i =>
      assertEquals(i.sha256, i.entry.get.sha256)
      assert(i.counter.name.contains(i.sha256))
      assert(i.counter.name.contains(s"synthetic=${i.synthetic}"), i.counter.name)
      assertEquals(i.counter.value, Files.size(repo.resolve(i.entry.get.path)))
    }
  }

  test("the label does not depend on input order") {
    val forward = verify(
      config("a", manifestPath, Map("dblp" -> Seq(inRepo(dblpSample), inRepo(dblpSynthetic))))
    )
    val backward = verify(
      config("a", manifestPath, Map("dblp" -> Seq(inRepo(dblpSynthetic), inRepo(dblpSample))))
    )
    assertEquals(backward, forward)
  }

  test("a raw-run mix takes the prefix's label, from its entry") {
    val label = InputVerification.snapshotLabel(
      "dblp",
      Seq(real.inputFor("dblp", dblpSynthetic).get, real.inputFor("dblp", rawPrefix).get),
      real.snapshots.get("dblp")
    )
    assertEquals(label, Right("dblp-2026-10-03-prefix-33554431"))
  }

  test("a label on a new entry needs no code change") {
    val (manifest, m) =
      fixture("new-label", ("datasets/samples/new.xml", "<dblp/>", "brand-new-label"))
    val root = manifest.getParent.getParent
    val r = verify(
      config(
        "new-label-run",
        manifest,
        Map("dblp" -> Seq(LocalHadoop.uri(root.resolve("datasets/samples/new.xml"))))
      ),
      m
    )
    assertEquals(r("dblp").snapshot, "brand-new-label")
  }

  test("a changed file stops the run, naming the file, expected value, and actual value") {
    val (manifest, m) = fixture("changed", ("datasets/samples/in.xml", "<dblp/>", "l"))
    val file = manifest.getParent.getParent.resolve("datasets/samples/in.xml")
    val expected = "sha256:" + LocalHadoop.sha256(file)
    Files.write(file, "<dblp>changed</dblp>".getBytes(UTF_8))
    val actual = "sha256:" + LocalHadoop.sha256(file)
    val message = refusal(
      verify(config("changed-run", manifest, Map("dblp" -> Seq(LocalHadoop.uri(file)))), m)
    )
    assert(message.contains(LocalHadoop.uri(file)), message)
    assert(message.contains(s"expected: $expected"), message)
    assert(message.contains(s"actual: $actual"), message)
  }

  test("a path with no entry stops the run, naming the file and its actual checksum") {
    val stray = scratch.resolve("stray.xml")
    Files.write(stray, "<dblp/>".getBytes(UTF_8))
    val message =
      refusal(verify(config("stray", manifestPath, Map("dblp" -> Seq(LocalHadoop.uri(stray))))))
    assert(message.contains(LocalHadoop.uri(stray)), message)
    assert(message.contains("no manifest entry"), message)
    assert(message.contains("actual: sha256:" + LocalHadoop.sha256(stray)), message)
  }

  test("a listed file named under the wrong dataset stops the run") {
    val message =
      refusal(verify(config("wrong", manifestPath, Map("openalex" -> Seq(inRepo(dblpSample))))))
    assert(message.contains("dataset openalex has no manifest entry"), message)
  }

  test("a missing file stops the run, with its expected value") {
    val message = refusal(
      verify(config("gone", manifestPath, Map("dblp" -> Seq(inRepo("datasets/samples/gone.xml")))))
    )
    assert(message.contains("not a file"), message)
  }

  test("every failing file is named at once") {
    val a = scratch.resolve("a.xml")
    val b = scratch.resolve("b.xml")
    Files.write(a, "a".getBytes(UTF_8))
    Files.write(b, "b".getBytes(UTF_8))
    val message = refusal(
      verify(
        config("two", manifestPath, Map("dblp" -> Seq(LocalHadoop.uri(a), LocalHadoop.uri(b))))
      )
    )
    assert(message.contains("a.xml") && message.contains("b.xml"), message)
  }

  test("an s3 input is refused by default, before any job") {
    val message = refusal(
      verify(config("s3", manifestPath, Map("dblp" -> Seq("s3://bucket/raw/dblp.xml.gz"))))
    )
    assert(message.contains("s3://bucket/raw/dblp.xml.gz"), message)
    assert(message.contains("only file: inputs can be checked"), message)
  }

  test("a synthetic-only dataset stops the run") {
    val message =
      refusal(verify(config("syn", manifestPath, Map("dblp" -> Seq(inRepo(dblpSynthetic))))))
    assert(message.contains("only synthetic inputs"), message)
  }

  test("two non-synthetic inputs with differing labels stop the run, in either order") {
    val (manifest, m) = fixture(
      "differ",
      ("datasets/samples/a.xml", "<dblp/>", "label-a"),
      ("datasets/samples/b.xml", "<dblp></dblp>", "label-b")
    )
    val root = manifest.getParent.getParent
    val uris = Seq("a.xml", "b.xml").map(n => LocalHadoop.uri(root.resolve(s"datasets/samples/$n")))
    Seq(uris, uris.reverse).foreach { order =>
      val message = refusal(verify(config("differ-run", manifest, Map("dblp" -> order)), m))
      assert(message.contains("differing snapshot labels: label-a, label-b"), message)
    }
  }

  test("a manifest outside a datasets/ directory cannot resolve inputs") {
    val elsewhere = scratch.resolve("loose/manifest.yaml")
    Files.createDirectories(elsewhere.getParent)
    Files.write(elsewhere, realText.getBytes(UTF_8))
    val message =
      refusal(verify(config("loose", elsewhere, Map("dblp" -> Seq(inRepo(dblpSample))))))
    assert(message.contains("not in a repository's datasets/ directory"), message)
  }

  test("every snapshot label is accepted by core's snapshotId") {
    val labelled = real.inputs.flatMap(i => i.snapshotLabel.map(i.datasetId -> _))
    assert(labelled.size >= 8, labelled.toString)
    labelled.foreach((id, label) => assert(StableIds.snapshotId(id, label).isRight, s"$id $label"))
  }

  // ---- The explicit route, and what a run records -------------------------------------------------

  test(
    "the unverified route is off by default, and it is in the parameters that configHash hashes"
  ) {
    val checked = config("h", manifestPath, Map("dblp" -> Seq(inRepo(dblpSample))))
    val unchecked =
      config("h", manifestPath, Map("dblp" -> Seq(inRepo(dblpSample))), "--unverified-inputs")
    assert(checked.verifyInputs)
    assert(!unchecked.verifyInputs)
    assertEquals(checked.parameters("scholarchain.inputs.verification"), "manifest")
    assertEquals(unchecked.parameters("scholarchain.inputs.verification"), "unverified")
    assertNotEquals(
      StableIds.runConfigHash(checked.parameters),
      StableIds.runConfigHash(unchecked.parameters)
    )
  }

  test("the unverified route accepts a generated file, still hashes it, and repeats are refused") {
    val generated = scratch.resolve("generated.xml")
    Files.write(generated, "<dblp/>".getBytes(UTF_8))
    val uri = LocalHadoop.uri(generated)
    val r = verify(config("u", manifestPath, Map("dblp" -> Seq(uri)), "--unverified-inputs"))
    assertEquals(r("dblp").snapshot, real.snapshots("dblp"))
    assertEquals(r("dblp").inputs.head.sha256, "sha256:" + LocalHadoop.sha256(generated))
    assertEquals(r("dblp").inputs.head.entry, None)
    assert(
      PipelineConfig
        .parse(
          Seq("--unverified-inputs", "--unverified-inputs")
        )
        .swap
        .exists(_.contains("repeated argument --unverified-inputs"))
    )
  }

  private def sidecar(r: JobResult): Provenance =
    Wire
      .decode[Provenance](
        new String(
          Files.readAllBytes(
            Paths.get(java.net.URI.create(r.outputUri)).resolve(JobRunner.JobSidecar)
          ),
          UTF_8
        )
      )
      .toOption
      .get

  private def parameterCounter(r: JobResult): Option[Long] =
    r.provenance.counters
      .find(c => c.group == "scholarchain.parameters" && c.name == "inputs-verified")
      .map(_.value)

  test("a real run files outputs under the label, and its sidecars list each input and the route") {
    val inputs = Map("dblp" -> Seq(inRepo(dblpSynthetic), inRepo(dblpSample)))
    val results =
      PipelineDriver.runChain(conf("chain-s"), config("chain", manifestPath, inputs))
    val j01 = results.find(_.stage == "J01-DblpExtract").get
    assertEquals(j01.snapshot, "dblp-2026-10-03-sample-63")
    assert(j01.outputUri.contains("/snapshot=dblp-2026-10-03-sample-63/"), j01.outputUri)
    results.foreach(r => assertEquals(parameterCounter(r), Some(1L), r.stage))
    val listed = sidecar(j01).counters.filter(_.group == InputVerification.CounterGroup)
    assertEquals(listed.size, 2)
    val synthetic = listed.find(_.name.startsWith(dblpSynthetic)).get.name
    assert(synthetic.contains("synthetic=true"), synthetic)
    assert(synthetic.contains(real.inputFor("dblp", dblpSynthetic).get.sha256), synthetic)
    val sample = listed.find(_.name.startsWith(dblpSample)).get.name
    assert(sample.contains("synthetic=false"), sample)
    assert(sample.contains(real.inputFor("dblp", dblpSample).get.sha256), sample)
    val embedded =
      LocalHadoop.partLines(Paths.get(java.net.URI.create(s"${j01.outputUri}/works")))
    assert(embedded.nonEmpty)
    assert(
      embedded.forall(!_.contains(InputVerification.CounterGroup)),
      "a run-level list is not per-record"
    )
  }

  test("a mismatch stops a real run before any output exists") {
    val generated = scratch.resolve("nope.xml")
    Files.write(generated, "<dblp/>".getBytes(UTF_8))
    val c = config("stopped", manifestPath, Map("dblp" -> Seq(LocalHadoop.uri(generated))))
    refusal(PipelineDriver.runChain(conf("stopped-s"), c))
    assert(!Files.exists(scratch.resolve("stopped/out")))
  }

  test("a changed generated file gives a different run ID on the unverified route too") {
    val generated = scratch.resolve("changing.xml")
    Files.write(
      generated,
      """<dblp><article key="a"><title>T.</title><year>2020</year></article></dblp>""".getBytes(
        UTF_8
      )
    )
    val uri = LocalHadoop.uri(generated)
    def run(name: String) =
      PipelineDriver
        .runChain(
          conf(s"$name-s"),
          config("changing", manifestPath, Map("dblp" -> Seq(uri)), "--unverified-inputs")
        )
        .head
    val first = run("one")
    assertEquals(parameterCounter(first), Some(0L))
    Files.write(
      generated,
      """<dblp><article key="b"><title>T.</title><year>2020</year></article></dblp>""".getBytes(
        UTF_8
      )
    )
    val second = run("two")
    assertNotEquals(second.provenance.runId, first.provenance.runId)
  }
